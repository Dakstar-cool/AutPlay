"""Native capture admission, causal labels, and temporal leakage regression tests."""

from __future__ import annotations

import json
from copy import deepcopy
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from types import SimpleNamespace
from typing import Any
from uuid import UUID

import pytest
import rfc8785
from autplay.adapters.postgresql.sona_native_dataset import _r15_inventory
from autplay.application.adaptive_recommendations import canonical_sha256
from autplay.application.recommendations import (
    RecommendationPipelineRunner,
    baseline_pipeline_definition,
    candidate_scores_document,
    recommendation_availability_snapshot_document,
    recommendation_input_snapshot_document,
    recommendation_policy_snapshot_document,
    recommendation_snapshot_limit,
    request_document,
)
from autplay.application.sona_native_dataset import (
    CaptureRejected,
    NativeCapture,
    NativeCaptureRow,
    NativeDatasetRejected,
    build_native_training_cases,
    decode_native_capture,
    materialize_native_training_example,
)
from autplay.application.sona_shadow import recommendation_ranking_document
from autplay.application.sona_training import build_sona_teacher_snapshot
from autplay.domain.recommendations import (
    RecommendationInputSnapshot,
    RecommendationQuery,
    RecommendationSnapshotRef,
    RecommendationSurface,
    SnapshotTrack,
)
from autplay.domain.sona import SonaInferenceRequest, SonaSemanticId
from autplay.domain.sona_training import (
    SONA_MAX_LABEL_DELAY_MS,
    SonaTeacherSnapshot,
    SonaTeacherTarget,
)
from autplay.entrypoints import sona_native_dataset as native_cli

OWNER, DEVICE, RECORDING, REQUEST, IMPRESSION, LISTEN = (UUID(int=i) for i in range(1, 7))
START = datetime(2026, 11, 1, tzinfo=UTC)
NOW = START + timedelta(days=30)
TRAIN_END = int((START + timedelta(days=10)).timestamp() * 1000)
VALIDATION_END = int((START + timedelta(days=20)).timestamp() * 1000)


def capture(
    facts: list[dict[str, Any]],
    *,
    number: int = 4,
    days: int = 0,
    status: str = "COLLECTED",
    identity_status: str = "ACTIVE",
    policy_version: str = "1",
    pipeline_version: str | None = None,
    owner_organic_play_count: int | None = None,
    other_artist_likes: int = 0,
    other_release_likes: int = 0,
    audio_similarity_ppm: int | None = None,
    starter_artist_weight: int = 0,
    seed: int = 0,
    exploration: float = 0.2,
    liked: UUID | None = None,
    collection_v2: bool = False,
) -> NativeCaptureRow:
    created = START + timedelta(days=days)
    schema = int(policy_version)
    tracks = tuple(
        SnapshotTrack(
            recording_id=recording,
            user_track_ref_id=UUID(int=110) if policy_version == "2" else None,
            artist_key="artist",
            artist_acts=("lead", "guest") if schema >= 3 else (),
            diversity_artist_key="lead" if schema >= 5 else None,
            release_key="edition" if schema >= 9 and recording == RECORDING else None,
            other_artist_likes=other_artist_likes,
            other_release_likes=other_release_likes if recording == RECORDING else 0,
            audio_similarity_ppm=audio_similarity_ppm if recording == RECORDING else None,
            audio_profile="a" * 64
            if recording == RECORDING and audio_similarity_ppm is not None
            else None,
            metadata_tokens=("rock",),
            availability="LOCAL",
            authorized=True,
            identity_status=identity_status,
            preference="LIKED" if recording == liked else "NEUTRAL",
            excluded=False,
            play_count=0,
            organic_play_count=0,
            recommended_play_count=0,
            last_played_at_ms=None,
            added_at_ms=1,
            release_date_ordinal=None,
            starter_artist_weight=starter_artist_weight,
            owner_identity_decision_id=UUID(int=111) if policy_version == "2" else None,
            verified_audio_variant_id=UUID(int=112) if policy_version == "2" else None,
            favorites_play_age_ms=86_400_000 if schema >= 4 and recording == RECORDING else None,
        )
        for recording in (RECORDING, UUID(int=99))
    )
    watermark = max((f.get("server_sequence", 0) for f in facts), default=0)
    snapshot = recommendation_input_snapshot_document(
        OWNER,
        interaction_watermark=watermark,
        tracks=tracks,
        policy_version=policy_version,
        owner_organic_play_count=owner_organic_play_count,
    )
    reference = RecommendationSnapshotRef(
        snapshot_id=UUID(int=number + 100),
        input_snapshot_sha256=canonical_sha256(snapshot),
        interaction_watermark=watermark,
        catalog_snapshot=1,
        availability_snapshot=canonical_sha256(
            recommendation_availability_snapshot_document(tracks)
        ),
        policy_snapshot_sha256=canonical_sha256(recommendation_policy_snapshot_document(tracks)),
    )
    baseline = RecommendationInputSnapshot(
        reference, tracks, created + timedelta(days=180), policy_version, owner_organic_play_count
    )
    query = RecommendationQuery(
        OWNER, RecommendationSurface.RECOMMENDATIONS, limit=2, seed=seed, exploration=exploration
    )
    pipeline = baseline_pipeline_definition(
        policy_version if pipeline_version is None else pipeline_version
    )
    request = request_document(query, pipeline, reference)
    ranking = RecommendationPipelineRunner().run(query, baseline, pipeline)
    doc: dict[str, Any] = {
        "schema": "AUTPLAY_P11_NATIVE_COLLECTION_V1",
        "producer": "ORIGINAL_REQUEST_TRANSACTION",
        "quality_eligible": False,
        "admission_blocker": "TEMPORAL_SCHEMA2_DATASET_ADAPTER_REQUIRED",
        "collection_status": status,
        "request_id": str(UUID(int=number)),
        "owner_user_id": str(OWNER),
        "consent_revision": 1,
        "cutoff_at": created.isoformat(),
        "surface": "recommendations",
        "request": request,
        "request_sha256": canonical_sha256(request),
        "input_snapshot": snapshot,
        "input_snapshot_sha256": reference.input_snapshot_sha256,
        "ranking": recommendation_ranking_document(ranking),
        "source_facts": facts,
        "source_count_lower_bound": len(facts),
        "candidate_count": len(tracks),
        "candidate_policy_cap": recommendation_snapshot_limit(policy_version),
        "source_fact_cap": 10000,
    }
    if collection_v2:
        doc["schema"] = "AUTPLAY_P11_NATIVE_COLLECTION_V2"
        doc["candidate_scores"] = candidate_scores_document(
            RecommendationPipelineRunner().candidate_pool(query, baseline, pipeline)
        )
    payload = rfc8785.dumps(doc)
    return NativeCaptureRow(
        UUID(int=number),
        OWNER,
        1,
        created,
        baseline.retained_until,
        payload,
        sha256(payload).hexdigest(),
    )


def decode(row: NativeCaptureRow) -> NativeCapture:
    return decode_native_capture(row, current_revision=1, now=NOW)


def test_v2_scores_are_checked_even_when_the_payload_hash_matches() -> None:
    row = capture([], collection_v2=True, policy_version="6", pipeline_version="5")
    assert not decode(row).blockers
    doc = json.loads(row.payload)
    doc["candidate_scores"][0]["score"] += 1
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected, match="CANDIDATE_SCORES_MISMATCH"):
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


def test_scoped_v2_history_is_not_used_to_label_an_older_v1_request() -> None:
    first = capture([])
    later = capture(facts_for(first), number=10, days=1, collection_v2=True)
    doc = json.loads(later.payload)
    doc["admission_blocker"] = "SCOPED_HISTORY_REVIEW_REQUIRED"
    doc["history_scope"] = {
        "start_utc": START.isoformat().replace("+00:00", "Z"),
        "prior_sync": 0,
        "prior_portable": 0,
        "policy": "SERVER_ACCEPTANCE_UTC_V1",
    }

    def replay() -> NativeCapture:
        payload = rfc8785.dumps(doc)
        return decode(replace(later, payload=payload, payload_sha256=sha256(payload).hexdigest()))

    with pytest.raises(CaptureRejected, match="COMMAND_RECEIPT_MISMATCH"):
        replay()
    for fact in doc["source_facts"]:
        fact["command_receipt"] = {
            "request_sha256": fact["source_request_sha256"],
            "ack": {
                "event_id": fact["event_id"],
                "device_sequence": fact["device_sequence"],
                "outcome": "APPLIED",
                "aggregate_server_id": fact["aggregate_id"],
            },
        }
    scoped = replay()
    assert scoped.blockers == ("SCOPED_HISTORY_REVIEW_REQUIRED",)
    cases, _ = build_native_training_cases(
        [decode(first), scoped], train_end_ms=TRAIN_END, validation_end_ms=VALIDATION_END
    )
    assert not cases
    doc["history_scope"]["start_utc"] = later.created_at.isoformat().replace("+00:00", "Z")
    with pytest.raises(CaptureRejected, match="FACT_OUTSIDE_HISTORY_SCOPE"):
        replay()


def test_r15_cli_never_falls_back_to_unbounded_history(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(
        native_cli, "load_api_settings", lambda: SimpleNamespace(native_history_start_utc=None)
    )
    monkeypatch.setattr(native_cli, "create_engine", lambda *a, **k: pytest.fail("database read"))
    assert (
        native_cli.main(
            [
                "--r15",
                "--train-end",
                "2026-11-11T00:00:00Z",
                "--validation-end",
                "2026-11-21T00:00:00Z",
            ]
        )
        == 2
    )
    output = capsys.readouterr()
    assert not output.out
    assert json.loads(output.err) == {"status": "blocked", "code": "HISTORY_START_REQUIRED"}


@pytest.mark.parametrize(
    ("cpu", "policy_version", "plays"),
    [
        ("5", "6", None),
        ("5", "7", None),
        ("6", "7", 0),
        ("7", "8", 0),
        ("8", "9", 0),
        ("8", "10", 0),
        ("9", "11", 0),
        ("10", "11", 0),
    ],
)
def test_r15_requires_the_same_scope_before_replaying_rankings(
    cpu: str, policy_version: str, plays: int | None
) -> None:
    def scoped(row: NativeCaptureRow, start: datetime = START) -> NativeCapture:
        return decode_native_capture(row, current_revision=1, now=NOW, history_start=start)

    for v2 in (False, True):
        row = capture(
            [],
            collection_v2=v2,
            policy_version=policy_version,
            pipeline_version=cpu,
            owner_organic_play_count=plays,
        )
        # The general reader remains backwards compatible, even for an unscoped V2.
        assert not decode(row).blockers
        with pytest.raises(CaptureRejected, match="HISTORY_SCOPE_MISMATCH"):
            scoped(row)
    with pytest.raises(CaptureRejected, match="BEFORE_HISTORY_START"):
        scoped(replace(row, payload=b"not inspected"), START + timedelta(seconds=1))
    for start in (
        START.replace(tzinfo=None),
        START.replace(microsecond=1),
        NOW + timedelta(days=1),
    ):
        with pytest.raises(CaptureRejected, match="INVALID_HISTORY_START"):
            scoped(row, start)

    doc = json.loads(row.payload)
    doc["admission_blocker"] = "SCOPED_HISTORY_REVIEW_REQUIRED"
    doc["history_scope"] = {
        "start_utc": START.isoformat().replace("+00:00", "Z"),
        "prior_sync": 3,
        "prior_portable": 1,
        "policy": "SERVER_ACCEPTANCE_UTC_V1",
    }
    payload = rfc8785.dumps(doc)
    row = replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest())
    with pytest.raises(CaptureRejected, match="HISTORY_SCOPE_MISMATCH"):
        scoped(row, START - timedelta(seconds=1))
    with pytest.raises(CaptureRejected, match="CONSENT_REVISION_MISMATCH"):
        scoped(replace(row, consent_revision=2))
    cases, report = build_native_training_cases(
        [scoped(row)], train_end_ms=TRAIN_END, validation_end_ms=VALIDATION_END
    )
    assert not cases
    assert report["rejection_counts"] == {"SCOPED_HISTORY_REVIEW_REQUIRED": 1}
    assert not report["quality_eligible"] and not report["training_started"]
    assert str(OWNER) not in json.dumps(report)


def test_v2_native_capture_replays_owner_verified_provisional_universe() -> None:
    row = capture([], identity_status="PROVISIONAL", policy_version="2")
    parsed = decode(row)
    assert parsed.baseline.policy_version == "2"
    assert parsed.baseline.tracks[0].owner_identity_decision_id is not None
    assert parsed.baseline.tracks[0].identity_status == "PROVISIONAL"
    assert json.loads(row.payload)["ranking"]["items"]


def test_v3_native_capture_replays_ordered_artist_acts() -> None:
    parsed = decode(capture([], policy_version="3"))
    assert parsed.baseline.tracks[0].artist_acts == ("lead", "guest")


def test_v4_native_capture_replays_the_frozen_favorites_boost() -> None:
    row = capture([], policy_version="4")
    parsed = decode(row)
    assert parsed.baseline.tracks[0].favorites_play_age_ms == 86_400_000
    ranking = json.loads(row.payload)["ranking"]["items"]
    assert ranking[0]["recording_id"] == str(RECORDING)
    short_term = next(
        c for c in ranking[0]["contributions"] if c["source_key"] == "short_term_interest"
    )
    assert short_term["raw_score"] == 0.15


def test_v5_native_capture_replays_the_frozen_artist_group() -> None:
    parsed = decode(capture([], policy_version="5"))
    assert parsed.baseline.policy_version == "5"
    assert parsed.baseline.tracks[0].diversity_artist_key == "lead"


@pytest.mark.parametrize(
    ("policy_version", "selection"),
    [("6", "artist_reserve_then_recent_added_v6"), ("7", "balanced_library_v7")],
)
def test_native_capture_replays_with_the_frozen_v5_pipeline(
    policy_version: str, selection: str
) -> None:
    previous = decode(capture([], policy_version="5"))
    parsed = decode(capture([], policy_version=policy_version, pipeline_version="5"))
    doc = parsed.document
    assert parsed.baseline.policy_version == policy_version
    assert parsed.baseline.tracks == previous.baseline.tracks
    assert doc["candidate_policy_cap"] == doc["input_snapshot"]["max_tracks"] == 1024
    assert doc["input_snapshot"]["selection_policy"] == "recent_favorites_then_" + selection
    assert doc["input_snapshot_sha256"] != previous.document["input_snapshot_sha256"]
    assert doc["request_sha256"] != previous.document["request_sha256"]
    assert doc["request"]["pipeline"] == previous.document["request"]["pipeline"]
    assert doc["request"]["pipeline"]["key"] == "cpu-baseline"
    assert doc["request"]["pipeline"]["version"] == "5"
    assert doc["ranking"]["items"]
    assert doc["ranking"] == previous.document["ranking"]


def test_snapshot_seven_replays_the_frozen_owner_count_only_for_cpu_six() -> None:
    def replay(cpu: str, plays: int | None) -> NativeCapture:
        return decode(
            capture(
                [],
                policy_version="7",
                pipeline_version=cpu,
                owner_organic_play_count=plays,
                starter_artist_weight=5,
                collection_v2=True,
            )
        )

    legacy = replay("5", None)
    counted = replay("5", 500)
    assert "owner_organic_play_count" not in legacy.document["input_snapshot"]
    assert counted.baseline.owner_organic_play_count == 500
    assert legacy.document["input_snapshot_sha256"] != counted.document["input_snapshot_sha256"]
    assert legacy.document["ranking"] == counted.document["ranking"]
    cold = replay("6", 0)
    mature = replay("6", 500)
    assert cold.baseline.owner_organic_play_count == 0
    assert cold.document["input_snapshot"]["owner_organic_play_count"] == 0
    assert cold.document["input_snapshot"]["selection_policy"] == (
        "recent_favorites_then_starter_artist_then_balanced_library_v7"
    )
    assert mature.baseline.owner_organic_play_count == 500
    assert cold.document["candidate_scores"] != mature.document["candidate_scores"]
    assert mature.document["input_snapshot_sha256"] == counted.document["input_snapshot_sha256"]
    assert mature.document["request_sha256"] != counted.document["request_sha256"]
    # A valid request and snapshot from a mature account cannot replay a cold-start ranking.
    payload = rfc8785.dumps({**mature.document, "ranking": cold.document["ranking"]})
    with pytest.raises(CaptureRejected, match="RANKING_REPLAY_MISMATCH"):
        decode(replace(mature.row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


def test_cpu7_replays_only_the_frozen_snapshot_eight_selection() -> None:
    row = capture(
        [],
        policy_version="8",
        pipeline_version="7",
        owner_organic_play_count=500,
        starter_artist_weight=5,
        collection_v2=True,
    )
    parsed = decode(row)
    assert parsed.baseline.owner_organic_play_count == 500
    assert parsed.document["input_snapshot"]["selection_policy"] == (
        "recent_favorites_then_seeded_release_rotation_v8"
    )
    assert parsed.document["request"]["pipeline"]["version"] == "7"
    doc = json.loads(row.payload)
    doc["input_snapshot"]["schema_version"] = 7
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected, match="CANDIDATE_POLICY_MISMATCH"):
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


def test_cpu8_snapshot_selection_changes_identity_but_not_replay_for_identical_tracks() -> None:
    def replay(policy: str) -> NativeCapture:
        return decode(
            capture(
                [],
                policy_version=policy,
                pipeline_version="8",
                owner_organic_play_count=50,
                other_artist_likes=4,
                other_release_likes=2,
                collection_v2=True,
            )
        )

    old, new = replay("9"), replay("10")
    assert old.baseline.tracks == new.baseline.tracks
    assert new.document["input_snapshot"]["selection_policy"] == (
        "recent_favorites_then_balanced_liked_rotation_v10"
    )
    assert old.document["request"]["pipeline"] == new.document["request"]["pipeline"]
    assert old.document["input_snapshot_sha256"] != new.document["input_snapshot_sha256"]
    assert old.document["request_sha256"] != new.document["request_sha256"]
    assert old.document["candidate_scores"] == new.document["candidate_scores"]
    assert old.document["ranking"] == new.document["ranking"]
    doc = json.loads(new.row.payload)
    doc["input_snapshot"]["selection_policy"] = old.document["input_snapshot"]["selection_policy"]
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected, match="SNAPSHOT_HASH_MISMATCH"):
        decode(replace(new.row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


def test_cpu8_replays_frozen_likes_from_outside_the_snapshot() -> None:
    def replay(artist: int, release: int) -> NativeCapture:
        return decode(
            capture(
                [],
                policy_version="9",
                pipeline_version="8",
                owner_organic_play_count=0,
                other_artist_likes=artist,
                other_release_likes=release,
                collection_v2=True,
            )
        )

    empty = replay(0, 0)
    related = replay(4, 2)
    track, other = related.baseline.tracks
    assert related.document["input_snapshot"]["selection_policy"] == (
        "recent_favorites_then_related_likes_v9"
    )
    assert (track.other_artist_likes, track.other_release_likes) == (4, 2)
    assert (other.other_artist_likes, other.other_release_likes) == (4, 0)
    assert all(
        t["other_artist_likes"] == t["other_release_likes"] == 0
        for t in empty.document["input_snapshot"]["tracks"]
    )
    assert related.document["candidate_scores"] != empty.document["candidate_scores"]
    assert any(
        c["source_key"] == "related_likes"
        for item in related.document["ranking"]["items"]
        for c in item["contributions"]
    )
    assert (
        replay(2_147_483_647, 2_147_483_647).baseline.tracks[0].other_release_likes == 2_147_483_647
    )
    payload = rfc8785.dumps(
        {**related.document, "candidate_scores": empty.document["candidate_scores"]}
    )
    with pytest.raises(CaptureRejected, match="CANDIDATE_SCORES_MISMATCH"):
        decode(replace(related.row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


@pytest.mark.parametrize("exploration", [0.0, 0.2])
def test_cpu10_reuses_snapshot_eleven_and_binds_scores_to_the_ranker(
    exploration: float,
) -> None:
    def replay(cpu: str) -> NativeCapture:
        return decode(
            capture(
                [],
                policy_version="11",
                pipeline_version=cpu,
                owner_organic_play_count=50,
                other_artist_likes=4,
                other_release_likes=2,
                audio_similarity_ppm=900_000,
                liked=UUID(int=99),
                exploration=exploration,
                seed=17,
                collection_v2=True,
            )
        )

    older, newer = replay("9"), replay("10")
    assert older.baseline == newer.baseline
    assert older.document["input_snapshot"] == newer.document["input_snapshot"]
    assert older.document["input_snapshot_sha256"] == newer.document["input_snapshot_sha256"]
    assert older.document["request_sha256"] != newer.document["request_sha256"]
    if exploration == 0:
        assert older.document["candidate_scores"] == newer.document["candidate_scores"]
        assert older.document["ranking"] == newer.document["ranking"]
    else:
        assert older.document["candidate_scores"] != newer.document["candidate_scores"]
        payload = rfc8785.dumps(
            {**newer.document, "candidate_scores": older.document["candidate_scores"]}
        )
        with pytest.raises(CaptureRejected, match="CANDIDATE_SCORES_MISMATCH"):
            decode(replace(newer.row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


def _audio_capture(similarity: int | None, *, cpu: str = "9") -> NativeCaptureRow:
    return capture(
        [],
        policy_version="11",
        pipeline_version=cpu,
        owner_organic_play_count=50,
        other_artist_likes=4,
        other_release_likes=2,
        audio_similarity_ppm=similarity,
        collection_v2=True,
    )


@pytest.mark.parametrize("cpu", ["9", "10"])
@pytest.mark.parametrize("similarity", [None, -1_000_000, -1, 0, 900_000, 1_000_000])
def test_replay_round_trips_the_frozen_similarity_without_an_index(
    cpu: str, similarity: int | None
) -> None:
    replay = decode(_audio_capture(similarity, cpu=cpu))
    frozen = replay.document["input_snapshot"]
    assert frozen["selection_policy"] == "recent_favorites_then_audio_similarity_v11"
    first, other = frozen["tracks"]
    profile = None if similarity is None else "a" * 64
    assert (first["audio_similarity_ppm"], first["audio_profile"]) == (similarity, profile)
    assert other["audio_similarity_ppm"] is other["audio_profile"] is None
    track, missing = replay.baseline.tracks
    assert (track.audio_similarity_ppm, track.audio_profile) == (similarity, profile)
    assert missing.audio_similarity_ppm is None and missing.audio_profile is None
    assert (track.other_artist_likes, track.other_release_likes) == (4, 2)
    contributors = [
        item["recording_id"]
        for item in replay.document["ranking"]["items"]
        if any(c["source_key"] == "audio_similarity" for c in item["contributions"])
    ]
    assert contributors == ([str(RECORDING)] if similarity is not None and similarity > 0 else [])


@pytest.mark.parametrize("cpu", ["9", "10"])
def test_replay_uses_the_captured_audio_signal_to_verify_scores_and_ranking(cpu: str) -> None:
    empty = decode(_audio_capture(None, cpu=cpu))
    similar = decode(_audio_capture(900_000, cpu=cpu))
    assert similar.document["candidate_scores"] != empty.document["candidate_scores"]
    for field, code in (
        ("ranking", "RANKING_REPLAY_MISMATCH"),
        ("candidate_scores", "CANDIDATE_SCORES_MISMATCH"),
    ):
        payload = rfc8785.dumps({**similar.document, field: empty.document[field]})
        with pytest.raises(CaptureRejected, match=code):
            decode(
                replace(similar.row, payload=payload, payload_sha256=sha256(payload).hexdigest())
            )


@pytest.mark.parametrize(
    ("score", "profile"),
    [
        ("omit", None),
        (None, "omit"),
        (None, "a" * 64),
        (0, None),
        (True, "a" * 64),
        (False, "a" * 64),
        (0.25, "a" * 64),
        ("1", "a" * 64),
        (-1_000_001, "a" * 64),
        (1_000_001, "a" * 64),
        (0, "A" * 64),
        (0, "g" * 64),
        (0, "a" * 63),
        (0, "a" * 65),
        (0, False),
        (0, "b" * 64),
    ],
)
def test_cpu9_rejects_missing_invalid_or_mixed_audio_evidence(
    score: object, profile: object
) -> None:
    row = _audio_capture(0)
    doc = json.loads(row.payload)
    other = doc["input_snapshot"]["tracks"][1]
    for field, value in (("audio_similarity_ppm", score), ("audio_profile", profile)):
        if value == "omit":
            del other[field]
        else:
            other[field] = value
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected, match="INVALID_CAPTURE_DOCUMENT") as caught:
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))
    assert caught.value.diagnostic.startswith("v11/snapshot/tracks")


@pytest.mark.parametrize("field", ["audio_similarity_ppm", "audio_profile"])
def test_snapshot_ten_does_not_accept_even_null_audio_evidence(field: str) -> None:
    row = capture([], policy_version="10", pipeline_version="8", owner_organic_play_count=0)
    doc = json.loads(row.payload)
    track = doc["input_snapshot"]["tracks"][0]
    assert field not in track
    track[field] = None
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected) as caught:
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))
    assert caught.value.diagnostic == f"v10/snapshot/tracks.{field}/INVALID_CAPTURE_DOCUMENT"


@pytest.mark.parametrize(("cpu", "policy"), [("8", "9"), ("8", "10"), ("9", "11"), ("10", "11")])
@pytest.mark.parametrize("field", ["other_artist_likes", "other_release_likes"])
@pytest.mark.parametrize("value", ["omit", None, True, False, -1, 0.25, "0", 2_147_483_648, 1])
def test_replay_requires_bounded_integer_like_counts_bound_to_the_snapshot(
    cpu: str, policy: str, field: str, value: object
) -> None:
    row = capture([], policy_version=policy, pipeline_version=cpu, owner_organic_play_count=0)
    doc = json.loads(row.payload)
    track = doc["input_snapshot"]["tracks"][0]
    if value == "omit":
        del track[field]
    else:
        track[field] = value
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected) as caught:
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))
    if type(value) is int and value == 1:
        assert (
            caught.value.diagnostic
            == f"v{policy}/snapshot/input_snapshot_sha256/SNAPSHOT_HASH_MISMATCH"
        )
    else:
        assert (
            caught.value.diagnostic == f"v{policy}/snapshot/tracks.{field}/INVALID_CAPTURE_DOCUMENT"
        )


@pytest.mark.parametrize(
    ("previous", "policy", "cpu"), [("7", "8", "8"), ("8", "10", "9"), ("8", "10", "10")]
)
def test_cpu_refuses_a_snapshot_without_the_new_policy(
    previous: str, policy: str, cpu: str
) -> None:
    row = capture([], policy_version=policy, pipeline_version=previous, owner_organic_play_count=0)
    doc = json.loads(row.payload)
    doc["request"]["pipeline"]["version"] = cpu
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected, match="CANDIDATE_POLICY_MISMATCH"):
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


@pytest.mark.parametrize("field", ["other_artist_likes", "other_release_likes"])
def test_snapshot_eight_rejects_even_zero_like_counts(field: str) -> None:
    row = capture([], policy_version="8", pipeline_version="7", owner_organic_play_count=0)
    doc = json.loads(row.payload)
    track = doc["input_snapshot"]["tracks"][0]
    assert field not in track
    track[field] = 0
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected) as caught:
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))
    assert caught.value.diagnostic == f"v8/snapshot/tracks.{field}/INVALID_CAPTURE_DOCUMENT"


@pytest.mark.parametrize(
    ("cpu", "policy"), [("6", "7"), ("7", "8"), ("8", "9"), ("8", "10"), ("9", "11"), ("10", "11")]
)
@pytest.mark.parametrize(
    ("value", "reason"),
    [
        ("omit", "MISSING_OWNER_ORGANIC_PLAY_COUNT"),
        (None, "INVALID_INTEGER"),
        (False, "INVALID_INTEGER"),
        (-1, "INVALID_INTEGER"),
        (0.25, "INVALID_INTEGER"),
        ("0", "INVALID_INTEGER"),
        (1, "SNAPSHOT_HASH_MISMATCH"),
    ],
)
def test_replay_rejects_missing_invalid_or_changed_owner_count(
    cpu: str, policy: str, value: object, reason: str
) -> None:
    row = capture([], policy_version=policy, pipeline_version=cpu, owner_organic_play_count=0)
    doc = json.loads(row.payload)
    if value == "omit":
        del doc["input_snapshot"]["owner_organic_play_count"]
    else:
        doc["input_snapshot"]["owner_organic_play_count"] = value
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected, match=reason):
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


def test_snapshot_six_never_accepts_an_owner_count() -> None:
    row = capture([], policy_version="6", pipeline_version="5")
    doc = json.loads(row.payload)
    doc["input_snapshot"]["owner_organic_play_count"] = 0
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected, match="CANDIDATE_POLICY_MISMATCH"):
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


def test_r15_inventory_separates_snapshot_versions_and_closed_windows() -> None:
    versions = [("6", 20), ("6", 19), ("7", 20), ("7", 21), ("7", 23), ("5", 20)]
    captures = [
        decode(capture([], number=i, days=days, policy_version=version, pipeline_version="5"))
        for i, (version, days) in enumerate(versions, 1)
    ]
    captures.extend(
        decode(
            capture(
                [],
                number=i,
                days=days,
                policy_version=policy,
                pipeline_version=cpu,
                owner_organic_play_count=0,
            )
        )
        # A legacy graph run explicitly on a new snapshot remains replayable
        # but must not be added to either approved cohort.
        for i, (cpu, policy, days) in enumerate(
            [
                ("6", "7", 20),
                ("6", "7", 23),
                ("7", "8", 21),
                ("6", "8", 20),
                ("8", "9", 20),
                ("8", "9", 22),
                ("8", "9", 23),
                ("8", "10", 22),
                ("8", "10", 23),
                ("9", "11", 20),
                ("9", "11", 21),
                ("9", "11", 22),
                ("9", "11", 23),
                ("10", "11", 20),
                ("10", "11", 23),
            ],
            7,
        )
    )
    # Day 20 starts the holdout. Day 23 is exactly seven days before inspection.
    assert _r15_inventory(
        captures, validation_end_ms=VALIDATION_END, inspected_ms=int(NOW.timestamp() * 1000)
    ) == {
        "cpu5_snapshot6_count": 2,
        "cpu5_snapshot7_count": 3,
        "cpu6_snapshot7_count": 2,
        "cpu7_snapshot8_count": 1,
        "cpu8_snapshot9_count": 3,
        "cpu8_snapshot10_count": 2,
        "cpu9_snapshot11_count": 4,
        "cpu10_snapshot11_count": 2,
        "closed_test_windows": 1,
        "cpu5_snapshot6_closed_test_windows": 1,
        "cpu5_snapshot7_closed_test_windows": 2,
        "cpu6_snapshot7_closed_test_windows": 1,
        "cpu7_snapshot8_closed_test_windows": 1,
        "cpu8_snapshot9_closed_test_windows": 2,
        "cpu8_snapshot10_closed_test_windows": 1,
        "cpu9_snapshot11_closed_test_windows": 3,
        "cpu10_snapshot11_closed_test_windows": 1,
    }


@pytest.mark.parametrize(
    ("mutation", "reason"),
    [
        ("snapshot", "SNAPSHOT_HASH_MISMATCH"),
        ("pipeline", "REQUEST_HASH_OR_PIPELINE_MISMATCH"),
        ("bound", "CAPTURE_BOUND_MISMATCH"),
        ("ranking", "RANKING_REPLAY_MISMATCH"),
        ("boolean_rank", "RANKING_REPLAY_MISMATCH"),
    ],
)
def test_v6_native_capture_rejects_rehashed_substitutions(mutation: str, reason: str) -> None:
    row = capture([], policy_version="6", pipeline_version="5")
    doc = json.loads(row.payload)
    if mutation == "snapshot":
        previous = json.loads(capture([], policy_version="5").payload)
        doc["input_snapshot"] = previous["input_snapshot"]
        doc["input_snapshot_sha256"] = previous["input_snapshot_sha256"]
    elif mutation == "pipeline":
        doc["request"]["pipeline"]["version"] = "4"
        doc["request_sha256"] = canonical_sha256(doc["request"])
    elif mutation == "bound":
        doc["candidate_policy_cap"] = 1023
    elif mutation == "ranking":
        doc["ranking"]["items"][0]["source_rank"] = 99
    elif mutation == "boolean_rank":
        assert doc["ranking"]["items"][0]["source_rank"] == 1
        doc["ranking"]["items"][0]["source_rank"] = True
    payload = rfc8785.dumps(doc)
    with pytest.raises(NativeDatasetRejected, match=reason):
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


def facts_for(first: NativeCaptureRow) -> list[dict[str, Any]]:
    rank = next(
        i["source_rank"]
        for i in json.loads(first.payload)["ranking"]["items"]
        if i["recording_id"] == str(RECORDING)
    )
    result: list[dict[str, Any]] = []
    for sequence, event_id, kind in (
        (1, IMPRESSION, "RECOMMENDATION_IMPRESSION_RECORDED"),
        (2, LISTEN, "LISTENING_EVENT_RECORDED"),
    ):
        timestamp = (first.created_at + timedelta(seconds=sequence * 60)).isoformat()
        causal = {
            "recommendation_request_id": str(first.request_id),
            "recording_id": str(RECORDING),
            "source_rank": rank,
            "presentation_id": str(UUID(int=90)),
            "impression_event_local_id": str(IMPRESSION),
        }
        payload = {
            "interaction_type": kind,
            "recommendation": causal,
            "event_origin": "RECOMMENDED",
            "played_ms": 60000,
            "completion_ratio": 0.95,
            "excluded_from_taste": False,
        }
        projection = {
            "user_id": str(OWNER),
            "device_id": str(DEVICE),
            "recording_id": str(RECORDING),
            "recommendation_request_id": str(first.request_id),
        }
        listen_projection = dict(
            projection,
            listening_event_id=str(event_id),
            started_at=timestamp,
            **{
                k: payload[k]
                for k in ("event_origin", "played_ms", "completion_ratio", "excluded_from_taste")
            },
        )
        interaction = dict(
            projection,
            interaction_id=str(event_id),
            payload=deepcopy(payload),
            source_rank=rank,
            presentation_id=str(UUID(int=90)),
            event_type=kind,
        )
        result.append(
            {
                "kind": "SYNC",
                "event_id": str(event_id),
                "event_type": kind,
                "server_sequence": sequence,
                "schema_version": 1,
                "aggregate_id": str(event_id),
                "aggregate_type": "LISTENING_EVENT" if sequence == 2 else "USER_INTERACTION_EVENT",
                "operation": "UPSERT",
                "created_at": timestamp,
                "payload": payload,
                "device_id": str(DEVICE),
                "device_sequence": sequence,
                "occurred_at": timestamp,
                "received_at": timestamp,
                "source_request_sha256": str(sequence) * 64,
                "listening_projection": listen_projection if sequence == 2 else None,
                "interaction_projection": interaction if sequence == 1 else None,
                "preference_binding": None,
                "recording_context": {
                    "recording_id": str(RECORDING),
                    "artist_key": "artist",
                    "release_key": None,
                },
                "provenance_matches": True,
            }
        )
    return result


def teacher(request: SonaInferenceRequest) -> SonaTeacherSnapshot:
    return build_sona_teacher_snapshot(
        source_request_sha256=request.request_sha256,
        teacher_key="fixture",
        teacher_version="1",
        teacher_manifest_sha256="c" * 64,
        targets=tuple(
            SonaTeacherTarget(c.recording_id, (0.5, 0.5, 0.5, 0.5)) for c in request.candidates
        ),
    )


@pytest.mark.parametrize("seed", [0, -2040805797, -(1 << 31), (1 << 31) - 1, (1 << 53) - 1])
def test_native_capture_to_real_training_contract_without_future_history(seed: int) -> None:
    first = capture([], seed=seed)
    later = capture(facts_for(first), number=10, days=1)
    cases, report = build_native_training_cases(
        [decode(later), decode(first)],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    assert report["structurally_valid_cases"] == 1
    case = cases[0]
    assert case.evidence == ()  # the later outcome never enters original request history
    assert case.temporal_document["schema_version"] == 2
    assert case.provenance_document["persisted_original_temporal_snapshot"] is False
    assert case.split == "train"
    example = materialize_native_training_example(
        case,
        semantic_ids={RECORDING: SonaSemanticId(1, 2, 3), UUID(int=99): SonaSemanticId(4, 5, 6)},
        tokenizer_sha256="a" * 64,
        model_manifest_sha256="b" * 64,
        teacher=teacher,
    )
    assert example.target_recording_id == RECORDING
    assert example.request.seed == seed
    assert example.request.history == ()
    assert len(example.ranking_targets) == 2
    assert example.ranking_targets[0].labels[0] == 1
    replay, _ = build_native_training_cases(
        [decode(first), decode(later)], train_end_ms=TRAIN_END, validation_end_ms=VALIDATION_END
    )
    assert replay == cases


@pytest.mark.parametrize(
    "mutation,reason",
    [
        ("hash", "CAPTURE_HASH_MISMATCH"),
        ("owner", "CAPTURE_ROW_BINDING_MISMATCH"),
        ("consent", "CONSENT_REVISION_MISMATCH"),
        ("expired", "CAPTURE_EXPIRED"),
    ],
)
def test_envelope_rejections(mutation: str, reason: str) -> None:
    row = capture([])
    if mutation == "hash":
        row = replace(row, payload=row.payload + b" ")
    elif mutation == "owner":
        row = replace(row, owner_user_id=UUID(int=777))
    elif mutation == "consent":
        row = replace(row, consent_revision=2)
    elif mutation == "expired":
        row = replace(row, retained_until=START + timedelta(days=2))
    with pytest.raises(NativeDatasetRejected, match=reason):
        decode(row)


@pytest.mark.parametrize(
    ("mutation", "reason"),
    [
        ("missing_impression", "IMPRESSION_NOT_RETAINED"),
        ("foreign_device", "IMPRESSION_CAUSALITY_MISMATCH"),
        ("unserved", "OUTCOME_NOT_SERVED"),
        ("future", "FACT_OUTSIDE_CAPTURE"),
        ("search", "NO_ATTRIBUTED_OUTCOME"),
        ("excluded", "EXCLUDED_TEST_OUTCOME"),
    ],
)
def test_noncausal_or_operator_outcomes_never_become_labels(mutation: str, reason: str) -> None:
    first = capture([])
    facts = facts_for(first)
    excluded = frozenset({LISTEN}) if mutation == "excluded" else frozenset()
    if mutation == "missing_impression":
        facts = facts[1:]
    elif mutation == "foreign_device":
        facts[0]["interaction_projection"]["device_id"] = str(UUID(int=444))
    elif mutation == "unserved":
        facts[1]["payload"]["recommendation"]["source_rank"] = 99
    elif mutation == "future":
        facts[1]["received_at"] = (START + timedelta(days=4)).isoformat()
    elif mutation == "search":
        facts[1]["payload"]["recommendation"] = None
        facts[1]["payload"]["event_origin"] = "SEARCH"
    later = capture(facts, number=10, days=1)
    cases, report = build_native_training_cases(
        [decode(first), decode(later)],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
        excluded_event_ids=excluded,
    )
    assert not cases
    rejections = report["rejection_counts"]
    assert isinstance(rejections, dict)
    count = rejections[reason]
    assert isinstance(count, int) and count >= 1
    if mutation == "excluded":
        assert rejections["EXCLUDED_TEST_EVENT_IN_HISTORY"] == 1


@pytest.mark.parametrize(
    "mutation",
    [
        "projection_rank",
        "attribution_rank",
        "nested_rank",
        "presentation_id",
        "response_presentation_id",
        "display_position",
    ],
)
def test_impression_type_substitutions_cannot_supply_history_or_labels(mutation: str) -> None:
    first = capture([], policy_version="6", pipeline_version="5")
    facts = facts_for(first)
    projection = facts[0]["interaction_projection"]
    attribution = facts[0]["payload"]["recommendation"]
    assert projection["source_rank"] == attribution["source_rank"] == 1
    if mutation == "projection_rank":
        projection["source_rank"] = True
    elif mutation == "attribution_rank":
        attribution["source_rank"] = True
        projection["payload"]["recommendation"]["source_rank"] = True
    elif mutation == "nested_rank":
        projection["payload"]["recommendation"]["source_rank"] = True
    elif mutation == "presentation_id":
        projection["presentation_id"] = 1
        attribution["presentation_id"] = True
        projection["payload"]["recommendation"]["presentation_id"] = True
    elif mutation == "response_presentation_id":
        facts[1]["payload"]["recommendation"]["presentation_id"] = True
    elif mutation == "display_position":
        attribution["display_position"] = True
        projection["payload"]["recommendation"]["display_position"] = True
    later = capture(facts, number=10, days=1, policy_version="6", pipeline_version="5")
    cases, report = build_native_training_cases(
        [decode(first), decode(later)], train_end_ms=TRAIN_END, validation_end_ms=VALIDATION_END
    )
    assert not cases
    reasons = report["rejection_counts"]
    assert isinstance(reasons, dict) and reasons["IMPRESSION_CAUSALITY_MISMATCH"] == 2


@pytest.mark.parametrize(
    ("field", "original", "projected"),
    [
        ("excluded_from_taste", False, 0),
        ("excluded_from_taste", 0, False),
        ("excluded_from_taste", 0, 0),
        ("played_ms", 1, True),
        ("completion_ratio", 1, True),
        ("completion_ratio", 0, False),
    ],
)
def test_listening_projection_distinguishes_numbers_and_booleans(
    field: str, original: object, projected: object
) -> None:
    first = capture([])
    facts = facts_for(first)
    facts[1]["payload"][field] = original
    facts[1]["listening_projection"][field] = projected
    cases, report = build_native_training_cases(
        [decode(first), decode(capture(facts, number=10, days=1))],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    assert not cases
    assert report["rejection_counts"] == {"LISTENING_PROJECTION_MISMATCH": 2}


@pytest.mark.parametrize("field", ["impression_event_server_id", "impression_event_local_id"])
@pytest.mark.parametrize("invalid", [False, 0, "", [], {}, "not-a-uuid"])
def test_invalid_impression_reference_cannot_hide_behind_an_alias(
    field: str, invalid: object
) -> None:
    first = capture([], policy_version="6", pipeline_version="5")
    facts = facts_for(first)
    attribution = facts[1]["payload"]["recommendation"]
    attribution["impression_event_server_id"] = str(IMPRESSION)
    attribution[field] = invalid
    later = capture(facts, number=10, days=1, policy_version="6", pipeline_version="5")
    cases, report = build_native_training_cases(
        [decode(first), decode(later)], train_end_ms=TRAIN_END, validation_end_ms=VALIDATION_END
    )
    assert not cases
    assert report["rejection_counts"] == {"INVALID_IMPRESSION_REFERENCE": 2}


@pytest.mark.parametrize(
    ("aliases", "reason"),
    [
        ({"local": str(IMPRESSION)}, None),
        ({"local": str(IMPRESSION), "server": None}, None),
        ({"server": str(IMPRESSION)}, None),
        ({"server": str(IMPRESSION), "local": None}, None),
        ({"server": str(IMPRESSION), "local": str(IMPRESSION)}, None),
        ({"server": str(LISTEN), "local": str(IMPRESSION)}, "IMPRESSION_ALIAS_CONFLICT"),
        ({}, "INVALID_IMPRESSION_REFERENCE"),
        ({"server": None, "local": None}, "INVALID_IMPRESSION_REFERENCE"),
    ],
)
def test_impression_aliases_require_one_unambiguous_identity(
    aliases: dict[str, str | None], reason: str | None
) -> None:
    first = capture([])
    facts = facts_for(first)
    attribution = facts[1]["payload"]["recommendation"]
    del attribution["impression_event_local_id"]
    for key, value in aliases.items():
        attribution[f"impression_event_{key}_id"] = value
    cases, report = build_native_training_cases(
        [decode(first), decode(capture(facts, number=10, days=1))],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    if reason is None:
        assert len(cases) == 1
        assert cases[0].outcome_event.impression_event_id == IMPRESSION
    else:
        assert not cases
        assert report["rejection_counts"] == {reason: 2}


def _feedback_facts() -> list[dict[str, Any]]:
    first = capture([], policy_version="6", pipeline_version="5")
    facts = facts_for(first)
    response = facts[1]
    kind = "RECOMMENDATION_FEEDBACK_RECORDED"
    payload = {
        "interaction_type": kind,
        "recommendation": response["payload"]["recommendation"],
        "feedback_type": "SELECTED",
    }
    projection = deepcopy(facts[0]["interaction_projection"])
    projection.update(
        interaction_id=response["event_id"], event_type=kind, payload=deepcopy(payload)
    )
    response.update(
        aggregate_type="USER_INTERACTION_EVENT",
        event_type=kind,
        payload=payload,
        listening_projection=None,
        interaction_projection=projection,
    )
    return facts


def _assert_feedback_history(facts: list[dict[str, Any]], reason: str) -> None:
    cases, report = build_native_training_cases(
        [decode(capture(facts, number=10, days=1, policy_version="6", pipeline_version="5"))],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    assert not cases
    assert report["rejection_counts"] == {reason: 1}


@pytest.mark.parametrize("mutate", [False, True])
def test_feedback_projection_requires_identical_nested_json(mutate: bool) -> None:
    facts = _feedback_facts()
    assert facts[1]["payload"]["recommendation"]["source_rank"] == 1
    if mutate:
        facts[1]["interaction_projection"]["payload"]["recommendation"]["source_rank"] = True
    reason = "FEEDBACK_PROJECTION_MISMATCH" if mutate else "NO_ATTRIBUTED_OUTCOME"
    _assert_feedback_history(facts, reason)


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("event_type", "RECOMMENDATION_IMPRESSION_RECORDED"),
        ("recommendation_request_id", str(UUID(int=999))),
        ("source_rank", 2),
        ("source_rank", True),
        ("presentation_id", str(UUID(int=999))),
        ("presentation_id", None),
        ("impression_interaction_id", str(LISTEN)),
        ("impression_interaction_id", None),
    ],
)
def test_feedback_rejects_contradictory_projection_columns(field: str, value: object) -> None:
    facts = _feedback_facts()
    projection = facts[1]["interaction_projection"]
    projection["impression_interaction_id"] = str(IMPRESSION)
    projection[field] = value
    _assert_feedback_history(facts, "FEEDBACK_PROJECTION_MISMATCH")


@pytest.mark.parametrize("legacy", [False, True])
def test_feedback_accepts_confirmed_and_legacy_projections(legacy: bool) -> None:
    facts = _feedback_facts()
    response = facts[1]
    attribution = response["payload"]["recommendation"]
    projection = response["interaction_projection"]
    if legacy:
        del attribution["presentation_id"]
        projection["presentation_id"] = None
    else:
        attribution["impression_event_server_id"] = str(IMPRESSION)
        projection["impression_interaction_id"] = str(IMPRESSION)
    projection["payload"] = deepcopy(response["payload"])
    _assert_feedback_history(facts, "NO_ATTRIBUTED_OUTCOME")


def test_impression_keeps_integer_display_position_and_legacy_response() -> None:
    first = capture([])
    facts = facts_for(first)
    facts[0]["payload"]["recommendation"]["display_position"] = 1
    facts[0]["interaction_projection"]["payload"] = deepcopy(facts[0]["payload"])
    del facts[1]["payload"]["recommendation"]["presentation_id"]
    cases, _ = build_native_training_cases(
        [decode(first), decode(capture(facts, number=10, days=1))],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    assert len(cases) == 1


@pytest.mark.parametrize(("delta_ms", "legacy"), [(0, False), (60_000, False), (60_000, True)])
def test_explicit_start_preserves_the_close_time_and_impression_order(
    delta_ms: int, legacy: bool
) -> None:
    first = capture([])
    facts = facts_for(first)
    close = START + timedelta(seconds=120)
    start = close - timedelta(milliseconds=delta_ms)
    facts[1]["listening_projection"]["started_at"] = (close if legacy else start).isoformat()
    facts[1]["payload"]["started_at_ms"] = int(start.timestamp() * 1000)
    later = capture(facts, number=10, days=1)
    cases, _ = build_native_training_cases(
        [decode(first), decode(later)], train_end_ms=TRAIN_END, validation_end_ms=VALIDATION_END
    )
    assert len(cases) == 1
    assert cases[0].outcome_event.occurred_at_ms == int(close.timestamp() * 1000)
    assert cases[0].evidence == ()


@pytest.mark.parametrize(
    ("bad_start", "expected"),
    [
        (True, "LISTENING_PROJECTION_MISMATCH"),
        ("123", "LISTENING_PROJECTION_MISMATCH"),
        (-1, "LISTENING_PROJECTION_MISMATCH"),
        ("late", "LISTENING_PROJECTION_MISMATCH"),
        ("mismatch", "LISTENING_PROJECTION_MISMATCH"),
        ("before_impression", "IMPRESSION_CAUSALITY_MISMATCH"),
        ("legacy_before_impression", "IMPRESSION_CAUSALITY_MISMATCH"),
    ],
)
def test_invalid_or_noncausal_start_is_rejected(bad_start: object, expected: str) -> None:
    first = capture([])
    facts = facts_for(first)
    listen = facts[1]
    if isinstance(bad_start, str) and bad_start != "123":
        seconds = 121 if bad_start == "late" else 90 if bad_start == "mismatch" else 59
        start = START + timedelta(seconds=seconds)
        if bad_start != "legacy_before_impression":
            projection = start if bad_start != "mismatch" else start - timedelta(seconds=1)
            listen["listening_projection"]["started_at"] = projection.isoformat()
        bad_start = int(start.timestamp() * 1000)
    listen["payload"]["started_at_ms"] = bad_start
    cases, report = build_native_training_cases(
        [decode(first), decode(capture(facts, number=10, days=1))],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    assert not cases
    reasons = report["rejection_counts"]
    assert isinstance(reasons, dict) and reasons[expected]


@pytest.mark.parametrize(
    ("variant", "reason"),
    [
        ("server", "NO_ATTRIBUTED_OUTCOME"),
        ("legacy", "NO_ATTRIBUTED_OUTCOME"),
        ("numeric_exclusion", "INVALID_FROZEN_SOURCE_FACT"),
        ("local_collision", "PREFERENCE_BINDING_MISMATCH"),
        ("deleted", "PREFERENCE_BINDING_MISMATCH"),
        ("other_recording", "PREFERENCE_BINDING_MISMATCH"),
        ("absent", "PREFERENCE_BINDING_MISMATCH"),
        ("unresolved", "PREFERENCE_BINDING_MISMATCH"),
        ("unproven", "SOURCE_PROVENANCE_GAP"),
    ],
)
def test_preference_uses_frozen_server_reference(variant: str, reason: str) -> None:
    fact = facts_for(capture([]))[0]
    local, server = str(UUID(int=81)), str(UUID(int=82))
    payload = {
        "local_user_track_ref_id": local,
        "preference": "LIKED",
        "excluded_from_taste": 0 if variant == "numeric_exclusion" else False,
    }
    if variant != "legacy":
        payload["server_user_track_ref_id"] = server
    binding = {
        "user_track_ref_id": local if variant in ("legacy", "local_collision") else server,
        "recording_id": local if variant == "other_recording" else str(RECORDING),
        "deleted_at": START.isoformat() if variant == "deleted" else None,
    }
    if variant == "unresolved":
        fact["recording_context"]["recording_id"] = None
        binding["recording_id"] = None
    fact.update(
        event_type="USER_TRACK_PREFERENCE_SET",
        aggregate_type="USER_TRACK_PREFERENCE",
        aggregate_id=local,
        payload=payload,
        interaction_projection=None,
        preference_binding=None if variant == "absent" else binding,
        provenance_matches=variant != "unproven",
    )
    cases, report = build_native_training_cases(
        [decode(capture([fact], number=10, days=1))],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    assert not cases
    assert report["rejection_counts"] == {reason: 1}


def test_provenance_gaps_count_once_and_quarantine_entire_history() -> None:
    first = capture([])
    facts = facts_for(first)
    facts[1]["provenance_matches"] = False
    rows = [
        capture(facts, number=10, days=1, status="SOURCE_PROVENANCE_GAP"),
        capture(facts, number=11, days=2, status="SOURCE_PROVENANCE_GAP"),
    ]
    cases, report = build_native_training_cases(
        [decode(r) for r in rows], train_end_ms=TRAIN_END, validation_end_ms=VALIDATION_END
    )
    assert not cases
    assert report["unique_provenance_gaps"] == 1
    assert report["unique_preference_gaps"] == 0
    assert report["preference_gap_captures"] == 0
    assert report["rejection_counts"] == {"SOURCE_PROVENANCE_GAP": 2}


def test_preference_gaps_keep_event_capture_and_frozen_binding_counts_separate() -> None:
    # Synthetic distribution with the historical totals. A later binding must
    # not fill an earlier snapshot or turn any rejected fact into a case.
    template = facts_for(capture([]))[0]
    facts: list[dict[str, Any]] = [
        {
            **template,
            "event_id": str(UUID(int=1000 + seq)),
            "server_sequence": seq,
            "device_sequence": seq,
            "event_type": "USER_TRACK_PREFERENCE_SET",
            "aggregate_type": "USER_TRACK_PREFERENCE",
            "aggregate_id": str(UUID(int=2000 + seq)),
            "interaction_projection": None,
            "payload": {
                "local_user_track_ref_id": str(UUID(int=2000 + seq)),
                "preference": "LIKED",
                "rating": None,
                "updated_at_ms": 1,
            },
            "provenance_matches": False,
        }
        for seq in range(1, 38)
    ]
    captures = [decode(capture([], number=100 + i)) for i in range(13)]
    for i, count in enumerate([23] * 20 + [29, 37]):
        window = facts[:count]
        if i == 21:
            window[0] = {
                **window[0],
                "preference_binding": {
                    "user_track_ref_id": window[0]["aggregate_id"],
                    "recording_id": str(RECORDING),
                    "deleted_at": None,
                },
            }
        captures.append(
            decode(capture(window, number=200 + i, days=i + 1, status="SOURCE_PROVENANCE_GAP"))
        )
    cases, report = build_native_training_cases(
        captures, train_end_ms=TRAIN_END, validation_end_ms=VALIDATION_END
    )
    assert not cases
    assert report["capture_count"] == 35
    assert report["unique_provenance_gaps"] == report["unique_preference_gaps"] == 37
    assert report["preference_gap_captures"] == 22
    assert report["preference_gap_occurrences"] == 526
    assert report["preference_gap_occurrences_without_binding"] == 525
    assert report["unique_listening_gaps"] == 0
    reasons = report["rejection_counts"]
    assert isinstance(reasons, dict) and reasons["SOURCE_PROVENANCE_GAP"] == 22
    assert report["quality_eligible"] is report["training_started"] is False
    assert str(UUID(int=1001)) not in str(report)


def test_purge_entire_label_window_and_require_complete_tokenizer() -> None:
    first = capture([])
    captures = [decode(first), decode(capture(facts_for(first), number=10, days=1))]
    label_end = int(START.timestamp() * 1000) + SONA_MAX_LABEL_DELAY_MS
    for boundary in (label_end - 1, label_end):
        cases, report = build_native_training_cases(
            captures, train_end_ms=boundary, validation_end_ms=VALIDATION_END
        )
        assert not cases
        rejections = report["rejection_counts"]
        assert isinstance(rejections, dict) and rejections["PURGED_LABEL_WINDOW"] == 1
    cases, _ = build_native_training_cases(
        captures, train_end_ms=label_end + 1, validation_end_ms=VALIDATION_END
    )
    assert len(cases) == 1 and cases[0].split == "train"
    with pytest.raises(NativeDatasetRejected, match="INCOMPLETE_TOKENIZER_COVERAGE"):
        materialize_native_training_example(
            cases[0],
            semantic_ids={RECORDING: SonaSemanticId(1, 2, 3)},
            tokenizer_sha256="a" * 64,
            model_manifest_sha256="b" * 64,
            teacher=teacher,
        )


def test_signed_android_seed_preserves_historical_v6_request_and_ranking() -> None:
    row = capture([], policy_version="6", pipeline_version="5", seed=-2040805797)
    result = decode(row)
    assert result.query.seed == -2040805797
    assert result.document["request_sha256"] == (
        "d0ee94982c737d3ca815c9a77bb8f6076703503d9e7ecea662b0dfa47bca7c2b"
    )
    assert canonical_sha256(result.document["ranking"]) == (
        "10566ba578e845efd2ab49b41deebbb9643bbc7cb3f7459dcc9ed7807ee72312"
    )


@pytest.mark.parametrize("seed", [-(1 << 53), 1 << 53, True])
def test_out_of_range_request_seed_is_rejected_before_hashing(seed: int) -> None:
    with pytest.raises(ValueError, match="seed"):
        capture([], seed=seed)


def test_native_seed_is_strict_without_relaxing_unsigned_fields() -> None:
    row = capture([])
    for field, invalid, code in (("seed", True, "INVALID_SEED"), ("limit", -1, "INVALID_INTEGER")):
        document = json.loads(row.payload)
        document["request"][field] = invalid
        payload = rfc8785.dumps(document)
        with pytest.raises(NativeDatasetRejected, match=code):
            decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))


def test_provisional_catalog_and_portable_facts_are_explicit_blockers() -> None:
    row = capture([{"kind": "PORTABLE"}], identity_status="PROVISIONAL")
    result = decode(row)
    assert set(result.blockers) == {
        "PORTABLE_DEDUPLICATION_REQUIRED",
        "NO_ELIGIBLE_CANDIDATES",
        "EMPTY_RANKING",
    }


@pytest.mark.parametrize("invalid", [[], {"sensitive": "never print this"}])
def test_portable_invalid_event_id_is_a_local_decode_error(invalid: object) -> None:
    row = capture(
        [{"kind": "PORTABLE", "record_id": str(LISTEN), "event_id": invalid}],
        policy_version="6",
        pipeline_version="5",
    )
    with pytest.raises(CaptureRejected) as caught:
        decode(row)
    assert caught.value.diagnostic == "v6/facts/event_id/INVALID_CAPTURE_DOCUMENT"


def test_portable_event_id_is_not_a_sync_exclusion() -> None:
    rows = [
        decode(capture([{"kind": "PORTABLE", "record_id": str(LISTEN)}])),
        decode(capture([{"kind": "PORTABLE", "event_id": str(LISTEN)}], number=10, days=1)),
    ]
    cases, report = build_native_training_cases(
        rows,
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
        excluded_event_ids=frozenset({LISTEN}),
    )
    assert not cases
    assert report["unique_sync_events"] == 0
    assert report["rejection_counts"] == {"PORTABLE_DEDUPLICATION_REQUIRED": 2}


def test_mutated_temporal_document_cannot_enter_tensor_writer() -> None:
    first = capture([])
    cases, _ = build_native_training_cases(
        [decode(first), decode(capture(facts_for(first), number=10, days=1))],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    cases[0].temporal_document["cutoff_at_ms"] = 1
    with pytest.raises(NativeDatasetRejected, match="NATIVE_CASE_INTEGRITY_MISMATCH"):
        materialize_native_training_example(
            cases[0],
            semantic_ids={},
            tokenizer_sha256="a" * 64,
            model_manifest_sha256="b" * 64,
            teacher=teacher,
        )


def test_conflicting_repeated_fact_quarantines_owner_and_report_has_no_ids() -> None:
    first = capture([])
    facts = facts_for(first)
    second = capture(facts, number=10, days=1)
    facts[1]["source_request_sha256"] = "f" * 64
    third = capture(facts, number=11, days=2)
    cases, report = build_native_training_cases(
        [decode(first), decode(second), decode(third)],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    assert not cases
    assert report["rejection_counts"] == {"CONFLICTING_REPEATED_FACT": 3}
    assert all(str(identifier) not in json.dumps(report) for identifier in (OWNER, DEVICE, LISTEN))


@pytest.mark.parametrize("offset_ms", [-1, 0, 1])
def test_native_case_requires_closed_observation_window(offset_ms: int) -> None:
    first = capture([], policy_version="6", pipeline_version="5")
    later = capture(facts_for(first), number=10, days=1, policy_version="6", pipeline_version="5")
    inspected = START + timedelta(milliseconds=SONA_MAX_LABEL_DELAY_MS + offset_ms)
    cases, report = build_native_training_cases(
        [decode_native_capture(row, current_revision=1, now=inspected) for row in (first, later)],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    # The last millisecond is still a valid arrival time for a label.
    if offset_ms <= 0:
        assert len(cases) == 0
        counts = report["rejection_counts"]
        assert isinstance(counts, dict) and counts["OPEN_LABEL_WINDOW"] == 1
    else:
        assert len(cases) == 1
        assert report["training_started"] is False and report["quality_eligible"] is False


def test_private_listen_is_neither_a_label_nor_a_later_history_token() -> None:
    earlier = capture([], policy_version="6", pipeline_version="5")
    private = facts_for(earlier)
    for document in (private[1]["payload"], private[1]["listening_projection"]):
        document["excluded_from_taste"] = True
    first = capture(private, number=10, days=1, policy_version="6", pipeline_version="5")
    outcome = facts_for(first)
    impression, listen = str(UUID(int=101)), str(UUID(int=102))
    for sequence, fact in enumerate(outcome, start=3):
        fact["device_sequence"] = fact["server_sequence"] = sequence
        fact["event_id"] = fact["aggregate_id"] = impression if sequence == 3 else listen
        fact["payload"]["recommendation"]["impression_event_local_id"] = impression
    outcome[0]["interaction_projection"].update(
        interaction_id=impression, payload=deepcopy(outcome[0]["payload"])
    )
    outcome[1]["listening_projection"]["listening_event_id"] = listen
    later = capture(private + outcome, number=11, days=2, policy_version="6", pipeline_version="5")
    cases, report = build_native_training_cases(
        [decode(earlier), decode(first), decode(later)],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
    )
    counts = report["rejection_counts"]
    assert isinstance(counts, dict) and counts["NONCAUSAL_OUTCOME"] == 1
    assert len(cases) == 1 and cases[0].capture.row.request_id == first.request_id
    example = materialize_native_training_example(
        cases[0],
        semantic_ids={RECORDING: SonaSemanticId(1, 2, 3), UUID(int=99): SonaSemanticId(4, 5, 6)},
        tokenizer_sha256="a" * 64,
        model_manifest_sha256="b" * 64,
        teacher=teacher,
    )
    assert len(example.request.history) == 0
    assert not cases[0].evidence


@pytest.mark.parametrize(
    ("path", "invalid", "location"),
    [
        ("request.seed", True, "request/seed/INVALID_SEED"),
        ("request.unfamiliar_only", 1, "request/unfamiliar_only/INVALID_CAPTURE_DOCUMENT"),
        ("request.user_id", {"private": "do not log"}, "request/user_id/INVALID_CAPTURE_DOCUMENT"),
        ("request.snapshot.snapshot_id", None, "reference/snapshot_id/INVALID_CAPTURE_DOCUMENT"),
        ("request.pipeline.version", "do not log", "pipeline/version/INVALID_CAPTURE_DOCUMENT"),
        (
            "request.exclude_recording_ids",
            [False],
            "request/exclude_recording_ids/INVALID_CAPTURE_DOCUMENT",
        ),
        ("input_snapshot.tracks", [None], "snapshot/tracks/INVALID_CAPTURE_DOCUMENT"),
        (
            "input_snapshot.interaction_watermark",
            False,
            "snapshot/input_snapshot/SNAPSHOT_HASH_MISMATCH",
        ),
        ("cutoff_at", "do not log", "contract/cutoff_at/INVALID_CAPTURE_DOCUMENT"),
        ("ranking", {}, "replay/ranking/RANKING_REPLAY_MISMATCH"),
        ("ranking.schema_version", True, "replay/ranking/RANKING_REPLAY_MISMATCH"),
    ],
)
@pytest.mark.parametrize(
    ("cpu", "policy_version", "plays"),
    [
        ("5", "6", None),
        ("5", "7", None),
        ("7", "8", 0),
        ("8", "9", 0),
        ("8", "10", 0),
        ("9", "11", 0),
        ("10", "11", 0),
    ],
)
def test_safe_capture_diagnostic(
    path: str, invalid: object, location: str, cpu: str, policy_version: str, plays: int | None
) -> None:
    row = capture(
        [], policy_version=policy_version, pipeline_version=cpu, owner_organic_play_count=plays
    )
    doc = json.loads(row.payload)
    current = doc
    *parents, field = path.split(".")
    for parent in parents:
        current = current[parent]
    current[field] = invalid
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected) as caught:
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))
    assert caught.value.diagnostic == f"v{policy_version}/" + location


def test_repeated_listening_facts_count_distinct_events_not_captures() -> None:
    first = capture([])
    facts = facts_for(first)
    facts[1]["provenance_matches"] = False
    rows = [decode(capture(facts, number=i, days=i)) for i in (1, 2, 3)]
    cases, report = build_native_training_cases(
        rows,
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
        excluded_event_ids=frozenset({LISTEN}),
    )
    assert not cases
    assert report["capture_count"] == 3
    assert report["unique_sync_events"] == 2
    assert report["unique_listening_events"] == 1
    assert report["unique_listening_gaps"] == 1
    assert report["unique_excluded_listens"] == 1


def test_repeated_excluded_outcome_is_one_event_but_two_blocked_histories() -> None:
    first = capture([])
    facts = facts_for(first)
    cases, report = build_native_training_cases(
        [
            decode(first),
            decode(capture(facts, number=10, days=1)),
            decode(capture(facts, number=11, days=2)),
        ],
        train_end_ms=TRAIN_END,
        validation_end_ms=VALIDATION_END,
        excluded_event_ids=frozenset({LISTEN}),
    )
    assert not cases
    reasons = report["rejection_counts"]
    assert isinstance(reasons, dict)
    assert reasons["EXCLUDED_TEST_OUTCOME"] == 1
    assert reasons["EXCLUDED_TEST_EVENT_IN_HISTORY"] == 2


def test_invalid_track_reports_only_schema_field() -> None:
    row = capture([])
    doc = json.loads(row.payload)
    doc["input_snapshot"]["tracks"][0]["artist_key"] = ["private value"]
    payload = rfc8785.dumps(doc)
    with pytest.raises(CaptureRejected) as caught:
        decode(replace(row, payload=payload, payload_sha256=sha256(payload).hexdigest()))
    assert caught.value.diagnostic == "v1/snapshot/tracks.artist_key/INVALID_CAPTURE_DOCUMENT"
