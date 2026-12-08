"""Publication and account-specific playback references for the server music catalog."""

from __future__ import annotations

import json
from collections.abc import Sequence
from typing import Any
from uuid import UUID, uuid5

from sqlalchemy import select, text
from sqlalchemy.engine import RowMapping
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.stage_credits import CATALOG_MEMBERS
from autplay.domain.artist_credits import recording_credit

# The operator publishes an exact variant. A later canonical replacement needs its own publication.
PUBLISHED_AUDIO = """
    SELECT x.external_reference_id, x.recording_id, c.audio_variant_id
    FROM identity.source_provider p
    JOIN identity.external_reference x USING (provider_id)
    JOIN vault.recording_canonical_variant c ON c.recording_id = x.recording_id
        AND c.audio_variant_id::text = x.external_id
    JOIN vault.audio_variant v ON v.audio_variant_id = c.audio_variant_id
        AND v.recording_id = c.recording_id AND v.validation_status = 'VALID'
        AND v.deleted_at IS NULL
    JOIN catalog.recording r ON r.recording_id = x.recording_id AND r.deleted_at IS NULL
    JOIN vault.vault_object o ON o.vault_object_id = v.vault_object_id
        AND o.commit_status = 'COMMITTED'
    WHERE p.provider_key = 'autplay.server-catalog' AND p.enabled AND p.deleted_at IS NULL
      AND 'STREAM' = ANY(p.capabilities) AND x.deleted_at IS NULL
      AND x.external_entity_type = 'AUDIO_VARIANT' AND x.market_scope = 'GLOBAL'
      AND NOT EXISTS (SELECT FROM identity.recording_redirect rr
                      WHERE rr.source_recording_id = r.recording_id)
      AND EXISTS (SELECT FROM vault.vault_replica vr WHERE vr.vault_object_id = o.vault_object_id
          AND vr.replica_status = 'AVAILABLE' AND vr.storage_backend = 'LOCAL_FILESYSTEM'
          AND vr.verified_at IS NOT NULL)
"""

# Public label cards are valid only for the exact catalog inputs they describe.
PUBLIC_LABEL_JOIN = """
    LEFT JOIN catalog.browse_page label
    ON label.page_key='vault-display-v1:' || r.recording_id::text
      AND label.document->>'source_title'=r.title
      AND label.document->>'source_artist'=a.display_name
      AND label.document->>'identity_status'=r.identity_status
"""
PUBLIC_TITLE = "coalesce(label.document->>'title',r.title)"
PUBLIC_ARTIST = "coalesce(label.document->>'artist',a.display_name)"

# The owner must still hold a playable library entry for this recording.
OWNER_AUDIO = """
    SELECT DISTINCT ref.user_id, ref.recording_id, cv.audio_variant_id
    FROM library.user_track_ref ref
    JOIN library.library_entry le ON le.user_track_ref_id=ref.user_track_ref_id
      AND le.user_id=ref.user_id
    JOIN vault.recording_canonical_variant cv ON cv.recording_id=ref.recording_id
    JOIN vault.audio_variant v ON v.audio_variant_id=cv.audio_variant_id
      AND v.recording_id=cv.recording_id
    JOIN vault.vault_object o ON o.vault_object_id=v.vault_object_id
    JOIN catalog.recording r ON r.recording_id=ref.recording_id
    WHERE ref.resolution_status='RESOLVED' AND ref.deleted_at IS NULL AND le.removed_at IS NULL
      AND v.validation_status='VALID' AND v.deleted_at IS NULL AND o.commit_status='COMMITTED'
      AND r.deleted_at IS NULL
      AND NOT EXISTS (SELECT FROM identity.recording_redirect rr
        WHERE rr.source_recording_id=r.recording_id)
      AND EXISTS (SELECT FROM vault.vault_replica vr WHERE vr.vault_object_id=o.vault_object_id
        AND vr.replica_status='AVAILABLE' AND vr.storage_backend='LOCAL_FILESYSTEM'
          AND vr.verified_at IS NOT NULL)
"""


# A catalog download confirms the owner's choice of audio for this public recording.
# A free-form source search by itself does not establish that association.
def owner_catalog_download(
    owner_sql: str, mbids_sql: str, *, owner_audio: str = OWNER_AUDIO
) -> str:
    return f"""
    WITH operator_matches AS MATERIALIZED (
        SELECT op.user_id, item.mbid, (item.download->>'operator_ref')::uuid AS ref_id
        FROM discovery.catalog_download op
        CROSS JOIN LATERAL jsonb_each(
          CASE WHEN jsonb_typeof(op.document->'recordings') = 'object'
            THEN op.document->'recordings' ELSE '{{}}'::jsonb END
        ) AS item(mbid, download)
        WHERE op.user_id={owner_sql} AND item.mbid=ANY({mbids_sql})
          AND item.download->>'state'='vault'
          AND pg_input_is_valid(item.download->>'operator_ref', 'uuid')
    )
    SELECT a.user_id, ctx.card->>'recording_mbid' AS mbid, own.recording_id, own.audio_variant_id
    FROM discovery.internet_acquisition a
      JOIN discovery.internet_search_context sc USING (user_id, search_id)
      JOIN discovery.internet_catalogue_context ctx USING (user_id, context_id)
      JOIN library.user_track_ref source ON source.user_track_ref_id=a.user_track_ref_id
        AND source.user_id=a.user_id AND source.deleted_at IS NULL
      JOIN ({owner_audio}) own ON own.user_id=a.user_id AND own.recording_id=source.recording_id
    WHERE a.user_id={owner_sql} AND ctx.card->>'recording_mbid'=ANY({mbids_sql})
      AND a.state='READY' AND EXISTS (
        SELECT FROM discovery.catalog_download op WHERE op.user_id=a.user_id
          AND op.document->'recordings'->(ctx.card->>'recording_mbid')->>'acquisition'
            = a.acquisition_id::text)
    UNION ALL
    SELECT match.user_id, match.mbid, own.recording_id, own.audio_variant_id
    FROM operator_matches match
      JOIN library.user_track_ref source ON source.user_track_ref_id=match.ref_id
        AND source.user_id=match.user_id AND source.deleted_at IS NULL
        AND source.resolution_status='RESOLVED'
      JOIN library.library_entry entry ON entry.user_track_ref_id=source.user_track_ref_id
        AND entry.user_id=match.user_id AND entry.removed_at IS NULL
        AND entry.availability_status='VAULT'
      JOIN LATERAL (
        SELECT recording_id, audio_variant_id FROM ({owner_audio}) own
        WHERE own.user_id=match.user_id AND own.recording_id=source.recording_id
        LIMIT 1
      ) own ON true
    """


def account_catalog(download_sql: str) -> str:
    return f"""
    SELECT u.user_id, u.user_track_ref_id, published.recording_id, published.audio_variant_id
    FROM library.user_track_ref u
    JOIN library.user_track_ref_external_reference link USING (user_track_ref_id)
    JOIN LATERAL (
        SELECT recording_id, audio_variant_id FROM ({PUBLISHED_AUDIO}) candidate
        WHERE candidate.external_reference_id = link.external_reference_id
        LIMIT 1
    ) published ON true
    WHERE link.relation_role = 'PRIMARY_SOURCE' AND u.deleted_at IS NULL
      AND (u.recording_id IS NULL OR u.recording_id = published.recording_id)
    UNION
    SELECT u.user_id, u.user_track_ref_id, playable.recording_id, playable.audio_variant_id
    FROM library.user_track_ref u
      JOIN library.user_track_ref_external_reference link USING(user_track_ref_id)
    JOIN identity.external_reference x USING(external_reference_id)
    JOIN identity.source_provider sp USING(provider_id)
    JOIN LATERAL (
        SELECT recording_id, audio_variant_id FROM ({OWNER_AUDIO}) own
         WHERE own.user_id=u.user_id AND own.recording_id=x.recording_id
        UNION SELECT recording_id, audio_variant_id FROM ({PUBLISHED_AUDIO}) pub
          WHERE pub.recording_id=x.recording_id
        UNION SELECT recording_id, audio_variant_id
          FROM ({download_sql}) download
          WHERE download.mbid=x.external_id
            AND (x.recording_id IS NULL OR x.recording_id=download.recording_id)
    ) playable ON true
    WHERE u.deleted_at IS NULL AND (u.recording_id IS NULL OR u.recording_id=playable.recording_id)
      AND link.relation_role='IMPORT_EVIDENCE' AND sp.provider_key='musicbrainz'
        AND sp.deleted_at IS NULL
      AND x.external_entity_type='RECORDING' AND x.deleted_at IS NULL
    UNION
    SELECT u.user_id, u.user_track_ref_id, a.recording_id, a.audio_variant_id
    FROM playlist.imported_track_reference imported
    JOIN library.user_track_ref u USING(user_track_ref_id)
    JOIN LATERAL (
        SELECT recording_id, audio_variant_id FROM ({OWNER_AUDIO}) own
          WHERE own.user_id=u.user_id AND own.recording_id=imported.source_recording_id
        UNION SELECT recording_id, audio_variant_id FROM ({PUBLISHED_AUDIO}) published
          WHERE published.recording_id=imported.source_recording_id
    ) a ON true
    WHERE u.deleted_at IS NULL AND u.recording_id IS NULL
"""


ACCOUNT_CATALOG = account_catalog(owner_catalog_download("u.user_id", "ARRAY[x.external_id]"))


def enable_bridge_catalog(session: Session) -> int:
    """Explicit operator opt-in, including eligible tracks already on the server."""
    session.execute(
        text("""
        INSERT INTO identity.source_provider
            (provider_key,display_name,adapter_id,adapter_version,capabilities)
        VALUES ('autplay.server-catalog','Server music catalog','autplay.server-catalog',
                '1',ARRAY['METADATA','STREAM'])
        ON CONFLICT (provider_key) DO NOTHING
    """)
    )
    return publish_bridge_catalog(session)


def publish_bridge_catalog(session: Session, recording_id: UUID | None = None) -> int:
    """Publish operator-bridge imports only when the operator enabled this source."""
    result = session.execute(
        text("""
        WITH added AS (
            INSERT INTO identity.external_reference
                (provider_id, external_entity_type, external_id, recording_id)
            SELECT p.provider_id, 'AUDIO_VARIANT', c.audio_variant_id::text, c.recording_id
            FROM identity.source_provider p CROSS JOIN vault.recording_canonical_variant c
            WHERE p.provider_key='autplay.server-catalog' AND p.enabled AND p.deleted_at IS NULL
              AND 'STREAM'=ANY(p.capabilities) AND c.policy_version='acquisition-verified-upload-v1'
              AND (CAST(:recording AS uuid) IS NULL OR c.recording_id=CAST(:recording AS uuid))
            ON CONFLICT ON CONSTRAINT uq_external_reference_namespace DO NOTHING
            RETURNING 1
        ) SELECT count(*) FROM added
    """),
        {"recording": recording_id},
    )
    return int(result.scalar_one())


def prepare_catalog_wave(session: Session, user_id: UUID) -> None:
    """Warm a bounded rotating sample through ordinary sync, without creating library entries."""
    from autplay.application.sync import _acquire_sync_owner_publish_lock

    # The first successful warm-up is atomic. Subsequent pulls need only an indexed owner lookup.
    ready = session.scalar(
        text("""
        SELECT EXISTS (
            SELECT FROM library.user_track_ref u
            JOIN library.user_track_ref_external_reference link USING (user_track_ref_id)
            JOIN identity.external_reference x USING (external_reference_id)
            JOIN identity.source_provider p USING (provider_id)
            WHERE u.user_id=:owner AND u.deleted_at IS NULL
              AND p.provider_key='autplay.server-catalog'
              AND u.created_at >= date_trunc('day', now(), 'UTC')
        )
    """),
        {"owner": user_id},
    )
    if ready:
        return
    # Read just today's sample. Existing handles remain valid for playback history and playlists.
    picks = (
        session.execute(
            text(f"""
        SELECT published.*, r.title, ac.display_name AS artist, v.duration_ms,
        {CATALOG_MEMBERS} AS members
        FROM ({PUBLISHED_AUDIO}) published
        JOIN catalog.recording r USING(recording_id)
        JOIN catalog.artist_credit ac USING(artist_credit_id)
        JOIN vault.audio_variant v USING(audio_variant_id)
        ORDER BY md5(published.recording_id::text || (now() AT TIME ZONE 'UTC')::date::text)
        LIMIT 96
    """)
        )
        .mappings()
        .all()
    )
    if not picks:
        return
    _acquire_sync_owner_publish_lock(session, user_id)
    ensure_catalog_refs(session, user_id, picks)


def ensure_catalog_refs(session: Session, user_id: UUID, picks: Sequence[RowMapping]) -> list[UUID]:
    """Publish account-scoped handles under the caller's owner publication lock."""
    refs = [
        uuid5(user_id, f"autplay-server-catalog:{pick['external_reference_id']}") for pick in picks
    ]
    present = set(
        session.scalars(
            text("""
        SELECT user_track_ref_id FROM library.user_track_ref WHERE user_track_ref_id=ANY(:ids)
    """),
            {"ids": refs},
        )
    )
    entries: list[dict[str, Any]] = []
    for ref, pick in zip(refs, picks, strict=True):
        if ref not in present:
            entries.append(dict(pick, ref=ref, owner=user_id))
    if entries:
        session.execute(
            text("""
            INSERT INTO library.user_track_ref
                (user_track_ref_id,user_id,raw_title,raw_artist,raw_duration_ms)
            VALUES (:ref,:owner,:title,:artist,:duration_ms)
        """),
            entries,
        )
        session.execute(
            text("""
            INSERT INTO library.user_track_ref_external_reference
                (user_track_ref_id,external_reference_id,relation_role)
            VALUES (:ref,:external_reference_id,'PRIMARY_SOURCE')
        """),
            entries,
        )
        session.execute(
            text("""
            INSERT INTO sync.sync_event(user_id,event_type,schema_version,aggregate_type,
                                        aggregate_id,server_row_version,operation,payload)
            VALUES (:owner,'USER_TRACK_REF_PATCHED',1,'USER_TRACK_REF',:ref,1,'UPSERT',
                jsonb_build_object('recording_id',CAST(:recording_id AS text),
                    'title',CAST(:title AS text),
                    'artist',CAST(:artist AS text),'duration_ms',CAST(:duration_ms AS bigint),
                    'resolution_status','RESOLVED'))
        """),
            entries,
        )
    # Preserve the raw import evidence on the handle and publish inferred labels as ordinary
    # metadata.
    from autplay.adapters.postgresql.models import UserTrackRefRow
    from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
    from autplay.application.catalog_artwork import catalog_image_evidence, inherit_catalog_images
    from autplay.application.metadata_publication import save_name_revision
    from autplay.domain.track_names import project_names

    owned = {
        ref.user_track_ref_id: ref
        for ref in session.scalars(
            select(UserTrackRefRow).where(
                UserTrackRefRow.user_track_ref_id.in_(refs),
                UserTrackRefRow.user_id == user_id,
                UserTrackRefRow.deleted_at.is_(None),
            )
        )
    }
    metadata = {
        row.user_track_ref_id: row
        for row in session.scalars(
            select(TrackMetadataRow).where(TrackMetadataRow.user_track_ref_id.in_(list(owned)))
        )
    }
    targets = [
        (owned[ref], pick, metadata.get(ref))
        for ref, pick in zip(refs, picks, strict=True)
        if ref in owned
    ]
    missing = [
        pick["recording_id"]
        for _, pick, row in targets
        if not row or not row.artwork_sha256 or not row.document.get("catalog_artist_image_v1")
    ]
    images = catalog_image_evidence(session, missing)
    for handle, pick, row in targets:
        document = row.document if row else {}
        if handle.user_track_ref_id not in present:
            document = project_names(
                document, pick["title"], pick["artist"], recording_credit(pick.get("members"))
            )
        document, cover = inherit_catalog_images(
            images.get(pick["recording_id"], ()),
            document,
            row.artwork_sha256 if row else None,
            pick["artist"],
            pick["audio_variant_id"],
            pick["title"],
        )
        if cover or document != (row.document if row else {}):
            save_name_revision(
                session, handle, row, document, pick["recording_id"], artwork_sha256=cover
            )
    return refs


def published_playback_handles(session: Session, owner: UUID) -> dict[UUID, dict[str, Any]]:
    """Rebuild the same authorized recording hints on bootstrap as on initial publication."""
    rows = session.execute(
        text(f"""
        SELECT u.user_track_ref_id, p.recording_id
        FROM ({PUBLISHED_AUDIO}) p
        JOIN library.user_track_ref_external_reference x USING(external_reference_id)
        JOIN library.user_track_ref u USING(user_track_ref_id)
        WHERE u.user_id=:owner AND u.deleted_at IS NULL AND u.recording_id IS NULL
          AND x.relation_role='PRIMARY_SOURCE'
    """),
        {"owner": owner},
    )
    return {
        ref: {"recording_id": str(recording), "resolution_status": "RESOLVED"}
        for ref, recording in rows
    }


def playlist_catalog_handles(session: Session, owner: UUID) -> dict[UUID, dict[str, Any]]:
    """Resolution hints for saved tracks, scoped to currently authorized audio."""
    # Compute authorized audio and download matches once for this owner's handles.
    download = owner_catalog_download(
        ":owner",
        "ARRAY(SELECT DISTINCT mbid FROM import_evidence)",
        owner_audio="SELECT * FROM owned",
    )
    rows = session.execute(
        text(f"""
        WITH unresolved_refs AS MATERIALIZED (
            SELECT user_track_ref_id FROM library.user_track_ref
            WHERE user_id=:owner AND deleted_at IS NULL AND recording_id IS NULL
        ), import_evidence AS MATERIALIZED (
            SELECT r.user_track_ref_id, x.external_id AS mbid, x.recording_id
            FROM unresolved_refs r
            JOIN library.user_track_ref_external_reference link USING(user_track_ref_id)
            JOIN identity.external_reference x USING(external_reference_id)
            JOIN identity.source_provider sp USING(provider_id)
            WHERE link.relation_role='IMPORT_EVIDENCE' AND x.deleted_at IS NULL
              AND x.external_entity_type='RECORDING' AND sp.provider_key='musicbrainz'
              AND sp.deleted_at IS NULL
        ), imported AS MATERIALIZED (
            SELECT r.user_track_ref_id, i.source_recording_id
            FROM unresolved_refs r JOIN playlist.imported_track_reference i USING(user_track_ref_id)
        ), handles AS MATERIALIZED (
            SELECT user_track_ref_id, mbid FROM import_evidence
            UNION ALL SELECT user_track_ref_id, NULL FROM imported
        ), published AS MATERIALIZED (
            {PUBLISHED_AUDIO}
        ), owned AS MATERIALIZED (
            SELECT * FROM ({OWNER_AUDIO}) own WHERE own.user_id=:owner
        ), playable AS MATERIALIZED (
            SELECT recording_id, audio_variant_id FROM owned
            UNION ALL SELECT recording_id, audio_variant_id FROM published
        ), downloaded AS MATERIALIZED (
            {download}
        ), candidates AS (
            SELECT h.user_track_ref_id, p.recording_id, p.audio_variant_id
            FROM handles h
            JOIN library.user_track_ref_external_reference x USING(user_track_ref_id)
            JOIN published p USING(external_reference_id)
            WHERE x.relation_role='PRIMARY_SOURCE'
            UNION ALL
            SELECT i.user_track_ref_id, p.recording_id, p.audio_variant_id
            FROM import_evidence i JOIN playable p USING(recording_id)
            UNION ALL
            SELECT i.user_track_ref_id, d.recording_id, d.audio_variant_id
            FROM import_evidence i
            JOIN downloaded d ON d.mbid=i.mbid
                AND (i.recording_id IS NULL OR i.recording_id=d.recording_id)
            UNION ALL
            SELECT i.user_track_ref_id, p.recording_id, p.audio_variant_id
            FROM imported i JOIN playable p ON p.recording_id=i.source_recording_id
        ), visible AS (
            SELECT DISTINCT ON (user_track_ref_id) user_track_ref_id, recording_id
            FROM candidates ORDER BY user_track_ref_id, recording_id, audio_variant_id
        )
        SELECT DISTINCT ON (h.user_track_ref_id) h.user_track_ref_id, h.mbid, v.recording_id
        FROM handles h LEFT JOIN visible v USING(user_track_ref_id)
        ORDER BY h.user_track_ref_id,h.mbid NULLS LAST
    """),
        {"owner": owner},
    )
    return {
        ref: {
            "catalogue_recording_mbid": mbid,
            "recording_id": str(recording) if recording else None,
            "resolution_status": "RESOLVED" if recording else "CATALOG_ONLY",
        }
        for ref, mbid, recording in rows
    }


def refresh_playlist_catalog_handles(session: Session, owner: UUID) -> None:
    from autplay.application.sync import _acquire_sync_owner_publish_lock

    if not playlist_catalog_handles(session, owner):
        return
    _acquire_sync_owner_publish_lock(session, owner)
    handles = playlist_catalog_handles(session, owner)
    session.execute(
        text("""
          WITH incoming AS MATERIALIZED (
            SELECT * FROM jsonb_to_recordset(CAST(:handles AS jsonb)) AS h(id uuid,payload jsonb)
          ), latest AS (
            SELECT DISTINCT ON (e.aggregate_id) e.aggregate_id,e.payload
            FROM sync.sync_event e JOIN incoming i ON i.id=e.aggregate_id
            WHERE e.user_id=:owner AND e.aggregate_type='USER_TRACK_REF'
              AND e.payload ? 'catalogue_recording_mbid'
            ORDER BY e.aggregate_id,e.server_sequence DESC
          ), updated AS (
            UPDATE library.user_track_ref u SET row_version=u.row_version+1,updated_at=now()
            FROM incoming i LEFT JOIN latest l ON l.aggregate_id=i.id
            WHERE u.user_track_ref_id=i.id AND u.user_id=:owner
              AND (l.payload IS NULL OR NOT l.payload @> i.payload)
            RETURNING u.user_track_ref_id,u.row_version,i.payload
          )
          INSERT INTO sync.sync_event(user_id,event_type,schema_version,aggregate_type,aggregate_id,
              server_row_version,operation,payload)
          SELECT :owner,'USER_TRACK_REF_PATCHED',1,'USER_TRACK_REF',user_track_ref_id,
                 row_version,'UPSERT',payload FROM updated ORDER BY user_track_ref_id
        """),
        {
            "owner": owner,
            "handles": json.dumps(
                [{"id": str(key), "payload": state} for key, state in handles.items()]
            ),
        },
    )
