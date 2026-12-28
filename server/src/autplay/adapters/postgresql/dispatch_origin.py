"""Recover only provable pre-1.1.8 discovery weights, without granting authority."""

from uuid import NAMESPACE_URL, UUID, uuid5

from sqlalchemy import select
from sqlalchemy.orm import Session

from .models.discovery import (
    AcquisitionAttemptRow,
    BulkOperationItemRow,
    BulkOperationRow,
    CandidateActionReceiptRow,
    DiscoveryCandidateRow,
)
from .models.jobs import JobRow
from .models.vault import UploadSessionRow


def _manual_weights(session: Session, owner: UUID, candidate: UUID, attempt: UUID) -> set[int]:
    """The same source authorization may have been used by several different requests."""

    def matches(operation: UUID) -> bool:
        return (
            uuid5(
                NAMESPACE_URL,
                f"autplay:a1c-acquisition-attempt-v1:MANUAL:{owner}:{candidate}:{operation}",
            )
            == attempt
        )

    op, item = BulkOperationRow, BulkOperationItemRow
    found = {
        3 if imported is not None else 2
        for operation, imported in session.execute(
            select(op.start_operation_id, op.import_job_id)
            .join(item, item.bulk_operation_id == op.bulk_operation_id)
            .where(op.user_id == owner, item.candidate_id == candidate)
        )
        if operation is not None and matches(operation)
    }
    receipt = CandidateActionReceiptRow
    for operation in session.scalars(
        select(receipt.operation_id).where(
            receipt.user_id == owner,
            receipt.candidate_id == candidate,
            receipt.action.in_(("SELECT", "RETRY")),
        )
    ):
        if matches(operation):
            found.add(2)
    return found


def recover_origin(session: Session, job_id: UUID, *, apply: bool = False) -> str:
    """Inspect one legacy selection or its waiting ingest. Never rewrite a live lease."""
    job = session.get(JobRow, job_id, with_for_update=apply, populate_existing=True)
    if (
        job is None
        or job.schema_version != 1
        or job.user_id is None
        or job.state not in ("QUEUED", "RETRY_WAIT", "PAUSED")
        or job.cancel_requested_at is not None
        or job.lease_owner is not None
    ):
        return "ineligible"
    owner = job.user_id
    source = job
    child = job.job_type == "vault.ingest"
    if child:
        upload = session.scalar(
            select(UploadSessionRow).where(
                UploadSessionRow.job_id == job_id,
                UploadSessionRow.user_id == owner,
                UploadSessionRow.actor_kind == "PROVIDER",
            )
        )
        if upload is None or job.payload != {"upload_session_id": str(upload.upload_session_id)}:
            return "unknown"
        attempt = session.get(AcquisitionAttemptRow, upload.source_acquisition_attempt_id)
        if (
            attempt is None
            or attempt.candidate_id != upload.source_candidate_id
            or not attempt.job_id
        ):
            return "unknown"
        source = session.get_one(JobRow, attempt.job_id)
    else:
        attempt = session.scalars(
            select(AcquisitionAttemptRow).where(AcquisitionAttemptRow.job_id == job_id)
        ).one_or_none()
    if (
        attempt is None
        or source.job_type != "discovery.acquire"
        or source.schema_version != 1
        or source.user_id != owner
        or source.payload != {"candidate_id": str(attempt.candidate_id)}
    ):
        return "unknown"
    candidate = session.get(DiscoveryCandidateRow, attempt.candidate_id)
    if (
        candidate is None
        or candidate.user_id != owner
        or candidate.current_acquisition_attempt_id != attempt.acquisition_attempt_id
        or candidate.job_id != source.job_id
    ):
        return "unknown"
    if attempt.origin == "AUTOMATIC":
        return "automatic"
    if attempt.origin != "MANUAL" or source.idempotency_key != str(attempt.acquisition_attempt_id):
        return "unknown"
    weights = _manual_weights(
        session, owner, candidate.candidate_id, attempt.acquisition_attempt_id
    )
    if len(weights) != 1:
        return "unknown"
    weight = weights.pop()
    expected = weight - int(child)
    if job.priority == expected:
        return "current"
    if job.priority != 4 - int(child):
        return "conflict"
    if apply:
        job.priority = expected
    return "manual" if weight == 2 else "bulk"
