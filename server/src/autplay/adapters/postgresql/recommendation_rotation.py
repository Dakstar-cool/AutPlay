"""Versioned input ordering. Only the resolved release key survives the bounded probe."""

# Use the existing catalogue edition first. Consult only the owner's direct,
# completed download links for the missing keys. Seeing an already available
# recording while browsing an edition is insufficient evidence of membership.
# PostgreSQL can estimate just one row for the filtered pool. In that case
# joining two grouped relations repeats the full edition scans per recording.
# Look up the latest edition via ix_release_track_recording and only build
# the owner's direct-download map once, on first use of the fallback.
_RELEASE_KEYS = """
, download_items AS MATERIALIZED (
    SELECT item->>'operator_ref' AS ref, item->>'acquisition' AS acquisition,
           CASE WHEN op.document#>>'{scope,kind}'='release'
                THEN op.document#>>'{scope,id}'
                WHEN item#>>'{edition,recording_mbid}'=mbid
                THEN item#>>'{edition,release_mbid}' END AS edition
    FROM discovery.catalog_download op
    CROSS JOIN LATERAL jsonb_each(
        CASE WHEN jsonb_typeof(op.document->'recordings')='object'
             THEN op.document->'recordings' ELSE '{}'::jsonb END
    ) AS entries(mbid,item)
    WHERE op.user_id=:user_id AND op.document#>>'{scope,kind}' IN ('release','artist')
      AND item->>'state'='vault'
      AND (item->>'operator_ref' IS NOT NULL OR item->>'acquisition' IS NOT NULL)
      AND (op.document#>>'{scope,kind}'<>'release' OR
           item#>>'{edition,release_mbid}' IS NULL OR
           item#>>'{edition,release_mbid}'=op.document#>>'{scope,id}')
), direct_editions AS (
    SELECT CASE WHEN pg_input_is_valid(ref,'uuid') THEN ref::uuid END AS ref_id, edition
    FROM download_items WHERE ref IS NOT NULL
    UNION ALL
    SELECT acq.user_track_ref_id, di.edition
    FROM download_items di
    JOIN discovery.internet_acquisition acq ON acq.user_id=:user_id AND acq.state='READY'
        AND acq.acquisition_id=CASE WHEN pg_input_is_valid(di.acquisition,'uuid')
                                  THEN di.acquisition::uuid END
    WHERE di.ref IS NULL
), unambiguous AS (
    SELECT ref_id, min(edition::uuid::text) AS mbid
    FROM direct_editions WHERE ref_id IS NOT NULL AND pg_input_is_valid(edition,'uuid')
    GROUP BY ref_id HAVING count(DISTINCT edition::uuid)=1
), rotation_inputs AS (
    SELECT p.*, coalesce(ed.release_id::text,
           CASE WHEN pg_input_is_valid(m.document#>>'{fields,mb_release_id}','uuid')
                THEN 'mb:' || (m.document#>>'{fields,mb_release_id}')::uuid::text
                WHEN m.document#>>'{provenance,album,source}' IS DISTINCT FROM 'USER'
                 AND m.document#>>'{provenance,mb_release_id,source}' IS DISTINCT FROM 'USER'
                THEN 'mb:' || ((SELECT jsonb_object_agg(ref_id, mbid) FROM unambiguous)
                               ->> owned.user_track_ref_id::text) END) AS rotation_release
    FROM pool p
"""
_LATEST_EDITION = """
    LEFT JOIN LATERAL (
        SELECT rel.release_id
        FROM catalog.release_track rt
        JOIN catalog.medium medium ON medium.medium_id=rt.medium_id
        JOIN catalog.release rel ON rel.release_id=medium.release_id
        WHERE rt.recording_id=p.recording_id AND rt.deleted_at IS NULL
          AND medium.deleted_at IS NULL AND rel.deleted_at IS NULL
        ORDER BY rel.release_date DESC NULLS LAST, rel.release_id
        LIMIT 1
    ) ed ON true
"""

# For an owner-sized pool with known cardinality, joining the latest editions
# as a set avoids probing the catalogue for every single recording.
_POOL_EDITIONS = """
    LEFT JOIN (
        SELECT DISTINCT ON (rt.recording_id) rt.recording_id, rel.release_id
        FROM catalog.release_track rt
        JOIN catalog.medium medium ON medium.medium_id=rt.medium_id
        JOIN catalog.release rel ON rel.release_id=medium.release_id
        WHERE rt.deleted_at IS NULL AND medium.deleted_at IS NULL AND rel.deleted_at IS NULL
          AND rt.recording_id IN (SELECT recording_id FROM pool)
        ORDER BY rt.recording_id, rel.release_date DESC NULLS LAST, rel.release_id
    ) ed ON ed.recording_id=p.recording_id
"""
_OWNER_METADATA = """
    LEFT JOIN library.user_track_ref owned ON owned.user_track_ref_id=p.user_track_ref_id
      AND owned.user_id=:user_id AND owned.deleted_at IS NULL
      AND owned.recording_id=p.recording_id AND owned.resolution_status='RESOLVED'
    LEFT JOIN library.track_metadata m ON m.user_track_ref_id=owned.user_track_ref_id
)
"""
RELEASE_ROTATION_INPUTS = _RELEASE_KEYS + _LATEST_EDITION + _OWNER_METADATA
SHARED_ROTATION_INPUTS = _RELEASE_KEYS + _POOL_EDITIONS + _OWNER_METADATA

# Preserve the probability of drawing an untagged song. Among tagged songs
# give each release a turn, then rotate cuts inside it. All three orderings
# depend on the UTC day and the signed request seed, including artist admission.
_ROUNDS_SQL = """
, draw AS (
    SELECT CAST(:seed AS text) || '/' ||
           ((now() AT TIME ZONE 'UTC')::date - DATE '2000-01-01')::text || '/' AS prefix
), shuffled AS (
    SELECT r.*,
           sha256(convert_to(prefix || 't/' || recording_id::text, 'UTF8')) AS track_order,
           sha256(convert_to(prefix || 'r/' || rotation_release, 'UTF8')) AS release_order,
           sha256(convert_to(prefix || 'a/' || artist, 'UTF8')) AS artist_order
    FROM rotation_inputs r CROSS JOIN draw
), cuts AS (
    SELECT shuffled.*,
           row_number() OVER (
               PARTITION BY queued, artist, preference, rotation_release
               ORDER BY track_order, recording_id
           ) AS cut,
           first_value(rotation_release IS NULL) OVER (
               PARTITION BY queued, artist, preference ORDER BY track_order, recording_id
           ) AS untagged_first
    FROM shuffled
), rounds AS (
    SELECT cuts.*, row_number() OVER (
        PARTITION BY queued, artist, preference ORDER BY cut,
        {liked_cut}
        ((rotation_release IS NULL)=untagged_first) DESC,
        release_order, track_order, recording_id
    ) AS turn
    FROM cuts
), candidates AS (
    SELECT rounds.*, row_number() OVER (
        PARTITION BY queued, preference ORDER BY turn, {artist_draw}, recording_id
    ) AS lane
    FROM rounds
)
SELECT * FROM candidates
"""

SEEDED_ROUNDS = _ROUNDS_SQL.format(liked_cut="", artist_draw="artist_order")

# V10 draws explicit likes by recording. The smallest track_order always has
# cut=1, so it wins the artist's first turn across tagged and untagged songs.
# Its draw competes for admission, giving every vote a chance without allowing
# a second song by that artist before the other artists have had a turn.
# Subsequent turns still rotate releases. Unrated imports retain V8 ordering.
LIKED_ROUNDS = _ROUNDS_SQL.format(
    liked_cut="CASE WHEN preference='LIKED' THEN track_order END,",
    artist_draw="CASE WHEN preference='LIKED' THEN track_order ELSE artist_order END",
)
