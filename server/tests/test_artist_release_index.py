from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from json import dumps, loads
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.adapters.artist_release_sources import ArtistRelease, ArtistReleaseSources
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.release_source_http import ReleaseSourceError
from autplay.application.artist_release_index import ArtistReleaseIndex, linked_artist_ids
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.personal_release_audience import ReleaseAudienceMember
from autplay.application.personal_releases import (
    PersonalCatalog,
    confirm_external_editions,
    recent_editions,
)
from autplay.domain.auth import AccountRole, Principal

_APPLE = "https://music.apple.com/gb/artist/example/123"
_YANDEX = "https://music.yandex.ru/artist/32"
_JAMENDO = "https://www.jamendo.com/artist/27/artist-name"
_SPOTIFY = "https://open.spotify.com/artist/" + "A" * 22


def _document(artist: UUID, *links: str) -> dict[str, object]:
    return {
        "id": str(artist),
        "name": "Same Name",
        "relations": [{"url": {"resource": link}, "ended": False} for link in links]
        + [{"url": {"resource": _APPLE + "4"}, "ended": True}],
    }


def test_artist_profiles_require_exact_identity_and_no_conflicting_active_links() -> None:
    artist = uuid4()
    links = _document(
        artist,
        _APPLE,
        _SPOTIFY + "?si=1",
        _YANDEX,
        _JAMENDO,
        _YANDEX + "/tracks",
        "https://itunes.apple.com/artist/id123",
        _APPLE.replace(".com", ".com.invalid"),
        _SPOTIFY.replace("/artist/", "/album/"),
    )
    assert linked_artist_ids(artist, links) == {
        "apple": "123",
        "yandex": "32",
        "jamendo": "27",
        "listenbrainz": str(artist),
    }
    assert linked_artist_ids(uuid4(), links) == {}
    base = {"listenbrainz": str(artist)}
    assert (
        linked_artist_ids(
            artist,
            _document(
                artist,
                _APPLE,
                _APPLE + "1",
                _YANDEX,
                _YANDEX + "1",
                _JAMENDO,
                "https://jamendo.com/en/artist/33/jazz",
                _SPOTIFY,
            ),
        )
        == base
    )
    assert linked_artist_ids(artist, _document(artist, _SPOTIFY, _SPOTIFY.lower())) == base
    assert (
        linked_artist_ids(
            artist,
            _document(
                artist,
                "https://other.invalid/" + _APPLE,
                "https://music.yandex.ru/album/42",
                "https://jamendo.com/artist/unbound",
                "https://jamendo.com/artist/123foo",
            ),
        )
        == base
    )


def _overview() -> dict[str, object]:
    return {
        "release_credits_version": 1,
        "baseline_id": str(uuid4()),
        "tracks": {"items": []},
        "releases": {
            "items": [
                {"title": "Known Album", "release_date": "2024-12"},
                {"title": "Only here", "release_date": "2024"},
            ]
        },
        "latest": [{"title": "Known Hit", "release_date": "2024-11-15"}],
        "checked_day": "2025-01-02",
    }


def test_supplement_deduplicates_before_and_after_baseline_and_leaves_grants_alone() -> None:
    artist = uuid4()
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    cache = Mock(spec_set=CatalogPageCache)
    cache.library_artist_id.return_value = None
    sources = Mock(spec_set=ArtistReleaseSources)
    original = _overview()
    old = dumps(original)
    data = {f"musicbrainz:artist-overview-v1:{artist}": original}
    cache.saved.side_effect = lambda key: (data[key], datetime.now(UTC)) if key in data else None

    def update(key: str, refresh: Callable[[object], dict[str, object]], **kwargs: object) -> None:
        data[key] = refresh(None)

    cache.update.side_effect = update

    def releases(source: str, identity: str) -> list[ArtistRelease]:
        if source == "apple":
            assert identity == "123"
            return [
                ArtistRelease("apple", identity, "1", "Known Album - EP", "2024-12"),
                ArtistRelease("apple", identity, "2", "Known hit - Single", "2024-11"),
                ArtistRelease("apple", identity, "3", "Echo! - Single", "2024-11-09"),
                ArtistRelease("apple", identity, "4", "Sound", "2024-10-11", "036000291452"),
                ArtistRelease("apple", identity, "5", "Future", "9999-10-01"),
                ArtistRelease("apple", "44", "6", "Namesake", "2024-10-02"),
                ArtistRelease("apple", identity, "4", "Renamed Copy", "2024-09"),
            ]
        if source == "listenbrainz":
            assert identity == str(artist)
            return []
        assert source == "yandex" and identity == "32"
        return [
            ArtistRelease(source, identity, "102", "ECHO", "2024-11"),
            ArtistRelease(
                source, identity, "103", "Different Title", "2024-10-11", "00036000291452"
            ),
            ArtistRelease(source, identity, "104", "Only here", "2024-08"),
        ]

    sources.releases.side_effect = releases
    read = Mock(return_value=dumps(_document(artist, _APPLE, _YANDEX, _SPOTIFY)).encode())
    service = MusicDiscoveryService(
        lambda _: pytest.fail("Unexpected provider call"),
        cache,
        read_public=read,
        release_index=ArtistReleaseIndex(cache, sources),
    )
    tasks: list[Callable[[], None]] = []
    first = service.artist_overview(owner, artist, tasks.append)
    assert first["external_releases"] == [] and first["external_refreshing"]
    service.artist_overview(owner, artist, tasks.append)
    # Each read schedules an artwork prefetch. The release lookup is shared.
    assert len(tasks) == 3
    read.assert_not_called()
    tasks[1]()
    tasks.clear()
    read.assert_called_once_with(
        owner, f"https://musicbrainz.org/ws/2/artist/{artist}?inc=url-rels&fmt=json"
    )
    next_page = service.artist_overview(
        owner, artist, tasks.append, UUID(str(original["baseline_id"]))
    )
    assert (
        len(tasks) == 1 and "releases" not in next_page and "external_refreshing" not in next_page
    )
    external = next_page["external_releases"]
    assert isinstance(external, list)
    assert [r["title"] for r in external] == ["Echo! - Single", "Sound", "Only here"]
    assert {r["artist_mbid"] for r in external} == {str(artist)}
    assert all("mbid" not in r and "url" not in r for r in external)
    assert next_page["latest"] == first["latest"] and dumps(original) == old
    for call in cache.remember_cards.call_args_list:
        assert all(r not in call.args[0] for r in external)


def test_skipped_supplement_does_not_cache_failure_or_block_next_poll() -> None:
    from threading import BoundedSemaphore

    artist = uuid4()
    cache = Mock(spec_set=CatalogPageCache)
    cache.saved.return_value = None
    index = ArtistReleaseIndex(cache, Mock(spec_set=ArtistReleaseSources))
    lookup = Mock(return_value={})
    slot = BoundedSemaphore(1)
    with slot:
        index.supplement(artist, {}, lookup, lambda run: run(), background_slot=slot)
    lookup.assert_not_called()
    cache.update.assert_not_called()
    index.supplement(artist, {}, lookup, lambda run: run(), background_slot=slot)
    lookup.assert_called_once()
    cache.update.assert_called_once()


def test_one_failed_service_does_not_hide_the_other_or_block_retries() -> None:
    artist = uuid4()
    cache = Mock(spec_set=CatalogPageCache)
    sources = Mock(spec_set=ArtistReleaseSources)
    sources.releases.side_effect = [
        ReleaseSourceError("rate_limited"),
        [ArtistRelease("listenbrainz", str(artist), str(uuid4()), "Survivor", "2024-11")],
    ]
    index = ArtistReleaseIndex(cache, sources)
    tasks: list[Callable[[], None]] = []
    cache.saved.return_value = None

    def load() -> dict[str, object]:
        return _document(artist, _APPLE, _SPOTIFY)

    index.supplement(artist, {}, load, tasks.append)
    tasks.pop()()
    payload = cache.update.call_args.args[1](None)
    assert payload["retry"] and payload["items"][0]["title"] == "Survivor"
    cache.saved.return_value = payload, datetime.now(UTC) - timedelta(minutes=10)
    assert index.supplement(artist, {}, load, tasks.append) == {
        "external_releases": [
            {k: v for k, v in payload["items"][0].items() if not k.startswith("_")}
        ]
    }
    assert not tasks
    cache.saved.return_value = payload, datetime.now(UTC) - timedelta(minutes=20)
    assert index.supplement(artist, {}, load, tasks.append)["external_refreshing"]
    assert len(tasks) == 1


def test_no_name_lookup_on_missing_or_mismatched_identity() -> None:
    artist = uuid4()
    sources = Mock(spec_set=ArtistReleaseSources)
    cache = Mock(spec_set=CatalogPageCache)
    cache.saved.return_value = None
    index = ArtistReleaseIndex(cache, sources)
    index.supplement(artist, {}, lambda: _document(artist), lambda run: run())
    index.supplement(artist, {}, lambda: _document(uuid4(), _APPLE), lambda run: run())
    sources.releases.assert_called_once_with("listenbrainz", str(artist))


def test_catalogue_evidence_is_internal_and_a_future_album_cannot_join_two_releases() -> None:
    artist = uuid4()
    sources = Mock(spec_set=ArtistReleaseSources)
    cache = Mock(spec_set=CatalogPageCache)
    cache.saved.return_value = None
    index = ArtistReleaseIndex(cache, sources)
    group = str(uuid4())
    first = str(uuid4())
    edition = str(uuid4())
    sources.releases.side_effect = [
        [
            ArtistRelease("apple", "123", "33", "River", "2024-09", "036000291452"),
            ArtistRelease("apple", "123", "45", "Bridge", "9999-12", "036000291452"),
        ],
        [
            ArtistRelease("yandex", "32", "40", "New Name", "2024-09-11", "00036000291452"),
            ArtistRelease("yandex", "32", "41", "Bridge", "2024-11"),
            ArtistRelease("yandex", "32", "42", "Old title", "2017-10"),
            ArtistRelease("yandex", "32", "43", "Old title", "2025-11-02"),
        ],
        [
            ArtistRelease(
                "listenbrainz", str(artist), edition, "NEW NAME!", "2024-09-11", group=group
            ),
            ArtistRelease(
                "listenbrainz", str(artist), str(uuid4()), "2015 album", "2024-11", group=first
            ),
        ],
    ]
    doc = _document(artist, _APPLE, _YANDEX)
    index.supplement(artist, {}, lambda: doc, lambda run: run())
    call = cache.update.call_args
    assert call.kwargs["ttl"] <= timedelta(hours=6)
    saved = call.args[1](None)
    cache.saved.return_value = saved, datetime.now(UTC)
    native: dict[str, object] = {"first_group_dates": {first: "2015-03"}}

    def cards() -> list[dict[str, str]]:
        items = index.supplement(artist, native, lambda: doc, lambda run: run())[
            "external_releases"
        ]
        assert isinstance(items, list)
        return items

    assert [r["title"] for r in cards()] == ["Bridge", "NEW NAME!", "Old title"]
    assert cards()[1] == {
        "artist_mbid": str(artist),
        "artist": "Same Name",
        "artist_id": str(artist),
        "source": "listenbrainz",
        "release_id": edition,
        "title": "NEW NAME!",
        "date": "2024-09-11",
    }
    assert cards()[2]["date"] == "2017-10"
    # Preserve alternate titles across the JSON cache roundtrip. Neither the
    # auxiliary evidence nor an arbitrary provider field is an Android field.
    restored = loads(dumps(saved))
    restored["items"][0]["untrusted"] = "unused"
    cache.saved.return_value = restored, datetime.now(UTC)
    assert "untrusted" not in cards()[0]
    native["latest"] = [{"title": "River", "release_date": "2024-09-11"}]
    assert [r["title"] for r in cards()] == ["Bridge", "Old title"]
    native["latest"] = [
        {"release_group_id": group, "title": "Another language", "release_date": "2020"}
    ]
    assert [r["title"] for r in cards()] == ["Bridge", "Old title"]


def test_six_hour_check_can_drift_and_cannot_replay_legacy_spotify_rows() -> None:
    artist = uuid4()
    cache = Mock(spec_set=CatalogPageCache)
    index = ArtistReleaseIndex(cache, Mock(spec_set=ArtistReleaseSources))
    stale = {
        "items": [
            {"artist_mbid": str(artist), "source": "spotify", "title": "Old", "date": "2024-12-01"}
        ]
    }
    now = datetime.now(UTC)
    cache.saved.return_value = stale, now
    assert index.supplement(artist, {}, Mock(), Mock()) == {"external_releases": []}
    cache.saved.return_value = stale, now - timedelta(hours=5, minutes=59)
    tasks: list[Callable[[], None]] = []
    assert index.supplement(artist, {}, Mock(), tasks.append)["external_refreshing"]
    assert len(tasks) == 1


def test_personal_scan_retains_private_editions_hidden_by_month_title_and_page_limit() -> None:
    artist, first, second, external = uuid4(), uuid4(), uuid4(), uuid4()
    now = datetime.now(UTC)
    today = now.date()
    day = today.isoformat()
    member = ReleaseAudienceMember(artist, uuid4(), now - timedelta(days=4), False)
    original = _overview()
    original["latest"] = [{"title": "River", "release_date": day[:7]}]
    pages = {f"musicbrainz:artist-overview-v1:{artist}": original}
    cache = Mock(spec_set=CatalogPageCache)
    cache.saved.side_effect = lambda key: (pages[key], now) if key in pages else None

    def update(key: str, refresh: Callable[[object], dict[str, object]], **kwargs: object) -> None:
        pages[key] = loads(dumps(refresh(None)))

    cache.update.side_effect = update
    sources = Mock(spec_set=ArtistReleaseSources)
    expected = {first: today, second: today}
    filler = []
    for i in range(26):
        release = uuid4()
        filler.append(ArtistRelease("listenbrainz", str(artist), str(release), f"Track {i}", day))
        expected[release] = today
    sources.releases.side_effect = [
        [
            ArtistRelease("apple", "123", "1", "River - Single", day),
            ArtistRelease("apple", "999", "2", "Namesake", day),
            ArtistRelease("apple", "123", "3", "Month only", day[:7]),
        ],
        [
            *filler,
            ArtistRelease("listenbrainz", str(artist), str(first), "River", day),
            ArtistRelease("listenbrainz", str(artist), str(second), "River", day),
            ArtistRelease("listenbrainz", str(artist), str(first), "Same ID", day),
            ArtistRelease("listenbrainz", str(uuid4()), str(uuid4()), "Namesake", day),
            ArtistRelease("listenbrainz", str(artist), str(uuid4()), "Future", "9999-12-01"),
        ],
    ]
    http = Mock()
    http.json.return_value = _document(artist, _APPLE)
    catalog = PersonalCatalog(cache, sources)
    native, hints = catalog.overview(http, artist, now)
    assert catalog.overview(http, artist, now) == (native, hints)
    assert sources.releases.call_count == 2
    rows = hints["external_releases"]
    assert isinstance(rows, list) and len(rows) == len(expected) + 1
    assert recent_editions(native, hints, member, today) == expected

    public = catalog.index.supplement(artist, native, Mock(), Mock())
    cards = public["external_releases"]
    assert list(public) == ["external_releases"] and isinstance(cards, list)
    assert len(cards) == 25 and all(row["title"] != "River" for row in cards)
    assert "scan_candidates" not in dumps(public)

    # A non-MB hint must still have a unique, exact album credit in the dated index.
    release_row = {
        "id": str(external),
        "status": "Official",
        "date": day,
        "title": "River",
        "artist-credit": [
            {"name": "Same Name", "artist": {"id": str(artist), "name": "Same Name"}}
        ],
        "release-group": {"id": str(uuid4()), "primary-type": "Single", "first-release-date": day},
    }
    http.json.return_value = {"releases": [release_row], "count": 1, "offset": 0}
    assert confirm_external_editions(http, member, hints, today) == {external: today}
    release_row["artist-credit"] = [{"name": "Same Name", "artist": {"id": str(uuid4())}}]
    assert not confirm_external_editions(http, member, hints, today)
