from __future__ import annotations

import hashlib
import http.server
import io
import json
import subprocess
import threading
from unittest.mock import MagicMock

import pytest
import requests
from mutagen.easyid3 import EasyID3

from local_music_acquisition.models import PlaylistItem
from local_music_acquisition.providers import _hitmo_search as search
from local_music_acquisition.providers import _hitmo_transfer as transfer
from local_music_acquisition.providers import hitmo
from local_music_acquisition.providers.hitmo_provider import HitmoProvider
from local_music_acquisition.recording import RecordingMismatch

PRIMARY, SECONDARY = hitmo._MODERN_SITES
URL = "https://dw2.hitmos.fm/example123==.mp3"


def page(*, button='class="download-button"', **extra):
    item = {
        "id": 13,
        "title": "Song",
        "artist": "Artist",
        "duration": 12,
        "download": URL,
        "play": "https://pl2.hitmos.fm/other.mp3",
        **extra,
    }
    data = json.dumps([1, json.dumps({"list": [item]}, separators=(",", ":"))])
    return (
        '<section class="track-list"><h2>Tracks</h2><div class="track-item">'
        '<a class="track-item__artist">Artist</a><a class="track-item__title">Song</a>'
        '<span class="track-item__duration">00:12</span>'
        f"<button {button}>Download</button></div></section>"
        f"<script>self.__next_f.push({data})</script>"
    ).encode()


@pytest.fixture(autouse=True)
def isolated(monkeypatch, tmp_path):
    monkeypatch.setattr(hitmo, "_async_playwright", lambda: pytest.fail("browser opened"))
    monkeypatch.setattr(hitmo, "_retry_site_at", {})
    monkeypatch.setattr(hitmo, "_MODERN_SITES", (PRIMARY,))
    monkeypatch.setenv("AUTPLAY_HITMO_EVIDENCE_ROOT", str(tmp_path / "logs"))
    monkeypatch.setattr(
        requests.Session, "send", lambda *a, **kw: pytest.fail("unexpected network")
    )


@pytest.mark.parametrize(
    "extra",
    [
        {"artist": "Other"},
        {"title": "Song (Remix)"},
        {"duration": 11},
        {"version": "Live"},
        {"download": None},
        {"download": "https://pl2.hitmos.fm/example.mp3"},
        {"download": "https://d1.hitmo.net/example.mp3"},
        {"download": URL + "?token=private"},
        {"download": URL.replace("https:", "http:")},
        {"download": URL.replace(".fm/", ".fm.evil.test/")},
        {"download": URL.replace(".fm/", ".fm@127.0.0.1/")},
        {"download": URL.replace(".fm/", ".fm/../")},
        {"button": 'disabled class="download-button"'},
        {"button": 'aria-disabled="true" class="download-button"'},
        {"button": 'hidden class="download-button"'},
        {"button": 'class="other"'},
    ],
)
def test_requires_matching_download_control_and_link(extra):
    downloads = {1: search.Download(URL, None)}
    status, rows = search.parse(page(**extra), PRIMARY, 20, downloads)
    assert status == "ok" and len(rows) == 1
    assert not downloads
    assert ".mp3" not in json.dumps(rows)


def test_only_verified_primary_attachment_hosts_are_accepted():
    assert search.allowed_download(PRIMARY.origin, URL.replace("dw2.", "dw1."))
    assert not search.allowed_download(PRIMARY.origin, URL.replace("dw2.", "dw3."))
    assert search.allowed_download(PRIMARY.origin, URL.replace("example", "ex/a+mp/le"))
    assert not search.allowed_download(PRIMARY.origin, URL.replace("example", "ex/%2e%2e/le"))
    assert not search.allowed_download(PRIMARY.origin, URL.replace("example", "ex/../le"))


def test_secondary_binds_attachment_only_to_its_own_host():
    html = page(download="https://d1.hitmo.net/track_1.mp3", size=5022)
    for old, new in (
        (b"track-item__title", b"__adv_name"),
        (b"track-item__artist", b"__adv_artist"),
        (b"track-item__duration", b"__adv_duration"),
        (b"track-item", b"__adv_list_track"),
        (b"download-button", b"__adv_download"),
    ):
        html = html.replace(old, new)
    downloads = {}
    search.parse(html, SECONDARY, 20, downloads)
    assert downloads[1].size == 5022
    assert ".mp3" not in repr(downloads)


@pytest.mark.parametrize(
    ("http", "updates", "expected"),
    [
        (403, {}, "download_access_restricted"),
        (429, {}, "download_access_restricted"),
        (206, {}, "download_failed"),
        (200, {"Content-Type": "text/html"}, "downloaded_content_invalid"),
        (200, {"Content-Disposition": "inline"}, "downloaded_content_invalid"),
        (200, {"Content-Encoding": "gzip"}, "downloaded_content_invalid"),
        (200, {"Content-Length": "50"}, "download_size_invalid"),
        (200, {"Content-Length": "1"}, "download_size_invalid"),
        (200, {"Content-Length": "999999"}, "download_size_invalid"),
        (200, {"Content-Length": "x"}, "download_size_invalid"),
        (200, {}, "downloaded_content_invalid"),
    ],
)
def test_invalid_responses_never_publish(monkeypatch, tmp_path, http, updates, expected):
    def get(self, url, **kwargs):
        assert kwargs["allow_redirects"] is False
        response = MagicMock()
        response.__enter__.return_value = response
        response.status_code = 200
        response.headers = {"Content-Type": "text/html"}
        response.iter_content.return_value = [page()]
        if url == URL:
            response.status_code = http
            response.headers = {
                "Content-Type": "audio/mpeg",
                "Content-Disposition": "attachment",
                "Content-Length": "7",
                **updates,
            }
            response.iter_content.return_value = [b"not mp3"]
        return response

    monkeypatch.setattr(requests.Session, "get", get)
    output = tmp_path / "out"
    result = hitmo.download_hitmo_tracks(
        artist="Artist",
        title="Song",
        download=True,
        rights_confirmed=True,
        download_dir=output,
        max_bytes=1024,
    )
    assert result["results"][0]["status"] == expected
    assert list(output.iterdir()) == []


def test_rejects_redirect_without_following_or_reading():
    response = MagicMock(status_code=302)
    with pytest.raises(transfer.TransferError, match="download_redirect_rejected"):
        transfer._reject_redirect(response)
    response.close.assert_called_once()
    response.iter_content.assert_not_called()


def test_default_does_not_start_browser_on_unrecognized_html(monkeypatch):
    monkeypatch.setattr(
        search.SearchClient, "search", lambda *_: ("result_structure_unsupported", [])
    )
    assert hitmo.download_hitmo_tracks()["results"][0]["status"] == "result_structure_unsupported"
    with pytest.raises(RuntimeError, match="rights_confirmation_required"):
        hitmo.download_hitmo_tracks(download=True)


def test_authorized_http_download_local_round_trip(monkeypatch, tmp_path):
    # Generate our own audio. Only this test adapter maps the two fixed HTTPS origins to loopback.
    source = tmp_path / "tone.mp3"
    subprocess.run(
        [
            "ffmpeg",
            "-nostdin",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=12",
            "-codec:a",
            "libmp3lame",
            str(source),
        ],
        check=True,
        timeout=30,
    )
    audio = source.read_bytes()
    calls = []

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            calls.append(self.path)
            assert not self.headers.get("Cookie")
            search_page = self.path == "/search"
            body = page(size=len(audio)) if search_page else audio
            self.send_response(200)
            self.send_header("Content-Type", "text/html" if search_page else "audio/mpeg")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Set-Cookie", "unused=1")
            if not search_page:
                self.send_header("Content-Disposition", 'attachment; filename="../evil.mp3"')
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        original_send = requests.adapters.HTTPAdapter.send

        class Local(requests.adapters.HTTPAdapter):
            def send(self, request, **kwargs):
                path = {PRIMARY.search_url("Song Artist"): "/search", URL: "/attachment"}[
                    request.url
                ]
                request.url = f"http://127.0.0.1:{server.server_port}{path}"
                return original_send(self, request, **kwargs)

        try:
            provider = HitmoProvider()
            client = provider._search_client
            client.session.mount("https://", Local())
            monkeypatch.setattr(requests.Session, "send", _SEND)
            output = tmp_path / "out"
            output.mkdir()
            existing = output / "Artist - Song.mp3"
            existing.write_bytes(b"old")
            result = provider.acquire(
                PlaylistItem(1, "Artist", "Song", expected_duration_seconds=12), output
            )
            assert result.artifact_ref == "sha256:" + hashlib.sha256(audio).hexdigest()[:12]
            assert existing.read_bytes() == b"old"
            assert (output / "Artist - Song (1).mp3").read_bytes() == audio
            assert calls == ["/search", "/attachment"]
            assert not client.session.cookies
            assert len(list(output.iterdir())) == 2
            assert URL not in str(result)
            for log in (tmp_path / "logs").rglob("*.txt"):
                assert URL not in log.read_text(encoding="utf-8")
        finally:
            server.shutdown()
            thread.join(5)


_SEND = requests.Session.send


@pytest.mark.parametrize("case", ["wrong", "right", "oversize", "truncated", "malformed"])
def test_streaming_tag_veto_never_replaces_full_file_check(tmp_path, case):
    dest = tmp_path / "track"
    tags = EasyID3()
    tags["title"] = "Song"
    tags["artist"] = "Artist" if case == "right" else "Other"
    buf = io.BytesIO()
    tags.save(buf)
    head = buf.getvalue()
    if case == "oversize":
        head = head[:6] + bytes([0, 5, 0, 0]) + head[10:]
    elif case == "truncated":
        head = head[:30]
    elif case == "malformed":
        head = head[:6] + bytes([128]) + head[7:]
    tail = b"remaining bytes"
    body = head + tail
    session = MagicMock()
    response = session.get.return_value.__enter__.return_value
    response.status_code = 200
    response.headers = {
        "Content-Type": "audio/mpeg",
        "Content-Disposition": "attachment",
        "Content-Length": str(len(body)),
    }

    def chunks(limit):
        assert limit <= 65536
        yield head
        assert case != "wrong", "read past conflicting ID3"
        yield tail

    response.iter_content.side_effect = chunks
    args = (
        session,
        PRIMARY.origin,
        search.Download(URL, len(body)),
        dest,
        len(body),
        10,
        ("Artist", "Song"),
    )
    if case == "wrong":
        with pytest.raises(RecordingMismatch, match="recording_tags_conflict"):
            transfer.fetch(*args)
        assert not dest.read_bytes()
    else:
        assert transfer.fetch(*args) == hashlib.sha256(body).hexdigest()
        assert dest.read_bytes() == body
    session.get.assert_called_once()
    assert session.cookies.clear.call_count == 2


def test_equal_sizes_are_deferred_only_within_the_same_tier():
    sizes = [123, 123, 200, None, None, 123, 210, 310]
    rows = [dict(position=i, bitrate_kbps=320 if i < 7 else 256) for i in range(len(sizes))]
    rows[6]["verify_duration"] = True
    files = {i: search.Download(URL, size) for i, size in enumerate(sizes)}
    assert [r["position"] for r in hitmo._distinct_sizes(rows, files)] == [0, 2, 3, 4, 1, 5, 6, 7]
