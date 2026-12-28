"""Read-only comparison of music tag decisions before any P12 publication.

This module has no writer, job, vector, registry or recommendation dependencies.
Only a caller holding verified variant and model identities can bind the inputs.
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass

from autplay.domain.enrichment import validate_tag_scores

type Scores = tuple[tuple[str, float], ...]
type Waves = tuple[tuple[str, tuple[str, ...]], ...]


def _digest(value: object) -> bytes:
    data = json.dumps(value, ensure_ascii=True, allow_nan=False, separators=(",", ":"))
    return hashlib.sha256(b"autplay.mue-shadow.v1\0" + data.encode()).digest()


def _scores(values: Scores) -> None:
    if (
        not values
        or not isinstance(values, tuple)
        or any(
            not isinstance(pair, tuple)
            or len(pair) != 2
            or not isinstance(pair[0], str)
            or not pair[0].strip()
            or type(pair[1]) not in (int, float)
            for pair in values
        )
    ):
        raise ValueError("invalid music scores")
    validate_tag_scores(values)


@dataclass(frozen=True, slots=True)
class MusicShadow:
    """A comparison within a single audio version and scoring profile."""

    audio_sha256: bytes
    policy_sha256: bytes
    scores: Scores
    tags: Scores
    waves: tuple[str, ...]
    candidate_waves: tuple[str, ...]

    @property
    def removed(self) -> tuple[str, ...]:
        return tuple(w for w in self.waves if w not in self.candidate_waves)


@dataclass(frozen=True, slots=True)
class MusicShadowPolicy:
    """Bind the head, optional wave filter, profile and complete ordered vocabulary."""

    model_sha256: bytes
    profile: str
    thresholds: Scores
    terms: Waves
    filter_sha256: bytes | None = None
    removable: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        _scores(self.thresholds)
        if (
            not isinstance(self.profile, str)
            or not self.profile.strip()
            or not self.terms
            or not isinstance(self.terms, tuple)
        ):
            raise ValueError("missing music policy")
        if type(self.model_sha256) is not bytes or len(self.model_sha256) != 32:
            raise ValueError("invalid music model")
        keys = set(dict(self.thresholds))
        names: set[str] = set()
        for term in self.terms:
            if not isinstance(term, tuple) or len(term) != 2:
                raise ValueError("invalid music wave")
            name, tags = term
            if (
                not isinstance(name, str)
                or not name.strip()
                or name in names
                or not isinstance(tags, tuple)
                or not tags
                or len(set(tags)) != len(tags)
                or not keys.issuperset(tags)
            ):
                raise ValueError("invalid music wave")
            names.add(name)
        if (
            not isinstance(self.removable, tuple)
            or len(set(self.removable)) != len(self.removable)
            or not names.issuperset(self.removable)
            or bool(self.removable) != (self.filter_sha256 is not None)
            or (
                self.filter_sha256 is not None
                and (type(self.filter_sha256) is not bytes or len(self.filter_sha256) != 32)
            )
        ):
            raise ValueError("invalid wave filter")

    @property
    def identity(self) -> bytes:
        return _digest(
            (
                self.model_sha256.hex(),
                self.profile,
                self.thresholds,
                self.terms,
                self.filter_sha256.hex() if self.filter_sha256 else None,
                self.removable,
            )
        )

    def compare(
        self,
        *,
        expected_audio_sha256: bytes,
        input_sha256: bytes,
        model_sha256: bytes,
        profile: str,
        scores: Scores,
        filter_sha256: bytes | None = None,
        removed: tuple[str, ...] = (),
    ) -> MusicShadow:
        """Recompute every base decision and restrict the filter to declared removals."""
        if (
            type(input_sha256) is not bytes
            or len(input_sha256) != 32
            or expected_audio_sha256 != input_sha256
            or model_sha256 != self.model_sha256
            or profile != self.profile
            or filter_sha256 != self.filter_sha256
        ):
            raise ValueError("music input mismatch")
        _scores(scores)
        if tuple(dict(scores)) != tuple(dict(self.thresholds)):
            raise ValueError("music vocabulary mismatch")
        tags = tuple(
            pair for pair, (_, cut) in zip(scores, self.thresholds, strict=True) if pair[1] >= cut
        )
        active = set(dict(tags))
        waves = tuple(name for name, keys in self.terms if active.issuperset(keys))
        if (
            not isinstance(removed, tuple)
            or len(removed) != len(set(removed))
            or not set(removed) <= set(waves).intersection(self.removable)
        ):
            raise ValueError("unexpected wave removal")
        return MusicShadow(
            input_sha256,
            self.identity,
            scores,
            tags,
            waves,
            tuple(name for name in waves if name not in removed),
        )
