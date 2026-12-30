"""Small, fixed wire vocabulary for the optional local service operator."""

from __future__ import annotations

import hashlib
from pathlib import Path
from typing import Annotated, Literal, Protocol
from uuid import UUID

import httpx2
from pydantic import BaseModel, ConfigDict, Field, ValidationError

type Service = Literal["postgres", "api", "admin", "worker", "stream"]
type Action = Literal[
    "start_postgres",
    "start_api",
    "start_admin",
    "start_worker",
    "start_stream",
    "restart_worker",
    "cleanup",
]
type Status = Literal[
    "blocked", "healthy", "running", "starting", "unhealthy", "stopped", "unavailable", "unknown"
]
type Reason = Literal[
    "cluster",
    "gate",
    "unavailable",
    "busy",
    "timeout",
    "changed",
    "start_failed",
    "stop_failed",
    "unhealthy",
    "unsafe",
    "empty",
    "database",
    "stale",
    "cooldown",
    "heartbeat",
    "interrupted",
    "forbidden",
    "dependency",
    "unconfirmed",
]
type Revision = Annotated[str, Field(pattern=r"^[a-f0-9]{64}$")]
type Count = Annotated[int, Field(ge=0)]
SERVICES: tuple[Service, ...] = ("postgres", "api", "admin", "worker", "stream")
START: dict[Action, Service] = {
    "start_postgres": "postgres",
    "start_api": "api",
    "start_admin": "admin",
    "start_worker": "worker",
    "start_stream": "stream",
}
NORMAL: tuple[Action, ...] = (
    "start_api",
    "start_stream",
    "start_worker",
    "restart_worker",
    "cleanup",
)
RESCUE = tuple(START)


class Model(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


class Command(Model):
    operation: UUID
    action: Action
    revision: Revision

    def digest(self) -> bytes:
        return hashlib.sha256(
            f"sona-control/v1|{self.operation}|{self.action}|{self.revision}".encode()
        ).digest()


class Plan(Model):
    revision: Revision
    reason: Reason | None = None
    count: Count = 0
    size: Count = 0
    oldest: Count = 0


class Result(Model):
    operation: UUID
    action: Action
    created: int
    state: Literal["running", "done", "failed", "unconfirmed"]
    reason: Reason | None = None
    removed: Count = 0
    freed: Count = 0
    skipped: Count = 0
    rescue: bool = False


class Overview(Model):
    services: dict[Service, Status]
    plans: dict[Action, Plan]
    jobs: Count | None = None
    heartbeat: Literal["idle", "busy", "stale", "unknown"] = "unknown"
    recent: tuple[Result, ...] = ()
    selected: Result | None = None


class Reply(Model):
    result: Result | None = None
    reason: Reason | None = None


class ControlError(RuntimeError):
    def __init__(self, code: Reason) -> None:
        super().__init__(code)
        self.code = code


class Control(Protocol):
    def overview(self, operation: UUID | None = None) -> Overview: ...
    def submit(self, command: Command) -> Result: ...


class LocalControl:
    """No TCP fallback, proxies, redirects, file paths or targets from a browser."""

    def __init__(self, path: Path, instance: UUID) -> None:
        self.path, self.instance = path, instance

    def _call[T: Model](
        self, model: type[T], command: Command | None = None, operation: UUID | None = None
    ) -> T:
        url = f"http://localhost/v1/{self.instance}"
        if operation is not None:
            url += f"?operation={operation}"
        try:
            transport = httpx2.HTTPTransport(uds=str(self.path), trust_env=False, retries=0)
            with httpx2.Client(transport=transport, trust_env=False, timeout=9) as client:
                response = (
                    client.get(url)
                    if command is None
                    else client.post(url, json=command.model_dump(mode="json"))
                )
                if response.status_code == 200 and len(response.content) <= 32768:
                    return model.model_validate_json(response.content)
        except OSError, httpx2.HTTPError, ValidationError, ValueError:
            pass
        raise ControlError("unavailable")

    def overview(self, operation: UUID | None = None) -> Overview:
        result = self._call(Overview, operation=operation)
        if result.selected and result.selected.operation != operation:
            raise ControlError("unavailable")
        return result

    def submit(self, command: Command) -> Result:
        reply = self._call(Reply, command=command)
        if reply.reason:
            raise ControlError(reply.reason)
        if (
            reply.result is None
            or reply.result.operation != command.operation
            or reply.result.action != command.action
        ):
            raise ControlError("unavailable")
        return reply.result
