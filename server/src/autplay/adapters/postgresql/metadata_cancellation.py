"""Fence all generations when a track leaves its owner's library."""

from uuid import UUID

from sqlalchemy import ColumnElement, String, cast, exists, select, true
from sqlalchemy.orm import Session

from .jobs_runtime import PostgresJobRepository
from .models import JobRow, LibraryEntryRow, UserTrackRefRow


def live_metadata_ref() -> ColumnElement[bool]:
    return UserTrackRefRow.deleted_at.is_(None) & exists().where(
        LibraryEntryRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
        LibraryEntryRow.user_id == UserTrackRefRow.user_id,
        LibraryEntryRow.removed_at.is_(None),
    )


def _pending_metadata() -> ColumnElement[bool]:
    return (
        (JobRow.job_type == "music.metadata.enrich")
        & (JobRow.schema_version == 1)
        & JobRow.idempotency_key.is_not(None)
        & JobRow.cancel_requested_at.is_(None)
        & JobRow.state.in_(("QUEUED", "RETRY_WAIT", "PAUSED", "RUNNING"))
    )


def removed_metadata_targets(session: Session, owner: UUID | None) -> list[tuple[UUID, UUID]]:
    """Also pick up pending jobs left behind by a deletion on an older server."""
    ref = cast(UserTrackRefRow.user_track_ref_id, String)
    targets = session.execute(
        select(UserTrackRefRow.user_id, UserTrackRefRow.user_track_ref_id)
        .join(
            JobRow,
            (JobRow.user_id == UserTrackRefRow.user_id)
            & (JobRow.idempotency_scope == "metadata:" + ref),
        )
        .where(
            _pending_metadata(),
            JobRow.payload["user_track_ref_id"].astext == ref,
            true() if owner is None else UserTrackRefRow.user_id == owner,
            ~live_metadata_ref(),
        )
        .limit(100)
    )
    return list(dict.fromkeys((user_id, ref_id) for user_id, ref_id in targets))


def cancel_removed_metadata(session: Session, owner: UUID, ref_id: UUID) -> None:
    """Check under the owner lock after removal or before restoring the entry."""
    live = session.scalar(
        select(UserTrackRefRow.user_track_ref_id).where(
            UserTrackRefRow.user_id == owner,
            UserTrackRefRow.user_track_ref_id == ref_id,
            live_metadata_ref(),
        )
    )
    if live is not None:
        return

    # A refresh can supersede an earlier job while its provider is still running.
    # Use the indexed scope shared by all generations, not just the current pointer.
    jobs = session.scalars(
        select(JobRow.job_id)
        .where(
            _pending_metadata(),
            JobRow.idempotency_scope == f"metadata:{ref_id}",
            JobRow.user_id == owner,
            JobRow.payload["user_track_ref_id"].astext == str(ref_id),
        )
        .order_by(JobRow.job_id)
    ).all()
    repository = PostgresJobRepository(session)
    for job_id in jobs:
        repository.request_cancel_for_owner(job_id=job_id, owner_user_id=owner)
