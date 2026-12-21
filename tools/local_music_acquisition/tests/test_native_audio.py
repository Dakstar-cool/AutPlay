"""Cross-check the optional extension against the portable acquisition path."""

import random
import struct

import pytest

from local_music_acquisition import recording

native = pytest.importorskip("autplay_audio_native")


def test_pcm_frame_energy_and_partial_frames(monkeypatch: pytest.MonkeyPatch) -> None:
    assert recording._frame_energies is native.frame_energies
    rng = random.Random(12)
    for count in (0, 1, 79, 80, 81, 159, 160, 161, 65537):
        pcm = rng.randbytes(2 * count)
        with monkeypatch.context() as patch:
            patch.setattr(recording, "_frame_energies", None)
            expected = recording._levels(pcm)
        assert recording._levels(pcm) == expected
    assert native.frame_energies(b"\x00\x80" * 80, 80) == [80 * 32768**2]
    with pytest.raises(ValueError):
        recording._levels(b"\x01")
    with pytest.raises(ValueError):
        native.frame_energies(b"", 0)


def test_lag_across_word_boundaries_and_ties() -> None:
    assert recording._best_lag is native.best_lag
    rng = random.Random(76)
    for width in (1, 7, 8, 63, 64, 65, 127, 128, 129, 923, 4203):
        for last in (63, 64, 65, 150):
            signs = rng.getrandbits(width + last)
            mask = (1 << width) - 1
            expected = min(
                (((signs ^ (signs >> lag)) & mask).bit_count(), lag) for lag in range(1, last + 1)
            )
            data = signs.to_bytes((width + last + 7) // 8, "little")
            assert native.best_lag(data, width, 1, last) == expected
    assert native.best_lag(bytes(16), 64, 7, 64) == (0, 7)
    with pytest.raises(ValueError):
        native.best_lag(bytes(16), 65, 7, 64)


def test_cycle_decisions_match_python(monkeypatch: pytest.MonkeyPatch) -> None:
    rng = random.Random(100)
    phrase = b"".join(struct.pack("<h", rng.randint(10, 32767)) * 80 for _ in range(50 * 25))
    for pcm in (
        bytes(len(phrase) * 2),
        phrase * 2,
        phrase * 5,
        phrase + rng.randbytes(len(phrase)),
    ):
        with monkeypatch.context() as patch:
            patch.setattr(recording, "_frame_energies", None)
            patch.setattr(recording, "_best_lag", None)
            expected = recording.repeated_cycles(pcm)
        assert recording.repeated_cycles(pcm) == expected
