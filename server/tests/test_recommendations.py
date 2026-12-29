"""Pure P11 CPU pipeline, replay, pack and evaluator evidence."""

from __future__ import annotations

import json
import math
from collections.abc import Iterator
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid4

import pytest
from autplay.application.recommendation_affinity import freeze_related_likes
from autplay.application.recommendation_selection import balanced_library
from autplay.application.recommendations import (
    ArtistReleaseMetadataCandidateGenerator,
    BaselineUserRepresentationProvider,
    DeterministicOfflineEvaluator,
    EvaluationCase,
    EvaluationDataset,
    FreshnessCandidateGenerator,
    HistoryCandidateGenerator,
    RecommendationPipelineRunner,
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
    recommendation_input_snapshot_document,
    recommendation_policy_snapshot_document,
    recommendation_snapshot_track_document,
)
from autplay.domain.recommendations import (
    RecommendationInputSnapshot,
    RecommendationQuery,
    RecommendationRequestTrace,
    RecommendationResponse,
    RecommendationSnapshotRef,
    RecommendationSurface,
    ReplayInputUnavailable,
    SnapshotTrack,
)

NOW = datetime(2026, 8, 17, 12, tzinfo=UTC)
HASH_A = "a" * 64
HASH_B = "b" * 64


class _MemoryRuntime:
    def __init__(self, snapshot: RecommendationInputSnapshot) -> None:
        self.snapshot = snapshot
        self.responses: dict[UUID, RecommendationResponse] = {}

    def capture(
        self,
        user_id: UUID,
        *,
        retained_until: datetime,
        include_short_term_interest: bool = False,
        offline_pack: bool = False,
        excluded_recording_ids: tuple[UUID, ...] = (),
        unfamiliar_only: bool = False,
        seed: int = 0,
        page_size: int = 25,
    ) -> RecommendationInputSnapshot:
        assert user_id == self.snapshot.tracks[0].recording_id or self.snapshot.tracks == ()
        del retained_until
        return self.snapshot

    def load(self, user_id: UUID, snapshot_id: UUID) -> RecommendationInputSnapshot | None:
        del user_id
        return self.snapshot if self.snapshot.reference.snapshot_id == snapshot_id else None

    def ensure_pipeline(self, pipeline: object) -> None:
        del pipeline

    def save(self, response: RecommendationResponse, **values: object) -> None:
        assert not values
        self.responses[response.request.recommendation_request_id] = response

    def exact(self, user_id: UUID, request_id: UUID) -> RecommendationResponse | None:
        response = self.responses.get(request_id)
        return (
            response if response is not None and response.request.query.user_id == user_id else None
        )

    def request(self, user_id: UUID, request_id: UUID) -> RecommendationRequestTrace | None:
        response = self.exact(user_id, request_id)
        return None if response is None else response.request


class _MemoryPackRepository:
    def __init__(self) -> None:
        self.payloads: list[bytes] = []

    def save(
        self,
        *,
        user_id: UUID,
        device_id: UUID,
        response: RecommendationResponse,
        offline_pack_id: UUID,
        payload: bytes,
        payload_sha256: bytes,
        created_at: datetime,
        expires_at: datetime,
    ) -> None:
        del (
            user_id,
            device_id,
            response,
            offline_pack_id,
            payload_sha256,
            created_at,
            expires_at,
        )
        self.payloads.append(payload)


def _track(
    user_id: UUID,
    *,
    artist: str = "artist",
    release: str | None = None,
    availability: str = "LOCAL",
    authorized: bool = True,
    identity: str = "ACTIVE",
    preference: str = "NEUTRAL",
    excluded: bool = False,
    plays: int = 0,
    organic: int = 0,
    recommended: int = 0,
    has_ref: bool = True,
    added: int = 1_000,
) -> SnapshotTrack:
    return SnapshotTrack(
        recording_id=user_id,
        user_track_ref_id=uuid4() if has_ref else None,
        artist_key=artist,
        release_key=release,
        metadata_tokens=("STUDIO", "tag"),
        availability=availability,
        authorized=authorized,
        identity_status=identity,
        preference=preference,
        excluded=excluded,
        play_count=plays,
        organic_play_count=organic,
        recommended_play_count=recommended,
        last_played_at_ms=None if plays == 0 else 500,
        added_at_ms=added,
        release_date_ordinal=739_000,
    )


def test_v7_rotates_recent_favorites_within_the_like_budget_and_limits_large_imports() -> None:
    favorites = [
        replace(
            _track(UUID(int=i), artist=f"artist{i}", preference="LIKED"), favorites_play_age_ms=i
        )
        for i in range(1, 21)
    ]
    albums = [_track(UUID(int=i), artist="bulk", added=i) for i in range(40, 100)]
    singles = [_track(UUID(int=i), artist=str(i), added=0) for i in range(20, 40)]
    tracks = favorites + albums + singles
    heard: set[UUID] = set()
    for seed in range(20):
        chosen = balanced_library(tracks, seed=seed, page_size=8, limit=12)
        assert chosen == balanced_library(tracks[::-1], seed=seed, page_size=8, limit=12)
        assert len({t.artist_key for t in chosen}) == len(chosen) == 12
        likes = {t.recording_id for t in chosen if t.preference == "LIKED"}
        assert len(likes) == 2
        heard.update(likes)
    assert len(heard) > 10
    long_page = balanced_library(tracks, seed=19, page_size=50, limit=50)
    # This pool cannot fill a 50-song page under artist caps. Check the
    # ordinary large-library budget with enough different alternatives.
    many = [_track(UUID(int=i), artist=str(i)) for i in range(100, 200)]
    buffered = balanced_library(favorites + many, seed=19, page_size=50, limit=50)
    assert sum(t.preference == "LIKED" for t in buffered) == 5
    assert sum(t.preference == "LIKED" for t in long_page) > 5


def test_v7_refills_for_artist_and_album_caps_and_keeps_context_in_spare_slots() -> None:
    likes = [_track(UUID(int=i), artist=str(i), preference="LIKED") for i in range(1, 11)]
    album = [_track(UUID(int=i), artist=str(i), release="same") for i in range(11, 40)]
    bulk = [_track(UUID(int=i), artist="bulk") for i in range(40, 100)]
    waiting = frozenset(t.recording_id for t in likes[:2])
    chosen = balanced_library(likes + album + bulk, seed=5, page_size=10, limit=10, queued=waiting)
    assert sum(t.artist_key == "bulk" for t in chosen) == 2
    assert sum(t.release_key == "same" for t in chosen) == 1
    assert sum(t.preference == "LIKED" for t in chosen) == 7
    assert waiting.isdisjoint(t.recording_id for t in chosen)
    assert len(balanced_library(likes, seed=5, page_size=10, limit=10, queued=waiting)) == 10


def _snapshot(tracks: tuple[SnapshotTrack, ...]) -> RecommendationInputSnapshot:
    return RecommendationInputSnapshot(
        RecommendationSnapshotRef(uuid4(), HASH_A, 7, 11, HASH_B, HASH_A),
        tracks,
        NOW + timedelta(days=30),
    )


@pytest.mark.parametrize("weights", [(1.0,), (0.65, 0.35), (0.65, 0.2275, 0.1225)])
def test_like_credits_rank_solo_artists_in_billing_order(weights: tuple[float, ...]) -> None:
    acts = tuple(f"artist-{i}" for i in range(len(weights)))
    liked = replace(_track(uuid4(), artist="liked-credit", preference="LIKED"), artist_acts=acts)
    solos = tuple(replace(_track(uuid4(), artist=k), artist_acts=(k,)) for k in acts)
    ignored = replace(
        solos[-1],
        recording_id=uuid4(),
        artist_key="other-credit",
        preference="LIKED",
        excluded=True,
    )
    snapshot = _snapshot((liked, ignored, *reversed(solos)))
    query = replace(_query(uuid4()), exploration=0)
    runner = RecommendationPipelineRunner()
    ranked = runner.run(query, snapshot, baseline_pipeline_definition("3"))
    assert [r.recording_id for r in ranked] == [
        liked.recording_id,
        *(s.recording_id for s in solos),
    ]
    weighted = [
        next(c for c in item.contributions if c.source_key == "artist_release_metadata")
        for item in ranked[1:]
    ]
    assert [c.provenance["artist_like_weight"] for c in weighted] == pytest.approx(weights)
    assert all(c.source_version == "2" for c in weighted)
    legacy = runner.run(query, snapshot, baseline_pipeline_definition("2"))
    assert not any(
        c.source_key == "freshness"
        for item in legacy
        if item.recording_id != liked.recording_id
        for c in item.contributions
    )


def _query(user_id: UUID, *, limit: int = 10, seed: int = 42) -> RecommendationQuery:
    return RecommendationQuery(
        user_id,
        RecommendationSurface.RECOMMENDATIONS,
        limit=limit,
        seed=seed,
    )


@pytest.mark.parametrize(
    ("count", "factor"), [(0, 1.0), (20, 0.4), (80, 0.04), (100, 0.0), (127, 0.0)]
)
def test_cpu6_starter_decay_uses_the_frozen_account_history(count: int, factor: float) -> None:
    runner = RecommendationPipelineRunner()
    query = _query(uuid4())
    starter = replace(_track(uuid4(), artist="seed"), starter_artist_weight=4)
    other = _track(uuid4(), artist="other", plays=5, organic=5)
    pipeline = baseline_pipeline_definition("6")

    def score(value: RecommendationInputSnapshot, request: RecommendationQuery) -> float:
        return next(
            item.score
            for item in runner.run(request, value, pipeline)
            if item.recording_id == starter.recording_id
        )

    for tracks in ((starter,), (starter, other)):
        frozen = replace(_snapshot(tracks), policy_version="7", owner_organic_play_count=count)
        neutral = replace(frozen, tracks=(replace(starter, starter_artist_weight=0), *tracks[1:]))
        for request in (query, replace(query, excluded_recording_ids=(other.recording_id,))):
            assert score(frozen, request) - score(neutral, request) == pytest.approx(
                0.8 * 4 * 0.16 * factor
            )


def test_cpu6_neutral_songs_compete_again_without_removing_likes_or_breaking_replay() -> None:
    runner = RecommendationPipelineRunner()
    query = replace(_query(uuid4(), limit=20), exploration=0.2)
    tracks = tuple(
        replace(
            _track(UUID(int=i), artist=str(i), preference="LIKED" if i <= 5 else "NEUTRAL"),
            starter_artist_weight=4 if 6 <= i <= 35 else 0,
        )
        for i in range(1, 101)
    )
    old = replace(_snapshot(tracks), policy_version="7")
    mature = replace(old, owner_organic_play_count=127)
    current = baseline_pipeline_definition("6")
    legacy = baseline_pipeline_definition("5")
    assert current.manifest_sha256 != legacy.manifest_sha256
    with pytest.raises(ReplayInputUnavailable):
        runner.run(query, old, current)
    seen: set[int] = set()
    for seed in range(10):
        request = replace(query, seed=seed)
        previous = runner.run(request, old, legacy)
        assert runner.run(request, mature, legacy) == previous
        assert all(i.recording_id.int <= 35 for i in previous)
        items = runner.run(request, mature, current)
        assert {i.recording_id.int for i in items[:5]} == set(range(1, 6))
        seen.update(i.recording_id.int for i in items if i.recording_id.int > 35)
        assert len({i.artist_key for i in items}) == 20
    assert len(seen) > 30


def test_related_likes_ignore_self_and_separate_namesakes_and_compilations() -> None:
    liked = _track(uuid4(), artist="credit", release="edition", preference="LIKED")
    sibling = _track(uuid4(), artist="other-credit")
    compilation = _track(uuid4(), artist="namesake", release="edition")
    unknown = _track(uuid4(), artist="unmatched")
    likes = {
        liked.recording_id: ("credit", "edition"),
        uuid4(): ("credit", None),
        uuid4(): ("unmatched", None),
    }
    keys = {"credit": "act", "other-credit": "act", "namesake": "distinct"}
    frozen = freeze_related_likes((liked, sibling, compilation, unknown), likes, keys)
    assert [(t.other_artist_likes, t.other_release_likes) for t in frozen] == [
        (1, 0),
        (2, 0),
        (0, 1),
        (1, 0),
    ]
    assert recommendation_snapshot_track_document(liked) == recommendation_snapshot_track_document(
        frozen[0]
    )
    assert (
        recommendation_snapshot_track_document(frozen[0], related=True)["other_artist_likes"] == 1
    )
    with pytest.raises(ValueError):
        replace(unknown, other_release_likes=1)
    for bad in (-1, 2**31, True):
        with pytest.raises(ValueError):
            replace(liked, other_artist_likes=bad)


@pytest.mark.parametrize(
    ("artist", "release", "expected"),
    [(1, 0, 0.05), (0, 1, 0.12), (1, 1, 0.17), (3, 2, 0.26), (100, 100, 0.36)],
)
def test_cpu8_saturates_related_evidence_only_for_neutral_tracks(
    artist: int, release: int, expected: float
) -> None:
    runner = RecommendationPipelineRunner()
    query = replace(_query(uuid4()), exploration=0)
    original = _track(uuid4(), release="album")
    current = baseline_pipeline_definition("8")
    candidate = replace(original, other_artist_likes=artist, other_release_likes=release)
    page = replace(_snapshot((candidate,)), policy_version="9", owner_organic_play_count=0)
    (item,) = runner.run(query, page, current)
    (control,) = runner.run(query, replace(page, tracks=(original,)), current)
    assert item.score - control.score == pytest.approx(expected)
    assert "RELATED_ARTIST_RELEASE_METADATA" in item.reason_codes
    liked = replace(candidate, preference="LIKED")
    (favorite,) = runner.run(query, replace(page, tracks=(liked,)), current)
    assert all(c.source_key != "related_likes" for c in favorite.contributions)


def test_cpu8_does_not_double_count_structured_likes() -> None:
    liked = replace(_track(uuid4(), preference="LIKED"), artist_acts=("one",))
    sibling = replace(
        _track(uuid4(), artist="alternate", release="album"),
        artist_acts=("one",),
        other_artist_likes=1,
        other_release_likes=1,
    )
    page = replace(_snapshot((liked, sibling)), policy_version="9", owner_organic_play_count=0)
    items = RecommendationPipelineRunner().run(
        _query(uuid4()), page, baseline_pipeline_definition("8")
    )
    item = next(i for i in items if i.recording_id == sibling.recording_id)
    raw = {c.source_key: c.raw_score for c in item.contributions}
    assert raw["related_likes"] == pytest.approx(0.12)
    assert raw["artist_release_metadata"] > 0


@pytest.mark.parametrize("preference", ["LIKED", "NEUTRAL"])
def test_cpu9_affinity_audio_and_exploration_are_independently_bounded(preference: str) -> None:
    runner = RecommendationPipelineRunner()
    query = replace(_query(uuid4(), seed=32), exploration=0)
    track = _track(uuid4(), preference=preference, release="album")
    base = replace(_snapshot((track,)), policy_version="11", owner_organic_play_count=120)
    current = baseline_pipeline_definition("9")
    previous = baseline_pipeline_definition("8")
    assert (
        previous.manifest_sha256
        == "05c75a6b633fca36da9cd4d0aaffdb829d66a00a7117a2c2256cbf36254d5248"
    )
    legacy = replace(base, policy_version="10")
    with pytest.raises(ReplayInputUnavailable):
        runner.run(query, base, previous)
    with pytest.raises(ReplayInputUnavailable):
        runner.run(query, legacy, current)

    (original,) = runner.run(query, base, current)
    assert all(c.source_key != "related_likes" for c in original.contributions)
    sibling = replace(track, other_artist_likes=100, other_release_likes=100)
    (related,) = runner.run(query, replace(base, tracks=(sibling,)), current)
    assert related.score - original.score == pytest.approx(0.045 if preference == "LIKED" else 0.36)
    for ppm in (-1_000_000, 0, 250_000, 1_000_000):
        scored = replace(track, audio_profile=HASH_A, audio_similarity_ppm=ppm)
        (item,) = runner.run(query, replace(base, tracks=(scored,)), current)
        assert item.score - original.score == pytest.approx(max(0, ppm) * 0.2 / 1_000_000)
        assert ("AUDIO_SIMILARITY" in item.reason_codes) == (ppm > 0)

    varied = replace(query, exploration=0.2)
    (new,) = runner.run(varied, base, current)
    (old,) = runner.run(varied, legacy, previous)
    if preference == "LIKED":
        draw = next(c.raw_score for c in new.contributions if c.source_key == "exploration")
        assert new.score - original.score == pytest.approx(draw * 0.025, abs=1e-8)
        assert old.score - original.score == pytest.approx(draw * 0.07, abs=1e-8)
    else:
        assert new.score == old.score


def test_cpu10_rotates_competing_likes_without_changing_the_frozen_pool() -> None:
    runner = RecommendationPipelineRunner()
    old = baseline_pipeline_definition("9")
    current = baseline_pipeline_definition("10")
    assert old.manifest_sha256 == "bc2cafb578cbfef3fce410edf9c33c673ed6b2db145953dbf5b78b83b71d5c8a"
    assert old.generator_budgets == current.generator_budgets
    assert [c for c in old.components if c.kind != "ranker"] == [
        c for c in current.components if c.kind != "ranker"
    ]
    tracks = tuple(
        replace(
            _track(
                UUID(int=i),
                artist=str(i),
                release=str(i),
                preference="LIKED" if i <= 64 else "NEUTRAL",
            ),
            audio_profile=HASH_A,
            audio_similarity_ppm=400_000 if i <= 12 else 280_000,
            other_artist_likes=4 if i <= 12 else 1,
            other_release_likes=1 if i <= 12 else 0,
        )
        for i in range(1, 145)
    )
    page = replace(_snapshot(tracks), policy_version="11", owner_organic_play_count=120)
    request = replace(_query(uuid4(), limit=50), exploration=0)
    assert runner.run(request, page, old) == runner.run(request, page, current)
    with pytest.raises(ReplayInputUnavailable):
        runner.run(request, replace(page, policy_version="10"), current)
    heard: dict[str, set[UUID]] = {"9": set(), "10": set()}
    for seed in range(48):
        varied = replace(request, exploration=0.2, seed=seed)
        for pipeline in (old, current):
            result = runner.run(varied, page, pipeline)
            likes = [t.recording_id for t in result[:20] if t.recording_id.int <= 64]
            assert len(likes) == 5
            assert sum(t.recording_id.int <= 64 for t in result[20:]) == 8
            heard[pipeline.version].update(likes)
            if seed == 0:
                assert runner.run(varied, page, pipeline) == result
                assert runner.run(replace(varied, limit=20), page, pipeline) == result[:20]
    assert len(heard["9"]) <= 12
    assert len(heard["10"]) > len(heard["9"])


@pytest.mark.parametrize("exploration", [0.0, 0.1, 0.2, 1.0])
@pytest.mark.parametrize("preference", ["LIKED", "NEUTRAL"])
def test_cpu10_preserves_audio_and_tapers_only_the_liked_recency_premium(
    exploration: float, preference: str
) -> None:
    runner = RecommendationPipelineRunner()
    query = replace(_query(uuid4(), seed=32), exploration=exploration)
    new = replace(
        _track(UUID(int=100), preference=preference, release="r"),
        audio_similarity_ppm=800_000,
        audio_profile=HASH_A,
        other_release_likes=1,
    )
    old = replace(new, recording_id=UUID(int=101), release_date_ordinal=735_000)
    page = replace(_snapshot((new, old)), policy_version="11", owner_organic_play_count=120)
    for version in ("9", "10"):
        pipe = baseline_pipeline_definition(version)
        zero = runner.candidate_pool(replace(query, exploration=0), page, pipe)
        baseline = {x.candidate.recording_id: x.score for x in zero}
        assert baseline[new.recording_id] - baseline[old.recording_id] == pytest.approx(0.30)
        for item in runner.candidate_pool(query, page, pipe):
            t = item.candidate.track
            raw = {c.source_key: c.raw_score for c in item.candidate.contributions}
            assert raw["audio_similarity"] == 0.8
            draw = raw.get("exploration", 0.0)
            if preference == "LIKED":
                delta = exploration * draw * (0.4 if version == "10" else 0.125)
                if version == "10" and t.recording_id == new.recording_id:
                    delta -= 0.30 * min(1.0, exploration / 0.20)
            else:
                delta = (
                    exploration
                    * (0.60 if version == "10" else 0.50)
                    * min(8.0, -math.log(max(1 - draw, 1e-12)))
                )
            assert item.score - baseline[t.recording_id] == pytest.approx(delta, abs=1e-8)


def test_audio_snapshot_requires_one_profile_and_valid_quantized_scores() -> None:
    track = _track(uuid4())
    for ppm in (-1_000_001, 1_000_001, True, None):
        with pytest.raises(ValueError):
            replace(track, audio_similarity_ppm=ppm, audio_profile=HASH_A)
    for profile in (HASH_A[:-1], HASH_A.upper(), None):
        with pytest.raises(ValueError):
            replace(track, audio_similarity_ppm=0, audio_profile=profile)
    first = replace(track, audio_similarity_ppm=0, audio_profile=HASH_A)
    second = replace(first, recording_id=uuid4(), audio_profile=HASH_B)
    with pytest.raises(ValueError, match="mixed audio"):
        replace(_snapshot((first, second)), policy_version="11")
    assert "audio_profile" not in recommendation_snapshot_track_document(first, related=True)
    assert (
        recommendation_snapshot_track_document(first, related=True, audio=True)[
            "audio_similarity_ppm"
        ]
        == 0
    )


def test_cpu8_exploration_varies_neutral_scores_and_preserves_liked_competition() -> None:
    runner = RecommendationPipelineRunner()
    tracks = tuple(
        _track(UUID(int=i), artist=str(i), preference="LIKED" if i <= 64 else "NEUTRAL")
        for i in range(1, 120)
    )
    page = replace(_snapshot(tracks), policy_version="9", owner_organic_play_count=120)
    legacy = replace(page, policy_version="8")
    for seed in range(10):
        query = replace(_query(uuid4(), limit=20, seed=seed), exploration=0.2)
        old = runner.candidate_pool(query, legacy, baseline_pipeline_definition("7"))
        new = runner.candidate_pool(query, page, baseline_pipeline_definition("8"))
        assert [x for x in new if x.candidate.track.preference == "LIKED"] == [
            x for x in old if x.candidate.track.preference == "LIKED"
        ]
        assert max(x.score for x in new if x.candidate.track.preference == "NEUTRAL") > max(
            x.score for x in old if x.candidate.track.preference == "NEUTRAL"
        )


def test_cpu8_replay_and_zero_exploration_keep_the_original_score_order() -> None:
    runner = RecommendationPipelineRunner()
    current = baseline_pipeline_definition("8")
    previous = baseline_pipeline_definition("7")
    assert (
        previous.manifest_sha256
        == "c2ab9093928b878303f7b2b41991170662986304ad9a69cb654464668cdf78b1"
    )
    tracks = tuple(
        _track(UUID(int=i), artist=str(i), preference="LIKED" if i <= 5 else "NEUTRAL")
        for i in range(1, 70)
    )
    query = replace(_query(uuid4(), limit=50), exploration=0)
    page = replace(_snapshot(tracks), policy_version="9", owner_organic_play_count=120)
    legacy = replace(page, policy_version="8")
    assert runner.run(query, page, current) == runner.run(query, legacy, previous)
    for bad in (legacy, replace(page, owner_organic_play_count=None)):
        with pytest.raises(ReplayInputUnavailable):
            runner.run(query, bad, current)
    active = replace(query, exploration=0.2)
    ranked = runner.run(active, page, current)
    assert ranked == runner.run(active, replace(page, tracks=tracks[::-1]), current)
    assert [i.source_rank for i in ranked] == list(range(1, 51))
    assert 1 <= sum(i.recording_id.int <= 5 for i in ranked[:7]) <= 2
    assert sum(i.recording_id.int <= 5 for i in ranked[:20]) == 5


def test_cpu7_expands_like_pool_without_rewriting_archived_ranking() -> None:
    runner = RecommendationPipelineRunner()
    query = _query(uuid4(), limit=50)
    tracks = tuple(
        _track(UUID(int=i), artist=str(i), preference="LIKED" if i <= 64 else "NEUTRAL")
        for i in range(1, 151)
    )
    old = replace(_snapshot(tracks), policy_version="7", owner_organic_play_count=150)
    new = replace(old, policy_version="8")
    current = baseline_pipeline_definition("7")
    registry = StaticRecommendationVersionRegistry(current)
    previous = registry.resolve("cpu-baseline", "6")
    assert previous.manifest_sha256 == (
        "2ae152d6e44ac318bae0a1e260e94cecdd17d9e52d60247a026d8c77843d16ce"
    )
    assert all(item.recording_id.int <= 64 for item in runner.run(query, old, previous))
    for bad in (old, replace(new, owner_organic_play_count=None)):
        with pytest.raises(ReplayInputUnavailable):
            runner.run(query, bad, current)
    scored = runner.candidate_pool(query, new, current)
    assert sum(item.candidate.track.preference == "LIKED" for item in scored) == 64
    page = runner.rank(query, scored, current)
    assert len(page) == 50
    assert sum(item.recording_id.int <= 64 for item in page) == 5
    queued = tuple(item.recording_id for item in page)
    more = runner.run(replace(query, excluded_recording_ids=queued), new, current)
    assert len(more) == 50 and not set(queued).intersection(item.recording_id for item in more)


def test_owner_history_count_is_bound_to_v7_and_distinguishes_zero_from_missing() -> None:
    owner = uuid4()
    old = recommendation_input_snapshot_document(
        owner, interaction_watermark=0, tracks=(), policy_version="7"
    )
    assert "owner_organic_play_count" not in old
    for count in (0, 1, 100):
        doc = recommendation_input_snapshot_document(
            owner,
            interaction_watermark=0,
            tracks=(),
            policy_version="7",
            owner_organic_play_count=count,
        )
        assert doc == {**old, "owner_organic_play_count": count}
    for policy, value in (("6", 1), ("7", -1), ("7", True)):
        with pytest.raises(ValueError, match="history"):
            recommendation_input_snapshot_document(
                owner,
                interaction_watermark=0,
                tracks=(),
                policy_version=policy,
                owner_organic_play_count=value,
            )


@pytest.mark.parametrize(
    ("age", "boost"),
    [(0, 0.30), (86_400_000, 0.15), (172_800_000, 0.075), (259_200_000, 0.0), (None, 0.0)],
)
def test_favorites_addition_decays_to_zero_and_stays_out_of_packs(
    age: int | None, boost: float
) -> None:
    track = replace(_track(uuid4(), preference="LIKED"), favorites_play_age_ms=age)
    snapshot = replace(_snapshot((track,)), policy_version="4")
    runner = RecommendationPipelineRunner()
    query = _query(uuid4())
    old = runner.run(query, snapshot, baseline_pipeline_definition("3"))[0]
    current = runner.run(query, snapshot, baseline_pipeline_definition("4"))[0]
    assert current.score - old.score == pytest.approx(boost)
    pack = runner.run(
        replace(query, surface=RecommendationSurface.OFFLINE_PACK),
        snapshot,
        baseline_pipeline_definition("4"),
    )[0]
    assert "RECENT_FAVORITES_PLAY" not in pack.reason_codes


@pytest.mark.parametrize("surface", list(RecommendationSurface))
def test_v2_owner_verified_provisional_audio_and_v1_replay(surface: RecommendationSurface) -> None:
    track = replace(
        _track(uuid4(), identity="PROVISIONAL", availability="VAULT"),
        owner_identity_decision_id=uuid4(),
        verified_audio_variant_id=uuid4(),
    )
    snapshot = replace(_snapshot((track,)), policy_version="2")
    query = replace(_query(uuid4()), surface=surface)
    runner = RecommendationPipelineRunner()
    assert runner.run(query, snapshot, baseline_pipeline_definition()) == ()
    ranked = runner.run(query, snapshot, baseline_pipeline_definition("2"))
    assert [item.recording_id for item in ranked] == [track.recording_id]
    assert runner.filter_snapshot_tracks(query, snapshot) == (track,)
    assert track.identity_status == "PROVISIONAL" and track.availability == "VAULT"
    registry = StaticRecommendationVersionRegistry(baseline_pipeline_definition("2"))
    assert registry.resolve("cpu-baseline", "1") == baseline_pipeline_definition()
    assert registry.resolve("cpu-baseline").version == "2"


@pytest.mark.parametrize(
    "change",
    [
        {"owner_identity_decision_id": None},
        {"verified_audio_variant_id": None},
        {"user_track_ref_id": None},
        {"authorized": False},
        {"identity_status": "MERGED"},
        {"identity_status": "DEPRECATED"},
        {"preference": "DISLIKED"},
        {"excluded": True},
        {"availability": "PENDING"},
        {"availability": "EXTERNAL"},
    ],
)
def test_v2_offline_owner_policy_fails_closed(change: dict[str, object]) -> None:
    track = replace(
        _track(uuid4(), identity="PROVISIONAL", availability="VAULT"),
        owner_identity_decision_id=uuid4(),
        verified_audio_variant_id=uuid4(),
    )
    # Parametrized malformed evidence must never produce an offline candidate.
    track = replace(track, **change)  # type: ignore[arg-type]
    snapshot = replace(_snapshot((track,)), policy_version="2")
    query = replace(_query(uuid4()), surface=RecommendationSurface.OFFLINE_PACK)
    runner = RecommendationPipelineRunner()
    assert runner.run(query, snapshot, baseline_pipeline_definition("2")) == ()
    assert runner.filter_snapshot_tracks(query, snapshot) == ()


def test_v2_snapshot_cap_and_owner_evidence_are_frozen_without_changing_v1() -> None:
    track = _track(uuid4())
    old = recommendation_input_snapshot_document(uuid4(), interaction_watermark=0, tracks=(track,))
    assert old["schema_version"] == 1 and old["max_tracks"] == 5000
    assert "owner_identity_decision_id" not in str(old)
    newer = recommendation_input_snapshot_document(
        uuid4(), interaction_watermark=0, tracks=(track,), policy_version="2"
    )
    assert newer["schema_version"] == 2 and newer["max_tracks"] == 1024
    reviewed = replace(track, owner_identity_decision_id=uuid4())
    assert recommendation_policy_snapshot_document((track,)) != (
        recommendation_policy_snapshot_document((reviewed,))
    )
    with pytest.raises(ValueError, match="bounds"):
        recommendation_input_snapshot_document(
            uuid4(), interaction_watermark=0, tracks=(track,) * 1025, policy_version="2"
        )


def test_cold_start_without_embedding_or_sequential_surfaces_authorized_non_library_track() -> None:
    recording_id = uuid4()
    snapshot = _snapshot((_track(recording_id, has_ref=False, availability="VAULT"),))
    ranked = RecommendationPipelineRunner().run(
        _query(recording_id), snapshot, baseline_pipeline_definition()
    )

    assert [item.recording_id for item in ranked] == [recording_id]
    assert "CONTROLLED_EXPLORATION" in ranked[0].reason_codes
    assert all(
        "sequential" not in component.key for component in baseline_pipeline_definition().components
    )


def test_mandatory_filters_fail_closed_for_every_disallowed_state() -> None:
    user_id = uuid4()
    tracks = (
        _track(uuid4(), availability="PENDING"),
        _track(uuid4(), authorized=False),
        _track(uuid4(), identity="MERGED"),
        _track(uuid4(), preference="DISLIKED"),
        _track(uuid4(), excluded=True),
    )
    ranked = RecommendationPipelineRunner().run(
        _query(user_id), _snapshot(tracks), baseline_pipeline_definition()
    )
    assert ranked == ()


def test_fixed_seed_snapshot_is_deterministic_and_dedupe_preserves_all_sources() -> None:
    user_id = uuid4()
    liked = _track(user_id, preference="LIKED", plays=3, organic=2, recommended=1)
    snapshot = _snapshot((liked, _track(uuid4(), artist="other")))
    runner = RecommendationPipelineRunner()
    pipeline = baseline_pipeline_definition()

    first = runner.run(_query(user_id), snapshot, pipeline)
    second = runner.run(_query(user_id), snapshot, pipeline)

    assert first == second
    liked_item = next(item for item in first if item.recording_id == user_id)
    assert {value.source_key for value in liked_item.contributions} >= {
        "preferences",
        "history",
        "artist_release_metadata",
        "freshness",
        "exploration",
    }


@pytest.mark.parametrize("conflicting_acl", [False, True])
def test_snapshot_rejects_duplicate_recordings_before_scoring(conflicting_acl: bool) -> None:
    track = _track(uuid4(), preference="LIKED", plays=3, organic=2)
    duplicate = replace(track, authorized=False) if conflicting_acl else track
    with pytest.raises(ValueError, match="snapshot contains duplicate recordings"):
        _snapshot((track, duplicate))


def test_diversity_caps_artist_and_release_repeats_deterministically() -> None:
    user_id = uuid4()
    tracks = tuple(
        _track(
            uuid4(),
            artist="same" if index < 5 else f"artist-{index}",
            release="one" if index < 4 else f"release-{index}",
            preference="LIKED",
        )
        for index in range(8)
    )
    ranked = RecommendationPipelineRunner().run(
        _query(user_id, limit=8), _snapshot(tracks), baseline_pipeline_definition()
    )

    assert sum(item.artist_key == "same" for item in ranked) <= 2
    assert sum(item.release_key == "one" for item in ranked) <= 1


def test_v5_caps_unstructured_credits_for_the_same_performer_without_changing_v4() -> None:
    user = uuid4()
    tracks = tuple(
        replace(
            _track(uuid4(), artist=f"credit-{index}", preference="LIKED"),
            diversity_artist_key="name:joji" if index < 6 else f"act-{index}",
        )
        for index in range(10)
    )
    runner = RecommendationPipelineRunner()
    query = _query(user, limit=10)
    snapshot = _snapshot(tracks)
    old = runner.run(query, snapshot, baseline_pipeline_definition("4"))
    new = runner.run(query, snapshot, baseline_pipeline_definition("5"))
    recordings = {track.recording_id for track in tracks[:6]}
    assert sum(item.recording_id in recordings for item in old) == 6
    assert sum(item.recording_id in recordings for item in new) == 2
    assert len(new) == 6


def test_single_artist_marathon_does_not_accumulate_baseline_artist_weight() -> None:
    query = replace(_query(uuid4(), limit=20), exploration=0)
    provider = BaselineUserRepresentationProvider("2")
    probe = _track(uuid4(), artist="joji")
    tracks = tuple(_track(uuid4(), artist="joji", plays=1, organic=1) for _ in range(30))
    others = tuple(_track(uuid4(), artist=f"other-{i}", preference="LIKED") for i in range(20))
    now = int(NOW.timestamp() * 1000)
    weights = []
    for spacing in (180_000, 86_400_000):
        history = tuple(
            replace(track, last_played_at_ms=now - i * spacing) for i, track in enumerate(tracks)
        )
        snapshot = _snapshot((probe, *history, *others))
        prepared = provider.prepare(query, snapshot)
        batch = ArtistReleaseMetadataCandidateGenerator().generate(query, snapshot, prepared, 100)
        candidate = next(item for item in batch if item.recording_id == probe.recording_id)
        weights.append(candidate.contributions[0].raw_score)
        ranked = RecommendationPipelineRunner().run(
            query, snapshot, baseline_pipeline_definition("5")
        )
        assert sum(item.artist_key == "joji" for item in ranked) <= 2
    assert weights == pytest.approx([0.69, 0.69])


def test_v5_marathon_matches_daily_listens_on_an_unplayed_song_and_in_the_top_twenty() -> None:
    runner = RecommendationPipelineRunner()
    pipeline = baseline_pipeline_definition("5")
    query = _query(UUID(int=1), limit=50)
    cutoff = int(NOW.timestamp() * 1000)
    duration = 180_000
    day = 86_400_000
    added = cutoff - 31 * day
    probe = _track(UUID(int=2), artist="solo", added=added)
    songs = tuple(
        _track(UUID(int=100 + i), artist=probe.artist_key, added=added) for i in range(30)
    )
    # A single unrelated like keeps cold start out of the comparison and anchors history age.
    liked = _track(UUID(int=3), artist="favorite", preference="LIKED", added=cutoff)
    others = tuple(_track(UUID(int=200 + i), artist=f"other-{i}", added=added) for i in range(60))
    baseline = replace(_snapshot((probe, liked, *others, *songs)), policy_version="5")

    def history(
        count: int, interval: int, *, recommended: bool = False
    ) -> RecommendationInputSnapshot:
        # The snapshot stores each recording's last start, not a session or its launch screen.
        heard = tuple(
            replace(
                song,
                play_count=1,
                organic_play_count=int(not recommended),
                recommended_play_count=int(recommended),
                last_played_at_ms=cutoff - duration - i * interval,
            )
            for i, song in enumerate(songs[:count])
        )
        return replace(baseline, tracks=(probe, liked, *others, *heard, *songs[count:]))

    def scores(snapshot: RecommendationInputSnapshot) -> dict[UUID, float]:
        pool = runner.candidate_pool(replace(query, exploration=0), snapshot, pipeline)
        return {row.candidate.recording_id: row.score for row in pool}

    marathon = history(30, duration)
    daily = history(30, day)
    consecutive = scores(marathon)
    distributed = scores(daily)
    target = probe.recording_id
    before = scores(baseline)[target]
    after_one = scores(history(1, duration))[target]
    assert after_one > before
    assert scores(history(30, duration, recommended=True))[target] == pytest.approx(before)
    assert consecutive[target] == pytest.approx(after_one)
    assert distributed[target] == pytest.approx(after_one)
    # The histories must still be distinguishable on a recording actually played.
    oldest = songs[-1].recording_id
    assert distributed[oldest] > consecutive[oldest]

    for seed in range(10):
        for snapshot in (marathon, daily):
            ranked = runner.run(replace(query, seed=seed), snapshot, pipeline)
            assert len(ranked) == query.limit
            assert sum(item.artist_key == probe.artist_key for item in ranked[:20]) == 2


@pytest.mark.parametrize("familiar", [False, True])
def test_v5_neutral_discography_additions_keep_scores_and_artist_cap(familiar: bool) -> None:
    runner = RecommendationPipelineRunner()
    pipeline = baseline_pipeline_definition("5")
    query = _query(UUID(int=1), limit=50)
    now = int(NOW.timestamp() * 1000)
    earlier = now - 86_400_000
    # Keep both the latest addition and an unrelated like fixed across the two libraries.
    others = [_track(UUID(int=300 + i), artist=f"other-{i}", added=earlier) for i in range(60)]
    others[0] = replace(others[0], preference="LIKED", added_at_ms=now)
    songs = [
        _track(UUID(int=100 + i), artist="solo", release=str(i), added=earlier if i < 10 else now)
        for i in range(160)
    ]
    if familiar:
        songs[0] = replace(songs[0], preference="LIKED")
        songs[1] = replace(
            songs[1], play_count=1, organic_play_count=1, last_played_at_ms=now - 180_000
        )
    small = replace(_snapshot((*others, *songs[:10])), policy_version="5")
    large = replace(small, tracks=(*others, *songs))

    fixed = replace(query, exploration=0)
    before, after = (
        {row.candidate.recording_id: row for row in runner.candidate_pool(fixed, library, pipeline)}
        for library in (small, large)
    )
    assert (len(before), len(after)) == (70, 220)
    for recording_id, item in before.items():
        assert after[recording_id].score == pytest.approx(item.score)
    neutral = before[songs[9].recording_id].score
    for song in songs[10:]:
        item = after[song.recording_id]
        assert item.score == pytest.approx(neutral)
        sources = {c.source_key for c in item.candidate.contributions}
        assert sources.isdisjoint({"preferences", "history"})

    for seed in range(10):
        for library in (small, large):
            ranked = runner.run(replace(query, seed=seed), library, pipeline)
            assert len(ranked) == query.limit
            assert sum(item.artist_key == "solo" for item in ranked[:20]) <= 2


def test_recommended_only_history_is_not_treated_as_organic_affinity() -> None:
    recording_id = uuid4()
    track = _track(recording_id, plays=4, organic=0, recommended=4)
    batch = HistoryCandidateGenerator().generate(
        _query(recording_id),
        _snapshot((track,)),
        BaselineUserRepresentationProvider().prepare(_query(recording_id), _snapshot((track,))),
        10,
    )
    assert batch == ()


def test_fresh_releases_follow_artist_affinity_with_cold_start_fallback() -> None:
    user_id = uuid4()
    relevant = replace(
        _track(uuid4(), artist="liked-artist", preference="LIKED"),
        release_date_ordinal=738_900,
    )
    unrelated_newer = replace(
        _track(uuid4(), artist="unrelated"),
        release_date_ordinal=739_100,
    )
    snapshot = _snapshot((relevant, unrelated_newer))
    query = _query(user_id)
    representation = BaselineUserRepresentationProvider().prepare(query, snapshot)

    batch = FreshnessCandidateGenerator().generate(query, snapshot, representation, 10)

    assert [candidate.track.recording_id for candidate in batch] == [relevant.recording_id]

    cold_snapshot = _snapshot((replace(relevant, preference="NEUTRAL"), unrelated_newer))
    cold_representation = BaselineUserRepresentationProvider().prepare(query, cold_snapshot)
    cold_batch = FreshnessCandidateGenerator().generate(
        query, cold_snapshot, cold_representation, 10
    )
    assert {candidate.track.recording_id for candidate in cold_batch} == {
        relevant.recording_id,
        unrelated_newer.recording_id,
    }


def test_exact_and_algorithmic_replay_match_and_missing_retained_input_fails() -> None:
    user_id = uuid4()
    snapshot = _snapshot((_track(user_id, preference="LIKED"),))
    runtime = _MemoryRuntime(snapshot)
    ids = iter((uuid4(), uuid4()))
    service = RecommendationService(
        snapshots=runtime,
        traces=runtime,
        registry=StaticRecommendationVersionRegistry(),
        ids=lambda: next(ids),
        clock=lambda: NOW,
    )

    served = service.recommend(_query(user_id))
    assert service.exact_replay(user_id, served.request.recommendation_request_id) == served
    assert service.algorithmic_replay(user_id, served.request.recommendation_request_id) == served

    runtime.snapshot = _snapshot(snapshot.tracks)
    with pytest.raises(ReplayInputUnavailable):
        service.algorithmic_replay(user_id, served.request.recommendation_request_id)


def test_unfamiliar_wave_requires_positive_audio_match_and_replays_its_filtered_pool() -> None:
    def match(artist: str, ppm: int = 550_000) -> SnapshotTrack:
        return replace(
            _track(uuid4(), artist=artist), audio_profile=HASH_A, audio_similarity_ppm=ppm
        )

    liked = replace(match("artist"), preference="LIKED")
    new = match("artist")
    queued = match("queued")
    tracks = (
        liked,
        new,
        queued,
        replace(match("heard"), play_count=1, recommended_play_count=1),
        replace(match("veto"), excluded=True),
        replace(match("disliked"), preference="DISLIKED"),
        match("orthogonal", 0),
        match("negative", -500_000),
        _track(uuid4(), artist="unscored"),
    )
    snapshot = replace(_snapshot(tracks), policy_version="11", owner_organic_play_count=0)
    runtime = _MemoryRuntime(snapshot)
    pipeline = baseline_pipeline_definition("10")
    service = RecommendationService(
        snapshots=runtime,
        traces=runtime,
        registry=StaticRecommendationVersionRegistry(pipeline),
        ids=uuid4,
        clock=lambda: NOW,
    )
    ordinary = _query(liked.recording_id)
    query = replace(ordinary, unfamiliar_only=True, excluded_recording_ids=(queued.recording_id,))
    result = service.recommend(query)
    assert result.request.canonical_request["unfamiliar_only"] is True
    assert [item.recording_id for item in result.items] == [new.recording_id]
    assert "AUDIO_SIMILARITY" in result.items[0].reason_codes
    assert (
        service.algorithmic_replay(query.user_id, result.request.recommendation_request_id)
        == result
    )
    normal = service.recommend(ordinary)
    assert "unfamiliar_only" not in normal.request.canonical_request
    assert liked.recording_id in {item.recording_id for item in normal.items}

    runner = RecommendationPipelineRunner()
    assert runner.filter_snapshot_tracks(query, snapshot) == (new,)
    ranked = runner.rank_external_scores(
        query,
        snapshot,
        [(t.recording_id, 0.1) for t in tracks],
        pipeline,
        source_key="external",
        source_version="1",
    )
    assert [item.recording_id for item in ranked] == [new.recording_id]
    exhausted = replace(query, excluded_recording_ids=(queued.recording_id, new.recording_id))
    assert service.recommend(exhausted).items == ()


def test_continuation_excludes_recordings_before_diversity_without_losing_taste() -> None:
    user_id = uuid4()
    queued = _track(user_id, artist="liked", release="same-release", preference="LIKED")
    next_track = _track(uuid4(), artist="liked", release="same-release")
    snapshot = _snapshot((queued, next_track))
    runner = RecommendationPipelineRunner()
    pipeline = baseline_pipeline_definition()
    query = _query(user_id)
    first = runner.run(query, snapshot, pipeline)
    assert [row.recording_id for row in first] == [queued.recording_id]

    continuation = replace(query, excluded_recording_ids=(queued.recording_id,))
    result = runner.run(continuation, snapshot, pipeline)
    assert [row.recording_id for row in result] == [next_track.recording_id]
    assert "RELATED_ARTIST_RELEASE_METADATA" in result[0].reason_codes


def test_evaluation_report_is_reproducible_and_includes_candidate_metrics() -> None:
    user_id = uuid4()
    relevant = uuid4()
    snapshot = _snapshot((_track(relevant), _track(uuid4(), artist="other")))
    dataset = EvaluationDataset(
        dataset_id="fixture",
        dataset_version="1",
        split_id="temporal-1",
        snapshot_sha256=HASH_A,
        event_schema_version=1,
        code_revision="test",
        environment="cpu-fixture",
        catalog_recording_count=2,
        cases=(EvaluationCase(_query(user_id), snapshot, frozenset({relevant})),),
    )

    def timer() -> Iterator[float]:
        while True:
            yield 10.0
            yield 10.005

    ticks = timer()
    evaluator = DeterministicOfflineEvaluator(
        RecommendationPipelineRunner(),
        StaticRecommendationVersionRegistry(),
        monotonic=lambda: next(ticks),
    )
    first = evaluator.evaluate(dataset, k=2)
    second = evaluator.evaluate(dataset, k=2)

    assert first == second
    assert first.candidate_recall_at_100 == 1.0
    assert first.candidate_recall_at_500 == 1.0
    assert first.candidate_recall_at_1000 == 1.0
    assert first.latency_p95_ms == 5.0
    assert first.component_versions


def test_evaluation_coverage_uses_one_catalog_across_overlapping_snapshots() -> None:
    user_id = uuid4()
    common, left, right = uuid4(), uuid4(), uuid4()
    dataset = EvaluationDataset(
        dataset_id="overlap",
        dataset_version="1",
        split_id="temporal-1",
        snapshot_sha256=HASH_A,
        event_schema_version=1,
        code_revision="test",
        environment="cpu-fixture",
        catalog_recording_count=3,
        cases=tuple(
            EvaluationCase(
                _query(user_id),
                _snapshot((_track(common), _track(other, artist="other"))),
                frozenset({common}),
            )
            for other in (left, right)
        ),
    )
    evaluator = DeterministicOfflineEvaluator(
        RecommendationPipelineRunner(), StaticRecommendationVersionRegistry()
    )
    assert evaluator.evaluate(dataset, k=1).coverage == 1.0
    assert evaluator.evaluate(replace(dataset, catalog_recording_count=4), k=1).coverage == 0.75
    # Each snapshot fits independently. Together they contain three distinct recordings.
    with pytest.raises(ValueError, match="catalog count"):
        evaluator.evaluate(replace(dataset, catalog_recording_count=2), k=1)


@pytest.mark.parametrize("count", (True, 0, -1, 1.0))
def test_evaluation_rejects_invalid_catalog_count(count: int) -> None:
    track = _track(uuid4())
    case = EvaluationCase(_query(uuid4()), _snapshot((track,)), frozenset({track.recording_id}))
    dataset = EvaluationDataset("fixture", "1", "split", HASH_A, 1, "test", "cpu", count, (case,))
    evaluator = DeterministicOfflineEvaluator(
        RecommendationPipelineRunner(), StaticRecommendationVersionRegistry()
    )
    with pytest.raises(ValueError, match="catalog count"):
        evaluator.evaluate(dataset)


def test_offline_pack_contract_preserves_source_rank_and_rejects_tamper_version_expiry() -> None:
    user_id = uuid4()
    runtime = _MemoryRuntime(_snapshot((_track(user_id, preference="LIKED"),)))
    packs = _MemoryPackRepository()
    ids = iter((uuid4(), uuid4()))
    service = RecommendationService(
        snapshots=runtime,
        traces=runtime,
        registry=StaticRecommendationVersionRegistry(),
        ids=lambda: next(ids),
        clock=lambda: NOW,
        packs=packs,
    )
    pack = service.offline_pack(
        RecommendationQuery(user_id, RecommendationSurface.OFFLINE_PACK, seed=8),
        device_id=uuid4(),
    )
    document = json.loads(pack.payload)

    assert document["request"]["surface"] == "offline_pack"
    assert document["items"][0]["source_rank"] == 1
    assert document["items"][0]["pack_position"] == 1
    assert document["items"][0]["offline_pack_id"] == str(pack.offline_pack_id)
    assert packs.payloads == [pack.payload]
    with pytest.raises(ValueError, match="hash"):
        replace(pack, payload=b"tampered")
    with pytest.raises(ValueError, match="format"):
        replace(pack, payload_version=2)
    with pytest.raises(ValueError, match="expiry"):
        replace(pack, expires_at=pack.created_at)
