from __future__ import annotations

import subprocess
import threading
from concurrent.futures import ThreadPoolExecutor
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

import pytest

from local_music_acquisition.models import AcquiredArtifact, PlaylistItem
from local_music_acquisition.orchestrator import DownloadSession, PlaylistDownloadError
from local_music_acquisition.providers import _hitmo_search as search
from local_music_acquisition.providers import _hitmo_transfer as transfer
from local_music_acquisition.providers import hitmo
from local_music_acquisition.providers.hitmo_provider import HitmoProvider

PRIMARY, SECONDARY = hitmo._MODERN_SITES


def row(p, sec=12, kbps=320, title="Song"):
    return dict(
        position=p,
        artist="Band",
        title=title,
        duration_seconds=sec,
        bitrate_kbps=kbps,
        download_available=True,
    )


def attachment(p, host="dw1.hitmos.fm", track_id=None):
    return search.Download(f"https://{host}/audio{p}.mp3", None, track_id or p)


@pytest.fixture(autouse=True)
def offline(monkeypatch, tmp_path):
    monkeypatch.setattr(hitmo, "_MODERN_SITES", (PRIMARY,))
    monkeypatch.setattr(hitmo, "_retry_site_at", {})
    monkeypatch.setenv("AUTPLAY_HITMO_EVIDENCE_ROOT", str(tmp_path / "logs"))
    monkeypatch.setattr(search.requests.Session, "send", lambda *a, **kw: pytest.fail("network"))
    monkeypatch.setattr(hitmo, "_async_playwright", lambda: pytest.fail("browser"))


def setup_search(monkeypatch, rows, attachments=None):
    def get(client, *args):
        client.downloads = attachments or {r["position"]: attachment(r["position"]) for r in rows}
        return "ok", rows

    monkeypatch.setattr(search.SearchClient, "search", get)


def run(tmp_path):
    return hitmo.download_hitmo_tracks(
        artist="Band",
        title="Song",
        expected_seconds=12,
        download_dir=tmp_path / "songs",
        download=True,
        rights_confirmed=True,
    )["results"][0]


def test_real_mp3_rejected_then_second_published(monkeypatch, tmp_path):
    setup_search(
        monkeypatch, [row(1, 13), row(2, 12, 128), row(3), row(4, title="Song (Remix)"), row(5, 15)]
    )
    visited = []

    def fetch(_session, _origin, target, path, *args):
        visited.append(target.track_id)
        artist = "Wrong" if target.track_id == 3 else "Band"
        subprocess.run(
            [
                "ffmpeg",
                "-v",
                "error",
                "-nostdin",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=240:duration=12",
                "-metadata",
                "title=Song",
                "-metadata",
                f"artist={artist}",
                str(path),
            ],
            check=True,
        )

    monkeypatch.setattr(transfer, "fetch", fetch)
    result = run(tmp_path)
    assert result["status"] == "downloaded" and result["tag_conflicts"] == 1
    assert result["position"] == 1 and visited == [3, 1]
    assert [f.name for f in (tmp_path / "songs").iterdir()] == ["Band - Song.mp3"]
    log = next((tmp_path / "logs").rglob("final_script_log.txt")).read_text()
    assert "tag_rejected=3" in log and "audio3.mp3" not in log and "audio3.mp3" not in str(result)


def test_same_attachment_aliases_and_id_are_skipped_across_queries(monkeypatch, tmp_path):
    monkeypatch.setattr(hitmo, "_MODERN_SITES", (PRIMARY, SECONDARY))
    calls = []

    def get(client, site, *args):
        if site == PRIMARY:
            client.downloads = {
                1: attachment(1),
                2: attachment(1, "dw2.hitmos.fm", 2),
                3: attachment(3, track_id=1),
            }
            return "ok", [row(i) for i in range(1, 5)]
        client.downloads = {1: attachment(1, "d1.hitmo.net")}
        return "ok", [row(1)]

    def save(client, site, target, match, directory, *args):
        calls.append(site)
        if site == PRIMARY:
            raise transfer.TransferError("recording_tags_conflict")
        path = directory / "accepted.mp3"
        path.write_bytes(b"ok")
        return path

    monkeypatch.setattr(search.SearchClient, "search", get)
    monkeypatch.setattr(hitmo, "_save_http", save)
    assert run(tmp_path)["status"] == "downloaded"
    assert calls == [PRIMARY, SECONDARY]


def test_five_total_conflicts_use_reserve_once_and_reset_per_row(monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(i) for i in range(1, 10)])
    save = Mock(side_effect=transfer.TransferError("recording_tags_conflict"))
    monkeypatch.setattr(hitmo, "_save_http", save)
    reserve = Mock(max_parallelism=1, cached_miss=None)
    reserve.name = "soundcloud"
    reserve.acquire.return_value = AcquiredArtifact("soundcloud", "sha256:0123456789ab")
    session = DownloadSession((HitmoProvider(), reserve), frozenset(["hitmo", "soundcloud"]))
    for n in (1, 2):
        result = session.download(PlaylistItem(n, "Band", "Song"), tmp_path)
        assert result.fallback_used and result.provider == "soundcloud"
        assert reserve.acquire.call_count == n and save.call_count == n * 5
        assert session.metrics()["hitmo"]["misses"] == n


def test_exhausted_returns_conflict_and_does_not_widen_duration_band(monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(1), row(2, 16), row(3, title="Song (Live)")])
    save = Mock(side_effect=transfer.TransferError("recording_tags_conflict"))
    monkeypatch.setattr(hitmo, "_save_http", save)
    result = run(tmp_path)
    assert result["status"] == "recording_tags_conflict"
    save.assert_called_once()


def test_measured_duration_miss_can_try_next_file(monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(1, 12), row(2, 13), row(3, 17)])
    saved = tmp_path / "accepted.mp3"
    saved.write_bytes(b"ok")
    save = Mock(side_effect=[transfer.TransferError("reference_duration_mismatch"), saved])
    monkeypatch.setattr(hitmo, "_save_http", save)
    result = run(tmp_path)
    assert result["status"] == "downloaded" and result["position"] == 2
    assert save.call_count == 2 and "tag_conflicts" not in result


def test_measured_duration_miss_still_bounded(monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(i) for i in range(1, 8)])
    save = Mock(side_effect=transfer.TransferError("reference_duration_mismatch"))
    monkeypatch.setattr(hitmo, "_save_http", save)
    assert run(tmp_path)["status"] == "reference_duration_mismatch"
    assert save.call_count == 5


@pytest.mark.parametrize(
    "reason",
    [
        "repeated_recording",
        "download_access_restricted",
        "downloaded_content_invalid",
        "download_size_invalid",
    ],
)
def test_other_failures_do_not_start_enumeration(reason, monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(1), row(2)])
    save = Mock(side_effect=transfer.TransferError(reason))
    monkeypatch.setattr(hitmo, "_save_http", save)
    assert run(tmp_path)["status"] == reason
    save.assert_called_once()


def test_later_access_error_is_never_hidden_as_a_miss(monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(1), row(2), row(3)])
    save = Mock(
        side_effect=[
            transfer.TransferError("recording_tags_conflict"),
            transfer.TransferError("download_access_restricted"),
        ]
    )
    monkeypatch.setattr(hitmo, "_save_http", save)
    assert run(tmp_path)["status"] == "download_access_restricted"
    assert save.call_count == 2


@pytest.mark.parametrize("broken", [b"invalid mp3", b"ID3" + bytes(500)])
def test_corrupt_file_then_valid_mp3_no_repeated_id_or_wrong_edition(broken, monkeypatch, tmp_path):
    rows = [row(1), row(2), row(3, 18), row(4, title="Song (Live)"), row(5)]
    targets = {i: attachment(i) for i in range(1, 6)}
    targets[2] = attachment(2, track_id=1)
    setup_search(monkeypatch, rows, targets)
    visited = []

    def fetch(_session, _origin, target, path, *args):
        visited.append(target.track_id)
        if target.track_id == 1:
            path.write_bytes(broken)
            return
        subprocess.run(
            ["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=duration=12", str(path)],
            check=True,
        )

    monkeypatch.setattr(transfer, "fetch", fetch)
    result = run(tmp_path)
    assert result["status"] == "downloaded" and result["corrupt_files"] == 1
    assert visited == [1, 5]
    assert [f.name for f in (tmp_path / "songs").iterdir()] == ["Band - Song.mp3"]


def test_decode_error_shares_budget_with_tags_and_preserves_failure(monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(i) for i in range(1, 9)])
    monkeypatch.setattr(transfer, "fetch", lambda s, o, t, p, *_: p.write_bytes(b"ID3" + bytes(90)))
    monkeypatch.setattr(hitmo, "_audio_duration", lambda *a, **k: 12)

    def reject(*args, **kwargs):
        if probe.call_count % 2:
            raise ValueError("recording_probe_failed") from subprocess.CalledProcessError(
                1, "ffmpeg"
            )
        raise hitmo._RecordingMismatch("recording_tags_conflict")

    probe = Mock(side_effect=reject)
    monkeypatch.setattr(hitmo, "_check_recording", probe)
    result = run(tmp_path)
    assert result["status"] == "downloaded_content_invalid"
    assert result["corrupt_files"] == 3 and result["tag_conflicts"] == 2
    assert probe.call_count == 5 and not list((tmp_path / "songs").iterdir())


@pytest.mark.parametrize("cause", [FileNotFoundError(), subprocess.TimeoutExpired("ffmpeg", 60)])
def test_decoder_unavailable_does_not_try_next_attachment(cause, monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(1), row(2)])
    fetch = Mock(side_effect=lambda s, o, t, p, *_: p.write_bytes(b"ID3" + bytes(90)))
    monkeypatch.setattr(transfer, "fetch", fetch)
    monkeypatch.setattr(hitmo, "_audio_duration", lambda *a, **k: 12)

    def fail(*args, **kwargs):
        raise ValueError("recording_probe_failed") from cause

    monkeypatch.setattr(hitmo, "_check_recording", fail)
    result = run(tmp_path)
    assert result["status"] == "downloaded_content_invalid"
    assert "corrupt_files" not in result and fetch.call_count == 1


def test_concurrent_http_tracks_isolate_attachments_and_reuse_sessions(monkeypatch, tmp_path):
    gate = threading.Barrier(2, timeout=5)
    provider = HitmoProvider()
    session = DownloadSession((provider,), frozenset({"hitmo"}), provider_concurrency={"hitmo": 2})

    def get(client, site, query, *_):
        title = query.split()[0]
        client.downloads = {1: attachment(int(title))}
        gate.wait()
        return "ok", [row(1, title=title)]

    def save(client, site, target, match, directory, *args):
        assert target.track_id == int(match["title"])
        path = directory / "song.mp3"
        path.write_bytes(b"checked")
        return path

    def worker(n):
        client = provider._search_client
        for i in [n, n + 2]:
            outcome = session.download(PlaylistItem(i, "Band", str(i)), tmp_path / str(i))
            assert outcome.status == "downloaded"
            assert provider._search_client is client
        return client.session

    monkeypatch.setattr(search.SearchClient, "search", get)
    monkeypatch.setattr(hitmo, "_save_http", save)
    with ThreadPoolExecutor(2) as pool:
        first, second = pool.map(worker, [1, 2])
    assert first is not second
    browser = HitmoProvider(cdp_endpoint="http://127.0.0.1:9222")
    with pytest.raises(PlaylistDownloadError, match="provider_concurrency_invalid"):
        DownloadSession((browser,), frozenset({"hitmo"}), provider_concurrency={"hitmo": 2})


@pytest.mark.parametrize(
    "reason", ["results_timeout", "download_timeout", "download_failed", "download_event_timeout"]
)
def test_transient_timeout_backoff_one_probe_and_reset(monkeypatch, reason):
    now = [0]
    monkeypatch.setattr(hitmo, "_time", SimpleNamespace(monotonic=lambda: now[0]))
    monkeypatch.setattr(hitmo, "_site_delay", {})
    origin = PRIMARY.origin
    assert hitmo._reserve_site(origin) is False
    hitmo._finish_site(origin, False, reason)
    hitmo._finish_site(origin, False, "downloaded")
    for delay in [15, 30, 60, 120, 240, 480, 600, 600]:
        now[0] += delay - 1
        assert hitmo._reserve_site(origin) is None
        now[0] += 1
        assert hitmo._reserve_site(origin) is True
        assert hitmo._reserve_site(origin) is None
        assert hitmo._reserve_site(SECONDARY.origin) is False
        hitmo._finish_site(origin, True, reason)
    now[0] += 600
    assert hitmo._reserve_site(origin) is True
    hitmo._finish_site(origin, True, "downloaded")
    assert hitmo._reserve_site(origin) is False
    hitmo._finish_site(origin, False, reason)
    assert hitmo._retry_site_at[origin] == now[0] + 15


def test_unsupported_markup_keeps_full_cooldown(monkeypatch):
    monkeypatch.setattr(hitmo, "_time", SimpleNamespace(monotonic=lambda: 10))
    monkeypatch.setattr(hitmo, "_site_delay", {})
    hitmo._finish_site(PRIMARY.origin, False, "result_structure_unsupported")
    assert hitmo._retry_site_at[PRIMARY.origin] == 610


def test_acoustic_rejection_tries_the_next_ranked_track(monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(1), row(2, kbps=256)])
    tried = []

    def save(client, site, target, match, directory, *args):
        tried.append(target.track_id)
        if target.track_id == 1:
            raise transfer.TransferError("acoustic_conflict")
        path = directory / "studio.mp3"
        path.write_bytes(b"ok")
        return path

    monkeypatch.setattr(hitmo, "_save_http", save)
    assert run(tmp_path)["status"] == "downloaded"
    assert tried == [1, 2]


def test_browser_rechecks_second_row_before_new_click(monkeypatch, tmp_path):
    import asyncio

    setup_search(monkeypatch, [row(1), row(2)])
    state = hitmo._RunState(tmp_path, capture_screenshots=False)
    state.client = search.SearchClient()
    state.open_page = AsyncMock()
    monkeypatch.setattr(hitmo, "_open_search", AsyncMock(return_value=None))
    extract = AsyncMock(side_effect=[[row(1), row(2)], [row(1), row(2, title="Song (Cover)")]])
    monkeypatch.setattr(hitmo, "_extract_candidates", extract)
    complete = AsyncMock(return_value={"status": "recording_tags_conflict"})
    monkeypatch.setattr(hitmo, "_complete_match", complete)
    result = asyncio.run(
        hitmo._process_one(
            page=None,
            state=state,
            query_ref="safe",
            queue_position=1,
            artist="Band",
            title="Song",
            download_dir=tmp_path,
            result_limit=20,
            timeout_ms=1000,
            max_bytes=1024,
            should_download=True,
            reuse_current_page=False,
            site=PRIMARY,
        )
    )
    assert result["status"] == "search_result_changed"
    assert complete.await_count == 1 and extract.await_count == 2


def test_search_entire_page_then_skip_artist_conflict(monkeypatch, tmp_path):
    rows = [row(i, sec=150) for i in range(1, 63)]
    rows[2] = row(3, kbps=128)
    rows[22] = row(23)
    rows[61] = row(62, kbps=256)

    def get(client, site, query, limit, timeout):
        assert limit is None
        client.downloads = {r["position"]: attachment(r["position"]) for r in rows}
        return "ok", rows[:limit]

    monkeypatch.setattr(search.SearchClient, "search", get)
    calls = []

    def save(client, site, target, match, directory, *args):
        calls.append(target.track_id)
        if target.track_id == 23:
            raise transfer.TransferError("acoustic_conflict")
        path = directory / "good.mp3"
        path.write_bytes(b"ok")
        return path

    monkeypatch.setattr(hitmo, "_save_http", save)
    assert run(tmp_path)["position"] == 62
    assert calls == [23, 62]


@pytest.mark.parametrize("second_exact", [True, False])
def test_nearby_only_after_both_origins(monkeypatch, tmp_path, second_exact):
    from local_music_acquisition.acoustic_gate import EXCHANGE, HitmoCheck, current_check

    monkeypatch.setattr(hitmo, "_MODERN_SITES", (PRIMARY, SECONDARY))
    monkeypatch.setenv(EXCHANGE, str(tmp_path))

    def get(client, site, *args):
        pos = 1 if site == PRIMARY else 2
        client.downloads = {pos: attachment(pos)}
        return "ok", [row(pos, 12 if second_exact and pos == 2 else 15)]

    monkeypatch.setattr(search.SearchClient, "search", get)
    seen = []

    def save(client, site, target, match, directory, *args):
        seen.append((target.track_id, match.get("verify_duration")))
        path = directory / "good.mp3"
        path.write_bytes(b"ok")
        return path

    monkeypatch.setattr(hitmo, "_save_http", save)
    token = current_check.set(HitmoCheck(allow_alternate=True))
    try:
        assert run(tmp_path)["status"] == "downloaded"
    finally:
        current_check.reset(token)
    assert seen == ([(2, None)] if second_exact else [(1, True)])


def test_missing_control_does_not_mask_later_verified_attachment(monkeypatch, tmp_path):
    setup_search(monkeypatch, [row(1), row(52, kbps=256)], {52: attachment(52)})
    saved = tmp_path / "test.mp3"
    saved.write_bytes(b"ok")
    monkeypatch.setattr(hitmo, "_save_http", Mock(return_value=saved))
    assert run(tmp_path)["position"] == 52


def test_lyrics_fragment_requires_exact_stream_end_and_preserves_every_frame(tmp_path):
    header = b"ID3\x03" + bytes(6)
    audio = (
        b"\xff\xfb\xe0\x04"
        + bytes(32)
        + b"Info"
        + (3).to_bytes(4, "big")
        + (2).to_bytes(4, "big")
        + (152).to_bytes(4, "big")
        + bytes(100)
    )
    fragment = b"LYRICSBEGININD0"
    tag = b"TAG" + bytes(125)
    path = tmp_path / "song.mp3"
    for data in (
        header + audio[:-1] + fragment + tag,
        header + audio + b"unknown trailer" + tag,
        header + audio + fragment + bytes(128),
        header + audio.replace(b"Info", b"data") + fragment + tag,
    ):
        path.write_bytes(data)
        assert not transfer.remove_incomplete_lyrics_header(path, len(data), header)
        assert path.read_bytes() == data
    path.write_bytes(header + audio + fragment + tag)
    assert transfer.remove_incomplete_lyrics_header(path, path.stat().st_size, header)
    assert path.read_bytes() == header + audio + tag
    assert not transfer.remove_incomplete_lyrics_header(path, path.stat().st_size, header)


def test_full_page_does_not_truncate_attachment_metadata_at_200_rows():
    import json

    items = [
        dict(
            id=i,
            artist="Band",
            title="Song" if i == 217 else "Other",
            duration=12,
            download=f"https://dw1.hitmos.fm/audio{i}.mp3",
        )
        for i in range(1, 218)
    ]
    cards = "".join(
        '<div class="track-item"><a class="track-item__artist">Band</a>'
        f'<a class="track-item__title">{item["title"]}</a>'
        '<span class="track-item__duration">00:12</span>'
        '<button class="download-button">Download</button></div>'
        for item in items
    )
    meta = json.dumps([1, json.dumps({"list": items}, separators=(",", ":"))])
    html = (
        f'<section class="track-list"><h2>Tracks</h2>{cards}</section>'
        f"<script>self.__next_f.push({meta})</script>"
    ).encode()
    targets = {}
    status, rows = search.parse(html, PRIMARY, None, targets)
    assert status == "ok" and len(rows) == 217
    assert search.ranked(rows, "Band", "Song", 12) == [rows[-1]]
    assert targets[217].track_id == 217
    assert len(search.parse(html, PRIMARY, 20)[1]) == 20
