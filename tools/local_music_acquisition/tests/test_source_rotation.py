"""Use the real queue, including its on-disk manifest, without contacting providers."""

import threading
from pathlib import Path
from uuid import uuid4

import pytest

from local_music_acquisition.models import (
    AcquiredArtifact,
    PlaylistItem,
    ProviderFailure,
    ProviderMiss,
)
from local_music_acquisition.orchestrator import DownloadSession
from local_music_acquisition.playlist import SHARED_HEADER
from local_music_acquisition.providers.base import HTTP_PRIORITY
from local_music_acquisition.queue import enqueue, run_queue
from local_music_acquisition.queue_store import read_json

ALL = ("hitmo", "soundcloud", "jamendo", "yt_dlp", "bandcamp", *HTTP_PRIORITY[1:])


class Fixture:
    requires_rights_confirmation = True
    requires_proxy = False

    def __init__(self, name, log, *, success=False, fail=False):
        self.name = name
        self.log = log
        self.success = success
        self.fail = fail

    def acquire(self, item, output):
        self.log.setdefault(item.title, []).append(self.name)
        if self.fail:
            raise ProviderFailure(self.name, "timeout")
        if self.success:
            return AcquiredArtifact(self.name, "sha256:0123456789ab")
        raise ProviderMiss(self.name, "exact_match_not_found")


@pytest.mark.parametrize("mode", ["ordered", "round-robin"])
def test_playlist_order_and_single_lap_even_with_four_workers(tmp_path: Path, mode: str):
    log = {}
    source = tmp_path / "list"
    source.write_text("invalid\n" + "".join(f"Test - Track {i}\n" for i in range(12)))
    queue = tmp_path / "queue"
    enqueue(source, queue, tmp_path / "output")
    result = run_queue(
        queue,
        providers=tuple(Fixture(name, log) for name in ALL),
        rights_confirmed=frozenset(ALL),
        max_workers=4,
        source_order=mode,
    )
    assert result["not_found"] == 12
    assert result["malformed"] == 1
    for i in range(12):
        start = i % len(ALL) if mode == "round-robin" else 0
        assert log[f"Track {i}"] == [*ALL[start:], *ALL[:start]]
    metrics = read_json(queue / "runtime.json")
    assert metrics["source_order"] == mode
    assert sum(row["first_requests"] for row in metrics["providers"].values()) == 12


def test_separate_one_track_queues_pause_and_replay(tmp_path):
    log = {}
    stop = threading.Event()
    options = dict(
        providers=tuple(Fixture(name, log) for name in HTTP_PRIORITY),
        rights_confirmed=frozenset(HTTP_PRIORITY),
        source_order="round-robin",
        stop=stop,
    )
    for i in range(7):
        queue = tmp_path / str(i)
        source = tmp_path / "list"
        source.write_text(f"{SHARED_HEADER}\n{uuid4()}\tTest\tSong {i}\t\t120000\t\n")
        enqueue(source, queue, tmp_path / "output")
        stop.set()
        assert run_queue(queue, **options)["pending"] == 1
        stop.clear()
        assert run_queue(queue, **options)["not_found"] == 1
        assert run_queue(queue, **options)["not_found"] == 1
        assert log[f"Song {i}"][0] == HTTP_PRIORITY[i % len(HTTP_PRIORITY)]
        assert len(log[f"Song {i}"]) == len(HTTP_PRIORITY)


def test_failure_wraparound_success_and_shared_circuit(tmp_path):
    log = {}
    providers = (
        Fixture("hitmo", log, success=True),
        Fixture("soundcloud", log, success=True),
        Fixture("zvyki", log, fail=True),
        Fixture("lightaudio", log),
    )
    session = DownloadSession(
        providers, frozenset(ALL), source_order="round-robin", failure_threshold=1
    )
    for i in (2, 6):
        result = session.download(PlaylistItem(i, "Test", str(i)), tmp_path, turn=i)
        assert result.status == "downloaded" and result.fallback_used
    assert log == {"2": ["zvyki", "lightaudio", "hitmo"], "6": ["lightaudio", "hitmo"]}
    assert session.metrics()["zvyki"]["deferred"] == 1
    assert session.metrics()["soundcloud"]["requests"] == 0


def test_invalid_cursor_cannot_disable_sources_or_block_work(tmp_path):
    log = {}
    source = tmp_path / "list"
    source.write_text("Test - Track\n")
    queue, output = tmp_path / "queue", tmp_path / "out"
    enqueue(source, queue, output)
    cursor = output / ".source-turn.json"
    cursor.write_text("truncated")
    result = run_queue(
        queue,
        providers=tuple(Fixture(name, log) for name in ALL),
        rights_confirmed=frozenset(ALL),
        source_order="round-robin",
    )
    assert result["not_found"] == 1
    assert log["Track"] == list(ALL)
    assert read_json(cursor)["next"] == 1


def test_mixed_misses_and_transient_errors_are_not_a_permanent_miss(tmp_path):
    log = {}
    session = DownloadSession(
        (Fixture("hitmo", log), Fixture("morsmusic", log, fail=True)),
        frozenset(ALL),
        source_order="round-robin",
    )
    result = session.download(PlaylistItem(1, "Test", "Song"), tmp_path, turn=1)
    assert log["Song"] == ["morsmusic", "hitmo"]
    assert result.status == "failed" and result.error_code == "morsmusic.timeout"
