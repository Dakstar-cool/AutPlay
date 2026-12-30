"""Original P11 collection on the production schema; never a training admission.

The envelope retains raw accepted sync provenance and portable facts. A later,
versioned dataset adapter must resolve attribution and produce temporal schema 2.
"""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from uuid import UUID

import rfc8785
from sqlalchemy import text
from sqlalchemy.orm import Session

from autplay.application.recommendations import (
    candidate_scores_document,
    recommendation_snapshot_limit,
)
from autplay.application.sona_shadow import recommendation_ranking_document
from autplay.application.training_consent import TrainingConsentService
from autplay.domain.recommendations import (
    JsonValue,
    RecommendationInputSnapshot,
    RecommendationResponse,
    ScoredCandidate,
)

from .recommendation_json import canonical_records

MAX_SOURCE_FACTS = 10_000
MAX_CAPTURE_BYTES = 16 * 1024 * 1024
CAPTURE_RETENTION = timedelta(days=180)

# Retain both sides of provenance, including mismatches, rather than silently
# dropping an event through an inner join. No current-state reconstruction.
_SYNC_TYPES = """('LISTENING_EVENT_RECORDED','RECOMMENDATION_FEEDBACK_RECORDED',
 'RECOMMENDATION_IMPRESSION_RECORDED','USER_TRACK_PREFERENCE_SET')"""
_PORTABLE_TYPES = "('LISTENING','PREFERENCE','TASTE')"
_SYNC_SOURCE = (
    """
SELECT jsonb_build_object(
 'kind', 'SYNC', 'event_id', s.event_id, 'event_type', s.event_type,
 'server_sequence', s.server_sequence, 'schema_version', s.schema_version,
 'aggregate_type', s.aggregate_type, 'aggregate_id', s.aggregate_id,
 'operation', s.operation, 'created_at', s.created_at,
 'payload', s.payload, 'device_id', s.origin_device_id,
 'device_sequence', i.device_sequence, 'occurred_at', i.occurred_at,
 'received_at', i.received_at, 'source_request_sha256', encode(i.request_hash,'hex'),
 'listening_projection', to_jsonb(listen), 'interaction_projection', to_jsonb(interaction),
 'command_receipt',jsonb_build_object('request_sha256', encode(i.request_hash,'hex'),
     'ack',i.terminal_ack),
 'preference_binding', CASE WHEN s.event_type='USER_TRACK_PREFERENCE_SET'
     AND s.payload->>'accepted_recording_id' IS NOT NULL
     AND NOT (i.payload ? 'accepted_recording_id')
     THEN jsonb_build_object('user_track_ref_id',s.payload->>'server_user_track_ref_id',
       'recording_id',s.payload->>'accepted_recording_id','deleted_at',NULL)
     ELSE NULL END,
 'recording_context', jsonb_build_object('recording_id',recording.recording_id,
   'artist_key',recording.artist_credit_id,'release_key',release.release_id),
 'provenance_matches', COALESCE(i.user_id=s.user_id AND
   i.device_id=s.origin_device_id AND i.event_type=s.event_type AND
   i.schema_version=s.schema_version AND i.aggregate_type=s.aggregate_type AND
   i.aggregate_id=s.aggregate_id AND
   CASE WHEN s.event_type='USER_TRACK_PREFERENCE_SET' THEN
      s.payload->>'accepted_recording_id' IS NOT NULL AND NOT (i.payload ? 'accepted_recording_id')
      AND (i.payload->>'server_user_track_ref_id' IS NULL OR
        i.payload->>'server_user_track_ref_id'=s.payload->>'server_user_track_ref_id')
      AND (i.payload - ARRAY['server_user_track_ref_id','rating','updated_at_ms','liked_at_ms']) =
          (s.payload - ARRAY['accepted_recording_id','server_user_track_ref_id',
                             'rating','updated_at_ms','liked_at_ms'])
   WHEN s.event_type='LISTENING_EVENT_RECORDED' THEN
      (i.payload=s.payload OR (i.payload->>'server_user_track_ref_id' IS NULL
       AND i.payload-'server_user_track_ref_id'=s.payload-'server_user_track_ref_id'
       AND s.payload->>'server_user_track_ref_id'=listen.user_track_ref_id::text))
   ELSE i.payload=s.payload END AND
   i.terminal_ack->>'outcome'='APPLIED' AND i.terminal_ack->>'event_id'=s.event_id::text AND
   i.terminal_ack->>'device_sequence'=i.device_sequence::text AND
   i.terminal_ack->>'aggregate_server_id'=s.aggregate_id::text AND
   i.apply_status='APPLIED' AND i.device_sequence>=1 AND
   octet_length(i.request_hash)=32, false)
) AS document, 'SYNC' AS kind, s.server_sequence AS ordinal, s.event_id AS identity
FROM sync.sync_event s LEFT JOIN sync.device_event_inbox i
 ON i.event_id=s.event_id AND i.user_id=s.user_id
LEFT JOIN library.listening_event listen
 ON s.event_type='LISTENING_EVENT_RECORDED'
 AND listen.listening_event_id=s.event_id AND listen.user_id=s.user_id
LEFT JOIN library.user_interaction_event interaction
 ON interaction.interaction_id=s.event_id AND interaction.user_id=s.user_id
LEFT JOIN catalog.recording recording ON recording.recording_id=COALESCE(
 listen.recording_id,interaction.recording_id,
 CASE WHEN s.event_type='USER_TRACK_PREFERENCE_SET' AND NOT (i.payload ? 'accepted_recording_id')
   AND pg_input_is_valid(s.payload->>'accepted_recording_id','uuid')
   THEN (s.payload->>'accepted_recording_id')::uuid END)
LEFT JOIN LATERAL (
 SELECT rel.release_id FROM catalog.release_track rt
 JOIN catalog.medium medium ON medium.medium_id=rt.medium_id
 JOIN catalog.release rel ON rel.release_id=medium.release_id
 WHERE rt.recording_id=recording.recording_id AND rt.deleted_at IS NULL
 AND medium.deleted_at IS NULL AND rel.deleted_at IS NULL
 ORDER BY rel.release_date DESC NULLS LAST,rel.release_id LIMIT 1
) release ON true
WHERE s.user_id=:owner AND s.server_sequence<=:watermark
 AND s.event_type IN """
    + _SYNC_TYPES
)
_PORTABLE_SOURCE = (
    """
UNION ALL
SELECT jsonb_build_object('kind','PORTABLE','record_id',p.record_id,
 'record_kind',p.kind,'document',p.document,'content_sha256',encode(p.content_hash,'hex'),
 'created_at',p.created_at,'updated_at',p.updated_at,
 'taste_projection',to_jsonb(taste),
 'track_binding',CASE WHEN ref.user_track_ref_id IS NULL THEN NULL ELSE
   jsonb_build_object('user_track_ref_id',ref.user_track_ref_id,'recording_id',ref.recording_id,
     'resolution_status',ref.resolution_status,'deleted_at',ref.deleted_at) END),
 'PORTABLE', 0, p.record_id
FROM account.portable_record p
LEFT JOIN library.portable_taste_signal taste
 ON taste.user_id=p.user_id AND taste.record_id=p.record_id
LEFT JOIN library.user_track_ref ref ON ref.user_id=taste.user_id
 AND ref.user_track_ref_id=taste.user_track_ref_id
WHERE p.user_id=:owner
 AND p.kind IN """
    + _PORTABLE_TYPES
)

# Terminal observations still search by exact originating request. Only the frozen
# pre-request history gets a prospective lower bound. Never filter by proof or label.
_SOURCES = _SYNC_SOURCE + _PORTABLE_SOURCE
_SCOPED_SOURCES = (
    _SYNC_SOURCE
    + " AND s.created_at >= :history_start "
    + _PORTABLE_SOURCE
    + " AND greatest(p.created_at,p.updated_at) >= :history_start "
)
_PRIOR_COUNTS = text(
    "SELECT (SELECT count(*) FROM sync.sync_event WHERE user_id=:owner "
    "AND server_sequence<=:watermark AND created_at<:history_start AND event_type IN "
    + _SYNC_TYPES
    + "), (SELECT count(*) FROM account.portable_record WHERE user_id=:owner "
    "AND greatest(created_at,updated_at)<:history_start AND kind IN " + _PORTABLE_TYPES + ")"
)


@dataclass(frozen=True, slots=True)
class PreparedCapture:
    revision: int
    status: str
    cutoff: datetime
    payload: bytes
    digest: bytes


class SqlAlchemySonaNativeCapture:
    """Write only within the original recommendation transaction and proven grant."""

    def __init__(
        self, consent: TrainingConsentService, *, history_start: datetime | None = None
    ) -> None:
        self._consent = consent
        if history_start is not None and (
            history_start.utcoffset() != timedelta(0) or history_start.microsecond
        ):
            raise ValueError("history start must be a whole UTC second")
        self._history_start = history_start

    def preview_grant(self, session: Session, owner: UUID) -> int | None:
        return self._consent.preview_capture_grant(session, owner)

    def prepare(
        self,
        session: Session,
        response: RecommendationResponse,
        snapshot: RecommendationInputSnapshot,
        revision: int,
        *,
        canonical_input: bytes,
        scored: tuple[ScoredCandidate, ...],
    ) -> PreparedCapture:
        """Build the envelope in memory on the original MVCC snapshot, without row locks."""
        trace = response.request
        params: dict[str, object] = {
            "owner": trace.query.user_id,
            "watermark": snapshot.reference.interaction_watermark,
            "limit": MAX_SOURCE_FACTS + 1,
        }
        cutoff = session.scalar(text("SELECT transaction_timestamp()"))
        if not isinstance(cutoff, datetime):
            raise RuntimeError("native capture database clock unavailable")
        source = _SOURCES
        scope: dict[str, JsonValue] | None = None
        if self._history_start is not None and cutoff >= self._history_start:
            params["history_start"] = self._history_start
            source = _SCOPED_SOURCES
            prior_sync, prior_portable = session.execute(_PRIOR_COUNTS, params).one()
            scope = {
                "policy": "SERVER_ACCEPTANCE_UTC_V1",
                "start_utc": self._history_start.astimezone(UTC).isoformat().replace("+00:00", "Z"),
                "prior_sync": prior_sync,
                "prior_portable": prior_portable,
            }
        # Check size before fetching payloads into the CPU process. The limit is
        # diagnostic and explicit; it never becomes a silently truncated dataset.
        # Build provenance once; constructing it a second time for the fetch
        # repeats every history join. A rejected or empty batch returns just
        # one row of counters and never transfers its documents to the API.
        params.update(max_facts=MAX_SOURCE_FACTS, max_bytes=MAX_CAPTURE_BYTES // 2)
        rows = session.execute(
            text(
                f"""
                WITH bounded AS MATERIALIZED (
                    SELECT * FROM ({source}) facts LIMIT :limit
                ), bounds AS (
                    SELECT count(*) AS total,
                           coalesce(sum(octet_length(document::text)),0) AS nbytes
                    FROM bounded
                )
                SELECT total, nbytes, document FROM bounds
                LEFT JOIN bounded ON total <= :max_facts AND nbytes <= :max_bytes
                ORDER BY kind, ordinal, identity
                """
            ),
            params,
        ).all()
        count, source_bytes, _ = rows[0]
        status = "COLLECTED"
        facts: list[JsonValue] = []
        if count > MAX_SOURCE_FACTS or source_bytes > MAX_CAPTURE_BYTES // 2:
            status = "SOURCE_LIMIT"
        else:
            facts = [row[2] for row in rows] if count else []
            if any(
                isinstance(fact, dict)
                and fact.get("kind") == "SYNC"
                and fact.get("provenance_matches") is not True
                for fact in facts
            ):
                status = "SOURCE_PROVENANCE_GAP"
        document: dict[str, JsonValue] = {
            "schema": "AUTPLAY_P11_NATIVE_COLLECTION_V2",
            "candidate_scores": candidate_scores_document(scored),
            "producer": "ORIGINAL_REQUEST_TRANSACTION",
            "quality_eligible": False,
            "admission_blocker": "TEMPORAL_SCHEMA2_DATASET_ADAPTER_REQUIRED",
            "collection_status": status,
            "request_id": str(trace.recommendation_request_id),
            "owner_user_id": str(trace.query.user_id),
            "consent_revision": revision,
            "cutoff_at": cutoff.isoformat(),
            "surface": trace.query.surface.value,
            "request": trace.canonical_request,
            "request_sha256": trace.request_sha256,
            "input_snapshot_sha256": snapshot.reference.input_snapshot_sha256,
            "input_snapshot": None,
            "ranking": recommendation_ranking_document(response.items),
            "source_facts": facts,
            "source_count_lower_bound": int(count),
            "candidate_count": len(snapshot.tracks),
            "candidate_policy_cap": recommendation_snapshot_limit(snapshot.policy_version),
            "source_fact_cap": MAX_SOURCE_FACTS,
        }
        if scope is not None:
            # Older V2 readers require the old admission marker and will fail closed.
            document["admission_blocker"] = "SCOPED_HISTORY_REVIEW_REQUIRED"
            document["history_scope"] = scope
        payload = _capture_payload(document, canonical_input)
        if len(payload) > MAX_CAPTURE_BYTES:
            # Preserve the full P11 universe and an explicit rejected-source marker.
            document["source_facts"] = []
            document["collection_status"] = status = "SOURCE_LIMIT"
            payload = _capture_payload(document, canonical_input)
        if len(payload) > MAX_CAPTURE_BYTES:
            raise ValueError("sona_native_capture_envelope_over_cap")
        return PreparedCapture(revision, status, cutoff, payload, sha256(payload).digest())

    def lock_for_publication(
        self, session: Session, owner: UUID, prepared: PreparedCapture | None
    ) -> None:
        self._consent.lock_capture_grant(
            session, owner, None if prepared is None else prepared.revision
        )

    def save(
        self, session: Session, response: RecommendationResponse, prepared: PreparedCapture
    ) -> None:
        trace = response.request
        session.execute(
            text(
                "INSERT INTO ml.sona_native_capture "
                "(request_id,user_id,consent_revision,surface,collection_status,"
                "created_at,retained_until,payload,payload_sha256) "
                "VALUES (:request,:owner,:revision,:surface,:status,:created,:retained,"
                ":payload,:digest)"
            ),
            {
                "request": trace.recommendation_request_id,
                "owner": trace.query.user_id,
                "revision": prepared.revision,
                "surface": trace.query.surface.value,
                "status": prepared.status,
                "created": prepared.cutoff,
                "retained": prepared.cutoff + CAPTURE_RETENTION,
                "payload": prepared.payload,
                "digest": prepared.digest,
            },
        )


def _capture_payload(document: dict[str, JsonValue], canonical_input: bytes) -> bytes:
    # The input already supplied the snapshot hash. Compose the outer object in
    # RFC 8785 key order and use the library to encode the other fields.
    fields = []
    for key in sorted(document, key=lambda value: value.encode("utf-16be")):
        if key == "input_snapshot":
            value = canonical_input
        elif key == "source_facts":
            value = canonical_records(document[key])
        else:
            value = rfc8785.dumps(document[key])
        fields.append(rfc8785.dumps(key) + b":" + value)
    return b"{" + b",".join(fields) + b"}"


def cleanup_native_capture(sessions: Callable[[], Session], *, limit: int = 100) -> int:
    """Run even when collection is disabled and the user makes no new requests."""
    if not 1 <= limit <= 1_000:
        raise ValueError("invalid native capture cleanup limit")
    with sessions() as session, session.begin():
        removed = session.execute(
            text(
                "DELETE FROM ml.sona_native_capture WHERE request_id IN "
                "(SELECT request_id FROM ml.sona_native_capture WHERE retained_until<=now() "
                "ORDER BY retained_until,request_id LIMIT :limit FOR UPDATE SKIP LOCKED) "
                "RETURNING request_id"
            ),
            {"limit": limit},
        ).all()
        return len(removed)
