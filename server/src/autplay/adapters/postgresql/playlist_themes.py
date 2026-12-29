"""M04 owner-scoped enrollment, nightly projection and snapshot delivery."""

import hashlib
import json
from collections import Counter
from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from uuid import UUID

from sqlalchemy import text
from sqlalchemy.orm import Session, sessionmaker

from autplay.domain.playlist_themes import (
    MODEL_VERSION,
    Evidence,
    classify,
    title_allowed,
    track_tags,
)

BATCH = 64
_PROOF = "encode(sha256(convert_to(p.name, 'UTF8')), 'hex')"
# A title proof belongs to this owner and this list. Legacy title-only enrollments
# must be confirmed again by the naming device before they can be used.
_NAME = """encode(sha256(convert_to(
    p.owner_user_id::text || ':' || p.playlist_id::text || ':' || p.name, 'UTF8')), 'hex')"""
_ELIGIBLE = """
    p.deleted_at IS NULL AND p.playlist_type='MANUAL'
    AND u.status='ACTIVE' AND u.deleted_at IS NULL
"""
_ENROLL = text(f"""
    INSERT INTO playlist.wave_analysis (playlist_id, name_digest)
    SELECT p.playlist_id, {_NAME}
    FROM playlist.playlist p JOIN account.user_account u ON u.user_id=p.owner_user_id
    JOIN jsonb_each_text(CAST(:proof AS jsonb)) requested ON p.playlist_id=requested.key::uuid
    WHERE p.owner_user_id=:owner AND requested.value={_PROOF} AND {_ELIGIBLE}
    ORDER BY p.playlist_id
    ON CONFLICT (playlist_id) DO UPDATE SET
        name_digest=excluded.name_digest, signature=NULL, input_digest=NULL, topics='{{}}'::jsonb
    WHERE wave_analysis.name_digest<>excluded.name_digest
""")
_READ = text(f"""
    SELECT a.playlist_id, p.name, a.signature, a.input_digest, a.topics, a.checked_night
    FROM playlist.wave_analysis a JOIN playlist.playlist p USING(playlist_id)
    JOIN account.user_account u ON u.user_id=p.owner_user_id
    JOIN jsonb_each_text(CAST(:proof AS jsonb)) requested ON p.playlist_id=requested.key::uuid
    WHERE p.owner_user_id=:owner AND requested.value={_PROOF} AND {_ELIGIBLE}
        AND a.checked_night BETWEEN :oldest AND :today
        AND a.name_digest={_NAME} AND a.signature IS NOT NULL AND a.topics<>'{{}}'::jsonb
""")


def playlist_snapshot(
    sessions: sessionmaker[Session],
    owner: UUID,
    proofs: dict[UUID, str],
    *,
    read_only: bool = False,
    now: datetime | None = None,
) -> dict[str, object]:
    """Synced devices may read an existing confirmation without enrolling imports."""
    if not proofs:
        return {}
    params = {"owner": owner, "proof": json.dumps({str(k): v for k, v in proofs.items()})}
    if not read_only:
        with sessions.begin() as session:
            session.execute(_ENROLL, params)
    today = (now or datetime.now(UTC)).astimezone(UTC).date()
    with sessions.begin() as session:
        # Membership, exclusions and metadata must come from the same snapshot as
        # the owner's confirmation. Never run inference on the request path.
        session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
        rows = session.execute(
            _READ, {**params, "today": today, "oldest": today - timedelta(days=2)}
        ).all()
        if not rows:
            return {}
        current = _inputs(session, {row.playlist_id: row.name for row in rows})
        return {
            str(row.playlist_id): {
                "owner_user_id": str(owner),
                "playlist_id": str(row.playlist_id),
                "signature": row.signature,
                "topics": row.topics,
                "expires_ms": int(
                    datetime.combine(
                        row.checked_night + timedelta(days=3), datetime.min.time(), tzinfo=UTC
                    ).timestamp()
                    * 1000
                ),
            }
            for row in rows
            if current[row.playlist_id][1:] == (row.signature, row.input_digest)
        }


_DUE = text(f"""
    SELECT a.playlist_id, p.name, a.name_digest, a.input_digest, a.xmin::text AS cache_version
    FROM playlist.wave_analysis a JOIN playlist.playlist p USING(playlist_id)
    JOIN account.user_account u ON u.user_id=p.owner_user_id
    WHERE {_ELIGIBLE} AND a.name_digest={_NAME}
        AND (a.checked_night IS NULL OR a.checked_night < :night)
    ORDER BY a.checked_night NULLS FIRST, a.playlist_id LIMIT :batch
""")
_TRACKS = text("""
    WITH excluded_recordings AS (
        SELECT DISTINCT x.user_id, coalesce(x.recording_id, i.source_recording_id) AS recording
        FROM library.user_track_preference v
        JOIN library.user_track_ref x USING(user_track_ref_id)
        LEFT JOIN playlist.imported_track_reference i USING(user_track_ref_id)
        WHERE (v.excluded_from_taste OR v.preference='DISLIKED') AND x.deleted_at IS NULL
          AND x.user_id IN (SELECT owner_user_id FROM playlist.playlist WHERE playlist_id=ANY(:ids))
    )
    SELECT e.playlist_id, t.user_track_ref_id,
        coalesce(t.recording_id, imported.source_recording_id) AS recording,
        blocked.recording IS NOT NULL OR v.excluded_from_taste OR v.preference='DISLIKED',
        m.document#>'{fields,genres}',m.document#>'{fields,moods}',m.document#>'{fields,activities}'
    FROM (SELECT DISTINCT playlist_id, user_track_ref_id FROM playlist.playlist_entry
          WHERE playlist_id=ANY(:ids) AND removed_at IS NULL) e
    JOIN playlist.playlist p USING(playlist_id)
    JOIN library.user_track_ref t ON t.user_track_ref_id=e.user_track_ref_id
        AND t.user_id=p.owner_user_id AND t.deleted_at IS NULL
    LEFT JOIN library.track_metadata m ON m.user_track_ref_id=t.user_track_ref_id
    LEFT JOIN library.user_track_preference v ON v.user_track_ref_id=t.user_track_ref_id
    LEFT JOIN playlist.imported_track_reference imported
        ON imported.user_track_ref_id=t.user_track_ref_id
    LEFT JOIN excluded_recordings blocked ON blocked.user_id=t.user_id
        AND blocked.recording=coalesce(t.recording_id, imported.source_recording_id)
    ORDER BY e.playlist_id,t.user_track_ref_id
""")


def _inputs(session: Session, names: dict[UUID, str]) -> dict[UUID, tuple[Evidence, str, str]]:
    # Match the Android signature over the exact title and sorted, unique server refs.
    hashes = {key: hashlib.sha256(name.encode()) for key, name in names.items()}
    counts: dict[UUID, Counter[str]] = {key: Counter() for key in names}
    sizes: Counter[UUID] = Counter()
    rows = session.execute(_TRACKS, {"ids": list(names)}, execution_options={"yield_per": 256})
    # Keep every reference in the wire signature, but give each known recording
    # at most one vote per theme. The query groups rows by playlist.
    previous = None
    seen: dict[UUID, set[str]] = {}
    for key, ref, recording, blocked, genres, moods, activities in rows:
        if key != previous:
            seen.clear()
            previous = key
        hashes[key].update(("\n" + str(ref)).encode())
        if blocked:
            continue
        tags = track_tags(genres=genres, moods=moods, activities=activities)
        if not recording or recording not in seen:
            sizes[key] += 1
        if recording:
            existing = seen.setdefault(recording, set())
            tags -= existing
            existing.update(tags)
        counts[key].update(tags)
    result = {}
    for key, name in names.items():
        evidence = Evidence(name, sizes[key], dict(counts[key]))
        signature = hashes[key].hexdigest()
        inputs = json.dumps([MODEL_VERSION, signature, sizes[key], counts[key]], sort_keys=True)
        result[key] = evidence, signature, hashlib.sha256(inputs.encode()).hexdigest()
    return result


def analyze_due(
    sessions: sessionmaker[Session],
    now: datetime,
    *,
    hour_utc: int = 0,
    predict: Callable[[list[str]], list[list[float]]],
) -> int:
    """At most one batch per tick across workers. Resume unfinished lists during the night."""
    shifted = now.astimezone(UTC) - timedelta(hours=hour_utc)
    if shifted.hour >= 4:
        return 0
    night = shifted.date()
    with sessions.begin() as session:
        if not session.scalar(text("SELECT pg_try_advisory_xact_lock(118, 4)")):
            return 0
        due = session.execute(_DUE, {"night": night, "batch": BATCH}).all()
        if not due:
            return 0
        names = {row.playlist_id: row.name for row in due}
        inputs = _inputs(session, names)
        changed = [row.playlist_id for row in due if row.input_digest != inputs[row.playlist_id][2]]
        active = [
            key for key in changed if inputs[key][0].tracks and title_allowed(inputs[key][0].title)
        ]
        labels: dict[UUID, dict[str, float]] = {}
        if active:
            predictions = predict([inputs[key][0].title for key in active])
            for key, scores in zip(active, predictions, strict=True):
                labels[key] = classify(inputs[key][0], scores)
        # A cache hit can become stale while a different playlist is scored. Re-read the
        # whole batch after inference without holding playlist or library row locks.
        current = _inputs(session, names) if active else inputs
        updates = []
        for row in due:
            key = row.playlist_id
            _, signature, digest = inputs[key]
            unchanged = current[key][2] == digest
            # Invalidate the previous projection too. NULL keeps it due for the next tick.
            updates.append(
                {
                    "key": key,
                    "night": night if unchanged else None,
                    "name": row.name_digest,
                    "version": row.cache_version,
                    "digest": digest if unchanged else None,
                    "signature": signature if unchanged else None,
                    "labels": json.dumps(labels.get(key, {}) if unchanged else {}),
                }
            )
        # Compare the cache row version only within this transaction. Never publish or
        # invalidate over a newer projection, even if it carries the same input digest.
        session.execute(
            text(f"""
            UPDATE playlist.wave_analysis a SET checked_night=:night,
                signature=:signature, input_digest=:digest,
                topics=CASE WHEN a.input_digest=:digest THEN a.topics
                            ELSE CAST(:labels AS jsonb) END
            FROM playlist.playlist p, account.user_account u
            WHERE a.playlist_id=:key AND p.playlist_id=a.playlist_id AND u.user_id=p.owner_user_id
                AND a.xmin::text=:version
                AND a.name_digest=:name AND a.name_digest={_NAME} AND {_ELIGIBLE}
        """),
            updates,
        )
        return len(due)
