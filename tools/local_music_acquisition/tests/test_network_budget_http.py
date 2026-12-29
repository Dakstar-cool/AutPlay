"""Only in-memory HTTP fixtures. The budget should observe media reads, not searches."""

from __future__ import annotations

import time
from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest
import requests

from local_music_acquisition import network_budget, queue
from local_music_acquisition.network_budget import ENV, BudgetUnavailable
from local_music_acquisition.providers import _hitmo_search as search
from local_music_acquisition.providers import _hitmo_transfer as hitmo
from local_music_acquisition.providers import _soundcloud_hls as hls
from local_music_acquisition.providers import _transfer_deadline as pacing
from local_music_acquisition.providers import direct_http as direct
from local_music_acquisition.providers import hitmo as hitmo_cli
from local_music_acquisition.providers import yandex_provider as yandex
from local_music_acquisition.queue_store import read_json

PAYLOAD = (b"ID3" + bytes(11), b"", b"trailer")
URL = f"https://{hls.PLAYBACK_HOST}/audio/playlist.m3u8"
PLAYLIST = b'#EXTM3U\n#EXT-X-MAP:URI="init.mp4"\n#EXTINF:12,\none.m4s\n#EXT-X-ENDLIST\n'


@pytest.fixture(autouse=True)
def no_network(monkeypatch):
    def reject(*args, **kwargs):
        pytest.fail("unexpected HTTP transfer")

    monkeypatch.setattr(requests.Session, "send", reject)
    monkeypatch.setenv(ENV, "mock-budget-no-storage")


def response(*chunks, mime="audio/mpeg"):
    reply = MagicMock(status_code=200)
    reply.__enter__.return_value = reply
    reply.headers = {
        "Content-Type": mime,
        "Content-Disposition": "attachment",
        "Content-Length": str(sum(map(len, chunks))),
    }
    reply.iter_content.return_value = iter(chunks)
    return reply


def transfer(module, path, monkeypatch):
    reply = response(*PAYLOAD)
    client = MagicMock()
    client.get.return_value = reply
    client.request.return_value = reply
    if module is hitmo:
        hitmo.fetch(
            client,
            "https://rus.hitmos.fm",
            search.Download("https://dw2.hitmos.fm/example123==.mp3", None),
            path,
            1024,
            5,
        )
    elif module is direct:
        provider = direct.DirectHttpProvider("morsmusic", rights_confirmed=True)
        provider._transfer(client, "https://test.invalid/audio", path, module.time.monotonic() + 5)
    elif module is yandex:
        monkeypatch.setattr(requests, "get", lambda *args, **kwargs: reply)
        yandex._download_track_bounded(
            client,
            SimpleNamespace(urls=["https://test.invalid/audio"], decryption_key=None),
            path,
            max_bytes=1024,
            deadline=module.time.monotonic() + 5,
            activity_timeout_seconds=5,
        )


@pytest.mark.parametrize("module", [hitmo, direct, yandex])
def test_each_received_audio_block_is_charged_once(module, tmp_path, monkeypatch):
    charged = []
    monkeypatch.setattr(network_budget, "charge", charged.append)
    target = tmp_path / "test.part"
    transfer(module, target, monkeypatch)
    assert charged == [14, 7]
    assert target.read_bytes() == b"".join(PAYLOAD)


@pytest.mark.parametrize("module", [hitmo, direct, yandex])
def test_budget_unavailable_propagates_before_block_write(module, tmp_path, monkeypatch):
    def fail(_count):
        raise BudgetUnavailable("unavailable")

    monkeypatch.setattr(network_budget, "charge", fail)
    target = tmp_path / "test.part"
    with pytest.raises(BudgetUnavailable):
        transfer(module, target, monkeypatch)
    assert target.read_bytes() == b""


def test_search_html_is_outside_audio_budget(monkeypatch):
    monkeypatch.setattr(network_budget, "charge", lambda _: pytest.fail("charged metadata"))
    client = MagicMock()
    client.request.return_value = response(b"<html/>", mime="text/html")
    provider = direct.DirectHttpProvider("morsmusic", rights_confirmed=True)
    assert provider._page(client, "https://test.invalid", time.monotonic() + 5) == "<html/>"


@pytest.mark.parametrize("browser", ["cdp", "edge", "firefox"])
def test_paced_hitmo_never_delegates_media_to_browser(browser, monkeypatch, tmp_path):
    monkeypatch.setenv(ENV, str(tmp_path))
    monkeypatch.setattr(hitmo_cli, "_run", lambda **kwargs: pytest.fail("browser launched"))
    with pytest.raises(BudgetUnavailable):
        hitmo_cli.download_hitmo_tracks(
            title="Title",
            artist="Artist",
            browser=browser,
            download=True,
            rights_confirmed=True,
            download_dir=tmp_path,
        )


def mock_hls(monkeypatch):
    def get(self, url, **kwargs):
        if url == URL:
            return response(PLAYLIST)
        if url.endswith("/init.mp4"):
            return response(b"init")
        assert url.endswith("/one.m4s")
        return response(b"one", b"second")

    monkeypatch.setattr(requests.Session, "get", get)
    remux = MagicMock()
    monkeypatch.setattr(hls.subprocess, "run", remux)
    return remux


def test_hls_charges_manifest_init_and_segments_without_charging_remux(tmp_path, monkeypatch):
    remux = mock_hls(monkeypatch)
    charged = []
    monkeypatch.setattr(network_budget, "charge", charged.append)
    hls.download(URL, tmp_path, 12, 1024, None)
    assert charged[0] == len(PLAYLIST)
    assert sorted(charged[1:]) == [3, 4, 6]
    assert (tmp_path / "stream.part").read_bytes() == b"initonesecond"
    remux.assert_called_once()


@pytest.mark.parametrize("fail_at", [len(PLAYLIST), 4, 3])
def test_hls_budget_unavailable_stops_before_remux(fail_at, tmp_path, monkeypatch):
    def charge(count):
        if count == fail_at:
            raise BudgetUnavailable("unavailable")

    remux = mock_hls(monkeypatch)
    monkeypatch.setattr(network_budget, "charge", charge)
    with pytest.raises(BudgetUnavailable):
        hls.download(URL, tmp_path, 12, 1024, None)
    remux.assert_not_called()


@pytest.mark.parametrize("module", [hitmo, direct, yandex])
def test_slow_budget_waits_are_bounded_across_blocks(module, monkeypatch, tmp_path):
    elapsed = 0.0

    def wait(_size):
        nonlocal elapsed
        elapsed += 61

    # Each wait exceeds the normal 5 s deadline. The first is compensated, the
    # second crosses the 120 s total allowance and must abort before writing.
    monkeypatch.setattr(network_budget, "charge", wait)
    monkeypatch.setattr(pacing, "perf_counter", lambda: elapsed)
    monkeypatch.setattr(module, "time", SimpleNamespace(monotonic=lambda: elapsed))
    target = tmp_path / "paced.part"
    with pytest.raises(pacing.PacingLimitExceeded):
        transfer(module, target, monkeypatch)
    assert target.read_bytes() == PAYLOAD[0]


def test_excessive_pacing_requires_review_without_repeating_transfer(tmp_path, monkeypatch):
    elapsed = 0.0
    reads = []

    def wait(size):
        nonlocal elapsed
        reads.append(size)
        elapsed += 61

    class Paced:
        name = "fixture"
        requires_rights_confirmation = False

        def acquire(self, item, output):
            transfer(hitmo, output / "paced.part", monkeypatch)
            pytest.fail("over-budget download completed")

    class Fallback(Paced):
        name = "other"

        def acquire(self, item, output):
            pytest.fail("pacing triggered another transfer")

    monkeypatch.setattr(network_budget, "charge", wait)
    monkeypatch.setattr(pacing, "perf_counter", lambda: elapsed)
    playlist = tmp_path / "list.txt"
    playlist.write_text("Artist - Track\n", encoding="utf-8")
    root = tmp_path / "queue"
    queue.enqueue(playlist, root, tmp_path / "out")
    providers = (Paced(), Fallback())
    summary = queue.run_queue(root, providers=providers)
    assert summary["needs_review"] == 1
    assert summary["state"] == "finished"
    assert summary["next_retry_unix"] is None
    metrics = read_json(root / "runtime.json")["providers"]
    assert metrics["fixture"]["failures"] == metrics["fixture"]["deferred"] == 0
    assert not metrics["fixture"]["circuit_open"]
    assert metrics["other"]["requests"] == 0
    record = read_json(next((root / "jobs").glob("*.json")))
    assert record["error_code"] == "network_budget_wait_exceeded"
    assert record["attempts"] == 1
    assert not list((tmp_path / "out").rglob("receipt.json"))
    assert queue.run_queue(root, providers=providers)["needs_review"] == 1
    assert reads == [14, 7]


def test_yandex_validation_receives_only_time_spent_pacing(tmp_path, monkeypatch):
    clock = iter([1.0, 7.0, 9.0, 11.0])
    monkeypatch.setattr(pacing, "perf_counter", lambda: next(clock))
    monkeypatch.setattr(network_budget, "charge", lambda _: None)
    monkeypatch.setattr(yandex, "time", SimpleNamespace(monotonic=lambda: 0.0))
    monkeypatch.setattr(requests, "get", lambda *args, **kwargs: response(*PAYLOAD))
    deadline = yandex._download_track_bounded(
        MagicMock(),
        SimpleNamespace(urls=["https://test.invalid/audio"]),
        tmp_path / "track.part",
        max_bytes=1024,
        deadline=10.0,
        activity_timeout_seconds=5,
    )
    assert deadline == 18.0
