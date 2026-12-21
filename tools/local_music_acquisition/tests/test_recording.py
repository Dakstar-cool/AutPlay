from __future__ import annotations

import hashlib
import random
import struct
import wave
from unittest.mock import Mock

import pytest

from local_music_acquisition import cli, queue, recording
from local_music_acquisition.models import AcquiredArtifact, PlaylistItem
from local_music_acquisition.orchestrator import DownloadSession, PlaylistDownloadError
from local_music_acquisition.providers import _hitmo_search as search
from local_music_acquisition.providers import _music_sites_worker as site
from local_music_acquisition.providers import hitmo
from local_music_acquisition.providers.hitmo_provider import HitmoProvider


def _phrase(seed, seconds=50):
    rng = random.Random(seed)
    return b"".join(
        struct.pack("<hh", amp, -amp) * 40
        for amp in (rng.randrange(500, 15000) for _ in range(seconds * 25))
    )


@pytest.mark.parametrize("cycles", [2, 3, 5])
def test_whole_recording_repeats(cycles):
    assert recording.repeated_cycles(_phrase(1) * cycles) == cycles


def test_chorus_and_steady_tone_are_not_whole_recording_repeats():
    chorus = _phrase(1, 20)
    assert recording.repeated_cycles(_phrase(2) + chorus + _phrase(3) + chorus) is None
    assert recording.repeated_cycles(struct.pack("<hh", 900, -900) * 150000) is None
    assert recording.repeated_cycles(bytes(400000)) is None


@pytest.mark.parametrize("full_decode", [False, True])
def test_ffmpeg_readback_and_no_trimming(tmp_path, full_decode):
    path = tmp_path / "test.wav"
    with wave.open(str(path), "wb") as w:
        w.setparams((1, 2, 2000, 0, "NONE", "not compressed"))
        w.writeframes(_phrase(9) * 3)
    digest = hashlib.sha256(path.read_bytes()).digest()
    with pytest.raises(recording.RecordingMismatch, match="repeated_recording"):
        recording.check_recording(path, 150, None, full_decode=full_decode)
    assert hashlib.sha256(path.read_bytes()).digest() == digest


@pytest.mark.parametrize("seconds,full_decode", [(180, False), (180, True), (15, True)])
def test_unreadable_audio_is_not_a_miss(tmp_path, seconds, full_decode):
    with pytest.raises(ValueError, match="recording_probe_failed") as failure:
        recording.check_recording(tmp_path / "absent.mp3", seconds, None, full_decode=full_decode)
    assert not isinstance(failure.value, recording.RecordingMismatch)


def test_reference_does_not_depend_on_the_card_or_trimmed_duration(tmp_path):
    recording.check_recording(tmp_path / "a.mp3", 62, 60)
    with pytest.raises(recording.RecordingMismatch, match="reference_duration_mismatch"):
        recording.check_recording(tmp_path / "a.mp3", 62.01, 60)
    row = {"provider": "soundcloud", "duration_seconds": 176, "source_duration_seconds": 180}
    queue._check_cached_duration(row, 180)
    with pytest.raises(PlaylistDownloadError, match="queue_reference_duration_mismatch"):
        queue._check_cached_duration(row, 176)


def test_hitmo_http_checks_integrity_and_loops_in_one_pass(monkeypatch, tmp_path):
    import subprocess

    audio = subprocess.check_output(
        [
            "ffmpeg",
            "-v",
            "error",
            "-nostdin",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=240:duration=101",
            "-f",
            "mp3",
            "pipe:1",
        ]
    )
    run = Mock(wraps=subprocess.run)
    monkeypatch.setattr(subprocess, "run", run)
    monkeypatch.setattr(hitmo._transfer, "fetch", lambda s, o, t, path, *_: path.write_bytes(audio))
    path = hitmo._save_http(
        Mock(),
        hitmo._MODERN_SITES[0],
        Mock(),
        {"duration_seconds": 101, "title": "Song", "artist": "Band"},
        tmp_path,
        len(audio),
        20,
        101,
    )
    assert path.read_bytes() == audio
    probe, decode = [call.args[0] for call in run.call_args_list]
    assert probe[0] == "ffprobe"
    assert decode[0] == "ffmpeg" and decode.count("-i") == 1 and "-xerror" in decode
    assert decode.index("null") < decode.index("-t") < decode.index("s16le")


def test_majority_is_only_a_hint():
    assert recording.duration_support([180, 181]) is None
    assert recording.duration_support([120, 121, 201, 202]) is None
    rows = [
        dict(artist="Artist", title="Song", duration_seconds=d, bitrate_kbps=b)
        for d, b in [(600, 320), (201, 192), (200, 256)]
    ]
    assert search.select(rows, "Artist", "Song", None) is rows[2]
    assert search.select(rows, "Artist", "Song", 600) is rows[0]
    assert search.select(rows, "Artist", "Song", 180) is None
    assert search.select([dict(rows[0], version=True)], "Artist", "Song", 600) is None


def sc(i, seconds=200, **extra):
    return dict(
        id=str(i),
        extractor_key="Soundcloud",
        track="Song",
        artist="Artist",
        webpage_url=f"https://soundcloud.com/artist/song{i}",
        duration=seconds,
        **extra,
    )


@pytest.mark.parametrize(
    "hint",
    [
        {"title": "Artist - Song (Slowed + Reverb)"},
        {"album": "Karaoke"},
        {"album": "Live in London"},
        {"title": "Song (Bootleg)"},
        {"title": "Song (Cover)"},
    ],
)
def test_contradictory_publication_labels_are_rejected(hint):
    assert site._soundcloud_order([sc(1, **hint)], "Artist", "Song", 200) == []


def test_intentional_version_and_duration_priority():
    assert site._soundcloud_version({"album": "Remixes"}, "Artist", "Song (Remix)")
    rows = [
        sc(1),
        sc(2, uploader="Artist"),
        sc(3, soundcloud_isrc=True),
        sc(4, 1201),
        sc(5, 201, soundcloud_isrc=True, uploader="Artist"),
    ]
    assert [r["id"] for r in site._soundcloud_order(rows, "Artist", "Song", 200)] == [
        "3",
        "2",
        "1",
        "5",
    ]


def test_changed_publication_on_detail_is_not_used():
    metadata = Mock()
    metadata.extract_info.side_effect = [{"entries": [sc(1)]}, sc(1, album="Radio Edit")]
    with pytest.raises(site._SourceError, match="source_unavailable") as e:
        site._select(metadata, "soundcloud", "Artist", "Song", expected=200)
    assert e.value.status == "miss"


@pytest.mark.parametrize(
    ("reference", "reason"),
    [
        (None, "repeated_recording"),
        (147.9, "reference_duration_mismatch"),
    ],
)
def test_soundcloud_validates_decoded_audio_before_publication(
    reference, reason, monkeypatch, tmp_path
):
    def fixture_download(url, directory, *args):
        with wave.open(str(directory / "audio.wav"), "wb") as w:
            w.setparams((1, 2, 2000, 0, "NONE", "not compressed"))
            w.writeframes(_phrase(5) * 3)

    url = "https://playback.media-streaming.soundcloud.cloud/test/fixture.m3u8"
    monkeypatch.setattr(site, "_select", lambda *a: sc(1, 149, formats=[{"url": url}]))
    monkeypatch.setattr(site._soundcloud_hls, "download", fixture_download)
    dest = tmp_path / "result"
    with pytest.raises(site._SourceError, match=reason) as exc:
        site._download(
            dict(
                provider="soundcloud",
                artist="Artist",
                title="Song",
                expected_duration_seconds=reference,
                output_directory=str(dest),
                max_bytes=1024**2,
            )
        )
    assert exc.value.status == "miss"
    assert not dest.exists()


@pytest.mark.parametrize(
    "reason", ["repeated_recording", "reference_duration_mismatch", "recording_tags_conflict"]
)
def test_rejected_bytes_do_not_publish_or_open_circuit(reason, monkeypatch, tmp_path):
    def fetch(_session, _origin, _target, path, *_args):
        path.write_bytes(b"ID3" + bytes(500))

    monkeypatch.setattr(hitmo._transfer, "fetch", fetch)
    monkeypatch.setattr(hitmo, "_audio_duration", lambda *a, **kw: 200)
    monkeypatch.setattr(
        hitmo, "_check_recording", Mock(side_effect=recording.RecordingMismatch(reason))
    )
    with pytest.raises(hitmo._transfer.TransferError, match=reason):
        hitmo._save_http(
            Mock(),
            hitmo._MODERN_SITES[0],
            Mock(),
            {"duration_seconds": 200},
            tmp_path,
            1000,
            20,
            200,
        )
    assert not list(tmp_path.iterdir())
    monkeypatch.setattr(
        hitmo, "download_hitmo_tracks", lambda **kw: {"results": [{"status": reason}]}
    )
    fallback = Mock()
    fallback.name = "soundcloud"
    fallback.max_parallelism = 1
    fallback.cached_miss = None
    fallback.acquire.return_value = AcquiredArtifact("soundcloud", "sha256:0123456789ab")
    session = DownloadSession(
        (HitmoProvider(), fallback), frozenset(["hitmo", "soundcloud"]), failure_threshold=1
    )
    item = PlaylistItem(1, "Artist", "Song", expected_duration_seconds=200)
    assert session.download(item, tmp_path).provider == "soundcloud"
    assert session.metrics()["hitmo"]["misses"] == 1
    assert not session.metrics()["hitmo"]["circuit_open"]
    fallback.acquire.assert_called_once_with(item, tmp_path)


def test_queue_preflight_reports_http_and_first_reserve(tmp_path, capsys):
    import json

    args = [
        "tracks.txt",
        "--output-dir",
        str(tmp_path),
        "--queue-dir",
        str(tmp_path / "queue"),
        "--disable-jamendo",
        "--enable-soundcloud",
        "--check-runtime",
    ]
    assert cli.main(args) == 0
    result = json.loads(capsys.readouterr().out)
    assert result["queue_sources"] == ["hitmo", "soundcloud", "yt_dlp"]
    assert result["runtime"]["hitmo"] == "http_search_and_transfer"
    assert cli.main([*args, "--disable-hitmo"]) == 0
    assert json.loads(capsys.readouterr().out)["queue_sources"] == ["yt_dlp", "soundcloud"]


def test_queue_priority_keeps_unrelated_providers_in_place():
    from local_music_acquisition.providers.base import queue_source_order

    assert queue_source_order(["other", "soundcloud", "extra", "hitmo"]) == (
        "hitmo",
        "soundcloud",
        "other",
        "extra",
    )
    assert queue_source_order(["other", "soundcloud"]) == ("other", "soundcloud")


def test_profile_uses_only_two_providers_and_requires_both_flags(monkeypatch, tmp_path):
    def download(_src, _out, *, providers, rights_confirmed, **kw):
        assert [p.name for p in providers] == ["hitmo", "soundcloud"]
        DownloadSession(providers, rights_confirmed)
        return {"failed": 0}

    monkeypatch.setattr(cli, "download_playlist", download)
    args = ["tracks.txt", "--output-dir", str(tmp_path), "--hitmo-with-soundcloud"]
    assert cli.main(args) == 2
    assert cli.main([*args, "--hitmo-rights-confirmed"]) == 2
    assert cli.main([*args, "--hitmo-rights-confirmed", "--soundcloud-rights-confirmed"]) == 0
    assert cli.main([*args, "--disable-hitmo"]) == 2


@pytest.mark.parametrize(
    ("artist", "title", "conflict"),
    [
        ("Band", "Song", False),
        ("Band Teens", "Song", True),
        ("Band [music.cc]", "Song", False),
        ("Other [music.cc]", "Song", True),
        ("Band [Guest]", "Song", True),
        ("Band", "Song (Remix)", True),
        ("Band", "Song(SingleEdit)", True),
        ("Band", "Song [Single Edit]", True),
        ("Band", "Song (RadioEdit)", True),
        ("Band", "Song (Single)", False),
        ("DJ Other", "Band - Song", True),
        ("DJ Other", "Band — Song", True),
        ("Band", "Band - Song", False),
        ("Unknown Artist", "Band - Song", False),
        ("Other", "Part - Another song", False),
        ("Band", "Song (Official Audio)", False),
        ("Unknown Artist", "Song", False),
        ("", "Song", False),
        ("Site.example.com", "Song", False),
        ("\ufffd", "Song", False),
        ("Other", "", False),
    ],
)
def test_embedded_credits_only_veto_contradictions(monkeypatch, tmp_path, artist, title, conflict):
    tags = {"artist": [artist], "title": [title]}
    audio = Mock(tags=tags)
    audio.get = tags.get
    monkeypatch.setattr(recording, "File", lambda *a, **kw: audio)
    if conflict:
        with pytest.raises(recording.RecordingMismatch, match="recording_tags_conflict"):
            recording.check_tags(tmp_path / "file.mp3", "Band", "Song")
    else:
        recording.check_tags(tmp_path / "file.mp3", "Band", "Song")


def test_different_separators_preserve_both_credits(monkeypatch, tmp_path):
    tags = {"artist": ["A/B"], "title": ["Song"]}
    audio = Mock(tags=tags)
    audio.get = tags.get
    monkeypatch.setattr(recording, "File", lambda *a, **kw: audio)
    recording.check_tags(tmp_path / "file.mp3", "A & B", "Song")
    tags["artist"] = ["A/C"]
    with pytest.raises(recording.RecordingMismatch):
        recording.check_tags(tmp_path / "file.mp3", "A & B", "Song")


def test_full_title_requires_positive_tags(monkeypatch, tmp_path):
    name = "Ветер севера"
    path = tmp_path / "file.mp3"
    for data in (
        None,
        {},
        {"artist": ["Группа"]},
        {"artist": ["Другие"], "title": [name]},
        {"artist": ["Группа"], "title": [name + " (Live)"]},
        {"artist": ["Группа"], "title": ["Ветер"]},
    ):
        monkeypatch.setattr(recording, "File", lambda *a, value=data, **kw: value)
        with pytest.raises(recording.RecordingMismatch):
            recording.confirm_full_title(path, "Группа", name)
    for codec in ("cp1251", "latin-1"):
        data = {
            "artist": ["Группа".encode("cp1251").decode(codec)],
            "title": [(name + " к.ф Кино").encode("cp1251").decode(codec)],
        }
        monkeypatch.setattr(recording, "File", lambda *a, value=data, **kw: value)
        recording.confirm_full_title(path, "Группа", name)


def test_compact_version_checked_even_if_title_has_no_spaces(monkeypatch, tmp_path):
    tags = {"artist": ["Band"], "title": ["MySong(SingleEdit)"]}
    audio = Mock(tags=tags)
    audio.get = tags.get
    monkeypatch.setattr(recording, "File", lambda *a, **kw: audio)
    recording.check_tags(tmp_path / "file.mp3", "Band", "My Song (Single Edit)")
    for wanted in ("My Song", "My Song (Radio Edit)"):
        with pytest.raises(recording.RecordingMismatch, match="recording_tags_conflict"):
            recording.check_tags(tmp_path / "file.mp3", "Band", wanted)


def test_embedded_id3_mismatch_rejected_before_publication(monkeypatch, tmp_path):
    import subprocess

    audio = subprocess.check_output(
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
            "artist=Other",
            "-f",
            "mp3",
            "pipe:1",
        ]
    )

    def fetch(_session, _origin, _target, path, *_args):
        path.write_bytes(audio)

    monkeypatch.setattr(hitmo._transfer, "fetch", fetch)
    with pytest.raises(hitmo._transfer.TransferError, match="recording_tags_conflict"):
        hitmo._save_http(
            Mock(),
            hitmo._MODERN_SITES[0],
            Mock(),
            {"duration_seconds": 12, "title": "Song", "artist": "Band"},
            tmp_path,
            1024**2,
            20,
            12,
        )
    assert not list(tmp_path.iterdir())
