"""Read-only, bounded checks. No external service, inference of authorship or deletion."""

import json
import re
import unicodedata
from collections.abc import Iterable
from dataclasses import dataclass
from pathlib import Path

import numpy as np
from numpy.typing import NDArray

from autplay.adapters.media.tools import SubprocessExecutableRunner
from autplay.domain.import_identity import normalize_text
from autplay.domain.music_variations import cover_evidence
from autplay.domain.vault import MediaValidationError

RATE = 11_025
MAX_SECONDS = 600
Words = NDArray[np.uint32]
Samples = NDArray[np.float32]
FORMATS = "mp3,mov,flac,ogg,wav,matroska,aac"


def valid_isrc(value: object) -> str | None:
    if isinstance(value, str) and value.isascii():
        code = value.strip().upper()
        if re.fullmatch(r"[A-Z]{2}-[A-Z0-9]{3}-[0-9]{2}-[0-9]{5}", code):
            code = code.replace("-", "")
        if re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", code):
            return code
    return None


@dataclass(frozen=True)
class Edition:
    artist: str
    title: str
    album: str
    duration_seconds: float
    isrc: str
    source: str


def candidate_editions(
    editions: Iterable[Edition], artist: str, title: str, seconds: float
) -> list[Edition]:
    """Keep ambiguous releases visible. Never assign a catalogue ISRC to a file."""

    def key(text: str) -> str:
        # A filename can omit Latin accents. Preserve distinctions such as й/и.
        normal = normalize_text(text).replace("ё", "\u0435")
        return "".join(
            unicodedata.normalize("NFD", ch)[0]
            if unicodedata.name(ch, "").startswith("LATIN")
            else ch
            for ch in normal
        )

    who, song = key(artist), key(title)
    if not who or not song:
        return []
    return [
        row
        for row in editions
        if valid_isrc(row.isrc)
        and row.source
        and key(row.artist) == who
        and key(row.title) == song
        and abs(row.duration_seconds - seconds) <= 2
        and not cover_evidence({"title": row.title, "album": row.album})
    ]


def embedded_tags(path: Path, ffprobe: str = "ffprobe") -> dict[str, str]:
    return recording_metadata(path, ffprobe)[0]


def recording_metadata(path: Path, ffprobe: str = "ffprobe") -> tuple[dict[str, str], int | None]:
    """Read only the first audio stream's bitrate, excluding tags and artwork."""
    if not path.is_file():
        raise MediaValidationError()
    fields = "isrc,tsrc,artist,title,album,version"
    args = (
        ffprobe,
        "-v",
        "error",
        "-protocol_whitelist",
        "file",
        "-format_whitelist",
        FORMATS,
        "-i",
        str(path.resolve()),
        "-select_streams",
        "a:0",
        "-show_entries",
        f"stream=bit_rate:format_tags={fields}:stream_tags={fields}",
        "-of",
        "json",
    )
    result = SubprocessExecutableRunner().run(args, timeout_seconds=15, max_output_bytes=65536)
    if result.returncode:
        raise MediaValidationError()
    data = json.loads(result.stdout)
    streams = data.get("streams", [])
    raw = str(streams[0].get("bit_rate", "")) if streams else ""
    bitrate = int(raw) if re.fullmatch(r"[1-9][0-9]{0,8}", raw) else None
    tags = {
        key.lower(): value
        for obj in [*streams, data.get("format", {})]
        for key, value in obj.get("tags", {}).items()
        if isinstance(value, str)
    }
    return tags, bitrate


@dataclass(frozen=True)
class SignalReview:
    seconds: float
    quiet_seconds: float
    floor_dbfs: float | None
    noise_seconds: float
    noise_at_seconds: float | None
    echo_delay_ms: float | None
    echo_support: float | None
    reasons: tuple[str, ...]


def _decode(
    path: Path, output: tuple[str, ...], limit: int, ffmpeg: str, *, encoded: bool = False
) -> bytes:
    if not path.is_file():
        raise MediaValidationError()
    args = (
        ffmpeg,
        "-nostdin",
        "-v",
        "error",
        "-xerror",
        "-protocol_whitelist",
        "file",
        "-format_whitelist",
        FORMATS,
        "-i",
        str(path.resolve()),
        "-map",
        "0:a:0",
        "-ac",
        "1",
        "-ar",
        str(RATE),
        "-t",
        "120" if encoded else str(MAX_SECONDS),
        *output,
        "pipe:1",
    )
    result = SubprocessExecutableRunner().run(args, timeout_seconds=90, max_output_bytes=limit)
    if result.returncode or not result.stdout or (not encoded and len(result.stdout) % 4):
        raise MediaValidationError()
    return result.stdout


def acoustid_fingerprint(path: Path, ffmpeg: str = "ffmpeg") -> str:
    raw = _decode(
        path,
        ("-f", "chromaprint", "-algorithm", "1", "-fp_format", "base64"),
        65536,
        ffmpeg,
        encoded=True,
    )
    if not re.fullmatch(rb"[A-Za-z0-9_-]{20,65536}", raw):
        raise MediaValidationError()
    return raw.decode("ascii")


def inspect_signal(path: Path, ffmpeg: str = "ffmpeg") -> SignalReview:
    raw = _decode(path, ("-f", "f32le"), 4 * MAX_SECONDS * RATE + 65536, ffmpeg)
    return analyze_samples(np.frombuffer(raw, dtype="<f4"))


def audience_windows(samples: Samples) -> tuple[int, int]:
    """Count sustained crowd-like sound at both ends, never infer an artist."""
    # Do not mistake a truncated decode or overlapping excerpts for two edges.
    if samples.ndim != 1 or not 24 * RATE <= samples.size < MAX_SECONDS * RATE:
        return (0, 0)

    def count(edge: Samples) -> int:
        # Twelve independent ~0.93 s windows, 20 short frames in each.
        x = edge[: 12 * 20 * 512].reshape(12, 20, 512).astype(np.float64)
        if not np.isfinite(x).all():
            return 0
        power = np.abs(np.fft.rfft(x * np.hanning(512), axis=-1)) ** 2 + 1e-14
        total = power[:, :, 2:232].sum(axis=(1, 2))
        mid = power[:, :, 25:185]  # 538-3984 Hz at RATE
        mean = mid.mean(axis=-1)
        level = 10 * np.log10(np.mean(x * x, axis=(1, 2)) + 1e-12)
        presence = 10 * np.log10(mid.sum(axis=(1, 2)) / total)
        bass = 10 * np.log10(power[:, :, 2:14].sum(axis=(1, 2)) / total)
        flatness = (10 * np.log10(np.exp(np.log(mid).mean(axis=-1)) / mean)).mean(axis=1)
        variation = (10 * np.log10(mean)).std(axis=1)
        # Loud, diffuse and sustained midrange with little bass. Reject isolated
        # transients, tonal passages, broadband hiss and quiet fade-outs.
        return int(
            np.count_nonzero(
                (level > -32)
                & (presence > -0.8)
                & (bass < -14)
                & (flatness > -8)
                & (variation < 2.5)
            )
        )

    return count(samples), count(samples[::-1])


def inspect_audience(path: Path, ffmpeg: str = "ffmpeg") -> tuple[int, int]:
    raw = _decode(path, ("-f", "f32le"), 4 * MAX_SECONDS * RATE + 65536, ffmpeg)
    return audience_windows(np.frombuffer(raw, dtype="<f4"))


def chromaprint(path: Path, ffmpeg: str = "ffmpeg") -> Words:
    raw = _decode(path, ("-f", "chromaprint", "-fp_format", "raw"), 65536, ffmpeg)
    return np.frombuffer(raw, dtype="<u4")


@dataclass(frozen=True)
class FragmentMatch:
    offset_words: int
    agreement: float
    weakest_third: float
    matched: bool


def match_fragment(full: Words, clip: Words) -> FragmentMatch | None:
    """Align the same Chromaprint algorithm at an unknown offset, ignoring file tags."""
    if not 125 <= clip.size <= full.size or np.unique(clip).size < 40:
        return None
    # Rank offsets cheaply, then verify every bit across three parts of the clip.
    windows = np.lib.stride_tricks.sliding_window_view(full, clip.size)
    stride = max(1, clip.size // 32)
    cost = np.bitwise_count(windows[:, ::stride] ^ clip[::stride]).sum(axis=1)
    count = min(8, cost.size)
    best = np.argpartition(cost, count - 1)[:count]
    errors = np.bitwise_count(windows[best] ^ clip)
    winner = int(errors.sum(axis=1).argmin())
    agreement = 1 - float(errors[winner].mean()) / 32
    weakest = min(1 - float(part.mean()) / 32 for part in np.array_split(errors[winner], 3))
    return FragmentMatch(
        int(best[winner]), agreement, weakest, agreement >= 0.85 and weakest >= 0.78
    )


def _echo(samples: Samples) -> tuple[float | None, float | None]:
    # The real cepstrum of a delayed copy has a narrow peak at the delay.
    # Require the same peak in many active, independent windows to suppress beats.
    size = 16384
    blocks = samples[: samples.size // size * size].reshape(-1, size)
    blocks = blocks[np.mean(blocks**2, axis=1) > 1e-6]
    if len(blocks) < 8:
        return None, None
    start, stop = round(0.050 * RATE), round(0.350 * RATE)
    peaks = np.zeros(stop - start, dtype=np.int32)
    window = np.hanning(size).astype(np.float32)
    for i in range(0, len(blocks), 32):
        spectrum = np.abs(np.fft.rfft(blocks[i : i + 32] * window))
        cepstrum = np.fft.irfft(np.log(np.maximum(spectrum, 1e-7)))[:, start:stop]
        threshold = np.maximum(0.045, 6 * cepstrum.std(axis=1, keepdims=True))
        peaks += (cepstrum > threshold).sum(axis=0).astype(np.int32)
    index = int(peaks.argmax())
    support = float(peaks[index] / len(blocks))
    delay = round((start + index) * 1000 / RATE, 2) if support >= 0.35 else None
    return delay, round(support, 4)


def analyze_samples(samples: Samples) -> SignalReview:
    """Screen for steady broadband background in pauses and persistent discrete echoes."""
    if (
        samples.ndim != 1
        or not RATE <= samples.size <= RATE * MAX_SECONDS
        or not np.isfinite(samples).all()
    ):
        raise ValueError("invalid PCM")
    # Eight adjacent ~58 ms frames. Digital silence cannot measure a noise floor.
    frame = 640
    size = frame * 8
    groups = samples[: samples.size // size * size].reshape(-1, 8, frame)
    level = 10 * np.log10(np.mean(groups**2, axis=2) + 1e-12)
    high = float(np.percentile(level, 90))
    mean = level.mean(axis=1)
    quiet = (mean > -85) & (mean < high - 16) & (np.ptp(level, axis=1) < 5)
    times = np.flatnonzero(quiet)
    floor = None
    noise = np.array([], dtype=np.intp)
    if len(times):
        # Include the bass and midrange. A decaying note can look like noise
        # in the high band alone even though almost all energy is tonal.
        power = (
            np.abs(np.fft.rfft(groups[quiet] * np.hanning(frame), axis=2))[:, :, 3:291] ** 2 + 1e-14
        )
        flatness = np.exp(np.log(power).mean(axis=2)) / power.mean(axis=2)
        broadband = np.median(flatness, axis=1) > 0.20
        noise = times[broadband & (mean[quiet] >= max(-50, high - 32))]
        floor = round(float(np.median(mean[quiet])), 2)
    delay, support = _echo(samples)
    reasons = []
    # Isolated cymbals and fades spread across the song are not steady background.
    clusters = np.array(
        [
            start
            for start, end in zip(noise[:-2], noise[2:], strict=True)
            if end - start <= 4 and np.ptp(mean[start : end + 1]) < 4
        ]
    )
    if len(clusters):
        reasons.append("steady_noise")
    if delay is not None:
        reasons.append("repeated_echo")
    seconds = size / RATE
    return SignalReview(
        round(samples.size / RATE, 3),
        round(len(times) * seconds, 3),
        floor,
        round(len(noise) * seconds, 3),
        round(float(clusters[0]) * seconds, 3) if len(clusters) else None,
        delay,
        support,
        tuple(reasons),
    )
