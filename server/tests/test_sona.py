"""Sona-Lite request selection, hashing and shadow fail-closed evidence."""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from typing import Literal
from unittest.mock import Mock
from uuid import UUID

import pytest
from autplay.application.recommendations import baseline_pipeline_definition
from autplay.application.sona import (
    SonaShadowService,
    build_sona_inference_request,
    sona_shadow_pipeline_definition,
)
from autplay.application.sona_shadow import SonaShadowCoordinator, build_sona_shadow_evidence
from autplay.domain.adaptive_recommendations import (
    DimensionKind,
    OriginLane,
    TemporalDimension,
    TemporalEvidence,
    TemporalSignal,
    TimeClassification,
)
from autplay.domain.recommendations import (
    PipelineDefinition,
    RecommendationInputSnapshot,
    RecommendationQuery,
    RecommendationRequestTrace,
    RecommendationResponse,
    RecommendationSnapshotRef,
    RecommendationSurface,
    ReplayInputUnavailable,
    SnapshotTrack,
)
from autplay.domain.sona import (
    SonaGeneratedCandidate,
    SonaInferenceOutput,
    SonaInferenceRequest,
    SonaRankedCandidate,
    SonaSemanticId,
    SonaTemporalSnapshot,
)

OWNER = UUID("00000000-0000-7000-8000-000000000001")
OTHER = UUID("00000000-0000-7000-8000-000000000002")
BASELINE_ID = UUID("00000000-0000-7000-8000-000000000101")
TEMPORAL_ID = UUID("00000000-0000-7000-8000-000000000102")
DEVICE = UUID("00000000-0000-7000-8000-000000000201")
PROFILE = UUID("00000000-0000-7000-8000-000000000202")
TRACK_A = UUID("00000000-0000-7000-8000-000000000301")
TRACK_B = UUID("00000000-0000-7000-8000-000000000302")
CUTOFF_MS = 1_788_375_600_000
HASH = "a" * 64


def _track(recording_id: UUID, *, preference: str = "NONE") -> SnapshotTrack:
    return SnapshotTrack(
        recording_id=recording_id,
        user_track_ref_id=None,
        artist_key="artist",
        release_key=None,
        metadata_tokens=(),
        availability="VAULT",
        authorized=True,
        identity_status="ACTIVE",
        preference=preference,
        excluded=False,
        play_count=0,
        organic_play_count=0,
        recommended_play_count=0,
        last_played_at_ms=None,
        added_at_ms=CUTOFF_MS,
        release_date_ordinal=None,
    )


def _snapshot() -> RecommendationInputSnapshot:
    return RecommendationInputSnapshot(
        RecommendationSnapshotRef(BASELINE_ID, HASH, 10, 1, HASH, HASH),
        (_track(TRACK_B, preference="DISLIKED"), _track(TRACK_A)),
        datetime.now(UTC) + timedelta(days=1),
    )


def _event(index: int, recording_id: UUID = TRACK_A) -> TemporalEvidence:
    return TemporalEvidence(
        evidence_id=UUID(f"00000000-0000-7000-9000-{index:012x}"),
        source_event_id=UUID(f"00000000-0000-7000-8000-{index:012x}"),
        owner_user_id=OWNER,
        server_profile_id=PROFILE,
        device_id=DEVICE,
        device_sequence=index,
        server_sequence=index,
        source_event_type="LISTENING_EVENT_RECORDED",
        signal=TemporalSignal.FINALIZED_ORGANIC_LISTEN,
        derivation_key="BASE_LISTEN_V1",
        recording_id=recording_id,
        dimensions=(TemporalDimension(DimensionKind.CANONICAL_ARTIST_ID, "artist"),),
        occurred_at_ms=CUTOFF_MS - index * 1_000,
        received_at_ms=CUTOFF_MS - 500,
        effective_at_ms=CUTOFF_MS - index * 1_000,
        time_classification=TimeClassification.TRUSTED_EVENT_TIME,
        origin_lane=OriginLane.ORGANIC,
        signed_strength=0.5,
        quality_weight=1.0,
        excluded_from_taste=False,
        source_request_sha256=HASH,
    )


def test_sona_request_uses_raw_chronology_sid_vocabulary_and_mandatory_candidates() -> None:
    query = RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS, seed=17, shadow=True)
    semantic_ids = {TRACK_A: SonaSemanticId(1, 2, 3)}
    first = build_sona_inference_request(
        query,
        _snapshot(),
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(_event(2, TRACK_B), _event(1)),
        semantic_ids=semantic_ids,
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
    )
    second = build_sona_inference_request(
        query,
        _snapshot(),
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(_event(1), _event(2, TRACK_B)),
        semantic_ids=semantic_ids,
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
    )

    assert first == second
    assert tuple(value.server_sequence for value in first.history) == (2, 1)
    assert first.history[0].semantic_id.values == (0, 0, 0)
    assert tuple(value.recording_id for value in first.candidates) == (TRACK_A,)


def test_sona_request_rejects_cross_owner_and_late_evidence() -> None:
    query = RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS, shadow=True)
    with pytest.raises(ValueError, match="cross-owner"):
        build_sona_inference_request(
            query,
            _snapshot(),
            temporal_snapshot_id=TEMPORAL_ID,
            cutoff_at_ms=CUTOFF_MS,
            evidence=(replace(_event(1), owner_user_id=OTHER),),
            semantic_ids={TRACK_A: SonaSemanticId(1, 2, 3)},
            tokenizer_sha256="b" * 64,
            model_manifest_sha256="c" * 64,
        )

    request = build_sona_inference_request(
        query,
        _snapshot(),
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(replace(_event(11), server_sequence=11),),
        semantic_ids={TRACK_A: SonaSemanticId(1, 2, 3)},
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
    )
    assert request.history == ()


def test_sona_shadow_service_never_runs_for_non_shadow_and_degrades_on_runtime_failure() -> None:
    class SemanticIds:
        tokenizer_manifest_sha256 = "d" * 64

        def load(
            self, recording_ids: Sequence[UUID], *, tokenizer_sha256: str
        ) -> Mapping[UUID, SonaSemanticId]:
            del recording_ids, tokenizer_sha256
            return {TRACK_A: SonaSemanticId(1, 2, 3)}

        def expand(
            self, semantic_ids: Sequence[SonaSemanticId], *, tokenizer_sha256: str
        ) -> Mapping[SonaSemanticId, tuple[UUID, ...]]:
            del semantic_ids, tokenizer_sha256
            return {}

    class FailingInference:
        calls = 0

        def infer(self, request: object) -> SonaInferenceOutput:
            del request
            self.calls += 1
            raise RuntimeError("GPU unavailable")

    inference = FailingInference()
    service = SonaShadowService(
        SemanticIds(),
        inference,
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
    )
    baseline = service.run(
        RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS),
        _snapshot(),
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(_event(1),),
    )
    shadow = service.run(
        RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS, shadow=True),
        _snapshot(),
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(_event(1),),
    )

    assert baseline.degraded_to_p11 and baseline.reason == "SHADOW_NOT_REQUESTED"
    assert shadow.degraded_to_p11 and shadow.reason == "SONA_UNAVAILABLE"
    assert inference.calls == 1


def test_sona_shadow_service_rejects_ranked_recording_outside_bound_candidates() -> None:
    class SemanticIds:
        tokenizer_manifest_sha256 = "d" * 64

        def load(
            self, recording_ids: Sequence[UUID], *, tokenizer_sha256: str
        ) -> Mapping[UUID, SonaSemanticId]:
            del recording_ids, tokenizer_sha256
            return {TRACK_A: SonaSemanticId(1, 2, 3)}

        def expand(
            self, semantic_ids: Sequence[SonaSemanticId], *, tokenizer_sha256: str
        ) -> Mapping[SonaSemanticId, tuple[UUID, ...]]:
            del semantic_ids, tokenizer_sha256
            return {}

    class ForeignInference:
        def infer(self, request: SonaInferenceRequest) -> SonaInferenceOutput:
            return SonaInferenceOutput(
                request.request_sha256,
                (),
                (SonaRankedCandidate(OTHER, (0.4, 0.3, 0.2, 0.1), 0.5),),
            )

    result = SonaShadowService(
        SemanticIds(),
        ForeignInference(),
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
    ).run(
        RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS, shadow=True),
        _snapshot(),
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(_event(1),),
    )

    assert result.degraded_to_p11
    assert result.reason == "SONA_OUTPUT_UNBOUND"
    assert result.output is None


def test_sona_shadow_service_rejects_incomplete_ranked_candidate_set() -> None:
    semantic_id = SonaSemanticId(1, 2, 3)

    class SemanticIds:
        tokenizer_manifest_sha256 = "d" * 64

        def load(
            self, recording_ids: Sequence[UUID], *, tokenizer_sha256: str
        ) -> Mapping[UUID, SonaSemanticId]:
            del recording_ids, tokenizer_sha256
            return {TRACK_A: semantic_id}

        def expand(
            self, semantic_ids: Sequence[SonaSemanticId], *, tokenizer_sha256: str
        ) -> Mapping[SonaSemanticId, tuple[UUID, ...]]:
            del tokenizer_sha256
            return {semantic_id: (TRACK_A,)} if semantic_id in semantic_ids else {}

    class IncompleteInference:
        def infer(self, request: SonaInferenceRequest) -> SonaInferenceOutput:
            return SonaInferenceOutput(
                request.request_sha256,
                (SonaGeneratedCandidate(semantic_id, -0.1),),
                (),
            )

    result = SonaShadowService(
        SemanticIds(),
        IncompleteInference(),
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
    ).run(
        RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS, shadow=True),
        _snapshot(),
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(_event(1),),
    )

    assert result.degraded_to_p11
    assert result.reason == "SONA_OUTPUT_UNBOUND"
    assert result.output is None


def test_sona_shadow_service_rejects_generated_sid_missing_from_tokenizer() -> None:
    class SemanticIds:
        tokenizer_manifest_sha256 = "d" * 64

        def load(
            self, recording_ids: Sequence[UUID], *, tokenizer_sha256: str
        ) -> Mapping[UUID, SonaSemanticId]:
            del recording_ids, tokenizer_sha256
            return {TRACK_A: SonaSemanticId(1, 2, 3)}

        def expand(
            self, semantic_ids: Sequence[SonaSemanticId], *, tokenizer_sha256: str
        ) -> Mapping[SonaSemanticId, tuple[UUID, ...]]:
            del semantic_ids, tokenizer_sha256
            return {}

    class ForeignGeneration:
        def infer(self, request: SonaInferenceRequest) -> SonaInferenceOutput:
            return SonaInferenceOutput(
                request.request_sha256,
                (SonaGeneratedCandidate(SonaSemanticId(7, 8, 9), -0.1),),
                (SonaRankedCandidate(TRACK_A, (0.4, 0.3, 0.2, 0.1), 0.5),),
            )

    result = SonaShadowService(
        SemanticIds(),
        ForeignGeneration(),
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
    ).run(
        RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS, shadow=True),
        _snapshot(),
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(_event(1),),
    )

    assert result.degraded_to_p11
    assert result.reason == "SONA_OUTPUT_UNBOUND"
    assert result.output is None


def test_sona_shadow_service_rejects_generated_sid_outside_bound_snapshot_candidates() -> None:
    generated_sid = SonaSemanticId(7, 8, 9)

    class SemanticIds:
        tokenizer_manifest_sha256 = "d" * 64

        def load(
            self, recording_ids: Sequence[UUID], *, tokenizer_sha256: str
        ) -> Mapping[UUID, SonaSemanticId]:
            del recording_ids, tokenizer_sha256
            return {TRACK_A: SonaSemanticId(1, 2, 3)}

        def expand(
            self, semantic_ids: Sequence[SonaSemanticId], *, tokenizer_sha256: str
        ) -> Mapping[SonaSemanticId, tuple[UUID, ...]]:
            del tokenizer_sha256
            return {generated_sid: (OTHER,)} if generated_sid in semantic_ids else {}

    class MappedGeneration:
        def infer(self, request: SonaInferenceRequest) -> SonaInferenceOutput:
            return SonaInferenceOutput(
                request.request_sha256,
                (SonaGeneratedCandidate(generated_sid, -0.1),),
                (SonaRankedCandidate(TRACK_A, (0.4, 0.3, 0.2, 0.1), 0.5),),
            )

    result = SonaShadowService(
        SemanticIds(),
        MappedGeneration(),
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
    ).run(
        RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS, shadow=True),
        _snapshot(),
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(_event(1),),
    )

    assert result.degraded_to_p11
    assert result.reason == "SONA_OUTPUT_UNBOUND"
    assert result.output is None
    assert result.postprocessed_ranking == ()


def test_sona_manifest_shares_one_model_across_generation_and_ranking() -> None:
    pipeline = sona_shadow_pipeline_definition(
        tokenizer_manifest_sha256="d" * 64,
        model_manifest_sha256="c" * 64,
    )
    model_components = {
        value.key: value.config_sha256
        for value in pipeline.components
        if value.key.startswith("sona-lite-") and value.key != "sona-lite-semantic-tokenizer"
    }

    assert pipeline.pipeline_key == "sona-lite-shadow"
    assert pipeline.lifecycle_status == "SHADOW"
    assert {value.key for value in pipeline.components} >= {
        "mandatory-filters",
        "deterministic-diversity-reranker",
    }
    assert pipeline.max_artist_repeat == baseline_pipeline_definition().max_artist_repeat
    assert pipeline.max_release_repeat == baseline_pipeline_definition().max_release_repeat
    assert set(model_components.values()) == {"c" * 64}
    assert (
        pipeline.manifest_sha256
        == sona_shadow_pipeline_definition(
            tokenizer_manifest_sha256="d" * 64,
            model_manifest_sha256="c" * 64,
        ).manifest_sha256
    )
    assert baseline_pipeline_definition().pipeline_key == "cpu-baseline"


def test_cpu5_shadow_uses_current_filters_and_group_limits_without_changing_v1() -> None:
    def graph(*, current: bool) -> PipelineDefinition:
        return sona_shadow_pipeline_definition(
            tokenizer_manifest_sha256="d" * 64,
            model_manifest_sha256="c" * 64,
            baseline_version="5" if current else "1",
        )

    original = graph(current=False)
    new = graph(current=True)
    assert original.version == "1" and new.version == "2"
    assert (
        original.manifest_sha256
        == "79596aee5cba283c2a1f2bb8668a89b8d74b14221e2845546789fa3fbc65508f"
    )
    assert new.manifest_sha256 == "31c8b2ea6023359ff316868c66232b62a101f39fbc964c6a5afb8aea69f367b6"
    assert new.lifecycle_status == "SHADOW"
    expected = baseline_pipeline_definition("5")
    assert [c for c in new.components if c.kind in {"filter", "reranker"}] == [
        c for c in expected.components if c.kind in {"filter", "reranker"}
    ]
    assert original == sona_shadow_pipeline_definition(
        tokenizer_manifest_sha256="d" * 64, model_manifest_sha256="c" * 64
    )


@pytest.mark.parametrize(
    ("version", "policy", "shadow"),
    [
        ("6", "7", "3"),
        ("7", "8", "4"),
        ("8", "9", "5"),
        ("8", "10", "5"),
        ("9", "11", "6"),
        ("10", "11", "7"),
    ],
)
def test_shadow_binds_history_and_replays_group_limits_after_filtering(
    version: Literal["6", "7", "8", "9", "10"], policy: str, shadow: str
) -> None:
    allowed = (TRACK_A, UUID(int=TRACK_A.int + 2), UUID(int=TRACK_A.int + 3))
    snapshot = replace(
        _snapshot(),
        policy_version=policy,
        owner_organic_play_count=0,
        tracks=(
            _track(TRACK_B, preference="DISLIKED"),
            *(
                replace(_track(rid), artist_key=str(rid), diversity_artist_key="same-artist")
                for rid in allowed
            ),
        ),
    )
    sid = SonaSemanticId(1, 2, 3)
    ids = Mock(tokenizer_manifest_sha256="d" * 64)
    ids.load.return_value = dict.fromkeys((*allowed, TRACK_B), sid)
    ids.expand.return_value = {sid: allowed}

    def infer(request: SonaInferenceRequest) -> SonaInferenceOutput:
        assert tuple(c.recording_id for c in request.candidates) == allowed
        return SonaInferenceOutput(
            request.request_sha256,
            (SonaGeneratedCandidate(sid, -0.1),),
            tuple(SonaRankedCandidate(rid, (0.4, 0.3, 0.2, 0.1), 0.5) for rid in allowed),
        )

    inference = Mock()
    inference.infer.side_effect = infer
    service = SonaShadowService(
        ids,
        inference,
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
        baseline_version=version,
    )
    cpu = baseline_pipeline_definition(version)
    assert service.matches_baseline(replace(cpu, lifecycle_status="RETIRED"))
    assert not service.matches_baseline(replace(cpu, max_artist_repeat=99))
    assert service.pipeline.version == shadow and service.pipeline.lifecycle_status == "SHADOW"
    assert [c for c in service.pipeline.components if c.kind in {"filter", "reranker"}] == [
        c for c in cpu.components if c.kind in {"filter", "reranker"}
    ]
    if version in {"9", "10"}:
        assert next(c.version for c in cpu.components if c.kind == "ranker") == (
            "3" if version == "9" else "4"
        )
        assert next(c.version for c in service.pipeline.components if c.kind == "reranker") == "5"
    query = RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS)
    trace = RecommendationRequestTrace(
        OTHER, query, cpu, snapshot.reference, HASH, {}, datetime.now(UTC)
    )
    response = RecommendationResponse(trace, ())
    temporal = SonaTemporalSnapshot(
        OWNER,
        TEMPORAL_ID,
        HASH,
        HASH,
        BASELINE_ID,
        HASH,
        CUTOFF_MS,
        10,
        1,
        HASH,
        (),
        snapshot.retained_until,
    )
    snapshots, traces, history, evidence = Mock(), Mock(), Mock(), Mock()
    coordinator = SonaShadowCoordinator(
        service=service,
        snapshots=snapshots,
        traces=traces,
        temporal_snapshots=history,
        evidence=evidence,
    )
    previous = baseline_pipeline_definition(str(int(version) - 1))
    wrong = RecommendationResponse(replace(trace, pipeline=previous), ())
    with pytest.raises(ReplayInputUnavailable):
        coordinator.run(wrong, temporal)
    with pytest.raises(ValueError, match="manifests"):
        build_sona_shadow_evidence(wrong, temporal, service, Mock())
    snapshots.load.return_value = replace(snapshot, owner_organic_play_count=None)
    with pytest.raises(ValueError, match="listening count"):
        coordinator.run(response, temporal)
    if version in {"7", "8", "9", "10"}:
        snapshots.load.return_value = replace(snapshot, policy_version=version)
        with pytest.raises(ValueError, match="requires snapshot"):
            coordinator.run(response, temporal)
    inference.infer.assert_not_called()
    evidence.save.assert_not_called()

    snapshots.load.return_value = snapshot
    stored = coordinator.run(response, temporal)
    assert stored.shadow_pipeline_version == shadow
    assert len(stored.postprocessed_ranking) == cpu.max_artist_repeat == 2
    assert all(item.contributions[0].source_version == "1" for item in stored.postprocessed_ranking)
    history.load_sona_snapshot.return_value = temporal
    traces.exact.return_value = response
    evidence.load.return_value = stored
    assert coordinator.algorithmic_replay(OWNER, OTHER) == stored


@pytest.mark.parametrize(
    ("cpu", "limit", "neutral", "expected_likes"),
    [
        ("6", 4, 4, 4),
        ("7", 4, 4, 1),
        ("7", 24, 24, 5),
        ("7", 4, 2, 2),
        ("7", 4, 0, 4),
        ("8", 4, 4, 1),
        ("8", 24, 24, 5),
        ("8", 4, 2, 2),
        ("8", 4, 0, 4),
        ("9", 4, 4, 1),
        ("9", 24, 24, 6),
        ("9", 4, 2, 2),
        ("9", 4, 0, 4),
        ("10", 4, 4, 1),
        ("10", 24, 24, 6),
        ("10", 4, 2, 2),
        ("10", 4, 0, 4),
    ],
)
def test_shadow_preserves_page_size_when_limiting_high_scoring_likes(
    cpu: Literal["6", "7", "8", "9", "10"], limit: int, neutral: int, expected_likes: int
) -> None:
    recordings = tuple(UUID(int=i) for i in range(1, limit + neutral + 1))
    liked = set(recordings[:limit])
    snapshot = replace(
        _snapshot(),
        policy_version={"6": "7", "7": "8", "8": "9", "9": "11", "10": "11"}[cpu],
        owner_organic_play_count=250,
        tracks=tuple(
            replace(
                _track(rid, preference="LIKED" if rid in liked else "NONE"), artist_key=str(rid)
            )
            for rid in recordings
        ),
    )
    sid = SonaSemanticId(1, 2, 3)
    ids = Mock(tokenizer_manifest_sha256="d" * 64)
    ids.load.return_value = dict.fromkeys(recordings, sid)
    ids.expand.return_value = {sid: recordings}

    def infer(request: SonaInferenceRequest) -> SonaInferenceOutput:
        return SonaInferenceOutput(
            request.request_sha256,
            (SonaGeneratedCandidate(sid, -0.1),),
            tuple(
                SonaRankedCandidate(rid, (0.4, 0.3, 0.2, 0.1), 0.9 if rid in liked else 0.1)
                for rid in recordings
            ),
        )

    inference = Mock()
    inference.infer.side_effect = infer
    result = SonaShadowService(
        ids,
        inference,
        tokenizer_sha256="b" * 64,
        model_manifest_sha256="c" * 64,
        baseline_version=cpu,
    ).run(
        RecommendationQuery(OWNER, RecommendationSurface.RECOMMENDATIONS, limit=limit, shadow=True),
        snapshot,
        temporal_snapshot_id=TEMPORAL_ID,
        cutoff_at_ms=CUTOFF_MS,
        evidence=(),
    )
    assert len(result.postprocessed_ranking) == limit
    positions = [
        i for i, item in enumerate(result.postprocessed_ranking) if item.recording_id in liked
    ]
    assert len(positions) == expected_likes
    if limit == 24:
        # All artists are distinct. Shadows 5 to 7 spread the best five likes
        # across the opening. Shadows 6 and 7 also budget the continuation.
        if cpu in {"8", "9", "10"}:
            assert [i // 4 for i in positions if i < 20] == [0, 1, 2, 3, 4]
            assert sum(i >= 20 for i in positions) == (0 if cpu == "8" else 1)
        else:
            assert positions == [0, 1, 2, 3, 4]
