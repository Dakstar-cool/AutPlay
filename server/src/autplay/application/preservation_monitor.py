"""Owner-scoped source observations. Only complete library snapshots imply removals."""

import json
from collections.abc import Callable, Iterable
from datetime import UTC, datetime, timedelta
from http.client import HTTPException, IncompleteRead
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from uuid import UUID, uuid4

from sqlalchemy import text
from sqlalchemy.orm import Session

from autplay.adapters.preservation_sources import (
    IncompleteResponse,
    observations,
    withdrawn_releases,
)

type Document = dict[str, Any]
type Source = Callable[[], Iterable[Document]]
_BACKOFF = (60, 300, 1800)
_IDENTITY = ("artist", "title", "version", "edition_id", "release_id", "recording_id", "isrc")


def _states(session: Session, owner: UUID, selected: list[str] | None) -> dict[str, Document]:
    return {
        row.source: row.state
        for row in session.execute(
            text("""SELECT source,state FROM discovery.preservation_source WHERE owner=:owner
                AND (:all OR source=ANY(:selected))"""),
            {"owner": owner, "all": selected is None, "selected": selected or []},
        )
    }


def source_status(session: Session, owner: UUID) -> list[Document]:
    rows = session.execute(
        text("""SELECT source, CAST(state->>'last_success' AS timestamptz) AS last_success,
          state->>'error' AS error, CAST(state->>'attempts' AS integer) AS attempts,
          coalesce(CAST(state->>'next_attempt' AS timestamptz),
              (SELECT max(finished_at) + interval '7 days' FROM discovery.preservation_run
               WHERE owner=:owner AND source_filter IS NULL)) AS next_attempt
          FROM discovery.preservation_source WHERE owner=:owner ORDER BY source"""),
        {"owner": owner},
    ).mappings()
    return [dict(row) for row in rows]


def request_source(session: Session, owner: UUID, run: UUID, name: str) -> bool:
    """Coalesce requests without narrowing a pending full scan."""
    return bool(
        session.scalar(
            text("""
                INSERT INTO discovery.preservation_run (owner,run_id,source_filter)
                SELECT :owner,:run,ARRAY[CAST(:name AS text)]
                WHERE (:name='library' OR EXISTS (
                    SELECT FROM discovery.preservation_source WHERE owner=:owner AND source=:name
                )) AND NOT EXISTS (
                    SELECT FROM discovery.preservation_run WHERE owner=:owner AND run_id=:run
                )
                ON CONFLICT(owner) WHERE finished_at IS NULL DO UPDATE SET source_filter =
                    CASE WHEN preservation_run.source_filter IS NULL THEN NULL
                    ELSE ARRAY(SELECT DISTINCT unnest(
                        preservation_run.source_filter || excluded.source_filter)) END
                RETURNING true
            """),
            {"owner": owner, "run": run, "name": name},
        )
    )


def schedule_retries(session: Session, owner: UUID) -> None:
    due = session.scalars(
        text("""SELECT source FROM discovery.preservation_source
                WHERE owner=:owner AND CAST(state->>'next_attempt' AS timestamptz)<=now()"""),
        {"owner": owner},
    )
    for source in due:
        request_source(session, owner, uuid4(), source)


def changes(session: Session, owner: UUID) -> list[Document]:
    """Coalesce corroboration of the same event, retaining links and dating recurrences."""
    merged: dict[tuple[tuple[str, ...], int], Document] = {}
    histories = session.execute(
        text("""SELECT source,state->'changes' FROM discovery.preservation_source
                WHERE owner=:owner ORDER BY source"""),
        {"owner": owner},
    )
    for source, history in histories:
        occurrences: dict[tuple[str, ...], int] = {}
        for item in history or ():
            key = tuple(
                item.get(field) or ""
                for field in ("event", "change", "region", "date", "sha256", *_IDENTITY)
            )
            occurrences[key] = occurrences.get(key, 0) + 1
            entry = merged.setdefault(
                (key, occurrences[key]),
                {
                    **item,
                    "first_seen": datetime.fromisoformat(item["first_seen"]),
                    "last_seen": datetime.fromisoformat(item["last_seen"]),
                    "source": source,
                    "sources": [],
                    "evidence": [],
                },
            )
            entry["sources"].append(source)
            entry["evidence"] = sorted(set(entry["evidence"]) | set(item["evidence"]))
            entry["first_seen"] = min(
                entry["first_seen"], datetime.fromisoformat(item["first_seen"])
            )
            entry["last_seen"] = max(entry["last_seen"], datetime.fromisoformat(item["last_seen"]))
    return sorted(merged.values(), key=lambda row: row["first_seen"], reverse=True)


def _classify(error: Exception) -> str:
    if isinstance(error, (IncompleteRead, IncompleteResponse)):
        return "IncompleteResponse"
    if isinstance(error, HTTPError):
        return "RateLimited" if error.code == 429 else "HttpError"
    cause = error.reason if isinstance(error, URLError) else error
    if isinstance(cause, TimeoutError):
        return "TimeoutError"
    if isinstance(error, FileNotFoundError):
        return "SourceUnavailable"
    return "NetworkError" if isinstance(error, (OSError, HTTPException)) else "InvalidResponse"


def _read(source: Source, library: bool, state: Document) -> dict[str, Document]:
    rows: dict[str, Document] = {}
    response = (
        withdrawn_releases(progress=state.setdefault("progress", {}))
        if source is withdrawn_releases
        else source()
    )
    for raw in response:
        # Library entries have already been validated against the rights registry.
        for row in (raw,) if library else observations(raw):
            event = row["event"]
            if not isinstance(event, str) or not event:
                raise IncompleteResponse
            if not library:
                for field in ("url", "listing_url"):
                    if field in row:
                        parsed = urlsplit(row[field])
                        # Queries and fragments may carry temporary access credentials.
                        row[field] = parsed._replace(query="", fragment="").geturl()
            if event in rows and rows[event] != row:
                raise IncompleteResponse
            if not library:
                # PostgreSQL jsonb rejects invalid Unicode and embedded NUL. Keep the
                # failure local to this source before any SQL statement is attempted.
                for value in row.values():
                    if isinstance(value, str) and b"\x00" in value.encode():
                        raise ValueError("invalid_source_text")
            rows[event] = row
    return rows


def _differences(old: Document, row: Document) -> list[str]:
    diff = []
    if old.get("absent"):
        diff.append("returned")
    comparable = old.get("acoustic_algorithm") and (
        old["acoustic_algorithm"] == row.get("acoustic_algorithm")
    )
    if old.get("sha256") != row.get("sha256") or (
        comparable and old.get("acoustic_hash") != row.get("acoustic_hash")
    ):
        diff.append("audio_changed")
    if old.get("tracklist") != row.get("tracklist"):
        diff.append("tracklist_changed")
    if any(old.get(k) != row.get(k) for k in _IDENTITY):
        diff.append("edition_changed")
    if old.get("listing") != row.get("listing"):
        diff.append("listing_changed")
    if old.get("status") != row.get("status"):
        diff.append(row["status"])
    return diff


def _observe(
    state: Document, name: str, rows: dict[str, Document], now: datetime
) -> tuple[set[str], set[str]]:
    """Store transitions once. Silence in news and evidence feeds is not a withdrawal."""
    snapshot = state.setdefault("snapshot", {})
    history = state.setdefault("changes", [])
    fresh: set[str] = set()
    absent: set[str] = set()
    stamp = now.isoformat()
    if name == "library":
        for key, old in snapshot.items():
            if key not in rows:
                if old.get("absent"):
                    for index in old["indices"]:
                        history[index]["last_seen"] = stamp
                else:
                    absent.add(key)
    for event in [*rows, *sorted(absent)]:
        previous = snapshot.get(event)
        if event in absent:
            data = {**snapshot[event], "absent": True}
            diffs = ["disappeared"]
        else:
            doc = rows[event]
            data = {key: doc.get(key) for key in (*_IDENTITY, "listing", "region", "status")}
            data["sha256"] = doc.get("sha256") or doc.get("original_sha256")
            if doc.get("acoustic_hash"):
                data.update(
                    acoustic_hash=doc["acoustic_hash"], acoustic_algorithm=doc["acoustic_algorithm"]
                )
            data["tracklist"] = doc.get("tracklist") or doc.get("track_events")
            if previous:
                diffs = _differences(previous, data)
            elif data["status"] == "historical" or (
                name == "musicbrainz" and not state.get("last_success")
            ):
                diffs = ["historical"]
            else:
                diffs = ["added" if name == "library" else data["status"]]
            links = {doc.get("url"), doc.get("listing_url")} - {None, ""}
            if previous and not diffs:
                links.update(previous["evidence"])
            data["evidence"] = sorted(links)
        if diffs:
            data["indices"] = []
            if diffs != ["historical"]:
                fresh.add(event)
            day = now.date().isoformat()
            if event in rows and name != "library":
                day = rows[event].get("date") or (day if previous else "")
            for change in diffs:
                data["indices"].append(len(history))
                history.append(
                    {
                        "event": event,
                        **{field: data[field] for field in _IDENTITY},
                        "sha256": data["sha256"],
                        "region": data["region"] or "",
                        "date": day,
                        "first_seen": stamp,
                        "last_seen": stamp,
                        "change": change,
                        "historical": change == "historical",
                        "evidence": data["evidence"],
                    }
                )
        else:
            data["indices"] = snapshot[event]["indices"]
            for index in data["indices"]:
                history[index].update(last_seen=stamp, evidence=data["evidence"])
        snapshot[event] = data
    return fresh, absent


def _store_cases(
    session: Session, owner: UUID, name: str, rows: dict[str, Document], absent: set[str]
) -> None:
    if rows:
        session.execute(
            text("""
                INSERT INTO discovery.preservation_case AS c(owner,event,document)
                VALUES (:owner,:event,cast(:doc AS jsonb))
                ON CONFLICT(owner,event) DO UPDATE SET document=excluded.document
                WHERE c.document IS DISTINCT FROM excluded.document AND (
                    :name='library' OR (
                        :name!='archive'
                        AND COALESCE(c.document->>'source','') NOT IN ('local','library')
                        AND (excluded.document->>'confidence'='confirmed'
                             OR c.document->>'confidence'!='confirmed')
                    )
                )
            """),
            [
                {"owner": owner, "event": event, "doc": json.dumps(row), "name": name}
                for event, row in rows.items()
            ],
        )
    if absent:
        session.execute(
            text("""UPDATE discovery.preservation_case
                    SET document=document || '{"status":"retracted"}'::jsonb
                    WHERE owner=:owner AND event=ANY(:events)
                    AND document->>'source' IN ('local','library')"""),
            {"owner": owner, "events": sorted(absent)},
        )


def _check_conflicts(session: Session, owner: UUID, observed: set[str]) -> None:
    """Include the last valid snapshots of sources that were not retried or timed out."""
    if not observed:
        return
    args = {"owner": owner, "events": sorted(observed)}
    grouped = session.execute(
        text("""SELECT item.key, jsonb_agg(item.value)
                FROM discovery.preservation_source s
                CROSS JOIN LATERAL jsonb_each(s.state->'snapshot') item
                WHERE s.owner=:owner AND item.key=ANY(:events)
                  AND NOT (item.value ? 'absent')
                GROUP BY item.key HAVING count(*) > 1"""),
        args,
    )
    conflicts = []
    for event, rows in grouped:
        fields = [
            field
            for field in (*_IDENTITY, "sha256", "tracklist")
            if len({json.dumps(row[field]) for row in rows if row.get(field)}) > 1
        ]
        if len({row.get("status") in {"retracted", "restored"} for row in rows}) > 1:
            fields.append("status")
        if fields:
            conflicts.append({"owner": owner, "event": event, "fields": json.dumps(fields)})
    session.execute(
        text("""UPDATE discovery.preservation_case SET document=document-'source_conflict'
                WHERE owner=:owner AND event=ANY(:events) AND document ? 'source_conflict'"""),
        args,
    )
    if conflicts:
        session.execute(
            text("""UPDATE discovery.preservation_case
                    SET document=jsonb_set(document,'{source_conflict}',CAST(:fields AS jsonb))
                    WHERE owner=:owner AND event=:event"""),
            conflicts,
        )


def scan_sources(
    session: Session,
    owner: UUID,
    run: UUID,
    sources: Iterable[tuple[str, Source]],
    *,
    library: list[Document] | str | None = None,
) -> tuple[dict[str, str], set[str], set[str]]:
    selected = session.scalar(
        text(
            "SELECT source_filter FROM discovery.preservation_run "
            "WHERE owner=:owner AND run_id=:run"
        ),
        {"owner": owner, "run": run},
    )
    states = _states(session, owner, selected)
    readers = dict(sources)
    if isinstance(library, list):
        readers["library"] = lambda: library
    names = list(readers)
    if "library" not in names and (library is not None or "library" in states):
        names.append("library")
    results: dict[str, str] = {}
    new: set[str] = set()
    observed: set[str] = set()
    known = set(
        session.scalars(
            text("SELECT event FROM discovery.preservation_case WHERE owner=:owner"),
            {"owner": owner},
        )
    )
    for name in selected or names:
        state = states.get(name, {})
        if not selected:
            state.pop("progress", None)
            state["attempts"] = 0
        try:
            if name not in readers:
                raise FileNotFoundError
            rows = _read(readers[name], name == "library", state)
        except (
            ValueError,
            OSError,
            KeyError,
            TypeError,
            SyntaxError,
            AttributeError,
            HTTPException,
            IndexError,
            OverflowError,
        ) as error:
            results[name] = _classify(error)
            attempts = state.get("attempts", 0) + 1
            next_at = (
                datetime.now(UTC) + timedelta(seconds=_BACKOFF[attempts - 1])
                if attempts <= len(_BACKOFF)
                else None
            )
            state.update(
                error=results[name],
                attempts=attempts,
                next_attempt=next_at.isoformat() if next_at else None,
            )
            if not next_at or results[name] in {"InvalidResponse", "IncompleteResponse"}:
                state.pop("progress", None)
        else:
            state.pop("progress", None)
            now = datetime.now(UTC)
            corroborated = (rows.keys() & known) - state.get("snapshot", {}).keys()
            fresh, absent = _observe(state, name, rows, now)
            _store_cases(session, owner, name, rows, absent)
            new.update(
                key for key in fresh - corroborated if not rows.get(key, {}).get("collection_event")
            )
            observed.update(rows)
            results[name] = "ok"
            state.update(last_success=now.isoformat(), error=None, attempts=0, next_attempt=None)
        session.execute(
            text("""INSERT INTO discovery.preservation_source(owner,source,state)
                VALUES (:owner,:name,CAST(:state AS jsonb))
                ON CONFLICT(owner,source) DO UPDATE SET state=excluded.state"""),
            {"owner": owner, "name": name, "state": json.dumps(state)},
        )
    _check_conflicts(session, owner, observed)
    return results, new, observed
