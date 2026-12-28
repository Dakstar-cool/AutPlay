"""Continuous ranking inside a single verified QA167 candidate pool."""

from __future__ import annotations

import math
from bisect import bisect_left, bisect_right
from dataclasses import dataclass

from autplay.application.mue_shadow import MusicShadow, MusicShadowPolicy


@dataclass(frozen=True, slots=True)
class WaveRecording:
    """Five-bit support masks for local tags, bound to the same audio as the scores."""

    music: MusicShadow
    artist_group: str
    support: tuple[tuple[str, int], ...] = ()


@dataclass(frozen=True, slots=True)
class WaveCandidate:
    audio_sha256: bytes
    artist_group: str
    score: float
    joint_fifths: int | None


def _percentiles(values: list[float]) -> list[float]:
    ordered = sorted(values)
    return [
        (bisect_left(ordered, x) + bisect_right(ordered, x)) / (2 * len(ordered)) for x in values
    ]


def _support(recording: WaveRecording, dense: tuple[str, ...]) -> int | None:
    masks = dict(recording.support)
    if len(masks) != len(recording.support) or any(
        type(bits) is not int or not 0 <= bits < 32 for bits in masks.values()
    ):
        raise ValueError("invalid local evidence")
    joint = 31
    for tag in dense:
        if tag not in masks:
            return None
        joint &= masks[tag]
    return joint.bit_count()


def rank_wave(
    policy: MusicShadowPolicy, wave: str, catalogue: tuple[WaveRecording, ...]
) -> tuple[WaveCandidate, ...]:
    """Rank one authorized snapshot. Percentiles use the full, pre-admission catalogue."""
    terms = dict(policy.terms).get(wave)
    if not terms:
        raise ValueError("unknown wave")
    dense = tuple(tag for tag in terms if not tag.startswith("g."))
    genre = tuple(tag for tag in terms if tag.startswith("g."))
    if not dense or len(genre) > 1:
        raise ValueError("expected music tags and at most one genre")
    identity = policy.identity
    seen: set[bytes] = set()
    strength: list[float] = []
    style: list[float] = []
    admitted: list[tuple[int, WaveRecording]] = []
    for index, track in enumerate(catalogue):
        result = track.music
        if result.policy_sha256 != identity:
            raise ValueError("mixed scoring policies")
        if result.audio_sha256 in seen or not track.artist_group.strip():
            raise ValueError("duplicate recording or missing artist group")
        seen.add(result.audio_sha256)
        scores = dict(result.scores)
        strength.append(math.prod(scores[key] for key in dense) ** (1 / len(dense)))
        if genre:
            style.append(scores[genre[0]])
        # Only projections returned by MusicShadowPolicy.compare enter the pool.
        if wave in result.candidate_waves:
            admitted.append((index, track))
    tags = _percentiles(strength)
    genres = _percentiles(style)

    def blended(i: int) -> float:
        return (45 * tags[i] + 20 * genres[i]) / 65 if genre else tags[i]

    admitted.sort(
        key=lambda pair: (-blended(pair[0]), -strength[pair[0]], pair[1].music.audio_sha256)
    )
    return tuple(
        WaveCandidate(
            track.music.audio_sha256, track.artist_group, blended(i), _support(track, dense)
        )
        for i, track in admitted
    )
