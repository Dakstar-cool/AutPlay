"""Local Linux host adapter for a fixed set of operator-pinned Docker containers."""

from __future__ import annotations

import hashlib
import json
import os
import re
import stat
import subprocess
import sys
import time
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from typing import Any, Literal, cast

from pydantic import BaseModel, ConfigDict, Field

_RECOVERABLE = ("api", "admin", "worker", "stream")
_SERVICES = ("postgres", *_RECOVERABLE)
_ID = re.compile("[0-9a-f]{64}")
_DOCKER = ("/usr/bin/docker", "--host", "unix:///var/run/docker.sock")
_STATE = (
    "{{.Id}}\t{{.State.Status}}\t{{.State.StartedAt}}\t{{.State.Pid}}\t"
    "{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}"
)
# Evaluate the opt-in inside the fixed template. Never return environment
# entries, mount lists, health logs or arbitrary container error strings.
_GATE_FIELDS = (
    "\t"
    '{{range .Config.Env}}{{if eq (index (split . "=") 0) "AUTPLAY_SERVICE_GATE_FILE"}}'
    '{{if eq . "AUTPLAY_SERVICE_GATE_FILE=/run/autplay-control/worker.lock"}}yes'
    "{{else}}invalid{{end}}{{end}}{{end}}\tsource="
    '{{range .Mounts}}{{if and (eq .Destination "/run/autplay-control/worker.lock") '
    '(eq .Type "bind") (eq .RW false)}}{{json .Source}}{{end}}{{end}}'
)
_CLUSTER = (
    "{{.Id}}\t{{.State.Status}}\t"
    '{{range .Config.Env}}{{if eq (index (split . "=") 0) "PGDATA"}}'
    '{{if eq . "PGDATA=/var/lib/postgresql/18/docker"}}yes{{else}}invalid{{end}}{{end}}{{end}}'
    "{{range .Mounts}}{{println}}{{json .Destination}}"
    '{{if eq .Destination "/var/lib/postgresql"}}\t{{.Type}}\t{{.RW}}\t'
    "{{json .Source}}{{end}}{{end}}"
)
_PROC = Path("/proc")
_INSPECT_SECONDS = 2.5
_STOP_SECONDS = 20
_START_SECONDS = 60
_POLL_SECONDS = 0.5

type _Failure = Literal[
    "unavailable", "timeout", "changed", "start_failed", "stop_failed", "unhealthy", "cluster"
]


class ServiceError(RuntimeError):
    def __init__(self, code: _Failure) -> None:
        self.code = code
        super().__init__(code)


@dataclass(frozen=True, slots=True)
class _State:
    status: str
    started: str
    pid: int
    health: str
    gate: str | None

    def fingerprint(self, cid: str) -> str:
        # Preserve Docker's nanoseconds. datetime.fromisoformat truncates them.
        identity = f"{cid}|{self.started}|{self.pid}".encode()
        return hashlib.sha256(identity).hexdigest()[:32]

    @property
    def display(self) -> str:
        if self.status == "running":
            return "running" if self.health == "none" else self.health
        if self.status == "exited":
            return "stopped"
        if self.status == "restarting":
            return "starting"
        return "unavailable" if self.status in {"dead", "paused", "removing"} else "unknown"


def _parse(fields: list[str], *, gated: bool) -> _State:
    if len(fields) != (7 if gated else 5):
        raise ValueError
    _, status, timestamp, raw_pid, health = fields[:5]
    started = datetime.fromisoformat(timestamp)
    if (
        started.tzinfo is None
        or not re.fullmatch(r"[0-9]{1,10}", raw_pid)
        or health not in {"none", "healthy", "starting", "unhealthy"}
    ):
        raise ValueError
    pid = int(raw_pid)
    if (status == "running" and (not pid or started.year == 1)) or (status == "exited" and pid):
        raise ValueError
    gate = None
    if gated and fields[5] == "yes" and fields[6].startswith('source="'):
        value = json.loads(fields[6].removeprefix("source="))
        if isinstance(value, str):
            gate = value
    return _State(status, timestamp, pid, health, gate)


def _remaining(deadline: float) -> float:
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise ServiceError("timeout")
    return remaining


def _pause(deadline: float) -> None:
    time.sleep(min(_POLL_SECONDS, _remaining(deadline)))


def _command(
    args: tuple[str, ...], deadline: float, failure: _Failure, *, partial: bool = False
) -> bytes:
    if sys.platform != "linux":
        raise ServiceError("unavailable")
    inspect = args[0] == "inspect"
    try:
        result = subprocess.run(
            _DOCKER + args,
            shell=False,
            cwd="/",
            env={"PATH": "/usr/bin:/bin", "HOME": "/nonexistent", "LC_ALL": "C"},
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE if inspect else subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=min(_INSPECT_SECONDS if inspect else 5, _remaining(deadline)),
            check=False,
        )
    except subprocess.TimeoutExpired:
        raise ServiceError("timeout") from None
    except OSError:
        raise ServiceError("unavailable") from None
    _remaining(deadline)
    if result.returncode and not partial:
        raise ServiceError(failure)
    return result.stdout or b""


def _inspect(
    ids: tuple[str, ...], deadline: float, *, worker: str | None = None, partial: bool = False
) -> dict[str, _State]:
    template = _STATE
    if worker is not None:
        # This is the operator-pinned 64-hex ID. Skip configuration entirely
        # for every other service in a batch.
        template += '{{if eq .Id "' + worker + '"}}' + _GATE_FIELDS + "{{end}}"
    raw = _command(
        ("inspect", "--type", "container", "--format", template, *ids),
        deadline,
        "unavailable",
        partial=partial,
    )
    states: dict[str, _State] = {}
    try:
        for line in raw.decode("utf-8").splitlines():
            fields = line.split("\t")
            identity = fields[0]
            if identity not in ids or identity in states:
                raise ServiceError("changed")
            states[identity] = _parse(fields, gated=identity == worker)
    except ValueError, OverflowError, RecursionError:
        raise ServiceError("unavailable") from None
    if not partial and len(states) != len(ids):
        raise ServiceError("unavailable")
    return states


def _mounted_gate(pid: int) -> os.stat_result:
    # /proc/PID/root is the only intentional link. Reject links while resolving
    # every component below it, including a substituted final gate file.
    posix = cast(Any, os)
    flags = posix.O_PATH | posix.O_CLOEXEC | posix.O_DIRECTORY
    directory = os.open(_PROC / str(pid) / "root", flags)
    try:
        for component in ("run", "autplay-control"):
            child = posix.open(component, flags | posix.O_NOFOLLOW, dir_fd=directory)
            os.close(directory)
            directory = child
        return cast(
            os.stat_result, posix.stat("worker.lock", dir_fd=directory, follow_symlinks=False)
        )
    finally:
        os.close(directory)


class PostgresVolume(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)
    source: Path
    system_id: str = Field(pattern=r"^[1-9][0-9]{0,19}$")


def _cluster_ready(cid: str, volume: PostgresVolume | None, deadline: float) -> bool:
    if volume is None or not volume.source.is_absolute() or ".." in volume.source.parts:
        return False
    from autplay.runtime.service_cluster import verify_cluster

    try:
        raw = _command(
            ("inspect", "--type", "container", "--format", _CLUSTER, cid), deadline, "unavailable"
        )
        lines = raw.decode("utf-8").splitlines()
        if not lines or lines[0].split("\t") != [cid, "exited", "yes"]:
            return False
        found = False
        for line in lines[1:]:
            location, *fields = line.split("\t")
            dest = json.loads(location)
            if not isinstance(dest, str) or dest.startswith("/var/lib/postgresql/"):
                return False
            if dest == "/var/lib/postgresql":
                if (
                    found
                    or len(fields) != 3
                    or fields[0] not in ("volume", "bind")
                    or fields[1] != "true"
                    or json.loads(fields[2]) != str(volume.source)
                ):
                    return False
                found = True
        return found and verify_cluster(volume.source, volume.system_id)
    except ValueError, RecursionError, OSError:
        return False


class DockerServices:
    """Only the host operator assigns service names, immutable IDs and the gate."""

    def __init__(
        self,
        ids: dict[str, str],
        *,
        gate: Path | None = None,
        postgres: PostgresVolume | None = None,
    ) -> None:
        if (
            any(
                name not in _SERVICES or not isinstance(cid, str) or not _ID.fullmatch(cid)
                for name, cid in ids.items()
            )
            or len(set(ids.values())) != len(ids)
            or (gate is not None and (not gate.is_absolute() or ".." in gate.parts))
        ):
            raise ServiceError("unavailable")
        self._ids = dict(ids)
        self._gate = gate
        self._postgres = postgres

    def snapshot(self) -> dict[str, str]:
        return self._snapshot(worker=None)[0]

    def snapshot_with_gate(self) -> tuple[dict[str, str], bool]:
        """Preview only. Execution independently checks the locked gate."""
        return self._snapshot(worker=self._ids.get("worker") if self._gate else None)

    def failures(self) -> dict[str, str]:
        """Report only running unhealthy generations, never a partial inspection."""
        if not self._ids:
            return {}
        states = _inspect(tuple(self._ids.values()), time.monotonic() + _INSPECT_SECONDS)
        return {
            name: states[cid].fingerprint(cid)
            for name, cid in self._ids.items()
            if name in _RECOVERABLE and states[cid].display == "unhealthy"
        }

    def _snapshot(self, *, worker: str | None) -> tuple[dict[str, str], bool]:
        statuses = dict.fromkeys(_SERVICES, "unavailable")
        if not self._ids:
            return statuses, False
        try:
            states = _inspect(
                tuple(self._ids.values()),
                time.monotonic() + _INSPECT_SECONDS,
                worker=worker,
                partial=True,
            )
            for name, cid in self._ids.items():
                if cid in states:
                    statuses[name] = states[cid].display
            if statuses["postgres"] == "stopped":
                statuses["postgres"] = "blocked"
                if _cluster_ready(
                    self._ids["postgres"], self._postgres, time.monotonic() + _INSPECT_SECONDS
                ):
                    statuses["postgres"] = "stopped"
            if worker and statuses["worker"] in {"healthy", "running", "unhealthy"}:
                self._gate_identity(states[worker])
                return statuses, True
        except ServiceError:
            pass
        return statuses, False

    def _id(self, service: str) -> str:
        if service not in _SERVICES or service not in self._ids:
            raise ServiceError("unavailable")
        return self._ids[service]

    def start(self, service: str) -> None:
        cid = self._id(service)
        deadline = time.monotonic() + _START_SECONDS
        before = _inspect((cid,), deadline)[cid]
        if before.status != "exited" or _inspect((cid,), deadline)[cid] != before:
            raise ServiceError("changed")
        if service == "postgres" and not _cluster_ready(cid, self._postgres, deadline):
            raise ServiceError("cluster")
        _command(("start", cid), deadline, "start_failed")
        self._ready(cid, before, deadline)

    def _host_identity(self) -> tuple[int, int]:
        if self._gate is None:
            raise ServiceError("unavailable")
        try:
            host = self._gate.lstat()
        except OSError:
            raise ServiceError("unavailable") from None
        if not stat.S_ISREG(host.st_mode):
            raise ServiceError("changed")
        return host.st_dev, host.st_ino

    def _gate_identity(self, state: _State) -> tuple[int, int]:
        if self._gate is None or state.gate != str(self._gate) or state.pid < 1:
            raise ServiceError("unavailable")
        try:
            inside = _mounted_gate(state.pid)
        except OSError:
            raise ServiceError("unavailable") from None
        identity = self._host_identity()
        if identity != (inside.st_dev, inside.st_ino) or not stat.S_ISREG(inside.st_mode):
            raise ServiceError("changed")
        return identity

    def restart_unhealthy(
        self, service: str, generation: str, *, expected_gate: tuple[int, int] | None = None
    ) -> None:
        """Recheck the failed process and all pinned dependencies immediately before TERM."""
        if (
            service not in _RECOVERABLE
            or not isinstance(generation, str)
            or not re.fullmatch("[0-9a-f]{32}", generation)
            or (service == "worker") != (expected_gate is not None)
            or (service == "worker" and self._gate is None)
        ):
            raise ServiceError("unavailable")
        cid = self._id(service)
        postgres = self._id("postgres")
        deadline = time.monotonic() + _STOP_SECONDS

        def verify() -> _State:
            states = _inspect(
                tuple(self._ids.values()), deadline, worker=cid if service == "worker" else None
            )
            target = states[cid]
            if (
                target.display != "unhealthy"
                or target.fingerprint(cid) != generation
                or states[postgres].display != "healthy"
                or any(
                    state.display not in ("healthy", "running")
                    for other, state in states.items()
                    if other != cid
                )
                or (expected_gate is not None and self._gate_identity(target) != expected_gate)
            ):
                raise ServiceError("changed")
            return target

        before = verify()
        if verify() != before:
            raise ServiceError("changed")
        self._restart(cid, before, deadline, expected_gate)

    def restart_worker(self, *, expected_gate: tuple[int, int]) -> None:
        cid = self._id("worker")
        if self._gate is None:
            raise ServiceError("unavailable")
        deadline = time.monotonic() + _STOP_SECONDS
        before = _inspect((cid,), deadline, worker=cid)[cid]
        if before.status != "running" or before.health == "starting":
            raise ServiceError("changed")
        if self._gate_identity(before) != expected_gate:
            raise ServiceError("changed")
        current = _inspect((cid,), deadline, worker=cid)[cid]
        if current != before or self._gate_identity(current) != expected_gate:
            raise ServiceError("changed")
        self._restart(cid, before, deadline, expected_gate)

    def _restart(
        self, cid: str, before: _State, deadline: float, expected_gate: tuple[int, int] | None
    ) -> None:
        _command(("kill", "--signal=TERM", cid), deadline, "stop_failed")
        generation = None
        while True:
            state = _inspect((cid,), deadline)[cid]
            if state.status == "running" and state.started != before.started:
                generation = (state.started, state.pid)
                break
            if state.status == "exited":
                if state.started != before.started:
                    raise ServiceError("start_failed")
                # Leave room for the daemon's restart policy to take ownership.
                _pause(deadline)
                if _inspect((cid,), deadline)[cid] == state:
                    if expected_gate is not None and self._host_identity() != expected_gate:
                        raise ServiceError("changed")
                    _command(("start", cid), deadline, "start_failed")
                    break
                continue
            if state.status not in {"running", "restarting"}:
                raise ServiceError("stop_failed")
            _pause(deadline)
        self._ready(
            cid,
            before,
            time.monotonic() + _START_SECONDS,
            gate=expected_gate,
            generation=generation,
        )

    def _ready(
        self,
        cid: str,
        before: _State,
        deadline: float,
        *,
        gate: tuple[int, int] | None = None,
        generation: tuple[str, int] | None = None,
    ) -> None:
        health_check = before.health != "none"
        while True:
            state = _inspect((cid,), deadline, worker=cid if gate is not None else None)[cid]
            if generation is not None and (
                state.status != "running" or generation != (state.started, state.pid)
            ):
                raise ServiceError("changed")
            if state.status == "running" and state.started != before.started:
                generation = (state.started, state.pid)
                if state.health == "unhealthy":
                    raise ServiceError("unhealthy")
                health_check |= state.health != "none"
                if state.health == "healthy" or not health_check:
                    if gate is not None and self._gate_identity(state) != gate:
                        raise ServiceError("changed")
                    return
            elif state.status not in {"running", "restarting"}:
                raise ServiceError("start_failed")
            _pause(deadline)
