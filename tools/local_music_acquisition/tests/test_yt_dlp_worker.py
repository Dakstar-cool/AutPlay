from __future__ import annotations

import json
import subprocess
from pathlib import Path
from unittest.mock import Mock

import pytest
from yt_dlp.utils import DownloadError

from local_music_acquisition.providers import _yt_dlp_worker as worker
from local_music_acquisition.providers._yt_dlp_worker import _probe_audio, _size_hook


def test_size_hook_stops_unknown_length_download_at_limit() -> None:
    hook = _size_hook(1024)

    hook({"downloaded_bytes": 1024})
    with pytest.raises(DownloadError, match="download_too_large"):
        hook({"downloaded_bytes": 1025})


def test_ffprobe_validation_requires_audio_stream(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    result = subprocess.CompletedProcess(
        [], 0, json.dumps({"streams": [{"codec_type": "video"}]}), ""
    )
    monkeypatch.setattr(subprocess, "run", lambda *args, **kwargs: result)

    assert not _probe_audio(tmp_path / "candidate.mp3")


def _song(index: int, **tags: object) -> dict[str, object]:
    return {
        "id": f"{index:011d}",
        "extractor_key": "Youtube",
        "categories": ["Music"],
        "artist": "Artist",
        "track": "Song",
        "title": "Song",
        "album": "Album",
        "duration": 233,
        "abr": 128,
        **tags,
    }


_RECORDING = "cff27eab-95fb-409c-93ec-9374af2c01fe"
_OTHER = "bc435980-2d60-470b-a669-606e4bc4c541"


def _choose(
    *songs: dict[str, object] | DownloadError,
    recording: str | None = None,
    album: str | None = None,
    title: str = "Song",
) -> dict[str, object] | None:
    entries = [{"id": f"{i:011d}", "ie_key": "Youtube"} for i in range(len(songs))]
    ydl = Mock()
    ydl.extract_info.side_effect = songs
    result = worker._find_with_metadata(
        ydl,
        entries,
        artist="Artist",
        title=title,
        expected_duration_seconds=233,
        recording_mbid=recording,
        album=album,
    )
    assert ydl.extract_info.call_count == min(len(songs), 5)
    assert all(call.kwargs == {"download": False} for call in ydl.extract_info.call_args_list)
    return result


def test_catalogue_prefers_matching_edition_and_rejects_conflicting_recording() -> None:
    conflicting = _song(0, mb_recording_id=_OTHER, abr=320)
    other_edition = _song(1, album="Compilation", abr=256)
    wanted = _song(2, album="ALBUM", abr=96)
    assert _choose(conflicting, recording=_RECORDING) is None
    assert (
        _choose(conflicting, other_edition, wanted, recording=_RECORDING, album="Album") == wanted
    )
    confirmed = _song(1, mb_recording_id=_RECORDING.upper(), abr=96)
    assert _choose(_song(0, abr=320), confirmed, recording=_RECORDING) == confirmed
    source = worker.yt_dlp_metadata(confirmed, provider="yt_dlp")
    assert source["fields"]["mb_recording_id"] == _RECORDING


@pytest.mark.parametrize(
    "label",
    [
        "каверы",
        "Karaoke",
        "Караоке",
        "Remixes",
        "Ремикс",
        "Sped-up",
        "Speed Up",
        "nightcore",
        "Slowed + Reverb",
        "Acoustic",
        "Instrumental",
        "Radio Edit",
        "Demo",
    ],
)
def test_album_version_cannot_override_catalogue_identity(label: str) -> None:
    source = _song(0, mb_recording_id=_RECORDING, album=f"Album ({label})")
    assert _choose(source, recording=_RECORDING, album="Album") is None


def test_explicitly_requested_remix_can_come_from_a_remix_album() -> None:
    song = _song(0, track="Song (Remix)", album="Remixes")
    assert _choose(song, title="Song (Remix)", recording=_RECORDING) == song


@pytest.mark.parametrize(
    "tags",
    [
        {"isrc": "USABC2100001"},
        {"native_album_id": "release-1", "native_artist_id": "artist-1"},
        {"release_date": "20201231"},
        {"album_artist": "Artist"},
        {"channel_is_verified": True, "channel": "Artist", "channel_id": "UC" + "A" * 22},
    ],
)
def test_publication_evidence_precedes_audio_bitrate(tags: dict[str, object]) -> None:
    claimed = _song(0, title="Song (Official Audio)", uploader="Artist - Topic", abr=320)
    documented = _song(1, **tags)
    assert _choose(claimed, documented) == documented


def test_unrelated_badge_invalid_tags_and_display_claims_do_not_raise_rank() -> None:
    claimed = _song(
        0,
        channel_is_verified=True,
        channel_id="UC" + "A" * 22,
        channel="Unrelated",
        title="Song (Official Audio)",
        isrc="bad",
        release_date="20250231",
        upload_date="20250101",
        album_artist="Unrelated",
        tbr=5000,
    )
    winner = _song(3, abr=160, asr=48000)
    assert (
        _choose(
            claimed,
            _song(1, abr=float("inf")),
            _song(2, abr=160, asr=44100),
            winner,
            _song(4, abr=160, asr=48000),
            _song(5, abr=320, isrc="USABC2100001"),
        )
        == winner
    )


@pytest.mark.parametrize(
    "changes",
    [
        {"artist": "Artist, Guest"},
        {"track": "Song (Remix)"},
        {"title": "Song (Clean)"},
        {"album": "Live at Home"},
        {"album": " "},
        {"duration": 235.01},
        {"has_drm": True},
    ],
)
def test_ranking_cannot_override_recording_guards(changes: dict[str, object]) -> None:
    winner = _song(1, duration=235)
    assert _choose(_song(0, isrc="USABC2100001", abr=320, **changes), winner) == winner


def test_lookup_failure_does_not_discard_another_match_or_turn_failure_into_miss() -> None:
    error = DownloadError("unavailable")
    assert _choose(error, _song(1), error) == _song(1)
    with pytest.raises(DownloadError, match="unavailable"):
        _choose(error)


@pytest.mark.parametrize(
    "route", ["search", "proxy", "direct", "protected", "catalogue", "changed_publication"]
)
def test_single_download_uses_real_audio_selection_or_pinned_url(
    route: str, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(worker, "node_status", lambda: "configured")
    monkeypatch.setattr(worker, "shutil", Mock(which=lambda _: "available"))
    monkeypatch.setattr(worker.plugin_dirs, "value", [])
    monkeypatch.setattr(worker.YoutubeDL, "urlopen", Mock(side_effect=AssertionError("network")))
    process = worker.YoutubeDL.process_ie_result
    downloads = []
    lookups = []

    def extract(ydl, url, *, download):
        assert not download and ydl.params["skip_download"]
        assert ydl.params["check_formats"] is False
        assert ydl.params["format"].startswith("bestaudio")
        sessions.add(id(ydl))
        if "/search?" in url:
            entries = [{"id": f"{i:011d}", "ie_key": "Youtube"} for i in (0, 0, 1, 2)]
            return {"entries": entries}
        index = int(url.split("v=")[1])
        lookups.append(index)
        if route == "direct":
            return _song(index)
        if route == "protected":
            return _song(index, has_drm=True)
        audio = {"acodec": "mp4a", "vcodec": "none", "url": "https://example.invalid/a.m4a"}
        formats = [
            audio | {"abr": [96, 128, 160][index]},
            audio | {"abr": [256, 320, 96][index], "url": "http://example.invalid/b.m4a"},
            audio | {"abr": 512, "vcodec": "h264", "url": "https://example.invalid/v.mp4"},
        ]
        info = _song(index, formats=formats)
        if route == "catalogue":
            if index == 1:
                info["mb_recording_id"] = _OTHER
            elif index == 0:
                info["album"] = "Compilation"
        return process(ydl, info, download=False)

    sessions = set()

    def stop_before_media(ydl, info, *, download):
        assert sessions == {id(ydl)}
        assert not ydl.params["skip_download"]
        assert download and ydl.params["format"].startswith("bestaudio")
        downloads.append((info["id"], info["abr"]))
        if route == "changed_publication":
            # The processor can modify the original dictionary in place.
            info["id"] = "99999999999"
            return info
        if route == "catalogue":
            return info | {"mb_recording_id": _OTHER}
        raise DownloadError("offline test boundary")

    monkeypatch.setattr(worker.YoutubeDL, "extract_info", extract)
    monkeypatch.setattr(worker.YoutubeDL, "process_ie_result", stop_before_media)
    request = {
        "artist": "Artist",
        "title": "Song",
        "max_bytes": 100000,
        "output_directory": str(tmp_path),
    }
    if route == "direct":
        request["source_url"] = "https://www.youtube.com/watch?v=00000000001"
    if route == "proxy":
        request["proxy_url"] = "socks5h://127.0.0.1:12345"
    if route == "catalogue":
        request.update(recording_mbid=_RECORDING, album="Album")
    result = worker._download_track(request)
    assert lookups == ([1] if route == "direct" else [0, 1, 2])
    if route == "protected":
        assert result == {"status": "miss", "code": "drm_protected"}
        assert downloads == []
        return
    if route == "catalogue":
        assert downloads == [("00000000002", 160)]
        assert result == {"status": "miss", "code": "exact_match_not_found"}
        return
    if route == "changed_publication":
        assert result == {"status": "failed", "code": "download_result_invalid"}
        return
    assert result == {"status": "failed", "code": "download_failed"}
    assert downloads == [
        {
            "search": ("00000000001", 320),
            "proxy": ("00000000002", 160),
            "direct": ("00000000001", 128),
        }[route]
    ]
