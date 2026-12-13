"""Explicit owner-scoped maintenance of inferred moods. Never run from a periodic sweep."""

from typing import Literal
from uuid import UUID

from sqlalchemy import select
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models import JobRow, LibraryEntryRow, UserTrackRefRow
from autplay.adapters.postgresql.models.account import UserAccountRow
from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application.metadata_publication import publish_mood_revision
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.application.track_metadata import TrackMetadataService
from autplay.application.vault_uploads import VaultNotFoundError
from autplay.domain.track_metadata import AUDIO_MOOD_VERSION

Action = Literal["withdraw", "restore", "refresh"]


def maintain_moods(
    session: Session,
    owner: UUID,
    refs: list[UUID],
    *,
    version: int,
    action: Action,
    apply: bool = False,
) -> dict[str, int]:
    """Preview or apply one explicit batch, without rewriting revision history."""
    if not 1 <= len(refs) <= 100 or len(set(refs)) != len(refs):
        raise ValueError("Supply 1 to 100 distinct track references")
    if action not in ("withdraw", "restore", "refresh"):
        raise ValueError("Invalid mood maintenance action")
    if type(version) is not int or not 1 <= version <= AUDIO_MOOD_VERSION:
        raise ValueError("Unknown mood version")
    if action != "withdraw" and version != AUDIO_MOOD_VERSION:
        raise ValueError("Only the current analysis version may be restored or requested")
    if apply:
        _acquire_sync_owner_publish_lock(session, owner)
    entries = select(LibraryEntryRow).where(
        LibraryEntryRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
        LibraryEntryRow.user_id == owner,
        LibraryEntryRow.removed_at.is_(None),
    )
    vault = entries.where(LibraryEntryRow.availability_status == "VAULT").exists()
    query = (
        select(UserTrackRefRow, TrackMetadataRow, vault)
        .join(UserAccountRow, UserAccountRow.user_id == UserTrackRefRow.user_id)
        .join(
            TrackMetadataRow,
            TrackMetadataRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
        )
        .where(
            UserAccountRow.status == "ACTIVE",
            UserAccountRow.deleted_at.is_(None),
            UserTrackRefRow.user_id == owner,
            UserTrackRefRow.user_track_ref_id.in_(refs),
            UserTrackRefRow.deleted_at.is_(None),
            entries.exists(),
        )
        .order_by(UserTrackRefRow.user_track_ref_id)
        .execution_options(populate_existing=True)
    )
    if apply:
        query = query.with_for_update(of=TrackMetadataRow)
    rows = session.execute(query).all()
    counts = dict(
        unavailable=len(refs) - len(rows), busy=0, protected=0, unchanged=0, eligible=0, applied=0
    )
    for ref, row, in_vault in rows:
        doc = row.document
        proof = doc.get("provenance", {}).get("moods", {})
        if (
            doc.get("fields", {}).get("moods")
            or proof.get("locked")
            or proof.get("source") == "USER"
        ):
            counts["protected"] += 1
            continue
        job = session.get(JobRow, row.job_id, populate_existing=True) if row.job_id else None
        if (
            row.state in {"QUEUED", "RETRY"}
            or doc.get("acquisition_refresh_pending")
            or doc.get("pending_acquisition_id")
            or (job and job.state not in {"COMPLETED", "CANCELLED", "FAILED"})
        ):
            counts["busy"] += 1
            continue
        hidden = set(doc.get("withdrawn_mood_versions") or ())
        if action == "restore" and version not in hidden:
            counts["unchanged"] += 1
            continue
        if action == "refresh" or (action == "restore" and doc.get("audio_variant_id")):
            if not in_vault:
                counts["unavailable"] += 1
                continue
            try:
                variant = PostgresVaultRuntime(session).resolve_owner_playback_variant(
                    owner, ref.user_track_ref_id
                )
            except VaultNotFoundError:
                counts["unavailable"] += 1
                continue
            same_audio = doc.get("audio_variant_id") == str(variant)
            if action == "restore" and not same_audio:
                # The normal sweep must first reconcile the changed recording.
                counts["unavailable"] += 1
                continue
            if action == "refresh" and (
                version in hidden
                or (
                    doc.get("audio_mood_version") == version
                    and same_audio
                    and "audio_moods_v1" in doc
                )
            ):
                counts["unchanged"] += 1
                continue
        if action == "withdraw":
            sources = doc.get("catalogue_moods_v1") or {}
            if version in hidden or (
                doc.get("audio_mood_version") != version
                and not any(item.get("version") == version for item in sources.values())
            ):
                counts["unchanged"] += 1
                continue
            hidden.add(version)
        elif action == "restore":
            hidden.remove(version)

        counts["eligible"] += 1
        if not apply:
            continue
        if action == "refresh":
            TrackMetadataService._enqueue(session, ref, row, doc.get("selection"))
            row.document = {**row.document, "mood_analysis_generation": row.generation}
        else:
            row.document = {**doc, "withdrawn_mood_versions": sorted(hidden)}
        publish_mood_revision(session, ref, row)
        counts["applied"] += 1
    return counts
