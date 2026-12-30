"""Private, socket-activated Docker helper. No shell, paths, IDs or arguments on the wire."""

from __future__ import annotations

import hashlib
import json
import os
import socket
import stat
import sys
import time
from collections.abc import Callable, Iterator
from contextlib import contextmanager, suppress
from pathlib import Path
from uuid import UUID

from pydantic import BaseModel, ConfigDict

from autplay.runtime.service_docker import DockerServices, PostgresVolume, ServiceError
from autplay.runtime.service_gate import GATE_FILE, GateError, restart_gate

_CONFIG = Path("/etc/autplay-control/targets.json")
_SOCKET = "/run/autplay-control/docker.sock"
_START = {b"start_" + key.encode(): key for key in ("postgres", "api", "admin", "stream", "worker")}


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
        if action in _START:
            docker.start(_START[action])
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
