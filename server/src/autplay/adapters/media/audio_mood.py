"""Estimate activity and pulse from two short mono PCM excerpts."""

import sys
from array import array
from itertools import pairwise
from math import sqrt
from pathlib import Path
from statistics import median

from autplay.domain.vault import MediaValidationError
from autplay.ports.vault import ExecutableRunner


def rhythmic_pulse(levels: list[float]) -> tuple[float, float]:
    """Estimate a recurring beat from positive changes in the 20 ms RMS envelope."""
    floor = max(12.0, median(levels) * 0.15)
    onset = [
        max(0.0, min(2.0, (current - previous) / max(previous, floor)))
        for previous, current in pairwise(levels)
    ]
    mean = sum(onset) / len(onset)
    centered = [value - mean for value in onset]
    power = sum(value * value for value in centered)
    if power < 0.1:
        return 0.0, 0.0
    correlations = {
        lag: sum(a * b for a, b in zip(centered, centered[lag:], strict=False)) / power
        for lag in range(14, 53)
    }
    peaks = [
        lag
        for lag in range(15, 52)
        if correlations[lag - 1] <= correlations[lag] >= correlations[lag + 1]
    ]
    if not peaks:
        return 0.0, 0.0
    strongest = max(correlations[lag] for lag in peaks)
    if strongest <= 0:
        return 0.0, 0.0
    beat = next(lag for lag in peaks if correlations[lag] >= strongest * 0.85)
    return beat * 0.02, correlations[beat]


def excerpt_moods(pcm: bytes) -> set[str]:
    samples = array("h")
    if len(pcm) % 2:
        return set()
    samples.frombytes(pcm)
    if sys.byteorder != "little":
        samples.byteswap()
    levels, brightness = [], []
    # At 8 kHz, each 160-sample frame spans 20 ms.
    for offset in range(0, len(samples) - 159, 160):
        frame = samples[offset : offset + 160]
        power = sum(v * v for v in frame)
        levels.append(sqrt(power / 160))
        if power and levels[-1] >= 12:
            brightness.append(sqrt(sum((a - b) ** 2 for a, b in pairwise(frame)) / power))
    if len(brightness) < 200 or len(brightness) < len(levels) * 0.65:
        return set()
    floor = median(levels) * 0.18
    hits: list[int] = []
    for i in range(4, len(levels)):
        local = median(levels[i - 4 : i])
        if levels[i] > max(floor, local * 1.4) and (not hits or i - hits[-1] >= 7):
            hits.append(i)
    rate = len(hits) / (len(levels) * 0.02)
    edge = median(brightness)
    beat, regularity = rhythmic_pulse(levels)
    # A periodic pulse may be felt at half time. Fast syllables and isolated
    # drum fills also produce peaks, but have little sustained periodicity.
    fast_beat = 0.30 <= beat <= 0.54 and regularity >= 0.25
    moods = set()
    if rate >= 1.4 and edge >= 0.22 and regularity >= 0.16:
        moods.add("energy")
        if fast_beat:
            moods.add("running")

    gentle_pulse = regularity < 0.20 or beat >= 0.55 or rate <= 1.1
    sparse = rate <= 2.0 and edge <= 0.42 and gentle_pulse and not fast_beat
    # A slow pulse can underlie bright vocals. A warm, steady mid-tempo
    # arrangement can sound relaxed even when its beat supports running.
    slow = beat >= 0.70 and regularity >= 0.20 and rate <= 2.0 and edge <= 0.65
    warm = beat >= 0.48 and regularity >= 0.25 and edge <= 0.42
    if (sparse or slow or warm) and max(levels) > min(levels) * 1.25:
        moods.add("calm")
        if sparse and rate <= 0.45 and edge <= 0.16:
            moods.add("sleep")
        elif sparse and regularity >= 0.20 and beat >= 0.55:
            moods.add("focus")
        elif sparse and edge <= 0.30 and rate <= 1.1:
            moods.add("evening")
    return moods


def infer_moods(runner: ExecutableRunner, path: Path, duration_ms: int) -> tuple[str, ...]:
    if duration_ms < 20000:
        return ()
    agreed = None
    for fraction in (0.25, 0.65):
        start = (duration_ms / 1000 - 8) * fraction
        try:
            result = runner.run(
                [
                    "ffmpeg",
                    "-nostdin",
                    "-v",
                    "error",
                    "-protocol_whitelist",
                    "file,pipe",
                    "-ss",
                    str(round(start, 3)),
                    "-i",
                    str(path),
                    "-t",
                    "8",
                    "-map",
                    "0:a:0",
                    "-vn",
                    "-ac",
                    "1",
                    "-ar",
                    "8000",
                    "-f",
                    "s16le",
                    "pipe:1",
                ],
                timeout_seconds=12,
                max_output_bytes=140000,
            )
        except MediaValidationError:
            return ()
        if result.returncode or len(result.stdout) != 128000:
            return ()
        labels = excerpt_moods(result.stdout)
        agreed = labels if agreed is None else agreed & labels
        if not agreed:
            return ()
    return tuple(sorted(agreed or ()))
