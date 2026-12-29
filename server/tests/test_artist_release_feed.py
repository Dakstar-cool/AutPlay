"""D01 edition dates, group boundaries and the exact Android input. No external I/O."""

import json
from datetime import date, timedelta
from pathlib import Path
from typing import Any
from unittest.mock import Mock
from uuid import UUID

import pytest
from autplay.adapters.public_music_search import MusicBrainzDiscoveryProvider
from autplay.application.artist_overview import artist_overview_view, build_artist_overview

ARTIST = UUID(int=1)
TODAY = date(2026, 12, 6)
EDITION = UUID(int=2)
BASELINE = UUID(int=3)
FIXTURE = (
    Path(__file__).resolve().parents[2] / "apps/android/src/test/resources/artist-release.json"
)


def _album(identity: UUID, day: str | None) -> dict[str, Any]:
    return {
        "id": str(identity),
        "title": "First Snow",
        "status": "Official",
        "artist-credit": [{"artist": {"id": str(ARTIST), "name": "Amber Ridge"}}],
        "date": day,
    }


def _provider(
    rows: list[dict[str, Any]], *pages: list[dict[str, Any]]
) -> MusicBrainzDiscoveryProvider:
    http = Mock()
    http.json.side_effect = [
        {"recordings": [], "recording-count": 0},
        {"releases": rows, "release-count": len(rows) + bool(pages)},
        *[{"releases": page, "count": len(page)} for page in pages],
    ]
    return MusicBrainzDiscoveryProvider(http)


def test_d01_catalogue_to_android_without_any_recordings_or_plays() -> None:
    day = (TODAY - timedelta(days=6)).isoformat()
    provider = _provider([_album(UUID(int=4), "2026-10-12")], [_album(EDITION, day)])
    pending = build_artist_overview(provider, ARTIST, None, TODAY)
    assert not artist_overview_view(pending, None)["latest_complete"]
    ready = build_artist_overview(provider, ARTIST, pending, TODAY)
    assert ready["recent_editions"] == {str(EDITION): day}
    response = {
        **artist_overview_view(ready, None),
        "artist_mbid": str(ARTIST),
        "baseline_id": str(BASELINE),
        "library_artist_id": None,
        "refreshing": False,
    }
    assert response == json.loads(FIXTURE.read_text(encoding="utf-8"))


@pytest.mark.parametrize("age", [6, 14])
def test_incomplete_dates_cannot_fill_preview_before_a_recent_exact_day(age: int) -> None:
    day = (TODAY - timedelta(days=age)).isoformat()
    incomplete = [_album(UUID(int=i), "2026-12") for i in range(10, 35)]
    provider = _provider(incomplete, [_album(EDITION, day)])
    pending = build_artist_overview(provider, ARTIST, None, TODAY)
    assert pending["recent_editions"] == {}
    ready = build_artist_overview(provider, ARTIST, pending, TODAY)
    rows = ready["latest"]
    assert isinstance(rows, list) and len(rows) == 25
    assert rows[-1]["release_id"] == str(EDITION) and rows[-1]["release_date"] == day
    assert ready["recent_editions"] == ({str(EDITION): day} if age == 6 else {})
    assert "recent_editions" not in artist_overview_view(ready, None)


def test_corrected_dates_and_expired_editions_leave_the_private_window() -> None:
    rows = [
        _album(EDITION, str(TODAY)),
        _album(UUID(int=4), str(TODAY - timedelta(days=6))),
        _album(UUID(int=5), str(TODAY + timedelta(days=1))),
        _album(UUID(int=6), None),
    ]
    provider = _provider(rows, [_album(EDITION, "2026-12")])
    saved = build_artist_overview(provider, ARTIST, None, TODAY)
    assert saved["recent_editions"] == {str(EDITION): "2026-12-06", str(UUID(int=4)): "2026-11-30"}
    next_day = build_artist_overview(provider, ARTIST, saved, TODAY + timedelta(days=1))
    assert next_day["recent_editions"] == {}


@pytest.mark.parametrize("old_day", ["2025-06-02", "2026-12-10"])
@pytest.mark.parametrize("incremental", [False, True])
def test_current_month_keeps_precision_but_not_older_album_reissues(
    old_day: str, incremental: bool
) -> None:
    today = date(2026, 12, 29)
    group = {"release-group": {"id": str(UUID(int=20))}}
    old = _album(UUID(int=4), old_day) | group
    monthly = _album(EDITION, "2026-12") | group
    provider = _provider([old], [monthly]) if incremental else _provider([monthly, old])
    data = build_artist_overview(provider, ARTIST, None, today)
    if incremental:
        data = build_artist_overview(provider, ARTIST, data, today)
    rows = data["latest"]
    assert isinstance(rows, list) and len(rows) == 1
    if old_day == "2025-06-02":
        assert rows[0]["release_id"] == str(UUID(int=4)) and rows[0]["release_date"] == old_day
    else:
        assert rows[0]["release_id"] == str(EDITION) and rows[0]["release_date"] == "2026-12"
    assert data["recent_editions"] == {}


@pytest.mark.parametrize("kind", ["first", "version", "title"])
def test_old_album_hidden_from_new_releases_does_not_change_edition_registry(kind: str) -> None:
    row = _album(EDITION, str(TODAY))
    if kind == "first":
        row["release-group"] = {"id": str(UUID(int=20)), "first-release-date": "2022"}
    elif kind == "version":
        row["disambiguation"] = "2026 Reissue"
    else:
        row["title"] = "First Snow (2026 Remastered)"
    data = build_artist_overview(_provider([row]), ARTIST, None, TODAY)
    assert data["latest"] == []
    assert data["recent_editions"] == {str(EDITION): str(TODAY)}
    response = artist_overview_view(data, None)
    assert "first_group_dates" not in response
    assert "first_release_date" not in json.dumps(response)
    releases = response["releases"]
    assert isinstance(releases, dict)
    assert releases["items"][0]["release_date"] == str(TODAY)


def test_a_partial_credit_cannot_turn_a_namesake_into_a_release() -> None:
    wrong_credit = [
        {"artist": {"id": str(UUID(int=42)), "name": "Amber Ridge"}},
        {"name": "Missing id"},
    ]
    row = _album(EDITION, str(TODAY)) | {"artist-credit": wrong_credit}
    data = build_artist_overview(_provider([row]), ARTIST, None, TODAY)
    assert data["latest"] == [] and data["recent_editions"] == {}


def test_month_cannot_displace_fresh_editions_but_precedes_old_ones() -> None:
    today = date(2026, 12, 29)
    old = [_album(UUID(int=i), "2026-12-10") for i in range(10, 35)]
    provider = _provider(old, [_album(EDITION, "2026-12"), _album(UUID(int=5), "2026-12-29")])
    pending = build_artist_overview(provider, ARTIST, None, today)
    ready = build_artist_overview(provider, ARTIST, pending, today)
    rows = ready["latest"]
    assert isinstance(rows, list) and len(rows) == 25
    assert rows[0]["release_date"] == "2026-12-29" and rows[-1]["release_date"] == "2026-12"
    assert ready["recent_editions"] == {str(UUID(int=5)): "2026-12-29"}
