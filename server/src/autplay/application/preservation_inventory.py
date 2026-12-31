"""Read-only inventories of canonical audio, archived objects and original uploads."""

from uuid import UUID

from sqlalchemy import text
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.shared_catalog import OWNER_AUDIO

_INVENTORY = text(f"""
    WITH held AS ({OWNER_AUDIO})
    SELECT u.user_track_ref_id, u.recording_id, v.audio_variant_id,
           o.vault_object_id, encode(o.sha256, 'hex') AS sha256, v.duration_ms,
           CASE WHEN o.vault_object_id IS NULL THEN 'no_verified_file'
                ELSE 'in_vault' END AS file_status,
           CASE cardinality(e.ids) WHEN 0 THEN 'unknown' WHEN 1 THEN 'candidate'
                ELSE 'ambiguous' END AS edition_status,
           e.ids AS candidate_release_ids
    FROM library.user_track_ref u
    LEFT JOIN held h ON h.user_id=u.user_id AND h.recording_id=u.recording_id
        AND u.resolution_status='RESOLVED'
    LEFT JOIN vault.audio_variant v ON v.audio_variant_id=h.audio_variant_id
    LEFT JOIN vault.vault_object o ON o.vault_object_id=v.vault_object_id
    CROSS JOIN LATERAL (
        SELECT ARRAY(
            SELECT DISTINCT r.release_id FROM catalog.release_track t
            JOIN catalog.medium m ON m.medium_id=t.medium_id
            JOIN catalog.release r ON r.release_id=m.release_id
            WHERE t.recording_id=u.recording_id AND u.resolution_status='RESOLVED'
              AND t.deleted_at IS NULL AND m.deleted_at IS NULL AND r.deleted_at IS NULL
            ORDER BY r.release_id
        ) AS ids
    ) e
    WHERE u.user_id=:owner AND u.deleted_at IS NULL
      AND EXISTS (SELECT FROM library.library_entry l
                  WHERE l.user_track_ref_id=u.user_track_ref_id
                    AND l.user_id=u.user_id AND l.removed_at IS NULL)
    ORDER BY u.user_track_ref_id
""")


def inventory(session: Session, owner: UUID) -> list[dict[str, object]]:
    rows = session.execute(_INVENTORY, {"owner": owner}).mappings()
    return [dict(row) for row in rows]


OWNER_UPLOADS = """
        SELECT u.vault_object_id, u.upload_session_id, u.completed_at, v.recording_id,
               v.audio_variant_id, v.duration_ms
        FROM vault.upload_session u
        JOIN vault.audio_variant v ON v.audio_variant_id=u.audio_variant_id
            AND v.recording_id=u.target_recording_id AND v.vault_object_id=u.vault_object_id
        JOIN vault.vault_object o ON o.vault_object_id=u.vault_object_id
        JOIN catalog.recording r ON r.recording_id=v.recording_id
        WHERE u.user_id=:owner AND u.actor_kind='DEVICE' AND u.state IN ('COMMITTED','REUSED')
          AND u.computed_sha256=o.sha256 AND u.expected_size=o.byte_size
          AND (u.declared_sha256 IS NULL OR u.declared_sha256=o.sha256)
          AND v.deleted_at IS NULL AND v.validation_status='VALID' AND r.deleted_at IS NULL
          AND o.commit_status='COMMITTED'
          AND EXISTS (
              SELECT FROM library.user_track_ref ref JOIN library.library_entry l
                ON l.user_track_ref_id=ref.user_track_ref_id AND l.user_id=ref.user_id
              WHERE ref.user_id=u.user_id AND ref.recording_id=v.recording_id
                AND ref.resolution_status='RESOLVED' AND ref.deleted_at IS NULL
                AND l.removed_at IS NULL
          )
"""

_ARCHIVED = text(f"""
    WITH uploads AS (
        SELECT u.vault_object_id,
            jsonb_agg(jsonb_build_object(
                'upload_session_id', u.upload_session_id, 'completed_at', u.completed_at,
                'recording_id', u.recording_id, 'audio_variant_id', u.audio_variant_id,
                'duration_ms', u.duration_ms
            ) ORDER BY u.upload_session_id) AS links
        FROM ({OWNER_UPLOADS}) u GROUP BY u.vault_object_id
    ), versions AS (
        SELECT p.object_id AS vault_object_id,
            jsonb_agg(jsonb_build_object(
                'event', p.event, 'revision', p.revision, 'audio_variant_id', p.variant_id,
                'edition_id', p.document->>'edition_id', 'verified_at', p.verified_at,
                'restored_at', p.restored_at, 'corrupt', p.corrupt
            ) ORDER BY p.event, p.revision) AS links
        FROM discovery.preservation_version p
        JOIN vault.vault_object o ON o.vault_object_id=p.object_id
            AND p.digest=encode(o.sha256,'hex')
        WHERE p.owner=:owner AND p.removed_at IS NULL
        GROUP BY p.object_id
    )
    SELECT o.vault_object_id, encode(o.sha256,'hex') AS sha256, o.byte_size,
           o.commit_status='COMMITTED' AND EXISTS (
               SELECT FROM vault.vault_replica vr WHERE vr.vault_object_id=o.vault_object_id
                 AND vr.storage_backend='LOCAL_FILESYSTEM' AND vr.replica_status='AVAILABLE'
                 AND vr.verified_at IS NOT NULL
           ) AS local_available,
           coalesce(u.links, '[]'::jsonb) AS uploads,
           coalesce(p.links, '[]'::jsonb) AS versions
    FROM uploads u FULL JOIN versions p USING(vault_object_id)
    JOIN vault.vault_object o USING(vault_object_id)
    ORDER BY o.vault_object_id
""")


def archived_inventory(session: Session, owner: UUID) -> list[dict[str, object]]:
    """Group independent upload and archive evidence once per object, including old editions."""
    rows = session.execute(_ARCHIVED, {"owner": owner}).mappings()
    return [dict(row) for row in rows]
