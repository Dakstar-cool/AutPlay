"""Source discovery is advisory. Nothing in this module can grant a Vault import."""

import json
from collections import defaultdict
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from uuid import UUID

from sqlalchemy import text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.preservation_search import PROVIDERS, SearchError, search
from autplay.adapters.preservation_sources import read_document
from autplay.application.preservation_ranking import identity, rank_origins

type Document = dict[str, Any]


def record_print(
    session: Session, owner: UUID, event: str, revision: str, evidence: Document
) -> None:
    """Compare only consecutive samples of the same provider object and algorithm."""
    algorithm, digest = evidence.get("acoustic_algorithm"), evidence.get("acoustic_hash")
    if not algorithm or not digest:
        return
    source, object_id = identity(evidence)
    args = dict(
        owner=owner,
        source=source,
        object_id=object_id,
        algorithm=algorithm,
        digest=digest,
        event=event,
        revision=revision,
        uploaded=evidence.get("uploaded_at"),
    )
    # Full scans may observe 10,000 objects in one transaction. Serialize
    # writers for this owner without allocating a database lock per track.
    session.execute(
        text("SELECT pg_advisory_xact_lock(hashtextextended(CAST(:owner AS text), 21))"),
        {"owner": owner},
    )
    prior = session.execute(
        text("""
        SELECT sequence,digest FROM discovery.preservation_print
        WHERE owner=:owner AND source=:source AND object_id=:object_id AND algorithm=:algorithm
        ORDER BY sequence DESC LIMIT 1
    """),
        args,
    ).first()
    if prior and prior.digest == digest:
        session.execute(
            text("""
            UPDATE discovery.preservation_print SET last_seen=clock_timestamp(),
              uploaded_at=coalesce(uploaded_at,:uploaded)
            WHERE owner=:owner AND source=:source AND object_id=:object_id
              AND algorithm=:algorithm AND sequence=:sequence
        """),
            {**args, "sequence": prior.sequence},
        )
        return
    session.execute(
        text("""
        INSERT INTO discovery.preservation_print
            (owner,source,object_id,algorithm,sequence,digest,first_seen,last_seen,
             uploaded_at,event,revision)
        VALUES (:owner,:source,:object_id,:algorithm,:sequence,:digest,statement_timestamp(),
            statement_timestamp(),:uploaded,:event,:revision)
    """),
        {**args, "sequence": prior.sequence + 1 if prior else 1},
    )


def archive_mode(root: Path) -> str:
    try:
        mode = (root / "mode.txt").read_text(encoding="utf-8").strip()
    except FileNotFoundError:
        return "report"
    except OSError, UnicodeError:
        return "paused"
    return mode if mode in {"enabled", "report"} else "paused"


def search_configuration(root: Path, owner: UUID) -> tuple[list[str], int]:
    path = root / "search.json"
    if path.is_symlink() or path.is_junction():
        raise ValueError("invalid_config")
    try:
        config = read_document(path)
    except FileNotFoundError:
        return [], 0
    if not isinstance(config, dict) or config.get("owner") != str(owner):
        raise ValueError("invalid_config")
    providers = config.get("providers")
    limit = config.get("limit", 5)
    if (
        set(config) - {"owner", "providers", "limit"}
        or not isinstance(providers, list)
        or not all(isinstance(p, str) and p in PROVIDERS for p in providers)
        or len(set(providers)) != len(providers)
        or type(limit) is not int
        or not 1 <= limit <= 20
    ):
        raise ValueError("invalid_config")
    return providers, limit


_DUE = text("""
    WITH current_version AS (
        SELECT DISTINCT ON (v.event) v.event,v.revision,v.document,v.removed_at,v.decision
        FROM discovery.preservation_version v
        JOIN discovery.preservation_case c USING(owner,event)
        WHERE v.owner=:owner AND c.document->>'status' NOT IN ('retracted','restored')
        ORDER BY v.event,v.seen_at DESC,v.revision
    )
    SELECT v.event,v.revision,v.document, array_agg(p.name ORDER BY p.name) AS providers
    FROM current_version v CROSS JOIN unnest(CAST(:providers AS text[])) AS p(name)
    LEFT JOIN discovery.preservation_origin r ON r.owner=:owner AND r.event=v.event
        AND r.revision=v.revision AND r.source=p.name
    WHERE v.removed_at IS NULL AND v.decision IS DISTINCT FROM 'reject'
      AND coalesce(v.document->>'title','')<>'' AND coalesce(v.document->>'artist','')<>''
      AND (r.next_attempt IS NULL OR r.next_attempt<=now()
           OR (:full_scan AND r.error IS NULL))
    GROUP BY v.event,v.revision,v.document
    ORDER BY min(r.attempted_at) NULLS FIRST, v.event LIMIT :limit
""")


_ACTIVE = """
    SELECT FROM discovery.preservation_version v
    JOIN discovery.preservation_case c USING(owner,event)
    JOIN account.user_account a ON a.user_id=v.owner
    WHERE v.owner=:owner AND v.event=:event AND v.revision=:revision
      AND a.status='ACTIVE' AND a.deleted_at IS NULL AND a.role='OWNER'
      AND v.removed_at IS NULL AND v.decision IS DISTINCT FROM 'reject'
      AND c.document->>'status' NOT IN ('retracted','restored')
      AND NOT EXISTS (SELECT FROM discovery.preservation_version newer
        WHERE newer.owner=v.owner AND newer.event=v.event AND newer.seen_at>v.seen_at)
"""


def _candidates(doc: Document, results: list[Document]) -> list[Document]:
    # Rank the whole export before bounding the per-version cache.
    by_id = {identity(raw): raw for raw in results}
    selected = rank_origins(doc, results, [])["candidates"]
    return [
        {**by_id[identity(row)], "compatible": row["match"] not in ("uncertain", "conflict")}
        for row in selected
    ]


def refresh_origins(
    sessions: sessionmaker[Session], owner: UUID, root: Path, *, full_scan: bool
) -> None:
    """Execute a bounded batch outside scan transactions, retaining last good results."""
    try:
        providers, limit = search_configuration(root, owner)
    except OSError, ValueError, RecursionError:
        # Fail closed even when a previous, valid configuration exists.
        return
    if not providers:
        return
    with sessions() as session:
        due = session.execute(
            _DUE, dict(owner=owner, providers=providers, limit=limit, full_scan=full_scan)
        ).all()
    for row in due:
        key = dict(owner=owner, event=row.event, revision=row.revision)
        for provider in row.providers:
            try:
                if archive_mode(root) == "paused" or search_configuration(root, owner) != (
                    providers,
                    limit,
                ):
                    return
            except OSError, ValueError, RecursionError:
                return
            with sessions() as session:
                if not session.scalar(text(f"SELECT EXISTS ({_ACTIVE})"), key):
                    break
            start = datetime.now(UTC)
            error = None
            results: list[Document] = []
            try:
                # The adapter gets two text fields, never a path, hash or grant.
                query = {k: row.document[k] for k in ("artist", "title")}
                results = _candidates(row.document, search(provider, query))
                delay = timedelta(days=7)
            except SearchError as failure:
                error = failure.code
                delay = timedelta(seconds=max(300, min(failure.retry_after or 0, 86400)))
            with sessions.begin() as session:
                args = dict(
                    **key,
                    source=provider,
                    start=start,
                    success=None if error else start,
                    next=start + delay,
                    error=error,
                    results=json.dumps(results),
                )
                saved = session.scalar(
                    text(f"""
                    INSERT INTO discovery.preservation_origin AS r
                        (owner,event,revision,source,attempted_at,succeeded_at,next_attempt,
                         error,candidates)
                    SELECT :owner,:event,:revision,:source,:start,:success,:next,:error,
                           CAST(:results AS jsonb)
                    WHERE EXISTS ({_ACTIVE} FOR SHARE OF a)
                    ON CONFLICT(owner,event,revision,source) DO UPDATE SET
                        attempted_at=excluded.attempted_at,next_attempt=excluded.next_attempt,
                        error=excluded.error,
                        succeeded_at=coalesce(excluded.succeeded_at,r.succeeded_at),
                        candidates=CASE WHEN excluded.error IS NULL
                                        THEN excluded.candidates ELSE r.candidates END
                    WHERE r.attempted_at<excluded.attempted_at RETURNING true
                """),
                    args,
                )
                if saved:
                    for result in results:
                        if not result.get("acoustic_hash"):
                            continue
                        source, object_id = identity(result)
                        # Keep tracking previously matching objects through a replacement.
                        own = (source, object_id) == identity(row.document)
                        if (
                            not own
                            and not result["compatible"]
                            and not session.scalar(
                                text("""SELECT EXISTS (SELECT FROM discovery.preservation_print
                            WHERE owner=:owner AND event=:event AND revision=:revision
                              AND source=:source AND object_id=:object_id)"""),
                                {**key, "source": source, "object_id": object_id},
                            )
                        ):
                            continue
                        # The retained local file and a newer provider export are
                        # independent observations. Alternating them is not a swap.
                        record_print(
                            session,
                            owner,
                            row.event,
                            row.revision,
                            {
                                **result,
                                "acoustic_algorithm": "export:" + result["acoustic_algorithm"],
                            },
                        )


def _keys(doc: Document) -> list[tuple[str, str]]:
    return [
        (key, str(doc[key]).casefold())
        for key in ("title", "isrc", "recording_id", "acoustic_hash")
        if doc.get(key)
    ]


def attach_origins(session: Session, owner: UUID, versions: list[Document]) -> None:
    """Group once per owner, keeping older editions distinct from current search results."""
    external: dict[tuple[str, str], list[Document]] = defaultdict(list)
    failures: dict[tuple[str, str], list[str]] = defaultdict(list)
    for result in session.execute(
        text("""
        SELECT event,revision,source,error,candidates FROM discovery.preservation_origin
        WHERE owner=:owner
    """),
        dict(owner=owner),
    ):
        key = (result.event, result.revision)
        external[key].extend(result.candidates)
        if result.error:
            failures[key].append(result.source)

    prints: dict[tuple[str, str], list[Document]] = defaultdict(list)
    tracked: dict[tuple[str, str], set[tuple[str, str]]] = defaultdict(set)
    for row in session.execute(
        text("""
        SELECT p.source,p.object_id,p.algorithm,p.digest,p.first_seen,p.last_seen,
               p.uploaded_at,p.sequence>1 AS changed,p.event,p.revision
        FROM discovery.preservation_print p
        JOIN discovery.preservation_version v USING(owner,event,revision)
        WHERE p.owner=:owner AND v.removed_at IS NULL
        ORDER BY p.first_seen,p.sequence
    """),
        dict(owner=owner),
    ).mappings():
        obj = row["source"], row["object_id"]
        sample = dict(row)
        if sample["algorithm"].startswith("export:"):
            sample["algorithm"] = sample["algorithm"].removeprefix("export:")
            sample["exported"] = True
        prints[obj].append(sample)
        tracked[row["event"], row["revision"]].add(obj)

    current: dict[str, Document] = {}
    for v in versions:
        current[v["event"]] = v
    groups: dict[tuple[str, str], list[str]] = defaultdict(list)
    for event, v in current.items():
        doc = v["metadata"]
        if (
            v["status"] == "removed"
            or v["decision"] == "reject"
            or doc.get("source") != "library"
            or (
                not doc.get("uploaded_at")
                and not doc.get("published_at")
                and not doc.get("release_date")
            )
        ):
            continue
        for tag in _keys(doc):
            groups[tag].append(event)

    for v in versions:
        if v["status"] == "removed":
            continue
        doc = v["metadata"]
        key = v["event"], v["revision"]
        related = {event for tag in _keys(doc) for event in groups[tag]}
        candidates = external[key] + [current[e]["metadata"] for e in sorted(related)]
        v["origin"] = rank_origins(doc, candidates, failures[key])
        objects = tracked[key] | {identity({"event": v["event"], **doc})}
        objects.update(
            identity(item)
            for item in external[key]
            if item.get("acoustic_hash") and item.get("compatible")
        )
        history = sorted(
            (sample for obj in objects for sample in prints[obj]),
            key=lambda item: item["first_seen"],
        )
        v["fingerprint_history"] = history
        changed = any(s["changed"] and (s["event"], s["revision"]) == key for s in history)
        v["audio_changed"] = changed
        if changed and not v["decision"] and current[v["event"]] is v:
            v["needs_review"] = True
