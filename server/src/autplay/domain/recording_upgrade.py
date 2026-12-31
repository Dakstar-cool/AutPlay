"""Conservative recording equivalence and playback selection for the owner bridge."""

import base64
import binascii
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from importlib import import_module

from autplay.domain.recording_evidence import MIN_REFERENCE_BPS

_best_shift: Callable[[list[int], list[int], int], int] | None
_decode_words: Callable[[bytes, int], list[int]] | None
try:
    _native = import_module("autplay_audio_native")
    _best_shift = _native.best_shift
    _decode_words = _native.decode_words
except ModuleNotFoundError as error:
    if error.name != "autplay_audio_native":
        raise
    _best_shift = None
    _decode_words = None

_SHIFT_RADIUS = 18


@dataclass(frozen=True)
class Match:
    agreement: float
    weakest: float
    offset: int


def _packed(data: bytes, width: int) -> Iterator[int]:
    remaining = bits = 0
    for byte in data:
        remaining |= byte << bits
        bits += 8
        while bits >= width:
            yield remaining & ((1 << width) - 1)
            remaining >>= width
            bits -= width


def decode_chromaprint(payload: bytes) -> list[int]:
    """Decode bounded Chromaprint algorithm 1 values stored by fpcalc and FFmpeg.

    Wire format: https://github.com/acoustid/chromaprint/blob/master/src/fingerprint_decompressor.cpp
    """
    if not 20 <= len(payload) <= 256 * 1024:
        raise ValueError
    data = base64.b64decode(payload + b"=" * (-len(payload) % 4), altchars=b"-_", validate=True)
    count = int.from_bytes(data[1:4], "big")
    if data[0] != 1 or not 1 <= count <= 60_000:
        raise ValueError
    # The native matcher only accepts clips long enough for playback selection.
    decode = (_decode_words if count >= 320 else None) or _decode_python
    return decode(data[4:], count)


def _words(payload: bytes) -> list[int]:
    result = decode_chromaprint(payload)
    if len(result) < 320 or len(set(result)) < 100:
        raise ValueError
    return result


def _decode_python(data: bytes, count: int) -> list[int]:
    gaps = bytearray()
    finished = 0
    for delta in _packed(data, 3):
        gaps.append(delta)
        if not delta:
            finished += 1
            if finished == count:
                break
    boundary = (3 * len(gaps) + 7) // 8
    if finished != count or len(data) != boundary + (5 * gaps.count(7) + 7) // 8:
        raise ValueError
    extra = _packed(data[boundary:], 5)
    result = []
    word = bit = 0
    for gap in gaps:
        if gap:
            bit += gap + (next(extra) if gap == 7 else 0)
            if bit > 32:
                raise ValueError
            word ^= 1 << (bit - 1)
        else:
            result.append(word)
            bit = 0
    return result


def compare(
    stored: bytes | None, incoming: bytes | None, *, duration_ms: int, preview: bool = False
) -> Match | None:
    """A prefix may route a candidate. Only two full prints can change playback."""
    if not stored or not incoming:
        return None
    try:
        left, right = _words(stored), _words(incoming)
    except ValueError, binascii.Error, StopIteration:
        return None
    # Algorithm 1 has one word per 1365 samples at 11025 Hz, after warmup.
    # Do not let two matching 120-second prefixes pass as full-file evidence.
    expected = round(duration_ms * 11025 / 1365000) - 21
    expected_right = min(expected, 948) if preview else expected
    if abs(len(left) - expected) > 20 or abs(len(right) - expected_right) > 20:
        return None
    if not preview and abs(len(left) - len(right)) > _SHIFT_RADIUS:
        return None
    width = min(len(left), len(right)) - _SHIFT_RADIUS

    # Chromaprint produces about eight words per second. Allow encoder padding,
    # but never search for an arbitrary chorus within another track.
    def errors(shift: int) -> list[int]:
        i, j = max(shift, 0), max(-shift, 0)
        return [(left[i + k] ^ right[j + k]).bit_count() for k in range(width)]

    best = (
        _best_shift(left, right, _SHIFT_RADIUS)
        if _best_shift is not None
        else min(range(-_SHIFT_RADIUS, _SHIFT_RADIUS + 1), key=lambda shift: sum(errors(shift)))
    )
    i, j = max(best, 0), max(-best, 0)
    length = min(len(left) - i, len(right) - j)
    distance = [(left[i + k] ^ right[j + k]).bit_count() for k in range(length)]
    thirds = [distance[t * length // 3 : (t + 1) * length // 3] for t in range(3)]
    agreement = 1 - sum(distance) / (32 * length)
    weakest = min(1 - sum(part) / (32 * len(part)) for part in thirds)
    if agreement < 0.92 or weakest < 0.88:
        return None
    return Match(agreement, weakest, best)


@dataclass(frozen=True)
class Audio:
    codec: str
    bps: int | None
    channels: int
    sample_rate: int
    duration_ms: int

    def improves(self, previous: Audio) -> bool:
        """Prefer a meaningful bitrate increase within the same lossy codec."""
        return (
            self.codec == previous.codec
            and self.codec in {"mp3", "aac", "opus", "vorbis"}
            and self.channels == previous.channels
            and self.sample_rate >= min(previous.sample_rate, 44100)
            and abs(self.duration_ms - previous.duration_ms) <= 2000
            and self.bps is not None
            and previous.bps is not None
            and previous.bps > 0
            and self.bps >= MIN_REFERENCE_BPS
            and self.bps >= previous.bps * 1.05
        )
