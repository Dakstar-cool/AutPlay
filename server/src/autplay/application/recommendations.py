"""Deterministic CPU recommendation pipeline, replay, packs and evaluation."""

from __future__ import annotations

import math
from collections import Counter
from collections.abc import Callable, Iterable, Mapping, Sequence
from dataclasses import dataclass, replace
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from itertools import pairwise
from statistics import median
from time import perf_counter
from typing import Final, cast
from uuid import UUID

import rfc8785

from autplay.application.recommendation_selection import (
    rotate_opening,
    select_diverse_page,
    spread_continuation,
)
from autplay.domain.artist_affinity import liked_credit_weights
from autplay.domain.recommendations import (
    FAVORITES_PLAYBACK_SOURCE,
    MAX_PACK_BYTES,
    SHORT_TERM_EXPIRY_MS,
    SHORT_TERM_PRIMARY_MS,
    Candidate,
    CandidateContribution,
    ComponentVersionRef,
    HomeFeed,
    HomeSection,
    JsonValue,
    OfflinePack,
    PipelineDefinition,
    RankedRecommendation,
    RecommendationInputSnapshot,
    RecommendationNotFound,
    RecommendationQuery,
    RecommendationRequestTrace,
    RecommendationResponse,
    RecommendationSnapshotRef,
    RecommendationSurface,
    ReplayInputUnavailable,
    ScoredCandidate,
    SnapshotTrack,
)
from autplay.ports.recommendations import (
    AtomicRecommendationWriter,
    CandidateGenerator,
    CandidatePoolComposer,
    OfflinePackRepository,
    PreparedUserRepresentation,
    Ranker,
    RecommendationFilter,
    RecommendationSnapshotRepository,
    RecommendationTraceRepository,
    RecommendationVersionRegistry,
    Reranker,
    UserRepresentationProvider,
)

DEFAULT_PIPELINE_KEY: Final = "cpu-baseline"
DEFAULT_PIPELINE_VERSION: Final = "1"
RECOMMENDATION_MAX_SNAPSHOT_TRACKS: Final = 5_000
_COMPONENT_CONFIG_SHA256: Final = sha256(b"{}").hexdigest()
_SHORT_TERM_PEAK_BOOST: Final = 0.30
_SHORT_TERM_SOURCE: Final = "short_term_interest"
_STARTER_PRIOR_PLAYS: Final = 20
_STARTER_END_PLAYS: Final = 100
_ARTIST_LIKE_CEILING: Final = 0.20
_RELEASE_LIKE_CEILING: Final = 0.24
_RELATED_LIMIT: Final = 0.36
_LIKED_RELATED_SCALE: Final = 0.125
_LIKED_DRAW_SCALE: Final = 0.125
_ROTATION_LIKED_SCALE: Final = 0.40
_ROTATION_NEUTRAL_SCALE: Final = 0.60
_ROTATION_FRESHNESS_CAP: Final = 0.40
_ROTATION_FULL_EFFECT: Final = 0.20
_AUDIO_WEIGHT: Final = 0.20
_EXPLORATION_SCALE: Final = 0.5
_EXPLORATION_LIMIT: Final = 8.0
_SOURCE_REASON: Final = {
    "preferences": "LIKED_TRACK",
    "history": "LISTENING_HISTORY",
    "artist_release_metadata": "RELATED_ARTIST_RELEASE_METADATA",
    "related_likes": "RELATED_ARTIST_RELEASE_METADATA",
    "audio_similarity": "AUDIO_SIMILARITY",
    "freshness": "FRESH_CATALOG_ITEM",
    "exploration": "CONTROLLED_EXPLORATION",
    _SHORT_TERM_SOURCE: "RECENT_FAVORITES_PLAY",
}


@dataclass(frozen=True, slots=True)
class BaselineUserRepresentation:
    """Small non-model representation prepared once per request."""

    version: str
    liked_artists: dict[str, float]
    listened_artists: frozenset[str]
    liked_tokens: frozenset[str]


class BaselineUserRepresentationProvider:
    """Prepare explicit preference/history affinity without embeddings."""

    key = "baseline-user-representation"

    def __init__(self, version: str = "1") -> None:
        self.version = version

    def prepare(
        self, query: RecommendationQuery, snapshot: RecommendationInputSnapshot
    ) -> PreparedUserRepresentation:
        del query
        liked = tuple(
            track
            for track in snapshot.tracks
            if track.preference == "LIKED"
            and (self.version == "1" or (track.authorized and not track.excluded))
        )
        listened = tuple(track for track in snapshot.tracks if track.organic_play_count > 0)
        return BaselineUserRepresentation(
            version=self.version,
            liked_artists=(
                liked_credit_weights(snapshot.tracks, liked)
                if self.version in {"2", "3"}
                else dict.fromkeys((track.artist_key for track in liked), 1.0)
            ),
            listened_artists=frozenset(track.artist_key for track in listened),
            liked_tokens=frozenset(token for track in liked for token in track.metadata_tokens),
        )


class _BaseGenerator:
    version = "1"
    key = "base"

    def _batch(
        self,
        tracks: Iterable[tuple[SnapshotTrack, float, dict[str, JsonValue]]],
        limit: int,
        *,
        version: str | None = None,
    ) -> tuple[Candidate, ...]:
        ordered = sorted(tracks, key=lambda row: (-row[1], row[0].recording_id.hex))[:limit]
        return tuple(
            Candidate(
                track,
                (
                    CandidateContribution(
                        self.key,
                        version or self.version,
                        rank,
                        round(score, 8),
                        provenance,
                    ),
                ),
            )
            for rank, (track, score, provenance) in enumerate(ordered, 1)
        )


class PreferenceCandidateGenerator(_BaseGenerator):
    key = "preferences"

    def generate(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        representation: PreparedUserRepresentation,
        limit: int,
    ) -> Sequence[Candidate]:
        del query, representation
        return self._batch(
            (
                (track, 1.0 + 0.05 * min(track.play_count, 5), {"preference": "LIKE"})
                for track in snapshot.tracks
                if track.preference == "LIKED"
            ),
            limit,
        )


class RelatedLikesCandidateGenerator(_BaseGenerator):
    """Reward distinct sibling likes with diminishing returns."""

    key = "related_likes"

    def generate(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        representation: PreparedUserRepresentation,
        limit: int,
    ) -> Sequence[Candidate]:
        del query
        prepared = cast(BaselineUserRepresentation, representation)
        include_liked = snapshot.policy_version == "11"

        def rows() -> Iterable[tuple[SnapshotTrack, float, dict[str, JsonValue]]]:
            for track in snapshot.tracks:
                # The metadata generator already rewards a matching structured
                # credit in the current page. Avoid paying for that signal twice.
                liked = include_liked and track.preference == "LIKED"
                artist = track.other_artist_likes
                if not liked and track.artist_key in prepared.liked_artists:
                    artist = 0
                release = track.other_release_likes
                if (track.preference != "NEUTRAL" and not liked) or not (artist or release):
                    continue
                affinity = _ARTIST_LIKE_CEILING * artist / (artist + 3)
                affinity += _RELEASE_LIKE_CEILING * release / (release + 1)
                yield (
                    track,
                    min(affinity, _RELATED_LIMIT) * (_LIKED_RELATED_SCALE if liked else 1.0),
                    {
                        "artist_affinity": bool(artist),
                        "release_affinity": bool(release),
                    },
                )

        return self._batch(rows(), limit, version="2" if include_liked else "1")


class AudioSimilarityCandidateGenerator(_BaseGenerator):
    """Only positive audio evidence earns a bonus. Missing scores have no effect."""

    key = "audio_similarity"

    def generate(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        representation: PreparedUserRepresentation,
        limit: int,
    ) -> Sequence[Candidate]:
        del query, representation
        return self._batch(
            (
                (track, track.audio_similarity_ppm / 1_000_000, {"model": "QA167"})
                for track in snapshot.tracks
                if track.audio_similarity_ppm is not None and track.audio_similarity_ppm > 0
            ),
            limit,
        )


class ShortTermInterestCandidateGenerator(_BaseGenerator):
    key = _SHORT_TERM_SOURCE

    def generate(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        representation: PreparedUserRepresentation,
        limit: int,
    ) -> Sequence[Candidate]:
        del representation
        if query.surface is RecommendationSurface.OFFLINE_PACK:
            return ()
        rows: list[tuple[SnapshotTrack, float, dict[str, JsonValue]]] = []
        for track in snapshot.tracks:
            age = track.favorites_play_age_ms
            if age is None or not 0 <= age < SHORT_TERM_EXPIRY_MS:
                continue
            if age <= SHORT_TERM_PRIMARY_MS:
                strength = 1.0 - 0.5 * age / SHORT_TERM_PRIMARY_MS
            else:
                strength = (
                    0.5
                    * (SHORT_TERM_EXPIRY_MS - age)
                    / (SHORT_TERM_EXPIRY_MS - SHORT_TERM_PRIMARY_MS)
                )
            rows.append(
                (
                    track,
                    _SHORT_TERM_PEAK_BOOST * strength,
                    {
                        "playback_source": FAVORITES_PLAYBACK_SOURCE,
                    },
                )
            )
        return self._batch(rows, limit)


class HistoryCandidateGenerator(_BaseGenerator):
    key = "history"

    def generate(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        representation: PreparedUserRepresentation,
        limit: int,
    ) -> Sequence[Candidate]:
        del representation
        now_anchor = max((track.added_at_ms for track in snapshot.tracks), default=0)

        def rows() -> Iterable[tuple[SnapshotTrack, float, dict[str, JsonValue]]]:
            for track in snapshot.tracks:
                if track.organic_play_count <= 0:
                    continue
                age_days = (
                    365.0
                    if track.last_played_at_ms is None
                    else max(0.0, (now_anchor - track.last_played_at_ms) / 86_400_000)
                )
                forgotten = min(age_days / 180.0, 1.0)
                organic_weight = 0.9 if query.context == "GENERAL" else 0.8
                yield (
                    track,
                    organic_weight + 0.15 * forgotten,
                    {
                        "organic_play_count": track.organic_play_count,
                        "recommended_play_count_ignored_for_affinity": track.recommended_play_count,
                        "forgotten": forgotten >= 0.5,
                    },
                )

        return self._batch(rows(), limit)


class ArtistReleaseMetadataCandidateGenerator(_BaseGenerator):
    key = "artist_release_metadata"

    def generate(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        representation: PreparedUserRepresentation,
        limit: int,
    ) -> Sequence[Candidate]:
        del query
        prepared = cast(BaselineUserRepresentation, representation)

        if prepared.version == "3":
            # CPU 6 retires onboarding evidence as the account accumulates
            # independent listens. Changing the page or seed cannot revive it.
            plays = snapshot.owner_organic_play_count
            if plays is None:
                raise ReplayInputUnavailable
            prior = _STARTER_PRIOR_PLAYS / (_STARTER_PRIOR_PLAYS + plays)
            cold_start_factor = prior * max(0, _STARTER_END_PLAYS - plays) / _STARTER_END_PLAYS
        else:
            # Historical manifests use the original page-local decay.
            plays = sum(track.organic_play_count for track in snapshot.tracks)
            cold_start_factor = 20 / (20 + plays)

        def rows() -> Iterable[tuple[SnapshotTrack, float, dict[str, JsonValue]]]:
            for track in snapshot.tracks:
                starter = track.starter_artist_weight * 0.16 * cold_start_factor
                artist_match = prepared.liked_artists.get(track.artist_key, 0.0)
                history_artist = track.artist_key in prepared.listened_artists
                token_overlap = len(set(track.metadata_tokens) & prepared.liked_tokens)
                if not (artist_match or history_artist or token_overlap or starter):
                    continue
                score = (
                    0.55 + 0.3 * artist_match + 0.1 * history_artist + 0.02 * token_overlap
                    if artist_match or history_artist or token_overlap
                    else 0.0
                ) + starter
                yield (
                    track,
                    score,
                    {
                        "artist_affinity": bool(artist_match or history_artist or starter),
                        **(
                            {"artist_like_weight": artist_match}
                            if prepared.version in {"2", "3"}
                            else {}
                        ),
                        **(
                            {"starter_artist_weight": track.starter_artist_weight}
                            if starter
                            else {}
                        ),
                        "metadata_token_overlap": token_overlap,
                        "release_key": track.release_key,
                    },
                )

        return self._batch(rows(), limit, version=prepared.version)


class FreshnessCandidateGenerator(_BaseGenerator):
    key = "freshness"

    def generate(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        representation: PreparedUserRepresentation,
        limit: int,
    ) -> Sequence[Candidate]:
        del query
        prepared = cast(BaselineUserRepresentation, representation)
        affinity_artists = prepared.liked_artists.keys() | prepared.listened_artists
        newest_release = max(
            (track.release_date_ordinal or 0 for track in snapshot.tracks), default=0
        )

        def rows() -> Iterable[tuple[SnapshotTrack, float, dict[str, JsonValue]]]:
            for track in snapshot.tracks:
                known_artist = track.artist_key in affinity_artists
                if affinity_artists and not known_artist:
                    continue
                age = newest_release - (track.release_date_ordinal or 0)
                recency = max(0.0, 1.0 - age / 730.0) if newest_release else 1.0
                weight = prepared.liked_artists.get(track.artist_key, 1.0)
                if track.artist_key in prepared.listened_artists:
                    weight = 1.0
                yield (
                    track,
                    (0.4 + 0.6 * recency) * weight,
                    {
                        "release_date_ordinal": track.release_date_ordinal,
                        "artist_affinity": known_artist,
                        "cold_start_fallback": not affinity_artists,
                    },
                )

        return self._batch(rows(), limit, version=prepared.version)


class ExplorationCandidateGenerator(_BaseGenerator):
    key = "exploration"

    def generate(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        representation: PreparedUserRepresentation,
        limit: int,
    ) -> Sequence[Candidate]:
        del representation

        def score(track: SnapshotTrack) -> float:
            digest = sha256(f"{query.seed}:{track.recording_id}".encode()).digest()
            return int.from_bytes(digest[:8], "big") / float(2**64 - 1)

        return self._batch(
            (
                (
                    track,
                    score(track),
                    {"seeded": True, "previously_unplayed": track.play_count == 0},
                )
                for track in snapshot.tracks
                if track.preference != "LIKED" or query.exploration > 0
            ),
            limit,
        )


class DeterministicCandidatePoolComposer:
    """Deduplicate by Recording and preserve every contribution in source order."""

    def compose(self, batches: Sequence[Sequence[Candidate]]) -> Sequence[Candidate]:
        tracks: dict[UUID, SnapshotTrack] = {}
        contributions: dict[UUID, list[CandidateContribution]] = {}
        for batch in batches:
            for candidate in batch:
                tracks.setdefault(candidate.recording_id, candidate.track)
                contributions.setdefault(candidate.recording_id, []).extend(candidate.contributions)
        return tuple(
            Candidate(tracks[recording_id], tuple(contributions[recording_id]))
            for recording_id in sorted(tracks, key=lambda value: value.hex)
        )


class MandatoryRecommendationFilter:
    """Fail closed for ACL, availability, identity, dislike and explicit exclusion."""

    _ONLINE_AVAILABILITY = frozenset({"LOCAL", "VAULT", "EXTERNAL"})
    _OFFLINE_AVAILABILITY = frozenset({"LOCAL"})

    def apply(
        self, query: RecommendationQuery, candidates: Sequence[Candidate]
    ) -> Sequence[Candidate]:
        allowed = (
            self._OFFLINE_AVAILABILITY
            if query.surface is RecommendationSurface.OFFLINE_PACK
            else self._ONLINE_AVAILABILITY
        )
        return tuple(
            candidate
            for candidate in candidates
            if candidate.track.authorized
            and candidate.track.availability in allowed
            and candidate.track.identity_status == "ACTIVE"
            and candidate.track.preference != "DISLIKED"
            and not candidate.track.excluded
        )


class OwnerVerifiedRecommendationFilter:
    """V2: owner-reviewed provisional audio is usable without global identity promotion.

    Offline packs are candidate rankings. Android intersects them with its local files;
    a server-side VAULT claim is deliberately never rewritten as LOCAL.
    """

    def apply(
        self, query: RecommendationQuery, candidates: Sequence[Candidate]
    ) -> Sequence[Candidate]:
        def eligible(track: SnapshotTrack) -> bool:
            owned_audio = (
                track.user_track_ref_id is not None
                and track.owner_identity_decision_id is not None
                and track.verified_audio_variant_id is not None
            )
            identity_ok = track.identity_status == "ACTIVE" or (
                track.identity_status == "PROVISIONAL" and owned_audio
            )
            availability_ok = track.availability in {"LOCAL", "VAULT", "EXTERNAL"}
            if query.surface is RecommendationSurface.OFFLINE_PACK:
                availability_ok = track.availability == "LOCAL" or (
                    track.availability == "VAULT" and owned_audio
                )
            return (
                track.authorized
                and identity_ok
                and availability_ok
                and track.preference != "DISLIKED"
                and not track.excluded
            )

        return tuple(candidate for candidate in candidates if eligible(candidate.track))


class DeterministicHeuristicRanker:
    """Score source evidence without interpreting the result as probability."""

    key = "deterministic-heuristic-ranker"
    version = "1"
    _WEIGHTS: Final = {
        "preferences": 1.0,
        "related_likes": 1.0,
        "audio_similarity": _AUDIO_WEIGHT,
        "history": 0.6,
        "artist_release_metadata": 0.8,
        "freshness": 0.5,
        "exploration": 0.35,
        _SHORT_TERM_SOURCE: 1.0,
    }

    def _source_weight(self, source_key: str) -> float:
        return self._WEIGHTS.get(source_key, 0.0)

    def score(
        self, query: RecommendationQuery, candidates: Sequence[Candidate]
    ) -> Sequence[ScoredCandidate]:
        results: list[ScoredCandidate] = []
        for candidate in candidates:
            total = 0.0
            reasons: list[str] = []
            for contribution in candidate.contributions:
                weight = self._source_weight(contribution.source_key)
                score = contribution.raw_score
                if contribution.source_key == "exploration":
                    weight *= query.exploration
                    if self.version in {"3", "4"} and candidate.track.preference == "LIKED":
                        scale = _ROTATION_LIKED_SCALE if self.version == "4" else _LIKED_DRAW_SCALE
                        weight = query.exploration * scale
                    if self.version in {"2", "3", "4"} and candidate.track.preference == "NEUTRAL":
                        # The deterministic uniform draw may round to exactly one.
                        # Keep the original ranking signal for explicit likes.
                        # Only discovery candidates need the wider spread.
                        score = min(-math.log(max(1.0 - score, 1e-12)), _EXPLORATION_LIMIT)
                        scale = (
                            _ROTATION_NEUTRAL_SCALE if self.version == "4" else _EXPLORATION_SCALE
                        )
                        weight = query.exploration * scale
                elif (
                    self.version == "4"
                    and contribution.source_key == "freshness"
                    and candidate.track.preference == "LIKED"
                    and score > _ROTATION_FRESHNESS_CAP
                ):
                    # The recency premium can otherwise outweigh every new draw.
                    # Keep lower scores intact and preserve exact zero-exploration replay.
                    blend = min(1.0, query.exploration / _ROTATION_FULL_EFFECT)
                    score -= blend * (score - _ROTATION_FRESHNESS_CAP)
                total += weight * score
                reason = _SOURCE_REASON.get(contribution.source_key)
                if reason is not None and reason not in reasons:
                    reasons.append(reason)
            repeat_penalty = min(candidate.track.play_count, 20) * 0.0125
            total -= repeat_penalty
            if repeat_penalty:
                reasons.append("REPEAT_SUPPRESSED")
            results.append(ScoredCandidate(candidate, round(total, 8), tuple(reasons)))
        return tuple(results)


class DiscoveryHeuristicRanker(DeterministicHeuristicRanker):
    """CPU 8 uses a capped exponential draw controlled by the request."""

    version = "2"


class AudioHeuristicRanker(DiscoveryHeuristicRanker):
    """CPU 9 keeps discovery for neutral tracks and reduces jitter among likes."""

    version = "3"


class RotationHeuristicRanker(AudioHeuristicRanker):
    """CPU 10 uses the same frozen evidence and rotates liked candidates more widely."""

    version = "4"


class DeterministicDiversityReranker:
    """Apply stable diversity/repeat caps with a seeded tie-break."""

    key = "deterministic-diversity-reranker"
    version = "1"

    def rerank(
        self,
        query: RecommendationQuery,
        candidates: Sequence[ScoredCandidate],
        *,
        limit: int,
        pipeline: PipelineDefinition,
    ) -> Sequence[RankedRecommendation]:
        ordered = sorted(
            candidates,
            key=lambda item: (
                -item.score,
                sha256(f"{query.seed}:{item.candidate.recording_id}".encode()).hexdigest(),
            ),
        )
        version = next((c.version for c in pipeline.components if c.kind == "reranker"), "1")
        if version in {"3", "4", "5"}:
            selected = select_diverse_page(ordered, limit=limit, pipeline=pipeline)
            if version in {"4", "5"} and query.exploration > 0:
                selected = rotate_opening(selected, seed=query.seed)
                if version == "5":
                    selected = spread_continuation(selected)
        else:
            selected = self._legacy_page(ordered, limit, pipeline)
        return tuple(
            RankedRecommendation(
                recording_id=item.candidate.recording_id,
                source_rank=rank,
                score=item.score,
                reason_code=item.reason_codes[0] if item.reason_codes else "BASELINE_AFFINITY",
                reason_codes=item.reason_codes or ("BASELINE_AFFINITY",),
                contributions=item.candidate.contributions,
                artist_key=item.candidate.track.artist_key,
                release_key=item.candidate.track.release_key,
            )
            for rank, item in enumerate(selected, 1)
        )

    @staticmethod
    def _legacy_page(
        ordered: Sequence[ScoredCandidate], limit: int, pipeline: PipelineDefinition
    ) -> list[ScoredCandidate]:
        group_performers = any(
            c.kind == "reranker" and c.version == "2" for c in pipeline.components
        )
        artist_counts: Counter[str] = Counter()
        release_counts: Counter[str] = Counter()
        selected: list[ScoredCandidate] = []
        for item in ordered:
            track = item.candidate.track
            artist = (track.diversity_artist_key if group_performers else None) or track.artist_key
            if artist_counts[artist] >= pipeline.max_artist_repeat:
                continue
            if track.release_key is not None and (
                release_counts[track.release_key] >= pipeline.max_release_repeat
            ):
                continue
            selected.append(item)
            artist_counts[artist] += 1
            if track.release_key is not None:
                release_counts[track.release_key] += 1
            if len(selected) == limit:
                break
        return selected


_BASELINE_VERSIONS = frozenset({"1", "2", "3", "4", "5", "6", "7", "8", "9", "10"})


def required_snapshot_policies(cpu_version: str) -> tuple[str, ...]:
    """Only newer baselines require an explicit set of compatible input schemas."""
    return {"7": ("8",), "8": ("9", "10"), "9": ("11",), "10": ("11",)}.get(cpu_version, ())


class StaticRecommendationVersionRegistry:
    """In-process resolver for one immutable, replaceable CPU pipeline."""

    def __init__(self, pipeline: PipelineDefinition | None = None) -> None:
        self._pipeline = pipeline or baseline_pipeline_definition()

    def resolve(self, pipeline_key: str, version: str | None = None) -> PipelineDefinition:
        if pipeline_key == self._pipeline.pipeline_key and version in {
            None,
            self._pipeline.version,
        }:
            return self._pipeline
        if (
            pipeline_key == DEFAULT_PIPELINE_KEY
            and version in _BASELINE_VERSIONS
            and self._pipeline.pipeline_key == DEFAULT_PIPELINE_KEY
        ):
            return baseline_pipeline_definition(version)
        if pipeline_key != self._pipeline.pipeline_key or (
            version is not None and version != self._pipeline.version
        ):
            raise ReplayInputUnavailable
        return self._pipeline


def baseline_pipeline_definition(version: str = "1") -> PipelineDefinition:
    """Return the immutable manifest identity for the initial CPU graph."""
    if version not in _BASELINE_VERSIONS:
        raise ValueError("unsupported recommendation pipeline version")
    budget = 1_000 if version == "1" else recommendation_snapshot_limit(version)
    credit_version = (
        "3" if version in {"6", "7", "8", "9", "10"} else "2" if version in {"3", "4", "5"} else "1"
    )
    diversity_version = "3" if version == "7" else "2" if version in {"5", "6"} else "1"
    if version in {"8", "9", "10"}:
        diversity_version = "4" if version == "8" else "5"
    filter_version = "1" if version == "1" else "2"
    component_specs: tuple[tuple[str, str, str], ...] = (
        ("preferences", "candidate_generator", "1"),
        ("history", "candidate_generator", "1"),
        ("artist_release_metadata", "candidate_generator", credit_version),
        ("freshness", "candidate_generator", credit_version),
        ("exploration", "candidate_generator", "1"),
        ("mandatory-filters", "filter", filter_version),
        (
            "deterministic-heuristic-ranker",
            "ranker",
            {"8": "2", "9": "3", "10": "4"}.get(version, "1"),
        ),
        ("deterministic-diversity-reranker", "reranker", diversity_version),
        ("baseline-user-representation", "representation", credit_version),
    )
    if version in {"4", "5", "6", "7", "8", "9", "10"}:
        component_specs += ((_SHORT_TERM_SOURCE, "candidate_generator", "1"),)
    if version == "8":
        component_specs += (("related_likes", "candidate_generator", "1"),)
    if version in {"9", "10"}:
        component_specs += (
            ("related_likes", "candidate_generator", "2"),
            ("audio_similarity", "candidate_generator", "1"),
        )
    short_term_config_sha256 = sha256(
        _canonical_bytes(
            {
                "source": FAVORITES_PLAYBACK_SOURCE,
                "peak_boost": _SHORT_TERM_PEAK_BOOST,
                "primary_ms": SHORT_TERM_PRIMARY_MS,
                "expiry_ms": SHORT_TERM_EXPIRY_MS,
                "decay": "piecewise_linear_half_at_primary",
            }
        )
    ).hexdigest()
    starter_config_sha256 = sha256(
        _canonical_bytes(
            {
                "count": "owner_organic_play_count",
                "prior_plays": _STARTER_PRIOR_PLAYS,
                "decay": "prior_share_times_linear_fade",
                "end_plays": _STARTER_END_PLAYS,
                "weight_scale": 0.16,
            }
        )
    ).hexdigest()
    diversity_config_sha256 = sha256(
        _canonical_bytes(
            {
                "liked_budget": "ceil(min(limit,20)/4)",
                "fill": "additional_likes_if_needed",
                "snapshot": "seeded_release_rotation_v8",
                "like_candidate_fraction": "1/16",
            }
        )
    ).hexdigest()
    discovery_configs: dict[str, dict[str, JsonValue]] = {
        "related_likes": {
            "source": "other_verified_likes_v9",
            "artist_ceiling": _ARTIST_LIKE_CEILING,
            "artist_prior": 3,
            "release_ceiling": _RELEASE_LIKE_CEILING,
            "release_prior": 1,
            "limit": _RELATED_LIMIT,
        },
        "deterministic-heuristic-ranker": {
            "exploration": "capped_exponential_for_neutral",
            "liked_exploration": "uniform_v1",
            "scale": _EXPLORATION_SCALE,
            "limit": _EXPLORATION_LIMIT,
        },
        "deterministic-diversity-reranker": {
            "page_policy": diversity_config_sha256,
            "window": 20,
            "different_artists": 7,
            "rotation": "seeded_like_spacing_rank_weighted",
        },
    }
    if version in {"9", "10"}:
        discovery_configs["audio_similarity"] = {
            "source": "qa167_other_songs_v11",
            "blend": [0.65, 0.35],
            "weight": _AUDIO_WEIGHT,
            "positive_only": True,
        }
        discovery_configs["related_likes"]["liked_scale"] = _LIKED_RELATED_SCALE
        discovery_configs["deterministic-heuristic-ranker"]["liked_exploration"] = _LIKED_DRAW_SCALE
        discovery_configs["deterministic-diversity-reranker"].update(
            {
                "page_policy": "independent_quarter_per_segment_v11",
                "continuation": "spaced_likes_preserve_lane_order",
                "snapshot": "audio_similarity_v11",
            }
        )
    if version == "10":
        discovery_configs["deterministic-heuristic-ranker"].update(
            {
                "liked_exploration": _ROTATION_LIKED_SCALE,
                "scale": _ROTATION_NEUTRAL_SCALE,
                "liked_freshness_cap": _ROTATION_FRESHNESS_CAP,
                "full_cap_at_exploration": _ROTATION_FULL_EFFECT,
            }
        )
    components = tuple(
        ComponentVersionRef(
            key,
            kind,
            component_version,
            sha256(
                _canonical_bytes(
                    {
                        "provisional": "owned_applied_user_review_and_verified_canonical_audio",
                        "offline": "local_or_owner_verified_vault_then_client_local_intersection",
                        "snapshot_cap": 1024,
                    }
                )
            ).hexdigest()
            if kind == "filter" and filter_version == "2"
            else short_term_config_sha256
            if key == _SHORT_TERM_SOURCE
            else starter_config_sha256
            if key == "artist_release_metadata" and component_version == "3"
            else diversity_config_sha256
            if kind == "reranker" and component_version == "3"
            else sha256(_canonical_bytes(discovery_configs[key])).hexdigest()
            if version in {"8", "9", "10"} and key in discovery_configs
            else _COMPONENT_CONFIG_SHA256,
        )
        for key, kind, component_version in component_specs
    )
    budgets = tuple(
        (key, budget) for key, kind, _ in component_specs if kind == "candidate_generator"
    )
    pipeline = PipelineDefinition(
        pipeline_key=DEFAULT_PIPELINE_KEY,
        version=version,
        implementation_revision=f"p11-cpu-v{version}",
        manifest_sha256="0" * 64,
        components=components,
        generator_budgets=budgets,
    )
    manifest = pipeline_manifest_document(pipeline)
    return PipelineDefinition(
        pipeline_key=pipeline.pipeline_key,
        version=pipeline.version,
        implementation_revision=pipeline.implementation_revision,
        manifest_sha256=sha256(_canonical_bytes(manifest)).hexdigest(),
        components=pipeline.components,
        generator_budgets=pipeline.generator_budgets,
        max_artist_repeat=pipeline.max_artist_repeat,
        max_release_repeat=pipeline.max_release_repeat,
        lifecycle_status=pipeline.lifecycle_status,
    )


def pipeline_manifest_document(pipeline: PipelineDefinition) -> dict[str, JsonValue]:
    """Serialize immutable component/config identities without routing state."""
    return {
        "pipeline_key": pipeline.pipeline_key,
        "version": pipeline.version,
        "implementation_revision": pipeline.implementation_revision,
        "request_schema_version": 1,
        "canonicalization_version": 1,
        "components": [
            {
                "key": component.key,
                "kind": component.kind,
                "version": component.version,
                "config_sha256": component.config_sha256,
            }
            for component in pipeline.components
        ],
        "generator_budgets": [[key, budget] for key, budget in pipeline.generator_budgets],
        "max_artist_repeat": pipeline.max_artist_repeat,
        "max_release_repeat": pipeline.max_release_repeat,
    }


def _excluded_recordings(
    query: RecommendationQuery, snapshot: RecommendationInputSnapshot
) -> set[UUID]:
    excluded = set(query.excluded_recording_ids)
    if query.unfamiliar_only:
        # A missing QA167 profile is not evidence of similarity. Keep this check
        # on frozen inputs so replay and external scorers respect the same choice.
        excluded.update(
            track.recording_id
            for track in snapshot.tracks
            if track.preference != "NEUTRAL"
            or track.excluded
            or track.play_count
            or track.last_played_at_ms is not None
            or (track.audio_similarity_ppm or 0) <= 0
        )
    return excluded


class RecommendationPipelineRunner:
    """Run configured pure stages in the only permitted order."""

    def __init__(
        self,
        generators: Sequence[CandidateGenerator] | None = None,
        *,
        composer: CandidatePoolComposer | None = None,
        mandatory_filter: RecommendationFilter | None = None,
        ranker: Ranker | None = None,
        reranker: Reranker | None = None,
        representation_provider: UserRepresentationProvider | None = None,
    ) -> None:
        configured = generators or (
            PreferenceCandidateGenerator(),
            HistoryCandidateGenerator(),
            ArtistReleaseMetadataCandidateGenerator(),
            FreshnessCandidateGenerator(),
            ExplorationCandidateGenerator(),
            ShortTermInterestCandidateGenerator(),
            RelatedLikesCandidateGenerator(),
            AudioSimilarityCandidateGenerator(),
        )
        self._generators = {generator.key: generator for generator in configured}
        self._composer = composer or DeterministicCandidatePoolComposer()
        self._filter = mandatory_filter
        self._ranker = ranker or DeterministicHeuristicRanker()
        self._discovery_ranker = ranker or DiscoveryHeuristicRanker()
        self._audio_ranker = ranker or AudioHeuristicRanker()
        self._rotation_ranker = ranker or RotationHeuristicRanker()
        self._reranker = reranker or DeterministicDiversityReranker()
        self._representation = representation_provider

    def _mandatory_filter(self, version: str) -> RecommendationFilter:
        if self._filter is not None:
            return self._filter
        if version in {"2", "3", "4", "5", "6", "7", "8", "9", "10", "11"}:
            return OwnerVerifiedRecommendationFilter()
        if version != "1":
            raise ReplayInputUnavailable
        return MandatoryRecommendationFilter()

    def run(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        pipeline: PipelineDefinition,
    ) -> tuple[RankedRecommendation, ...]:
        scored = self.candidate_pool(query, snapshot, pipeline)
        return self.rank(query, scored, pipeline)

    def rank(
        self,
        query: RecommendationQuery,
        scored: Sequence[ScoredCandidate],
        pipeline: PipelineDefinition,
    ) -> tuple[RankedRecommendation, ...]:
        """Rerank one already-generated pool without recomputing user state."""
        return tuple(self._reranker.rerank(query, scored, limit=query.limit, pipeline=pipeline))

    def filter_snapshot_tracks(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
    ) -> tuple[SnapshotTrack, ...]:
        """Apply the production mandatory filter to an external model's snapshot universe."""

        excluded = _excluded_recordings(query, snapshot)
        candidates = tuple(
            Candidate(track, ()) for track in snapshot.tracks if track.recording_id not in excluded
        )
        return tuple(
            candidate.track
            for candidate in self._mandatory_filter(snapshot.policy_version).apply(
                query, candidates
            )
        )

    def rank_external_scores(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        scores: Sequence[tuple[UUID, float]],
        pipeline: PipelineDefinition,
        *,
        source_key: str,
        source_version: str,
    ) -> tuple[RankedRecommendation, ...]:
        """Route external model scores through the same filter and diversity authority as P11."""

        recording_ids = tuple(recording_id for recording_id, _ in scores)
        if len(recording_ids) != len(set(recording_ids)):
            raise ValueError("external recommendation scores contain duplicate recordings")
        track_by_id = {track.recording_id: track for track in snapshot.tracks}
        if any(recording_id not in track_by_id for recording_id in recording_ids):
            raise ValueError("external recommendation score escapes the bound snapshot")
        candidates = tuple(
            Candidate(
                track_by_id[recording_id],
                (
                    CandidateContribution(
                        source_key,
                        source_version,
                        source_rank,
                        score,
                        {"shadow": True},
                    ),
                ),
            )
            for source_rank, (recording_id, score) in enumerate(scores, 1)
        )
        excluded = _excluded_recordings(query, snapshot)
        allowed = self._mandatory_filter(snapshot.policy_version).apply(
            query,
            tuple(candidate for candidate in candidates if candidate.recording_id not in excluded),
        )
        score_by_id = dict(scores)
        scored = tuple(
            ScoredCandidate(candidate, score_by_id[candidate.recording_id], ("SONA_SHADOW_SCORE",))
            for candidate in allowed
        )
        return self.rank(query, scored, pipeline)

    def candidate_pool(
        self,
        query: RecommendationQuery,
        snapshot: RecommendationInputSnapshot,
        pipeline: PipelineDefinition,
    ) -> tuple[ScoredCandidate, ...]:
        """Return the bounded scored union used by candidate evaluation metrics."""
        if (
            pipeline.pipeline_key == DEFAULT_PIPELINE_KEY
            and (policies := required_snapshot_policies(pipeline.version))
            and (
                snapshot.policy_version not in policies or snapshot.owner_organic_play_count is None
            )
        ):
            raise ReplayInputUnavailable
        provider = self._representation or BaselineUserRepresentationProvider(
            next(c.version for c in pipeline.components if c.kind == "representation")
        )
        representation = provider.prepare(query, snapshot)
        # Keep the full taste representation, but let each generator spend its budget on new tracks.
        excluded = _excluded_recordings(query, snapshot)
        candidate_snapshot = snapshot
        if excluded and (
            query.unfamiliar_only
            or (
                pipeline.pipeline_key == DEFAULT_PIPELINE_KEY
                and pipeline.version in {"5", "6", "7", "8", "9", "10"}
            )
        ):
            candidate_snapshot = replace(
                snapshot,
                tracks=tuple(
                    track for track in snapshot.tracks if track.recording_id not in excluded
                ),
            )
        batches: list[Sequence[Candidate]] = []
        for key, budget in pipeline.generator_budgets:
            generator = self._generators.get(key)
            if generator is None:
                raise ReplayInputUnavailable
            batches.append(generator.generate(query, candidate_snapshot, representation, budget))
        pool = self._composer.compose(batches)
        if excluded and candidate_snapshot is snapshot:
            pool = tuple(candidate for candidate in pool if candidate.recording_id not in excluded)
        filter_version = next(c.version for c in pipeline.components if c.kind == "filter")
        filtered = self._mandatory_filter(filter_version).apply(query, pool)
        version = next((c.version for c in pipeline.components if c.kind == "ranker"), "1")
        ranker = {
            "2": self._discovery_ranker,
            "3": self._audio_ranker,
            "4": self._rotation_ranker,
        }.get(version, self._ranker)
        scored = ranker.score(query, filtered)
        return tuple(
            sorted(
                scored,
                key=lambda item: (
                    -item.score,
                    sha256(f"{query.seed}:{item.candidate.recording_id}".encode()).hexdigest(),
                ),
            )
        )


class RecommendationService:
    """Application orchestration for serve, home, exact replay and algorithmic replay."""

    def __init__(
        self,
        *,
        snapshots: RecommendationSnapshotRepository,
        traces: RecommendationTraceRepository,
        registry: RecommendationVersionRegistry,
        ids: Callable[[], UUID],
        clock: Callable[[], datetime],
        runner: RecommendationPipelineRunner | None = None,
        packs: OfflinePackRepository | None = None,
        snapshot_retention: timedelta = timedelta(days=30),
        atomic_writer: AtomicRecommendationWriter | None = None,
        preview_snapshot: Callable[[UUID, datetime], RecommendationInputSnapshot] | None = None,
    ) -> None:
        self._snapshots = snapshots
        self._traces = traces
        self._registry = registry
        self._ids = ids
        self._clock = clock
        self._runner = runner or RecommendationPipelineRunner()
        self._packs = packs
        self._snapshot_retention = snapshot_retention
        self._atomic_writer = atomic_writer
        self._preview_snapshot = preview_snapshot

    def recommend(
        self,
        query: RecommendationQuery,
        *,
        pipeline_key: str = DEFAULT_PIPELINE_KEY,
        pipeline_version: str | None = None,
    ) -> RecommendationResponse:
        now = self._clock()
        pipeline = self._registry.resolve(pipeline_key, pipeline_version)
        include_short_term_interest = (
            query.surface is not RecommendationSurface.OFFLINE_PACK
            and any(component.key == _SHORT_TERM_SOURCE for component in pipeline.components)
        )
        if self._atomic_writer is not None:
            self._traces.ensure_pipeline(pipeline)
            request_id = self._ids()

            def serve(
                snapshot: RecommendationInputSnapshot,
            ) -> tuple[RecommendationResponse, tuple[ScoredCandidate, ...]]:
                scored = self._runner.candidate_pool(query, snapshot, pipeline)
                return self._serve(
                    query, pipeline, snapshot, request_id, now, persist=False, scored=scored
                ), scored

            return self._atomic_writer.serve_atomic(
                query,
                retained_until=now + self._snapshot_retention,
                include_short_term_interest=include_short_term_interest,
                serve=serve,
            )
        snapshot = self._snapshots.capture(
            query.user_id,
            retained_until=now + self._snapshot_retention,
            include_short_term_interest=include_short_term_interest,
            offline_pack=query.surface is RecommendationSurface.OFFLINE_PACK,
            excluded_recording_ids=query.excluded_recording_ids,
            unfamiliar_only=query.unfamiliar_only,
            seed=query.seed,
            page_size=query.limit,
        )
        return self._serve(query, pipeline, snapshot, self._ids(), now, persist=True)

    def shared_wave(
        self,
        owner: UUID,
        availability: Callable[[tuple[UUID, ...]], Mapping[UUID, bool]],
    ) -> tuple[tuple[UUID, bool], ...]:
        """Rank with the owner's full inputs, then expose only recipient-eligible recordings."""
        if self._preview_snapshot is None:
            raise ReplayInputUnavailable
        query = RecommendationQuery(owner, RecommendationSurface.RECOMMENDATIONS, limit=100)
        pipeline = self._registry.resolve(DEFAULT_PIPELINE_KEY)
        snapshot = self._preview_snapshot(owner, self._clock())
        scored = self._runner.candidate_pool(query, snapshot, pipeline)
        eligible = availability(tuple(item.candidate.recording_id for item in scored))
        ranked = self._runner.rank(
            query,
            tuple(item for item in scored if item.candidate.recording_id in eligible),
            pipeline,
        )
        return tuple((item.recording_id, eligible[item.recording_id]) for item in ranked)

    def exact_replay(self, user_id: UUID, request_id: UUID) -> RecommendationResponse:
        response = self._traces.exact(user_id, request_id)
        if response is None:
            raise RecommendationNotFound
        return response

    def algorithmic_replay(self, user_id: UUID, request_id: UUID) -> RecommendationResponse:
        trace = self._traces.request(user_id, request_id)
        if trace is None:
            raise RecommendationNotFound
        pipeline = self._registry.resolve(trace.pipeline.pipeline_key, trace.pipeline.version)
        if pipeline.manifest_sha256 != trace.pipeline.manifest_sha256:
            raise ReplayInputUnavailable
        snapshot = self._snapshots.load(user_id, trace.snapshot.snapshot_id)
        if snapshot is None or snapshot.reference != trace.snapshot:
            raise ReplayInputUnavailable
        return self._serve(
            trace.query,
            pipeline,
            snapshot,
            trace.recommendation_request_id,
            trace.created_at,
            persist=False,
        )

    def home(
        self,
        query: RecommendationQuery,
        *,
        pipeline_key: str = DEFAULT_PIPELINE_KEY,
        pipeline_version: str | None = None,
    ) -> HomeFeed:
        if query.surface is not RecommendationSurface.HOME:
            raise ValueError("home feed requires HOME surface")
        response = self.recommend(
            query, pipeline_key=pipeline_key, pipeline_version=pipeline_version
        )
        recent = tuple(
            item for item in response.items if "FRESH_CATALOG_ITEM" in item.reason_codes
        )[: min(10, query.limit)]
        recent_ids = {item.recording_id for item in recent}
        recommendations = tuple(
            item for item in response.items if item.recording_id not in recent_ids
        )
        sections: list[HomeSection] = []
        if recent:
            sections.append(HomeSection("recent_releases", "Recent releases", recent))
        sections.append(HomeSection("recommendations", "Recommendations", recommendations))
        return HomeFeed(response.request.recommendation_request_id, tuple(sections))

    def offline_pack(
        self,
        query: RecommendationQuery,
        *,
        device_id: UUID,
        ttl: timedelta = timedelta(days=7),
        pipeline_key: str = DEFAULT_PIPELINE_KEY,
        pipeline_version: str | None = None,
    ) -> OfflinePack:
        if query.surface is not RecommendationSurface.OFFLINE_PACK:
            raise ValueError("offline pack requires OFFLINE_PACK surface")
        if self._packs is None:
            raise RuntimeError("offline pack repository is unavailable")
        response = self.recommend(
            query, pipeline_key=pipeline_key, pipeline_version=pipeline_version
        )
        pack_id = self._ids()
        created_at = self._clock()
        expires_at = created_at + ttl
        document = offline_pack_document(
            pack_id=pack_id,
            device_id=device_id,
            response=response,
            created_at=created_at,
            expires_at=expires_at,
        )
        payload = _canonical_bytes(document)
        if len(payload) > MAX_PACK_BYTES:
            raise ValueError("offline pack is too large")
        digest = sha256(payload)
        self._packs.save(
            user_id=query.user_id,
            device_id=device_id,
            response=response,
            offline_pack_id=pack_id,
            payload=payload,
            payload_sha256=digest.digest(),
            created_at=created_at,
            expires_at=expires_at,
        )
        return OfflinePack(
            offline_pack_id=pack_id,
            recommendation_request_id=response.request.recommendation_request_id,
            payload_version=1,
            payload_encoding="RAW_JSON",
            payload=payload,
            payload_sha256=digest.hexdigest(),
            created_at=created_at,
            expires_at=expires_at,
        )

    def _serve(
        self,
        query: RecommendationQuery,
        pipeline: PipelineDefinition,
        snapshot: RecommendationInputSnapshot,
        request_id: UUID,
        created_at: datetime,
        *,
        persist: bool,
        scored: tuple[ScoredCandidate, ...] | None = None,
    ) -> RecommendationResponse:
        canonical_request = request_document(query, pipeline, snapshot.reference)
        request_sha256 = sha256(_canonical_bytes(canonical_request)).hexdigest()
        trace = RecommendationRequestTrace(
            request_id,
            query,
            pipeline,
            snapshot.reference,
            request_sha256,
            canonical_request,
            created_at,
        )
        items = (
            self._runner.run(query, snapshot, pipeline)
            if scored is None
            else self._runner.rank(query, scored, pipeline)
        )
        response = RecommendationResponse(trace, items)
        if persist:
            self._traces.ensure_pipeline(pipeline)
            self._traces.save(response)
        return response


def candidate_scores_document(scored: Sequence[ScoredCandidate]) -> list[JsonValue]:
    """Original CPU scores before diversity and truncation, in deterministic pool order."""
    return [
        {"recording_id": str(item.candidate.recording_id), "score": item.score} for item in scored
    ]


def request_document(
    query: RecommendationQuery,
    pipeline: PipelineDefinition,
    snapshot: RecommendationSnapshotRef,
) -> dict[str, JsonValue]:
    """Build the canonical request document hashed by serving and replay."""
    return {
        "schema_version": query.schema_version,
        "canonicalization_version": query.canonicalization_version,
        "user_id": str(query.user_id),
        "surface": query.surface.value,
        "context": query.context,
        "limit": query.limit,
        "exploration": query.exploration,
        "seed": query.seed,
        "shadow": query.shadow,
        **({"unfamiliar_only": True} if query.unfamiliar_only else {}),
        **(
            {"exclude_recording_ids": [str(item) for item in query.excluded_recording_ids]}
            if query.excluded_recording_ids
            else {}
        ),
        "pipeline": {
            "key": pipeline.pipeline_key,
            "version": pipeline.version,
            "manifest_sha256": pipeline.manifest_sha256,
        },
        "snapshot": {
            "snapshot_id": str(snapshot.snapshot_id),
            "input_snapshot_sha256": snapshot.input_snapshot_sha256,
            "interaction_watermark": snapshot.interaction_watermark,
            "catalog_snapshot": snapshot.catalog_snapshot,
            "availability_snapshot": snapshot.availability_snapshot,
            "policy_snapshot_sha256": snapshot.policy_snapshot_sha256,
        },
    }


def recommendation_snapshot_limit(policy_version: str) -> int:
    """Versioned capture bound; V2 freezes the complete Sona-sized universe."""
    if policy_version == "1":
        return RECOMMENDATION_MAX_SNAPSHOT_TRACKS
    if policy_version in {"2", "3", "4", "5", "6", "7", "8", "9", "10", "11"}:
        return 1024
    raise ValueError("unsupported recommendation snapshot policy")


def recommendation_input_snapshot_document(
    owner_user_id: UUID,
    *,
    interaction_watermark: int,
    tracks: tuple[SnapshotTrack, ...],
    policy_version: str = "1",
    owner_organic_play_count: int | None = None,
) -> dict[str, JsonValue]:
    """Build the exact canonical baseline snapshot document persisted by P11."""

    limit = recommendation_snapshot_limit(policy_version)
    if owner_organic_play_count is not None and (
        policy_version not in {"7", "8", "9", "10", "11"}
        or type(owner_organic_play_count) is not int
        or owner_organic_play_count < 0
    ):
        raise ValueError("invalid owner listening history")
    if interaction_watermark < 0 or len(tracks) > limit:
        raise ValueError("recommendation snapshot bounds are invalid")
    starter = any(track.starter_artist_weight for track in tracks)
    if policy_version in {"8", "9", "10", "11"}:
        if owner_organic_play_count is None:
            raise ValueError("missing owner listening history")
        selection_policy = {
            "8": "seeded_release_rotation_v8",
            "9": "related_likes_v9",
            "10": "balanced_liked_rotation_v10",
            "11": "audio_similarity_v11",
        }[policy_version]
    elif policy_version == "7":
        selection_policy = "balanced_library_v7"
        if starter:
            selection_policy = "starter_artist_then_" + selection_policy
    elif policy_version == "6":
        selection_policy = "artist_reserve_then_recent_added_v6"
        if starter:
            selection_policy = "starter_artist_then_" + selection_policy
    elif starter:
        selection_policy = f"starter_artist_then_recent_added_v{policy_version}"
    else:
        selection_policy = f"most_recent_added_then_recording_id_v{policy_version}"
    if any(track.favorites_play_age_ms is not None for track in tracks):
        selection_policy = "recent_favorites_then_" + selection_policy
    return {
        "schema_version": int(policy_version),
        "user_id": str(owner_user_id),
        "interaction_watermark": interaction_watermark,
        "selection_policy": selection_policy,
        **(
            {"owner_organic_play_count": owner_organic_play_count}
            if owner_organic_play_count is not None
            else {}
        ),
        "max_tracks": limit,
        "tracks": [
            recommendation_snapshot_track_document(
                track, related=policy_version in {"9", "10", "11"}, audio=policy_version == "11"
            )
            for track in tracks
        ],
    }


def recommendation_availability_snapshot_document(
    tracks: tuple[SnapshotTrack, ...],
) -> dict[str, JsonValue]:
    """Build the availability identity document bound to a baseline snapshot."""

    return {
        "tracks": [
            {
                "recording_id": str(track.recording_id),
                "availability": track.availability,
                "authorized": track.authorized,
                **_audio_evidence_document(track),
            }
            for track in tracks
        ]
    }


def recommendation_policy_snapshot_document(
    tracks: tuple[SnapshotTrack, ...],
) -> dict[str, JsonValue]:
    """Build the policy identity document bound to a baseline snapshot."""

    return {
        "tracks": [
            {
                "recording_id": str(track.recording_id),
                "identity_status": track.identity_status,
                "preference": track.preference,
                "excluded": track.excluded,
                **_owner_evidence_document(track),
            }
            for track in tracks
        ]
    }


def recommendation_snapshot_track_document(
    track: SnapshotTrack, *, related: bool = False, audio: bool = False
) -> dict[str, JsonValue]:
    """Serialize every persisted baseline snapshot track field."""

    return {
        "recording_id": str(track.recording_id),
        "user_track_ref_id": (
            None if track.user_track_ref_id is None else str(track.user_track_ref_id)
        ),
        "artist_key": track.artist_key,
        **(
            {
                "audio_profile": track.audio_profile,
                "audio_similarity_ppm": track.audio_similarity_ppm,
            }
            if audio
            else {}
        ),
        **(
            {
                "other_artist_likes": track.other_artist_likes,
                "other_release_likes": track.other_release_likes,
            }
            if related
            else {}
        ),
        **({"artist_acts": list(track.artist_acts)} if track.artist_acts else {}),
        **(
            {"diversity_artist_key": track.diversity_artist_key}
            if track.diversity_artist_key
            else {}
        ),
        **(
            {"favorites_play_age_ms": track.favorites_play_age_ms}
            if track.favorites_play_age_ms is not None
            else {}
        ),
        **(
            {"starter_artist_weight": track.starter_artist_weight}
            if track.starter_artist_weight
            else {}
        ),
        "release_key": track.release_key,
        "metadata_tokens": list(track.metadata_tokens),
        "availability": track.availability,
        "authorized": track.authorized,
        "identity_status": track.identity_status,
        "preference": track.preference,
        "excluded": track.excluded,
        "play_count": track.play_count,
        "organic_play_count": track.organic_play_count,
        "recommended_play_count": track.recommended_play_count,
        "last_played_at_ms": track.last_played_at_ms,
        "added_at_ms": track.added_at_ms,
        "release_date_ordinal": track.release_date_ordinal,
        **_owner_evidence_document(track),
        **_audio_evidence_document(track),
    }


def _owner_evidence_document(track: SnapshotTrack) -> dict[str, JsonValue]:
    return (
        {}
        if track.owner_identity_decision_id is None
        else {"owner_identity_decision_id": str(track.owner_identity_decision_id)}
    )


def _audio_evidence_document(track: SnapshotTrack) -> dict[str, JsonValue]:
    return (
        {}
        if track.verified_audio_variant_id is None
        else {"verified_audio_variant_id": str(track.verified_audio_variant_id)}
    )


def offline_pack_document(
    *,
    pack_id: UUID,
    device_id: UUID,
    response: RecommendationResponse,
    created_at: datetime,
    expires_at: datetime,
) -> dict[str, JsonValue]:
    """Build the single canonical RAW_JSON v1 Android/server pack contract."""
    trace = response.request
    request = trace.query
    return {
        "payload_version": 1,
        "offline_pack_id": str(pack_id),
        "recommendation_request_id": str(trace.recommendation_request_id),
        "user_id": str(request.user_id),
        "device_id": str(device_id),
        "pipeline": {
            "key": trace.pipeline.pipeline_key,
            "version": trace.pipeline.version,
            "manifest_sha256": trace.pipeline.manifest_sha256,
        },
        "input_snapshot_sha256": trace.snapshot.input_snapshot_sha256,
        "catalog_snapshot": trace.snapshot.catalog_snapshot,
        "availability_snapshot": trace.snapshot.availability_snapshot,
        "created_at_ms": _epoch_ms(created_at),
        "expires_at_ms": _epoch_ms(expires_at),
        "request": {
            "schema_version": request.schema_version,
            "canonicalization_version": request.canonicalization_version,
            "surface": request.surface.value,
            "context": request.context,
            "limit": request.limit,
            "exploration": request.exploration,
            "seed": request.seed,
            "shadow": request.shadow,
        },
        "items": [
            {
                "offline_pack_id": str(pack_id),
                "recording_id": str(item.recording_id),
                "source_rank": item.source_rank,
                "pack_position": position,
                "section": item.section,
                "score": item.score,
                "reason_code": item.reason_code,
                "reason_codes": list(item.reason_codes),
                "contributions": [_contribution_document(value) for value in item.contributions],
            }
            for position, item in enumerate(response.items, 1)
        ],
    }


def _contribution_document(value: CandidateContribution) -> dict[str, JsonValue]:
    return {
        "source_key": value.source_key,
        "source_version": value.source_version,
        "source_rank": value.source_rank,
        "raw_score": value.raw_score,
        "provenance": value.provenance,
    }


def _canonical_bytes(document: dict[str, JsonValue]) -> bytes:
    try:
        return rfc8785.dumps(document)
    except (rfc8785.CanonicalizationError, TypeError, ValueError) as error:
        raise ValueError("recommendation document cannot be canonicalized") from error


def _epoch_ms(value: datetime) -> int:
    if value.tzinfo is None:
        raise ValueError("timestamps must be timezone aware")
    return int(value.astimezone(UTC).timestamp() * 1000)


@dataclass(frozen=True, slots=True)
class EvaluationCase:
    """One immutable temporal-split evaluation case."""

    query: RecommendationQuery
    snapshot: RecommendationInputSnapshot
    relevant_recording_ids: frozenset[UUID]


@dataclass(frozen=True, slots=True)
class EvaluationDataset:
    """Versioned immutable fixture manifest for reproducible offline evaluation."""

    dataset_id: str
    dataset_version: str
    split_id: str
    snapshot_sha256: str
    event_schema_version: int
    code_revision: str
    environment: str
    catalog_recording_count: int
    cases: tuple[EvaluationCase, ...]


@dataclass(frozen=True, slots=True)
class EvaluationReport:
    """Reproducible baseline metrics and complete comparison manifest."""

    dataset_id: str
    dataset_version: str
    split_id: str
    snapshot_sha256: str
    event_schema_version: int
    pipeline_key: str
    pipeline_version: str
    pipeline_manifest_sha256: str
    code_revision: str
    environment: str
    component_versions: tuple[str, ...]
    component_config_sha256s: tuple[str, ...]
    seed: int
    k: int
    candidate_recall_at_100: float
    candidate_recall_at_500: float
    candidate_recall_at_1000: float
    precision: float
    recall: float
    ndcg: float
    mrr: float
    hit_rate: float
    coverage: float
    diversity: float
    novelty: float
    repeat_rate: float
    latency_p50_ms: float
    latency_p95_ms: float
    report_sha256: str


def validate_evaluation_catalog(
    catalog_recording_count: int, recording_ids: Iterable[UUID]
) -> None:
    """Coverage spans the union of snapshots, which can be a subset of the full catalog."""
    if type(catalog_recording_count) is not int or catalog_recording_count <= 0:
        raise ValueError("evaluation catalog count must be a positive integer")
    seen: set[UUID] = set()
    for recording_id in recording_ids:
        seen.add(recording_id)
        if len(seen) > catalog_recording_count:
            raise ValueError("evaluation catalog count is inconsistent with its snapshots")


class DeterministicOfflineEvaluator:
    """Run the serving pipeline on immutable cases and report fixed metrics."""

    def __init__(
        self,
        runner: RecommendationPipelineRunner,
        registry: RecommendationVersionRegistry,
        *,
        monotonic: Callable[[], float] = perf_counter,
    ) -> None:
        self._runner, self._registry, self._monotonic = runner, registry, monotonic

    def evaluate(self, dataset: EvaluationDataset, *, k: int = 10) -> EvaluationReport:
        if not dataset.cases or not 1 <= k <= 100:
            raise ValueError("evaluation dataset and k must be bounded")
        validate_evaluation_catalog(
            dataset.catalog_recording_count,
            (track.recording_id for case in dataset.cases for track in case.snapshot.tracks),
        )
        pipeline = self._registry.resolve(DEFAULT_PIPELINE_KEY, DEFAULT_PIPELINE_VERSION)
        precision_values: list[float] = []
        recall_values: list[float] = []
        ndcg_values: list[float] = []
        reciprocal_ranks: list[float] = []
        hits: list[float] = []
        diversities: list[float] = []
        novelties: list[float] = []
        repeats: list[float] = []
        latencies: list[float] = []
        covered: set[UUID] = set()
        candidate_recall_100: list[float] = []
        candidate_recall_500: list[float] = []
        candidate_recall_1000: list[float] = []
        for case in dataset.cases:
            started = self._monotonic()
            candidate_pool = self._runner.candidate_pool(case.query, case.snapshot, pipeline)
            ranked = self._runner.rank(case.query, candidate_pool, pipeline)[:k]
            latencies.append(max(0.0, (self._monotonic() - started) * 1000.0))
            candidate_ids = [item.candidate.recording_id for item in candidate_pool]
            candidate_recall_100.append(
                _candidate_recall(candidate_ids, case.relevant_recording_ids, 100)
            )
            candidate_recall_500.append(
                _candidate_recall(candidate_ids, case.relevant_recording_ids, 500)
            )
            candidate_recall_1000.append(
                _candidate_recall(candidate_ids, case.relevant_recording_ids, 1_000)
            )
            ids = [item.recording_id for item in ranked]
            covered.update(candidate_ids)
            relevant_positions = [
                index for index, value in enumerate(ids, 1) if value in case.relevant_recording_ids
            ]
            hit_count = len(relevant_positions)
            precision_values.append(hit_count / k)
            recall_values.append(
                0.0
                if not case.relevant_recording_ids
                else hit_count / len(case.relevant_recording_ids)
            )
            dcg = sum(1.0 / math.log2(position + 1) for position in relevant_positions)
            ideal = sum(
                1.0 / math.log2(position + 1)
                for position in range(1, min(len(case.relevant_recording_ids), k) + 1)
            )
            ndcg_values.append(0.0 if ideal == 0 else dcg / ideal)
            reciprocal_ranks.append(0.0 if not relevant_positions else 1.0 / relevant_positions[0])
            hits.append(1.0 if relevant_positions else 0.0)
            artists = [item.artist_key for item in ranked]
            diversities.append(0.0 if not artists else len(set(artists)) / len(artists))
            track_by_id = {track.recording_id: track for track in case.snapshot.tracks}
            novelties.append(
                0.0
                if not ids
                else sum(track_by_id[value].play_count == 0 for value in ids) / len(ids)
            )
            repeats.append(
                0.0
                if len(artists) < 2
                else sum(left == right for left, right in pairwise(artists)) / (len(artists) - 1)
            )
        coverage = len(covered) / dataset.catalog_recording_count
        values: dict[str, JsonValue] = {
            "dataset_id": dataset.dataset_id,
            "dataset_version": dataset.dataset_version,
            "split_id": dataset.split_id,
            "snapshot_sha256": dataset.snapshot_sha256,
            "event_schema_version": dataset.event_schema_version,
            "pipeline_key": pipeline.pipeline_key,
            "pipeline_version": pipeline.version,
            "pipeline_manifest_sha256": pipeline.manifest_sha256,
            "code_revision": dataset.code_revision,
            "environment": dataset.environment,
            "component_versions": [
                f"{component.kind}:{component.key}:{component.version}"
                for component in pipeline.components
            ],
            "component_config_sha256s": [
                component.config_sha256 for component in pipeline.components
            ],
            "seed": dataset.cases[0].query.seed,
            "k": k,
            "candidate_recall_at_100": _mean(candidate_recall_100),
            "candidate_recall_at_500": _mean(candidate_recall_500),
            "candidate_recall_at_1000": _mean(candidate_recall_1000),
            "precision": _mean(precision_values),
            "recall": _mean(recall_values),
            "ndcg": _mean(ndcg_values),
            "mrr": _mean(reciprocal_ranks),
            "hit_rate": _mean(hits),
            "coverage": coverage,
            "diversity": _mean(diversities),
            "novelty": _mean(novelties),
            "repeat_rate": _mean(repeats),
            "latency_p50_ms": round(median(latencies), 6),
            "latency_p95_ms": round(_percentile(latencies, 0.95), 6),
        }
        digest = sha256(_canonical_bytes(values)).hexdigest()
        return EvaluationReport(
            dataset_id=dataset.dataset_id,
            dataset_version=dataset.dataset_version,
            split_id=dataset.split_id,
            snapshot_sha256=dataset.snapshot_sha256,
            event_schema_version=dataset.event_schema_version,
            pipeline_key=pipeline.pipeline_key,
            pipeline_version=pipeline.version,
            pipeline_manifest_sha256=pipeline.manifest_sha256,
            code_revision=dataset.code_revision,
            environment=dataset.environment,
            component_versions=tuple(cast(list[str], values["component_versions"])),
            component_config_sha256s=tuple(cast(list[str], values["component_config_sha256s"])),
            seed=dataset.cases[0].query.seed,
            k=k,
            candidate_recall_at_100=_mean(candidate_recall_100),
            candidate_recall_at_500=_mean(candidate_recall_500),
            candidate_recall_at_1000=_mean(candidate_recall_1000),
            precision=_mean(precision_values),
            recall=_mean(recall_values),
            ndcg=_mean(ndcg_values),
            mrr=_mean(reciprocal_ranks),
            hit_rate=_mean(hits),
            coverage=coverage,
            diversity=_mean(diversities),
            novelty=_mean(novelties),
            repeat_rate=_mean(repeats),
            latency_p50_ms=round(median(latencies), 6),
            latency_p95_ms=round(_percentile(latencies, 0.95), 6),
            report_sha256=digest,
        )


def _mean(values: Sequence[float]) -> float:
    return round(sum(values) / len(values), 8)


def _percentile(values: Sequence[float], percentile: float) -> float:
    ordered = sorted(values)
    index = max(0, math.ceil(len(ordered) * percentile) - 1)
    return ordered[index]


def _candidate_recall(
    candidate_ids: Sequence[UUID], relevant_ids: frozenset[UUID], cutoff: int
) -> float:
    if not relevant_ids:
        return 0.0
    return len(set(candidate_ids[:cutoff]) & relevant_ids) / len(relevant_ids)


__all__ = (
    "DEFAULT_PIPELINE_KEY",
    "DEFAULT_PIPELINE_VERSION",
    "RECOMMENDATION_MAX_SNAPSHOT_TRACKS",
    "ArtistReleaseMetadataCandidateGenerator",
    "BaselineUserRepresentationProvider",
    "DeterministicCandidatePoolComposer",
    "DeterministicDiversityReranker",
    "DeterministicHeuristicRanker",
    "DeterministicOfflineEvaluator",
    "EvaluationCase",
    "EvaluationDataset",
    "EvaluationReport",
    "ExplorationCandidateGenerator",
    "FreshnessCandidateGenerator",
    "HistoryCandidateGenerator",
    "MandatoryRecommendationFilter",
    "PreferenceCandidateGenerator",
    "RecommendationPipelineRunner",
    "RecommendationService",
    "StaticRecommendationVersionRegistry",
    "baseline_pipeline_definition",
    "offline_pack_document",
    "pipeline_manifest_document",
    "recommendation_availability_snapshot_document",
    "recommendation_input_snapshot_document",
    "recommendation_policy_snapshot_document",
    "recommendation_snapshot_track_document",
    "request_document",
    "validate_evaluation_catalog",
)
