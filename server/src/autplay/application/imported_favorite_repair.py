"""Explicit, single-owner correction of historical automatic favorite exclusions."""

from __future__ import annotations

import hashlib
import json
from collections import Counter
from collections.abc import Mapping, Sequence
from typing import Any
from uuid import UUID, uuid5

import rfc8785
from sqlalchemy import text
from sqlalchemy.orm import Session, sessionmaker

from autplay.application.sync import _acquire_sync_owner_publish_lock

# Read all preference events, not just import events. A subsequent explicit action,
# even one returning to the same value, invalidates the original automatic decision.
_CANDIDATES = """
WITH favorites AS (
    SELECT DISTINCT e.user_track_ref_id
    FROM importing.collection_import c JOIN importing.import_entry e USING(import_job_id)
    WHERE c.owner=:owner AND c.action='FAVORITES' AND c.state='SAVED' AND (
        c.provider='yandex' OR
        (c.provider='soundcloud' AND c.snapshot->'catalog_selection'='true'::jsonb)
    )
), events AS (
    SELECT DISTINCT ON (aggregate_id) aggregate_id, event_id, payload, event_type,
           origin_device_id, server_row_version, operation,
           count(*) OVER (PARTITION BY aggregate_id) AS event_count
    FROM sync.sync_event
    WHERE user_id=:owner AND aggregate_type='USER_TRACK_PREFERENCE'
    ORDER BY aggregate_id,server_sequence DESC
)
SELECT p.user_track_ref_id AS ref, p.row_version, p.liked_at_ms, u.recording_id,
       floor(extract(epoch FROM p.updated_at)*1000)::bigint AS current_ms,
       favorites.user_track_ref_id IS NOT NULL AS confirmed, link.source_recording_id,
       p.preference, p.excluded_from_taste, p.rating, p.updated_by_event_id,
       i.ref IS NOT NULL AS device_edit,
       events.event_id, events.payload, events.event_type, events.origin_device_id,
       events.server_row_version, events.operation, events.event_count
FROM library.user_track_preference p
JOIN library.user_track_ref u USING(user_track_ref_id)
JOIN library.library_entry l USING(user_track_ref_id,user_id)
LEFT JOIN favorites USING(user_track_ref_id)
LEFT JOIN playlist.imported_track_reference link USING(user_track_ref_id)
LEFT JOIN events ON events.aggregate_id=p.user_track_ref_id
LEFT JOIN (
    SELECT DISTINCT aggregate_id AS ref FROM sync.device_event_inbox
    WHERE user_id=:owner AND aggregate_type='USER_TRACK_PREFERENCE'
) i ON i.ref=p.user_track_ref_id
WHERE u.user_id=:owner AND u.deleted_at IS NULL AND l.removed_at IS NULL AND l.source='IMPORT'
ORDER BY p.user_track_ref_id
"""

# The regular UPDATE trigger supplies both the new version and the database timestamp.
# Publish a normal projection, never a synthetic user action or a historical listening event.
_PUBLISH = """
WITH requested AS (
    SELECT * FROM jsonb_to_recordset(CAST(:changes AS jsonb))
        AS x(ref uuid, version bigint, event_id uuid)
), changed AS (
    UPDATE library.user_track_preference p SET excluded_from_taste=:excluded
    FROM requested x
    WHERE p.user_track_ref_id=x.ref AND p.row_version=x.version
      AND p.preference='LIKED' AND p.excluded_from_taste<>:excluded
    RETURNING p.user_track_ref_id, p.preference, p.rating, p.liked_at_ms,
              p.excluded_from_taste, p.row_version, p.updated_at, x.event_id
)
INSERT INTO sync.sync_event (
    event_id,user_id,event_type,schema_version,aggregate_type,aggregate_id,
    operation,server_row_version,payload
)
SELECT event_id,:owner,'EXTERNAL_COLLECTION_PROJECTED',1,'USER_TRACK_PREFERENCE',
       user_track_ref_id,'UPSERT',row_version,jsonb_build_object(
           'server_user_track_ref_id',user_track_ref_id,
           'preference',preference,'rating',rating,'liked_at_ms',liked_at_ms,
           'excluded_from_taste',excluded_from_taste,
           'updated_at_ms',floor(extract(epoch FROM updated_at)*1000)::bigint
       )
FROM changed ORDER BY user_track_ref_id
RETURNING aggregate_id, payload
"""

_REVISE_COPIES = """
WITH revisions AS (
    SELECT * FROM jsonb_to_recordset(CAST(:revisions AS jsonb))
        AS x(track_key text, document jsonb, digest text)
), boundary AS (
    SELECT greatest(clock_timestamp(),max(updated_at)+interval '1 microsecond') AS next_time
    FROM account.portable_record WHERE user_id=:owner
)
UPDATE account.portable_record original SET
    document=x.document, content_hash=decode(x.digest, 'hex'), updated_at=b.next_time
FROM revisions x CROSS JOIN boundary b
WHERE original.user_id=:owner AND original.kind='PREFERENCE'
  AND original.document->>'track_key'=x.track_key
RETURNING original.record_id
"""


def _event_id(operation: UUID, owner: UUID, ref: UUID, rollback: bool) -> UUID:
    # No extra client fields or schema changes. The operation UUID identifies the
    # exact committed projections that may be reverted while their version is current.
    return uuid5(operation, f"favorite-exclusion:v1:{owner}:{ref}:{rollback}")


def _unchanged(row: Mapping[str, Any], *, rollback: bool) -> bool:
    payload = row["payload"]
    excluded = not rollback
    return (
        row["preference"] == "LIKED"
        and row["excluded_from_taste"] is excluded
        and row["rating"] is None
        and row["updated_by_event_id"] is None
        and not row["device_edit"]
        and row["operation"] == "UPSERT"
        and isinstance(payload, dict)
        and payload.get("server_user_track_ref_id") == str(row["ref"])
        and payload.get("preference") == "LIKED"
        and payload.get("excluded_from_taste") is excluded
        and payload.get("rating") is None
        and payload.get("liked_at_ms") == row["liked_at_ms"]
        and type(payload.get("updated_at_ms")) is int
    )


def _matches(
    row: Mapping[str, Any], portable: Mapping[str, list[dict[str, Any]]], rollback: bool
) -> bool:
    if not _unchanged(row, rollback=rollback):
        return False
    if not rollback and (row["event_count"] != 1 or row["server_row_version"] != 1):
        return False
    # A portable round trip may advance only the timestamp, without a change
    # event. Accept such a revision only with its matching current account copy.
    key = str(row["recording_id"] or row["ref"])
    copies = portable.get(key, [])
    direct = row["event_type"] == "EXTERNAL_COLLECTION_PROJECTED"
    if not copies:
        return direct and (rollback or int(row["row_version"]) == 1)
    copy = copies[0]
    timestamps = {row["current_ms"]}
    if direct:
        timestamps.add(row["payload"]["updated_at_ms"])
    return (
        len(copies) == 1
        and copy.get("preference") == "LIKED"
        and copy.get("excluded_from_taste") is row["excluded_from_taste"]
        and copy.get("rating") is None
        and copy.get("liked_at_ms") == row["liked_at_ms"]
        and copy.get("updated_at_ms") in timestamps
        and (rollback or int(row["row_version"]) in (1, 2))
    )


def _plan(
    rows: Sequence[dict[str, Any]],
    portable: Mapping[str, list[dict[str, Any]]],
    owner: UUID,
    operation: UUID,
    rollback: bool,
) -> list[dict[str, Any]]:
    sources: dict[UUID, set[tuple[int, int | None]]] = {}
    blocked: set[UUID] = set()
    originals: set[UUID] = set()
    keys = Counter(row["recording_id"] or row["ref"] for row in rows)
    if not rollback:
        for row in rows:
            if (
                row["confirmed"]
                and row["event_type"] == "EXTERNAL_COLLECTION_PROJECTED"
                and row["origin_device_id"] is None
                and keys[row["recording_id"] or row["ref"]] == 1
                and _matches(row, portable, False)
            ):
                originals.add(row["ref"])
                if row["source_recording_id"] is not None:
                    proof = sources.setdefault(row["source_recording_id"], set())
                    # The phone may have exported either the original projection
                    # or the same like after its portable timestamp was refreshed.
                    proof.add((row["payload"]["updated_at_ms"], row["liked_at_ms"]))
                    proof.add((row["current_ms"], row["liked_at_ms"]))
            elif row["source_recording_id"] is not None:
                # Never infer a portable like from conflicting imported versions.
                blocked.add(row["source_recording_id"])
    changes = []
    for row in rows:
        ref = row["ref"]
        key = row["recording_id"] or ref
        if keys[key] != 1:
            continue
        if rollback:
            if not (
                row["event_id"] == _event_id(operation, owner, ref, False)
                and row["row_version"] == row["server_row_version"]
                and _matches(row, portable, True)
            ):
                continue
        elif ref not in originals and not (
            row["event_type"] == "PORTABLE_TRACK_PREFERENCE_PROJECTED"
            and row["origin_device_id"] is not None
            and row["recording_id"] not in blocked
            and _matches(row, portable, False)
            and (row["payload"]["updated_at_ms"], row["liked_at_ms"])
            in sources.get(row["recording_id"], set())
        ):
            continue
        changes.append(
            {
                "ref": str(ref),
                "key": str(key),
                "direct": ref in originals,
                "version": row["row_version"],
                "event_id": str(_event_id(operation, owner, ref, rollback)),
            }
        )
    return changes


def _revisions(
    events: Mapping[str, dict[str, Any]],
    changes: Sequence[dict[str, Any]],
    portable: Mapping[str, list[dict[str, Any]]],
) -> list[dict[str, Any]]:
    revisions = []
    for change in changes:
        key = change["key"]
        if key not in portable:
            continue
        payload = events[change["ref"]]
        previous = portable[key][0]
        if payload["updated_at_ms"] <= previous["updated_at_ms"]:
            raise RuntimeError("portable clock did not advance")
        document = dict(
            previous,
            excluded_from_taste=payload["excluded_from_taste"],
            updated_at_ms=payload["updated_at_ms"],
        )
        revisions.append(
            {
                "track_key": key,
                "document": document,
                "digest": hashlib.sha256(rfc8785.dumps(document)).hexdigest(),
            }
        )
    return revisions


def repair_imported_favorites(
    sessions: sessionmaker[Session],
    owner: UUID,
    operation: UUID,
    *,
    apply: bool = False,
    rollback: bool = False,
) -> dict[str, int]:
    """Preview by default. Keep the operation UUID for retries and rollback."""
    with sessions.begin() as session:
        if apply:
            session.execute(text("SET LOCAL lock_timeout='3s'"))
            _acquire_sync_owner_publish_lock(session, owner)
        else:
            session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"))
        active = session.scalar(
            text(
                "SELECT user_id FROM account.user_account WHERE user_id=:owner "
                "AND status='ACTIVE' AND deleted_at IS NULL"
                + (" FOR NO KEY UPDATE" if apply else "")
            ),
            {"owner": owner},
        )
        if active is None:
            raise ValueError("active owner required")
        portable: dict[str, list[dict[str, Any]]] = {}
        for record in session.scalars(
            text(
                "SELECT document FROM account.portable_record "
                "WHERE user_id=:owner AND kind='PREFERENCE'"
            ),
            {"owner": owner},
        ):
            portable.setdefault(record["track_key"], []).append(record)
        rows = session.execute(
            text(_CANDIDATES + (" FOR UPDATE OF p, u, l" if apply else "")),
            {"owner": owner},
        ).mappings()
        changes = _plan([dict(row) for row in rows], portable, owner, operation, rollback)
        changed = 0
        if apply and changes:
            published = session.execute(
                text(_PUBLISH),
                {"owner": owner, "changes": json.dumps(changes), "excluded": rollback},
            )
            events = {str(ref): payload for ref, payload in published}
            changed = len(events)
            if changed != len(changes):
                raise RuntimeError("concurrent preference change")
            revisions = _revisions(events, changes, portable)
            if revisions:
                updated = session.scalars(
                    text(_REVISE_COPIES),
                    {"owner": owner, "revisions": json.dumps(revisions)},
                ).all()
                if len(updated) != len(revisions):
                    raise RuntimeError("concurrent portable change")
        counts = {"eligible": len(changes), "changed": changed}
        if not rollback:
            counts["direct"] = sum(change["direct"] for change in changes)
            counts["linked"] = len(changes) - counts["direct"]
        return counts
