"""Queue policy with the real job validator/serializer and a stubbed SQL connection."""

from __future__ import annotations

from dataclasses import replace
from datetime import UTC, date, datetime, timedelta, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import MagicMock
from uuid import NAMESPACE_URL, uuid4, uuid5

import pytest
from autplay.adapters.postgresql import popular_releases as queue_module
from autplay.adapters.postgresql.popular_releases import PostgresPopularReleaseQueue
from autplay.domain.popular_releases import ReleasePolicy, ReleaseSignal, ReleaseTrack

NOW = datetime(2026, 11, 30, 12, tzinfo=UTC)


def song(name: str = "Song", rank: int = 1) -> ReleaseTrack:
    return ReleaseTrack(
        "Artist",
        name,
        "apple:1",
        (ReleaseSignal("apple", "apple", rank=rank),),
        first_released_on=NOW.date(),
        duration_ms=180000,
        recording_mbid=str(uuid5(NAMESPACE_URL, name)),
        verified_youtube_ids=("123456789ab",),
    )


def queue(
    monkeypatch: pytest.MonkeyPatch, *, used: int = 0, previous: list[ReleaseTrack] | None = None
) -> tuple[PostgresPopularReleaseQueue, MagicMock]:
    sessions = MagicMock()
    session = sessions.begin.return_value.__enter__.return_value
    session.get.return_value = SimpleNamespace(role="OWNER", status="ACTIVE", deleted_at=None)
    session.scalar.return_value = used
    session.scalars.return_value.all.return_value = [
        SimpleNamespace(payload={"track": t.document()}) for t in previous or []
    ]
    session.execute.return_value.scalar_one_or_none.return_value = uuid4()
    monkeypatch.setattr(queue_module, "_published_recordings", lambda *args: {})
    return PostgresPopularReleaseQueue(sessions, uuid4()), session


def inserted(session: MagicMock) -> list[dict[str, Any]]:
    return [
        call.args[1]
        for call in session.execute.call_args_list
        if len(call.args) == 2 and "payload" in call.args[1]
    ]


def test_daily_budget_prefers_high_rank_and_uses_real_enqueue_validation(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    value, session = queue(monkeypatch, used=19)
    low, high = song("Low", 10), song("High", 1)
    decisions = value.enqueue([low, high], ReleasePolicy(), NOW)
    assert decisions == {high.key: "queued", low.key: "daily_limit"}
    [payload] = inserted(session)
    assert payload["priority"] == 4 and payload["payload"]["track"]["title"] == "High"
    assert isinstance(payload["payload"]["track"]["signals"], list)
    assert "pg_advisory_xact_lock" in str(session.execute.call_args_list[0].args[0])


def test_enrichment_and_changing_ranks_do_not_schedule_the_same_track_twice(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    original = song()
    value, session = queue(monkeypatch, previous=[original])
    enriched = replace(
        original,
        isrcs=("USAAA2600001",),
        signals=(ReleaseSignal("deezer", "deezer", rank=3),),
    )
    assert enriched.key != original.key
    assert value.enqueue([enriched], ReleasePolicy(), NOW) == {enriched.key: "already_scheduled"}
    assert inserted(session) == []


def test_same_batch_is_idempotent_and_existing_vault_tracks_do_not_use_budget(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    value, session = queue(monkeypatch)
    duplicate, present = song(), song("Already present")
    monkeypatch.setattr(
        queue_module,
        "_published_recordings",
        lambda session, mbids: {mbid: uuid4() for mbid in mbids if mbid == present.recording_mbid},
    )
    results = value.enqueue([duplicate, duplicate, present], ReleasePolicy(daily_limit=1), NOW)
    assert results[present.key] == "already_in_vault"
    assert len(inserted(session)) == 1


def test_stale_or_insufficient_metadata_never_reaches_jobs(monkeypatch: pytest.MonkeyPatch) -> None:
    value, session = queue(monkeypatch)
    old, unknown = (
        replace(song(), first_released_on=date(1990, 1, 1)),
        replace(song("Unknown"), duration_ms=None),
    )
    result = value.enqueue([old, unknown], ReleasePolicy(), NOW)
    assert set(result.values()) == {"outside_release_window", "insufficient_match_evidence"}
    assert inserted(session) == []


def test_legacy_job_does_not_block_a_later_verified_recording(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    verified = song()
    legacy = replace(verified, verified_youtube_ids=())
    value, session = queue(monkeypatch, previous=[legacy])
    assert value.enqueue([legacy], ReleasePolicy(), NOW) == {
        legacy.key: "source_recording_unverified"
    }
    assert value.enqueue([verified], ReleasePolicy(), NOW) == {verified.key: "queued"}
    [job] = inserted(session)
    assert job["idempotency_scope"].startswith("popular-releases:v2:")


def test_inactive_owner_and_naive_clock_fail_before_enqueue(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    value, session = queue(monkeypatch)
    session.get.return_value.status = "SUSPENDED"
    with pytest.raises(ValueError, match="owner_inactive"):
        value.enqueue([song()], ReleasePolicy(), NOW)
    with pytest.raises(ValueError, match="clock_invalid"):
        value.enqueue([song()], ReleasePolicy(), NOW.replace(tzinfo=None))
    assert inserted(session) == []


def test_daily_boundary_is_utc_even_with_an_operator_timezone(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    value, session = queue(monkeypatch)
    local = datetime(2026, 12, 1, 1, tzinfo=timezone(timedelta(hours=3)))
    value.enqueue([song()], ReleasePolicy(), local)
    params = session.scalar.call_args.args[0].compile().params
    assert datetime(2026, 11, 30, tzinfo=UTC) in params.values()
