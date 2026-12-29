"""Owner-scoped acquisition receipts. Polling never renews a lease or restarts work."""

from datetime import UTC, datetime
from typing import Any
from uuid import UUID

from sqlalchemy import func, select, update
from sqlalchemy.orm import Session

from autplay.adapters.filesystem.provider_child import PROVIDER_COMMAND_SECONDS
from autplay.adapters.postgresql.internet_ingest_authority import consumers_withdrawn
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import JobRow, UploadSessionRow
from autplay.adapters.postgresql.models.internet_music import InternetAcquisitionRow
from autplay.adapters.postgresql.models.resource_admission import (
    ResourceAdmissionRow,
    ResourceIoExecutionRow,
)
from autplay.adapters.postgresql.resource_limits import lock_resource_admission
from autplay.application.job_worker import JobExecutionContext
from autplay.application.music_library import MusicError
from autplay.application.subscription_release import withdraw_pending_follow
from autplay.domain.jobs import CancelRequestResult, JobLease, JsonValue

CHECK_SECONDS = 30
_TERMINAL = {"COMPLETED", "FAILED", "CANCELLED"}


class AcquisitionProgress:
    def __init__(self, context: JobExecutionContext, lease: JobLease) -> None:
        self.context = context
        self.data = dict(lease.checkpoint or {})
        self.data.pop("catalogue_consumers", None)
        self.data.pop("follow_until", None)

    def save(self, stage: str, *, offset: int | None = None, total: int | None = None) -> None:
        now = datetime.now(UTC).isoformat()
        changed = self.data.get("stage") != stage
        if changed:
            self.data.update(stage=stage, stage_changed_at=now)
        previous = self.data.get("accepted_bytes")
        if offset is not None and (not isinstance(previous, int) or offset > previous):
            self.data.update(accepted_bytes=offset, last_byte_at=now, total_bytes=total)
        elif not changed:
            return
        self.data["checkpoint_at"] = now
        self.data["checkpoint_attempt"] = self.context.fence.attempt_no
        self.context.checkpoint(self.data, progress_current=offset, progress_total=total)


def receipt(job: JobRow, now: datetime) -> dict[str, Any]:
    data = job.checkpoint if isinstance(job.checkpoint, dict) else {}
    state = job.state
    if state == "RUNNING":
        if job.cancel_requested_at is not None:
            state = "CANCELLING"
        elif not job.lease_deadline or job.lease_deadline <= now:
            state = "RECOVERY_PENDING"
    elif state == "RETRY_WAIT" and job.resource_waiting:
        state = "RESOURCE_WAIT"
    result: dict[str, Any] = {
        "state": state,
        "attempt": job.attempt_count,
        "heartbeat_at": job.heartbeat_at.isoformat() if job.heartbeat_at else None,
        "retry_at": job.scheduled_at.isoformat() if state == "RETRY_WAIT" else None,
        "check_seconds": CHECK_SECONDS,
    }
    for key in (
        "stage",
        "stage_changed_at",
        "last_byte_at",
        "checkpoint_at",
        "accepted_bytes",
        "total_bytes",
    ):
        if isinstance(data.get(key), (int, str)):
            result[key] = data[key]
    # Only flag measured, bounded stages. Long imports and source waits have no idle clock.
    if (
        state == "RUNNING"
        and result.get("stage") in ("DOWNLOADING", "UPLOADING")
        and data.get("checkpoint_attempt", job.attempt_count) == job.attempt_count
    ):
        since = result.get("checkpoint_at")
        if isinstance(since, str):
            try:
                age = (now - datetime.fromisoformat(since)).total_seconds()
            except TypeError, ValueError:
                return result
            total = result.get("total_bytes")
            grace = CHECK_SECONDS
            if result["stage"] == "UPLOADING" and isinstance(total, int):
                grace += min(120, max(0, total) // (16 * 1024 * 1024))
            if age > PROVIDER_COMMAND_SECONDS + grace:
                result["review"] = "progress_overdue"
    return result


def linked_ingest(session: Session, row: InternetAcquisitionRow) -> JobRow | None:
    if row.upload_id is None:
        return None
    upload = session.get(UploadSessionRow, row.upload_id)
    if (
        upload is None
        or upload.user_id != row.user_id
        or not upload.job_id
        or upload.source_internet_acquisition_id not in {None, row.acquisition_id}
    ):
        return None
    job = session.get(JobRow, upload.job_id)
    if (
        job is not None
        and job.job_type == "vault.ingest"
        and job.user_id == row.user_id
        and isinstance(job.payload, dict)
        and job.payload.get("upload_session_id") == str(row.upload_id)
    ):
        return job
    return None


def reconcile(session: Session, row: InternetAcquisitionRow, result: dict[str, Any]) -> None:
    parent = session.get(JobRow, row.job_id)
    if parent is None or parent.user_id != row.user_id:
        result.update(state="FAILED", error_code="music_acquisition_not_found")
        return
    child = linked_ingest(session, row)
    now = datetime.now(UTC)
    failed = next((j for j in (parent, child) if j and j.state in {"FAILED", "CANCELLED"}), None)
    current = failed or (child if child and child.state not in _TERMINAL else parent)
    result["progress"] = receipt(current, now)
    result["progress"]["parent_state"] = parent.state
    if child:
        result["progress"]["ingest_state"] = child.state
    if consumers_withdrawn(parent):
        result.update(state="FAILED", error_code="music_acquisition_cancelled")
    elif failed or row.state == "FAILED":
        code = (
            "music_acquisition_cancelled"
            if failed and failed.state == "CANCELLED"
            else row.error_code or "music_acquisition_failed"
        )
        result.update(state="FAILED", error_code=code)
    elif current.state == "COMPLETED":
        # Neither a finished provider nor an old phase label is a Vault receipt.
        result.update(state="FAILED", error_code="music_publication_missing")


def register_consumer(
    session: Session,
    row: InternetAcquisitionRow,
    operation: UUID | str | None,
    *,
    new: bool = False,
    manual: bool = False,
    approved_until: datetime | None = None,
) -> None:
    if row.state in {"READY", "FAILED"}:
        return
    job = session.get_one(JobRow, row.job_id, with_for_update=True, populate_existing=True)
    if (
        job.user_id != row.user_id
        or job.state == "CANCELLED"
        or job.cancel_requested_at
        or consumers_withdrawn(job)
    ):
        raise MusicError("music_search_expired", "Search again to refresh the results.", 409)
    target = 2 if manual else 3
    if (
        job.job_type == "music.internet.acquire"
        and job.priority in (3, 4)
        and target < job.priority
        and not isinstance(operation, str)
    ):
        job.priority = target
        child = linked_ingest(session, row)
        if child and child.state in {"QUEUED", "RETRY_WAIT"} and child.priority in (2, 3):
            child.priority = min(child.priority, target - 1)
    data: dict[str, JsonValue] = dict(job.checkpoint) if isinstance(job.checkpoint, dict) else {}
    recipients = data.get("catalogue_consumers")
    # Absence means direct or legacy use. Never infer exclusive ownership for such jobs.
    if operation is None:
        if recipients is not None:
            data.pop("catalogue_consumers")
            data.pop("follow_until", None)
            job.checkpoint = data
    elif new or isinstance(recipients, list):
        owners = [str(x) for x in recipients] if isinstance(recipients, list) else []
        if str(operation) not in owners:
            owners.append(str(operation))
            data["catalogue_consumers"] = list(owners)
        if isinstance(operation, str):
            if approved_until is None:
                raise MusicError("release_not_authorized", "Release unavailable.", 403)
            deadlines = data.get("follow_until")
            data["follow_until"] = {
                **(deadlines if isinstance(deadlines, dict) else {}),
                operation: int(approved_until.timestamp() * 1000),
            }
        job.checkpoint = data


def cancel_consumers(
    session: Session, owner: UUID, operation: UUID | str, identities: set[UUID]
) -> list[str]:
    # A caller may have lost the selection response before recording its acquisition id.
    lock_resource_admission(session)
    jobs = session.execute(
        select(JobRow, InternetAcquisitionRow.user_track_ref_id)
        .join(InternetAcquisitionRow, InternetAcquisitionRow.job_id == JobRow.job_id)
        .where(
            InternetAcquisitionRow.user_id == owner,
            JobRow.user_id == owner,
            (
                InternetAcquisitionRow.acquisition_id.in_(identities)
                | (
                    JobRow.checkpoint["catalogue_consumers"].contains([str(operation)])
                    # A completed provider may still have an unpublished Vault child.
                    & (
                        JobRow.state.not_in(_TERMINAL)
                        | (
                            (JobRow.state == "COMPLETED")
                            & (InternetAcquisitionRow.state == "PROCESSING")
                        )
                    )
                )
            ),
            JobRow.job_type == "music.internet.acquire",
            InternetAcquisitionRow.state != "READY",
        )
        .order_by(JobRow.job_id)
        .with_for_update(of=JobRow)
    ).all()
    waiting = []
    for job, ref_id in jobs:
        data = dict(job.checkpoint) if isinstance(job.checkpoint, dict) else {}
        recipients = data.get("catalogue_consumers")
        if not isinstance(recipients, list) or str(operation) not in recipients:
            continue
        remaining = [key for key in recipients if key != str(operation)]
        data["catalogue_consumers"] = remaining
        deadlines = data.get("follow_until")
        if isinstance(deadlines, dict):
            data["follow_until"] = {k: v for k, v in deadlines.items() if k in remaining}
        job.checkpoint = data
        if remaining:
            continue
        if (
            isinstance(operation, str)
            and operation.startswith("follow:")
            and job.priority == 4
            and ref_id is not None
        ):
            withdraw_pending_follow(session, owner, ref_id)
        session.flush()
        result = PostgresJobRepository(session).request_cancel_for_owner(
            job_id=job.job_id, owner_user_id=owner
        )
        if result is CancelRequestResult.REQUESTED:
            # Cancellation revokes the worker's authority to yield its own activation.
            # The admission and job locks protect this attempt. Open permits and
            # unconfirmed processes still charge capacity independently until drained.
            row = ResourceAdmissionRow
            session.execute(
                update(row)
                .where(
                    row.user_id == owner,
                    row.resource_type == "INTERNET_ACQUISITION",
                    row.job_id == job.job_id,
                    row.job_worker_id == job.lease_owner,
                    row.job_attempt == job.attempt_count,
                    row.state == "ACTIVE",
                )
                .values(
                    state="EXPIRED",
                    terminal_at=func.statement_timestamp(),
                    updated_at=func.statement_timestamp(),
                )
            )
        waiting.append(str(job.job_id))
    return waiting


def cancellation_pending(session: Session, owner: UUID, waiting: list[str]) -> bool:
    if not waiting:
        return False
    ids = [UUID(key) for key in waiting]
    if session.scalar(
        select(JobRow.job_id)
        .where(JobRow.job_id.in_(ids), JobRow.user_id == owner, JobRow.state.not_in(_TERMINAL))
        .limit(1)
    ):
        return True
    if session.scalar(
        select(ResourceAdmissionRow.operation_id)
        .join(
            ResourceIoExecutionRow,
            ResourceIoExecutionRow.operation_id == ResourceAdmissionRow.operation_id,
        )
        .where(
            ResourceAdmissionRow.user_id == owner,
            ResourceAdmissionRow.job_id.in_(ids),
            ResourceIoExecutionRow.closed_at.is_(None),
        )
        .limit(1)
    ):
        return True
    for row in session.scalars(
        select(InternetAcquisitionRow).where(
            InternetAcquisitionRow.user_id == owner,
            InternetAcquisitionRow.job_id.in_(ids),
            InternetAcquisitionRow.upload_id.is_not(None),
        )
    ):
        child = linked_ingest(session, row)
        if child and child.state not in _TERMINAL:
            return True
    return False
