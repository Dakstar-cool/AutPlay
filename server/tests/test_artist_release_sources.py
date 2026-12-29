"""Synthetic catalogue responses only. No account, external requests or audio."""

from collections.abc import Iterator
from typing import Any
from unittest.mock import Mock
from urllib.parse import parse_qs, urlsplit
from uuid import UUID

import httpx2
import pytest
from autplay.adapters.artist_release_sources import ArtistRelease, ArtistReleaseSources
from autplay.adapters.release_source_http import PublicReleaseHttp, ReleaseHttp, ReleaseSourceError

APPLE = "91827364"
ARTIST = str(UUID(int=20))
ALBUM = str(UUID(int=21))
GROUP = str(UUID(int=22))
OTHER = str(UUID(int=23))


def _apple(**fields: object) -> dict[str, Any]:
    return {
        "wrapperType": "collection",
        "collectionType": "Album",
        "collectionName": "North",
        "collectionId": 92345,
        "artistId": int(APPLE),
        "artistName": "Example",
        "releaseDate": "2026-12-27T23:00:00Z",
        "trackCount": 11,
    } | fields


@pytest.fixture
def catalogue() -> Iterator[
    tuple[ArtistReleaseSources, list[httpx2.Request], list[dict[str, Any]]]
]:
    calls: list[httpx2.Request] = []
    responses: list[dict[str, Any]] = []

    def handle(request: httpx2.Request) -> httpx2.Response:
        calls.append(request)
        return httpx2.Response(200, json=responses.pop(0))

    http = PublicReleaseHttp(
        client=httpx2.Client(transport=httpx2.MockTransport(handle)),
        artist_lookup=True,
        sleep=lambda _: None,
    )
    try:
        yield (
            ArtistReleaseSources(http, jamendo_client_id="fixture", country="gb"),
            calls,
            responses,
        )
    finally:
        http.close()


def test_apple_uses_lookup_and_filters_namesakes_and_duplicate_ids(
    catalogue: tuple[ArtistReleaseSources, list[httpx2.Request], list[dict[str, Any]]],
) -> None:
    sources, calls, responses = catalogue
    rows = [
        {"wrapperType": "artist", "artistId": int(APPLE)},
        _apple(),
        _apple(),
        _apple(artistId=999, collectionId=2),
        _apple(artistId=None, collectionId=3),
        _apple(collectionType="TV Season", collectionId=4),
        _apple(collectionId=5, releaseDate="2026-02-29"),
        _apple(collectionId=6, releaseDate="2026-11"),
        _apple(collectionId="4/track"),
        _apple(collectionId=7, releaseDate="2026"),
        _apple(collectionId=8, collectionName=" "),
    ]
    responses.append({"resultCount": len(rows), "results": rows})
    assert sources.releases("apple", APPLE) == [
        ArtistRelease("apple", APPLE, "92345", "North", "2026-12-27", track_count=11),
        ArtistRelease("apple", APPLE, "6", "North", "2026-11", track_count=11),
    ]
    [request] = calls
    assert "authorization" not in request.headers
    url = urlsplit(str(request.url))
    assert url.netloc == "itunes.apple.com" and url.path == "/lookup"
    assert parse_qs(url.query) == {
        "id": [APPLE],
        "entity": ["album"],
        "country": ["GB"],
        "sort": ["recent"],
        "limit": ["50"],
    }


def test_apple_rejects_mismatched_response_artist() -> None:
    http = Mock(spec=ReleaseHttp)
    http.json.return_value = {
        "resultCount": 2,
        "results": [{"wrapperType": "artist", "artistId": 999}, _apple()],
    }
    with pytest.raises(ReleaseSourceError, match="artist_mismatch"):
        ArtistReleaseSources(http).releases("apple", APPLE)


def _track(artist: int = 42, album_artist: int = 42, **fields: object) -> dict[str, Any]:
    return {
        "artists": [{"id": artist, "name": "Same Name"}],
        "albums": [
            {
                "id": 501,
                "artists": [{"id": album_artist, "name": "Same Name"}],
                "title": "North",
                "releaseDate": "2026-12-27T23:11:10+03:00",
            }
            | fields
        ],
    }


def _page(page: int, total: int, tracks: list[dict[str, Any]]) -> dict[str, Any]:
    return {
        "result": {
            "pager": {"page": page, "total": total, "perPage": 70},
            "tracks": tracks,
        }
    }


def test_yandex_discography_requires_both_credits_and_keeps_month_precision(
    catalogue: tuple[ArtistReleaseSources, list[httpx2.Request], list[dict[str, Any]]],
) -> None:
    sources, calls, responses = catalogue
    responses.extend(
        [
            _page(0, 77, [_track()] * 70),
            _page(
                1,
                77,
                [
                    _track(artist=12, id=1),
                    _track(album_artist=3, id=2),
                    _track(id=3, releaseDate="2026-11", title="November", trackCount=4),
                    _track(id=4, originalReleaseDate="2025-11-08"),
                    _track(id=5, releaseDate=None, year=2026),
                    _track(id=6, version="2014 Remastered"),
                    _track(id=7, type="compilation"),
                ],
            ),
        ]
    )
    assert sources.releases("yandex", "42") == [
        ArtistRelease("yandex", "42", "501", "North", "2026-12-27"),
        ArtistRelease("yandex", "42", "3", "November", "2026-11", track_count=4),
    ]
    assert [str(call.url) for call in calls] == [
        f"https://api.music.yandex.net/artists/42/tracks?page={i}&page-size=70" for i in [0, 1]
    ]
    assert all("authorization" not in request.headers for request in calls)


def test_yandex_bad_pager_does_not_trigger_more_lookups() -> None:
    http = Mock(spec=ReleaseHttp)
    http.json.return_value = _page(0, 10_000, [_track()])
    with pytest.raises(ReleaseSourceError, match="schema_invalid"):
        ArtistReleaseSources(http).releases("yandex", "42")
    assert http.json.call_count == 1


def test_yandex_flag_and_scan_limit() -> None:
    http = Mock(spec=ReleaseHttp)
    assert ArtistReleaseSources(http, yandex_enabled=False).releases("yandex", "42") == []
    http.json.assert_not_called()
    http.json.side_effect = [_page(page, 25_000, [_track()] * 70) for page in range(12)]
    assert len(ArtistReleaseSources(http).releases("yandex", "42")) == 1
    assert http.json.call_count == 12


def test_jamendo_reads_only_releases_by_artist_id_and_never_uses_audio_urls(
    catalogue: tuple[ArtistReleaseSources, list[httpx2.Request], list[dict[str, Any]]],
) -> None:
    sources, calls, responses = catalogue
    row = {
        "artist_id": "42",
        "id": "501",
        "name": "New",
        "releasedate": "2026-12",
        "artist_name": "Same Name",
        "zip_allowed": False,
        "zip": "https://example.invalid/",
    }
    rows = [row, row, row | {"artist_id": "41", "id": "99"}, row | {"id": "3", "name": "Reissue"}]
    responses.append(
        {"headers": {"status": "success", "code": 0, "results_count": len(rows)}, "results": rows}
    )
    assert sources.releases("jamendo", "42") == [
        ArtistRelease("jamendo", "42", "501", "New", "2026-12")
    ]
    [call] = calls
    assert "authorization" not in call.headers
    url = urlsplit(str(call.url))
    assert url.netloc == "api.jamendo.com" and url.path == "/v3.0/albums/"
    assert parse_qs(url.query) == {
        "client_id": ["fixture"],
        "artist_id": ["42"],
        "format": ["json"],
        "order": ["releasedate_desc"],
        "limit": ["50"],
    }


def test_listenbrainz_shared_feed_filters_by_mbid_and_deduplicates_editions(
    catalogue: tuple[ArtistReleaseSources, list[httpx2.Request], list[dict[str, Any]]],
) -> None:
    sources, calls, responses = catalogue
    row = {
        "artist_mbids": [ARTIST],
        "artist_credit_name": "Same Name",
        "release_name": "Ice",
        "release_date": "2026-12-15",
        "release_mbid": ALBUM,
        "release_group_mbid": GROUP,
        "release_group_primary_type": "Single",
    }
    another = row | {"artist_mbids": [OTHER], "release_mbid": str(UUID(int=24))}
    joint = row | {"artist_mbids": [OTHER, ARTIST], "release_mbid": str(UUID(int=25))}
    responses.append(
        {
            "payload": {
                "releases": [
                    row,
                    row,
                    another,
                    joint,
                    row | {"release_mbid": "invalid"},
                    row | {"release_mbid": str(UUID(int=26)), "release_date": "2026"},
                    row | {"release_mbid": str(UUID(int=27)), "first_release_date": "2004-01-01"},
                    row
                    | {
                        "release_mbid": str(UUID(int=28)),
                        "release_group_secondary_type": "Compilation",
                    },
                    row | {"release_mbid": str(UUID(int=29)), "artist_mbids": ["invalid"]},
                ]
            }
        }
    )
    assert sources.releases("listenbrainz", ARTIST) == [
        ArtistRelease("listenbrainz", ARTIST, identity, "Ice", "2026-12-15", group=GROUP)
        for identity in (ALBUM, str(UUID(int=25)))
    ]
    assert [r.release_id for r in sources.releases("listenbrainz", OTHER)] == [
        str(UUID(int=24)),
        str(UUID(int=25)),
    ]
    [call] = calls
    url = urlsplit(str(call.url))
    assert url.netloc == "api.listenbrainz.org" and url.path == "/1/explore/fresh-releases/"
    assert parse_qs(url.query)["future"] == ["false"]
    assert ARTIST not in url.query and OTHER not in url.query


@pytest.mark.parametrize(
    "source,artist",
    [
        ("apple", "0"),
        ("apple", "\uff11\uff12\uff13"),
        ("apple", "999/?query=123"),
        ("spotify", "A" * 22),
        ("listenbrainz", "invalid"),
        ("listenbrainz", str(UUID(int=0))),
        ("jamendo", "../99"),
        ("yandex", "3" * 18),
        ("spotify", "../" + "A" * 19),
        ("other", APPLE),
    ],
)
def test_bad_ids_never_reach_the_transport(source: str, artist: str) -> None:
    http = Mock(spec=ReleaseHttp)
    with pytest.raises(ReleaseSourceError, match="invalid_artist"):
        ArtistReleaseSources(http).releases(source, artist)
    http.json.assert_not_called()


@pytest.mark.parametrize("client", [None, "bad key"])
def test_missing_credentials_do_not_send_jamendo_requests(client: str | None) -> None:
    http = Mock(spec=ReleaseHttp)
    with pytest.raises(ReleaseSourceError, match="credential"):
        ArtistReleaseSources(http, jamendo_client_id=client).releases("jamendo", "42")
    http.json.assert_not_called()


def test_retry_after_is_shared_between_artists_but_not_across_services() -> None:
    http = Mock(spec=ReleaseHttp)
    http.json.side_effect = [
        ReleaseSourceError("rate_limited", retry_after=120),
        _page(0, 0, []),
        {"results": [], "resultCount": 0},
    ]
    now = 0.0
    provider = ArtistReleaseSources(http, clock=lambda: now)
    with pytest.raises(ReleaseSourceError, match="rate_limited"):
        provider.releases("apple", APPLE)
    now = 100.0
    with pytest.raises(ReleaseSourceError, match="rate_limited"):
        provider.releases("apple", "22")
    assert provider.releases("yandex", "42") == []
    assert http.json.call_count == 2
    # Local retries do not prolong the upstream cooldown.
    for instant in [101.0, 115.0, 119.9]:
        now = instant
        with pytest.raises(ReleaseSourceError, match="rate_limited"):
            provider.releases("apple", "22")
    now = 120.0
    assert provider.releases("apple", APPLE) == []
    assert http.json.call_count == 3


def test_apple_budget_across_artists_and_scoped_lookup_host() -> None:
    http = Mock(spec=ReleaseHttp)
    http.json.return_value = {"results": [], "resultCount": 0}
    sources = ArtistReleaseSources(http, clock=lambda: 0.0)
    for i in range(20):
        assert sources.releases("apple", str(i + 1)) == []
    with pytest.raises(ReleaseSourceError, match="rate_limited"):
        sources.releases("apple", APPLE)
    assert http.json.call_count == 20
    client = Mock(spec=httpx2.Client)
    standard = PublicReleaseHttp(client=client)
    artist = PublicReleaseHttp(client=client, artist_lookup=True)
    url = "https://itunes.apple.com/lookup?id=42"
    with pytest.raises(ReleaseSourceError, match="url_rejected"):
        standard.json(url)
    with pytest.raises(ReleaseSourceError, match="url_rejected"):
        artist.json(url, headers={"Authorization": "fixture"})
    with pytest.raises(ReleaseSourceError, match="url_rejected"):
        artist.json("https://itunes.apple.com/search?term=test")
    client.stream.assert_not_called()


@pytest.mark.parametrize(
    "url",
    [
        "https://api.jamendo.com/v3.0/albums/file/",
        "https://api.music.yandex.net/artists/42/tracks?page=12&page-size=70",
        "https://api.music.yandex.net/artists/42/tracks?page=1&page-size=70&token=some",
        "https://api.music.yandex.net/search?text=x&type=track&page=0",
        "https://api.listenbrainz.org/1/user/x",
        "https://accounts.spotify.com/api/token",
        "https://api.spotify.com/v1/artists/42/albums",
    ],
)
def test_artist_mode_is_narrower_than_chart_mode(url: str) -> None:
    client = Mock(spec=httpx2.Client)
    http = PublicReleaseHttp(client=client, artist_lookup=True)
    with pytest.raises(ReleaseSourceError, match="url_rejected"):
        http.json(url)
    client.stream.assert_not_called()


def test_fresh_feed_expires_before_the_next_round_and_http_does_not_pin_it() -> None:
    calls = 0

    def handle(request: httpx2.Request) -> httpx2.Response:
        nonlocal calls
        calls += 1
        return httpx2.Response(200, json={"payload": {"releases": []}})

    http = PublicReleaseHttp(
        client=httpx2.Client(transport=httpx2.MockTransport(handle)),
        artist_lookup=True,
        sleep=lambda _: None,
    )
    now = 0.0
    provider = ArtistReleaseSources(http, clock=lambda: now)
    try:
        for i in range(10):
            assert provider.releases("listenbrainz", str(UUID(int=100 + i))) == []
        assert calls == 1
        now = 6 * 3600 - 120
        assert provider.releases("listenbrainz", ARTIST) == []
        assert calls == 2 and not http.cache
    finally:
        http.close()
