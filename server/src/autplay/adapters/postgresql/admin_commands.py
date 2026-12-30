"""PostgreSQL transaction for bounded M6-C browser administration commands."""

from __future__ import annotations

from datetime import datetime, timedelta
from uuid import UUID

from sqlalchemy import func, select, update
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.admin_jobs import job_operation, select_jobs, unclosed_jobs
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import (
    AuditEventRow,
    DeviceRow,
    UserAccountRow,
    UserSessionRow,
)
from autplay.adapters.postgresql.models.jobs import JobDependencyRow, JobRow
from autplay.adapters.postgresql.models.profile_pairing import (
    EnrollmentInvitationRow,
    ServerInstanceRow,
    TrustedDeviceKeyRow,
    TrustedDeviceReenrollmentChallengeRow,
)
from autplay.adapters.postgresql.models.web_admin import WebSessionRow, WebTerminalReceiptRow
from autplay.adapters.postgresql.resource_limits import (
    lock_resource_admission,
    terminate_resource_authority,
    terminate_retired_session,
)
from autplay.domain.admin_commands import (
    MANAGED_ACCOUNT_DISABLED,
    MANAGED_ACCOUNT_RESTORED,
    MANAGED_ACCOUNT_SUSPENDED,
    MANAGED_BROWSER_SESSION_REVOKED,
    MANAGED_DEVICE_REVOKED,
    MANAGED_SESSION_REVOKED,
    MANAGED_SESSIONS_REVOKED,
    QUEUE_CANCELLABLE_TYPES,
    WAITING_JOB_CANCELLED,
    AdminCommand,
)
from autplay.domain.admin_views import AdminJobOperation
from autplay.domain.auth import AccountRole
from autplay.domain.jobs import JobState
from autplay.domain.web_admin import WebActor, WebAdminError

_ACCOUNT_TRANSITIONS = {
    MANAGED_ACCOUNT_DISABLED: ({"ACTIVE", "DISABLED"}, "DISABLED"),
    MANAGED_ACCOUNT_SUSPENDED: ({"ACTIVE"}, "SUSPENDED"),
    MANAGED_ACCOUNT_RESTORED: ({"SUSPENDED"}, "ACTIVE"),
}
_MANAGED_TARGETS = {
    **dict.fromkeys(_ACCOUNT_TRANSITIONS, "USER_ACCOUNT"),
    MANAGED_DEVICE_REVOKED: "DEVICE",
    MANAGED_SESSION_REVOKED: "USER_SESSION",
    MANAGED_BROWSER_SESSION_REVOKED: "WEB_SESSION",
    MANAGED_SESSIONS_REVOKED: "USER_ACCOUNT",
}


class SqlAlchemyAdminCommandRepository:
    """Executes one exact browser mutation in one short PostgreSQL transaction."""

    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self._sessions = sessions

    def job_operation(self, actor: WebActor, operation_id: UUID) -> AdminJobOperation | None:
        with self._sessions() as session:
            return job_operation(session, actor, operation_id)

    def execute(self, command: AdminCommand, *, action: str, target_type: str) -> dict[str, object]:
        if (target_type == "JOB") != (action == WAITING_JOB_CANCELLED):
            raise WebAdminError("forbidden")
        batch = command.selection
        if (target_type == "JOB_SELECTION") != (batch is not None) or (
            batch is not None
            and (action != "web.jobs_" + batch.mode or command.target_id != command.operation_id)
        ):
            raise WebAdminError("forbidden")
        transition = _ACCOUNT_TRANSITIONS.get(action)
        managed = action in _MANAGED_TARGETS
        if (
            managed != (command.managed_user_id is not None)
            or (managed and _MANAGED_TARGETS[action] != target_type)
            or (target_type == "WEB_SESSION" and action != MANAGED_BROWSER_SESSION_REVOKED)
            or (target_type == "USER_ACCOUNT" and command.target_id != command.managed_user_id)
        ):
            raise WebAdminError("forbidden")
        subject_id = command.managed_user_id or command.actor.user_id
        with self._sessions.begin() as session:
            # Lock order: server instance, admission, account, browser session, target, receipt.
            instance = session.get(
                ServerInstanceRow, command.actor.server_instance_id, with_for_update=True
            )
            lock_resource_admission(session)
            accounts = {
                row.user_id: row
                for row in session.scalars(
                    select(UserAccountRow)
                    .where(UserAccountRow.user_id.in_({command.actor.user_id, subject_id}))
                    .order_by(UserAccountRow.user_id)
                    .with_for_update()
                )
            }
            account = accounts.get(command.actor.user_id)
            web = session.get(WebSessionRow, command.actor.web_session_id, with_for_update=True)
            now = session.scalar(select(func.clock_timestamp()))
            if not isinstance(now, datetime):
                raise WebAdminError("authentication_required")
            if (
                instance is None
                or account is None
                or account.status != "ACTIVE"
                or account.deleted_at is not None
                or account.role not in {AccountRole.OWNER.value, AccountRole.ADMIN.value}
                or web is None
                or web.user_id != command.actor.user_id
                or web.server_instance_id != command.actor.server_instance_id
                or web.token_generation != command.actor.token_generation
                or web.revoked_at is not None
                or web.idle_expires_at <= now
                or web.absolute_expires_at <= now
                or web.token_issued_at <= now - timedelta(minutes=15)
            ):
                raise WebAdminError("authentication_required")
            if target_type in ("JOB", "JOB_SELECTION") and account.role != command.actor.role.value:
                raise WebAdminError("forbidden")
            subject = accounts.get(subject_id)
            if managed and (
                command.actor.role is not AccountRole.OWNER
                or account.role != AccountRole.OWNER.value
                or subject is None
                or subject.role == AccountRole.OWNER.value
                or subject.deleted_at is not None
                or (transition is None and subject.status != "ACTIVE")
                or not _sole_active_owner(session, command.actor.user_id)
            ):
                raise WebAdminError("forbidden")

            receipt = session.get(WebTerminalReceiptRow, command.operation_id, with_for_update=True)
            if receipt is not None:
                if (
                    receipt.server_instance_id != command.actor.server_instance_id
                    or receipt.user_id != command.actor.user_id
                    or receipt.web_session_id != command.actor.web_session_id
                    or receipt.token_generation != command.actor.token_generation
                    or receipt.action != action
                    or receipt.target_type != target_type
                    or receipt.target_id != command.target_id
                    or receipt.reason_code != command.reason_code
                    or receipt.request_sha256 != command.request_sha256
                ):
                    raise WebAdminError("operation_conflict")
                return _result(command.operation_id, receipt.outcome, receipt.terminal_at)

            # Check resource ownership before reporting a stale account version.
            resource = (
                self._lock_target(session, command, target_type, subject_id)
                if managed and target_type != "USER_ACCOUNT"
                else None
            )
            # Existing device/disable commands predate the account version field. All
            # other managed actions require the exact version shown at confirmation.
            if managed and subject is not None:
                optional = action in (MANAGED_DEVICE_REVOKED, MANAGED_ACCOUNT_DISABLED)
                if (
                    not optional or command.expected_account_version is not None
                ) and subject.row_version != command.expected_account_version:
                    raise WebAdminError("operation_conflict")

            details: dict[str, object] = {}
            if batch is not None:
                details = select_jobs(session, subject_id, batch, now)
                if batch.digest is None:
                    return details
                terminal_at = now
                outcome = "APPLIED"
            elif action == MANAGED_SESSIONS_REVOKED:
                _revoke_account_sessions(session, subject_id, command.actor.server_instance_id, now)
                terminate_resource_authority(session, subject_id, now, device_sessions_only=True)
                terminal_at = now
                outcome = "APPLIED"
            else:
                target_status = None
                if transition is not None:
                    if subject is None:
                        raise WebAdminError("forbidden")
                    allowed, target_status = transition
                    if subject.status not in allowed:
                        raise WebAdminError("forbidden")
                    target: TargetRow = subject
                else:
                    target = resource or self._lock_target(
                        session, command, target_type, subject_id
                    )
                already_terminal = _terminal(target, now, target_status)
                terminal_at = _terminal_at(target, now, target_status)
                if not already_terminal:
                    if isinstance(target, EnrollmentInvitationRow):
                        target.cancelled_at = now
                    elif isinstance(target, DeviceRow):
                        target.revoked_at = now
                        if managed and target.public_key_thumbprint_sha256 is not None:
                            _remove_managed_device_trust(
                                session, subject_id, target.public_key_thumbprint_sha256, now
                            )
                        for row in session.scalars(
                            select(UserSessionRow)
                            .where(
                                UserSessionRow.user_id == subject_id,
                                UserSessionRow.device_id == command.target_id,
                                UserSessionRow.revoked_at.is_(None),
                            )
                            .with_for_update()
                        ).all():
                            row.revoked_at = now
                        terminate_resource_authority(
                            session,
                            subject_id,
                            now,
                            device_id=command.target_id,
                        )
                    elif isinstance(target, JobRow):
                        _cancel_waiting_job(session, target)
                    elif isinstance(target, UserAccountRow):
                        assert target_status is not None
                        target.status = target_status
                        target.updated_at = now
                        if target_status != "ACTIVE":
                            _revoke_account_sessions(
                                session, subject_id, command.actor.server_instance_id, now
                            )
                            terminate_resource_authority(session, subject_id, now)
                    elif isinstance(target, WebSessionRow):
                        target.revoked_at = now
                    else:
                        target.revoked_at = now
                        terminate_retired_session(session, target, now)
                    terminal_at = now
                outcome = "ALREADY_TERMINAL" if already_terminal else "APPLIED"
            session.add(
                WebTerminalReceiptRow(
                    operation_id=command.operation_id,
                    server_instance_id=command.actor.server_instance_id,
                    user_id=command.actor.user_id,
                    web_session_id=command.actor.web_session_id,
                    token_generation=command.actor.token_generation,
                    token_sha256=web.token_sha256,
                    action=action,
                    target_type=target_type,
                    target_id=command.target_id,
                    reason_code=command.reason_code,
                    request_sha256=command.request_sha256,
                    outcome=outcome,
                    terminal_at=terminal_at,
                    receipt_expires_at=web.absolute_expires_at + timedelta(minutes=5),
                )
            )
            session.add(
                AuditEventRow(
                    occurred_at=now,
                    actor_type="ADMIN",
                    actor_user_id=command.actor.user_id,
                    actor_device_id=None,
                    action=action,
                    target_type=target_type,
                    target_id=command.target_id,
                    request_id=command.operation_id,
                    reason_code=command.reason_code,
                    metadata_sanitized={"outcome": outcome, **details},
                )
            )
            return _result(command.operation_id, outcome, terminal_at)

    def _lock_target(
        self, session: Session, command: AdminCommand, target_type: str, subject_id: UUID
    ) -> TargetRow:
        if target_type == "ENROLLMENT_INVITATION":
            invitation = session.scalar(
                select(EnrollmentInvitationRow)
                .where(
                    EnrollmentInvitationRow.invitation_id == command.target_id,
                    EnrollmentInvitationRow.user_id == command.actor.user_id,
                )
                .with_for_update()
            )
            if invitation is not None:
                return invitation
        elif target_type == "DEVICE":
            device = session.scalar(
                select(DeviceRow)
                .where(
                    DeviceRow.device_id == command.target_id,
                    DeviceRow.user_id == subject_id,
                )
                .with_for_update()
            )
            if device is not None:
                return device
        elif target_type == "JOB":
            job = session.get(JobRow, command.target_id, with_for_update=True)
            if (
                job is not None
                and job.job_type in QUEUE_CANCELLABLE_TYPES
                and job.schema_version == 1
                and job.user_id == subject_id
            ):
                if (
                    job.state not in ("QUEUED", "RETRY_WAIT")
                    or job.row_version != command.expected_job_version
                    or job.cancel_requested_at is not None
                    or unclosed_jobs(session, [job.job_id])
                ):
                    raise WebAdminError("operation_conflict")
                return job
        elif target_type == "USER_SESSION":
            user_session = session.scalar(
                select(UserSessionRow)
                .where(
                    UserSessionRow.session_id == command.target_id,
                    UserSessionRow.user_id == subject_id,
                )
                .with_for_update()
            )
            if user_session is not None:
                return user_session
        elif target_type == "WEB_SESSION":
            browser_session = session.scalar(
                select(WebSessionRow)
                .where(
                    WebSessionRow.web_session_id == command.target_id,
                    WebSessionRow.user_id == subject_id,
                    WebSessionRow.server_instance_id == command.actor.server_instance_id,
                )
                .with_for_update()
            )
            if browser_session is not None:
                return browser_session
        raise WebAdminError("forbidden")


type TargetRow = (
    EnrollmentInvitationRow | DeviceRow | UserSessionRow | WebSessionRow | UserAccountRow | JobRow
)


def _sole_active_owner(session: Session, actor_id: UUID) -> bool:
    owners = session.scalars(
        select(UserAccountRow.user_id)
        .where(
            UserAccountRow.role == AccountRole.OWNER.value,
            UserAccountRow.status == "ACTIVE",
            UserAccountRow.deleted_at.is_(None),
        )
        .limit(2)
    ).all()
    return owners == [actor_id]


def _cancel_waiting_job(session: Session, job: JobRow) -> None:
    dependent = session.scalar(
        select(JobDependencyRow.job_id)
        .join(JobRow, JobRow.job_id == JobDependencyRow.job_id)
        .where(
            JobDependencyRow.depends_on_job_id == job.job_id,
            JobDependencyRow.dependency_policy == "REQUIRE_SUCCESS",
            JobRow.state.in_(("QUEUED", "RETRY_WAIT", "RUNNING", "PAUSED")),
        )
        .limit(1)
    )
    if dependent is not None or not PostgresJobRepository(session).cancel_waiting_job(
        job_id=job.job_id, owner_user_id=job.user_id
    ):
        raise WebAdminError("operation_conflict")


def _remove_managed_device_trust(
    session: Session, user_id: UUID, thumbprint: bytes, now: datetime
) -> None:
    trust = session.get(TrustedDeviceKeyRow, (user_id, thumbprint), with_for_update=True)
    if trust is not None and trust.removed_at is None:
        trust.removed_at = now
        trust.revision += 1
    challenge = TrustedDeviceReenrollmentChallengeRow
    session.execute(
        update(challenge)
        .where(
            challenge.user_id == user_id,
            challenge.device_key_thumbprint_sha256 == thumbprint,
            challenge.consumed_at.is_(None),
        )
        .values(consumed_at=now)
    )


def _revoke_account_sessions(
    session: Session, user_id: UUID, server_id: UUID, now: datetime
) -> None:
    session.execute(
        update(UserSessionRow)
        .where(UserSessionRow.user_id == user_id, UserSessionRow.revoked_at.is_(None))
        .values(revoked_at=now)
    )
    session.execute(
        update(WebSessionRow)
        .where(
            WebSessionRow.user_id == user_id,
            WebSessionRow.server_instance_id == server_id,
            WebSessionRow.revoked_at.is_(None),
        )
        .values(revoked_at=now)
    )


def _terminal(row: TargetRow, now: datetime, target_status: str | None) -> bool:
    if isinstance(row, JobRow):
        return JobState(row.state).is_terminal
    if isinstance(row, UserAccountRow):
        return row.status == target_status
    if isinstance(row, EnrollmentInvitationRow):
        return row.cancelled_at is not None or row.consumed_at is not None or row.expires_at <= now
    return row.revoked_at is not None


def _terminal_at(row: TargetRow, now: datetime, target_status: str | None) -> datetime:
    if isinstance(row, JobRow):
        return row.completed_at or now
    if isinstance(row, UserAccountRow):
        return row.updated_at if row.status == target_status else now
    if isinstance(row, EnrollmentInvitationRow):
        return (
            row.cancelled_at
            or row.consumed_at
            or (row.expires_at if row.expires_at <= now else now)
        )
    return row.revoked_at or now


def _result(operation_id: UUID, outcome: str, terminal_at: datetime) -> dict[str, object]:
    return {
        "operation_id": str(operation_id),
        "outcome": outcome,
        "terminal_at": terminal_at.isoformat(),
    }


__all__ = ("SqlAlchemyAdminCommandRepository",)
