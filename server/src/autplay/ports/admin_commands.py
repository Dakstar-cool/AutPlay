"""Application port for bounded M6-C owner-scoped browser commands."""

from __future__ import annotations

from typing import Protocol
from uuid import UUID

from autplay.domain.admin_commands import AdminCommand
from autplay.domain.admin_views import AdminJobOperation
from autplay.domain.web_admin import WebActor


class AdminCommandRepository(Protocol):
    def job_operation(self, actor: WebActor, operation_id: UUID) -> AdminJobOperation | None: ...

    def execute(
        self, command: AdminCommand, *, action: str, target_type: str
    ) -> dict[str, object]: ...


__all__ = ("AdminCommandRepository",)
