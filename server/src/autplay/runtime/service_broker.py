"""Private Docker helper. Only fixed actions, service names and state checks on the wire."""

from __future__ import annotations

import hashlib
import json
import os
import re
import socket
import stat
import sys
import time
from collections.abc import Callable, Iterator
from contextlib import contextmanager, nullcontext, suppress
from pathlib import Path
from uuid import UUID

from pydantic import BaseModel, ConfigDict

from autplay.runtime.service_docker import DockerServices, PostgresVolume, ServiceError
from autplay.runtime.service_gate import GATE_FILE, GateError, restart_gate
from autplay.runtime.service_permits import permitted_services

_CONFIG = Path("/etc/autplay-control/targets.json")
_SOCKET = "/run/autplay-control/docker.sock"
_START = {b"start_" + key.encode(): key for key in ("postgres", "api", "admin", "stream", "worker")}
_RECOVERY = ("api", "admin", "stream", "worker")
_GENERATION = re.compile("[0-9a-f]{32}")


class Targets(BaseModel):
    model_config = ConfigDict(extra="forbid")
    instance: UUID
    containers: dict[str, str]
    postgres: PostgresVolume | None = None

    def fingerprint(self) -> bytes:
        manifest = json.dumps(self.model_dump(mode="json"), sort_keys=True)
        return hashlib.sha256(manifest.encode()).hexdigest().encode()


def read_targets() -> Targets:
    for path in (_CONFIG.parent, _CONFIG):
        info = path.lstat()
        if (
            info.st_uid != 0
            or info.st_mode & 0o022
            or path.resolve(strict=True) != path
            or (path == _CONFIG and (not stat.S_ISREG(info.st_mode) or info.st_size > 4096))
        ):
            raise ValueError("untrusted configuration")
    targets = Targets.model_validate_json(_CONFIG.read_bytes())
    DockerServices(
        targets.containers, gate=GATE_FILE, postgres=targets.postgres
    )  # Reject duplicates and mutable IDs.
    return targets


def _line(conn: socket.socket, limit: int = 128) -> bytes:
    data = bytearray()
    deadline = time.monotonic() + (conn.gettimeout() or 3)
    while len(data) < limit:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError
        conn.settimeout(remaining)
        value = conn.recv(1)
        if value == b"\n":
            return bytes(data)
        if not value:
            break
        data.extend(value)
    raise ServiceError("unavailable")


def _validate_target(service: str, generation: object) -> str:
    if (
        service not in _RECOVERY
        or not isinstance(generation, str)
        or not _GENERATION.fullmatch(generation)
    ):
        raise ServiceError("unavailable")
    return generation


def _decode_failures(entries: list[tuple[str, object]]) -> dict[str, str]:
    # The default JSON decoder silently keeps only the last repeated key.
    failures: dict[str, str] = {}
    for service, generation in entries:
        if service in failures:
            raise ServiceError("unavailable")
        failures[service] = _validate_target(service, generation)
    return failures


def _failures(docker: DockerServices, targets: Targets) -> dict[str, str]:
    failures = docker.failures()
    for service, generation in failures.items():
        if service not in targets.containers:
            raise ServiceError("unavailable")
        _validate_target(service, generation)
    return failures


def _recover(conn: socket.socket, targets: Targets, docker: DockerServices, action: bytes) -> None:
    parts = action.split(b" ")
    if len(parts) != 4 or parts[1] not in (b"manual", b"automatic"):
        raise ServiceError("unavailable")
    service, generation = (part.decode("ascii", "replace") for part in parts[2:])
    _validate_target(service, generation)
    if service not in targets.containers:
        raise ServiceError("changed")
    with restart_gate(GATE_FILE) if service == "worker" else nullcontext() as locked:
        if _failures(docker, targets).get(service) != generation:
            raise ServiceError("changed")
        conn.sendall(b"locked\n")
        conn.settimeout(20)
        if _line(conn, 16) != b"restart":
            raise ServiceError("changed")
        # The owner checks or a worker preflight may have taken several seconds.
        if _failures(docker, targets).get(service) != generation:
            raise ServiceError("changed")
        if parts[1] == b"automatic" and service not in permitted_services(targets.containers):
            raise ServiceError("changed")
        docker.restart_unhealthy(service, generation, expected_gate=locked)


def handle(conn: socket.socket, targets: Targets) -> None:
    """One bounded exchange per accepted connection. Lock out new work before final checks."""
    conn.settimeout(3)
    docker = DockerServices(targets.containers, gate=GATE_FILE, postgres=targets.postgres)
    try:
        version, _, action = _line(conn).partition(b" ")
        if version != targets.fingerprint():
            raise ServiceError("changed")
        if action in (b"status", b"gated"):
            data = docker.snapshot_with_gate() if action == b"gated" else (docker.snapshot(), False)
            conn.sendall(json.dumps(data).encode() + b"\n")
            return
        if action == b"failures":
            conn.sendall(json.dumps(_failures(docker, targets)).encode() + b"\n")
            return
        if action in _START:
            docker.start(_START[action])
        elif action.startswith(b"recover "):
            _recover(conn, targets, docker, action)
        elif action == b"reserve":
            with restart_gate(GATE_FILE) as locked:
                conn.sendall(b"locked\n")
                conn.settimeout(20)
                if _line(conn, 16) != b"restart":
                    raise ServiceError("changed")
                docker.restart_worker(expected_gate=locked)
        else:
            raise ServiceError("unavailable")
        conn.sendall(b"ok\n")
    except (ServiceError, GateError) as failure:
        conn.sendall(failure.code.encode() + b"\n")


def _expect(conn: socket.socket, expected: bytes) -> None:
    value = _line(conn)
    if value == expected:
        return
    if value == b"busy":
        raise GateError("busy")
    for failure in ("cluster", "changed", "stop_failed", "start_failed", "timeout", "unhealthy"):
        if value == failure.encode():
            raise ServiceError(failure)
    raise ServiceError("unavailable")


class Broker:
    def __init__(self, targets: Targets) -> None:
        self.version = targets.fingerprint()

    @contextmanager
    def _open(self, operation: bytes) -> Iterator[socket.socket]:
        try:
            with socket.socket(getattr(socket, "AF_UNIX", -1), socket.SOCK_STREAM) as conn:
                conn.settimeout(6 if operation in (b"status", b"gated") else 4)
                conn.connect(_SOCKET)
                conn.sendall(self.version + b" " + operation + b"\n")
                yield conn
        except TimeoutError:
            raise ServiceError("timeout") from None
        except OSError:
            raise ServiceError("unavailable") from None

    def snapshot(self) -> dict[str, str]:
        return self.snapshot_with_gate(gated=False)[0]

    def snapshot_with_gate(self, *, gated: bool = True) -> tuple[dict[str, str], bool]:
        with self._open(b"gated" if gated else b"status") as conn:
            data = _line(conn, 512)
            if data == b"changed":
                raise ServiceError("changed")
            try:
                states, enabled = json.loads(data)
                if (
                    type(enabled) is bool
                    and isinstance(states, dict)
                    and set(states) == set(_START.values())
                    and all(
                        s
                        in (
                            "blocked",
                            "healthy",
                            "running",
                            "starting",
                            "unhealthy",
                            "stopped",
                            "unavailable",
                            "unknown",
                        )
                        for s in states.values()
                    )
                ):
                    return states, enabled
            except ValueError, TypeError:
                pass
            raise ServiceError("unavailable")

    def failures(self) -> dict[str, str]:
        """Return only the current unhealthy generations, never a stale fallback."""
        with self._open(b"failures") as conn:
            data = _line(conn, 256)
            if data == b"changed":
                raise ServiceError("changed")
            if data == b"timeout":
                raise ServiceError("timeout")
            try:
                failures = json.loads(data, object_pairs_hook=_decode_failures)
            except ValueError:
                raise ServiceError("unavailable") from None
            if not isinstance(failures, dict):
                raise ServiceError("unavailable")
            return failures

    @contextmanager
    def recovery(
        self, service: str, generation: str, *, automatic: bool
    ) -> Iterator[Callable[[], None]]:
        """Reserve one verified generation. Closing without committing cancels it."""
        _validate_target(service, generation)
        if type(automatic) is not bool:
            raise ServiceError("unavailable")
        mode = "automatic" if automatic else "manual"
        with self._open(f"recover {mode} {service} {generation}".encode()) as conn:
            _expect(conn, b"locked")
            active = True

            def restart() -> None:
                nonlocal active
                if not active:
                    raise ServiceError("changed")
                active = False
                conn.settimeout(85)
                conn.sendall(b"restart\n")
                _expect(conn, b"ok")

            try:
                yield restart
            finally:
                active = False

    def start(self, service: str) -> None:
        if service not in _START.values():
            raise ServiceError("unavailable")
        with self._open(f"start_{service}".encode()) as conn:
            conn.settimeout(65)
            _expect(conn, b"ok")

    @contextmanager
    def reserve(self) -> Iterator[Callable[[], None]]:
        with self._open(b"reserve") as conn:
            _expect(conn, b"locked")

            def restart() -> None:
                conn.settimeout(85)
                conn.sendall(b"restart\n")
                _expect(conn, b"ok")

            yield restart


def main() -> int:
    if sys.platform != "linux" or os.geteuid() != 0:
        return 2
    with suppress(OSError, ValueError, ServiceError), socket.socket(fileno=0) as conn:
        if conn.family != socket.AF_UNIX:
            return 2
        handle(conn, read_targets())
        return 0
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
