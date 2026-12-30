"""QA167 similarity to the owner's other liked and deliberately played songs."""

from uuid import UUID

from sqlalchemy import text
from sqlalchemy.orm import Session

from .qa167_vectors import MODEL, VISIBLE_AUDIO_KEYS_SQL

# Check permission as well as existence. Ordinary requests never provision the
# optional operator-managed index. A genuine failure of a query still surfaces.
_AVAILABLE = """
SELECT coalesce(has_table_privilege(to_regclass('ml.qa167_vector'),'SELECT'),false)
"""

# Use one fitted space. Match the live owner entry, bytes, reference and
# canonical variant before touching an embedding. Materialize only identifiers
# for the full library. Read the winning profile as a scalar subquery so that
# even a low row estimate for live cannot repeat its aggregation per song.
_LIVE_PROFILE_SQL = (
    "WITH visible AS ("
    + VISIBLE_AUDIO_KEYS_SQL
    + """
), live AS MATERIALIZED (
    SELECT v.recording_id, v.library_entry_id, v.audio_variant_id, q.profile_sha256
    FROM visible v JOIN ml.qa167_vector q
      ON q.user_id=:owner AND q.model_sha256=:model AND q.recording_id=v.recording_id
     AND q.library_entry_id=v.library_entry_id AND q.user_track_ref_id=v.user_track_ref_id
     AND q.audio_variant_id=v.audio_variant_id AND q.input_sha256=v.input_sha256
), profile AS (
    SELECT profile_sha256 FROM live GROUP BY profile_sha256
    ORDER BY count(*) DESC, profile_sha256 LIMIT 1
)
"""
)

# Filter the discovery shortlist before sampling, without loading the embeddings.
# A stale entry or a vector from a different space must not take a candidate slot.
PROFILE_RECORDINGS_SQL = (
    _LIVE_PROFILE_SQL
    + "SELECT recording_id FROM live WHERE profile_sha256=(SELECT profile_sha256 FROM profile)"
)

# Hash each input set even with a generic prepared plan. Sort narrow keys
# before fetching large embeddings so the ordered sums can stream their input.
# Normalize inside the bounded lookup and keep subtraction and cosine behind
# projection boundaries to avoid evaluating them again for each fallback.
_SIMILARITY_SQL = (
    _LIVE_PROFILE_SQL
    + """, songs AS MATERIALIZED (
    SELECT l.*, l.recording_id IN (SELECT unnest(CAST(:likes AS uuid[]))) AS liked,
           l.recording_id IN (SELECT unnest(CAST(:organic AS uuid[]))) AS played,
           l.recording_id IN (SELECT unnest(CAST(:candidates AS uuid[]))) AS candidate
    FROM live l WHERE l.profile_sha256=(SELECT profile_sha256 FROM profile)
    ORDER BY l.recording_id
), vectors AS NOT MATERIALIZED (
    SELECT s.*, v.unit
    FROM songs s CROSS JOIN LATERAL (
        SELECT l2_normalize(q.embedding) AS unit FROM ml.qa167_vector q
        WHERE q.user_id=:owner AND q.profile_sha256=s.profile_sha256
          AND q.recording_id=s.recording_id AND q.audio_variant_id=s.audio_variant_id
          AND q.library_entry_id=s.library_entry_id
        LIMIT 1
    ) v
), centres AS MATERIALIZED (
    SELECT sum(unit ORDER BY recording_id) FILTER (WHERE liked) AS likes,
           count(*) FILTER (WHERE liked) AS nl,
           sum(unit ORDER BY recording_id) FILTER (WHERE played) AS plays,
           count(*) FILTER (WHERE played) AS np
    FROM vectors WHERE liked OR played
), others AS (
    SELECT recording_id, profile_sha256, unit,
           CASE WHEN liked AND nl>1 THEN likes-unit WHEN NOT liked THEN likes END AS a,
           CASE WHEN played AND np>1 THEN plays-unit WHEN NOT played THEN plays END AS b
    FROM vectors CROSS JOIN centres WHERE candidate
    OFFSET 0
), distances AS MATERIALIZED (
    SELECT recording_id, profile_sha256,
           CASE WHEN vector_norm(a)>1e-6 THEN 1-(unit <=> a) END AS liked_cos,
           CASE WHEN vector_norm(b)>1e-6 THEN 1-(unit <=> b) END AS played_cos
    FROM others
), scored AS (
    SELECT recording_id, profile_sha256,
           coalesce(0.65*liked_cos + 0.35*played_cos, liked_cos, played_cos) AS similarity
    FROM distances
)
SELECT recording_id, round(1000000*greatest(-1.0,least(1.0,similarity)))::integer AS ppm,
       profile_sha256 FROM scored WHERE similarity IS NOT NULL
"""
)


def audio_index_available(session: Session) -> bool:
    return bool(session.scalar(text(_AVAILABLE)))


def audio_scores(
    session: Session,
    owner: UUID,
    candidates: set[UUID],
    likes: set[UUID],
    organic: set[UUID],
    *,
    index_checked: bool = False,
) -> dict[UUID, tuple[int, str]]:
    """Return bounded leave-one-out scores only, never raw embeddings or seed IDs."""
    if not candidates or not (likes or organic):
        return {}
    if not index_checked and not audio_index_available(session):
        return {}
    rows = session.execute(
        text(_SIMILARITY_SQL),
        dict(
            owner=owner,
            model=MODEL,
            candidates=sorted(candidates),
            likes=sorted(likes),
            organic=sorted(organic),
        ),
    )
    return {recording: (ppm, profile) for recording, ppm, profile in rows}
