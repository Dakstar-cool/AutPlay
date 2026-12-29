"""Reconcile pending owner entries without modifying acquisition jobs or identity history.

The caller supplies the authenticated owner and owns the transaction. A matching title,
duration or unverified upload digest is never a recording identifier.
"""

import re
from collections import Counter
from collections.abc import Iterator
from dataclasses import dataclass
from datetime import UTC, datetime
from uuid import UUID, uuid5

from sqlalchemy import select, text
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.exc import DBAPIError
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.models import (
    InternetAcquisitionRow,
    InternetSearchRow,
    LibraryEntryRow,
    SyncEventRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.catalogue_context import (
    InternetCatalogueContextRow,
    InternetSearchContextRow,
)
from autplay.adapters.postgresql.models.playlist import ImportedTrackReferenceRow
from autplay.adapters.postgresql.shared_catalog import OWNER_AUDIO
from autplay.application.music_library import MusicError
from autplay.application.sync import _acquire_sync_owner_publish_lock, _catalog_only_entries
from autplay.domain.acquisition_policy import MAX_TRACK_SECONDS
from autplay.domain.import_identity import extract_version_markers, normalize_text
from autplay.domain.music_search import ACQUISITION_POLICIES


@dataclass(frozen=True)
class _Match:
    ref: UUID
    recording: UUID
    variant: UUID
    target: UUID
    search: bool
    protected: bool = False


# A verified replica alone is not authority. Require a live entry belonging to
# the same active account and the same canonical variant used for streaming.
_LIVE = f"""
    SELECT own.recording_id, own.audio_variant_id, target.user_track_ref_id AS target,
           entry.library_entry_id AS target_entry, target.raw_title, target.raw_artist,
           v.duration_ms, r.version_text, r.recording_kind
    FROM ({OWNER_AUDIO}) own JOIN library.user_track_ref target USING(user_id,recording_id)
    JOIN library.library_entry entry USING(user_id,user_track_ref_id)
    JOIN account.user_account a USING(user_id)
    JOIN vault.audio_variant v USING(recording_id,audio_variant_id)
    JOIN catalog.recording r ON r.recording_id=own.recording_id
    WHERE own.user_id=:owner AND a.status='ACTIVE' AND a.deleted_at IS NULL
      AND target.deleted_at IS NULL AND entry.removed_at IS NULL
      AND entry.availability_status='VAULT'
"""

# Recheck after the potentially expensive discovery pass. Keep the exact owner
# entry, variant and replica stable until the sync projection commits.
_PIN = f"""
    SELECT 1 FROM ({_LIVE}) selected
    JOIN library.user_track_ref source ON source.user_track_ref_id=:ref
    JOIN library.user_track_ref target ON target.user_track_ref_id=selected.target
    JOIN library.library_entry entry ON entry.library_entry_id=selected.target_entry
    JOIN vault.recording_canonical_variant c ON c.recording_id=selected.recording_id
        AND c.audio_variant_id=selected.audio_variant_id
    JOIN vault.audio_variant v ON v.audio_variant_id=c.audio_variant_id
    JOIN vault.vault_object o USING(vault_object_id)
    JOIN vault.vault_replica vr USING(vault_object_id)
    JOIN catalog.recording rec ON rec.recording_id=c.recording_id
    JOIN account.user_account a ON a.user_id=target.user_id
    WHERE selected.target=:target AND selected.recording_id=:recording
      AND selected.audio_variant_id=:variant AND source.user_id=:owner
      AND source.deleted_at IS NULL AND source.resolution_status=:resolution
      AND vr.replica_status='AVAILABLE' AND vr.storage_backend='LOCAL_FILESYSTEM'
      AND vr.verified_at IS NOT NULL
    FOR UPDATE OF source NOWAIT
    FOR SHARE OF target,entry,c,v,o,vr,rec,a NOWAIT
"""

# Only a saved collection's provider and native key can supply new identity evidence.
# Keep conflicting targets in the count even if just one is currently playable.
_IMPORTS = f"""
WITH blocked AS MATERIALIZED (
    SELECT j.payload->>'ref' AS key FROM jobs.job j WHERE j.user_id=:owner
      AND j.job_type IN ('music.collection.track','music.playlist.track')
      AND (j.state IN ('QUEUED','RUNNING','RETRY_WAIT','PAUSED')
           OR (NOT :include_cancelled AND j.state='CANCELLED'))
), pending AS MATERIALIZED (
    SELECT u.user_track_ref_id AS ref,u.raw_title,u.raw_artist,u.raw_duration_ms,
           i.source_recording_id
    FROM library.user_track_ref u JOIN library.library_entry l USING(user_id,user_track_ref_id)
    LEFT JOIN playlist.imported_track_reference i USING(user_track_ref_id)
    WHERE u.user_id=:owner AND u.deleted_at IS NULL AND u.resolution_status='UNRESOLVED'
      AND l.removed_at IS NULL AND l.source='IMPORT' AND l.availability_status='PENDING'
      AND (:all_refs OR u.user_track_ref_id=ANY(:refs))
      AND NOT EXISTS (SELECT FROM library.user_track_ref_external_reference x
                      WHERE x.user_track_ref_id=u.user_track_ref_id)
      AND NOT EXISTS (SELECT FROM blocked WHERE key=u.user_track_ref_id::text)
), identities AS (
    SELECT ref, source_recording_id AS recording_id FROM pending
    WHERE source_recording_id IS NOT NULL
    UNION
    SELECT p.ref,x.recording_id
    FROM pending p JOIN importing.import_entry e ON e.user_track_ref_id=p.ref
    JOIN importing.collection_import c USING(import_job_id)
    JOIN importing.import_job j USING(import_job_id)
    JOIN identity.source_provider sp ON sp.provider_key=c.provider
    JOIN identity.external_reference x ON x.provider_id=sp.provider_id
        AND x.external_id=e.raw_external_id
    WHERE c.owner=:owner AND j.user_id=:owner AND c.state='SAVED'
      AND j.adapter_id='collection.' || c.provider AND sp.deleted_at IS NULL AND sp.enabled
      AND x.external_entity_type IN ('TRACK','RECORDING') AND x.market_scope='GLOBAL'
      AND x.deleted_at IS NULL AND x.recording_id IS NOT NULL
), unique_targets AS (
    SELECT ref FROM identities GROUP BY ref HAVING count(*)=1
)
SELECT p.ref, p.raw_title AS wanted_title, p.raw_artist AS wanted_artist,
       p.raw_duration_ms AS expected, a.*
FROM pending p JOIN unique_targets USING(ref) JOIN identities i USING(ref)
JOIN ({_LIVE}) a USING(recording_id)
ORDER BY p.ref
"""

# Verify both original search contexts below, including their request digests.
# Start with the failed choices, then join the corresponding READY requests.
# Do not materialize the owner's entire audio inventory for this small set.
_SEARCHES = """
SELECT u.user_track_ref_id AS ref, u.raw_title AS wanted_title,u.raw_artist AS wanted_artist,
       u.raw_duration_ms AS expected, a.acquisition_id AS request_id,
       a.selected_snapshot AS snapshot, ready.acquisition_id,
       target.recording_id, target.user_track_ref_id AS target,
       entry.library_entry_id AS target_entry, target.raw_title, target.raw_artist,
       v.duration_ms, v.audio_variant_id,
       rec.version_text, rec.recording_kind
FROM library.user_track_ref u JOIN library.library_entry l USING(user_id,user_track_ref_id)
JOIN discovery.internet_acquisition a USING(user_id,user_track_ref_id)
JOIN jobs.job j ON j.job_id=a.job_id AND j.user_id=a.user_id
JOIN discovery.internet_acquisition ready ON ready.user_id=u.user_id AND ready.state='READY'
    AND ready.candidate_id=a.candidate_id
    AND ready.selected_snapshot->>'candidate_id'=ready.candidate_id
    AND ready.selected_snapshot->>'provider'=a.selected_snapshot->>'provider'
    AND ready.selected_snapshot->>'policy'=a.selected_snapshot->>'policy'
JOIN library.user_track_ref target ON target.user_track_ref_id=ready.user_track_ref_id
    AND target.user_id=u.user_id AND target.deleted_at IS NULL
    AND target.resolution_status='RESOLVED'
JOIN library.library_entry entry ON entry.user_track_ref_id=target.user_track_ref_id
    AND entry.user_id=u.user_id AND entry.removed_at IS NULL AND entry.availability_status='VAULT'
JOIN account.user_account actor ON actor.user_id=u.user_id
    AND actor.status='ACTIVE' AND actor.deleted_at IS NULL
JOIN vault.recording_canonical_variant c ON c.recording_id=target.recording_id
    AND c.audio_variant_id=ready.audio_variant_id
JOIN vault.audio_variant v ON v.audio_variant_id=c.audio_variant_id
    AND v.recording_id=c.recording_id AND v.validation_status='VALID' AND v.deleted_at IS NULL
JOIN vault.vault_object o ON o.vault_object_id=v.vault_object_id AND o.commit_status='COMMITTED'
JOIN catalog.recording rec ON rec.recording_id=c.recording_id AND rec.deleted_at IS NULL
JOIN LATERAL (
    SELECT vr.vault_replica_id FROM vault.vault_replica vr
    WHERE vr.vault_object_id=o.vault_object_id AND vr.replica_status='AVAILABLE'
      AND vr.storage_backend='LOCAL_FILESYSTEM' AND vr.verified_at IS NOT NULL
    ORDER BY vr.vault_replica_id LIMIT 1
) copy ON true
WHERE u.user_id=:owner AND u.deleted_at IS NULL AND u.resolution_status='RESOLVED'
  AND l.removed_at IS NULL AND l.source='SEARCH' AND l.availability_status='PENDING'
  AND j.job_type='music.internet.acquire'
  AND (j.state='FAILED' OR (:include_cancelled AND j.state='CANCELLED'))
  AND a.state<>'READY' AND a.audio_variant_id IS NULL
  AND a.selected_snapshot->>'candidate_id'=a.candidate_id
  AND a.selected_snapshot->>'provider'<>'AutPlay'
  AND NOT EXISTS (SELECT FROM identity.recording_redirect d
                  WHERE d.source_recording_id=target.recording_id)
"""

_RECHECK = """
  AND u.user_track_ref_id=ANY(:refs)
ORDER BY u.user_track_ref_id
FOR UPDATE OF u,l NOWAIT
FOR SHARE OF a,j,ready,target,entry,actor,c,v,o,rec,copy NOWAIT
"""

# The inbox and sync log can be much larger than the pending set. Read each
# once for the whole batch. A correlated OR here causes a scan for every row.
_PROTECTED = """
WITH draft AS MATERIALIZED (
    SELECT u.user_track_ref_id AS ref,u.recording_id AS recording,l.library_entry_id AS entry
    FROM library.user_track_ref u JOIN library.library_entry l USING(user_id,user_track_ref_id)
    WHERE u.user_id=:owner AND u.user_track_ref_id=ANY(:refs)
), ids AS MATERIALIZED (
    SELECT ref,ref AS aggregate_id FROM draft UNION ALL SELECT ref,entry FROM draft
), actions AS MATERIALIZED (
    SELECT d.aggregate_id FROM sync.device_event_inbox d
    WHERE d.user_id=:owner AND d.aggregate_id IN (SELECT aggregate_id FROM ids)
    UNION ALL SELECT s.aggregate_id FROM sync.sync_event s
    WHERE s.user_id=:owner AND s.origin_device_id IS NOT NULL
      AND s.aggregate_id IN (SELECT aggregate_id FROM ids)
)
SELECT ref FROM ids JOIN actions USING(aggregate_id)
UNION ALL SELECT ref FROM draft JOIN library.user_track_preference p ON p.user_track_ref_id=ref
UNION ALL SELECT ref FROM draft JOIN playlist.playlist_entry p ON p.user_track_ref_id=ref
UNION ALL SELECT ref FROM draft JOIN library.listening_event e ON e.user_track_ref_id=ref
    WHERE e.user_id=:owner
UNION ALL SELECT ref FROM draft JOIN library.listening_event e ON e.recording_id=recording
    WHERE e.user_id=:owner
UNION ALL SELECT ref FROM draft JOIN library.portable_taste_signal t ON t.user_track_ref_id=ref
    WHERE t.user_id=:owner
UNION ALL SELECT ref FROM draft JOIN wave.answer w ON w.recording_id=recording
    WHERE w.user_id=:owner
UNION ALL SELECT ref FROM draft JOIN library.track_metadata m ON m.user_track_ref_id=ref
    WHERE m.document @? '$.provenance.* ? (@.source == "USER" || @.locked == true)'
UNION ALL SELECT ref FROM draft JOIN playlist.imported_track_reference i ON i.user_track_ref_id=ref
UNION ALL SELECT ref FROM draft JOIN playlist.imported_track_reference i
    ON i.source_recording_id=recording
UNION ALL SELECT ref FROM draft JOIN library.user_track_ref_external_reference x
    ON x.user_track_ref_id=ref
UNION ALL SELECT ref FROM draft JOIN importing.import_entry i ON i.user_track_ref_id=ref
    WHERE i.import_entry_id IS DISTINCT FROM CAST(:bridge_entry AS uuid)
UNION ALL SELECT ref FROM draft JOIN vault.recording_canonical_variant c ON c.recording_id=recording
UNION ALL SELECT ref FROM draft JOIN vault.upload_session s ON s.target_recording_id=recording
    WHERE s.user_id=:owner AND s.state NOT IN ('FAILED','QUARANTINED','CANCELLED','EXPIRED')
      AND (s.state<>'OPEN' OR s.expires_at>now())
UNION ALL SELECT ref FROM draft JOIN discovery.internet_acquisition a ON a.user_track_ref_id=ref
    JOIN jobs.job j USING(job_id,user_id)
    WHERE a.user_id=:owner AND j.state NOT IN ('FAILED','CANCELLED')
"""

# Only the original import row and the single, unused bridge upload are
# expected on a draft. The playable target must be independently owned.
_BRIDGE_DRAFT = f"""
SELECT e.import_entry_id, s.upload_session_id, d.recording_id, a.target, a.audio_variant_id
FROM library.user_track_ref d
JOIN library.library_entry l USING(user_id,user_track_ref_id)
JOIN catalog.recording rec ON rec.recording_id=d.recording_id AND rec.deleted_at IS NULL
JOIN importing.import_entry e ON e.user_track_ref_id=d.user_track_ref_id
    AND e.selected_recording_id=d.recording_id AND e.raw_external_id=:external
JOIN identity.match_decision ed ON ed.decision_id=e.current_match_decision_id
    AND ed.import_entry_id=e.import_entry_id AND ed.owner_user_id=d.user_id
    AND ed.review_action='CREATE_RECORDING' AND ed.idempotency_key=:external
    AND ed.candidate_recording_id=d.recording_id
JOIN identity.match_decision dd ON dd.decision_id=d.current_match_decision_id
    AND dd.user_track_ref_id=d.user_track_ref_id AND dd.owner_user_id=d.user_id
    AND dd.review_action='CREATE_RECORDING' AND dd.idempotency_key=:track_key
    AND dd.candidate_recording_id=d.recording_id
JOIN importing.import_job i ON i.import_job_id=e.import_job_id AND i.user_id=d.user_id
    AND i.mode='LIBRARY_ONLY' AND i.input_sha256=:input
JOIN jobs.job j ON j.job_id=i.job_id AND j.user_id=d.user_id
    AND j.job_type='library.import' AND j.state='COMPLETED'
JOIN vault.upload_session s ON s.target_recording_id=d.recording_id
    AND s.user_id=d.user_id AND s.actor_kind='DEVICE' AND s.device_id=:device
    AND s.idempotency_key=:external AND s.declared_sha256=:declared
JOIN account.device dev ON dev.device_id=s.device_id AND dev.user_id=d.user_id
    AND dev.revoked_at IS NULL
JOIN library.user_track_ref src ON src.user_id=d.user_id AND src.user_track_ref_id=:origin
    AND src.deleted_at IS NULL AND src.resolution_status='UNRESOLVED'
JOIN library.library_entry original ON original.user_track_ref_id=src.user_track_ref_id
    AND original.user_id=d.user_id AND original.removed_at IS NULL
    AND original.source='IMPORT' AND original.availability_status='VAULT'
JOIN playlist.imported_track_reference link ON link.user_track_ref_id=src.user_track_ref_id
    AND link.source_recording_id=:target
JOIN ({_LIVE}) a ON a.recording_id=link.source_recording_id
JOIN vault.audio_variant v ON v.audio_variant_id=a.audio_variant_id
JOIN vault.vault_object o ON o.vault_object_id=v.vault_object_id AND o.sha256=:audio
WHERE d.user_id=:owner AND d.user_track_ref_id=:draft AND d.deleted_at IS NULL
  AND d.resolution_status='RESOLVED' AND d.recording_id<>:target
  AND l.library_entry_id=:entry AND l.source='IMPORT' AND l.removed_at IS NULL
  AND l.availability_status='PENDING'
  AND s.state IN ('EXPIRED','OPEN') AND s.expires_at<=now()
  AND s.received_size=0 AND s.chunk_count=0 AND s.computed_sha256 IS NULL
  AND s.job_id IS NULL AND s.sealed_at IS NULL AND s.audio_variant_id IS NULL
  AND s.vault_object_id IS NULL
  AND NOT EXISTS (SELECT FROM vault.upload_chunk ch WHERE ch.upload_session_id=s.upload_session_id)
  AND NOT EXISTS (SELECT FROM vault.upload_session other
                  WHERE other.target_recording_id=d.recording_id
                    AND other.upload_session_id<>s.upload_session_id)
  AND NOT EXISTS (SELECT FROM vault.audio_variant av WHERE av.recording_id=d.recording_id)
  AND NOT EXISTS (SELECT FROM identity.recording_redirect rr
                  WHERE rr.source_recording_id=d.recording_id)
  AND NOT EXISTS (SELECT FROM importing.import_entry extra
                  WHERE extra.import_job_id=i.import_job_id
                    AND extra.import_entry_id<>e.import_entry_id)
  AND NOT EXISTS (SELECT FROM library.library_entry other
                  WHERE other.user_track_ref_id=d.user_track_ref_id
                    AND other.library_entry_id<>l.library_entry_id)
  AND NOT EXISTS (SELECT FROM discovery.internet_acquisition q
                  WHERE q.user_track_ref_id=d.user_track_ref_id)
  AND NOT EXISTS (SELECT FROM discovery.candidate q
                  WHERE q.user_track_ref_id=d.user_track_ref_id
                     OR q.library_entry_id=l.library_entry_id)
  AND NOT EXISTS (SELECT FROM library.user_track_ref_external_reference x
                  WHERE x.user_track_ref_id=src.user_track_ref_id)
"""

_BRIDGE_LOCK = """
FOR UPDATE OF d,l,rec,s NOWAIT
FOR SHARE OF e,i,j,dev,src,original,link,v,o NOWAIT
"""

_RETIRE = """
WITH retired AS (
    UPDATE library.library_entry l SET removed_at=statement_timestamp(),
        updated_at=statement_timestamp(),row_version=row_version+1
    WHERE l.user_id=:owner AND l.user_track_ref_id=ANY(:refs)
      AND l.source='SEARCH' AND l.availability_status='PENDING' AND l.removed_at IS NULL
    RETURNING l.library_entry_id,l.user_track_ref_id,l.source,l.availability_status,
              l.row_version,l.removed_at
)
INSERT INTO sync.sync_event
    (user_id,event_type,schema_version,aggregate_type,aggregate_id,operation,
     server_row_version,payload)
SELECT :owner,'LIBRARY_ENTRY_UPSERTED',1,'LIBRARY_ENTRY',library_entry_id,'UPSERT',row_version,
    jsonb_build_object('server_user_track_ref_id',user_track_ref_id,'source',source,
        'availability_status',availability_status,
        'removed_at_ms',floor(extract(epoch FROM removed_at)*1000)::bigint)
FROM retired ORDER BY user_track_ref_id
RETURNING aggregate_id
"""


def _compatible(
    title: str | None,
    artist: str | None,
    expected: int | None,
    actual_title: str | None,
    actual_artist: str | None,
    duration: int,
    version: str | None,
    kind: str,
    *,
    search: bool,
) -> bool:
    if not title or not artist or not actual_title or not actual_artist:
        return False
    if not normalize_text(title) or not normalize_text(artist):
        return False
    if not expected or not duration or expected <= 0 or duration <= 0:
        return False
    tolerance = max(3000, expected * 0.02) if search else 2000
    return (
        abs(duration - expected) <= tolerance
        and (not search or duration <= MAX_TRACK_SECONDS * 1000)
        and normalize_text(title) == normalize_text(actual_title)
        and normalize_text(artist) == normalize_text(actual_artist)
        and extract_version_markers(title)
        == extract_version_markers(f"{actual_title} {version or ''} {kind}")
    )


def _imports(
    session: Session,
    owner: UUID,
    include_cancelled: bool,
    refs: list[UUID] | None = None,
) -> Iterator[_Match]:
    args = {
        "owner": owner,
        "include_cancelled": include_cancelled,
        "refs": refs or [],
        "all_refs": refs is None,
    }
    for r in session.execute(text(_IMPORTS), args):
        if _compatible(
            r.wanted_title,
            r.wanted_artist,
            r.expected,
            r.raw_title,
            r.raw_artist,
            r.duration_ms,
            r.version_text,
            r.recording_kind,
            search=False,
        ):
            yield _Match(r.ref, r.recording_id, r.audio_variant_id, r.target, False)


def _searches(
    session: Session,
    owner: UUID,
    include_cancelled: bool,
    refs: list[UUID] | None = None,
) -> Iterator[_Match]:
    args = {"owner": owner, "include_cancelled": include_cancelled, "refs": refs}
    rows = session.execute(text(_SEARCHES + (_RECHECK if refs is not None else "")), args).all()
    if not rows:
        return
    protected = set(
        session.scalars(
            text(_PROTECTED),
            {
                "owner": owner,
                "refs": [r.ref for r in rows],
                "bridge_entry": None,
            },
        )
    )
    automatic = _catalog_only_entries(session, owner, [r.target_entry for r in rows])
    # Hydrate the identity map in one owner-scoped query. Keep strong references
    # until all immutable context and request digests have been checked by the
    # regular repository. Avoid eight round trips per candidate.
    acquisition = InternetAcquisitionRow
    search = InternetSearchRow
    link = InternetSearchContextRow
    receipt = InternetCatalogueContextRow
    lookup = (
        select(acquisition, search, link, receipt)
        .select_from(acquisition)
        .join(search, search.search_id == acquisition.search_id)
        .join(link, link.search_id == search.search_id)
        .join(receipt, receipt.context_id == link.context_id)
        .where(
            acquisition.user_id == owner,
            search.user_id == owner,
            link.user_id == owner,
            receipt.user_id == owner,
            acquisition.acquisition_id.in_(
                {i for r in rows for i in (r.request_id, r.acquisition_id)}
            ),
        )
        .execution_options(populate_existing=True)
    )
    if refs is not None:
        lookup = lookup.with_for_update(read=True, nowait=True)
    cached = {row[0].acquisition_id: row for row in session.execute(lookup)}
    contexts = PostgresCatalogueContextRepository(session)
    unique = Counter(r.ref for r in rows)
    for r in rows:
        if (
            unique[r.ref] != 1
            or r.request_id not in cached
            or r.acquisition_id not in cached
            or r.snapshot.get("duration_ms") != r.expected
            or r.snapshot.get("policy") not in ACQUISITION_POLICIES
        ):
            continue
        if not _compatible(
            r.wanted_title,
            r.wanted_artist,
            r.expected,
            r.raw_title,
            r.raw_artist,
            r.duration_ms,
            r.version_text,
            r.recording_kind,
            search=True,
        ):
            continue
        try:
            requested = contexts.for_acquisition(owner, r.request_id)
            existing = contexts.for_acquisition(owner, r.acquisition_id)
        except MusicError:
            continue
        if not requested or not existing:
            continue
        if requested.card.recording_mbid != existing.card.recording_mbid:
            continue
        if extract_version_markers(requested.card.title) != extract_version_markers(
            existing.card.title
        ):
            continue
        yield _Match(
            r.ref,
            r.recording_id,
            r.audio_variant_id,
            r.target,
            True,
            r.ref in protected or r.target_entry in automatic,
        )


def _matches(session: Session, owner: UUID, include_cancelled: bool) -> Iterator[_Match]:
    yield from _imports(session, owner, include_cancelled)
    yield from _searches(session, owner, include_cancelled)


def matched_pending_refs(
    session: Session, owner: UUID, *, include_cancelled: bool = False
) -> frozenset[UUID]:
    """Suppress repeat downloads even for an already playable, protected search choice."""
    return frozenset(m.ref for m in _matches(session, owner, include_cancelled))


def _event(session: Session, owner: UUID, entry: LibraryEntryRow) -> None:
    session.flush()
    session.refresh(entry)
    session.add(
        SyncEventRow(
            user_id=owner,
            event_type="LIBRARY_ENTRY_UPSERTED",
            schema_version=1,
            aggregate_type="LIBRARY_ENTRY",
            aggregate_id=entry.library_entry_id,
            operation="UPSERT",
            server_row_version=entry.row_version,
            payload={
                "server_user_track_ref_id": str(entry.user_track_ref_id),
                "source": entry.source,
                "availability_status": entry.availability_status,
                "removed_at_ms": int(entry.removed_at.timestamp() * 1000)
                if entry.removed_at
                else None,
            },
        )
    )
    session.flush()


def _publish_import(session: Session, owner: UUID, item: _Match) -> bool:
    if not session.scalar(
        text(_PIN),
        dict(
            owner=owner,
            ref=item.ref,
            target=item.target,
            recording=item.recording,
            variant=item.variant,
            resolution="UNRESOLVED",
        ),
    ):
        return False
    entry = session.scalar(
        select(LibraryEntryRow)
        .where(
            LibraryEntryRow.user_id == owner,
            LibraryEntryRow.user_track_ref_id == item.ref,
            LibraryEntryRow.removed_at.is_(None),
            LibraryEntryRow.availability_status == "PENDING",
            LibraryEntryRow.source == "IMPORT",
        )
        .execution_options(populate_existing=True)
        .with_for_update(nowait=True)
    )
    if entry is None:
        return False
    session.execute(
        insert(ImportedTrackReferenceRow)
        .values(
            user_track_ref_id=item.ref,
            source_recording_id=item.recording,
        )
        .on_conflict_do_nothing()
    )
    link = session.scalar(
        select(ImportedTrackReferenceRow)
        .where(
            ImportedTrackReferenceRow.user_track_ref_id == item.ref,
        )
        .execution_options(populate_existing=True)
        .with_for_update(nowait=True)
    )
    if not link or link.source_recording_id not in (None, item.recording):
        return False
    link.source_recording_id = item.recording
    ref = session.get_one(UserTrackRefRow, item.ref)
    ref.row_version += 1
    ref.updated_at = datetime.now(UTC)
    session.flush()
    session.refresh(ref)
    session.add(
        SyncEventRow(
            user_id=owner,
            event_type="USER_TRACK_REF_PATCHED",
            schema_version=1,
            aggregate_type="USER_TRACK_REF",
            aggregate_id=item.ref,
            operation="UPSERT",
            server_row_version=ref.row_version,
            payload={
                "recording_id": str(item.recording),
                "resolution_status": "RESOLVED",
                "catalogue_recording_mbid": None,
            },
        )
    )
    session.flush()
    entry.availability_status = "VAULT"
    entry.row_version += 1
    entry.updated_at = datetime.now(UTC)
    _event(session, owner, entry)
    return True


def mark_ready(
    session: Session,
    owner: UUID,
    ref_id: UUID,
    recording_id: UUID,
    *,
    expected_sha256: bytes | None = None,
) -> bool:
    """Pair a completed, independently verified publication with its original import."""
    _acquire_sync_owner_publish_lock(session, owner)
    row = session.execute(
        text(f"""
        SELECT l.availability_status, u.raw_title AS wanted_title, u.raw_artist AS wanted_artist,
               u.raw_duration_ms AS expected, i.source_recording_id, a.*
        FROM library.user_track_ref u JOIN library.library_entry l USING(user_id,user_track_ref_id)
        LEFT JOIN playlist.imported_track_reference i USING(user_track_ref_id)
        JOIN ({_LIVE}) a ON a.recording_id=:recording
        JOIN vault.audio_variant v ON v.audio_variant_id=a.audio_variant_id
        JOIN vault.vault_object o ON o.vault_object_id=v.vault_object_id
        WHERE u.user_id=:owner AND u.user_track_ref_id=:ref AND u.deleted_at IS NULL
          AND (CAST(:digest AS bytea) IS NULL OR o.sha256=:digest)
          AND u.resolution_status='UNRESOLVED' AND l.source='IMPORT' AND l.removed_at IS NULL
          AND NOT EXISTS (SELECT FROM library.user_track_ref_external_reference x
                          WHERE x.user_track_ref_id=u.user_track_ref_id)
          AND l.availability_status IN ('PENDING','VAULT')
        FOR UPDATE OF u,l NOWAIT
    """),
        {"owner": owner, "ref": ref_id, "recording": recording_id, "digest": expected_sha256},
    ).one_or_none()
    if not row or row.source_recording_id not in (None, recording_id):
        return False
    if row.availability_status == "VAULT":
        return bool(row.source_recording_id == recording_id)
    if not _compatible(
        row.wanted_title,
        row.wanted_artist,
        row.expected,
        row.raw_title,
        row.raw_artist,
        row.duration_ms,
        row.version_text,
        row.recording_kind,
        search=False,
    ):
        return False
    return _publish_import(
        session, owner, _Match(ref_id, recording_id, row.audio_variant_id, row.target, False)
    )


def retire_bridge_draft(
    session: Session,
    owner: UUID,
    *,
    draft: UUID,
    origin: UUID,
    target: UUID,
    expected_sha256: bytes,
    receipt_identity: str,
    receipt_sha256: bytes,
    receipt_input_sha256: bytes,
    apply: bool = False,
) -> bool:
    """Retire an unused bridge placeholder after verified audio and origin linkage.

    The caller checks the full fingerprint and receipt. The original source file
    and the published variant may have different bytes. Bind each digest to its
    own evidence, including the exact import payload.
    """
    if (
        origin == draft
        or not re.fullmatch("[0-9a-f]{64}", receipt_identity)
        or any(len(d) != 32 for d in (expected_sha256, receipt_sha256, receipt_input_sha256))
    ):
        return False
    entry_id = uuid5(owner, receipt_identity)
    args = {
        "owner": owner,
        "draft": draft,
        "origin": origin,
        "target": target,
        "entry": entry_id,
        "device": uuid5(owner, "autplay-acquisition-vault-bridge-v1"),
        "external": "acquisition:" + receipt_identity,
        "track_key": "acquisition:" + receipt_identity + ":user-track",
        "declared": receipt_sha256,
        "input": receipt_input_sha256,
        "audio": expected_sha256,
    }
    rows = session.execute(text(_BRIDGE_DRAFT), args).all()
    if len(rows) != 1:
        return False
    row = rows[0]
    guard = {"owner": owner, "refs": [draft], "bridge_entry": row.import_entry_id}
    if session.scalar(text(_PROTECTED), guard):
        return False
    if not apply:
        return True
    try:
        # A concurrent owner action or cleanup worker must always win. Use a
        # savepoint so a NOWAIT conflict need not roll back the verified link.
        with session.begin_nested():
            _acquire_sync_owner_publish_lock(session, owner)
            if not session.scalar(
                text(_PIN),
                dict(
                    owner=owner,
                    ref=draft,
                    target=row.target,
                    recording=target,
                    variant=row.audio_variant_id,
                    resolution="RESOLVED",
                ),
            ):
                return False
            if session.execute(text(_BRIDGE_DRAFT + _BRIDGE_LOCK), args).all() != rows:
                return False
            if session.scalar(text(_PROTECTED), guard):
                return False
            entry = session.get_one(LibraryEntryRow, entry_id, populate_existing=True)
            entry.removed_at = entry.updated_at = datetime.now(UTC)
            entry.row_version += 1
            _event(session, owner, entry)
            return True
    except DBAPIError as error:
        if getattr(error.orig, "sqlstate", None) == "55P03":
            return False
        raise


def reconcile_vault(
    session: Session, owner: UUID, *, apply: bool = False, include_cancelled: bool = False
) -> dict[str, int]:
    """Preview or apply only confirmed links. Never commit the caller's transaction."""
    # Resolve candidates without blocking any owner writes. If the caller
    # requests application, repeat the bounded checks under the publication
    # lock and reject entries that have changed in the meantime.
    matches = tuple(_matches(session, owner, include_cancelled))
    totals = dict(
        matched=len(matches), imports=0, searches=0, protected=0, applied=0, published=0, retired=0
    )
    for item in matches:
        totals["searches" if item.search else "imports"] += 1
        totals["protected"] += int(item.protected)
    pending = {item for item in matches if not item.protected}
    if not apply or not pending:
        return totals
    _acquire_sync_owner_publish_lock(session, owner)
    imports = [item.ref for item in pending if not item.search]
    if imports:
        for item in _imports(session, owner, include_cancelled, imports):
            if item in pending and _publish_import(session, owner, item):
                totals["published"] += 1
    refs = [item.ref for item in pending if item.search]
    if refs:
        confirmed = [
            item.ref
            for item in _searches(session, owner, include_cancelled, refs)
            if item in pending
        ]
        if confirmed:
            changed = session.scalars(text(_RETIRE), dict(owner=owner, refs=confirmed)).all()
            totals["retired"] = len(changed)
            # Bulk SQL updated library rows also held by a caller's identity map.
            for entry_id in changed:
                obj = session.identity_map.get(session.identity_key(LibraryEntryRow, entry_id))
                if obj is not None:
                    session.expire(obj)
    totals["applied"] = totals["published"] + totals["retired"]
    totals["protected"] += len(pending) - totals["applied"]
    return totals
