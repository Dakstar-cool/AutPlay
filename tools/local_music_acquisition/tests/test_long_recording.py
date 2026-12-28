"""Long recordings require a matching external duration and a full loop check."""

import json
import random
from array import array
from pathlib import Path
from unittest.mock import Mock
from uuid import uuid4

import pytest

from local_music_acquisition import audio_validation, queue, recording
from local_music_acquisition.acquisition_policy import track_review_reasons
from local_music_acquisition.normalization import load_catalog
from local_music_acquisition.playlist import parse_playlist
from local_music_acquisition.providers import _hitmo_search, _music_sites_worker

DURATION = 3876.27


def test_long_reference_from_catalog(tmp_path: Path) -> None:
    catalog = tmp_path / "long.json"
    reference = dict(
        artist="Estas Tonne",
        title="Internal Flight (Remastered)",
        duration_seconds=DURATION,
        evidence="Yandex Music 39966300",
    )
    catalog.write_text(json.dumps(dict(schema_version=1, duration_references=[reference])))
    load_catalog(catalog)
    data = "recording_mbid\tartist\ttitle\talbum\tduration_ms\n"
    data += f"{uuid4()}\tArtist\tSong\tAlbum\t3876270\n"
    assert parse_playlist(data.encode()).rows[0].expected_duration_seconds == DURATION


@pytest.mark.parametrize("reference", [None, False, "3876", 1200, 3879, float("nan"), 7201])
def test_bad_duration_cannot_extend_limit(reference: object) -> None:
    assert "duration_outside_track_limit" in track_review_reasons(
        DURATION, "Song", reference=reference
    )


@pytest.mark.parametrize(
    "title",
    [
        "Playlist",
        "Full album",
        "Compilation",
        "1 hour loop",
        "Best of 2018",
        "Non-stop mix",
        "Сборник",
        "На повторе",  # noqa: RUF001
    ],
)
def test_long_collection_labels_still_blocked(title: str) -> None:
    assert "non_track_label" in track_review_reasons(DURATION, title, reference=DURATION)


def test_confirmed_hour_allowed_at_both_sources() -> None:
    assert not track_review_reasons(DURATION, "Internal Flight (Remastered)", reference=DURATION)
    assert not track_review_reasons(7202, "Song", reference=7200)
    assert track_review_reasons(7202.01, "Song", reference=7200)
    hit = dict(artist="Artist", title="Song", duration_seconds=3876, bitrate_kbps=320)
    sc = dict(
        id="1",
        extractor_key="Soundcloud",
        track="Song",
        artist="Artist",
        webpage_url="https://soundcloud.com/artist/song",
        duration=3876,
    )
    for expected in [None, 3879.0, DURATION]:
        ok = expected == DURATION
        assert bool(_hitmo_search.ranked([hit], "Artist", "Song", expected)) == ok
        assert bool(_music_sites_worker._soundcloud_order([sc], "Artist", "Song", expected)) == ok


def test_measured_long_audio_and_cache_need_reference(monkeypatch: pytest.MonkeyPatch) -> None:
    probe = dict(format={"duration": DURATION}, streams=[{"codec_type": "audio"}])
    monkeypatch.setattr(
        audio_validation.subprocess, "run", Mock(return_value=Mock(stdout=json.dumps(probe)))
    )
    for expected in (None, DURATION + 2.01):
        with pytest.raises(ValueError):
            audio_validation.audio_duration(Path("track"), expected_seconds=expected)
        with pytest.raises(queue.PlaylistDownloadError):
            queue._check_cached_duration(
                {"duration_seconds": DURATION, "provider": "hitmo"}, expected
            )
    assert audio_validation.audio_duration(Path("track"), expected_seconds=DURATION) == DURATION


def test_loop_longer_than_twenty_minutes() -> None:
    rng = random.Random(31)

    # Seven copies of a changing 181-second signal, and independent music of equal length.
    def signal() -> bytes:
        return b"".join(
            array("h", [rng.randrange(100, 20000)] * 80).tobytes() for _ in range(181 * 25)
        )

    assert recording.repeated_cycles(signal() * 7) == 7
    assert recording.repeated_cycles(b"".join(signal() for _ in range(7))) is None
