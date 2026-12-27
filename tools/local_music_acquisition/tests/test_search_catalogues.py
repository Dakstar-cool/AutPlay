"""Provider metadata fixtures. No network, credentials or media."""

import base64
import time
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
def network(monkeypatch) -> Mock:
    request = Mock(side_effect=AssertionError("unexpected network call"))
    monkeypatch.setattr(requests.Session, "request", request)
    return request


def test_hitmo_metadata_excludes_unidentified_versions(monkeypatch):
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


def test_jamendo_and_yandex_metadata(monkeypatch, network):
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


def test_soundcloud_stays_flat_and_skips_previews(monkeypatch, tmp_path):
    from local_music_acquisition.providers import _music_sites_worker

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
    monkeypatch.setattr(_music_sites_worker.plugin_dirs, "value", [])
    client = tmp_path / "sc-client"
    client.write_text("a" * 32, encoding="ascii")
    client.chmod(0o600)
    env = {"ACQUISITION_SOUNDCLOUD_CLIENT_ID": str(client)}
    assert lookup("soundcloud", "Original", env, time.monotonic() + 2) == [ROW]
    ydl.cache.store.assert_called_once_with("soundcloud", "client_id", "a" * 32)
    assert 0 < constructor.call_args.args[0]["socket_timeout"] < 2
    assert constructor.call_args.args[0]["extract_flat"] is True
    ydl.extract_info.assert_called_once_with("scsearch25:Original", download=False)


def test_bandcamp_duration_comes_from_same_track_only(network):
    def page(body, mime):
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
    tmp_path: Path, monkeypatch
):
    root = tmp_path / "search"
    root.mkdir()
    inbox = SearchInbox(tmp_path, ["hitmo", "zvyki", "yt_dlp"], {}, write_json)
    seen = []

    def search(name, *_):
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
