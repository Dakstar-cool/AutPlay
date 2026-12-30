"""Local favorites, weekly discovery, retries and owner-scoped reports."""

import json
from datetime import UTC, datetime, timedelta
from pathlib import Path
from threading import Event
from unittest.mock import MagicMock, Mock, patch
from uuid import uuid4

import pytest
from autplay.adapters.release_source_http import ReleaseSourceError
from autplay.application.local_vault_releases import _candidates, _document, check_library
from autplay.application.personal_release_audience import ReleaseAudienceMember
from autplay.application.personal_release_watcher import PersonalReleaseWatcher
from autplay.application.personal_releases import INTERVAL, eligible_day
from autplay.domain.auth import AccountRole, Principal

NOW = datetime(2026, 12, 30, 22, 0, tzinfo=UTC)
FAVORITE = ReleaseAudienceMember(uuid4(), uuid4(), NOW, False, favorite=True)


@pytest.mark.parametrize("days", [-1, 0, 1, 6, 7, 9])
def test_local_favorite_covers_whole_week(days: int) -> None:
    date = NOW.date() - timedelta(days=days)
    day = date.isoformat()
    result = eligible_day(day, FAVORITE, NOW.date(), local_library=True)
    assert result == (date if 0 <= days <= 6 else None)
    if days > 0:
        assert eligible_day(day, FAVORITE, NOW.date()) is None
    for explicit in (True, False):
        listener = ReleaseAudienceMember(uuid4(), uuid4(), NOW, explicit)
        assert eligible_day(day, listener, NOW.date(), local_library=True) == (
            date if days == 0 else None
        )


def test_local_rejects_partial_date_and_deduplicates_an_edition() -> None:
    artist = FAVORITE.artist_mbid
    release = uuid4()
    queue = MagicMock()
    session = queue.sessions.return_value.__enter__.return_value
    session.scalars.return_value = [
        Mock(
            page_key=f"musicbrainz:artist-overview-v1:{artist}",
            document={
                "recent_editions": {str(release): "2026-12-25"},
                "latest": [{"release_id": str(uuid4()), "release_date": "2026-12"}],
            },
        )
    ]
    feed = {artist: {str(release): "2026-12-25", str(uuid4()): "2026-12-23"}}
    assert _candidates(queue, [FAVORITE], feed, NOW) == {
        (artist, release): NOW.date() - timedelta(days=5)
    }


@patch("autplay.application.personal_release_watcher.PublicReleaseHttp")
@patch("autplay.application.local_vault_releases.check_library")
@pytest.mark.parametrize("errors", [0, 1])
def test_local_schedule_is_independent_and_keeps_earlier_deadline(
    local: Mock, transport: Mock, tmp_path: Path, errors: int
) -> None:
    owner = uuid4()
    actor = Principal(owner, uuid4(), uuid4(), AccountRole.OWNER)
    queue = MagicMock(owner=owner)
    queue.audience.return_value = (FAVORITE,)
    report = tmp_path / "report.json"
    due = NOW + timedelta(hours=4)
    state = json.dumps({"owner": str(owner), "vault": False, "next_scan_at": due.isoformat()})
    report.write_text(state)
    watcher = PersonalReleaseWatcher(
        queue,
        report,
        lambda: actor,
        agent=None,
        local_vault=True,
        jamendo_client_id=None,
        clock=lambda: NOW,
    )
    local.return_value = {"errors": errors, "checked": 1}
    watcher.scan_library(Event())
    watcher.scan_library(Event())
    local.assert_called_once()
    transport.return_value.close.assert_called_once()
    queue.enqueue.assert_not_called()
    assert report.read_text() == state
    detail = json.loads((tmp_path / "local-vault.json").read_text())
    assert detail["next_scan_at"] == (NOW + timedelta(minutes=15) if errors else due).isoformat()
    assert detail["local_vault"] and not detail["vault"]
    watcher.clock = lambda: NOW + INTERVAL
    watcher.scan_library(Event())
    assert local.call_count == 2


def test_local_and_remote_modes_are_mutually_exclusive(tmp_path: Path) -> None:
    with pytest.raises(ValueError, match="requires_no_external_agent"):
        PersonalReleaseWatcher(
            MagicMock(),
            tmp_path / "report.json",
            Mock(),
            agent=Mock(),
            local_vault=True,
            jamendo_client_id=None,
        )


def test_busy_public_edition_honors_pause_without_requesting_audio() -> None:
    stop = Mock(spec_set=Event)
    stop.wait.return_value = False
    http = Mock()
    release = uuid4()
    http.json.side_effect = [
        ReleaseSourceError("temporarily_unavailable", retry_after=17),
        {"id": str(release)},
    ]
    assert _document(http, release, stop) == {"id": str(release)}
    stop.wait.assert_called_once_with(17)
    assert all(
        v.args[0].startswith(f"https://musicbrainz.org/ws/2/release/{release}?")
        for v in http.json.call_args_list
    )


@patch("autplay.application.local_vault_releases.cache_weekly_releases")
def test_weekly_failure_is_reported_once_and_does_not_enqueue(weekly: Mock) -> None:
    weekly.side_effect = ReleaseSourceError("temporarily_unavailable")
    queue = MagicMock()
    summary = check_library(queue, (FAVORITE,), Mock(), Event(), Mock(), lambda: NOW)
    assert summary["checked"] == 1
    assert summary["error_codes"] == {"weekly_http_503": 1}
    assert summary["errors"] == 1
    queue.enqueue.assert_not_called()
