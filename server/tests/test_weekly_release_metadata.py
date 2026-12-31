"""The weekly fallback only publishes public display cards, never acquisition hints."""

from collections.abc import Callable
from datetime import UTC, datetime, timedelta, timezone
from typing import Any
from unittest.mock import Mock
from uuid import UUID

import pytest
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.release_source_http import PublicReleaseHttp, ReleaseSourceError
from autplay.application.personal_release_audience import ReleaseAudienceMember
from autplay.application.weekly_release_metadata import cache_weekly_releases

NOW = datetime(2025, 1, 3, 23, tzinfo=UTC)
ARTIST, SECOND, OTHER, ALBUM = (UUID(int=i) for i in range(1, 5))
MEMBERS = (
    ReleaseAudienceMember(ARTIST, UUID(int=11), NOW, False),
    ReleaseAudienceMember(SECOND, UUID(int=12), NOW, True),
)
KEY = f"musicbrainz:linked-releases-v3:{ARTIST}"
_Pages = dict[str, tuple[dict[str, object], datetime]]


def _row(**changes: object) -> dict[str, Any]:
    return {
        "artist_mbids": [str(ARTIST)],
        "artist_credit_name": "Same Name",
        "release_group_primary_type": "EP",
        "release_mbid": str(ALBUM),
        "release_name": "Winter",
        "release_date": "2024-12-28",
        **changes,
    }


def _http(*rows: object) -> Mock:
    http = Mock(spec_set=PublicReleaseHttp)
    http.json.return_value = {"payload": {"releases": list(rows)}}
    return http


def _cache(pages: _Pages) -> Mock:
    cache = Mock(spec_set=CatalogPageCache)
    cache.saved.side_effect = pages.get

    def update(
        key: str,
        refresh: Callable[[dict[str, object] | None], dict[str, object]],
        *,
        pending: Callable[[dict[str, object]], bool],
        ttl: timedelta,
    ) -> dict[str, object]:
        existing = pages.get(key)
        if existing and NOW - existing[1] <= ttl and not pending(existing[0]):
            return existing[0]
        document = refresh(existing[0] if existing else None)
        pages[key] = (document, NOW)
        return document

    cache.update.side_effect = update
    return cache


def test_one_public_utc_week_for_all_members_without_exposing_their_ids() -> None:
    pages: _Pages = {}
    cache = _cache(pages)
    local = NOW.astimezone(timezone(timedelta(hours=3)))
    http = _http(
        _row(),
        _row(),
        _row(release_mbid=str(UUID(int=5)), release_date="2025-01-03"),
        _row(artist_mbids=[str(SECOND)], release_mbid=str(UUID(int=6)), release_date="2025-01-03"),
        _row(artist_mbids=[str(OTHER)], release_mbid=str(UUID(int=7))),
    )
    assert cache_weekly_releases(cache, http, iter((*MEMBERS, *MEMBERS)), local) == 2
    http.json.assert_called_once_with(
        "https://api.listenbrainz.org/1/explore/fresh-releases/"
        "?release_date=2025-01-03&past=true&future=false&days=7"
    )
    assert set(pages) == {KEY, f"musicbrainz:linked-releases-v3:{SECOND}"}
    doc, observed = pages[KEY]
    assert observed == NOW and set(doc) == {"items", "retry"} and doc["retry"] is True
    items = doc["items"]
    assert isinstance(items, list)
    [item] = items
    assert item["artist"] == "Same Name" and item["artist_mbid"] == str(ARTIST)
    assert item["source"] == "listenbrainz" and item["release_id"] == str(ALBUM)
    assert item["date"] == "2024-12-28"  # Earlier than the like. Display does not grant audio.
    assert cache_weekly_releases(cache, http, MEMBERS, NOW) == 0
    assert cache.update.call_count == 2


@pytest.mark.parametrize(
    "changes",
    [
        {"artist_mbids": [str(ARTIST), str(OTHER)]},
        {"artist_mbids": [str(ARTIST), str(ARTIST)]},
        {"artist_mbids": [str(OTHER)]},
        {"artist_credit_name": "  "},
        {"artist_credit_name": "Hidden\u202e"},
        {"release_mbid": "not-an-id"},
        {"release_date": "2024-12-27"},
        {"release_date": "2025-01-04"},
        {"release_date": "2025-01"},
        {"release_date": "2025-01-02T10:00:00Z"},
        {"release_group_secondary_type": ["Compilation"]},
        {"release_name": "Winter (Remastered)"},
        {"first_release_date": "2019-02-01"},
    ],
)
def test_rejects_unconfirmed_billing_dates_and_reissues(changes: dict[str, object]) -> None:
    cache = _cache({})
    assert cache_weekly_releases(cache, _http(_row(**changes)), MEMBERS, NOW) == 0
    cache.update.assert_not_called()


def test_rejects_artist_and_edition_conflicts() -> None:
    cache = _cache({})
    for other in (
        _row(artist_credit_name="Different", release_mbid=str(UUID(int=10))),
        _row(artist_mbids=[str(SECOND)]),
        _row(release_name="Different title"),
    ):
        assert cache_weekly_releases(cache, _http(_row(), other), MEMBERS, NOW) == 0
    cache.update.assert_not_called()


def test_hidden_by_native_overview_or_older_edition() -> None:
    key = f"musicbrainz:artist-overview-v1:{ARTIST}"
    pages: _Pages = {key: ({"latest": [{"title": "Winter", "release_date": "2016-05"}]}, NOW)}
    assert cache_weekly_releases(_cache(pages), _http(_row()), MEMBERS, NOW) == 0
    assert KEY not in pages


@pytest.mark.parametrize("old", [{"items": [{"source": "apple"}]}, {"scan_candidates": [{}]}])
def test_keep_fresh_data_even_if_another_refresh_wins_the_lock(old: dict[str, object]) -> None:
    pages: _Pages = {KEY: (old, NOW - timedelta(minutes=45))}
    cache = _cache(pages)
    previous = pages[KEY]
    assert cache_weekly_releases(cache, _http(_row()), MEMBERS, NOW) == 0
    cache.update.assert_not_called()
    cache.saved.side_effect = lambda _: None  # The first read races the regular provider.
    assert cache_weekly_releases(cache, _http(_row()), MEMBERS, NOW) == 0
    cache.update.assert_called_once()
    assert pages[KEY] == previous


def test_replace_stale_or_empty_page_without_extending_old_items_or_grants() -> None:
    stale = {"items": [{"source": "apple"}], "scan_candidates": [{}]}
    for page in ((stale, NOW - timedelta(hours=6)), ({"items": [], "retry": True}, NOW)):
        pages: _Pages = {KEY: page}
        assert cache_weekly_releases(_cache(pages), _http(_row()), MEMBERS, NOW) == 1
        doc, _ = pages[KEY]
        assert set(doc) == {"items", "retry"}
        items = doc["items"]
        assert isinstance(items, list) and [item["source"] for item in items] == ["listenbrainz"]


def test_no_members_or_invalid_source_never_writes_cache() -> None:
    cache, http = _cache({}), _http()
    assert cache_weekly_releases(cache, http, (), NOW) == 0
    with pytest.raises(ValueError):
        cache_weekly_releases(cache, http, MEMBERS, NOW.replace(tzinfo=None))
    http.json.assert_not_called()
    http.json.return_value = {"payload": {}}
    with pytest.raises(ReleaseSourceError):
        cache_weekly_releases(cache, http, MEMBERS, NOW)
    cache.update.assert_not_called()
