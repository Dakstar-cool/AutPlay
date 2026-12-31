"""Application facade for audited browser administration commands."""

from __future__ import annotations

from uuid import UUID

from autplay.domain.admin_commands import (
    MANAGED_ACCOUNT_DISABLED,
    MANAGED_ACCOUNT_RESTORED,
    MANAGED_ACCOUNT_SUSPENDED,
    MANAGED_BROWSER_SESSION_REVOKED,
    MANAGED_DEVICE_REVOKED,
    MANAGED_SESSION_REVOKED,
    MANAGED_SESSIONS_REVOKED,
    WAITING_JOB_CANCELLED,
    AdminCommand,
)
from autplay.domain.admin_views import AdminJobOperation
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import WebActor, WebAdminError
from autplay.ports.admin_commands import AdminCommandRepository


class AdminCommandService:
    def __init__(self, repository: AdminCommandRepository) -> None:
        self._repository = repository

    def cancel_enrollment_invitation(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command,
            action="web.enrollment_invitation_cancelled",
            target_type="ENROLLMENT_INVITATION",
        )

    def job_selection(self, command: AdminCommand) -> dict[str, object]:
        if command.selection is None:
            raise ValueError("missing job selection")
        return self._repository.execute(
            command, action="web.jobs_" + command.selection.mode, target_type="JOB_SELECTION"
        )

    def cancel_waiting_job(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(command, action=WAITING_JOB_CANCELLED, target_type="JOB")

    def job_operation(self, actor: WebActor, operation_id: UUID) -> AdminJobOperation | None:
        if actor.role not in (AccountRole.OWNER, AccountRole.ADMIN):
            raise WebAdminError("forbidden")
        return self._repository.job_operation(actor, operation_id)

    def revoke_android_device(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command, action="web.android_device_revoked", target_type="DEVICE"
        )

    def revoke_android_session(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command, action="web.android_session_revoked", target_type="USER_SESSION"
        )

    def revoke_managed_device(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command, action=MANAGED_DEVICE_REVOKED, target_type="DEVICE"
        )

    def revoke_managed_session(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command, action=MANAGED_SESSION_REVOKED, target_type="USER_SESSION"
        )

    def revoke_managed_browser_session(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command, action=MANAGED_BROWSER_SESSION_REVOKED, target_type="WEB_SESSION"
        )

    def revoke_managed_sessions(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command, action=MANAGED_SESSIONS_REVOKED, target_type="USER_ACCOUNT"
        )

    def disable_managed_account(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command, action=MANAGED_ACCOUNT_DISABLED, target_type="USER_ACCOUNT"
        )

    def suspend_managed_account(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command, action=MANAGED_ACCOUNT_SUSPENDED, target_type="USER_ACCOUNT"
        )

    def restore_managed_account(self, command: AdminCommand) -> dict[str, object]:
        return self._repository.execute(
            command, action=MANAGED_ACCOUNT_RESTORED, target_type="USER_ACCOUNT"
        )


__all__ = ("AdminCommandService",)
