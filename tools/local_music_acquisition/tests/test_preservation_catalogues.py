import io
import json
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import pytest
from yt_dlp import YoutubeDL
from yt_dlp.networking import Response

from local_music_acquisition.preservation_catalogues import Catalogues
from local_music_acquisition.providers import jamendo


@pytest.fixture(autouse=True)
def isolated(monkeypatch):
    def forbidden(*args, **kwargs):
        pytest.fail("unexpected provider request")

    for key in ("JAMENDO_ID", "SOUNDCLOUD_CLIENT_ID", "PROXY_PROVIDERS", "XRAY_PROXY_URL"):
        monkeypatch.delenv(f"ACQUISITION_{key}", raising=False)
    monkeypatch.setattr(YoutubeDL, "urlopen", forbidden)
    monkeypatch.setattr(YoutubeDL, "extract_info", forbidden)
    monkeypatch.setattr(jamendo, "CurlTransport", forbidden)


def test_jamendo_keeps_release_date_without_requiring_download_rights(monkeypatch):
    class Transport:
        def __init__(self, path, *, timeout_seconds):
            assert path == Path("operator-id")

        def fetch_search_response(self, query, *, limit):
            assert query == "Artist Track" and limit == 10
            track = {
                "id": "456",
                "artist_name": "Artist",
                "name": "Track",
                "releasedate": "2011-06-02",
                "duration": "181",
                "audiodownload_allowed": False,
                "audio": "https://example.invalid/audio",
                "upload_date": "2011-01-01",
            }
            return json.dumps(
                {"headers": {"status": "success", "code": 0}, "results": [track]}
            ).encode()

    monkeypatch.setenv("ACQUISITION_JAMENDO_ID", "operator-id")
    monkeypatch.setattr(jamendo, "CurlTransport", Transport)
    assert Catalogues().search("jamendo", "Artist Track") == [
        {
            "object_id": "456",
            "artist": "Artist",
            "title": "Track",
            "release_date": "2011-06-02",
            "duration_ms": 181000,
        }
    ]


def test_soundcloud_reads_one_search_page_and_keeps_native_date_kinds(monkeypatch, tmp_path):
    path = tmp_path / "public-id"
    path.write_text("a" * 32, encoding="ascii")
    path.chmod(0o600)
    monkeypatch.setenv("ACQUISITION_SOUNDCLOUD_CLIENT_ID", str(path))
    monkeypatch.setenv("ACQUISITION_PROXY_PROVIDERS", "yt_dlp,soundcloud")
    monkeypatch.setenv("ACQUISITION_XRAY_PROXY_URL", "socks5h://127.0.0.1:10050")
    track = {
        "id": 123456789,
        "permalink_url": "https://soundcloud.com/artist/track",
        "title": "Artist - Track",
        "user": {"username": "Uploader", "email": "private@example.invalid"},
        "publisher_metadata": {"artist": "Artist", "isrc": "US-AAA-22-00001"},
        "duration": 174012,
        "created_at": "2022-10-10T01:00:00Z",
        "published_at": "2022-10-11T01:00:00+02:00",
        "release_date": "2022-10-01",
        "upload_date": "2019-01-01",
        "display_date": "2022-09-10",
        "artwork_url": "https://example.invalid/cover",
        "media": {"transcodings": [{"url": "https://example.invalid/audio"}]},
    }
    calls = []

    def fake_open(ydl, request):
        url = urlsplit(request.url)
        assert ydl.params["proxy"] == "socks5h://127.0.0.1:10050"
        assert ydl.params["skip_download"] and ydl.params["extract_flat"]
        assert ydl.params["cachedir"] is False
        assert request.method == "GET"
        assert (url.scheme, url.netloc, url.path) == (
            "https",
            "api-v2.soundcloud.com",
            "/search/tracks",
        )
        query = parse_qs(url.query)
        assert query["client_id"] == ["a" * 32] and query["limit"] == ["10"]
        calls.append(query["q"])
        payload = {
            "collection": [
                track,
                {**track, "sharing": "private"},
                {**track, "title": "https://example.invalid/path"},
                {**track, "kind": "playlist"},
                {**track, "permalink_url": "https://soundcloud.com/artist/track?private=true"},
            ],
            "next_href": "https://example.invalid/other-page",
        }
        return Response(io.BytesIO(json.dumps(payload).encode()), request.url, {})

    monkeypatch.setattr(YoutubeDL, "urlopen", fake_open)
    assert Catalogues().search("soundcloud", "Artist Track") == [
        {
            "object_id": "artist/track",
            "publication_id": "123456789",
            "artist": "Artist",
            "title": "Track",
            "duration_ms": 174012,
            "created_at": track["created_at"],
            "displayed_at": track["display_date"],
            "published_at": track["published_at"],
            "release_date": "2022-10-01",
            "isrc": "USAAA2200001",
        }
    ]
    assert calls == [["Artist Track"]]


@pytest.mark.parametrize("publication", [None, "0", "0123", "123/456", True, 1.5, 10**19])
def test_soundcloud_does_not_infer_publication_or_upload(monkeypatch, publication):
    track = {
        "id": publication,
        "permalink_url": "https://soundcloud.com/artist/slug",
        "title": "Artist - Title",
        "created_at": "2021-01-01T04:30:45.123Z",
        "display_date": "2022-01-01T05:30:45Z",
        "last_modified": "2024-01-01T05:30:45Z",
        "release_date": "2022-02-31",
        "duration": True,
    }
    monkeypatch.setattr(Catalogues, "_soundcloud", lambda self, query: [track])
    assert Catalogues().search("soundcloud", "Artist Title") == [
        {
            "object_id": "artist/slug",
            "artist": "Artist",
            "title": "Title",
            "created_at": track["created_at"],
            "displayed_at": track["display_date"],
        }
    ]


def test_anonymous_soundcloud_reuses_only_the_public_bootstrap_in_memory(monkeypatch):
    seen = []

    def fake_open(ydl, request):
        assert ydl.params["proxy"] == "" and ydl.params["cachedir"] is False
        url = urlsplit(request.url)
        assert request.method == "GET"
        seen.append(url.path)
        if url.path == "/":
            data = b'<script src="https://a-v2.sndcdn.com/assets/test.js"></script>'
        elif url.path == "/assets/test.js":
            data = b'client_id:"' + b"b" * 32 + b'"'
        else:
            assert parse_qs(url.query)["client_id"] == ["b" * 32]
            data = b'{"collection":[]}'
        return Response(io.BytesIO(data), request.url, {})

    monkeypatch.setattr(YoutubeDL, "urlopen", fake_open)
    catalogues = Catalogues()
    assert catalogues.search("soundcloud", "First") == []
    assert catalogues.search("soundcloud", "Second") == []
    assert seen == ["/", "/assets/test.js", "/search/tracks", "/search/tracks"]


@pytest.mark.parametrize("bad_page", [None, "sensitive error", [None], [{}] * 11])
def test_only_a_valid_empty_page_is_a_successful_empty_search(monkeypatch, bad_page):
    monkeypatch.setattr(Catalogues, "_soundcloud", lambda self, query: bad_page)
    with pytest.raises(RuntimeError, match=r"^catalogue_search_failed$"):
        Catalogues().search("soundcloud", "Artist Title")
    monkeypatch.setattr(Catalogues, "_soundcloud", lambda self, query: [])
    assert Catalogues().search("soundcloud", "Artist Title") == []


def test_rejects_bad_config_and_unsupported_sources():
    with pytest.raises(RuntimeError, match=r"^catalogue_search_failed$"):
        Catalogues().search("jamendo", "Artist Title")
    with pytest.raises(ValueError, match=r"^invalid_catalogue_request$"):
        Catalogues().search("other", "Artist Title")
    with pytest.raises(ValueError, match=r"^invalid_catalogue_request$"):
        Catalogues().search("soundcloud", "https://example.invalid/track")
