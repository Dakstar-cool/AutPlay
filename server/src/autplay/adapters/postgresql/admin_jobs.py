"""Account-scoped job diagnostics and transaction-local, guarded batch operations."""

from __future__ import annotations

import hashlib
from collections import defaultdict
from datetime import datetime
from math import ceil
from uuid import UUID

from sqlalchemy import Integer, func, literal_column, or_, select
from sqlalchemy.orm import Session, aliased, defer

from autplay.adapters.postgresql.dispatch_limits import JOB_CLASS_SQL
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models.discovery import (
    AcquisitionAttemptRow,
    DiscoveryCandidateRow,
)
from autplay.adapters.postgresql.models.jobs import JobDependencyRow, JobRow
from autplay.adapters.postgresql.models.resource_admission import ResourceAdmissionRow
from autplay.application.acquisition_progress import receipt
from autplay.domain.admin_commands import QUEUE_CANCELLABLE_TYPES, JobSelection
from autplay.domain.admin_views import AdminJobItem, AdminPage
from autplay.domain.jobs import CancelRequestResult
from autplay.domain.web_admin import WebAdminError

_PENDING = ("QUEUED", "RETRY_WAIT", "PAUSED", "RUNNING")
_STAGES = {"DOWNLOADING", "UPLOADING", "PROCESSING", "RESOURCE_WAIT"}
_AUTOMATIC = {
    "music.popular-release.track",
    "music.personal-release.track",
    "music.preservation.original",
}
_ERRORS = {
    "provider_timeout": "timeout",
    "provider_unavailable": "provider",
    "source_unavailable": "provider",
    "resource_unavailable": "resource",
    "lease_expired": "lease",
    "access_denied": "authority",
    "authorization_revoked": "authority",
    "not_found": "missing",
}


def _source(kind: str, tier: int, origin: str | None) -> str:
    if kind in _AUTOMATIC or origin == "AUTOMATIC":
        return "automatic"
    if origin == "MANUAL" or tier == 1:
        return "manual"
    if tier == 2:
        return "bulk"
    if kind == "music.metadata.enrich":
        return "manual_metadata" if tier == 3 else "enrichment"
    if kind == "audio.standard_analysis":
        return "analysis"
    if kind.startswith(("music.playlist.", "music.collection.")):
        return "collection"
    return "unknown"


def _dependencies(session: Session, ids: list[UUID]) -> tuple[set[UUID], set[UUID]]:
    dep = JobDependencyRow
    required = set(
        session.scalars(
            select(dep.depends_on_job_id)
            .join(JobRow, JobRow.job_id == dep.job_id)
            .where(
                dep.depends_on_job_id.in_(ids),
                dep.dependency_policy == "REQUIRE_SUCCESS",
                JobRow.state.in_(_PENDING),
            )
            .distinct()
        )
    )
    waiting = set(
        session.scalars(
            select(dep.job_id)
            .join(JobRow, JobRow.job_id == dep.depends_on_job_id)
            .where(
                dep.job_id.in_(ids),
                or_(
                    (dep.dependency_policy == "REQUIRE_SUCCESS") & (JobRow.state != "COMPLETED"),
                    (dep.dependency_policy == "REQUIRE_TERMINAL") & JobRow.state.in_(_PENDING),
                ),
            )
            .distinct()
        )
    )
    return required, waiting


def _action(job: JobRow, required: set[UUID], waiting: set[UUID]) -> str | None:
    # Operations with their own lifecycle must go through their domain command.
    if job.schema_version != 1 or job.job_type not in QUEUE_CANCELLABLE_TYPES:
        return None
    if job.cancel_requested_at is not None:
        return None
    if job.state == "FAILED":
        return "dependency" if job.job_id in waiting else "retry"
    if job.state in _PENDING:
        return "dependency" if job.job_id in required else "cancel"
    return None


def _rates(session: Session, owner: UUID, kinds: set[str]) -> dict[str, float]:
    """Pool completed work and elapsed seconds for the same owner, kind and schema."""
    if not kinds:
        return {}
    j = JobRow
    rows = session.execute(
        select(j.job_type, j.progress_total, j.started_at, j.completed_at)
        .where(
            j.user_id == owner,
            j.job_type.in_(kinds),
            j.schema_version == 1,
            j.state == "COMPLETED",
            j.progress_total > 0,
            j.progress_current == j.progress_total,
            j.completed_at > j.started_at,
        )
        .order_by(j.job_id.desc())
        .limit(200)
    )
    units: dict[str, int] = defaultdict(int)
    seconds: dict[str, float] = defaultdict(float)
    counts: dict[str, int] = defaultdict(int)
    for kind, total, start, end in rows:
        if start is not None and end is not None and total is not None:
            units[kind] += total
            seconds[kind] += (end - start).total_seconds()
            counts[kind] += 1
    return {k: units[k] / seconds[k] for k, n in counts.items() if n >= 2 and seconds[k] > 0}


def _details(
    job: JobRow,
    tier: int,
    source: str,
    now: datetime,
    rate: float | None,
    required: set[UUID],
    waiting: set[UUID],
) -> AdminJobItem:
    data = receipt(job, now)
    state = job.state
    current, total = job.progress_current, job.progress_total
    stage = data.get("stage")
    stage = stage.lower() if isinstance(stage, str) and stage in _STAGES else "work"
    last = job.completed_at if state in ("FAILED", "CANCELLED", "COMPLETED") else None
    if state == "RUNNING":
        checkpoint = job.checkpoint if isinstance(job.checkpoint, dict) else {}
        if checkpoint.get("checkpoint_attempt", job.attempt_count) == job.attempt_count:
            stamp = data.get("checkpoint_at")
            if isinstance(stamp, str):
                try:
                    value = datetime.fromisoformat(stamp)
                    if value.tzinfo and job.created_at <= value <= now:
                        last = value
                except ValueError:
                    pass
        else:
            stage = "work"
        if last is None and not current:
            last = job.started_at
    else:
        last = last or job.updated_at
    idle = max(0, int((now - last).total_seconds())) if last else None
    eta = None
    check = None
    reason = None
    if state == "FAILED":
        status = "failed"
        reason = _ERRORS.get((job.error_code or "").lower(), "failed")
    elif state == "PAUSED":
        status = "paused"
        reason = "paused"
    elif state in ("CANCELLED", "COMPLETED"):
        status = state.lower()
    elif state == "RUNNING":
        status = "active"
        check = job.lease_deadline
        if data["state"] == "CANCELLING":
            reason = "cancelling"
        elif data["state"] == "RECOVERY_PENDING":
            reason = "lease"
        elif data.get("review"):
            reason = "stalled"
        elif total and current is not None and total > current and rate and job.schema_version == 1:
            eta = ceil((total - current) / rate)
        else:
            reason = "no_rate" if total and current is not None and total > current else "no_size"
    elif job.job_id in waiting:
        status, reason = "deferred", "dependency"
    elif job.scheduled_at > now or (
        job.resource_waiting and not (job.resource_wake_until and job.resource_wake_until > now)
    ):
        status = "deferred"
        check = job.scheduled_at if job.scheduled_at > now else None
        reason = "resource" if job.resource_waiting else "schedule"
    else:
        status, reason = "ready", "worker"
    if state in ("FAILED", "PAUSED") or reason in ("lease", "stalled"):
        group = "attention"
    elif source in ("manual", "bulk", "collection"):
        group = "manual"
    elif source == "automatic":
        group = "automatic"
    else:
        group = "maintenance"
    if reason == "cancelling":
        stage = "cancelling"
    elif state != "RUNNING" and (stage == "work" or state in ("COMPLETED", "CANCELLED")):
        stage = status
    return AdminJobItem(
        job.job_id,
        job.job_type,
        state,
        job.created_at,
        current,
        total,
        group=group,
        tier=tier,
        source=source,
        stage=stage,
        status=status,
        idle_seconds=idle,
        attempts=job.attempt_count,
        check_at=check,
        reason=reason,
        eta_seconds=eta,
        command=_action(job, required, waiting),
    )


def jobs_page(
    session: Session, owner: UUID, limit: int, after: UUID | None, hide_completed: bool
) -> AdminPage:
    now = session.scalar(select(func.now()))
    if now is None:
        raise WebAdminError("admin_surface_unavailable")
    j = aliased(JobRow, name="j")
    query = (
        select(j, literal_column(JOB_CLASS_SQL, Integer))
        .options(defer(j.payload), defer(j.error_detail))
        .where(j.user_id == owner)
    )
    if after is not None:
        query = query.where(j.job_id < after)
    if hide_completed:
        query = query.where(j.state.not_in(("CANCELLED", "COMPLETED")))
    rows = session.execute(query.order_by(j.job_id.desc()).limit(limit + 1)).all()
    page = rows[:limit]
    ids = [job.job_id for job, _ in page]
    required, waiting = _dependencies(session, ids)
    rates = _rates(
        session,
        owner,
        {job.job_type for job, _ in page if job.state == "RUNNING" and job.progress_total},
    )
    a = AcquisitionAttemptRow
    origins = {
        key: origin
        for key, origin in session.execute(
            select(a.job_id, a.origin)
            .join(DiscoveryCandidateRow, DiscoveryCandidateRow.candidate_id == a.candidate_id)
            .where(a.job_id.in_(ids), DiscoveryCandidateRow.user_id == owner)
            .distinct(a.job_id)
            .order_by(a.job_id, a.created_at.desc(), a.acquisition_attempt_id.desc())
        )
    }
    items: list[AdminJobItem] = []
    if after is None:
        p = ResourceAdmissionRow
        permits = session.scalars(
            select(p)
            .where(
                p.user_id == owner,
                p.kind == "PLAYBACK",
                or_(
                    (p.state == "ACTIVE") & (p.lease_until > now),
                    (p.state == "WAITING") & (p.waiting_until > now),
                ),
            )
            .order_by(p.created_at.desc())
            .limit(20)
        )
        for permit in permits:
            active = permit.state == "ACTIVE"
            items.append(
                AdminJobItem(
                    permit.operation_id,
                    "playback",
                    "RUNNING" if active else "QUEUED",
                    permit.created_at,
                    None,
                    None,
                    group="playback",
                    tier=0,
                    source="player",
                    stage="playback" if active else "resource_wait",
                    status="active" if active else "deferred",
                    check_at=permit.lease_until if active else permit.waiting_until,
                    reason="stream" if active else "resource",
                )
            )
    for job, tier in page:
        source = _source(job.job_type, tier, origins.get(job.job_id))
        items.append(_details(job, tier, source, now, rates.get(job.job_type), required, waiting))
    return AdminPage(tuple(items), str(page[-1][0].job_id) if len(rows) > limit else None)


def select_jobs(
    session: Session, owner: UUID, selection: JobSelection, now: datetime
) -> dict[str, object]:
    """Lock in UUID order and reject a stale preview before making any change."""
    jobs = list(
        session.scalars(
            select(JobRow)
            .where(JobRow.user_id == owner, JobRow.job_id.in_(selection.ids))
            .order_by(JobRow.job_id)
            .with_for_update()
        )
    )
    if len(jobs) != len(selection.ids):
        raise WebAdminError("forbidden")
    required, waiting = _dependencies(session, [j.job_id for j in jobs])
    actions = [_action(j, required, waiting) for j in jobs]
    snapshot = [
        (j.job_id, j.state, j.attempt_count, j.scheduled_at, j.completed_at, action)
        for j, action in zip(jobs, actions, strict=True)
    ]
    digest = hashlib.sha256(str((owner, selection.mode, snapshot)).encode()).hexdigest()
    count = actions.count(selection.mode)
    dependencies = actions.count("dependency")
    if selection.digest is None:
        return {
            "eligible": count,
            "dependencies": dependencies,
            "skipped": len(jobs) - count - dependencies,
            "digest": digest,
        }
    if not count or digest != selection.digest:
        raise WebAdminError("operation_conflict")
    repo = PostgresJobRepository(session)
    for job, action in zip(jobs, actions, strict=True):
        if action != selection.mode:
            continue
        if action == "cancel":
            if repo.request_cancel_for_owner(job_id=job.job_id, owner_user_id=owner) not in (
                CancelRequestResult.REQUESTED,
                CancelRequestResult.CANCELLED,
            ):
                raise WebAdminError("operation_conflict")
        else:
            # Keep the attempt number, checkpoint, payload and idempotency key.
            job.state = "QUEUED"
            job.scheduled_at = now
            job.completed_at = None
            job.started_at = None
            job.error_code = None
            job.error_detail = None
            job.resource_waiting = False
            job.resource_wake_until = None
    return {"selected": len(jobs), "applied": count, "dependencies": dependencies}
