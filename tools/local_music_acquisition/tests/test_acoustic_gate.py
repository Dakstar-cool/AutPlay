from __future__ import annotations

import errno
import hashlib
import json
from unittest.mock import Mock

import pytest

from local_music_acquisition import acoustic_gate as gate
from local_music_acquisition.providers import _music_sites_worker as worker
from local_music_acquisition.recording import RecordingMismatch


@pytest.mark.parametrize("reply", ["matched", "review", "artist_conflict", "backing_track", "bad"])
def test_private_gate(monkeypatch, tmp_path, reply):
    monkeypatch.setenv(gate.EXCHANGE, str(tmp_path))
    song = tmp_path / "test.mp3"
    song.write_bytes(b"test")

    def answer(_):
        path = next(tmp_path.glob("candidate-*/request.json"))
        job = json.loads(path.read_bytes())
        assert job["sha256"] == hashlib.sha256(b"test").hexdigest()
        assert (path.parent / "audio").read_bytes() == song.read_bytes()
        (path.parent / "decision.json").write_text(
            json.dumps({"sha256": "wrong" if reply == "bad" else job["sha256"], "decision": reply})
        )

    monkeypatch.setattr(gate.time, "sleep", answer)
    if reply in {"matched", "review"}:
        gate.check_candidate(song, "Band", "Song", 100, "hitmo")
    elif reply == "bad":
        with pytest.raises(RuntimeError, match="acoustic_response_invalid"):
            gate.check_candidate(song, "Band", "Song", 100, "hitmo")
    else:
        with pytest.raises(RecordingMismatch, match="acoustic_conflict"):
            gate.check_candidate(song, "Band", "Song", 100, "hitmo")
    assert list(tmp_path.iterdir()) == [song]


def test_retry_different_soundcloud_candidate(monkeypatch):
    attempt = Mock(
        side_effect=[worker._Rejected("17", "acoustic_conflict"), {"status": "downloaded"}]
    )
    monkeypatch.setattr(worker, "_attempt", attempt)
    assert worker._download_track({})["status"] == "downloaded"
    assert attempt.call_args.args[-1] == frozenset({"17"})
    attempt.side_effect = [worker._Rejected(str(i), "acoustic_conflict") for i in range(3)]
    with pytest.raises(worker._SourceError, match="acoustic_conflict"):
        worker._download_track({})
    assert attempt.call_count == 5
    attempt.side_effect = [worker._Rejected("17", "acoustic_conflict")]
    with pytest.raises(worker._SourceError, match="acoustic_conflict"):
        worker._download_track({"source_url": "fixed"})
    assert attempt.call_count == 6


@pytest.mark.parametrize("streamed", [True, False])
def test_link_and_cross_mount_copy(tmp_path, monkeypatch, streamed):
    song = tmp_path / "test.mp3"
    audio = b"payload" * 200_000
    song.write_bytes(audio)
    digest = hashlib.sha256(audio).hexdigest()
    known = digest if streamed else None
    link = tmp_path / "link"
    # Windows AppContainer can deny hard links even within the same volume.
    try:
        gate.os.link(song, link)
    except OSError as exc:
        assert exc.errno in (errno.ENOTSUP, errno.EPERM, errno.EACCES, errno.ENOSYS)
        supported = False
    else:
        link.unlink()
        supported = True
    assert gate._stage(song, link, known) == digest
    assert song.samefile(link) == supported
    assert link.read_bytes() == audio
    link.unlink()
    monkeypatch.setattr(gate.os, "link", Mock(side_effect=OSError(errno.EXDEV, "cross-device")))
    assert gate._stage(song, link, known) == digest
    assert not song.samefile(link)
    assert link.read_bytes() == audio
    with pytest.raises(FileExistsError):
        gate._stage(song, link, known)


def test_fail_closed_on_unexpected_link_error(tmp_path, monkeypatch):
    monkeypatch.setattr(gate.os, "link", Mock(side_effect=OSError(errno.EIO, "I/O")))
    with pytest.raises(OSError, match="I/O"):
        gate._stage(tmp_path / "x", tmp_path / "y", None)


def test_alternate_requires_proof_for_same_bytes_and_original_timing(monkeypatch, tmp_path):
    from local_music_acquisition import queue

    monkeypatch.delenv(gate.EXCHANGE, raising=False)
    with pytest.raises(RecordingMismatch, match="reference_duration_mismatch"):
        gate.check_candidate(
            tmp_path / "x", "Artist", "Song", 178.1, "hitmo", duration_reference=181
        )
    proof = dict(
        sha256="0" * 64,
        expected=181,
        length_ms=180000,
        score=0.998,
        mbid="21b6345e-cadb-4dcb-9019-28128545a933",
        isrc="SEUM71100961",
    )
    receipt = dict(
        provider="hitmo", sha256=proof["sha256"], duration_seconds=178.1, duration_evidence=proof
    )
    queue._check_cached_duration(receipt, 181)
    for edit in (
        {"sha256": "1" * 64},
        {"provider": "soundcloud"},
        {"duration_evidence": None},
        {"duration_seconds": 177.9},
        {"duration_evidence": proof | {"score": 0.97}},
    ):
        with pytest.raises(queue.PlaylistDownloadError, match="reference_duration_mismatch"):
            queue._check_cached_duration(receipt | edit, 181)
    with pytest.raises(queue.PlaylistDownloadError, match="reference_duration_mismatch"):
        queue._check_cached_duration(receipt, 182)


def test_receipt_decode_reuse_is_bound_to_all_bytes(tmp_path, monkeypatch):
    from local_music_acquisition import queue_store

    path = tmp_path / "test.mp3"
    path.write_bytes(b"first")
    digest = queue_store.file_digest(path)
    probe = Mock(return_value=Mock(returncode=1))
    monkeypatch.setattr(queue_store, "audio_duration", lambda *a, **kw: 180.0)
    monkeypatch.setattr(queue_store.subprocess, "run", probe)
    result = queue_store.audio_receipt(tmp_path, max_bytes=100, decoded_digest=digest)
    assert result["sha256"] == digest
    probe.assert_not_called()
    for stamp in (None, digest):
        path.write_bytes(b"other")
        with pytest.raises(queue_store.PlaylistDownloadError, match="queue_audio_invalid"):
            queue_store.audio_receipt(tmp_path, max_bytes=100, decoded_digest=stamp)
    assert probe.call_count == 2
