"""Optional operator-installed QA167 vectors, independent of CLAP and Alembic head.

The caller supplies the authenticated owner and owns the transaction. Only import
trusted local encoder output. profile_sha256 identifies the exact fitted NPZ bytes.
This module can also be loaded standalone on a schema-0099 server.
"""

import hashlib
import math
import re
from collections import Counter
from dataclasses import dataclass
from typing import Any
from uuid import UUID

from pgvector import Vector
from sqlalchemy import text
from sqlalchemy.orm import Session

# Pinned here so the operator does not need to deploy new application dependencies.
MODEL = "335486f052b77ba35fdf8ebe6997ba8d9687a3371dacd77b741573c2cfbe49cc"
_SHA = re.compile("[0-9a-f]{64}")


@dataclass(frozen=True)
class Neighbor:
    recording_id: UUID
    user_track_ref_id: UUID
    audio_variant_id: UUID
    similarity: float


def install(session: Session) -> None:
    """Explicit, transaction-scoped installation. Ordinary reads never create tables."""
    session.execute(text("SELECT pg_advisory_xact_lock(hashtextextended('ml.qa167_vector', 0))"))
    session.execute(
        text("""
        CREATE TABLE IF NOT EXISTS ml.qa167_profile (
            profile_sha256 text PRIMARY KEY CHECK (profile_sha256 ~ '^[0-9a-f]{64}$'),
            model_sha256 text NOT NULL CHECK (model_sha256 ~ '^[0-9a-f]{64}$'),
            dimensions integer NOT NULL CHECK (dimensions BETWEEN 1 AND 9347),
            UNIQUE (profile_sha256, model_sha256, dimensions)
        )
    """)
    )
    session.execute(
        text("""
        CREATE TABLE IF NOT EXISTS ml.qa167_vector (
            user_id uuid NOT NULL REFERENCES account.user_account ON DELETE CASCADE,
            library_entry_id uuid NOT NULL REFERENCES library.library_entry ON DELETE CASCADE,
            user_track_ref_id uuid NOT NULL REFERENCES library.user_track_ref ON DELETE CASCADE,
            recording_id uuid NOT NULL REFERENCES catalog.recording ON DELETE CASCADE,
            audio_variant_id uuid NOT NULL REFERENCES vault.audio_variant ON DELETE CASCADE,
            input_sha256 bytea NOT NULL CHECK (octet_length(input_sha256)=32),
            profile_sha256 text NOT NULL,
            model_sha256 text NOT NULL,
            embedding vector NOT NULL CHECK (vector_norm(embedding) BETWEEN 1e-8 AND 1e8),
            dimensions integer GENERATED ALWAYS AS (vector_dims(embedding)) STORED,
            created_at timestamptz NOT NULL DEFAULT now(),
            PRIMARY KEY (user_id, profile_sha256, recording_id, audio_variant_id, library_entry_id),
            FOREIGN KEY (profile_sha256, model_sha256, dimensions)
                REFERENCES ml.qa167_profile (profile_sha256, model_sha256, dimensions)
        )
    """)
    )
    # Avoid a scan for every deleted entry during a music-account reset.
    session.execute(
        text("""
        CREATE INDEX IF NOT EXISTS ix_qa167_entry ON ml.qa167_vector (library_entry_id)
    """)
    )


def _installed(session: Session) -> bool:
    return bool(session.scalar(text("SELECT to_regclass('ml.qa167_vector') IS NOT NULL")))


# Same Vault authority as QA167 tag publication. Pin the active entry as well as
# its reference: removing and re-adding a track cannot resurrect the old vector.
# Join on the unique variant key. Keep the recording match as a separate
# fail-closed check: estimating both correlated IDs as independent join keys
# produces a one-row estimate even for a library of thousands of songs.
_AUDIO = """
    FROM library.user_track_ref u
    JOIN library.library_entry l USING(user_id,user_track_ref_id)
    JOIN account.user_account a USING(user_id)
    JOIN vault.recording_canonical_variant c USING(recording_id)
    JOIN vault.audio_variant v ON v.audio_variant_id=c.audio_variant_id
                              AND coalesce(v.recording_id=c.recording_id,false)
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
    SELECT u.recording_id, u.user_track_ref_id, l.library_entry_id, v.audio_variant_id,
           encode(o.sha256,'hex') AS digest, m.document->>'qa167_withdrawn' AS withdrawn
"""
    + _AUDIO
    + " AND u.recording_id=ANY(:ids) ORDER BY u.user_track_ref_id"
)


def _digest(value: object) -> str:
    if not isinstance(value, str) or not _SHA.fullmatch(value):
        raise ValueError("Invalid QA167 SHA256")
    return value


def _vector(values: object) -> Vector:
    if (
        not isinstance(values, list)
        or not 1 <= len(values) <= 9347
        or not all(type(v) in (float, int) and -1e8 <= v <= 1e8 for v in values)
        or not 1e-8 <= math.hypot(*values) <= 1e8
    ):
        raise ValueError("Invalid QA167 vector")
    return Vector(values)


def publish_vectors(
    session: Session, owner: UUID, rows: list[dict[str, Any]], *, apply: bool = False
) -> Counter[str]:
    """Preview or insert a single-profile batch. Conflicts abort the caller's transaction."""
    if not 1 <= len(rows) <= 100:
        raise ValueError("Supply 1 to 100 QA167 vectors")
    items: dict[UUID, tuple[UUID, str, Vector]] = {}
    profile = _digest(rows[0].get("profile_sha256"))
    for row in rows:
        recording = UUID(str(row.get("recording_id")))
        if (
            row.get("model_sha256") != MODEL
            or row.get("profile_sha256") != profile
            or recording in items
        ):
            raise ValueError("Mixed QA167 model/profile or duplicate recording")
        items[recording] = (
            UUID(str(row.get("variant_id"))),
            _digest(row.get("input_sha256")),
            _vector(row.get("vector")),
        )
    dims = {value.dimensions() for _, _, value in items.values()}
    if len(dims) != 1:
        raise ValueError("Mixed QA167 dimensions")
    params = {
        "owner": owner,
        "ids": list(items),
        "profile": profile,
        "model": MODEL,
        "dims": dims.pop(),
    }
    installed = _installed(session)
    if apply and not installed:
        raise ValueError("Install QA167 vector storage before publishing")
    targets = session.execute(
        text(_TARGETS + (" FOR SHARE OF u, l, c, v, o" if apply else "")), params
    ).all()
    counts = Counter(unavailable=len(items) - len(targets))
    pending: dict[UUID, dict[str, Any]] = {}
    for target in targets:
        variant, digest, vector = items[target.recording_id]
        if variant != target.audio_variant_id or digest != target.digest:
            counts["stale"] += 1
        elif target.withdrawn == "true":
            counts["protected"] += 1
        else:
            pending[target.library_entry_id] = {
                "owner": owner,
                "entry": target.library_entry_id,
                "ref": target.user_track_ref_id,
                "recording": target.recording_id,
                "variant": variant,
                "digest": bytes.fromhex(digest),
                "profile": profile,
                "model": MODEL,
                "vector": vector,
            }
    if installed and pending:
        if apply:
            session.execute(
                text("""
                INSERT INTO ml.qa167_profile (profile_sha256, model_sha256, dimensions)
                VALUES (:profile, :model, :dims) ON CONFLICT DO NOTHING
            """),
                params,
            )
        # Serialize writers for the same profile, including concurrent first publication.
        check = (
            "SELECT model_sha256, dimensions FROM ml.qa167_profile WHERE profile_sha256=:profile"
        )
        shape = session.execute(
            text(check + (" FOR UPDATE" if apply else "")), params
        ).one_or_none()
        if shape is not None and tuple(shape) != (MODEL, params["dims"]):
            raise ValueError("QA167 profile dimension or model conflict")
        existing = session.execute(
            text("""
            SELECT library_entry_id, recording_id, audio_variant_id, user_track_ref_id,
                   input_sha256, sha256(vector_send(embedding)) AS fingerprint
            FROM ml.qa167_vector
            WHERE user_id=:owner AND profile_sha256=:profile AND library_entry_id=ANY(:entries)
        """),
            {**params, "entries": list(pending)},
        )
        for saved in existing:
            item = pending.get(saved.library_entry_id)
            if (
                item is None
                or item["recording"] != saved.recording_id
                or item["variant"] != saved.audio_variant_id
            ):
                continue
            if (
                saved.input_sha256 != item["digest"]
                or saved.user_track_ref_id != item["ref"]
                or saved.fingerprint != hashlib.sha256(item["vector"].to_binary()).digest()
            ):
                raise ValueError("QA167 vector conflict")
            del pending[saved.library_entry_id]
            counts["unchanged"] += 1
    counts["eligible"] = len(pending)
    if apply and pending:
        session.execute(
            text("""
            INSERT INTO ml.qa167_vector
              (user_id, library_entry_id, user_track_ref_id, recording_id, audio_variant_id,
               input_sha256, profile_sha256, model_sha256, embedding)
            VALUES (:owner,:entry,:ref,:recording,:variant,:digest,:profile,:model,
                    CAST(:vector AS vector))
        """),
            [{**item, "vector": item["vector"].to_text()} for item in pending.values()],
        )
        counts["applied"] = len(pending)
    return counts


_AUDIO_KEYS = """
    SELECT u.recording_id, u.user_track_ref_id, l.library_entry_id, v.audio_variant_id,
           o.sha256 AS input_sha256"""
_CURRENT_AUDIO = _AUDIO + " AND coalesce(m.document->>'qa167_withdrawn','false')<>'true'"
ALL_AUDIO_SQL = _AUDIO_KEYS + ", r.normalized_title" + _CURRENT_AUDIO

# Do not let a later listen/positive portable signal undo a manual exclusion.
_EXCLUSION_RULES = """
    WITH portable AS (
        SELECT DISTINCT ON (user_track_ref_id)
               user_track_ref_id, interaction
        FROM library.portable_taste_signal
        WHERE user_id=:owner AND updated_at<=now()
          AND occurred_at_ms<=floor(extract(epoch FROM now())*1000)::bigint
        ORDER BY user_track_ref_id, occurred_at_ms DESC, record_id
    ), artist_rules AS MATERIALIZED (
        SELECT document->>'artist_id' AS artist_key FROM account.portable_record
        WHERE user_id=:owner AND kind='ARTIST_EXCLUSION' AND document->'excluded'='true'::jsonb
    ), blocked_recordings AS (
        SELECT r.recording_id
        FROM artist_rules rule
        JOIN identity.external_reference x ON 'mb:' || x.external_id = rule.artist_key
        JOIN identity.source_provider p USING(provider_id)
        JOIN catalog.artist_credit_name credit ON credit.artist_id=x.artist_id
        JOIN catalog.recording r ON r.artist_credit_id=credit.artist_credit_id
        WHERE p.provider_key='musicbrainz' AND x.external_entity_type='ARTIST'
          AND x.market_scope='GLOBAL' AND x.deleted_at IS NULL
    )
"""
_FILTER_VISIBLE = """
        SELECT audio.*
        FROM audio
        LEFT JOIN library.user_track_preference p USING(user_track_ref_id)
        WHERE NOT coalesce(p.excluded_from_taste,false)
          AND coalesce(p.preference,'NEUTRAL')<>'DISLIKED'
          AND audio.user_track_ref_id NOT IN (
              SELECT user_track_ref_id FROM portable
              WHERE interaction IN ('EXCLUDE','DISLIKE') AND user_track_ref_id IS NOT NULL
          )
          AND CASE WHEN EXISTS (SELECT FROM artist_rules)
                   THEN audio.recording_id NOT IN (SELECT recording_id FROM blocked_recordings)
                   ELSE true END
"""

VISIBLE_AUDIO_SQL = _EXCLUSION_RULES + ", audio AS (" + ALL_AUDIO_SQL + ")" + _FILTER_VISIBLE

# Recommendation scoring needs identity and content checks, not titles. Finish
# the Vault joins before applying the exclusion predicates. Folding them into
# the joins makes PostgreSQL underestimate large libraries and probe the same
# indexes once per track instead of joining the sets.
VISIBLE_AUDIO_KEYS_SQL = (
    _EXCLUSION_RULES
    + ", audio AS MATERIALIZED ("
    + _AUDIO_KEYS
    + _CURRENT_AUDIO
    + ")"
    + _FILTER_VISIBLE
)

# The active owner/reference, entry, canonical variant and vector keys are unique.
# A correlated probe with the full primary key prevents a repeated scan of visible
# even when the planner estimates only a single qualifying owner recording.
_NEIGHBORS = (
    "WITH visible AS MATERIALIZED ("
    + VISIBLE_AUDIO_SQL
    + """
    ), candidates AS NOT MATERIALIZED (
        SELECT v.recording_id, v.user_track_ref_id, v.audio_variant_id, v.normalized_title,
               q.embedding
        FROM visible v CROSS JOIN LATERAL (
            SELECT embedding FROM ml.qa167_vector q
            WHERE q.user_id=:owner AND q.profile_sha256=:profile AND q.model_sha256=:model
              AND q.recording_id=v.recording_id AND q.audio_variant_id=v.audio_variant_id
              AND q.library_entry_id=v.library_entry_id AND q.user_track_ref_id=v.user_track_ref_id
              AND q.input_sha256=v.input_sha256
            LIMIT 1
        ) q
    ), seed AS MATERIALIZED (
        SELECT subvector(embedding,1,9347) AS embedding, normalized_title
        FROM candidates WHERE recording_id=:recording
    )
    SELECT c.recording_id, c.user_track_ref_id, c.audio_variant_id,
           1 - (c.embedding <=> seed.embedding) AS similarity
    FROM seed CROSS JOIN candidates c
    WHERE c.recording_id<>:recording AND NOT (c.recording_id=ANY(CAST(:excluded AS uuid[])))
      AND (nullif(btrim(seed.normalized_title),'') IS NULL
           OR c.normalized_title IS DISTINCT FROM seed.normalized_title)
    ORDER BY similarity DESC, c.recording_id
    LIMIT :limit
"""
)


def neighbors(
    session: Session,
    owner: UUID,
    recording_id: UUID,
    profile_sha256: str,
    *,
    limit: int = 20,
    excluded_recording_ids: tuple[UUID, ...] = (),
) -> list[Neighbor]:
    """Exact cosine, one profile and one live owner snapshot. Never fall back to CLAP."""
    profile = _digest(profile_sha256)
    if type(limit) is not int or not 1 <= limit <= 100 or len(excluded_recording_ids) > 10_000:
        raise ValueError("Invalid QA167 neighbor bounds")
    if not _installed(session):
        return []
    result = session.execute(
        text(_NEIGHBORS),
        {
            "owner": owner,
            "profile": profile,
            "model": MODEL,
            "recording": recording_id,
            "excluded": list(excluded_recording_ids),
            "limit": limit,
        },
    )
    return [Neighbor(*row) for row in result]
