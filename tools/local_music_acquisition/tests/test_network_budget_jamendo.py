"""Jamendo media pacing with in-memory HTTP responses and no provider calls."""

import io
import subprocess
from contextlib import contextmanager
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
import requests
from urllib3 import HTTPResponse

from local_music_acquisition import network_budget
from local_music_acquisition.providers import jamendo
from local_music_acquisition.xray import XrayError

URL = "https://prod-1.storage.jamendo.com/download/track/1/mp32/"
ROUTE = "socks5h://127.0.0.1:10808"
PAYLOAD = b"ID3" + bytes(network_budget.QUANTUM)


@pytest.fixture
def media(tmp_path, monkeypatch):
    key = tmp_path / "test-key"
    key.write_text("test-client")
    monkeypatch.setenv(network_budget.ENV, "fixture")
    monkeypatch.setenv("HTTPS_PROXY", "http://unused.invalid")
    monkeypatch.setattr(jamendo.shutil, "which", lambda _: "curl")
    monkeypatch.setattr(subprocess, "run", lambda *_a, **_kw: pytest.fail("unexpected curl"))
    transport = jamendo.CurlTransport(key, timeout_seconds=5)
    target = tmp_path / "test.part"
    target.touch()
    reply = requests.Response()
    reply.status_code = 200
    reply.headers.update({"Content-Type": "Audio/Mpeg; x=y", "Content-Length": str(len(PAYLOAD))})
    reply.raw = HTTPResponse(body=io.BytesIO(PAYLOAD), preload_content=False)
    send = Mock(return_value=reply)
    monkeypatch.setattr(requests.adapters.HTTPAdapter, "send", send)
    charges = []
    monkeypatch.setattr(network_budget, "charge", charges.append)
    return SimpleNamespace(
        transport=transport, target=target, reply=reply, send=send, charges=charges
    )


@pytest.mark.parametrize("route", [None, ROUTE])
def test_paced_get_charges_only_media_without_credentials(media, route):
    active = []

    @contextmanager
    def lease():
        active.append(True)
        try:
            yield route
        finally:
            active.pop()

    if route:
        media.transport._media_route = SimpleNamespace(lease=lease)

        def verify_lease(*args, **kwargs):
            assert active
            return media.reply

        media.send.side_effect = verify_lease
    receipt = media.transport.download_audio(URL, media.target, max_bytes=len(PAYLOAD))
    assert receipt == jamendo.TransferReceipt("audio/mpeg", len(PAYLOAD))
    assert media.target.read_bytes() == PAYLOAD
    assert media.charges == [network_budget.QUANTUM, 3]
    assert not active and media.reply.raw.closed
    media.send.assert_called_once()
    (request,) = media.send.call_args.args
    assert request.method == "GET" and request.url == URL and request.body is None
    assert set(request.headers) == {"User-Agent", "Accept", "Accept-Encoding"}
    assert request.headers["Accept-Encoding"] == "identity"
    assert media.send.call_args.kwargs == {
        "proxies": {"https": route} if route else {},
        "stream": True,
        "verify": True,
        "timeout": (5, 5),
    }


def test_api_keeps_direct_curl_and_legacy_download_stays_unchanged(media, monkeypatch):
    calls = []

    def run(args, **kwargs):
        calls.append((args, kwargs))
        api = "--data-urlencode" in args
        Path(args[args.index("--output") + 1]).write_bytes(b"{}" if api else PAYLOAD)
        return subprocess.CompletedProcess(
            args, 0, "application/json\n200" if api else "audio/mpeg\n200"
        )

    monkeypatch.setattr(subprocess, "run", run)
    monkeypatch.setattr(media.transport, "_wait_for_request_slot", lambda: None)
    assert media.transport.fetch_track_response("1") == b"{}"
    assert "client_id@-" in calls[0][0] and calls[0][1]["input"] == "test-client"
    assert "--proxy" not in calls[0][0]
    monkeypatch.delenv(network_budget.ENV)
    media.transport.download_audio(URL, media.target, max_bytes=len(PAYLOAD))
    assert calls[1][1]["input"] is None and calls[1][0][-1] == URL
    assert not media.charges and not media.send.called


@pytest.mark.parametrize(
    "url", ["http://prod-1.storage.jamendo.com/download/track/1/", URL + "../../2/mp32/"]
)
def test_invalid_or_retargeted_url_cannot_send(media, url):
    with pytest.raises(jamendo.JamendoToolError, match="download_url_invalid"):
        media.transport.download_audio(url, media.target, max_bytes=len(PAYLOAD))
    assert not media.send.called


def test_invalid_proxy_does_not_fall_back_to_direct(media):
    @contextmanager
    def lease():
        yield "http://unused.invalid"

    media.transport._media_route = SimpleNamespace(lease=lease)
    with pytest.raises(XrayError):
        media.transport.download_audio(URL, media.target, max_bytes=len(PAYLOAD))
    assert not media.send.called


@pytest.mark.parametrize(
    ("status", "headers", "reason"),
    [
        (302, {"Location": URL}, "download_failed"),
        (206, {}, "download_failed"),
        (200, {"Content-Encoding": "gzip"}, "download_failed"),
        (200, {"Content-Length": "-1"}, "download_failed"),
        (200, {"Content-Length": "1048576"}, "response_too_large"),
    ],
)
def test_rejects_response_before_any_bytes(media, status, headers, reason):
    media.reply.status_code = status
    media.reply.headers.update(headers)
    with pytest.raises(jamendo.JamendoToolError, match=reason):
        media.transport.download_audio(URL, media.target, max_bytes=len(PAYLOAD))
    assert media.send.call_count == 1
    assert media.target.stat().st_size == 0 and not media.charges and media.reply.raw.closed


def test_unannounced_overflow_is_charged_but_not_written(media):
    del media.reply.headers["Content-Length"]
    with pytest.raises(jamendo.JamendoToolError, match="response_too_large"):
        media.transport.download_audio(URL, media.target, max_bytes=1024)
    assert media.charges == [network_budget.QUANTUM]
    assert not media.target.stat().st_size


def test_length_mismatch_is_not_success(media):
    media.reply.headers["Content-Length"] = str(len(PAYLOAD) + 10)
    with pytest.raises(jamendo.JamendoToolError, match="download_failed"):
        media.transport.download_audio(URL, media.target, max_bytes=len(PAYLOAD) + 10)


def test_revocation_prevents_opening_the_media_connection(media, monkeypatch, tmp_path):
    track = jamendo.TrackCandidate("1", "Song", "Artist", None, 100, "", "", URL)
    check = Mock(return_value=b'{"headers":{"status":"success","code":0},"results":[]}')
    monkeypatch.setattr(media.transport, "fetch_track_response", check)
    output = tmp_path / "out"
    with pytest.raises(jamendo.JamendoToolError, match="download_permission_revoked"):
        jamendo.download_track(jamendo.RankedTrack(track, 1.0), output, transport=media.transport)
    check.assert_called_once_with("1")
    assert not media.send.called and not media.charges and not list(output.iterdir())


def test_budget_failure_does_not_retry_or_publish_partial_file(media, monkeypatch, tmp_path):
    track = jamendo.TrackCandidate("1", "Song", "Artist", None, 100, "", "", URL)
    monkeypatch.setattr(jamendo, "refresh_track_permission", lambda *a, **kw: track)
    charge = Mock(side_effect=[None, network_budget.BudgetUnavailable()])
    monkeypatch.setattr(network_budget, "charge", charge)
    output = tmp_path / "out"
    with pytest.raises(network_budget.BudgetUnavailable):
        jamendo.download_track(jamendo.RankedTrack(track, 1.0), output, transport=media.transport)
    assert media.reply.raw.closed and media.send.call_count == 1
    assert not list(output.iterdir())


def test_expired_transfer_stops_before_writing(media, monkeypatch):
    monkeypatch.setattr(media.transport, "_wait_for_request_slot", lambda: None)
    clock = Mock(side_effect=[1.0, 7.0])
    monkeypatch.setattr(jamendo, "time", SimpleNamespace(monotonic=clock))
    with pytest.raises(jamendo.JamendoToolError, match="download_failed"):
        media.transport.download_audio(URL, media.target, max_bytes=len(PAYLOAD))
    assert media.charges == [network_budget.QUANTUM] and not media.target.stat().st_size
