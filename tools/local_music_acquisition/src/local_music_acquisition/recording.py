"""Check the reference and reject full-song loops before publishing either source."""

from __future__ import annotations

import io
import math
import re
import statistics
import subprocess
import sys
from array import array
from collections.abc import Callable
from importlib import import_module
from pathlib import Path

from mutagen import File, MutagenError
from mutagen.easyid3 import EasyID3

from .acquisition_policy import (
    MAX_REFERENCE_SECONDS,
    MAX_TRACK_SECONDS,
    REFERENCE_TOLERANCE,
    album_edit_conflict,
)
from .matching import hitmo_credit_match, hitmo_match_rank, normalize, recording_identity

_frame_energies: Callable[[bytes, int], list[int]] | None
_best_lag: Callable[[bytes, int, int, int], tuple[int, int]] | None
try:
    _native = import_module("autplay_audio_native")
    _frame_energies = _native.frame_energies
    _best_lag = _native.best_lag
except ModuleNotFoundError as error:
    if error.name != "autplay_audio_native":
        raise
    _frame_energies = None
    _best_lag = None

TOLERANCE = REFERENCE_TOLERANCE
_MIN_PERIOD = 45
_RATE = 2000
_FRAMES = 25
_EDIT_TAG = re.compile(r"\b(single|radio)[\s_]*edit\b")


def duration_support(values: list[float]) -> float | None:
    """A search hint only. Require a strict majority, never override a supplied reference."""
    if len(values) < 3:
        return None
    center = statistics.median(values)
    cluster = [v for v in values if abs(v - center) <= TOLERANCE]
    return statistics.median(cluster) if 2 * len(cluster) > len(values) else None


def _levels(pcm: bytes) -> list[float]:
    size = _RATE // _FRAMES
    if _frame_energies is not None:
        # Share Python's log and rounding across platforms, including quiet frames.
        return [math.log(max(1_000, energy / size)) for energy in _frame_energies(pcm, size)]
    samples = array("h")
    samples.frombytes(pcm)
    if sys.byteorder != "little":
        samples.byteswap()
    frames = (samples[i : i + size] for i in range(0, len(samples) - size + 1, size))
    return [math.log(max(1_000, math.sumprod(f, f) / size)) for f in frames]


def repeated_cycles(pcm: bytes) -> int | None:
    """Look for the same changing envelope across entire cycles, not just a chorus."""
    levels = _levels(pcm)
    # Differences remove gain and emphasize musical changes over slow fades.
    changes = [b - a for a, b in zip(levels, levels[5:], strict=False)]
    n = len(changes)
    edge = 2 * _FRAMES
    # Locate the best shift cheaply using the direction of level changes. Only the
    # full, unquantized correlation below may reject a recording.
    signs = int("0" + "".join("1" if v > 0 else "0" for v in reversed(changes)), 2)
    bits = (signs >> edge).to_bytes((n + 7) // 8, "little") if _best_lag is not None else b""
    # Hour-long copies may repeat a short recording dozens of times.
    limit = len(levels) // (_MIN_PERIOD * _FRAMES) if n > MAX_TRACK_SECONDS * _FRAMES else 6
    for cycles in range(2, limit + 1):
        center = round(len(levels) / cycles)
        if center < _MIN_PERIOD * _FRAMES:
            break
        # A few seconds of encoder delay or extra silence may shift the best alignment.
        margin = 3 * _FRAMES
        width = n - center - margin - 2 * edge
        if _best_lag is not None:
            errors, lag = _best_lag(bits, width, center - margin, center + margin)
        else:
            mask = ((1 << width) - 1) << edge
            errors, lag = min(
                (((signs ^ (signs >> offset)) & mask).bit_count(), offset)
                for offset in range(center - margin, center + margin + 1)
            )
        if errors > 0.27 * width:
            continue
        span = (n - lag - 2 * edge) // 3
        for part in range(3):
            i = edge + part * span
            a = changes[i : i + span]
            b = changes[i + lag : i + lag + span]
            if min(statistics.pstdev(a), statistics.pstdev(b)) < 0.15:
                break
            if statistics.correlation(a, b) < 0.86:
                break
        else:
            return cycles
    return None


class RecordingMismatch(ValueError):
    """A different recording is a miss, not a transport failure."""


def confirm_full_title(path: Path, artist: str, title: str) -> None:
    """A shortened Russian card alone is never evidence of a complete title."""
    try:
        audio = File(path, easy=True)
        artists = audio.get("artist") if audio is not None else None
        tracks = audio.get("title") if audio is not None else None
    except (MutagenError, ValueError, TypeError, KeyError):
        raise RecordingMismatch("recording_tags_conflict") from None
    if not isinstance(artists, list) or not isinstance(tracks, list):
        raise RecordingMismatch("recording_tags_conflict")
    if not all(
        len(v) == 1 and isinstance(v[0], str) and 0 < len(v[0]) <= 500 for v in (artists, tracks)
    ):
        raise RecordingMismatch("recording_tags_conflict")
    by, name = artists[0], tracks[0]
    if normalize(by) != normalize(artist):
        # Some ID3v2.3 writers stored CP1251 in the Latin-1 field. Require
        # the same reversible repair to recover both exact Cyrillic fields.
        try:
            by, name = (s.encode("latin-1").decode("cp1251") for s in (by, name))
        except UnicodeError:
            raise RecordingMismatch("recording_tags_conflict") from None
    if normalize(by) != normalize(artist) or album_edit_conflict(name, title):
        raise RecordingMismatch("recording_tags_conflict")
    base = re.sub(r"\s+к[./]ф\.?\s+[\u0430-\u044fё ]{2,60}$", "", name.strip(), flags=re.I)
    if normalize(base) != normalize(title):
        raise RecordingMismatch("recording_tags_conflict")


def check_id3_prefix(data: bytes, artist: str, title: str) -> None:
    """Only veto complete ID3v2 credits. The full file is still checked later."""
    if (
        len(data) < 10
        or data[:3] != b"ID3"
        or data[3] not in (3, 4)
        or data[5] & 0x10
        or any(v & 0x80 for v in data[6:10])
    ):
        return
    end = 10 + sum(v << (7 * (3 - i)) for i, v in enumerate(data[6:10]))
    if end > min(len(data), 65536):
        return
    try:
        tags = EasyID3(io.BytesIO(data[:end]))  # type: ignore[no-untyped-call]
        tracks, artists = tags.get("title", []), tags.get("artist", [])  # type: ignore[no-untyped-call]
    except (MutagenError, ValueError, TypeError, KeyError):
        return
    _check_credits(tracks, artists, artist, title)


def check_tags(path: Path, artist: str, title: str) -> None:
    """Treat conflicting embedded credits as a veto, never as positive evidence."""
    try:
        audio = File(path, easy=True)
        if audio is None or audio.tags is None:
            return
        tracks = audio.get("title", [])
        artists = audio.get("artist", [])
    except (MutagenError, ValueError, TypeError, KeyError):
        return
    _check_credits(tracks, artists, artist, title)


def _check_credits(tracks: object, artists: object, artist: str, title: str) -> None:
    if not isinstance(tracks, list) or len(tracks) != 1 or not isinstance(tracks[0], str):
        return
    tagged = tracks[0].strip()
    if not tagged or len(tagged) > 500:
        return
    # Tags can omit spaces even inside the version, e.g. "FeelGoodInc(SingleEdit)".
    # Check before comparing titles: the base title can also have lost its spaces.
    edits = set(_EDIT_TAG.findall(normalize(tagged)))
    if edits.difference(_EDIT_TAG.findall(normalize(title))) or album_edit_conflict(
        tagged, title, artist
    ):
        raise RecordingMismatch("recording_tags_conflict")
    if (
        not isinstance(artists, list)
        or not 1 <= len(artists) <= 20
        or not all(isinstance(v, str) and 0 < len(v.strip()) <= 500 for v in artists)
    ):
        return
    credits = ", ".join(artists)
    # A trailing site stamp is not a collaborator. Still compare the full
    # remaining artist name, including any guests or additional qualifiers.
    credits = re.sub(r"\s+\[(?:[a-z0-9-]+\.)+[a-z]{2,12}\]\s*$", "", credits, flags=re.I | re.ASCII)
    # Some tags put "Artist - Title" in the title field and a different
    # uploader or performer in the artist field. Keep checking both credits.
    parts = re.split(r"\s+[-\u2013\u2014]\s+", tagged, maxsplit=1)
    if len(parts) == 2 and hitmo_match_rank(artist, title, parts[0], parts[1]):
        tagged = parts[1]
    if (
        normalize(credits) in {"", "unknown", "unknown artist", "various artists"}
        or re.search(r"\ufffd|https?://|www\.|\.(?:ru|com|net)\b", credits, re.I)
        or recording_identity(credits, tagged)[1] != recording_identity(artist, title)[1]
    ):
        return
    if not hitmo_match_rank(artist, title, credits, tagged) and not (
        normalize(title) == normalize(tagged) and hitmo_credit_match(artist, credits)
    ):
        raise RecordingMismatch("recording_tags_conflict")


def check_recording(
    path: Path, duration: float, reference: float | None, *, full_decode: bool = False
) -> None:
    if reference is not None and abs(duration - reference) > TOLERANCE:
        raise RecordingMismatch("reference_duration_mismatch")
    check_loops = duration >= 2 * _MIN_PERIOD
    if not (check_loops or full_decode):
        return
    # One input decoder feeds both outputs. The null sink must consume the entire
    # stream, even if a misleading duration would truncate the bounded PCM signal.
    outputs = ["-map", "0:a:0", "-f", "null", "-"] if full_decode else []
    if check_loops:
        outputs.extend(
            [
                "-map",
                "0:a:0",
                "-ac",
                "1",
                "-ar",
                str(_RATE),
                "-t",
                str(MAX_REFERENCE_SECONDS + 3)
                if duration > MAX_TRACK_SECONDS
                else str(MAX_TRACK_SECONDS + 1),
                "-f",
                "s16le",
                "pipe:1",
            ]
        )
    try:
        pcm = subprocess.run(
            [
                "ffmpeg",
                "-nostdin",
                "-v",
                "error",
                "-xerror",
                "-i",
                str(path),
                *outputs,
            ],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            check=True,
            timeout=120 if full_decode else 60,
        ).stdout
    except (OSError, subprocess.SubprocessError) as error:
        raise ValueError("recording_probe_failed") from error
    if not check_loops:
        return
    if (
        not pcm
        or len(pcm) % 2
        or abs(len(pcm) / (2 * _RATE) - duration) > max(3.0, duration * 0.02)
    ):
        raise ValueError("recording_probe_invalid")
    if repeated_cycles(pcm):
        raise RecordingMismatch("repeated_recording")
