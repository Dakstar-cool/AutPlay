import json
from collections.abc import Iterator
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.adapters.preservation_sources import IncompleteResponse, archive
from autplay.application.music_preservation import PreservationWatcher, reports, request_run
from autplay.application.preservation_archive import archive_report
from autplay.application.preservation_monitor import (
    changes,
    request_source,
    scan_sources,
    schedule_retries,
    source_status,
)
from autplay.domain.jobs import TerminalJobError
from psycopg import Connection
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session, sessionmaker

from .identity_factory import insert_user


def _finish(session: Session, owner: UUID) -> None:
    session.execute(
        text("UPDATE discovery.preservation_run SET finished_at=now() WHERE owner=:owner"),
        {"owner": owner},
    )


def test_conflicting_versions_block_queued_and_new_acquisitions(
    database_url: str, database_connection: Connection[Any], tmp_path: Path
) -> None:
    owner = insert_user(database_connection)
    database_connection.commit()
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    watcher = PreservationWatcher(sessions, owner, tmp_path)
    first = dict(next(archive()), status="active", original_sha256="a" * 64, edition_id="album")
    grant = {key: first[key] for key in ("artist", "title", "version")}
    grant.update(
        sha256=first["original_sha256"],
        candidate_id="ABCDEFGHIJK",
        duration_ms=30000,
        rights_url="https://example.com/grant",
        allow_vault=True,
        expires_at="2099-01-01T00:00:00Z",
    )
    (tmp_path / "originals.json").write_text(json.dumps({first["event"]: grant}))
    (tmp_path / "mode.txt").write_text("enabled")
    alternative = dict(
        first, confidence="review", original_sha256="b" * 64, url="https://example.com/edition"
    )
    third = dict(first, confidence="review", edition_id="radio")
    try:
        watcher.tick(
            [("one", lambda: [first]), ("two", lambda: [alternative]), ("three", lambda: [third])]
        )
        with sessions.begin() as session:
            history = changes(session, owner)
            assert len(history) == 3
            assert all(len(item["sources"]) == 1 for item in history)
            [blocked] = archive_report(session, owner)["versions"]
            assert blocked["reason"] == "conflict" and blocked["needs_review"]
            assert set(blocked["metadata"]["comparison"]) == {"sha256", "edition_id"}
            assert not session.scalar(text("SELECT count(*) FROM jobs.job"))
            assert request_source(session, owner, uuid4(), "two")
        # A targeted update cannot discard contradictions from a third source.
        watcher.tick([("two", lambda: [first])])
        with sessions.begin() as session:
            assert not session.scalar(text("SELECT count(*) FROM jobs.job"))
            assert request_source(session, owner, uuid4(), "three")
        watcher.tick([("three", lambda: [first])])
        with sessions.begin() as session:
            job_id, payload = session.execute(text("SELECT job_id,payload FROM jobs.job")).one()
            assert request_source(session, owner, uuid4(), "two")
        watcher.tick([("two", lambda: [alternative])])
        publisher = Mock()
        lease = Mock(user_id=owner, payload=payload, fence=Mock(job_id=job_id))
        with pytest.raises(TerminalJobError):
            watcher.acquire(Mock(), lease, publisher)
        publisher.acquire.assert_not_called()
    finally:
        engine.dispose()


def test_watcher_recovers_one_source_without_replaying_healthy_sources(
    database_url: str, database_connection: Connection[Any], tmp_path: Path
) -> None:
    owner = insert_user(database_connection)
    database_connection.commit()
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    watcher = PreservationWatcher(sessions, owner, tmp_path)
    (tmp_path / "originals.json").write_text("{}")
    calls = []

    def news() -> list[dict[str, Any]]:
        calls.append("news")
        if len(calls) == 1:
            raise TimeoutError("do not expose")
        return [dict(next(archive()), event="new-report", confidence="review", status="reported")]

    try:
        watcher.tick([("news", news), ("archive", archive)])
        with sessions.begin() as session:
            [first] = reports(session, owner)
            assert first["counts"]["new"] == first["counts"].get("error", 0) == 0
            assert first["sources"]["news"] == "TimeoutError"
            summary = archive_report(session, owner)
            assert summary["last_partial"] and not summary["last_full"]
            assert all(row["historical"] for row in summary["changes"])
            assert request_source(session, owner, uuid4(), "news")
        watcher.tick([("news", news), ("archive", archive)])
        with sessions.begin() as session:
            second = reports(session, owner)[0]
            assert second["sources"] == {"news": "ok"}
            assert second["counts"]["new"] == 1
            assert not archive_report(session, owner)["last_full"]
            request_run(session, owner, uuid4())
        watcher.tick([("news", news), ("archive", archive)])
        with sessions() as session:
            assert reports(session, owner)[0]["counts"]["new"] == 0
            summary = archive_report(session, owner)
            assert summary["last_full"] > summary["last_partial"]
            assert len([row for row in summary["changes"] if not row["historical"]]) == 1
    finally:
        engine.dispose()


def test_monitor_deltas_and_targeted_recovery(
    database_url: str, database_connection: Connection[Any]
) -> None:
    owner = insert_user(database_connection)
    other = insert_user(database_connection)
    database_connection.commit()
    engine = create_engine(database_url)
    track = dict(next(archive()), region="EU")
    entry = dict(
        track,
        event="owned",
        source="library",
        url="",
        sha256="a" * 64,
        status="active",
        tracklist=["A"],
    )
    calls = []

    def working() -> list[dict[str, Any]]:
        calls.append("working")
        return [track]

    def failing() -> Iterator[dict[str, Any]]:
        yield dict(track, event="must-not-publish")
        raise IncompleteResponse("private-path")

    try:
        with Session(engine) as session:
            results, new, _ = scan_sources(
                session, owner, uuid4(), [("news", working), ("feed", working)], library=[entry]
            )
            assert results == {"news": "ok", "feed": "ok", "library": "ok"}
            assert new == {"owned"}
            assert changes(session, other) == source_status(session, other) == []
            [history] = [row for row in changes(session, owner) if row["historical"]]
            assert history["sources"] == ["feed", "news"]
            original_success = source_status(session, owner)[0]["last_success"]
            results, new, _ = scan_sources(
                session, owner, uuid4(), [("news", working), ("feed", failing)], library="invalid"
            )
            assert not new
            assert len(changes(session, owner)) == 2
            assert results["news"] == "ok" and results["feed"] == "IncompleteResponse"
            assert results["library"] == "SourceUnavailable"
            failed = source_status(session, owner)[0]
            assert failed["last_success"] == original_success
            assert failed["attempts"] == 1 and failed["next_attempt"] > original_success
            assert not request_source(session, other, uuid4(), "feed")
            assert session.scalar(text("SELECT count(*) FROM discovery.preservation_case")) == 2
            session.execute(
                text("""
                UPDATE discovery.preservation_source
                SET state=jsonb_set(state,'{next_attempt}',to_jsonb(now()-interval '1 minute'))
                WHERE source IN ('feed','library')
            """)
            )
            schedule_retries(session, owner)
            run = session.scalar(text("SELECT run_id FROM discovery.preservation_run"))
            assert run is not None
            second = dict(track, url="https://musicbrainz.org/release/123?token=private")
            results, new, _ = scan_sources(
                session,
                owner,
                run,
                [("news", working), ("feed", lambda: [second])],
                library=[entry],
            )
            assert calls == ["working"] * 3 and not new
            assert results == {"library": "ok", "feed": "ok"}
            assert source_status(session, owner)[0]["attempts"] == 0
            history = next(row for row in changes(session, owner) if row["historical"])
            assert len(history["evidence"]) == 2 and "token" not in str(history)
            assert history["last_seen"] > history["first_seen"]
            _finish(session, owner)
            targeted = uuid4()
            assert request_source(session, owner, targeted, "library")
            assert not request_source(session, owner, targeted, "library")
            results, new, _ = scan_sources(
                session, owner, targeted, [("news", working)], library=[]
            )
            assert results == {"library": "ok"} and new == {"owned"}
            assert (
                session.scalar(
                    text("""
                SELECT document->>'status' FROM discovery.preservation_case WHERE event='owned'
            """)
                )
                == "retracted"
            )
            _finish(session, owner)
            updated = dict(entry, version="second", sha256="b" * 64, tracklist=["A", "B"])
            scan_sources(session, owner, uuid4(), [], library=[updated])
            _, new, _ = scan_sources(session, owner, uuid4(), [], library=[updated])
            assert not new
            assert sorted(x["change"] for x in changes(session, owner)) == [
                "added",
                "audio_changed",
                "disappeared",
                "edition_changed",
                "historical",
                "returned",
                "tracklist_changed",
            ]
    finally:
        engine.dispose()


def test_timeouts_back_off_and_keep_last_complete_snapshot(
    database_url: str, database_connection: Connection[Any]
) -> None:
    owner = insert_user(database_connection)
    database_connection.commit()
    engine = create_engine(database_url)
    track = dict(next(archive()), status="reported", confidence="review")

    def offline() -> list[dict[str, Any]]:
        raise TimeoutError("do not expose this string")

    try:
        with Session(engine) as session:
            _, new, _ = scan_sources(session, owner, uuid4(), [("one", lambda: [track])])
            assert new == {track["event"]}
            _, new, _ = scan_sources(session, owner, uuid4(), [("two", lambda: [track])])
            assert not new
            [report] = changes(session, owner)
            assert report["sources"] == ["one", "two"]
            for attempt, seconds in enumerate((60, 300, 1800, None), start=1):
                run = uuid4()
                assert request_source(session, owner, run, "one")
                now = datetime.now(UTC)
                result, new, observed = scan_sources(
                    session, owner, run, [("one", offline), ("two", offline)]
                )
                assert result == {"one": "TimeoutError"}
                assert not new and not observed
                status = source_status(session, owner)[0]
                assert status["attempts"] == attempt
                if seconds:
                    assert status["next_attempt"] >= now + timedelta(seconds=seconds)
                else:
                    assert status["next_attempt"] is None
                assert changes(session, owner) == [report]
                _finish(session, owner)
            schedule_retries(session, owner)
            assert not session.scalar(
                text("SELECT count(*) FROM discovery.preservation_run WHERE finished_at IS NULL")
            )
            assert "do not expose" not in str(source_status(session, owner))
    finally:
        engine.dispose()
