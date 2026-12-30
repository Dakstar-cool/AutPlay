"""Owner-only requests and sanitized results for the normal CPU job queue."""

from dataclasses import dataclass, fields
from datetime import datetime, timedelta
from typing import cast
from uuid import UUID

from sqlalchemy import func, select, text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import AuditEventRow, JobRow, UserAccountRow
from autplay.adapters.postgresql.models.web_admin import WebSessionRow, WebTerminalReceiptRow
from autplay.application.vault_integrity import (
    VaultAction,
    VaultIntegrityService,
    VaultPlan,
    VaultProgress,
)
from autplay.domain.auth import AccountRole
from autplay.domain.jobs import JobKey
from autplay.domain.web_admin import WebActor, WebAdminError
from autplay.ports.jobs import EnqueueJob

INTEGRITY = JobKey("vault.integrity", 1)
ACTIVE = ("QUEUED", "RUNNING", "RETRY_WAIT", "PAUSED")
ACTIONS = ("VERIFY", "RESTORE", "REINDEX")
REASONS = frozenset(
    {
        "plan_changed",
        "replica_unconfigured",
        "measured_io_required",
        "no_candidates",
        "storage_unavailable",
        "capacity_low",
        "replica_unavailable",
        "replica_root_unavailable",
        "verify_failed",
        "maintenance_busy",
        "authority_lost",
        "interrupted",
        "database",
        "execution_unconfirmed",
    }
)


@dataclass(frozen=True, slots=True)
class IntegrityJob:
    job_id: UUID
    operation_id: UUID
    action: VaultAction
    state: str
    created_at: datetime
    progress: VaultProgress
    cancelling: bool
    error: str | None

    @property
    def active(self) -> bool:
        return self.state in ACTIVE

    @property
    def incomplete(self) -> bool:
        p = self.progress
        return bool(
            p.needs_reindex
            or p.missing
            or p.corrupt
            or p.quarantined
            or p.unavailable
            or p.skipped
            or p.checked != p.total
        )

    def summary(self) -> dict[str, object]:
        return {
            "action": self.action,
            "state": self.state,
            "created_at": self.created_at.isoformat(),
            "counts": {
                field.name: getattr(self.progress, field.name) for field in fields(VaultProgress)
            },
            "cancel_requested": self.cancelling,
            "error": self.error,
        }


def _owner(actor: WebActor) -> None:
    if actor.role is not AccountRole.OWNER:
        raise WebAdminError("forbidden")


def _session(session: Session, actor: WebActor) -> tuple[WebSessionRow, datetime]:
    account = session.get(UserAccountRow, actor.user_id, with_for_update=True)
    web = session.get(WebSessionRow, actor.web_session_id, with_for_update=True)
    now = session.scalar(select(func.clock_timestamp()))
    if (
        account is None
        or account.status != "ACTIVE"
        or account.role != "OWNER"
        or account.deleted_at is not None
        or web is None
        or web.user_id != actor.user_id
        or web.server_instance_id != actor.server_instance_id
        or web.token_generation != actor.token_generation
        or web.revoked_at is not None
        or not isinstance(now, datetime)
        or now
        >= min(
            web.absolute_expires_at,
            web.idle_expires_at,
            web.token_issued_at + timedelta(minutes=15),
        )
    ):
        raise WebAdminError("authentication_required")
    return web, now


def _result(row: JobRow) -> IntegrityJob:
    payload = row.payload if isinstance(row.payload, dict) else {}
    action = payload.get("action")
    if action not in ACTIONS or not row.idempotency_key:
        raise WebAdminError("unavailable")
    counts = row.checkpoint if isinstance(row.checkpoint, dict) else {}
    safe: dict[str, int] = {}
    for field in fields(VaultProgress):
        value = counts.get(field.name, payload.get("total", 0) if field.name == "total" else 0)
        if type(value) is int and value >= 0:
            safe[field.name] = value
    reason = (row.error_code or "").removeprefix("vault.")
    error = (
        (reason if reason in REASONS else "interrupted")
        if row.state in ("FAILED", "RETRY_WAIT")
        else None
    )
    return IntegrityJob(
        row.job_id,
        UUID(row.idempotency_key),
        cast(VaultAction, action),
        row.state,
        row.created_at,
        VaultProgress(**safe),
        row.state in ACTIVE and row.cancel_requested_at is not None,
        error,
    )


class VaultIntegrityJobs:
    def __init__(self, sessions: sessionmaker[Session], service: VaultIntegrityService) -> None:
        self.sessions, self.service = sessions, service

    def preview(self, actor: WebActor, action: VaultAction) -> VaultPlan:
        _owner(actor)
        return self.service.preview(action)

    def recent(self, actor: WebActor, *, operation: UUID | None = None) -> tuple[IntegrityJob, ...]:
        _owner(actor)
        with self.sessions() as session:
            query = select(JobRow).where(
                JobRow.job_type == INTEGRITY.job_type,
                JobRow.schema_version == 1,
                JobRow.user_id == actor.user_id,
                JobRow.idempotency_scope == f"vault.integrity:{actor.user_id}",
            )
            if operation is not None:
                # The cancellation receipt points at the same operation as the original request.
                receipt = session.get(WebTerminalReceiptRow, operation)
                if (
                    receipt is not None
                    and receipt.user_id == actor.user_id
                    and receipt.server_instance_id == actor.server_instance_id
                    and receipt.action == "web.vault_cancel"
                ):
                    query = query.where(JobRow.job_id == receipt.target_id)
                else:
                    query = query.where(JobRow.idempotency_key == str(operation))
            return tuple(
                _result(row)
                for row in session.scalars(
                    query.order_by(JobRow.created_at.desc(), JobRow.job_id.desc()).limit(5)
                )
            )

    def request(
        self, actor: WebActor, *, operation: UUID, action: str, revision: str, digest: bytes
    ) -> None:
        _owner(actor)
        if action not in (*ACTIONS, "CANCEL"):
            raise WebAdminError("forbidden")
        # A separate, read-only snapshot keeps a possibly large scan outside session locks.
        plan = self.preview(actor, cast(VaultAction, action)) if action != "CANCEL" else None
        event = f"web.vault_{action.lower()}"
        with self.sessions.begin() as session:
            session.execute(
                text("SELECT pg_advisory_xact_lock(hashtextextended('autplay.vault.integrity',0))")
            )
            web, now = _session(session, actor)
            existing = session.get(WebTerminalReceiptRow, operation, with_for_update=True)
            if existing is not None:
                if (
                    existing.action != event
                    or existing.user_id != actor.user_id
                    or existing.server_instance_id != actor.server_instance_id
                    or existing.web_session_id != actor.web_session_id
                    or existing.token_generation != actor.token_generation
                    or existing.request_sha256 != digest
                    or existing.outcome != "APPLIED"
                ):
                    raise WebAdminError("operation_conflict")
                return
            repository = PostgresJobRepository(session)
            if plan is None:
                job_id = UUID(revision)
                job = session.get(JobRow, job_id, with_for_update=True)
                if (
                    job is None
                    or job.job_type != INTEGRITY.job_type
                    or job.schema_version != 1
                    or job.user_id != actor.user_id
                    or job.state not in ACTIVE
                    or job.cancel_requested_at is not None
                ):
                    raise WebAdminError("operation_conflict")
                repository.request_cancel_for_owner(job_id=job_id, owner_user_id=actor.user_id)
            else:
                if plan.reason or plan.revision != revision:
                    raise WebAdminError("vault.plan_changed")
                if session.scalar(
                    select(JobRow.job_id)
                    .where(JobRow.job_type == INTEGRITY.job_type, JobRow.state.in_(ACTIVE))
                    .limit(1)
                ):
                    raise WebAdminError("vault.maintenance_busy")
                result = repository.enqueue(
                    EnqueueJob(
                        key=INTEGRITY,
                        user_id=actor.user_id,
                        priority=4,
                        payload={"action": action, "revision": revision, "total": plan.total},
                        idempotency_scope=f"vault.integrity:{actor.user_id}",
                        idempotency_key=str(operation),
                    )
                )
                if result.replayed:
                    raise WebAdminError("operation_conflict")
                job_id = result.job_id
            session.add(
                WebTerminalReceiptRow(
                    operation_id=operation,
                    server_instance_id=actor.server_instance_id,
                    user_id=actor.user_id,
                    web_session_id=actor.web_session_id,
                    token_generation=actor.token_generation,
                    token_sha256=web.token_sha256,
                    action=event,
                    target_type="JOB",
                    target_id=job_id,
                    request_sha256=digest,
                    outcome="APPLIED",
                    terminal_at=now,
                    receipt_expires_at=web.absolute_expires_at + timedelta(minutes=5),
                )
            )
            session.add(
                AuditEventRow(
                    occurred_at=now,
                    actor_type="ADMIN",
                    actor_user_id=actor.user_id,
                    action=event,
                    target_type="JOB",
                    target_id=job_id,
                    request_id=operation,
                    metadata_sanitized={"outcome": "APPLIED"},
                )
            )
