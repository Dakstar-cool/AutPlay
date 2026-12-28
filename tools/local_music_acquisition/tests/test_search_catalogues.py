"""Provider metadata fixtures. No network, credentials or media."""

import base64
import threading
import time
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import MagicMock, Mock
from uuid import uuid4

import pytest
import requests

from local_music_acquisition import search_artwork, search_catalogues
from local_music_acquisition.queue_store import read_json, write_json
from local_music_acquisition.search_catalogues import lookup
from local_music_acquisition.search_inbox import SearchInbox
from local_music_acquisition.xray import XrayError

ROW = {"artist": "Fixture", "title": "Original", "duration_ms": 175000}


@pytest.fixture(autouse=True)
def network(monkeypatch: pytest.MonkeyPatch) -> Mock:
    request = Mock(side_effect=AssertionError("unexpected network call"))
    monkeypatch.setattr(requests.Session, "request", request)
    return request


def test_hitmo_metadata_excludes_unidentified_versions(monkeypatch: pytest.MonkeyPatch) -> None:
    rows = [
        dict(artist="Fixture", title="Original", duration_seconds=175, url="private"),
        dict(artist="Fixture", title="Another", duration_seconds=180, version=True),
        dict(artist="Fixture", title="No duration"),
    ]
    search = Mock(return_value=("ok", rows))
    monkeypatch.setattr(
        "local_music_acquisition.providers._hitmo_search.SearchClient.search", search
    )
    assert lookup("hitmo", "Original", {}, time.monotonic() + 4) == [ROW]
    search.assert_called_once()


def test_inbox_reuses_only_https_connections_between_different_queries(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    from local_music_acquisition.providers.base import HTTP_PRIORITY

    visits: list[tuple[requests.Session, object, bool]] = []

    def request(
        session: requests.Session, method: str, url: str, **kwargs: object
    ) -> requests.Response:
        visits.append((session, session.get_adapter(url), bool(session.cookies)))
        session.cookies.set("fixture", "private")
        # A refusal must stop the lookup, including Hitmo's alternate origin.
        response = MagicMock(spec=requests.Response)
        response.__enter__.return_value = response
        response.status_code = 403 if len(visits) % 2 else 429
        return response

    monkeypatch.setattr(requests.Session, "request", request)
    inbox = SearchInbox(tmp_path, [*HTTP_PRIORITY, "soundcloud"], {}, write_json)
    assert set(inbox._https) == set(HTTP_PRIORITY)
    closed = []
    for site, adapter in inbox._https.items():
        close = Mock(wraps=adapter.close)
        monkeypatch.setattr(adapter, "close", close)
        closed.append(close)
        for query in ("Original", "Second"):
            assert inbox._lookup(site, query, time.monotonic() + 4) == []
        assert [pool for _, pool, _ in visits[-2:]] == [adapter, adapter]
        close.assert_not_called()
    assert len(visits) == 2 * len(HTTP_PRIORITY)
    assert len({pool for _, pool, _ in visits}) == len(HTTP_PRIORITY)
    assert len({session for session, _, _ in visits}) == len(visits)
    assert all(not cookies and not session.trust_env for session, _, cookies in visits)
    assert all(session.adapters["https://"] is not pool for session, pool, _ in visits)
    stop = threading.Event()
    stop.set()
    inbox.run(stop)
    for close in closed:
        close.assert_called_once_with()


def test_jamendo_and_yandex_metadata(monkeypatch: pytest.MonkeyPatch, network: Mock) -> None:
    from local_music_acquisition.providers import jamendo, yandex_provider

    monkeypatch.setattr(jamendo, "CurlTransport", Mock())
    track = SimpleNamespace(artist="Fixture", title="Original", duration_seconds=175)
    monkeypatch.setattr(jamendo, "search_tracks", Mock(return_value=[track]))
    env = {"ACQUISITION_JAMENDO_ID": "file", "ACQUISITION_YANDEX_TOKEN": "file"}
    assert lookup("jamendo", "Original", env, time.monotonic() + 5) == [ROW]
    track = SimpleNamespace(
        artists=[SimpleNamespace(name="Fixture")],
        title="Original",
        version="Edit",
        duration_ms=175000,
    )
    client = Mock()
    client.search.return_value.tracks.results = [track]
    monkeypatch.setattr(yandex_provider.YandexProvider, "_client_or_raise", lambda _: client)
    assert lookup("yandex", "Original", env, time.monotonic() + 5) == [
        dict(ROW, title="Original (Edit)")
    ]
    client.search.assert_called_once_with("Original", nocorrect=True, type_="track", page=0)
    network.assert_not_called()


@pytest.fixture
def managed_inbox(tmp_path):
    config = tmp_path / "xray.json"
    write_json(config, {"inbounds": [{"listen": "127.0.0.1", "port": 10808, "protocol": "socks"}]})
    env = {
        "ACQUISITION_MANAGED_SEARCH_PROXY": "1",
        "ACQUISITION_PROXY_PROVIDERS": "yt_dlp,soundcloud,bandcamp,jamendo",
        "ACQUISITION_XRAY_BINARY": str(tmp_path / "unused"),
        "ACQUISITION_XRAY_CONFIG": str(config),
        "ACQUISITION_XRAY_PROXY_URL": "socks5h://127.0.0.1:10808",
        "ACQUISITION_JAMENDO_ID": str(tmp_path / "fixture"),
    }
    inbox = SearchInbox(tmp_path, ["jamendo", "soundcloud", "bandcamp"], env, write_json)
    inbox.root.mkdir()
    return inbox


def test_jamendo_search_survives_managed_proxy_start_failure(managed_inbox, monkeypatch, network):
    from local_music_acquisition.providers import jamendo

    inbox = managed_inbox
    start = Mock(side_effect=XrayError("xray_start_failed"))
    monkeypatch.setattr(inbox.transport, "_start_locked", start)
    transport = Mock()
    monkeypatch.setattr(jamendo, "CurlTransport", transport)
    track = SimpleNamespace(artist="Fixture", title="Original", duration_seconds=175)
    monkeypatch.setattr(jamendo, "search_tracks", Mock(return_value=[track]))
    soundcloud, bandcamp = Mock(), Mock()
    monkeypatch.setattr(search_catalogues, "_soundcloud", soundcloud)
    monkeypatch.setattr(search_catalogues, "_bandcamp", bandcamp)
    query = inbox.root / f"{uuid4()}.query"
    write_json(
        query,
        dict(version=1, sources=inbox.sources, query="Fixture", expires=time.time() + 5),
    )
    with ThreadPoolExecutor(3) as pool:
        inbox.poll(pool)
    assert read_json(query.with_suffix(".reply"))["results"] == {"jamendo": [ROW]}
    transport.assert_called_once()
    assert "media_route" not in transport.call_args.kwargs
    assert start.call_count == 2
    soundcloud.assert_not_called()
    bandcamp.assert_not_called()
    network.assert_not_called()


def test_jamendo_cover_still_requires_its_managed_proxy(managed_inbox, monkeypatch, network):
    inbox = managed_inbox
    ref = search_artwork.register("jamendo", "https://usercontent.jamendo.com/?type=album&id=9")
    assert ref
    cover = inbox.root / f"{uuid4()}.cover"
    write_json(cover, dict(version=1, source="jamendo", ref=ref, expires=time.time() + 5))
    lease = Mock(side_effect=XrayError("xray_start_failed"))
    monkeypatch.setattr(inbox.transport, "lease", lease)
    inbox._cover(cover)
    lease.assert_called_once()
    assert read_json(cover.with_suffix(".thumb"))["data"] == ""
    network.assert_not_called()

    proxy = inbox.env["ACQUISITION_XRAY_PROXY_URL"]
    lease.side_effect = None
    lease.return_value = nullcontext(proxy)
    session = MagicMock()
    client = session.return_value.__enter__.return_value
    client.proxies = {}
    response = client.get.return_value.__enter__.return_value
    response.status_code = 200
    response.headers = {"Content-Type": "image/png"}
    image = b"\x89PNG\r\n\x1a\nfixture"
    response.iter_content.return_value = [image]
    monkeypatch.setattr(search_artwork.requests, "Session", session)
    inbox._cover(cover)
    assert lease.call_count == 2
    assert base64.b64decode(read_json(cover.with_suffix(".thumb"))["data"]) == image
    assert client.trust_env is False and client.proxies == {"https": proxy}
    client.get.assert_called_once()
    assert not client.get.call_args.kwargs["allow_redirects"]


def test_soundcloud_stays_flat_and_skips_previews(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    from yt_dlp.globals import plugin_dirs

    ydl = MagicMock()
    ydl.extract_info.return_value = {
        "entries": [
            {"title": "Fixture - Original", "duration": 175},
            {"title": "Fixture - Preview", "duration": 12, "soundcloud_preview": True},
        ]
    }
    constructor = MagicMock()
    constructor.return_value.__enter__.return_value = ydl
    monkeypatch.setattr("yt_dlp.YoutubeDL", constructor)
    monkeypatch.setattr(plugin_dirs, "value", [])
    client = tmp_path / "sc-client"
    client.write_text("a" * 32, encoding="ascii")
    client.chmod(0o600)
    env = {"ACQUISITION_SOUNDCLOUD_CLIENT_ID": str(client)}
    assert lookup("soundcloud", "Original", env, time.monotonic() + 2) == [ROW]
    ydl.cache.store.assert_called_once_with("soundcloud", "client_id", "a" * 32)
    assert 0 < constructor.call_args.args[0]["socket_timeout"] < 2
    assert constructor.call_args.args[0]["extract_flat"] is True
    ydl.extract_info.assert_called_once_with("scsearch25:Original", download=False)


def test_sc_search_reuses_only_valid_bootstrap_until_rotation(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    from local_music_acquisition.search_catalogues import SoundCloudSearchClient

    client = SoundCloudSearchClient()
    path = tmp_path / "sc-client"
    path.write_text("a" * 32, encoding="ascii")
    path.chmod(0o600)
    env = {"ACQUISITION_SOUNDCLOUD_CLIENT_ID": str(path)}
    ydl = MagicMock()
    ydl.extract_info.return_value = {"entries": [{"title": "Fixture - Original", "duration": 175}]}
    ydl.cache.load.side_effect = ["b" * 32, "invalid", "d" * 32]
    constructor = MagicMock()
    constructor.return_value.__enter__.return_value = ydl
    monkeypatch.setattr("yt_dlp.YoutubeDL", constructor)
    for query, seed in (("First", "a"), ("Second", "b"), ("Third", "c")):
        if seed == "c":
            assert client.current("a" * 32) == "b" * 32
            assert path.read_text() == "a" * 32
            path.write_text("c" * 32, encoding="ascii")
        assert lookup("soundcloud", query, env, time.monotonic() + 5, client) == [ROW]
        ydl.cache.store.assert_called_with("soundcloud", "client_id", seed * 32)
    assert SoundCloudSearchClient().current("c" * 32) == "c" * 32
    now = time.monotonic()
    monkeypatch.setattr(time, "monotonic", lambda: now + 1801)
    assert client.current("c" * 32) == "c" * 32


def test_sc_bootstrap_is_anonymous_bounded_and_does_not_search(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    from local_music_acquisition.providers import _music_sites_worker as worker
    from local_music_acquisition.search_catalogues import warm_soundcloud
    from local_music_acquisition.xray import XrayError

    url = "https://a-v2.sndcdn.com/assets/fixture.js"
    pages = Mock(side_effect=[f'<script src="{url}"></script>', 'client_id:"' + "b" * 32 + '"'])
    monkeypatch.setattr("yt_dlp.extractor.soundcloud.SoundcloudSearchIE._download_webpage", pages)
    extract = Mock(side_effect=AssertionError("unexpected catalogue request"))
    monkeypatch.setattr("yt_dlp.YoutubeDL.extract_info", extract)
    monkeypatch.setattr("yt_dlp.YoutubeDL.urlopen", extract)
    proxy = "socks5h://127.0.0.1:10808"
    path = tmp_path / "sc-client"
    path.write_text("a" * 32, encoding="ascii")
    path.chmod(0o600)
    assert warm_soundcloud(proxy, str(path), time.monotonic() - 1) is None
    with pytest.raises(XrayError):
        warm_soundcloud("http://invalid", str(path), time.monotonic() + 5)
    pages.assert_not_called()
    client = warm_soundcloud(proxy, str(path), time.monotonic() + 5)
    assert client and client.current("a" * 32) == "b" * 32
    assert client.current("c" * 32) == "c" * 32
    assert path.read_text() == "a" * 32
    assert [call.args[0] for call in pages.call_args_list] == ["https://soundcloud.com/", url]
    extract.assert_not_called()
    ie = worker._SoundCloudBootstrapIE(time.monotonic() + 5)
    with pytest.raises(ValueError):
        ie._download_webpage("https://example.test/other.js")
    ie.remaining = 0
    with pytest.raises(TimeoutError):
        ie._download_webpage(url)


def test_sc_warmup_needs_grant_and_route_and_cannot_replace_live_lookup(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    from local_music_acquisition.search_catalogues import SoundCloudSearchClient

    stop = threading.Event()
    bootstrap = Mock()
    monkeypatch.setattr("local_music_acquisition.search_inbox.warm_soundcloud", bootstrap)
    proxy = "socks5h://127.0.0.1:10808"
    env = {"ACQUISITION_XRAY_PROXY_URL": proxy, "ACQUISITION_PROXY_PROVIDERS": "soundcloud"}
    SearchInbox(tmp_path, ["hitmo"], env, write_json)._warm_soundcloud(stop)
    SearchInbox(tmp_path, ["soundcloud"], {}, write_json)._warm_soundcloud(stop)
    bootstrap.assert_not_called()
    box = SearchInbox(tmp_path, ["soundcloud"], env, write_json)
    bootstrap.side_effect = TimeoutError
    box._warm_soundcloud(stop)
    assert box.soundcloud.current(None) is None
    bootstrap.side_effect = None
    warm = SoundCloudSearchClient()
    warm.remember("b" * 32)
    bootstrap.return_value = warm
    box._warm_soundcloud(stop)
    assert bootstrap.call_args.args[0] == proxy
    assert box.soundcloud.current(None) == "b" * 32
    assert not box.busy and not box.pages
    monkeypatch.setattr("local_music_acquisition.search_inbox.lookup", Mock(return_value=[ROW]))
    box._lookup("soundcloud", "Fixture", time.monotonic() + 5)
    box.soundcloud.remember("c" * 32)
    bootstrap.return_value = SoundCloudSearchClient()
    box._warm_soundcloud(stop)
    assert box.soundcloud.current(None) == "c" * 32


def test_only_ephemeral_inbox_replies_skip_sync(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    from local_music_acquisition.admin_agent import AcquisitionAgent

    sync, directory = Mock(), Mock()
    monkeypatch.setattr("local_music_acquisition.admin_agent.os.fsync", sync)
    monkeypatch.setattr("local_music_acquisition.admin_agent.sync_directory", directory)
    root = tmp_path / "search"
    root.mkdir()
    for path in (root / "a.reply", root / "b.thumb"):
        AcquisitionAgent._write_control_json(path, {"complete": False})
        AcquisitionAgent._write_control_json(path, {"complete": True})
        assert read_json(path) == {"complete": True}
    sync.assert_not_called()
    directory.assert_not_called()
    for path in (tmp_path / "a.reply", root / "agent.json", tmp_path / "receipt.json"):
        AcquisitionAgent._write_control_json(path, {})
    assert sync.call_count == directory.call_count == 3


def test_bandcamp_stops_after_matching_duration_art_and_album(network: Mock) -> None:
    from local_music_acquisition.search_catalogues import _track_page

    url = "https://fixture.bandcamp.com/track/original"
    image = "https://f4.bcbits.com/img/a00001234_5.jpg"

    def chunks() -> Iterator[bytes]:
        yield b"""<script data-tralbum='{"current":{"id":74},"art_id":1234,
            "trackinfo":[{"track_id":74,"duration":2}]}'></script>"""
        yield b"""<script data-tralbum='{"current":{"id":75},"art_id":1234,
            "trackinfo":[{"track_id":75,"duration":175}]}'></script>"""
        yield b"""<div data-embed='{"album_title":"Wrong","art_id":1235}'></div>"""
        yield f'<meta property="og:image" content="{image}">'.encode()
        yield b"""<div data-embed='{"album_title":"Caf\xc3"""
        yield b"""\xa9","art_id":1234}'></div><div class="track-list">"""
        raise AssertionError("unnecessary HTML tail")

    response = MagicMock()
    network.side_effect = [response]
    page = response.__enter__.return_value
    page.status_code = 200
    page.headers = {"Content-Type": "text/html"}
    page.iter_content.return_value = chunks()
    result = _track_page("75", url, None, time.monotonic() + 2)
    assert result and result.seconds == 175
    assert result.artwork(None).url == image and result.artwork(None).album == "Café"
    response.__exit__.assert_called_once()


def test_bandcamp_flushes_a_short_last_chunk(network: Mock) -> None:
    from local_music_acquisition.search_catalogues import _track_page

    url = "https://fixture.bandcamp.com/track/original"
    response = MagicMock()
    network.side_effect = [response]
    page = response.__enter__.return_value
    page.status_code = 200
    page.headers = {"Content-Type": "text/html"}
    page.iter_content.return_value = [
        b"""<script data-tralbum='{"trackinfo":[{"track_id":75,"duration":175}]}'""",
        b"></script>",
    ]
    result = _track_page("75", url, None, time.monotonic() + 2)
    assert result and result.seconds == 175 and result.artwork(None).url is None


def test_bandcamp_incomplete_page_keeps_deadline_and_size_limits(network: Mock) -> None:
    from local_music_acquisition.search_catalogues import _track_page

    url = "https://fixture.bandcamp.com/track/original"
    assert _track_page("75", url, None, time.monotonic() - 1) is None
    network.assert_not_called()
    response = MagicMock()
    network.side_effect = [response]
    page = response.__enter__.return_value
    page.status_code = 200
    page.headers = {"Content-Type": "text/html"}
    page.iter_content.return_value = [b"a" * (16 * 1024)] * 65
    assert _track_page("75", url, None, time.monotonic() + 2) is None


def test_bandcamp_related_queries_reuse_only_checked_track_fields(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    from local_music_acquisition import search_catalogues as catalog
    from local_music_acquisition.providers import _music_sites_worker as worker

    now = Mock(return_value=100.0)
    monkeypatch.setattr(catalog, "time", SimpleNamespace(monotonic=now))
    row = dict(
        id="75",
        artist="Fixture",
        track="Original",
        webpage_url="https://fixture.bandcamp.com/track/original",
        search_image="https://f4.bcbits.com/img/a00002345_3.jpg",
    )
    autocomplete = Mock(return_value=[row])
    monkeypatch.setattr(worker, "_bandcamp_search", autocomplete)
    page = catalog._TrackPage("75")
    page.feed("""<meta property="og:image" content="https://f4.bcbits.com/img/a00001234_5.jpg">
        <script data-embed='{"album_title":"Release","art_id":1234}'
        data-tralbum='{"current":{"id":75},"art_id":1234,
        "trackinfo":[{"track_id":75,"duration":175}]}'></script>""")
    fetch = Mock(return_value=page)
    monkeypatch.setattr(catalog, "_track_page", fetch)
    inbox = SearchInbox(tmp_path, ["bandcamp"], {}, write_json)
    first = inbox._lookup("bandcamp", "Fixture", 105)
    assert first[0]["cover_album"] == "Release"
    row["track"] = "New spelling"
    now.return_value = 399.0
    assert inbox._lookup("bandcamp", "Fixture Original", 404) == [
        dict(first[0], title="New spelling")
    ]
    assert autocomplete.call_count == 2 and fetch.call_count == 1
    now.return_value = 400.0
    assert inbox._lookup("bandcamp", "Original", 405)
    assert fetch.call_count == 2
    row["search_image"] = "https://f4.bcbits.com/img/a00002346_3.jpg"
    assert inbox._lookup("bandcamp", "New", 405)
    row["webpage_url"] = "https://fixture.bandcamp.com/track/renamed"
    assert inbox._lookup("bandcamp", "Renamed", 405)
    assert fetch.call_count == 4
    other = SearchInbox(tmp_path, ["bandcamp"], {}, write_json)
    assert other._lookup("bandcamp", "New", 405)
    assert fetch.call_count == 5


def test_bandcamp_misses_are_retried_and_fallback_uses_fresh_image(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from local_music_acquisition import search_catalogues as catalog
    from local_music_acquisition.providers import _music_sites_worker as worker
    from local_music_acquisition.search_artwork import register

    image = "https://f4.bcbits.com/img/a00002345_3.jpg"
    row = dict(
        id="75",
        artist="Fixture",
        track="Original",
        search_image=image,
        webpage_url="https://fixture.bandcamp.com/track/original",
    )
    monkeypatch.setattr(worker, "_bandcamp_search", Mock(return_value=[row]))
    page = catalog._TrackPage("75")
    page.feed("""<script data-tralbum='{"trackinfo":[{"track_id":75,"duration":175}]}'></script>""")
    invalid = catalog._TrackPage("75")
    invalid.seconds = True
    fetch = Mock(side_effect=[TimeoutError, None, invalid, page])
    monkeypatch.setattr(catalog, "_track_page", fetch)
    cache = catalog.BandcampDetails()
    for i in range(5):
        hits = lookup("bandcamp", str(i), {}, time.monotonic() + 5, bandcamp=cache)
        if i < 3:
            assert hits == []
        else:
            assert hits == [dict(ROW, cover_ref=register("bandcamp", image))]
    assert fetch.call_count == 4


def test_bandcamp_duration_comes_from_same_track_only(network: Mock) -> None:
    def page(body: str, mime: str) -> requests.Response:
        response = requests.Response()
        response.status_code = 200
        response.headers["Content-Type"] = mime
        response._content = body.encode()
        response._content_consumed = True
        return response

    network.side_effect = [
        page(
            '{"auto":{"results":[{"type":"t","id":75,"name":"Original","band_name":"Fixture",'
            '"item_url_path":"https://fixture.bandcamp.com/track/original"}]}}',
            "application/json",
        ),
        page(
            """<script data-tralbum='{"trackinfo":[{"track_id":74,"duration":2},
              {"track_id":75,"duration":175}]}'></script>""",
            "text/html",
        ),
    ]
    assert lookup("bandcamp", "Original", {}, time.monotonic() + 5) == [ROW]
    assert network.call_count == 2
    assert network.call_args.args[1] == "https://fixture.bandcamp.com/track/original"


def test_inbox_rechecks_permissions_ignores_expired_and_does_not_wait_for_slow_source(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    root = tmp_path / "search"
    root.mkdir()
    inbox = SearchInbox(tmp_path, ["hitmo", "zvyki", "yt_dlp"], {}, write_json)
    seen = []

    def search(name: str, *_: object) -> list[dict[str, object]]:
        seen.append(name)
        if name == "zvyki":
            time.sleep(0.6)
        return [ROW]

    monkeypatch.setattr("local_music_acquisition.search_inbox.lookup", search)
    query = root / f"{uuid4()}.query"
    doc = dict(version=1, sources=["hitmo", "zvyki", "yt_dlp", "bandcamp"], query="Fixture")
    with ThreadPoolExecutor(2) as pool:
        write_json(query, dict(doc, expires=time.time() - 1))
        inbox.poll(pool)
        assert not seen and not query.exists()
        write_json(query, dict(doc, expires=time.time() + 0.55))
        inbox.poll(pool)
        assert read_json(query.with_suffix(".reply"))["results"] == {"hitmo": [ROW]}
    assert sorted(seen) == ["hitmo", "zvyki"]
