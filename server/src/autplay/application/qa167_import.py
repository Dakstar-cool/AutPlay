"""Bounded owner-only publication of verified QA167 scores. Each batch is atomic."""

from collections import Counter
from typing import Any
from uuid import UUID

from sqlalchemy import select, text
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models import UserTrackRefRow
from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.application.metadata_publication import publish_mood_revision
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.domain.qa167 import MODEL, projected_qa167

# Same reachability as OWNER_AUDIO, additionally restricted to the exact active
# Vault entry and bytes. Lock the canonical mapping until the revision commits.
_AUDIO = """
    FROM library.user_track_ref u
    JOIN library.library_entry l USING(user_id,user_track_ref_id)
    JOIN account.user_account a USING(user_id)
    JOIN vault.recording_canonical_variant c USING(recording_id)
    JOIN vault.audio_variant v USING(recording_id,audio_variant_id)
    JOIN vault.vault_object o USING(vault_object_id)
    JOIN catalog.recording r ON r.recording_id=u.recording_id
    LEFT JOIN library.track_metadata m ON m.user_track_ref_id=u.user_track_ref_id
    WHERE u.user_id=:owner AND u.deleted_at IS NULL AND u.resolution_status='RESOLVED'
      AND a.status='ACTIVE' AND a.deleted_at IS NULL
      AND l.removed_at IS NULL AND l.availability_status='VAULT'
      AND v.deleted_at IS NULL AND v.validation_status='VALID'
      AND o.commit_status='COMMITTED' AND r.deleted_at IS NULL
      AND NOT EXISTS (SELECT FROM identity.recording_redirect d
                      WHERE d.source_recording_id=u.recording_id)
      AND EXISTS (SELECT FROM vault.vault_replica vr WHERE vr.vault_object_id=o.vault_object_id
                  AND vr.replica_status='AVAILABLE' AND vr.storage_backend='LOCAL_FILESYSTEM'
                  AND vr.verified_at IS NOT NULL)
"""
_TARGETS = (
    """
    SELECT u.recording_id, u.user_track_ref_id, v.audio_variant_id, encode(o.sha256,'hex') AS digest
"""
    + _AUDIO
    + " AND u.recording_id=ANY(:ids) ORDER BY u.user_track_ref_id"
)


def pending_audio(session: Session, owner: UUID, skip: list[str]) -> list[dict[str, Any]]:
    """Reconcile against committed audio. No job or lock spans the GPU invocation."""
    statement = text(
        """
        SELECT DISTINCT u.recording_id, v.audio_variant_id AS variant_id,
               encode(o.sha256,'hex') AS input_sha256, o.byte_size,
               coalesce(nullif(v.duration_ms,0),nullif(u.raw_duration_ms,0),0) AS duration_ms,
               o.committed_at
    """
        + _AUDIO
        + """
        AND NOT (encode(o.sha256,'hex')=ANY(CAST(:skip AS text[])))
        AND coalesce(m.document->>'qa167_withdrawn','false')<>'true'
        AND (m.document->>'audio_variant_id' IS NULL
             OR m.document->>'audio_variant_id'=v.audio_variant_id::text)
        AND (m.document->'qa167_v1' IS NULL OR (
            m.document#>>'{qa167_v1,model_sha256}'=:model
            AND m.document#>>'{qa167_v1,audio_variant_id}'<>v.audio_variant_id::text))
        ORDER BY o.committed_at, u.recording_id LIMIT 1
    """
    )
    return [
        {k: str(v) if isinstance(v, UUID) else v for k, v in row.items() if k != "committed_at"}
        for row in session.execute(
            statement, {"owner": owner, "skip": skip, "model": MODEL}
        ).mappings()
    ]


def publish_batch(
    session: Session,
    owner: UUID,
    verified: list[dict[str, Any]],
    *,
    apply: bool = False,
    withdraw: bool = False,
) -> Counter[str]:
    """Accept only the output of verified_score, never a client-supplied metadata patch."""
    scores = {UUID(item["recording_id"]): item for item in verified}
    if not 1 <= len(verified) <= 100 or len(scores) != len(verified):
        raise ValueError("Supply 1 to 100 distinct recordings")
    if apply:
        _acquire_sync_owner_publish_lock(session, owner)
    query = _TARGETS + (" FOR UPDATE OF u FOR SHARE OF c, v, o, l" if apply else "")
    targets = session.execute(text(query), {"owner": owner, "ids": list(scores)}).all()
    counts = Counter(unavailable=len(scores.keys() - {t.recording_id for t in targets}))
    refs = [t.user_track_ref_id for t in targets]
    if not refs:
        return counts
    by_id = {
        ref.user_track_ref_id: ref
        for ref in session.scalars(
            select(UserTrackRefRow)
            .where(UserTrackRefRow.user_id == owner, UserTrackRefRow.user_track_ref_id.in_(refs))
            .execution_options(populate_existing=True)
        )
    }
    meta = select(TrackMetadataRow).where(TrackMetadataRow.user_track_ref_id.in_(refs))
    if apply:
        meta = meta.order_by(TrackMetadataRow.user_track_ref_id).with_for_update()
    rows = {
        m.user_track_ref_id: m
        for m in session.scalars(meta.execution_options(populate_existing=True))
    }
    for recording, ref_id, variant, digest in targets:
        item = scores[recording]
        row = rows.get(ref_id)
        doc = dict(row.document) if row else {}
        previous = doc.get("qa167_v1")
        if item["audio_variant_id"] != str(variant) or item["input_sha256"] != digest:
            counts["stale"] += 1
            continue
        if withdraw:
            if previous != item:
                counts["unchanged" if previous is None else "protected"] += 1
                continue
            del doc["qa167_v1"]
            doc["qa167_withdrawn"] = True
        else:
            if previous == item:
                counts["unchanged"] += 1
                continue
            replaced_audio = (
                isinstance(previous, dict)
                and previous.get("model_sha256") == MODEL
                and previous.get("audio_variant_id") != str(variant)
            )
            if (previous is not None and not replaced_audio) or doc.get("audio_variant_id") not in (
                None,
                str(variant),
            ):
                counts["protected"] += 1
                continue
            if not item["tags"]:
                counts["empty"] += 1
                continue
            doc["qa167_v1"] = item
            doc.pop("qa167_withdrawn", None)
            if projected_qa167(doc) is None:
                counts["protected"] += 1
                continue
        counts["eligible"] += 1
        if not apply:
            continue
        if row is None:
            row = TrackMetadataRow(
                user_track_ref_id=ref_id, revision=0, generation=1, candidates=[], state="NOT_FOUND"
            )
            session.add(row)
        row.document = doc
        publish_mood_revision(session, by_id[ref_id], row)
        counts["applied"] += 1
    return counts
