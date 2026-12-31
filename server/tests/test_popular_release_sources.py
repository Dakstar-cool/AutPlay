"""Recorded source shapes and transport failures; no credentials or live network."""

from __future__ import annotations

import json
import logging
from datetime import UTC, date, datetime, timedelta
from pathlib import Path
from typing import Any
from unittest.mock import Mock
from urllib.parse import parse_qs, urlsplit
from uuid import uuid4

import httpx2
import pytest
from autplay.adapters.popular_release_sources import (
    PopularReleaseSources,
    ReleaseCredentials,
    youtube_recording_links,
)
from autplay.adapters.release_source_http import PublicReleaseHttp, ReleaseSourceError, retry_after
from autplay.application.popular_releases import PopularReleaseWatcher
from autplay.domain.popular_releases import (
    PUBLIC_CHARTS,
    RELEASE_SOURCES,
    ReleasePolicy,
    ReleaseSignal,
    ReleaseTrack,
)

TODAY = date(2026, 11, 30)
RECORDING = "d42ebeb5-adbf-4cb6-b042-eaa37023ff41"
RELEASE = "ffdb929a-8782-4256-93e5-955f97c525f8"
ALBUM = "0123456789abcdefghijkl"
SONG = "abcdefghijkl0123456789"
ARTIST = "abcdefghijklmnopqrstuv"
YOUTUBE_ID = "123456789ab"
STREAM_RELATION = "7e41ef12-a124-4324-afdb-fdbae687a89c"


def streaming_link(url: str, **changes: Any) -> dict[str, Any]:
    return {
        "type-id": STREAM_RELATION,
        "target-type": "url",
        "url": {"resource": url},
        **changes,
    }


CHARTS = {
    "zvyki": """<li class="track"><em><a href="/unused">skip</a> 03:00</em>
                <span class="cartist">Artist</span><span class="ctitle">Song</span></li>""",
    "zvukofon": """<li class="topcharts__item mustoggler">
            <span class="topcharts__item-title-artist">Artist</span>
            <span class="topcharts__item-title-track">Song</span>
            <div class="topcharts__item-info-time_total">03:00</div></li>""",
    "lightaudio": """<div class="item" itemprop="track"><div class="title">
            <span class="title">Song</span><span class="autor"><a>Artist</a></span></div>
            <span class="d">3:00</span><a href="/unused">ignore</a></div>""",
    "morsmusic": """<div class="track mustoggler"><a class="media-name">Song</a>
            <div class="media-artist"><a>Artist</a></div>
            <div class="track__fulltime">03:00</div></div>""",
}


class SourceFixture:
    def chart(self, source: str) -> str:
        return CHARTS[source]

    def __init__(self) -> None:
        self.calls: list[str] = []

    def json(self, url: str, **kwargs: Any) -> dict[str, Any]:
        self.calls.append(url)
        parsed = urlsplit(url)
        host, path, query = parsed.hostname, parsed.path, parse_qs(parsed.query)
        recording = {
            "id": RECORDING,
            "title": "Song",
            "artist-credit": [{"name": "Artist"}],
            "length": 180000,
            "first-release-date": "2026-11-25",
            "isrcs": ["USAAA2600001"],
        }
        if host == "rss.marketingtools.apple.com":
            return {
                "feed": {
                    "results": [
                        {
                            "id": 1,
                            "name": "Song",
                            "artistName": "Artist",
                            "releaseDate": "2026-11-25",
                        }
                    ]
                }
            }
        if host == "api.listenbrainz.org":
            if "sitewide" in path:
                return {
                    "payload": {
                        "recordings": [
                            {
                                "artist_name": "Artist",
                                "track_name": "Song",
                                "recording_mbid": RECORDING,
                            }
                        ]
                    }
                }
            return {
                "payload": {"releases": [{"release_mbid": RELEASE, "release_date": "2026-11-25"}]}
            }
        if host == "musicbrainz.org":
            if path == "/ws/2/recording/" + RECORDING:
                assert "url-rels" in query["inc"][0]
                return {
                    **recording,
                    "relations": [
                        streaming_link(f"https://music.youtube.com/watch?v={YOUTUBE_ID}")
                    ],
                }
            if path.startswith("/ws/2/release/"):
                # Release-level credits must work even when an embedded recording omits them.
                embedded = {k: v for k, v in recording.items() if k != "artist-credit"}
                return {
                    "artist-credit": [{"name": "Artist"}],
                    "media": [{"tracks": [{"recording": embedded}]}],
                }
            return {"count": 1, "recordings": [recording]}
        if host == "api.deezer.com":
            if "chart" in path:
                return {"data": [{"id": 42}]}
            return {
                "artist": {"name": "Artist"},
                "title": "Song",
                "duration": 180,
                "isrc": "USAAA2600001",
                "release_date": "2026-11-25",
            }
        if host == "ws.audioscrobbler.com":
            assert query["method"] == ["chart.getTopTracks"]
            return {
                "tracks": {
                    "track": [
                        {
                            "artist": {"name": "Artist"},
                            "name": "Song",
                            "duration": "180",
                            "mbid": RECORDING,
                        }
                    ]
                }
            }
        if host == "accounts.spotify.com":
            assert kwargs["body"] == b"grant_type=client_credentials"
            assert kwargs["content_type"] == "application/x-www-form-urlencoded"
            return {"access_token": "fixture-access"}
        if host == "api.spotify.com":
            assert kwargs["headers"] == {"Authorization": "Bearer fixture-access"}
            album = {"id": ALBUM, "release_date": "2026-11-25", "release_date_precision": "day"}
            if path.endswith("/new-releases"):
                return {"albums": {"items": [album]}}
            assert query["market"] == ["US"]
            if "/artists/" in path:
                return {"items": [album]}
            return {
                "tracks": {
                    "items": [
                        {
                            "id": SONG,
                            "name": "Song",
                            "artists": [{"name": "Artist"}],
                            "duration_ms": 180000,
                        }
                    ]
                }
            }
        if host == "api.chartmetric.com":
            if path.endswith("/token"):
                assert json.loads(kwargs["body"]) == {"refreshtoken": "fixture-refresh"}
                return {"token": "fixture-chart-token"}
            return {
                "obj": {
                    "data": [
                        {
                            "id": 8,
                            "name": "Song",
                            "rank": 1,
                            "artist_names": ["Artist"],
                            "isrc": "USAAA2600001",
                            "added_at": "2026-11-30T00:00:00Z",
                        }
                    ]
                }
            }
        raise AssertionError("unexpected fixture URL")


def credentials() -> ReleaseCredentials:
    return ReleaseCredentials("fixture-lastfm", "fixture-id", "fixture-secret", "fixture-refresh")


def test_all_adapters_merge_independent_evidence_without_downloads() -> None:
    fixture = SourceFixture()
    policy = ReleasePolicy(countries=("us",), source_limit=10)
    result = PopularReleaseSources(fixture, policy, credentials()).scan(TODAY)
    assert all(result.sources[s]["state"] == "ok" for s in RELEASE_SOURCES)
    assert len(result.tracks) == 1
    [track] = result.tracks
    assert {signal.source for signal in track.signals} == set(RELEASE_SOURCES)
    assert track.score == 4 + len(PUBLIC_CHARTS)  # Mirrors still count only once.
    assert policy.reason(track, TODAY) == "eligible"
    assert track.verified_youtube_ids == (YOUTUBE_ID,)
    assert policy.queue_reason(track, TODAY) == "eligible"
    assert "fixture-secret" not in json.dumps(track.document())


def test_unconfigured_private_sources_are_explicitly_skipped() -> None:
    fixture = SourceFixture()
    result = PopularReleaseSources(
        fixture, ReleasePolicy(sources=("lastfm", "spotify", "chartmetric"))
    ).scan(TODAY)
    assert fixture.calls == []
    assert all(
        result.sources[s]["state"] == "missing_credentials"
        for s in ("lastfm", "spotify", "chartmetric")
    )
    assert result.sources["apple"]["state"] == "disabled"


def test_recording_link_excludes_inactive_or_unrelated_urls() -> None:
    relations = [
        streaming_link(f"https://music.youtube.com/watch?v={YOUTUBE_ID}"),
        streaming_link("https://youtu.be/123456789ac", ended=True),
        streaming_link("https://www.youtube.com/watch?v=123456789ad", **{"type-id": "unrelated"}),
        streaming_link("https://www.youtube.com.example.test/watch?v=123456789ae"),
        streaming_link("https://youtube.com/watch?v=123456789af&v=123456789ag"),
    ]
    assert youtube_recording_links({"relations": relations}) == (YOUTUBE_ID,)


def test_musicbrainz_cooldown_during_source_recording_lookup_survives_restart(
    tmp_path: Path,
) -> None:
    class Limited(SourceFixture):
        def json(self, url: str, **kwargs: Any) -> dict[str, Any]:
            if urlsplit(url).path == "/ws/2/recording/" + RECORDING:
                self.calls.append(url)
                raise ReleaseSourceError("rate_limited", retry_after=86400)
            return super().json(url, **kwargs)

    config, report_path = tmp_path / "config.toml", tmp_path / "report.json"
    config.write_text('[popular_releases]\nsources=["apple","musicbrainz"]\ncountries=["us"]\n')
    reader = Limited()
    queue = Mock()
    now = datetime(TODAY.year, TODAY.month, TODAY.day, tzinfo=UTC)

    def watcher() -> PopularReleaseWatcher:
        return PopularReleaseWatcher(
            config,
            report_path,
            queue,
            lambda: None,
            scan=lambda settings, day: PopularReleaseSources(reader, settings.policy).scan(day),
        )

    report = watcher().tick(now=now)
    assert (
        report
        and report["sources"]["musicbrainz"]["retry_at"] == (now + timedelta(days=1)).isoformat()
    )
    assert report["candidates"][0]["decision"] == "source_recording_unverified"
    reader.calls.clear()
    followup = watcher().tick(now=now + timedelta(hours=12))
    assert followup and followup["sources"]["musicbrainz"]["state"] == "cooldown"
    assert reader.calls and not any("musicbrainz.org" in url for url in reader.calls)


@pytest.mark.parametrize(
    ("limited", "code"),
    [
        ("musicbrainz", "rate_limited"),
        ("musicbrainz", "temporarily_unavailable"),
        ("listenbrainz", "rate_limited"),
    ],
)
def test_release_expansion_cooldown_belongs_to_the_failing_provider(
    tmp_path: Path, limited: str, code: str
) -> None:
    detail = "/ws/2/release/" + RELEASE
    failing = detail if limited == "musicbrainz" else "/1/explore/fresh-releases/"
    missing = str(uuid4())

    class Limited(SourceFixture):
        blocked = True

        def json(self, url: str, **kwargs: Any) -> dict[str, Any]:
            path = urlsplit(url).path
            if self.blocked and path == failing:
                self.calls.append(url)
                raise ReleaseSourceError(code, retry_after=86400)
            document = super().json(url, **kwargs)
            if path == detail:
                document["media"][0]["tracks"][0]["recording"].update(id=missing, title="Missed")
            return document

    config, report_path = tmp_path / "config.toml", tmp_path / "report.json"
    config.write_text('[popular_releases]\nsources=["listenbrainz","musicbrainz"]\n')
    reader = Limited()
    queue = Mock()
    now = datetime(TODAY.year, TODAY.month, TODAY.day, tzinfo=UTC)

    def poll(hours: int) -> dict[str, Any]:
        reader.calls.clear()
        report = PopularReleaseWatcher(
            config,
            report_path,
            queue,
            lambda: None,
            scan=lambda settings, day: PopularReleaseSources(reader, settings.policy).scan(day),
        ).tick(now=now + timedelta(hours=hours))
        assert report is not None
        return report

    first = poll(0)
    other = "musicbrainz" if limited == "listenbrainz" else "listenbrainz"
    assert first["sources"][limited]["retry_at"] == (now + timedelta(days=1)).isoformat()
    assert "retry_at" not in first["sources"][other]
    assert [row["recording_mbid"] for row in first["candidates"]] == [RECORDING]
    if limited == "musicbrainz":
        assert [urlsplit(u).path for u in reader.calls if "musicbrainz.org" in u] == [detail]
    reader.blocked = False
    second = poll(12)
    assert second["sources"][limited]["state"] == "cooldown"
    assert reader.calls and all(other + ".org" in url for url in reader.calls)
    assert [row["recording_mbid"] for row in second["candidates"]] == [RECORDING]
    recovered = poll(24)
    assert [row["recording_mbid"] for row in recovered["candidates"]] == [RECORDING, missing]
    # The fixture returns the same release in several overlapping weekly pages.
    assert sum("fresh-releases" in url for url in reader.calls) > 1
    assert sum(urlsplit(url).path == detail for url in reader.calls) == 1
    queue.enqueue.assert_not_called()


def test_spotify_artist_mode_uses_configured_market_without_new_releases() -> None:
    fixture = SourceFixture()
    policy = ReleasePolicy(sources=("spotify",), countries=("us",), spotify_artist_ids=(ARTIST,))
    scan = PopularReleaseSources(fixture, policy, credentials()).scan(TODAY)
    assert len(scan.tracks) == 1
    assert not any("new-releases" in url for url in fixture.calls)
    assert scan.tracks[0].score == 0


def test_source_failure_keeps_other_results_and_no_secrets_in_report() -> None:
    class Failed(SourceFixture):
        def json(self, url: str, **kwargs: Any) -> dict[str, Any]:
            if "api.deezer.com" in url:
                raise ReleaseSourceError("access_denied")
            return super().json(url, **kwargs)

    result = PopularReleaseSources(Failed(), ReleasePolicy(countries=("us",)), credentials()).scan(
        TODAY
    )
    assert result.sources["deezer"]["state"] == "access_denied"
    assert result.sources["lastfm"]["state"] == "ok"
    assert result.tracks
    assert "fixture-lastfm" not in json.dumps(result.sources)


def test_malformed_date_enrichment_does_not_abort_the_scan() -> None:
    class Failed(SourceFixture):
        def json(self, url: str, **kwargs: Any) -> dict[str, Any]:
            if "musicbrainz.org" in url:
                return {"recordings": [{"id": str(uuid4()), "title": None}], "count": 1}
            return super().json(url, **kwargs)

    result = PopularReleaseSources(
        Failed(), ReleasePolicy(sources=("apple", "musicbrainz"), countries=("us",))
    ).scan(TODAY)
    assert len(result.tracks) == 1
    assert result.sources["date_enrichment"]["state"] == "schema_invalid"
    assert ReleasePolicy().reason(result.tracks[0], TODAY) == "first_release_unverified"


def test_musicbrainz_disambiguation_cannot_turn_live_recording_into_studio() -> None:
    sources = PopularReleaseSources(SourceFixture(), ReleasePolicy())
    row = {
        "id": RECORDING,
        "title": "Song",
        "artist-credit": [{"name": "Artist"}],
        "disambiguation": "live at Wembley",
        "first-release-date": "2026-11-25",
        "length": 180000,
    }
    value = sources._mb_recording(row)
    assert "live at Wembley" in value.title


def test_multiple_possible_recordings_do_not_verify_first_release() -> None:
    class Ambiguous(SourceFixture):
        def json(self, url: str, **kwargs: Any) -> dict[str, Any]:
            doc = super().json(url, **kwargs)
            if "recordings" in doc:
                doc["recordings"] += [dict(doc["recordings"][0], id=str(uuid4()))]
                doc["count"] = 2
            return doc

    source = PopularReleaseSources(Ambiguous(), ReleasePolicy())
    track = ReleaseTrack("Artist", "Song", "apple:1", (ReleaseSignal("apple", "apple", rank=1),))
    assert source.verify_recording(track) is None


def test_secret_files_are_bounded_and_secrets_never_have_a_repr(tmp_path: Path) -> None:
    secret = tmp_path / "key"
    secret.write_text("fixture-sensitive\n")
    value = ReleaseCredentials.from_environment(
        {"AUTPLAY_RELEASE_LASTFM_API_KEY_FILE": str(secret)}
    )
    assert value.lastfm_key == "fixture-sensitive"
    assert "fixture-sensitive" not in repr(value)
    with pytest.raises(ValueError):
        ReleaseCredentials.from_environment(
            {
                "AUTPLAY_RELEASE_LASTFM_API_KEY_FILE": str(secret),
                "AUTPLAY_RELEASE_LASTFM_API_KEY": "other",
            }
        )
    secret.write_text("x" * 8193)
    with pytest.raises(ValueError):
        ReleaseCredentials.from_environment({"AUTPLAY_RELEASE_LASTFM_API_KEY_FILE": str(secret)})


def test_broken_optional_secret_file_does_not_disable_public_sources(tmp_path: Path) -> None:
    value = ReleaseCredentials.from_environment(
        {"AUTPLAY_RELEASE_LASTFM_API_KEY_FILE": str(tmp_path / "missing")},
        strict=False,
    )
    scan = PopularReleaseSources(
        SourceFixture(),
        ReleasePolicy(sources=("apple", "lastfm"), countries=("us",)),
        value,
    ).scan(TODAY)
    assert scan.sources["apple"]["state"] == "ok"
    assert scan.sources["lastfm"]["state"] == "credential_configuration_invalid"


@pytest.mark.parametrize(
    ("status", "code"),
    [
        (401, "access_denied"),
        (403, "access_denied"),
        (429, "rate_limited"),
        (503, "temporarily_unavailable"),
        (302, "endpoint_unavailable"),
    ],
)
def test_http_failures_are_sanitized_and_do_not_follow_redirects(status: int, code: str) -> None:
    requests: list[httpx2.Request] = []

    def respond(request: httpx2.Request) -> httpx2.Response:
        requests.append(request)
        return httpx2.Response(
            status, headers={"Retry-After": "120", "Location": "http://127.0.0.1/private"}
        )

    http = PublicReleaseHttp(
        client=httpx2.Client(transport=httpx2.MockTransport(respond)), sleep=lambda _: None
    )
    try:
        with pytest.raises(ReleaseSourceError) as caught:
            http.json("https://ws.audioscrobbler.com/2.0/?api_key=fixture-secret")
        assert str(caught.value) == code
        assert len(requests) == 1
        if status in (429, 503):
            assert caught.value.retry_after == 120
            with pytest.raises(ReleaseSourceError):
                http.json("https://ws.audioscrobbler.com/other")
            assert len(requests) == 1
    finally:
        http.close()


def test_long_artist_scan_can_resume_after_the_provider_deadline() -> None:
    now = 5.0
    requests: list[httpx2.Request] = []

    def respond(request: httpx2.Request) -> httpx2.Response:
        requests.append(request)
        if len(requests) == 1:
            return httpx2.Response(503, headers={"Retry-After": "120"})
        return httpx2.Response(200, json={"ok": True})

    http = PublicReleaseHttp(
        client=httpx2.Client(transport=httpx2.MockTransport(respond)),
        clock=lambda: now,
        sleep=lambda _: None,
    )
    try:
        with pytest.raises(ReleaseSourceError):
            http.json("https://musicbrainz.org/ws/2/artist/")
        now = 124.5
        with pytest.raises(ReleaseSourceError) as caught:
            http.json("https://musicbrainz.org/ws/2/release/")
        assert caught.value.retry_after == 1
        assert len(requests) == 1
        now = 125.0
        assert http.json("https://musicbrainz.org/ws/2/release/") == {"ok": True}
        assert len(requests) == 2
    finally:
        http.close()


def test_lastfm_api_key_does_not_appear_in_request_logs(caplog: pytest.LogCaptureFixture) -> None:
    with caplog.at_level(logging.INFO, logger="httpx2"):
        http = PublicReleaseHttp(
            client=httpx2.Client(
                transport=httpx2.MockTransport(
                    lambda _: httpx2.Response(200, json={"tracks": {"track": []}})
                )
            ),
        )
        try:
            scan = PopularReleaseSources(
                http, ReleasePolicy(sources=("lastfm",)), credentials()
            ).scan(TODAY)
            assert scan.sources["lastfm"]["state"] == "empty"
        finally:
            http.close()
    assert "fixture-lastfm" not in caplog.text


@pytest.mark.parametrize(
    "url",
    [
        "http://musicbrainz.org/ws/2/",
        "https://musicbrainz.org:444/",
        "https://secret@musicbrainz.org/",
        "https://127.0.0.1/",
        "https://musicbrainz.org/#token",
    ],
)
def test_http_rejects_non_provider_destinations_before_io(url: str) -> None:
    def unexpected(_: httpx2.Request) -> httpx2.Response:
        raise AssertionError("unexpected network access")

    http = PublicReleaseHttp(client=httpx2.Client(transport=httpx2.MockTransport(unexpected)))
    try:
        with pytest.raises(ReleaseSourceError, match="url_rejected"):
            http.json(url)
    finally:
        http.close()


def test_http_cache_budget_and_malformed_json_are_bounded() -> None:
    calls: list[str] = []

    def respond(request: httpx2.Request) -> httpx2.Response:
        calls.append(str(request.url))
        return httpx2.Response(200, json={"data": []})

    http = PublicReleaseHttp(
        client=httpx2.Client(transport=httpx2.MockTransport(respond)), max_requests=1
    )
    try:
        assert http.json("https://api.deezer.com/chart") == {"data": []}
        assert http.json("https://api.deezer.com/chart") == {"data": []}
        assert len(calls) == 1
        with pytest.raises(ReleaseSourceError, match="request_budget_exhausted"):
            http.json("https://api.deezer.com/other")
    finally:
        http.close()


@pytest.mark.parametrize(
    ("body", "code"),
    [
        (b"[]", "schema_invalid"),
        (b"invalid", "schema_invalid"),
        (b"x" * (4 * 1024 * 1024 + 1), "response_too_large"),
    ],
    ids=["non-object", "malformed-json", "oversized-response"],
)
def test_invalid_or_oversized_responses_are_rejected(body: bytes, code: str) -> None:
    http = PublicReleaseHttp(
        client=httpx2.Client(
            transport=httpx2.MockTransport(lambda _: httpx2.Response(200, content=body))
        ),
        sleep=lambda _: None,
    )
    try:
        with pytest.raises(ReleaseSourceError, match=code):
            http.json("https://api.deezer.com/chart")
    finally:
        http.close()


def test_retry_after_and_stopping() -> None:
    assert retry_after("120") == 120
    assert retry_after("nonsense") == 60
    assert retry_after("9999999") == 86400
    http = PublicReleaseHttp(stop=lambda: True)
    try:
        with pytest.raises(ReleaseSourceError, match="stopping"):
            http.json("https://api.deezer.com/chart")
    finally:
        http.close()


@pytest.mark.parametrize("source", PUBLIC_CHARTS)
def test_chart_is_metadata_only_and_rejects_untrusted_paths(source: str) -> None:
    requests: list[httpx2.Request] = []

    def respond(request: httpx2.Request) -> httpx2.Response:
        requests.append(request)
        return httpx2.Response(200, text=CHARTS[source] * 2, headers={"content-type": "text/html"})

    http = PublicReleaseHttp(client=httpx2.Client(transport=httpx2.MockTransport(respond)))
    policy = ReleasePolicy(sources=(source,))
    try:
        result = PopularReleaseSources(http, policy).scan(TODAY)
        [song] = result.tracks
        assert song.duration_ms == 180000 and song.artist == "Artist" and song.title == "Song"
        assert not song.recording_mbid and song.first_released_on is None
        assert policy.queue_reason(song, TODAY) == "date_unknown"
        assert "unused" not in json.dumps(song.document())
        with pytest.raises(ReleaseSourceError, match="url_rejected"):
            http.chart(source + "/anything")
        assert len(requests) == 1 and requests[0].url.path == "/"
        assert requests[0].headers["accept"] == "text/html"
    finally:
        http.close()


@pytest.mark.parametrize("content", ["audio/mpeg", "text/html"])
def test_changed_chart_or_media_fails_closed(content: str) -> None:
    def respond(_: httpx2.Request) -> httpx2.Response:
        return httpx2.Response(200, text="<div>no chart</div>", headers={"content-type": content})

    http = PublicReleaseHttp(client=httpx2.Client(transport=httpx2.MockTransport(respond)))
    try:
        result = PopularReleaseSources(http, ReleasePolicy(sources=("morsmusic",))).scan(TODAY)
        assert not result.tracks and result.sources["morsmusic"]["state"] == "schema_invalid"
    finally:
        http.close()
