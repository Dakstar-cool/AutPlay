"""P11 native captures -> temporal schema 2 -> standard Sona training examples.

This is an offline transformation, not a consent authority or training approval.
The caller must fence reads and all downstream uses with current consent/erasure.
V1 fails closed on unproven history and portable facts (no guessed deduplication).
"""

from __future__ import annotations

import json
from collections import Counter
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from typing import Any, cast
from uuid import NAMESPACE_URL, UUID, uuid5

import rfc8785

from autplay.application.adaptive_recommendations import (
    adaptive_profile_document,
    canonical_sha256,
    temporal_evidence_document,
)
from autplay.application.recommendations import (
    RecommendationPipelineRunner,
    baseline_pipeline_definition,
    candidate_scores_document,
    recommendation_availability_snapshot_document,
    recommendation_input_snapshot_document,
    recommendation_policy_snapshot_document,
    recommendation_snapshot_limit,
    request_document,
    required_snapshot_policies,
)
from autplay.application.sona import build_sona_inference_request
from autplay.application.sona_shadow import recommendation_ranking_document
from autplay.application.sona_source_materialization import (
    SourceFieldError,
    snapshot_track_from_document,
)
from autplay.application.sona_source_reconstruction import (
    AcceptedSyncEvent,
    classify_sona_0026_listening_outcome,
    normalize_accepted_sync_event,
)
from autplay.application.sona_training import (
    build_sona_training_example,
    verify_sona_teacher_snapshot,
)
from autplay.application.temporal_snapshot import build_temporal_snapshot_document
from autplay.domain.adaptive_recommendations import (
    DEFAULT_ADAPTIVE_FEATURE_POLICY,
    DimensionKind,
    TemporalDimension,
    TemporalEvidence,
    TemporalSignal,
    project_temporal_profile,
)
from autplay.domain.recommendations import (
    MAX_RECOMMENDATION_ITEMS,
    SUPPORTED_CONTEXTS,
    JsonValue,
    RecommendationInputSnapshot,
    RecommendationQuery,
    RecommendationSnapshotRef,
    RecommendationSurface,
    decode_recommendation_exclusions,
    decode_unfamiliar_only,
    valid_recommendation_seed,
)
from autplay.domain.sona import (
    SONA_MAX_CANDIDATES,
    UNKNOWN_SEMANTIC_ID,
    SonaInferenceRequest,
    SonaSemanticId,
)
from autplay.domain.sona_training import (
    SONA_MAX_LABEL_DELAY_MS,
    SonaObservedOutcome,
    SonaTeacherSnapshot,
    SonaTrainingExample,
)

ADAPTER_VERSION = "AUTPLAY_NATIVE_DATASET_ADAPTER_V2"
NAMESPACE = uuid5(NAMESPACE_URL, "https://autplay.local/sona/native-dataset/v1")
MAX_CAPTURES = 4096
MAX_BATCH_BYTES = 64 * 1024 * 1024
_MAX_INPUT_SCHEMA = 11

# The CPU pipeline and its snapshot schema jointly identify a comparison cohort.
R15_BASELINES = (
    ("5", "6"),
    ("5", "7"),
    ("6", "7"),
    ("7", "8"),
    ("8", "9"),
    ("8", "10"),
    ("9", "11"),
    ("10", "11"),
)


class NativeDatasetRejected(ValueError):
    """A stable, non-disclosing reason suitable for an aggregate report."""


@dataclass(frozen=True, slots=True)
class NativeCaptureRow:
    request_id: UUID
    owner_user_id: UUID
    consent_revision: int
    created_at: datetime
    retained_until: datetime
    payload: bytes
    payload_sha256: str


@dataclass(frozen=True, slots=True)
class NativeCapture:
    row: NativeCaptureRow
    document: dict[str, Any]
    query: RecommendationQuery
    baseline: RecommendationInputSnapshot
    facts: tuple[dict[str, Any], ...]
    blockers: tuple[str, ...]
    inspected_at: datetime


@dataclass(frozen=True, slots=True)
class NativeTrainingCase:
    """Private owner-bearing inputs; never serialize these in an aggregate log."""

    capture: NativeCapture
    outcome_capture: NativeCapture
    outcome_event: AcceptedSyncEvent
    evidence: tuple[TemporalEvidence, ...]
    temporal_document: dict[str, JsonValue]
    provenance_document: dict[str, JsonValue]
    split: str
    excluded_event_ids: frozenset[UUID]


def _require(condition: bool, code: str) -> None:
    if not condition:
        raise NativeDatasetRejected(code)


def _ms(value: datetime | str) -> int:
    parsed = datetime.fromisoformat(value) if isinstance(value, str) else value
    _require(parsed.tzinfo is not None, "NAIVE_TIMESTAMP")
    return int(parsed.timestamp() * 1000)


def _integer(value: Any) -> int:
    _require(type(value) is int and value >= 0, "INVALID_INTEGER")
    return int(value)


def _digest(value: Any) -> str:
    _require(
        isinstance(value, str) and len(value) == 64 and all(c in "0123456789abcdef" for c in value),
        "INVALID_SHA256",
    )
    return str(value)


class CaptureRejected(NativeDatasetRejected):
    """Only fixed field names and known version numbers may reach the audit log."""

    def __init__(self, code: str, position: _ReadPosition) -> None:
        super().__init__(code)
        self.diagnostic = f"{position.version}/{position.stage}/{position.field}/{code}"


@dataclass
class _ReadPosition:
    version: str = "unknown"
    stage: str = "envelope"
    field: str = "payload"

    def read(self, mapping: dict[str, Any], key: str) -> Any:
        self.field = key
        return mapping[key]


_FACT_IDENTITY_FIELDS = (
    "payload",
    "source_request_sha256",
    "device_id",
    "device_sequence",
    "server_sequence",
    "event_type",
    "occurred_at",
    "received_at",
    "provenance_matches",
)


def decode_native_capture(
    row: NativeCaptureRow,
    *,
    current_revision: int,
    now: datetime,
    history_start: datetime | None = None,
) -> NativeCapture:
    position = _ReadPosition()
    try:
        if history_start is not None:
            validate_history_start(history_start, now)
            _require(row.created_at >= history_start, "BEFORE_HISTORY_START")
        return _decode_capture(
            row, position, current_revision=current_revision, now=now, history_start=history_start
        )
    except SourceFieldError as error:
        if error.field != "track":
            position.field = "tracks." + error.field
        raise CaptureRejected("INVALID_CAPTURE_DOCUMENT", position) from None
    except NativeDatasetRejected as error:
        raise CaptureRejected(str(error), position) from None
    except (
        ValueError,
        KeyError,
        TypeError,
        OverflowError,
        AttributeError,
        RecursionError,
        IndexError,
        OSError,
    ):
        # Never pass parser messages, unknown keys, IDs or payload values to the report.
        raise CaptureRejected("INVALID_CAPTURE_DOCUMENT", position) from None


def validate_history_start(start: datetime, now: datetime) -> None:
    _require(
        start.utcoffset() == timedelta(0)
        and start.microsecond == 0
        and start.year >= 1970
        and start <= now,
        "INVALID_HISTORY_START",
    )


def _validate_history_scope(
    doc: dict[str, Any], facts: tuple[dict[str, Any], ...], cutoff: datetime
) -> None:
    scope = doc["history_scope"]
    error = "INVALID_HISTORY_SCOPE"
    _require(
        doc["schema"] == "AUTPLAY_P11_NATIVE_COLLECTION_V2"
        and isinstance(scope, dict)
        and set(scope) == {"policy", "start_utc", "prior_sync", "prior_portable"}
        and scope["policy"] == "SERVER_ACCEPTANCE_UTC_V1"
        and isinstance(scope["start_utc"], str),
        error,
    )
    start = datetime.fromisoformat(scope["start_utc"])
    _require(
        start.tzinfo is not None
        and start.isoformat(timespec="seconds").replace("+00:00", "Z") == scope["start_utc"]
        and scope["start_utc"].endswith("Z")
        and start <= cutoff,
        error,
    )
    _integer(scope["prior_sync"])
    _integer(scope["prior_portable"])
    for fact in facts:
        accepted = datetime.fromisoformat(fact["created_at"])
        if fact.get("kind") == "PORTABLE":
            accepted = max(accepted, datetime.fromisoformat(fact["updated_at"]))
        _require(start <= accepted <= cutoff, "FACT_OUTSIDE_HISTORY_SCOPE")


def _validate_v2_receipt(fact: dict[str, Any]) -> None:
    receipt = fact.get("command_receipt")
    ack = receipt.get("ack") if isinstance(receipt, dict) else None
    _require(
        isinstance(receipt, dict)
        and receipt.get("request_sha256") == _digest(fact["source_request_sha256"])
        and isinstance(ack, dict)
        and ack.get("event_id") == fact["event_id"]
        and type(ack.get("device_sequence")) is int
        and ack["device_sequence"] == fact["device_sequence"]
        and ack.get("outcome") == "APPLIED"
        and ack.get("aggregate_server_id") == fact["aggregate_id"],
        "COMMAND_RECEIPT_MISMATCH",
    )
    if fact["event_type"] == "USER_TRACK_PREFERENCE_SET":
        binding = fact.get("preference_binding")
        recording = fact["payload"].get("accepted_recording_id")
        _require(
            isinstance(binding, dict)
            and isinstance(recording, str)
            and binding.get("recording_id") == recording == str(UUID(recording)),
            "PREFERENCE_BINDING_MISMATCH",
        )


def _decode_capture(
    row: NativeCaptureRow,
    position: _ReadPosition,
    *,
    current_revision: int,
    now: datetime,
    history_start: datetime | None,
) -> NativeCapture:
    """Validate a DB/consent-bound capture without accepting its source facts yet."""
    _require(0 < len(row.payload) <= 16 * 1024 * 1024, "CAPTURE_SIZE_LIMIT")
    _require(sha256(row.payload).hexdigest() == row.payload_sha256, "CAPTURE_HASH_MISMATCH")
    _require(row.consent_revision == current_revision > 0, "CONSENT_REVISION_MISMATCH")
    _require(_ms(row.created_at) <= _ms(now) < _ms(row.retained_until), "CAPTURE_EXPIRED")
    _require(
        _ms(row.retained_until) <= _ms(row.created_at) + 180 * 86400000,
        "CAPTURE_RETENTION_INVALID",
    )
    position.stage = "json"
    doc = json.loads(row.payload)
    if isinstance(doc, dict) and isinstance(doc.get("input_snapshot"), dict):
        version = doc["input_snapshot"].get("schema_version")
        if type(version) is int and 1 <= version <= _MAX_INPUT_SCHEMA:
            position.version = f"v{version}"
    position.stage = "contract"
    _require(isinstance(doc, dict) and rfc8785.dumps(doc) == row.payload, "NONCANONICAL_CAPTURE")
    schema_name = position.read(doc, "schema")
    is_v2 = schema_name == "AUTPLAY_P11_NATIVE_COLLECTION_V2"
    if history_start is not None:
        # Reject unscoped and differently scoped rows before reconstructing any ranking.
        position.field = "history_scope"
        scope = doc.get("history_scope")
        _require(
            is_v2
            and isinstance(scope, dict)
            and scope.get("start_utc")
            == history_start.astimezone(UTC).isoformat().replace("+00:00", "Z"),
            "HISTORY_SCOPE_MISMATCH",
        )
    _require(
        (is_v2 or schema_name == "AUTPLAY_P11_NATIVE_COLLECTION_V1")
        and position.read(doc, "producer") == "ORIGINAL_REQUEST_TRANSACTION"
        and position.read(doc, "quality_eligible") is False
        and position.read(doc, "admission_blocker")
        == (
            "SCOPED_HISTORY_REVIEW_REQUIRED"
            if "history_scope" in doc
            else "TEMPORAL_SCHEMA2_DATASET_ADAPTER_REQUIRED"
        ),
        "UNSUPPORTED_CAPTURE_CONTRACT",
    )
    _require(
        position.read(doc, "request_id") == str(row.request_id)
        and position.read(doc, "owner_user_id") == str(row.owner_user_id)
        and _integer(position.read(doc, "consent_revision")) == row.consent_revision
        and datetime.fromisoformat(position.read(doc, "cutoff_at")) == row.created_at,
        "CAPTURE_ROW_BINDING_MISMATCH",
    )
    position.stage = "request"
    raw = position.read(doc, "request")
    _require(valid_recommendation_seed(position.read(raw, "seed")), "INVALID_SEED")
    context = position.read(raw, "context")
    _require(context in SUPPORTED_CONTEXTS, "INVALID_CAPTURE_DOCUMENT")
    limit = _integer(position.read(raw, "limit"))
    _require(1 <= limit <= MAX_RECOMMENDATION_ITEMS, "INVALID_CAPTURE_DOCUMENT")
    exploration = position.read(raw, "exploration")
    _require(
        type(exploration) in (float, int) and 0 <= exploration <= 1, "INVALID_CAPTURE_DOCUMENT"
    )
    schema = _integer(position.read(raw, "schema_version"))
    _require(schema == 1, "INVALID_CAPTURE_DOCUMENT")
    canonicalization = _integer(position.read(raw, "canonicalization_version"))
    _require(canonicalization == 1, "INVALID_CAPTURE_DOCUMENT")
    shadow = position.read(raw, "shadow")
    _require(shadow is False, "INVALID_REQUEST_OWNER")
    position.field = "exclude_recording_ids"
    exclusions = decode_recommendation_exclusions(raw.get("exclude_recording_ids", []))
    position.field = "unfamiliar_only"
    unfamiliar_only = decode_unfamiliar_only(raw.get("unfamiliar_only", False))
    query = RecommendationQuery(
        user_id=UUID(position.read(raw, "user_id")),
        surface=RecommendationSurface(position.read(raw, "surface")),
        context=context,
        limit=limit,
        exploration=exploration,
        seed=position.read(raw, "seed"),
        schema_version=schema,
        canonicalization_version=canonicalization,
        shadow=shadow,
        excluded_recording_ids=exclusions,
        unfamiliar_only=unfamiliar_only,
    )
    position.field = "user_id"
    _require(query.user_id == row.owner_user_id, "INVALID_REQUEST_OWNER")
    _require(query.surface.value == position.read(doc, "surface"), "SURFACE_MISMATCH")
    position.stage = "reference"
    snap = position.read(raw, "snapshot")
    reference = RecommendationSnapshotRef(
        snapshot_id=UUID(position.read(snap, "snapshot_id")),
        input_snapshot_sha256=_digest(position.read(snap, "input_snapshot_sha256")),
        interaction_watermark=_integer(position.read(snap, "interaction_watermark")),
        catalog_snapshot=_integer(position.read(snap, "catalog_snapshot")),
        availability_snapshot=_digest(position.read(snap, "availability_snapshot")),
        policy_snapshot_sha256=_digest(position.read(snap, "policy_snapshot_sha256")),
    )
    position.stage = "snapshot"
    frozen = position.read(doc, "input_snapshot")
    snapshot_schema = _integer(position.read(frozen, "schema_version"))
    _require(1 <= snapshot_schema <= _MAX_INPUT_SCHEMA, "INVALID_CAPTURE_DOCUMENT")
    policy = str(snapshot_schema)
    owner_plays = None
    if "owner_organic_play_count" in frozen:
        owner_plays = _integer(position.read(frozen, "owner_organic_play_count"))
        _require(snapshot_schema >= 7, "CANDIDATE_POLICY_MISMATCH")
    elif snapshot_schema >= 8:
        position.field = "owner_organic_play_count"
        raise NativeDatasetRejected("MISSING_OWNER_ORGANIC_PLAY_COUNT")
    baseline = RecommendationInputSnapshot(
        reference=reference,
        tracks=tuple(
            snapshot_track_from_document(t, policy_version=policy)
            for t in position.read(frozen, "tracks")
        ),
        retained_until=row.retained_until,
        policy_version=policy,
        owner_organic_play_count=owner_plays,
    )
    position.stage = "pipeline"
    manifest = position.read(raw, "pipeline")
    pipeline = baseline_pipeline_definition(position.read(manifest, "version"))
    required_policies = required_snapshot_policies(pipeline.version)
    if required_policies and policy not in required_policies:
        position.stage, position.field = "snapshot", "schema_version"
        raise NativeDatasetRejected("CANDIDATE_POLICY_MISMATCH")
    if pipeline.version == "6" and owner_plays is None:
        position.stage, position.field = "snapshot", "owner_organic_play_count"
        raise NativeDatasetRejected("MISSING_OWNER_ORGANIC_PLAY_COUNT")
    _require(
        request_document(query, pipeline, baseline.reference) == raw
        and canonical_sha256(raw) == position.read(doc, "request_sha256"),
        "REQUEST_HASH_OR_PIPELINE_MISMATCH",
    )
    position.stage, position.field = "snapshot", "schema_version"
    expected_snapshot = recommendation_input_snapshot_document(
        query.user_id,
        interaction_watermark=baseline.reference.interaction_watermark,
        tracks=baseline.tracks,
        policy_version=baseline.policy_version,
        owner_organic_play_count=baseline.owner_organic_play_count,
    )
    # Python equates True with 1 and False with 0, even inside nested documents.
    # Bind the actual snapshot as well as the replay to the canonical JSON digest.
    _require(
        canonical_sha256(position.read(doc, "input_snapshot"))
        == canonical_sha256(expected_snapshot)
        == position.read(doc, "input_snapshot_sha256")
        == baseline.reference.input_snapshot_sha256,
        "SNAPSHOT_HASH_MISMATCH",
    )
    position.field = "availability_snapshot"
    _require(
        canonical_sha256(recommendation_availability_snapshot_document(baseline.tracks))
        == baseline.reference.availability_snapshot,
        "CANDIDATE_POLICY_MISMATCH",
    )
    position.field = "policy_snapshot_sha256"
    _require(
        canonical_sha256(recommendation_policy_snapshot_document(baseline.tracks))
        == baseline.reference.policy_snapshot_sha256,
        "CANDIDATE_POLICY_MISMATCH",
    )
    position.stage = "bounds"
    _require(
        position.read(doc, "candidate_policy_cap")
        == recommendation_snapshot_limit(baseline.policy_version)
        and position.read(doc, "source_fact_cap") == 10000
        and _integer(position.read(doc, "candidate_count"))
        == len(baseline.tracks)
        <= recommendation_snapshot_limit(baseline.policy_version),
        "CAPTURE_BOUND_MISMATCH",
    )
    position.stage = "facts"
    source = position.read(doc, "source_facts")
    _require(isinstance(source, list), "INVALID_CAPTURE_DOCUMENT")
    facts = tuple(source)
    _require(len(facts) <= 10000 and all(isinstance(f, dict) for f in facts), "SOURCE_LIMIT")
    for fact in facts:
        # Portable records use record_id. Reject a malformed extra event_id locally,
        # before comparing sync identities across the entire batch.
        sync = fact.get("kind") == "SYNC"
        if sync or "event_id" in fact:
            event_id = position.read(fact, "event_id")
            _require(
                isinstance(event_id, str) and str(UUID(event_id)) == event_id,
                "INVALID_CAPTURE_DOCUMENT",
            )
        if not sync:
            continue
        # Missing inbox evidence can legitimately produce null values for unproven events.
        for key in _FACT_IDENTITY_FIELDS:
            position.read(fact, key)
        _require(isinstance(position.read(fact, "payload"), dict), "INVALID_CAPTURE_DOCUMENT")
        if is_v2 and fact.get("provenance_matches") is True:
            position.field = "command_receipt"
            _validate_v2_receipt(fact)
    status = position.read(doc, "collection_status")
    _require(status in {"COLLECTED", "SOURCE_LIMIT", "SOURCE_PROVENANCE_GAP"}, "UNKNOWN_STATUS")
    blockers: set[str] = set()
    if "history_scope" in doc:
        position.field = "history_scope"
        _validate_history_scope(doc, facts, row.created_at)
        # A prospective capture is diagnostic evidence, not a full history.
        blockers.add("SCOPED_HISTORY_REVIEW_REQUIRED")
    if status == "SOURCE_LIMIT":
        blockers.add("SOURCE_LIMIT")
    else:
        _require(
            _integer(position.read(doc, "source_count_lower_bound")) == len(facts),
            "SOURCE_COUNT_MISMATCH",
        )
    if status == "SOURCE_PROVENANCE_GAP" or any(
        f.get("kind") == "SYNC" and f.get("provenance_matches") is not True for f in facts
    ):
        blockers.add("SOURCE_PROVENANCE_GAP")
    if any(f.get("kind") != "SYNC" for f in facts):
        blockers.add("PORTABLE_DEDUPLICATION_REQUIRED")
    position.stage, position.field = "replay", "ranking"
    authority = RecommendationPipelineRunner()
    scored = authority.candidate_pool(query, baseline, pipeline)
    ranking = recommendation_ranking_document(authority.rank(query, scored, pipeline))
    _require(
        rfc8785.dumps(ranking) == rfc8785.dumps(position.read(doc, "ranking")),
        "RANKING_REPLAY_MISMATCH",
    )
    eligible = authority.filter_snapshot_tracks(query, baseline)
    count = len(eligible)
    if is_v2:
        scores = position.read(doc, "candidate_scores")
        _require(
            rfc8785.dumps(scores) == rfc8785.dumps(candidate_scores_document(scored)),
            "CANDIDATE_SCORES_MISMATCH",
        )
        if len(scored) != count or {s.candidate.recording_id for s in scored} != {
            t.recording_id for t in eligible
        }:
            blockers.add("INCOMPLETE_SCORE_COVERAGE")
    if not ranking["items"]:
        blockers.add("EMPTY_RANKING")
    if not count:
        blockers.add("NO_ELIGIBLE_CANDIDATES")
    if count > SONA_MAX_CANDIDATES:
        blockers.add("SONA_CANDIDATE_CAP_EXCEEDED")
    return NativeCapture(row, doc, query, baseline, facts, tuple(sorted(blockers)), now)


def _validate_fact(capture: NativeCapture, fact: dict[str, Any]) -> None:
    _require(fact["kind"] == "SYNC" and fact["provenance_matches"] is True, "UNPROVEN_FACT")
    _require(
        fact["operation"] == "UPSERT"
        and _integer(fact["schema_version"]) == 1
        and 0
        < _integer(fact["server_sequence"])
        <= capture.baseline.reference.interaction_watermark
        and _integer(fact["device_sequence"]) > 0
        and _ms(fact["received_at"]) <= _ms(capture.row.created_at)
        and _ms(fact["created_at"]) <= _ms(capture.row.created_at),
        "FACT_OUTSIDE_CAPTURE",
    )
    _digest(fact["source_request_sha256"])
    UUID(fact["event_id"])
    UUID(fact["device_id"])
    if fact["event_type"] != "USER_TRACK_PREFERENCE_SET":
        aggregate_type = (
            "LISTENING_EVENT"
            if fact["event_type"] == "LISTENING_EVENT_RECORDED"
            else "USER_INTERACTION_EVENT"
        )
        _require(
            fact["aggregate_id"] == fact["event_id"]
            and fact["aggregate_type"] == aggregate_type
            and fact["payload"]["interaction_type"] == fact["event_type"],
            "FACT_AGGREGATE_MISMATCH",
        )


def _playback_start_ms(fact: dict[str, Any]) -> int:
    closed_ms = _ms(fact["occurred_at"])
    started_ms = fact["payload"].get("started_at_ms")
    if started_ms is None:
        return closed_ms
    if type(started_ms) is not int or not 0 <= started_ms <= closed_ms:
        raise NativeDatasetRejected("LISTENING_PROJECTION_MISMATCH")
    return started_ms


def _impression_reference(attribution: dict[str, Any]) -> UUID:
    # Sync prefers the server reference and falls back only on null or absence.
    # The interaction primary key is the original impression event ID.
    selected: UUID | None = None
    for key in ("impression_event_server_id", "impression_event_local_id"):
        value = attribution.get(key)
        if value is None:
            continue
        if not isinstance(value, str):
            raise NativeDatasetRejected("INVALID_IMPRESSION_REFERENCE")
        try:
            reference = UUID(value)
        except ValueError:
            raise NativeDatasetRejected("INVALID_IMPRESSION_REFERENCE") from None
        if selected is None:
            selected = reference
        else:
            _require(selected == reference, "IMPRESSION_ALIAS_CONFLICT")
    if selected is None:
        raise NativeDatasetRejected("INVALID_IMPRESSION_REFERENCE")
    return selected


def _accepted_event(capture: NativeCapture, fact: dict[str, Any]) -> AcceptedSyncEvent:
    _validate_fact(capture, fact)
    payload = fact["payload"]
    kind = fact["event_type"]
    context = fact["recording_context"]
    if kind == "USER_TRACK_PREFERENCE_SET":
        _require(context.get("recording_id") is not None, "PREFERENCE_BINDING_MISMATCH")
    recording = UUID(context["recording_id"])
    dimensions: list[TemporalDimension] = []
    for key, dimension in (
        ("artist_key", DimensionKind.CANONICAL_ARTIST_ID),
        ("release_key", DimensionKind.CANONICAL_RELEASE_ID),
    ):
        if context[key] is not None:
            dimensions.append(TemporalDimension(dimension, context[key]))
    fields: dict[str, Any] = {}
    causal = payload.get("recommendation")
    if causal is not None:
        _require(causal["recording_id"] == str(recording), "ATTRIBUTION_RECORDING_MISMATCH")
        fields.update(
            recommendation_request_id=UUID(causal["recommendation_request_id"]),
            impression_event_id=_impression_reference(causal),
            recommendation_source_rank=_integer(causal["source_rank"]),
        )
    if kind == "USER_TRACK_PREFERENCE_SET":
        binding = fact["preference_binding"]
        _require(isinstance(payload["excluded_from_taste"], bool), "INVALID_FROZEN_SOURCE_FACT")
        # Match the frozen owner-scoped join. Never retry a failed server ID as a local one.
        reference = payload.get("server_user_track_ref_id")
        if reference is None:
            reference = payload["local_user_track_ref_id"]
        _require(
            isinstance(binding, dict)
            and binding["recording_id"] == str(recording)
            and binding["deleted_at"] is None
            and isinstance(reference, str)
            and binding["user_track_ref_id"] == reference == str(UUID(reference)),
            "PREFERENCE_BINDING_MISMATCH",
        )
        fields.update(
            preference=payload["preference"], excluded_from_taste=payload["excluded_from_taste"]
        )
    else:
        projection = (
            fact["listening_projection"]
            if kind == "LISTENING_EVENT_RECORDED"
            else fact["interaction_projection"]
        )
        _require(
            projection["user_id"] == str(capture.row.owner_user_id)
            and projection["device_id"] == fact["device_id"]
            and projection["recording_id"] == str(recording),
            "PROJECTION_OWNER_OR_RECORDING_MISMATCH",
        )
        if kind == "LISTENING_EVENT_RECORDED":
            # Legacy projections kept the close time even with an explicit start.
            started_ms = _playback_start_ms(fact)
            _require(
                projection["listening_event_id"] == fact["event_id"]
                and isinstance(payload["excluded_from_taste"], bool)
                and _ms(projection["started_at"]) in (started_ms, _ms(fact["occurred_at"]))
                and projection["recommendation_request_id"]
                == (None if causal is None else causal["recommendation_request_id"]),
                "LISTENING_PROJECTION_MISMATCH",
            )
            for key in ("event_origin", "played_ms", "completion_ratio", "excluded_from_taste"):
                # Python equality treats JSON false and 0, or true and 1, as equal.
                _require(
                    rfc8785.dumps(projection[key]) == rfc8785.dumps(payload[key]),
                    "LISTENING_PROJECTION_MISMATCH",
                )
                fields[key] = payload[key]
        elif kind == "RECOMMENDATION_FEEDBACK_RECORDED":
            # SQL freezes the interaction columns separately from its JSON payload.
            # Older projections can omit a column, but a present value must agree.
            _require(causal is not None, "FEEDBACK_PROJECTION_MISMATCH")
            columns = {
                "event_type": kind,
                "recommendation_request_id": str(fields["recommendation_request_id"]),
                "source_rank": fields["recommendation_source_rank"],
                "presentation_id": causal.get("presentation_id"),
                "impression_interaction_id": str(fields["impression_event_id"]),
            }
            _require(
                projection["interaction_id"] == fact["event_id"]
                and all(
                    key not in projection
                    or (type(projection[key]) is type(value) and projection[key] == value)
                    for key, value in columns.items()
                )
                and rfc8785.dumps(projection["payload"]) == rfc8785.dumps(payload),
                "FEEDBACK_PROJECTION_MISMATCH",
            )
            fields["feedback_type"] = payload["feedback_type"]
        else:
            raise NativeDatasetRejected("UNSUPPORTED_EVENT_TYPE")
    return AcceptedSyncEvent(
        source_event_id=UUID(fact["event_id"]),
        owner_user_id=capture.row.owner_user_id,
        device_id=UUID(fact["device_id"]),
        device_sequence=fact["device_sequence"],
        server_sequence=fact["server_sequence"],
        source_event_type=kind,
        recording_id=recording,
        dimensions=tuple(dimensions),
        occurred_at_ms=_ms(fact["occurred_at"]),
        received_at_ms=_ms(fact["received_at"]),
        source_request_sha256=fact["source_request_sha256"],
        **fields,
    )


def _history(capture: NativeCapture) -> tuple[TemporalEvidence, ...]:
    evidence: list[TemporalEvidence] = []
    identities: set[str] = set()
    sequences: set[int] = set()
    for fact in capture.facts:
        _validate_fact(capture, fact)
        _require(
            fact["event_id"] not in identities and fact["server_sequence"] not in sequences,
            "DUPLICATE_FACT",
        )
        identities.add(fact["event_id"])
        sequences.add(fact["server_sequence"])
        if fact["event_type"] == "RECOMMENDATION_IMPRESSION_RECORDED":
            continue
        event = _accepted_event(capture, fact)
        if event.recommendation_request_id is not None:
            _verify_impression(capture, event, fact, cutoff=0, watermark=0)
        # Keep the original fact for audit, but never encode a private listen as a
        # recording-specific EXCLUDE token in a later training example.
        if event.source_event_type == "LISTENING_EVENT_RECORDED" and event.excluded_from_taste:
            continue
        evidence.extend(
            normalize_accepted_sync_event(
                event,
                server_profile_id=uuid5(NAMESPACE, "offline-owner:" + str(event.owner_user_id)),
                lineage_sha256=sha256(ADAPTER_VERSION.encode()).hexdigest(),
                evidence_namespace=NAMESPACE,
            )
        )
    return tuple(sorted(evidence, key=lambda e: e.evidence_id.hex))


def _causal_outcome(
    capture: NativeCapture,
    event_capture: NativeCapture,
    fact: dict[str, Any],
) -> AcceptedSyncEvent:
    _require(
        event_capture.document["collection_status"] == "COLLECTED"
        and all(
            f.get("kind") == "SYNC" and f.get("provenance_matches") is True
            for f in event_capture.facts
        ),
        "OUTCOME_CAPTURE_PROVENANCE_GAP",
    )
    event = _accepted_event(event_capture, fact)
    cutoff = _ms(capture.row.created_at)
    _require(
        event.owner_user_id == capture.row.owner_user_id
        and event_capture.row.consent_revision == capture.row.consent_revision
        and event.event_origin == "RECOMMENDED"
        and not event.excluded_from_taste
        and event.recommendation_request_id == capture.row.request_id
        and event.server_sequence > capture.baseline.reference.interaction_watermark
        and cutoff
        < event.occurred_at_ms
        <= event.received_at_ms
        <= cutoff + SONA_MAX_LABEL_DELAY_MS,
        "NONCAUSAL_OUTCOME",
    )
    rank = event.recommendation_source_rank
    items = capture.document["ranking"]["items"]
    _require(
        any(
            i["source_rank"] == rank and i["recording_id"] == str(event.recording_id) for i in items
        ),
        "OUTCOME_NOT_SERVED",
    )
    _verify_impression(
        event_capture,
        event,
        fact,
        cutoff=cutoff,
        watermark=capture.baseline.reference.interaction_watermark,
    )
    return event


def _verify_impression(
    event_capture: NativeCapture,
    event: AcceptedSyncEvent,
    fact: dict[str, Any],
    *,
    cutoff: int,
    watermark: int,
) -> None:
    impressions = [
        f for f in event_capture.facts if f.get("event_id") == str(event.impression_event_id)
    ]
    _require(len(impressions) == 1, "IMPRESSION_NOT_RETAINED")
    impression = impressions[0]
    _validate_fact(event_capture, impression)
    projection = impression["interaction_projection"]
    attribution = impression["payload"]["recommendation"]
    presentation_id = projection["presentation_id"]
    response_presentation = fact["payload"]["recommendation"].get("presentation_id")
    # A later playback close cannot turn an earlier start into a response to this impression.
    response_ms = (
        _playback_start_ms(fact)
        if event.source_event_type == "LISTENING_EVENT_RECORDED"
        else event.occurred_at_ms
    )
    _require(
        impression["event_type"] == "RECOMMENDATION_IMPRESSION_RECORDED"
        and projection["interaction_id"] == impression["event_id"]
        and projection["event_type"] == impression["event_type"]
        and rfc8785.dumps(projection["payload"]) == rfc8785.dumps(impression["payload"])
        and projection["user_id"] == str(event.owner_user_id)
        and projection["device_id"] == impression["device_id"] == str(event.device_id)
        and projection["recommendation_request_id"]
        == attribution["recommendation_request_id"]
        == str(event.recommendation_request_id)
        and projection["recording_id"] == attribution["recording_id"] == str(event.recording_id)
        and type(projection["source_rank"]) is int
        and type(attribution["source_rank"]) is int
        and projection["source_rank"]
        == attribution["source_rank"]
        == event.recommendation_source_rank
        and ("display_position" not in attribution or type(attribution["display_position"]) is int)
        and isinstance(presentation_id, str)
        and presentation_id == attribution["presentation_id"]
        and (response_presentation is None or response_presentation == presentation_id)
        and cutoff <= _ms(impression["occurred_at"]) <= response_ms
        and _ms(impression["received_at"]) <= event.received_at_ms
        and watermark < impression["server_sequence"] < event.server_sequence
        and impression["device_sequence"] < event.device_sequence,
        "IMPRESSION_CAUSALITY_MISMATCH",
    )


def build_native_training_cases(
    captures: Sequence[NativeCapture],
    *,
    train_end_ms: int,
    validation_end_ms: int,
    excluded_event_ids: frozenset[UUID] = frozenset(),
) -> tuple[tuple[NativeTrainingCase, ...], dict[str, JsonValue]]:
    """One earliest finalized attributed listen per request; purge split-crossing labels.

    Splits use explicit precommitted time boundaries, never a random row shuffle.
    All label-source facts must come from another retained original capture.
    """
    _require(0 < train_end_ms < validation_end_ms, "INVALID_SPLIT_BOUNDARIES")
    _require(
        len(captures) <= MAX_CAPTURES
        and sum(len(c.row.payload) for c in captures) <= MAX_BATCH_BYTES,
        "BATCH_LIMIT",
    )
    _require(len({c.row.request_id for c in captures}) == len(captures), "DUPLICATE_CAPTURE")
    counters: Counter[str] = Counter()
    cases: list[NativeTrainingCase] = []
    gaps: set[tuple[UUID, str]] = set()
    preference_gaps: set[tuple[UUID, str]] = set()
    preference_gap_captures: set[UUID] = set()
    preference_gap_occurrences = 0
    missing_preference_bindings = 0
    # Compare immutable source identity across repeated captures; catalog bindings
    # may legitimately change, so history always uses its own frozen binding.
    seen: dict[tuple[UUID, str], str] = {}
    conflict_owners: set[UUID] = set()
    listening: set[tuple[UUID, str]] = set()
    excluded_outcomes: set[tuple[UUID, str]] = set()
    excluded = {str(event_id) for event_id in excluded_event_ids}
    for capture in captures:
        for fact in capture.facts:
            if fact.get("kind") != "SYNC":
                continue
            key = (capture.row.owner_user_id, fact["event_id"])
            identity = canonical_sha256({k: fact[k] for k in _FACT_IDENTITY_FIELDS})
            if fact["event_type"] == "LISTENING_EVENT_RECORDED":
                listening.add(key)
            if key in seen and seen[key] != identity:
                conflict_owners.add(capture.row.owner_user_id)
            seen[key] = identity
            if fact["provenance_matches"] is not True:
                gaps.add(key)
                if fact["event_type"] == "USER_TRACK_PREFERENCE_SET":
                    # A repeated fact can lose or gain a binding across snapshots.
                    # Count the missing entries in the original documents, never
                    # resolve them from a current library or infer eligibility.
                    preference_gaps.add(key)
                    preference_gap_captures.add(capture.row.request_id)
                    preference_gap_occurrences += 1
                    if fact.get("preference_binding") is None:
                        missing_preference_bindings += 1
    for capture in sorted(captures, key=lambda c: (c.row.created_at, c.row.request_id.hex)):
        blockers = set(capture.blockers)
        if capture.row.owner_user_id in conflict_owners:
            blockers.add("CONFLICTING_REPEATED_FACT")
        if any(f["event_id"] in excluded for f in capture.facts if f.get("kind") == "SYNC"):
            blockers.add("EXCLUDED_TEST_EVENT_IN_HISTORY")
        if blockers:
            counters.update(blockers)
            continue
        try:
            evidence = _history(capture)
            outcomes: dict[UUID, tuple[NativeCapture, AcceptedSyncEvent]] = {}
            for later in sorted(captures, key=lambda c: (c.row.created_at, c.row.request_id.hex)):
                if (
                    later.row.owner_user_id != capture.row.owner_user_id
                    or later.row.created_at <= capture.row.created_at
                    or "history_scope" in later.document
                ):
                    continue
                for fact in later.facts:
                    if (
                        fact.get("kind") != "SYNC"
                        or fact.get("event_type") != "LISTENING_EVENT_RECORDED"
                    ):
                        continue
                    causal = fact["payload"].get("recommendation")
                    if not isinstance(causal, dict) or causal.get(
                        "recommendation_request_id"
                    ) != str(capture.row.request_id):
                        continue
                    if fact["event_id"] in excluded:
                        key = (later.row.owner_user_id, fact["event_id"])
                        if key not in excluded_outcomes:
                            counters["EXCLUDED_TEST_OUTCOME"] += 1
                            excluded_outcomes.add(key)
                        continue
                    event = _causal_outcome(capture, later, fact)
                    outcomes.setdefault(event.source_event_id, (later, event))
            if not outcomes:
                counters["NO_ATTRIBUTED_OUTCOME"] += 1
                continue
            later, event = min(
                outcomes.values(),
                key=lambda p: (p[1].received_at_ms, p[1].server_sequence, p[1].source_event_id.hex),
            )
            cutoff = _ms(capture.row.created_at)
            end = cutoff + SONA_MAX_LABEL_DELAY_MS
            # Label arrivals at the inclusive endpoint are still valid. A future
            # split boundary cannot establish that the inspection window has closed.
            if _ms(capture.inspected_at) <= end:
                counters["OPEN_LABEL_WINDOW"] += 1
                continue
            if cutoff < train_end_ms:
                split, boundary = "train", train_end_ms
            elif cutoff < validation_end_ms:
                split, boundary = "validation", validation_end_ms
            else:
                split, boundary = "test", None
            if boundary is not None and end >= boundary:
                counters["PURGED_LABEL_WINDOW"] += 1
                continue
            provenance: dict[str, JsonValue] = {
                "adapter_version": ADAPTER_VERSION,
                "source_kind": "NATIVE_P11_CAPTURE_V1",
                "capture_sha256": capture.row.payload_sha256,
                "outcome_capture_sha256": later.row.payload_sha256,
                "p11_request_sha256": capture.document["request_sha256"],
                "outcome_source_event_id": str(event.source_event_id),
                "consent_revision": capture.row.consent_revision,
                "temporal_source": "OFFLINE_DERIVED_FROM_FROZEN_NATIVE_FACTS",
                "persisted_original_temporal_snapshot": False,
                "profile_identity_scheme": "UUID5_NATIVE_OFFLINE_OWNER_V1",
                "exclusions_sha256": canonical_sha256(
                    cast(list[JsonValue], sorted(str(e) for e in excluded_event_ids))
                ),
                "split": split,
                "train_end_ms": train_end_ms,
                "validation_end_ms": validation_end_ms,
                "quality_eligible": False,
            }
            snapshot_id = uuid5(NAMESPACE, canonical_sha256(provenance))
            profile = project_temporal_profile(
                owner_user_id=capture.row.owner_user_id,
                cutoff_at_ms=cutoff,
                interaction_watermark=capture.baseline.reference.interaction_watermark,
                evidence=evidence,
            )
            temporal = build_temporal_snapshot_document(
                snapshot_id=snapshot_id,
                baseline=capture.baseline,
                profile_document=adaptive_profile_document(profile),
                evidence_documents=[temporal_evidence_document(e) for e in evidence],
                retained_until=min(capture.row.retained_until, later.row.retained_until),
                policy=DEFAULT_ADAPTIVE_FEATURE_POLICY,
            )
            cases.append(
                NativeTrainingCase(
                    capture, later, event, evidence, temporal, provenance, split, excluded_event_ids
                )
            )
        except NativeDatasetRejected as error:
            counters[str(error)] += 1
        except ValueError, KeyError, TypeError, AttributeError, OverflowError, OSError:
            counters["INVALID_FROZEN_SOURCE_FACT"] += 1
    report: dict[str, JsonValue] = {
        "adapter_version": ADAPTER_VERSION,
        "capture_count": len(captures),
        "unique_provenance_gaps": len(gaps),
        "unique_sync_events": len(seen),
        "unique_listening_events": len(listening),
        "unique_listening_gaps": len(listening & gaps),
        "unique_preference_gaps": len(preference_gaps),
        "preference_gap_captures": len(preference_gap_captures),
        "preference_gap_occurrences": preference_gap_occurrences,
        "preference_gap_occurrences_without_binding": missing_preference_bindings,
        "unique_excluded_listens": sum(event_id in excluded for _, event_id in listening),
        "structurally_valid_cases": len(cases),
        "split_counts": {
            s: sum(c.split == s for c in cases) for s in ("train", "validation", "test")
        },
        "rejection_counts": dict(sorted(counters.items())),
        "quality_eligible": False,
        "training_started": False,
        "admission_requirements": [
            "NATIVE_SOURCE_AND_DATASET_APPROVAL",
            "COMPLETE_TOKENIZER_COVERAGE",
            "CALIBRATED_TEACHER",
            "NONEMPTY_PURGED_SPLITS",
            "CURRENT_CONSENT_AND_ERASURE_EXECUTION",
        ],
    }
    return tuple(cases), report


def verify_native_training_case(case: NativeTrainingCase) -> None:
    """Recompute private case ancestry from the immutable captured bytes."""
    # Rebuild canonical sources: frozen dataclasses still contain mutable JSON.
    originals = [
        decode_native_capture(c.row, current_revision=c.row.consent_revision, now=c.inspected_at)
        for c in (case.capture, case.outcome_capture)
    ]
    rebuilt, _ = build_native_training_cases(
        originals,
        train_end_ms=_integer(case.provenance_document["train_end_ms"]),
        validation_end_ms=_integer(case.provenance_document["validation_end_ms"]),
        excluded_event_ids=case.excluded_event_ids,
    )
    _require(case in rebuilt, "NATIVE_CASE_INTEGRITY_MISMATCH")


def materialize_native_training_example(
    case: NativeTrainingCase,
    *,
    semantic_ids: Mapping[UUID, SonaSemanticId],
    tokenizer_sha256: str,
    model_manifest_sha256: str,
    teacher: Callable[[SonaInferenceRequest], SonaTeacherSnapshot],
) -> SonaTrainingExample:
    """Produce the existing tensor writer's input; this grants no training admission."""
    verify_native_training_case(case)
    request = build_sona_inference_request(
        case.capture.query,
        case.capture.baseline,
        temporal_snapshot_id=UUID(str(case.temporal_document["snapshot_id"])),
        cutoff_at_ms=_ms(case.capture.row.created_at),
        evidence=case.evidence,
        semantic_ids=semantic_ids,
        tokenizer_sha256=tokenizer_sha256,
        model_manifest_sha256=model_manifest_sha256,
    )
    mandatory = {
        t.recording_id
        for t in RecommendationPipelineRunner().filter_snapshot_tracks(
            case.capture.query, case.capture.baseline
        )
    }
    _require(
        {c.recording_id for c in request.candidates} == mandatory
        and all(e.semantic_id != UNKNOWN_SEMANTIC_ID for e in request.history),
        "INCOMPLETE_TOKENIZER_COVERAGE",
    )
    signal = classify_sona_0026_listening_outcome(case.outcome_event)
    event = case.outcome_event
    outcome = SonaObservedOutcome(
        owner_user_id=event.owner_user_id,
        source_request_sha256=request.request_sha256,
        recording_id=event.recording_id,
        observed_at_ms=event.received_at_ms,
        completion=None
        if event.completion_ratio is None
        else float(signal is TemporalSignal.FINALIZED_COMPLETION),
        skip=float(signal is TemporalSignal.FINALIZED_SHORT_LISTEN_SKIP),
        outcome_source_event_id=event.source_event_id,
        outcome_source_request_sha256=event.source_request_sha256,
    )
    snapshot = teacher(request)
    verify_sona_teacher_snapshot(snapshot)
    return build_sona_training_example(request, outcome, snapshot)
