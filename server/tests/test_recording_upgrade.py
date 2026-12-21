"""Audio confirmation is independent of the order in which variants arrive."""

import base64
import random
from dataclasses import replace

import pytest
from autplay.domain.recording_upgrade import Audio, _words, compare


def _print(words: list[int]) -> bytes:
    def pack(values: list[int], width: int) -> bytes:
        bits = sum(v << (width * i) for i, v in enumerate(values))
        return bits.to_bytes((len(values) * width + 7) // 8, "little")

    deltas = []
    previous = 0
    for word in words:
        last = 0
        for bit in range(32):
            if (previous ^ word) & (1 << bit):
                deltas.append(bit + 1 - last)
                last = bit + 1
        deltas.append(0)
        previous = word
    header = b"\x01" + len(words).to_bytes(3, "big")
    packed = pack([min(d, 7) for d in deltas], 3) + pack([d - 7 for d in deltas if d >= 7], 5)
    return base64.urlsafe_b64encode(header + packed).rstrip(b"=")


def test_comparison_requires_full_alignment_and_diversity() -> None:
    rng = random.Random(391)
    words = [rng.getrandbits(32) for _ in range(1813)]
    audio = _print(words)
    assert _words(audio) == words
    other = _print([0] * 8 + [word ^ 4 for word in words])
    matched = compare(audio, other, duration_ms=227149)
    assert matched and matched.offset == -8 and matched.agreement == pytest.approx(31 / 32)
    prefix = _print(words[:948])
    assert compare(audio, prefix, duration_ms=227149, preview=True)
    assert not compare(audio, prefix, duration_ms=227149)
    assert not compare(prefix, prefix, duration_ms=227149)
    changed_end = _print(words[:1500] + [~word & 0xFFFFFFFF for word in words[1500:]])
    assert not compare(audio, changed_end, duration_ms=227149)
    for invalid in [None, b"", b"A" * 99999, b"!bad", audio[:-12], _print([1] * 1813)]:
        assert compare(audio, invalid, duration_ms=227149) is None


def test_playback_upgrade_respects_codec_channel_count_and_reference_floor() -> None:
    source = Audio("mp3", 258081, 2, 48000, 227149)
    target = Audio("mp3", 320000, 2, 44100, 228533)
    assert target.improves(source)
    assert not source.improves(target)
    assert not target.improves(target)
    assert not replace(target, bps=160000).improves(replace(source, bps=128000))
    assert not replace(target, bps=260000).improves(source)
    assert not replace(target, codec="aac").improves(source)
    assert not replace(target, channels=1).improves(source)
    assert not replace(target, sample_rate=22050).improves(source)
    assert not replace(target, duration_ms=229150).improves(source)
    assert not target.improves(replace(source, bps=None))
    assert not target.improves(replace(source, codec="flac"))


@pytest.mark.parametrize("shift", [-18, -1, 0, 1, 18])
def test_native_upgrade_matches_python(shift: int, monkeypatch: pytest.MonkeyPatch) -> None:
    from autplay.domain import recording_upgrade as upgrade

    native = pytest.importorskip("autplay_audio_native")
    assert upgrade._best_shift is native.best_shift
    assert upgrade._decode_words is native.decode_words
    rng = random.Random(952)
    words = [rng.getrandbits(32) for _ in range(352)]
    left = _print(words)
    right = _print([0] * max(0, -shift) + [word ^ 4 for word in words[max(0, shift) :]])
    duration = round((len(words) + 21) * 1365000 / 11025)
    with monkeypatch.context() as patch:
        patch.setattr(upgrade, "_best_shift", None)
        patch.setattr(upgrade, "_decode_words", None)
        expected = compare(left, right, duration_ms=duration)
    assert expected is not None and expected.offset == shift
    assert compare(left, right, duration_ms=duration) == expected


def test_native_fingerprint_bounds_ties_and_corruption() -> None:
    from autplay.domain.recording_upgrade import _decode_python

    native = pytest.importorskip("autplay_audio_native")
    assert native.best_shift([1] * 60, [1] * 60, 18) == -18
    with pytest.raises(ValueError):
        native.best_shift([], [1], 18)
    rng = random.Random(21)
    # Large gaps exercise the separate five-bit stream, including its padding.
    words = [rng.getrandbits(32) & 0x81008001 for _ in range(320)]
    packed = base64.urlsafe_b64decode(_print(words) + b"===")[4:]
    assert native.decode_words(packed, len(words)) == words
    for data in (packed[:-1], packed + b"\x00", b"\xff" * 250, bytes(4)):
        with pytest.raises(ValueError):
            native.decode_words(data, 320)
    for _ in range(100):
        mutated = bytearray(packed)
        mutated[rng.randrange(len(packed))] ^= 1 << rng.randrange(8)
        try:
            expected = _decode_python(bytes(mutated), 320)
        except ValueError, StopIteration:
            with pytest.raises(ValueError):
                native.decode_words(bytes(mutated), 320)
        else:
            assert native.decode_words(bytes(mutated), 320) == expected
