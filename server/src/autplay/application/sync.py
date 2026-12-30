"""P09 server-side, transaction-owned sync use cases.

The transport remains at-least-once.  This module deliberately stores a terminal ACK
with each inbox row, so a timeout after commit can never reapply an intent.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from typing import Any, Final
from uuid import NAMESPACE_URL, UUID, uuid4, uuid5

import rfc8785
from sqlalchemy import (
    Engine,
    String,
    Uuid,
    bindparam,
    cast,
    delete,
    func,
    select,
    text,
    true,
    update,
)
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.device_platform_evidence import device_has_macos_evidence
from autplay.adapters.postgresql.metadata_cancellation import cancel_removed_metadata
from autplay.adapters.postgresql.models import (
    ArtistCreditNameRow,
    ArtistCreditRow,
    ArtistRow,
    BootstrapSessionRow,
    BootstrapSnapshotItemRow,
    DeviceEventInboxRow,
    DeviceRow,
    DeviceSyncCursorRow,
    IdempotencyRecordRow,
    LibraryEntryRow,
    ListeningEventRow,
    MediumRow,
    PlaylistEntryRow,
    PlaylistRow,
    PortableAccountRecordRow,
    RecommendationItemRow,
    RecommendationRequestRow,
    RecordingRedirectRow,
    RecordingRow,
    ReleaseRow,
    ReleaseTrackRow,
    SyncEventRow,
    TombstoneRow,
    UserInteractionEventRow,
    UserTrackPreferenceRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.adapters.postgresql.resource_limits import lock_resource_admission
from autplay.application.metadata_projection import metadata_view
from autplay.domain.auth import Principal
from autplay.domain.recommendations import FAVORITES_PLAYBACK_SOURCE
from autplay.domain.wave_activities import validate_wave_activity

_MAX_PAYLOAD_BYTES: Final = 262_144
_MAX_BATCH: Final = 100
_MAX_PULL: Final = 500
_EVENT_INSERT_BATCH: Final = 500
_BOOTSTRAP_INSERT_BATCH: Final = 1_000
_BOOTSTRAP_CLEANUP_BATCH: Final = 10_000
_INSERT_BOOTSTRAP_ITEMS = text("""
    INSERT INTO sync.bootstrap_snapshot_item
        (snapshot_id, ordinal, aggregate_type, aggregate_id, server_row_version, payload)
    SELECT :snapshot_id, ordinal, aggregate_type, aggregate_id, server_row_version, payload
    FROM jsonb_to_recordset(:items) AS item (
        ordinal bigint, aggregate_type text, aggregate_id uuid,
        server_row_version bigint, payload jsonb
    )
""").bindparams(bindparam("snapshot_id", type_=Uuid()), bindparam("items", type_=JSONB()))
_OWNER_RECORDING_PAGE_SIZE: Final = 100
CATALOG_EDITION_V1: Final = "CATALOG_EDITION_V1"
PERSONAL_LIBRARY_V1: Final = "PERSONAL_LIBRARY_V1"
PERSONAL_LIBRARY_V2: Final = "PERSONAL_LIBRARY_V2"
CATALOG_ARTIST_ID_V1: Final = "CATALOG_ARTIST_ID_V1"
_CATALOG_AGGREGATES: Final = frozenset(
    {"ARTIST", "ARTIST_CREDIT", "RECORDING_ARTIST_CREDIT", "RELEASE_ARTIST_CREDIT"}
)
_MISSING: Final = object()
_SYNC_OWNER_PUBLISH_LOCK_NAMESPACE: Final = b"autplay-sync-owner-publish-v1"
_SAFE_KEY = __import__("re").compile(r"^[a-z][a-z0-9_]{0,99}$")
_FORBIDDEN = __import__("re").compile(
    r"(^|_)(access_token|refresh_token|token|authorization|password|credential|private_url|"
    r"base_url|filesystem_path|absolute_path|raw_path|raw_search_query|search_query|"
    r"raw_model_features|model_features|feature_vector|debug_text|personal_debug)(_|$)"
)
_GENERIC_EVENT_TYPES: Final = {
    "USER_TRACK_REF_CREATED": "USER_TRACK_REF",
    "USER_TRACK_REF_PATCHED": "USER_TRACK_REF",
    "LIBRARY_ENTRY_UPSERTED": "LIBRARY_ENTRY",
    "USER_TRACK_PREFERENCE_SET": "USER_TRACK_PREFERENCE",
    "PLAYLIST_CREATED": "PLAYLIST",
    "PLAYLIST_METADATA_PATCHED": "PLAYLIST",
    "PLAYLIST_ENTRY_UPSERTED": "PLAYLIST_ENTRY",
    "PLAYLIST_ENTRY_MOVED": "PLAYLIST_ENTRY",
}


class SyncError(ValueError):
    """Stable, non-disclosing protocol error."""

    def __init__(self, code: str, *, retryable: bool = False) -> None:
        self.code, self.retryable = code, retryable
        super().__init__(code)


class _ProjectionConflict(Exception):
    """An owner-scoped optimistic write lost to a newer server version."""


class _AttributionNotFound(Exception):
    """Non-disclosing missing or foreign recommendation pointer."""


@dataclass(frozen=True)
class CatalogArtistProjection:
    """Typed, owner-scoped catalog projection emitted only to capable sync clients."""

    aggregate_type: str
    aggregate_id: UUID
    row_version: int
    payload: dict[str, Any]


class CatalogArtistSyncPublisher:
    """Publish deterministic catalog closure events without deriving identity from names."""

    def publish(
        self, session: Session, owner_user_id: UUID, *, ref_ids: tuple[UUID, ...] | None = None
    ) -> int:
        _acquire_sync_owner_publish_lock(session, owner_user_id)
        resolved_refs = list(
            session.execute(
                select(UserTrackRefRow, TrackMetadataRow)
                .outerjoin(
                    TrackMetadataRow,
                    TrackMetadataRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
                )
                .where(
                    UserTrackRefRow.user_id == owner_user_id,
                    UserTrackRefRow.deleted_at.is_(None),
                    UserTrackRefRow.recording_id.is_not(None),
                    true() if ref_ids is None else UserTrackRefRow.user_track_ref_id.in_(ref_ids),
                )
                .order_by(UserTrackRefRow.user_track_ref_id)
            )
        )
        candidates: list[dict[str, Any]] = []
        for ref, descriptive in resolved_refs:
            payload: dict[str, Any] = {
                "recording_id": str(ref.recording_id),
                "title": ref.raw_title,
                "artist": ref.raw_artist,
                "album": ref.raw_album,
                "duration_ms": ref.raw_duration_ms,
                "resolution_status": ref.resolution_status,
            }
            if descriptive is not None:
                payload["metadata_v1"] = metadata_view(descriptive)
            payload_digest = hashlib.sha256(_canonical_payload_bytes(payload)).hexdigest()
            event_id = uuid5(
                NAMESPACE_URL,
                f"autplay:user-track-ref-projection-v1:{owner_user_id}:"
                f"{ref.user_track_ref_id}:{ref.row_version}:{payload_digest}",
            )
            candidates.append(
                {
                    "event_id": event_id,
                    "user_id": owner_user_id,
                    "origin_device_id": None,
                    "event_type": "USER_TRACK_REF_PATCHED",
                    "schema_version": 1,
                    "aggregate_type": "USER_TRACK_REF",
                    "aggregate_id": ref.user_track_ref_id,
                    "server_row_version": ref.row_version,
                    "operation": "UPSERT",
                    "payload": payload,
                }
            )
        recording_scope = (
            None
            if ref_ids is None
            else tuple(ref.recording_id for ref, _ in resolved_refs if ref.recording_id is not None)
        )
        # Release proofs describe the owner's complete reachable release closure. Keep
        # full publication for recordings attached to releases; fresh standalone imports
        # can publish just their own closure without rescanning the accumulated library.
        if (
            recording_scope
            and session.scalar(
                select(ReleaseTrackRow.release_track_id)
                .where(ReleaseTrackRow.recording_id.in_(recording_scope))
                .limit(1)
            )
            is not None
        ):
            recording_scope = None
        projections = _catalog_artist_projections(session, owner_user_id, recording_scope)
        projections.extend(_edition_tracks(session, owner_user_id, recording_scope))
        return self._publish_projections(session, owner_user_id, projections, candidates)

    def publish_edition(self, session: Session, owner_user_id: UUID, release_id: UUID) -> int:
        """Publish one local edition for existing owner references, without retagging them."""
        _acquire_sync_owner_publish_lock(session, owner_user_id)
        # Derive the entire proof from the same owner visibility as _edition_tracks.
        # A newly added position can change the proof of an already known release.
        scope = tuple(
            session.scalars(
                select(ReleaseTrackRow.recording_id)
                .join(MediumRow, MediumRow.medium_id == ReleaseTrackRow.medium_id)
                .join(UserTrackRefRow, UserTrackRefRow.recording_id == ReleaseTrackRow.recording_id)
                .where(
                    MediumRow.release_id == release_id,
                    UserTrackRefRow.user_id == owner_user_id,
                    UserTrackRefRow.deleted_at.is_(None),
                )
                .distinct()
            )
        )
        if not scope:
            return 0
        # These recordings may appear on other releases. Their owner proofs would
        # be incomplete at this scope, so retain only the requested release's links.
        related = _catalog_artist_projections(session, owner_user_id, scope)
        links = [
            row
            for row in related
            if row.aggregate_type == "RECORDING_ARTIST_CREDIT"
            or (row.aggregate_type == "RELEASE_ARTIST_CREDIT" and row.aggregate_id == release_id)
        ]
        credit_ids = {row.payload["artist_credit_id"] for row in links}
        credits = [
            row
            for row in related
            if row.aggregate_type == "ARTIST_CREDIT" and str(row.aggregate_id) in credit_ids
        ]
        artists = {name["artist_id"] for credit in credits for name in credit.payload["names"]}
        projections = [
            row
            for row in related
            if row.aggregate_type == "ARTIST" and str(row.aggregate_id) in artists
        ]
        projections.extend(credits)
        projections.extend(links)
        projections.extend(
            row
            for row in _edition_tracks(session, owner_user_id, scope)
            if row.payload["release_id"] == str(release_id)
        )
        return self._publish_projections(session, owner_user_id, projections, [])

    @staticmethod
    def _publish_projections(
        session: Session,
        owner_user_id: UUID,
        projections: Sequence[CatalogArtistProjection],
        candidates: list[dict[str, Any]],
    ) -> int:
        for projection in projections:
            # A release's source row_version can stay unchanged while this owner's
            # reachable recording closure changes.  Bind event identity to the full
            # canonical payload so that newly resolved tracks produce a new fact.
            payload_digest = hashlib.sha256(
                _canonical_payload_bytes(projection.payload)
            ).hexdigest()
            event_id = uuid5(
                NAMESPACE_URL,
                f"autplay:catalog-artist-v1:{owner_user_id}:{projection.aggregate_type}:"
                f"{projection.aggregate_id}:{projection.row_version}:{payload_digest}",
            )
            candidates.append(
                {
                    "event_id": event_id,
                    "user_id": owner_user_id,
                    "origin_device_id": None,
                    "event_type": {
                        "EDITION_TRACK": "CATALOG_EDITION_TRACK_UPSERTED",
                        "ARTIST": "CATALOG_ARTIST_UPSERTED",
                        "ARTIST_CREDIT": "CATALOG_ARTIST_CREDIT_UPSERTED",
                        "RECORDING_ARTIST_CREDIT": "CATALOG_RECORDING_CREDIT_LINK_UPSERTED",
                        "RELEASE_ARTIST_CREDIT": "CATALOG_RELEASE_CREDIT_LINK_UPSERTED",
                    }[projection.aggregate_type],
                    "schema_version": 1,
                    "aggregate_type": projection.aggregate_type,
                    "aggregate_id": projection.aggregate_id,
                    "server_row_version": projection.row_version,
                    "operation": "UPSERT",
                    "payload": projection.payload,
                }
            )
        for start in range(0, len(candidates), _EVENT_INSERT_BATCH):
            session.execute(
                pg_insert(SyncEventRow)
                .values(candidates[start : start + _EVENT_INSERT_BATCH])
                .on_conflict_do_nothing(index_elements=[SyncEventRow.event_id])
            )
        return len(candidates)


class OpaqueCursor:
    """Signed cursor carrying only owner, device epoch and server sequence."""

    def __init__(self, secret: bytes) -> None:
        self._secret = secret

    def encode(self, *, user_id: UUID, device_id: UUID, epoch: UUID, sequence: int) -> str:
        body = json.dumps(
            {
                "v": 1,
                "p": "sync",
                "u": str(user_id),
                "d": str(device_id),
                "e": str(epoch),
                "s": sequence,
                "x": int(_now().timestamp()) + 3600,
            },
            separators=(",", ":"),
            sort_keys=True,
        ).encode()
        signature = hmac.new(self._secret, body, hashlib.sha256).digest()
        return base64.urlsafe_b64encode(body + signature).decode().rstrip("=")

    def decode(self, value: str, *, user_id: UUID, device_id: UUID, epoch: UUID) -> int:
        try:
            raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
            body, signature = raw[:-32], raw[-32:]
            if not hmac.compare_digest(
                signature, hmac.new(self._secret, body, hashlib.sha256).digest()
            ):
                raise ValueError
            parsed = json.loads(body)
            if (
                parsed.get("v") != 1
                or parsed.get("p") != "sync"
                or parsed.get("u") != str(user_id)
                or parsed.get("d") != str(device_id)
                or parsed.get("e") != str(epoch)
                or not isinstance(parsed.get("x"), int)
                or parsed["x"] < int(_now().timestamp())
            ):
                raise ValueError
            sequence = parsed["s"]
            if not isinstance(sequence, int) or sequence < 0:
                raise ValueError
            return sequence
        except ValueError, TypeError, json.JSONDecodeError, UnicodeDecodeError:
            raise SyncError("CURSOR_INVALID") from None

    def encode_bootstrap(
        self, *, snapshot_id: UUID, user_id: UUID, device_id: UUID, epoch: UUID, ordinal: int
    ) -> str:
        """Bind a bootstrap continuation to one frozen materialization."""
        body = json.dumps(
            {
                "v": 1,
                "p": "bootstrap",
                "n": str(snapshot_id),
                "u": str(user_id),
                "d": str(device_id),
                "e": str(epoch),
                "o": ordinal,
                "x": int(_now().timestamp()) + 3600,
            },
            separators=(",", ":"),
            sort_keys=True,
        ).encode()
        return (
            base64.urlsafe_b64encode(body + hmac.new(self._secret, body, hashlib.sha256).digest())
            .decode()
            .rstrip("=")
        )

    def decode_bootstrap(
        self, value: str, *, snapshot_id: UUID, user_id: UUID, device_id: UUID, epoch: UUID
    ) -> int:
        try:
            raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
            body, signature = raw[:-32], raw[-32:]
            if not hmac.compare_digest(
                signature, hmac.new(self._secret, body, hashlib.sha256).digest()
            ):
                raise ValueError
            parsed = json.loads(body)
            if (
                parsed.get("v"),
                parsed.get("p"),
                parsed.get("n"),
                parsed.get("u"),
                parsed.get("d"),
                parsed.get("e"),
            ) != (1, "bootstrap", str(snapshot_id), str(user_id), str(device_id), str(epoch)):
                raise ValueError
            if (
                not isinstance(parsed.get("o"), int)
                or parsed["o"] < 0
                or not isinstance(parsed.get("x"), int)
                or parsed["x"] < int(_now().timestamp())
            ):
                raise ValueError
            ordinal = parsed["o"]
            assert isinstance(ordinal, int)
            return ordinal
        except ValueError, TypeError, KeyError, json.JSONDecodeError, UnicodeDecodeError:
            raise SyncError("BOOTSTRAP_SNAPSHOT_INVALID") from None


def cleanup_expired_bootstrap_snapshots(
    sessions: sessionmaker[Session],
    *,
    now: datetime | None = None,
    limit: int = _BOOTSTRAP_CLEANUP_BATCH,
) -> int:
    """Remove one bounded batch from a snapshot whose continuation token has expired."""
    if not 1 <= limit <= _BOOTSTRAP_CLEANUP_BATCH:
        raise ValueError("invalid bootstrap cleanup batch size")
    cutoff = _now() if now is None else now
    with sessions.begin() as session:
        snapshot = session.scalar(
            select(BootstrapSessionRow)
            .where(BootstrapSessionRow.expires_at <= cutoff)
            .order_by(BootstrapSessionRow.expires_at, BootstrapSessionRow.snapshot_id)
            .limit(1)
            .with_for_update(skip_locked=True)
        )
        if snapshot is None:
            return 0
        items = BootstrapSnapshotItemRow
        batch = (
            select(items.ordinal)
            .where(items.snapshot_id == snapshot.snapshot_id)
            .order_by(items.ordinal)
            .limit(limit)
        )
        removed = session.scalars(
            delete(items)
            .where(items.snapshot_id == snapshot.snapshot_id, items.ordinal.in_(batch))
            .returning(items.ordinal)
        ).all()
        if len(removed) < limit:
            session.delete(snapshot)
        return len(removed)


class SyncService:
    """A short-session PostgreSQL implementation of every P09 server operation."""

    def __init__(self, engine: Engine, *, cursor_secret: bytes) -> None:
        self._sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
        self._cursors = OpaqueCursor(cursor_secret)

    def bind(self, principal: Principal, body: dict[str, Any]) -> dict[str, Any]:
        device_id, epoch = _binding(principal, body)
        with self._sessions.begin() as session:
            lock_resource_admission(session)
            # Bind changes no device keys. FOR NO KEY UPDATE keeps writers out but
            # lets push's inbox FK take KEY SHARE while bind waits for its cursor.
            # SQLAlchemy's key_share=True without read=True selects this mode.
            device = session.get(DeviceRow, device_id, with_for_update={"key_share": True})
            if (
                device is None
                or device.user_id != principal.user_id
                or device.revoked_at is not None
            ):
                raise SyncError("BINDING_MISMATCH")
            if device_has_macos_evidence(session, device):
                raise SyncError("BINDING_MISMATCH")
            reset = session.scalar(
                text(
                    "SELECT to_jsonb(user_account)->>'music_reset_id' "
                    "FROM account.user_account WHERE user_id=:id"
                ),
                {"id": principal.user_id},
            )
            if reset is not None and (
                device.music_reset_id is None or str(device.music_reset_id) != reset
            ):
                raise SyncError("ACCOUNT_MUSIC_RESET_REQUIRED")
            device.device_name, device.platform, device.app_version = (
                _string(body, "device_name", 200),
                _enum(body, "platform", {"ANDROID", "WEB", "OTHER"}),
                _string(body, "app_version", 100),
            )
            device.last_seen_at = _now()
            cursor = session.get(DeviceSyncCursorRow, device_id)
            if cursor is None:
                cursor = DeviceSyncCursorRow(device_id=device_id, user_id=principal.user_id)
                session.add(cursor)
            if cursor.journal_epoch is not None and cursor.journal_epoch != epoch:
                raise SyncError("JOURNAL_RESET_REQUIRED")
            cursor.journal_epoch = epoch
            cursor.updated_at = _now()
        return _binding_response(principal, body)

    def push(self, principal: Principal, body: dict[str, Any], request_id: UUID) -> dict[str, Any]:
        device_id, epoch = _binding(principal, body)
        events = body.get("events")
        if not isinstance(events, list) or not 1 <= len(events) <= _MAX_BATCH:
            raise SyncError("REQUEST_VALIDATION_FAILED")
        _ensure_ascending(events)
        acks: list[dict[str, Any]] = []
        for event in events:
            if not isinstance(event, dict):
                raise SyncError("REQUEST_VALIDATION_FAILED")
            with self._sessions.begin() as session:
                acks.append(self._push_one(session, principal, device_id, epoch, event, request_id))
        with self._sessions() as session:
            cursor = session.get(DeviceSyncCursorRow, device_id)
            through = 0 if cursor is None else cursor.last_acked_device_sequence
        return {
            "protocol_version": 1,
            "device_id": str(device_id),
            "server_profile_id": str(body["server_profile_id"]),
            "journal_epoch": str(epoch),
            "acknowledged_through_device_sequence": through,
            "acks": acks,
            "server_time": _iso(_now()),
        }

    def _push_one(
        self,
        session: Session,
        principal: Principal,
        device_id: UUID,
        epoch: UUID,
        event: dict[str, Any],
        request_id: UUID,
    ) -> dict[str, Any]:
        normalized = _event(principal, device_id, event)
        # One device journal is a single ordered stream.  Lock its cursor before any
        # duplicate/sequence decision, so concurrent HTTP retries cannot both accept
        # the same next sequence and surface a uniqueness exception as a 500.
        cursor = session.scalar(
            select(DeviceSyncCursorRow)
            .where(DeviceSyncCursorRow.device_id == device_id)
            .with_for_update()
        )
        if cursor is None or cursor.journal_epoch != epoch:
            return _rejected(normalized, "JOURNAL_RESET_REQUIRED", request_id)
        existing = session.get(DeviceEventInboxRow, normalized["event_id"])
        if existing is not None:
            if existing.request_hash != normalized["request_hash"]:
                return _rejected(normalized, "EVENT_HASH_MISMATCH", request_id)
            return _duplicate(existing.terminal_ack, normalized)
        same_sequence = session.scalar(
            select(DeviceEventInboxRow).where(
                DeviceEventInboxRow.device_id == device_id,
                DeviceEventInboxRow.device_sequence == normalized["device_sequence"],
            )
        )
        if same_sequence is not None:
            return _rejected(normalized, "DEVICE_SEQUENCE_REUSE", request_id)
        scope = f"sync-event:{principal.user_id}:{device_id}:{epoch}"
        idempotency = session.get(IdempotencyRecordRow, (scope, normalized["idempotency_key"]))
        if idempotency is not None:
            if idempotency.request_hash != normalized["request_hash"]:
                return _rejected(normalized, "IDEMPOTENCY_KEY_REUSE", request_id)
            if isinstance(idempotency.response_reference, dict):
                return _duplicate(idempotency.response_reference, normalized)
        expected = cursor.last_acked_device_sequence + 1
        if normalized["device_sequence"] != expected:
            return _rejected(normalized, "DEVICE_SEQUENCE_GAP", request_id, retryable=True)
        inbox = DeviceEventInboxRow(
            event_id=normalized["event_id"],
            device_id=device_id,
            user_id=principal.user_id,
            device_sequence=normalized["device_sequence"],
            event_type=normalized["event_type"],
            schema_version=normalized["schema_version"],
            aggregate_type=normalized["aggregate_type"],
            aggregate_id=normalized["aggregate_id"],
            aggregate_local_id=normalized["aggregate_local_id"],
            idempotency_key=normalized["idempotency_key"],
            base_server_row_version=normalized["base_version"],
            payload=normalized["payload"],
            occurred_at=normalized["occurred_at"],
            request_hash=normalized["request_hash"],
        )
        session.add(inbox)
        ack = self._apply_event(session, principal, normalized, request_id)
        inbox.apply_status = ack["outcome"]
        inbox.error_code = ack.get("error", {}).get("code")
        inbox.terminal_ack = ack
        session.add(
            IdempotencyRecordRow(
                scope=scope,
                idempotency_key=normalized["idempotency_key"],
                request_hash=normalized["request_hash"],
                response_code=200,
                response_reference=ack,
                status="COMPLETED",
                created_at=_now(),
                expires_at=_now() + timedelta(days=30),
            )
        )
        cursor.last_acked_device_sequence = normalized["device_sequence"]
        cursor.updated_at = _now()
        cursor.last_successful_sync_at = _now()
        return ack

    def _apply_event(
        self, session: Session, principal: Principal, event: dict[str, Any], request_id: UUID
    ) -> dict[str, Any]:
        if event["schema_version"] != 1:
            return _rejected(event, "UNSUPPORTED_SCHEMA_VERSION", request_id)
        kind = event["event_type"]
        if kind in {
            "LISTENING_EVENT_RECORDED",
            "RECOMMENDATION_IMPRESSION_RECORDED",
            "RECOMMENDATION_FEEDBACK_RECORDED",
        }:
            _acquire_sync_owner_publish_lock(session, principal.user_id)
            return self._apply_interaction(session, principal, event, request_id)
        if kind in _GENERIC_EVENT_TYPES or kind == "AGGREGATE_DELETED":
            _acquire_sync_owner_publish_lock(session, principal.user_id)
            return self._apply_generic(session, principal, event, request_id)
        return _rejected(event, "UNSUPPORTED_EVENT_TYPE", request_id)

    def _apply_interaction(
        self, session: Session, principal: Principal, event: dict[str, Any], request_id: UUID
    ) -> dict[str, Any]:
        kind = event["event_type"]
        if event["event_id"] != event["aggregate_local_id"]:
            return _rejected(event, "EVENT_AGGREGATE_ID_MISMATCH", request_id)
        payload = event["payload"]
        recommendation = payload.get("recommendation")
        expected_aggregate = (
            "LISTENING_EVENT" if kind == "LISTENING_EVENT_RECORDED" else "USER_INTERACTION_EVENT"
        )
        if (
            event["aggregate_type"] != expected_aggregate
            or payload.get("interaction_type") != kind
            or (recommendation is not None and not isinstance(recommendation, dict))
        ):
            return _rejected(event, "REQUEST_VALIDATION_FAILED", request_id)
        if recommendation is not None:
            assert isinstance(recommendation, dict)
        try:
            attribution = _validate_attribution(session, principal, recommendation)
            if kind == "LISTENING_EVENT_RECORDED":
                return self._apply_listening(session, principal, event, attribution, request_id)
            if kind == "RECOMMENDATION_IMPRESSION_RECORDED" and (
                attribution is None
                or attribution[3] is None
                or not isinstance(recommendation, dict)
                or type(recommendation.get("display_position")) is not int
                or not 1 <= recommendation["display_position"] <= 1000
            ):
                return _rejected(event, "REQUEST_VALIDATION_FAILED", request_id)
            if kind == "RECOMMENDATION_FEEDBACK_RECORDED":
                if (
                    attribution is None
                    or attribution[4] is None
                    or payload.get("feedback_type") not in {"SELECTED", "DISMISSED"}
                ):
                    return _rejected(event, "REQUEST_VALIDATION_FAILED", request_id)
                impression = session.get(UserInteractionEventRow, attribution[4])
                # Deliberately non-disclosing: missing, foreign and non-causal IDs all map alike.
                if (
                    impression is None
                    or impression.user_id != principal.user_id
                    or impression.device_id != principal.device_id
                    or impression.event_type != "RECOMMENDATION_IMPRESSION_RECORDED"
                    or impression.recommendation_request_id != attribution[0]
                    or impression.recording_id != attribution[1]
                    or impression.source_rank != attribution[2]
                    or (attribution[3] is not None and impression.presentation_id != attribution[3])
                ):
                    return _rejected(event, "ATTRIBUTION_NOT_FOUND", request_id)
        except _AttributionNotFound:
            return _rejected(event, "ATTRIBUTION_NOT_FOUND", request_id)
        except KeyError, TypeError, ValueError, SyncError:
            return _rejected(event, "REQUEST_VALIDATION_FAILED", request_id)
        interaction = UserInteractionEventRow(
            interaction_id=event["event_id"],
            user_id=principal.user_id,
            device_id=principal.device_id,
            event_type=kind,
            recommendation_request_id=None if attribution is None else attribution[0],
            recording_id=None if attribution is None else attribution[1],
            source_rank=None if attribution is None else attribution[2],
            presentation_id=None if attribution is None else attribution[3],
            impression_interaction_id=None if attribution is None else attribution[4],
            payload=payload,
            created_at=_now(),
        )
        if kind == "RECOMMENDATION_IMPRESSION_RECORDED" and interaction.presentation_id is None:
            return _rejected(event, "REQUEST_VALIDATION_FAILED", request_id)
        # The unique presentation index turns different-ID semantic retries into a safe
        # terminal result.
        if kind == "RECOMMENDATION_IMPRESSION_RECORDED" and interaction.presentation_id is not None:
            # Device cursor locks do not serialize different devices. Lock the semantic
            # presentation identity so check-and-insert is race-safe across an owner.
            semantic_key = ":".join(
                (
                    str(principal.user_id),
                    str(interaction.presentation_id),
                    str(interaction.recommendation_request_id),
                    str(interaction.source_rank),
                )
            )
            session.execute(
                text("SELECT pg_advisory_xact_lock(hashtextextended(:semantic_key, 0))"),
                {"semantic_key": semantic_key},
            )
            present = session.scalar(
                select(UserInteractionEventRow.interaction_id).where(
                    UserInteractionEventRow.user_id == principal.user_id,
                    UserInteractionEventRow.presentation_id == interaction.presentation_id,
                    UserInteractionEventRow.recommendation_request_id
                    == interaction.recommendation_request_id,
                    UserInteractionEventRow.source_rank == interaction.source_rank,
                )
            )
            if present is not None:
                return _rejected(event, "IMPRESSION_ALREADY_RECORDED", request_id)
        session.add(interaction)
        sync_event = SyncEventRow(
            event_id=event["event_id"],
            user_id=principal.user_id,
            origin_device_id=principal.device_id,
            event_type=kind,
            schema_version=event["schema_version"],
            aggregate_type=event["aggregate_type"],
            aggregate_id=event["aggregate_id"],
            payload=payload,
            operation="UPSERT",
            server_row_version=1,
        )
        session.add(sync_event)
        session.flush()
        return _applied(event, 1)

    def _apply_listening(
        self,
        session: Session,
        principal: Principal,
        event: dict[str, Any],
        attribution: tuple[UUID, UUID, int, UUID | None, UUID | None] | None,
        request_id: UUID,
    ) -> dict[str, Any]:
        """Persist the canonical listening projection as well as its sync event."""
        payload = event["payload"]
        try:
            ref = _resolve_track_ref(session, principal, event)
            recording = _uuid_optional(payload, "recording_id")
            if (
                recording is not None
                and ref.recording_id is not None
                and recording != ref.recording_id
            ):
                raise ValueError("recording mismatch")
            origin = _enum(
                payload, "event_origin", {"ORGANIC", "RECOMMENDED", "PLAYLIST", "SEARCH", "WAVE"}
            )
            context = _enum(
                payload, "context", {"GENERAL", "WORKOUT", "CYCLING", "WORK", "SLEEP", "PARTY"}
            )
            feedback = _enum(payload, "explicit_feedback", {"NONE", "LIKE", "DISLIKE"})
            if origin == "RECOMMENDED" and attribution is None:
                raise ValueError("recommendation required")
            # The journal occurrence is when playback closed. Newer clients send its start too.
            occurred_at = event["occurred_at"]
            started_at = occurred_at
            started_ms = payload.get("started_at_ms")
            if payload.get("playback_source") == FAVORITES_PLAYBACK_SOURCE and (
                origin != "ORGANIC" or attribution is not None or started_ms is None
            ):
                raise ValueError("invalid Favorites playback source")
            if started_ms is not None:
                if type(started_ms) is not int or not 0 <= started_ms <= int(
                    occurred_at.timestamp() * 1000
                ):
                    raise ValueError("started_at_ms")
                started_at = datetime.fromtimestamp(started_ms / 1000, UTC)
            played = _nonnegative_bounded(payload, "played_ms", 604_800_000)
            duration = _nullable_range(payload, "track_duration_ms", 1, 604_800_000)
            ratio = payload.get("completion_ratio")
            if ratio is not None and (not isinstance(ratio, int | float) or not 0 <= ratio <= 1):
                raise ValueError("ratio")
            if not isinstance(payload.get("excluded_from_taste"), bool):
                raise ValueError("excluded")
            if "wave_activity" in payload:
                validate_wave_activity(
                    payload["wave_activity"], origin, payload["excluded_from_taste"]
                )
            # A pre-ACK local ID can be specific to the originating profile. Publish the
            # resolved owner reference, keeping the original payload and its inbox hash intact.
            if payload.get("server_user_track_ref_id") is None:
                payload = {**payload, "server_user_track_ref_id": str(ref.user_track_ref_id)}
                _canonical_payload_bytes(payload)
        except KeyError, TypeError, ValueError, SyncError, _ProjectionConflict:
            return _rejected(event, "REQUEST_VALIDATION_FAILED", request_id)
        event_id = event["event_id"]
        inserted = session.scalar(
            pg_insert(ListeningEventRow)
            .values(
                listening_event_id=event_id,
                user_id=principal.user_id,
                device_id=principal.device_id,
                user_track_ref_id=ref.user_track_ref_id,
                recording_id=recording,
                started_at=started_at,
                played_ms=played,
                track_duration_ms=duration,
                completion_ratio=ratio,
                event_origin=origin,
                context=context,
                recommendation_request_id=None if attribution is None else attribution[0],
                explicit_feedback=feedback,
                excluded_from_taste=payload["excluded_from_taste"],
                created_at=_now(),
            )
            .on_conflict_do_nothing(index_elements=[ListeningEventRow.listening_event_id])
            .returning(ListeningEventRow.listening_event_id)
        )
        if inserted is None:
            # Portable account sync can save the same playback before its native journal arrives.
            existing = session.get(ListeningEventRow, event_id)
            if (
                existing is None
                or existing.user_id != principal.user_id
                or existing.played_ms != played
                or (existing.excluded_from_taste and "wave_activity" in payload)
                or abs(existing.started_at - started_at) >= timedelta(milliseconds=1)
            ):
                return _rejected(event, "EVENT_HASH_MISMATCH", request_id)
            if "wave_activity" in payload:
                portable = session.scalar(
                    select(PortableAccountRecordRow.document).where(
                        PortableAccountRecordRow.user_id == principal.user_id,
                        PortableAccountRecordRow.kind == "LISTENING",
                        PortableAccountRecordRow.document["event_ids"].op("?")(str(event_id)),
                    )
                )
                if portable and (
                    portable["excluded_from_taste"]
                    or portable["event_origin"] not in ("WAVE", "RECOMMENDED")
                    or portable.get("wave_activity", payload["wave_activity"])
                    != payload["wave_activity"]
                ):
                    return _rejected(event, "EVENT_HASH_MISMATCH", request_id)
            if existing.user_track_ref_id != ref.user_track_ref_id:
                existing_ref = session.get(UserTrackRefRow, existing.user_track_ref_id)
                if (
                    existing_ref is None
                    or ref.recording_id is None
                    or existing_ref.recording_id != ref.recording_id
                ):
                    return _rejected(event, "EVENT_HASH_MISMATCH", request_id)
                payload = {**payload, "server_user_track_ref_id": str(existing.user_track_ref_id)}
        session.add(
            SyncEventRow(
                event_id=event["event_id"],
                user_id=principal.user_id,
                origin_device_id=principal.device_id,
                event_type=event["event_type"],
                schema_version=event["schema_version"],
                aggregate_type=event["aggregate_type"],
                aggregate_id=event["aggregate_id"],
                payload=payload,
                operation="UPSERT",
                server_row_version=1,
            )
        )
        session.flush()
        return _applied(event, 1)

    def _apply_generic(
        self, session: Session, principal: Principal, event: dict[str, Any], request_id: UUID
    ) -> dict[str, Any]:
        """Apply a P07 projection in the already-open inbox transaction."""
        if (
            event["event_type"] != "AGGREGATE_DELETED"
            and event["aggregate_type"] != _GENERIC_EVENT_TYPES[event["event_type"]]
        ):
            return _rejected(event, "UNSUPPORTED_AGGREGATE_TYPE", request_id)
        created_library_entries: list[LibraryEntryRow] = []
        try:
            # Keep the durable inbox/terminal ACK in the outer transaction while
            # guaranteeing that a rejected projection cannot leak dirty ORM state.
            # SQLAlchemy flushes the pending inbox before opening this savepoint;
            # all projection reads and mutations happen only after it exists.
            with session.begin_nested():
                row, operation, rebalanced_entries = self._generic_row(
                    session, principal, event, created_library_entries
                )
                for related_entry in rebalanced_entries:
                    related_entry.updated_at = _now()
                session.flush()
                if (isinstance(row, LibraryEntryRow) and row.removed_at is not None) or (
                    isinstance(row, UserTrackRefRow) and row.deleted_at is not None
                ):
                    cancel_removed_metadata(session, principal.user_id, row.user_track_ref_id)
                # PostgreSQL owns row_version through BEFORE UPDATE triggers. A
                # collision-free rebalance can require two physical updates, so
                # refresh the final versions before constructing ACK/event facts.
                session.refresh(row, attribute_names=["row_version"])
                for related_entry in rebalanced_entries:
                    session.refresh(related_entry, attribute_names=["row_version"])
                    session.add(
                        SyncEventRow(
                            event_id=uuid5(
                                NAMESPACE_URL,
                                "autplay:playlist-rebalance-v1:"
                                f"{event['event_id']}:{related_entry.playlist_entry_id}:"
                                f"{related_entry.row_version}:{related_entry.position_key}",
                            ),
                            user_id=principal.user_id,
                            origin_device_id=principal.device_id,
                            event_type="PLAYLIST_ENTRY_MOVED",
                            schema_version=event["schema_version"],
                            aggregate_type="PLAYLIST_ENTRY",
                            aggregate_id=related_entry.playlist_entry_id,
                            payload=_playlist_entry_sync_payload(related_entry),
                            operation="UPSERT",
                            server_row_version=related_entry.row_version,
                        )
                    )
                session.flush()
        except _ProjectionConflict:
            conflict = _conflict(event)
            if event["event_type"] == "PLAYLIST_ENTRY_MOVED":
                conflicting_entry = session.scalar(
                    select(PlaylistEntryRow)
                    .join(PlaylistRow, PlaylistRow.playlist_id == PlaylistEntryRow.playlist_id)
                    .where(
                        PlaylistEntryRow.playlist_entry_id == event["aggregate_id"],
                        PlaylistEntryRow.removed_at.is_(None),
                        PlaylistRow.owner_user_id == principal.user_id,
                        PlaylistRow.deleted_at.is_(None),
                    )
                )
                if conflicting_entry is not None:
                    conflict["conflict"]["server_snapshot"] = {
                        "position_key": conflicting_entry.position_key,
                        "server_row_version": conflicting_entry.row_version,
                    }
            return conflict
        except KeyError, TypeError, ValueError:
            return _rejected(event, "REQUEST_VALIDATION_FAILED", request_id)
        version = int(getattr(row, "row_version", 1))
        published_payload = (
            _playlist_entry_sync_payload(row)
            if operation == "UPSERT" and isinstance(row, PlaylistEntryRow)
            else event["payload"]
        )
        if isinstance(row, UserTrackPreferenceRow) and operation == "UPSERT":
            # Freeze the owner-verified identity at acceptance, before a library rebind.
            reference = session.get(UserTrackRefRow, row.user_track_ref_id)
            if reference is None or reference.user_id != principal.user_id:
                raise ValueError("preference reference lost")
            published_payload = {
                **published_payload,
                "accepted_recording_id": str(reference.recording_id)
                if reference.recording_id
                else None,
                "server_user_track_ref_id": str(row.user_track_ref_id),
                "rating": row.rating,
                "liked_at_ms": row.liked_at_ms,
                "updated_at_ms": int(row.updated_at.timestamp() * 1000),
            }
        if isinstance(row, UserTrackRefRow) and event["payload"].get("shared_playlist_id"):
            published_payload = {**published_payload, "resolution_status": "CATALOG_ONLY"}
        session.add(
            SyncEventRow(
                event_id=event["event_id"],
                user_id=principal.user_id,
                origin_device_id=principal.device_id,
                event_type=event["event_type"],
                schema_version=event["schema_version"],
                aggregate_type=event["aggregate_type"],
                aggregate_id=event["aggregate_id"],
                payload=published_payload,
                operation=operation,
                server_row_version=version,
            )
        )
        if created_library_entries:
            # Publish the parent before its relation, including when pull pages split here.
            # The projection, both events and the inbox ACK share the outer transaction.
            session.flush()
            for entry in created_library_entries:
                session.add(
                    SyncEventRow(
                        event_id=uuid5(
                            NAMESPACE_URL,
                            f"autplay:nested-library-v1:{event['event_id']}:{entry.library_entry_id}",
                        ),
                        user_id=principal.user_id,
                        origin_device_id=principal.device_id,
                        event_type="LIBRARY_ENTRY_UPSERTED",
                        schema_version=1,
                        aggregate_type="LIBRARY_ENTRY",
                        aggregate_id=entry.library_entry_id,
                        payload={
                            "server_user_track_ref_id": str(entry.user_track_ref_id),
                            "source": entry.source,
                            "availability_status": entry.availability_status,
                        },
                        operation="UPSERT",
                        server_row_version=entry.row_version,
                    )
                )
        if operation == "DELETE":
            session.flush()
            session.add(
                TombstoneRow(
                    user_id=principal.user_id,
                    aggregate_type=event["aggregate_type"],
                    aggregate_id=event["aggregate_id"],
                    deleted_by_event_id=event["event_id"],
                    deleted_at=_now(),
                    retain_until=_now() + timedelta(days=30),
                )
            )
        return _applied(event, version)

    def _generic_row(
        self,
        session: Session,
        principal: Principal,
        event: dict[str, Any],
        created_library_entries: list[LibraryEntryRow],
    ) -> tuple[object, str, tuple[PlaylistEntryRow, ...]]:
        kind, payload, aggregate_id, base, now = (
            event["event_type"],
            event["payload"],
            event["aggregate_id"],
            event["base_version"],
            _now(),
        )
        row: Any
        if kind == "AGGREGATE_DELETED":
            models: dict[str, type[Any]] = {
                "USER_TRACK_REF": UserTrackRefRow,
                "LIBRARY_ENTRY": LibraryEntryRow,
                "PLAYLIST": PlaylistRow,
                "PLAYLIST_ENTRY": PlaylistEntryRow,
            }
            model = models.get(event["aggregate_type"])
            if model is None:
                raise ValueError("aggregate type")
            row = session.get(model, aggregate_id)
            if row is None:
                raise _ProjectionConflict
            if isinstance(row, PlaylistEntryRow):
                parent = _owned_row(session, PlaylistRow, row.playlist_id, principal)
                if parent.deleted_at is not None:
                    raise _ProjectionConflict
            else:
                _owner(row, principal)
            if isinstance(row, PlaylistRow) and base is None and event["local_identity_only"]:
                base = _prior_playlist_version(session, principal, event)
            _require_version(row, base)
            if isinstance(row, PlaylistRow):
                session.execute(
                    update(PlaylistEntryRow)
                    .where(
                        PlaylistEntryRow.playlist_id == row.playlist_id,
                        PlaylistEntryRow.removed_at.is_(None),
                    )
                    .values(
                        removed_at=now, updated_at=now, row_version=PlaylistEntryRow.row_version + 1
                    )
                )
            if not hasattr(row, "removed_at") and not hasattr(row, "deleted_at"):
                raise ValueError("append only")
            if hasattr(row, "removed_at"):
                row.removed_at = now
            else:
                row.deleted_at = now
            row.updated_at, row.row_version = now, row.row_version + 1
            return row, "DELETE", ()
        if kind == "USER_TRACK_REF_CREATED":
            if base is not None:
                raise _ProjectionConflict
            shared_id = _uuid_optional(payload, "shared_playlist_id")
            track_index = _optional_int(payload, "shared_track_index")
            if shared_id is not None and (track_index is None or not 0 <= track_index < 10_000):
                raise ValueError("shared_track_index")
            row = UserTrackRefRow(
                user_track_ref_id=aggregate_id,
                user_id=principal.user_id,
                resolution_status="UNRESOLVED",
                raw_title=_optional_string(payload, "title"),
                raw_artist=_optional_string(payload, "artist"),
                raw_album=_optional_string(payload, "album"),
                raw_duration_ms=_optional_int(payload, "duration_ms"),
                created_at=now,
                updated_at=now,
            )
            session.add(row)
            if shared_id is not None:
                # Only a catalog identity verified when publishing can attach import evidence.
                # A portable copy from another server still retains its descriptive metadata.
                session.flush()
                session.execute(
                    text("""
                    INSERT INTO playlist.imported_track_reference
                        (user_track_ref_id, source_recording_id)
                    VALUES (:ref, (SELECT CAST(
                        ((document->'tracks')->CAST(:idx AS integer))->>'recording_id' AS uuid)
                        FROM playlist.shared_snapshot WHERE token=:share
                          AND document->>'format'='autplay-playlist-v1'))
                """),
                    {"ref": aggregate_id, "share": shared_id, "idx": track_index},
                )
                external_id = session.scalar(
                    text("""
                    SELECT x.external_reference_id FROM playlist.shared_snapshot s
                    JOIN identity.external_reference x ON x.external_id =
                        ((s.document->'tracks')->CAST(:idx AS integer))->>'recording_mbid'
                    JOIN identity.source_provider sp USING(provider_id)
                    WHERE s.token=:share AND s.document->>'format'='autplay-playlist-v1'
                      AND sp.provider_key='musicbrainz' AND sp.deleted_at IS NULL
                      AND x.external_entity_type='RECORDING' AND x.deleted_at IS NULL
                """),
                    {"share": shared_id, "idx": track_index},
                )
                if external_id:
                    from autplay.adapters.postgresql.models import UserTrackRefExternalReferenceRow

                    session.add(
                        UserTrackRefExternalReferenceRow(
                            user_track_ref_id=aggregate_id,
                            external_reference_id=external_id,
                            relation_role="IMPORT_EVIDENCE",
                        )
                    )
            nested_entry_id = _uuid_optional(payload, "library_entry_local_id")
            if (
                nested_entry_id is not None
                and session.get(LibraryEntryRow, nested_entry_id) is None
            ):
                nested_entry = LibraryEntryRow(
                    library_entry_id=nested_entry_id,
                    user_id=principal.user_id,
                    user_track_ref_id=row.user_track_ref_id,
                    source="IMPORT",
                    availability_status="PENDING",
                    added_at=now,
                    created_at=now,
                    updated_at=now,
                )
                session.add(nested_entry)
                created_library_entries.append(nested_entry)
            return row, "UPSERT", ()
        if kind == "USER_TRACK_REF_PATCHED":
            row = _owned_row(session, UserTrackRefRow, aggregate_id, principal)
            _require_version(row, base)
            updates = {
                field: _optional_string(payload, key)
                for field, key in (
                    ("raw_title", "title"),
                    ("raw_artist", "artist"),
                    ("raw_album", "album"),
                )
                if key in payload
            }
            for field, value in updates.items():
                setattr(row, field, value)
            row.updated_at, row.row_version = now, row.row_version + 1
            return row, "UPSERT", ()
        if kind == "LIBRARY_ENTRY_UPSERTED":
            removed = payload.get("removed_at_ms")
            if removed is not None and type(removed) is not int:
                raise ValueError("removed")
            row = session.get(LibraryEntryRow, aggregate_id)
            ref_id = _uuid_optional_alias(payload, "user_track_ref_id", "local_user_track_ref_id")
            if row is None:
                if base is not None:
                    raise _ProjectionConflict
                if ref_id is None:
                    raise ValueError("missing ref")
                ref = _owned_row(session, UserTrackRefRow, ref_id, principal)
                cancel_removed_metadata(session, principal.user_id, ref.user_track_ref_id)
                row = LibraryEntryRow(
                    library_entry_id=aggregate_id,
                    user_id=principal.user_id,
                    user_track_ref_id=ref.user_track_ref_id,
                    removed_at=now if removed is not None else None,
                    source=_enum_default(
                        payload,
                        "source",
                        {"LOCAL", "IMPORT", "SEARCH", "SHARE", "RESTORE"},
                        "IMPORT",
                    ),
                    availability_status=_enum_default(
                        payload,
                        "availability_status",
                        {"LOCAL", "VAULT", "EXTERNAL", "PENDING", "NOT_FOUND", "AMBIGUOUS"},
                        "PENDING",
                    ),
                    added_at=now,
                    created_at=now,
                    updated_at=now,
                )
                session.add(row)
            else:
                _owner(row, principal)
                _require_version(row, base)
                if row.removed_at is not None and removed is None:
                    cancel_removed_metadata(session, principal.user_id, row.user_track_ref_id)
                row.removed_at = now if removed is not None else None
                row.updated_at = now
                row.row_version += 1
            return row, "UPSERT", ()
        if kind == "USER_TRACK_PREFERENCE_SET":
            if "accepted_recording_id" in payload:
                raise ValueError("reserved preference field")
            ref_id = _resolve_track_ref(session, principal, event).user_track_ref_id
            preference = _enum(payload, "preference", {"NEUTRAL", "LIKED", "DISLIKED"})
            excluded_from_taste = _boolean(payload, "excluded_from_taste")
            liked_at = payload.get("liked_at_ms")
            if liked_at is not None and (
                type(liked_at) is not int
                or not 0 <= liked_at <= 8_640_000_000_000_000
                or preference != "LIKED"
            ):
                raise ValueError("liked_at_ms")
            row = session.get(UserTrackPreferenceRow, ref_id)
            if row is None:
                if base is not None:
                    raise _ProjectionConflict
                row = UserTrackPreferenceRow(
                    user_track_ref_id=ref_id,
                    preference=preference,
                    liked_at_ms=liked_at,
                    excluded_from_taste=excluded_from_taste,
                    updated_by_event_id=None,
                    created_at=now,
                    updated_at=now,
                )
                session.add(row)
            else:
                _require_version(row, base) if base is not None else None
                if preference != "LIKED" or row.liked_at_ms is None:
                    row.liked_at_ms = liked_at
                row.preference = preference
                row.excluded_from_taste = excluded_from_taste
                row.updated_by_event_id, row.updated_at = None, now
                row.row_version += 1
            return row, "UPSERT", ()
        if kind == "PLAYLIST_CREATED":
            if base is not None:
                raise _ProjectionConflict
            row = PlaylistRow(
                playlist_id=aggregate_id,
                owner_user_id=principal.user_id,
                name=_string(payload, "name", 500),
                description=_optional_string(payload, "description"),
                visibility="PRIVATE",
                playlist_type="MANUAL",
                created_at=now,
                updated_at=now,
            )
            session.add(row)
            return row, "UPSERT", ()
        if kind == "PLAYLIST_METADATA_PATCHED":
            row = _owned_row(session, PlaylistRow, aggregate_id, principal)
            _require_version(row, base)
            has_name = "name" in payload
            has_description = "description" in payload
            name = _string(payload, "name", 500) if has_name else ""
            description = _optional_string(payload, "description") if has_description else None
            if has_name:
                row.name = name
            if has_description:
                row.description = description
            row.updated_at, row.row_version = now, row.row_version + 1
            return row, "UPSERT", ()
        if kind not in {"PLAYLIST_ENTRY_UPSERTED", "PLAYLIST_ENTRY_MOVED"}:
            raise ValueError("event type")
        entry = session.get(PlaylistEntryRow, aggregate_id)
        playlist_id = _uuid_optional_alias(payload, "playlist_id", "local_playlist_id")
        if playlist_id is None:
            if entry is None:
                raise ValueError("playlist required")
            playlist_id = entry.playlist_id
        playlist = _owned_row(session, PlaylistRow, playlist_id, principal)
        if playlist.deleted_at is not None:
            raise _ProjectionConflict
        if entry is None:
            if base is not None:
                raise _ProjectionConflict
            ref_id = _uuid_optional_alias(payload, "user_track_ref_id", "local_user_track_ref_id")
            if ref_id is None:
                raise ValueError("track ref required")
            ref_id = _resolve_track_ref(session, principal, event).user_track_ref_id
            position_key, rebalanced_entries = _playlist_position(
                session, playlist.playlist_id, payload, aggregate_id
            )
            entry = PlaylistEntryRow(
                playlist_entry_id=aggregate_id,
                playlist_id=playlist.playlist_id,
                user_track_ref_id=ref_id,
                position_key=position_key,
                added_by_user_id=principal.user_id,
                added_at=now,
                created_at=now,
                updated_at=now,
            )
            session.add(entry)
        else:
            if entry.playlist_id != playlist.playlist_id:
                raise _ProjectionConflict
            if kind == "PLAYLIST_ENTRY_MOVED" and base is None and event["local_identity_only"]:
                base = _prior_playlist_version(session, principal, event)
            _require_version(entry, base)
            entry.position_key, rebalanced_entries = _playlist_position(
                session, playlist.playlist_id, payload, aggregate_id
            )
            entry.updated_at = now
            entry.row_version += 1
        return entry, "UPSERT", rebalanced_entries

    def pull(self, principal: Principal, body: dict[str, Any]) -> dict[str, Any]:
        device_id, epoch = _binding(principal, body)
        limit = body.get("limit", 100)
        if not isinstance(limit, int) or not 1 <= limit <= _MAX_PULL:
            raise SyncError("REQUEST_VALIDATION_FAILED")
        token = body.get("cursor")
        sequence = (
            0
            if token is None
            else self._cursors.decode(
                str(token), user_id=principal.user_id, device_id=device_id, epoch=epoch
            )
        )
        capabilities = _capabilities(body)
        catalog_visible = _catalog_enabled(body)
        with self._sessions.begin() as session:
            cursor = session.get(DeviceSyncCursorRow, device_id)
            if cursor is None or cursor.journal_epoch != epoch:
                raise SyncError("JOURNAL_RESET_REQUIRED")
            if CATALOG_EDITION_V1 in capabilities:
                from autplay.adapters.postgresql.shared_catalog import (
                    refresh_playlist_catalog_handles,
                )

                refresh_playlist_catalog_handles(session, principal.user_id)
            rows = list(
                session.scalars(
                    select(SyncEventRow)
                    .where(
                        SyncEventRow.user_id == principal.user_id,
                        SyncEventRow.server_sequence > sequence,
                    )
                    .order_by(SyncEventRow.server_sequence)
                    .limit(limit + 1)
                )
            )
            if PERSONAL_LIBRARY_V2 in capabilities:
                limit = _mobile_page_size(rows, limit)
            page, more = rows[:limit], len(rows) > limit
            library_ids = [
                row.aggregate_id
                for row in page
                if row.aggregate_type == "LIBRARY_ENTRY" and row.operation == "UPSERT"
            ]
            personal_library = bool({PERSONAL_LIBRARY_V1, PERSONAL_LIBRARY_V2} & capabilities)
            catalog_only = (
                _catalog_only_entries(session, principal.user_id, library_ids)
                if personal_library
                else None
            )
            delete_ids = [row.event_id for row in page if row.operation == "DELETE"]
            tombstones = {
                row.deleted_by_event_id: row
                for row in session.scalars(
                    select(TombstoneRow).where(TombstoneRow.deleted_by_event_id.in_(delete_ids))
                )
            }
            next_sequence = page[-1].server_sequence if page else sequence
            # A response is not an ACK. Advance only when its cursor comes back on
            # the following pull, preventing process death after receive from losing events.
            cursor.last_pulled_server_sequence = max(cursor.last_pulled_server_sequence, sequence)
            cursor.updated_at = _now()
        next_cursor = self._cursors.encode(
            user_id=principal.user_id, device_id=device_id, epoch=epoch, sequence=next_sequence
        )
        return {
            "protocol_version": 1,
            "device_id": str(device_id),
            "server_profile_id": str(body["server_profile_id"]),
            "journal_epoch": str(epoch),
            "from_cursor": token,
            "next_cursor": next_cursor,
            **(
                {"personal_library_version": 2 if PERSONAL_LIBRARY_V2 in capabilities else 1}
                if personal_library
                else {}
            ),
            "has_more": more,
            "events": [
                _server_event(row, tombstones.get(row.event_id), catalog_only=catalog_only)
                for row in page
                if (
                    row.event_type != "PORTABLE_TRACK_PREFERENCE_PROJECTED"
                    or PERSONAL_LIBRARY_V2 in capabilities
                )
                and (catalog_visible or row.aggregate_type not in _CATALOG_AGGREGATES)
                and (row.aggregate_type != "EDITION_TRACK" or CATALOG_EDITION_V1 in capabilities)
            ],
            "server_time": _iso(_now()),
        }

    def bootstrap(self, principal: Principal, body: dict[str, Any]) -> dict[str, Any]:
        device_id, epoch = _binding(principal, body)
        snapshot_id = _uuid_optional(body, "snapshot_id")
        page_token = body.get("page_token")
        with self._sessions.begin() as session:
            # High-water and owner projections must share one stable MVCC snapshot.
            session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"))
            if snapshot_id is None:
                high = session.scalar(
                    select(func.coalesce(func.max(SyncEventRow.server_sequence), 0)).where(
                        SyncEventRow.user_id == principal.user_id
                    )
                )
                snapshot = BootstrapSessionRow(
                    snapshot_id=uuid4(),
                    user_id=principal.user_id,
                    device_id=device_id,
                    journal_epoch=epoch,
                    capabilities=sorted(_effective_capabilities(body)),
                    high_water_server_sequence=int(high or 0),
                    created_at=_now(),
                    expires_at=_now() + timedelta(hours=1),
                )
                session.add(snapshot)
                session.flush()
                snapshot_id = snapshot.snapshot_id
                projections = _bootstrap_projections(
                    session,
                    principal.user_id,
                    include_catalog_artist=_catalog_enabled(body),
                    include_editions=CATALOG_EDITION_V1 in _capabilities(body),
                    personal_library=bool(
                        {PERSONAL_LIBRARY_V1, PERSONAL_LIBRARY_V2} & set(snapshot.capabilities)
                    ),
                    include_preferences=PERSONAL_LIBRARY_V2 in snapshot.capabilities,
                )
                # Bind each batch as one value so SQL compilation does not scale
                # with the number of fields in a large snapshot.
                for start in range(0, len(projections), _BOOTSTRAP_INSERT_BATCH):
                    batch = [
                        {
                            "ordinal": ordinal,
                            "aggregate_type": kind,
                            "aggregate_id": str(identity),
                            "server_row_version": version,
                            "payload": payload,
                        }
                        for ordinal, (kind, identity, version, payload) in enumerate(
                            projections[start : start + _BOOTSTRAP_INSERT_BATCH], start=start + 1
                        )
                    ]
                    session.execute(
                        _INSERT_BOOTSTRAP_ITEMS, {"snapshot_id": snapshot_id, "items": batch}
                    )
            else:
                existing_snapshot = session.get(BootstrapSessionRow, snapshot_id)
                if (
                    existing_snapshot is None
                    or existing_snapshot.user_id != principal.user_id
                    or existing_snapshot.device_id != device_id
                    or existing_snapshot.journal_epoch != epoch
                    or existing_snapshot.expires_at <= _now()
                ):
                    raise SyncError("BOOTSTRAP_SNAPSHOT_INVALID")
                snapshot = existing_snapshot
            start = (
                0
                if page_token is None
                else self._cursors.decode_bootstrap(
                    str(page_token),
                    snapshot_id=snapshot.snapshot_id,
                    user_id=principal.user_id,
                    device_id=device_id,
                    epoch=epoch,
                )
            )
            items = list(
                session.scalars(
                    select(BootstrapSnapshotItemRow)
                    .where(
                        BootstrapSnapshotItemRow.snapshot_id == snapshot.snapshot_id,
                        BootstrapSnapshotItemRow.ordinal > start,
                    )
                    .order_by(BootstrapSnapshotItemRow.ordinal)
                    .limit(_MAX_PULL + 1)
                )
            )
        limit = (
            _mobile_page_size(items, _MAX_PULL)
            if PERSONAL_LIBRARY_V2 in snapshot.capabilities
            else _MAX_PULL
        )
        page, has_more = items[:limit], len(items) > limit
        next_ordinal = page[-1].ordinal if page else start
        # The first page owns capability negotiation.  Continuations are bound to
        # that frozen snapshot and must not silently filter rows when a retry omits
        # optional negotiation fields.
        catalog_visible = CATALOG_ARTIST_ID_V1 in snapshot.capabilities
        aggregates = [
            {
                "aggregate_type": item.aggregate_type,
                "aggregate_server_id": str(item.aggregate_id),
                "server_row_version": item.server_row_version,
                "payload": item.payload,
            }
            for item in page
            if item.aggregate_type not in {"TOMBSTONE", "RECORDING_REDIRECT"}
            and (catalog_visible or item.aggregate_type not in _CATALOG_AGGREGATES)
        ]
        return {
            "protocol_version": 1,
            "device_id": str(device_id),
            "server_profile_id": str(body["server_profile_id"]),
            "journal_epoch": str(epoch),
            "snapshot_id": str(snapshot_id),
            **(
                {
                    "personal_library_version": 2
                    if PERSONAL_LIBRARY_V2 in snapshot.capabilities
                    else 1
                }
                if {PERSONAL_LIBRARY_V1, PERSONAL_LIBRARY_V2}.intersection(snapshot.capabilities)
                else {}
            ),
            "snapshot_high_water_server_sequence": snapshot.high_water_server_sequence,
            "aggregates": aggregates,
            "tombstones": [
                {
                    "tombstone_id": str(item.aggregate_id),
                    **_json_object(item.payload),
                }
                for item in page
                if item.aggregate_type == "TOMBSTONE"
            ],
            "redirects": [
                _json_object(item.payload)
                for item in page
                if item.aggregate_type == "RECORDING_REDIRECT"
            ],
            "next_page_token": self._cursors.encode_bootstrap(
                snapshot_id=snapshot.snapshot_id,
                user_id=principal.user_id,
                device_id=device_id,
                epoch=epoch,
                ordinal=next_ordinal,
            )
            if has_more
            else None,
            "has_more": has_more,
            "snapshot_cursor": self._cursors.encode(
                user_id=principal.user_id,
                device_id=device_id,
                epoch=epoch,
                sequence=snapshot.high_water_server_sequence,
            ),
            "pending_event_directive": "PRESERVE_REBASE_RETRY",
            "server_time": _iso(_now()),
        }

    def status(self, principal: Principal, body: dict[str, Any]) -> dict[str, Any]:
        device_id, epoch = _binding(principal, body)
        with self._sessions() as session:
            cursor = session.get(DeviceSyncCursorRow, device_id)
            if cursor is None or cursor.journal_epoch != epoch:
                raise SyncError("JOURNAL_RESET_REQUIRED")
            conflicts = int(
                session.scalar(
                    select(func.count())
                    .select_from(DeviceEventInboxRow)
                    .where(
                        DeviceEventInboxRow.device_id == device_id,
                        DeviceEventInboxRow.apply_status == "CONFLICT",
                    )
                )
                or 0
            )
            dead = int(
                session.scalar(
                    select(func.count())
                    .select_from(DeviceEventInboxRow)
                    .where(
                        DeviceEventInboxRow.device_id == device_id,
                        DeviceEventInboxRow.apply_status == "REJECTED",
                    )
                )
                or 0
            )
        return {
            "protocol_version": 1,
            "device_id": str(device_id),
            "server_profile_id": str(body["server_profile_id"]),
            "journal_epoch": str(epoch),
            "state": "CONFLICT" if conflicts else "SYNCED",
            "last_acked_device_sequence": cursor.last_acked_device_sequence,
            "last_pulled_server_sequence": cursor.last_pulled_server_sequence,
            "pending_event_count": 0,
            "dead_letter_count": dead,
            "conflict_count": conflicts,
            "bootstrap_required": False,
            "last_successful_sync_at": _iso(cursor.last_successful_sync_at)
            if cursor.last_successful_sync_at
            else None,
        }

    def compact_tombstones(self, *, now: datetime | None = None) -> int:
        """Remove only expired tombstones acknowledged by every non-revoked owner device."""
        instant = _now() if now is None else now
        removed = 0
        with self._sessions.begin() as session:
            candidates = list(
                session.scalars(select(TombstoneRow).where(TombstoneRow.retain_until <= instant))
            )
            for tombstone in candidates:
                sequence = session.scalar(
                    select(SyncEventRow.server_sequence).where(
                        SyncEventRow.event_id == tombstone.deleted_by_event_id
                    )
                )
                if sequence is None:
                    continue
                pending = session.scalar(
                    select(func.count())
                    .select_from(DeviceRow)
                    .outerjoin(
                        DeviceSyncCursorRow, DeviceSyncCursorRow.device_id == DeviceRow.device_id
                    )
                    .where(
                        DeviceRow.user_id == tombstone.user_id,
                        DeviceRow.revoked_at.is_(None),
                        (DeviceSyncCursorRow.last_pulled_server_sequence.is_(None))
                        | (DeviceSyncCursorRow.last_pulled_server_sequence < sequence),
                    )
                )
                if pending == 0:
                    session.execute(
                        delete(TombstoneRow).where(
                            TombstoneRow.tombstone_id == tombstone.tombstone_id
                        )
                    )
                    removed += 1
        return removed


def _binding(principal: Principal, body: dict[str, Any]) -> tuple[UUID, UUID]:
    if body.get("protocol_version") != 1:
        raise SyncError("UNSUPPORTED_PROTOCOL_VERSION")
    device_id = _uuid(body, "device_id")
    claimed_user_id = _uuid(body, "user_id") if "user_id" in body else principal.user_id
    if device_id != principal.device_id or claimed_user_id != principal.user_id:
        raise SyncError("BINDING_MISMATCH")
    return device_id, _uuid(body, "journal_epoch")


def _event(principal: Principal, device_id: UUID, value: dict[str, Any]) -> dict[str, Any]:
    required = {
        "event_id",
        "idempotency_key",
        "user_id",
        "device_id",
        "device_sequence",
        "event_type",
        "schema_version",
        "aggregate_type",
        "aggregate_local_id",
        "aggregate_server_id",
        "base_server_row_version",
        "occurred_at",
        "payload",
        "request_hash",
    }
    if (
        not required.issubset(value)
        or _uuid(value, "user_id") != principal.user_id
        or _uuid(value, "device_id") != device_id
    ):
        raise SyncError("BINDING_MISMATCH")
    payload = value["payload"]
    if not isinstance(payload, dict) or not _safe(payload):
        raise SyncError("REQUEST_VALIDATION_FAILED")
    if "metadata_v1" in payload:
        raise SyncError("REQUEST_VALIDATION_FAILED")
    _canonical_payload_bytes(payload)
    omitted = {key: item for key, item in value.items() if key != "request_hash"}
    digest = hashlib.sha256(rfc8785.dumps(omitted)).hexdigest()
    supplied = value["request_hash"]
    if not isinstance(supplied, str) or not hmac.compare_digest(digest, supplied):
        raise SyncError("REQUEST_HASH_MISMATCH")
    server_id = _uuid_optional(value, "aggregate_server_id")
    return {
        "event_id": _uuid(value, "event_id"),
        "idempotency_key": _string(value, "idempotency_key", 300),
        "device_sequence": _positive(value, "device_sequence"),
        "event_type": _string(value, "event_type", 200),
        "schema_version": _positive(value, "schema_version"),
        "aggregate_type": _string(value, "aggregate_type", 100),
        "aggregate_local_id": _uuid(value, "aggregate_local_id"),
        "server_profile_id": _uuid_optional(value, "server_profile_id"),
        "aggregate_id": server_id or _uuid(value, "aggregate_local_id"),
        "local_identity_only": server_id is None,
        "base_version": value["base_server_row_version"]
        if isinstance(value["base_server_row_version"], int)
        else None,
        "occurred_at": _time(value, "occurred_at"),
        "payload": payload,
        "request_hash": bytes.fromhex(digest),
    }


def _resolve_track_ref(
    session: Session, principal: Principal, event: dict[str, Any]
) -> UserTrackRefRow:
    """Resolve explicit server identity or the exact Android profile projection UUID.

    Legacy events are immutable, so retain their hash and local ID. Names and metadata are
    never identity evidence; all candidate rows are scoped to the authenticated owner.
    """
    payload = event["payload"]
    explicit = _uuid_optional(payload, "server_user_track_ref_id")
    if explicit is not None:
        return _owned_row(session, UserTrackRefRow, explicit, principal)
    local_id = _uuid_optional_alias(payload, "user_track_ref_id", "local_user_track_ref_id")
    local_id = local_id or event["aggregate_id"]
    row = session.get(UserTrackRefRow, local_id)
    if row is not None:
        return _owned_row(session, UserTrackRefRow, local_id, principal)
    profile = event.get("server_profile_id")
    if profile is not None:
        # PostgreSQL MD5 + UUID version/variant bits matches UUID.nameUUIDFromBytes exactly.
        projection = func.md5(str(profile) + ":" + cast(UserTrackRefRow.user_track_ref_id, String))
        compact = str(local_id).replace("-", "")
        candidates = session.scalars(
            select(UserTrackRefRow)
            .where(
                UserTrackRefRow.user_id == principal.user_id,
                UserTrackRefRow.deleted_at.is_(None),
                func.substr(projection, 1, 12) == compact[:12],
                func.substr(projection, 14, 3) == compact[13:16],
                func.substr(projection, 18, 15) == compact[17:],
            )
            .limit(2)
        ).all()
        for candidate in candidates:
            digest = hashlib.md5(
                f"{profile}:{candidate.user_track_ref_id}".encode(), usedforsecurity=False
            ).digest()
            if UUID(bytes=digest, version=3) == local_id:
                return candidate
    raise _ProjectionConflict


def _ensure_ascending(events: list[Any]) -> None:
    sequences = [item.get("device_sequence") if isinstance(item, dict) else None for item in events]
    if not all(isinstance(value, int) for value in sequences):
        raise SyncError("BATCH_SEQUENCE_NOT_ASCENDING", retryable=True)
    start = sequences[0]
    assert isinstance(start, int)
    if sequences != list(range(start, start + len(sequences))):
        raise SyncError("BATCH_SEQUENCE_NOT_ASCENDING", retryable=True)


def _safe(value: Any, depth: int = 0) -> bool:
    if depth > 32:
        return False
    if isinstance(value, dict):
        return all(
            isinstance(key, str)
            and _SAFE_KEY.fullmatch(key)
            and not _FORBIDDEN.search(key)
            and _safe(item, depth + 1)
            for key, item in value.items()
        )
    if isinstance(value, list):
        return len(value) <= 10_000 and all(_safe(item, depth + 1) for item in value)
    return value is None or isinstance(value, str | int | float | bool)


def _canonical_payload_bytes(payload: dict[str, Any]) -> bytes:
    """Return bounded wire bytes for inbound and server-generated sync payloads."""
    canonical = rfc8785.dumps(payload)
    if len(canonical) > _MAX_PAYLOAD_BYTES:
        raise SyncError("PAYLOAD_TOO_LARGE")
    return canonical


def _json_object(value: Any) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise SyncError("BOOTSTRAP_SNAPSHOT_INVALID")
    return dict(value)


def _uuid(value: dict[str, Any], key: str) -> UUID:
    try:
        return UUID(str(value[key]))
    except KeyError, TypeError, ValueError:
        raise SyncError("REQUEST_VALIDATION_FAILED") from None


def _optional_string(value: dict[str, Any], key: str) -> str | None:
    candidate = value.get(key)
    if candidate is not None and not isinstance(candidate, str):
        raise ValueError(key)
    return candidate


def _optional_int(value: dict[str, Any], key: str) -> int | None:
    candidate = value.get(key)
    if candidate is not None and (not isinstance(candidate, int) or candidate < 0):
        raise ValueError(key)
    return candidate


def _owner(row: object, principal: Principal) -> None:
    owner = getattr(row, "user_id", getattr(row, "owner_user_id", None))
    if owner != principal.user_id:
        raise _ProjectionConflict


def _owned_row[T](session: Session, model: type[T], identifier: UUID, principal: Principal) -> T:
    row = session.get(model, identifier)
    if row is None:
        raise _ProjectionConflict
    _owner(row, principal)
    return row


def _prior_playlist_version(
    session: Session, principal: Principal, event: dict[str, Any]
) -> int | None:
    """An offline edit can precede the ACK for the same device and local identity."""
    prior_ack = session.scalar(
        select(DeviceEventInboxRow.terminal_ack)
        .where(
            DeviceEventInboxRow.user_id == principal.user_id,
            DeviceEventInboxRow.device_id == principal.device_id,
            DeviceEventInboxRow.aggregate_type == event["aggregate_type"],
            DeviceEventInboxRow.aggregate_id == event["aggregate_id"],
            DeviceEventInboxRow.aggregate_local_id == event["aggregate_local_id"],
            DeviceEventInboxRow.apply_status == "APPLIED",
            DeviceEventInboxRow.device_sequence < event["device_sequence"],
        )
        .order_by(DeviceEventInboxRow.device_sequence.desc())
        .limit(1)
    )
    version = prior_ack.get("server_row_version") if isinstance(prior_ack, dict) else None
    return version if isinstance(version, int) else None


def _require_version(row: object, base: int | None) -> None:
    if base is None or getattr(row, "row_version", None) != base:
        raise _ProjectionConflict


def _conflict(event: dict[str, Any]) -> dict[str, Any]:
    return {
        "event_id": str(event["event_id"]),
        "device_sequence": event["device_sequence"],
        "aggregate_type": event["aggregate_type"],
        "aggregate_local_id": str(event["aggregate_local_id"]),
        "aggregate_server_id": str(event["aggregate_id"]),
        "outcome": "CONFLICT",
        "conflict": {"conflict_kind": "STALE_VERSION", "resolution_state": "REVIEW_REQUIRED"},
    }


def _uuid_optional(value: dict[str, Any] | None, key: str) -> UUID | None:
    return None if value is None or value.get(key) is None else _uuid(value, key)


def _uuid_optional_alias(value: dict[str, Any], *keys: str) -> UUID | None:
    for key in keys:
        if value.get(key) is not None:
            return _uuid(value, key)
    return None


def _int_optional(value: dict[str, Any] | None, key: str) -> int | None:
    candidate = None if value is None else value.get(key)
    return candidate if isinstance(candidate, int) else None


def _nonnegative_bounded(value: dict[str, Any], key: str, maximum: int) -> int:
    candidate = value.get(key)
    if not isinstance(candidate, int) or not 0 <= candidate <= maximum:
        raise ValueError(key)
    return candidate


def _nullable_range(value: dict[str, Any], key: str, minimum: int, maximum: int) -> int | None:
    candidate = value.get(key)
    if candidate is not None and (
        not isinstance(candidate, int) or not minimum <= candidate <= maximum
    ):
        raise ValueError(key)
    return candidate


def _boolean(value: dict[str, Any], key: str) -> bool:
    candidate = value.get(key)
    if not isinstance(candidate, bool):
        raise ValueError(key)
    return candidate


def _enum_default(value: dict[str, Any], key: str, allowed: set[str], default: str) -> str:
    return default if key not in value else _enum(value, key, allowed)


def _playlist_position(
    session: Session, playlist_id: UUID, payload: dict[str, Any], self_id: UUID
) -> tuple[str, tuple[PlaylistEntryRow, ...]]:
    """Translate P07's before-local-id intent into a bounded, deterministic server key."""
    explicit = payload.get("position_key")
    if explicit is not None:
        return _string(payload, "position_key", 128), ()
    before = _uuid_optional_alias(
        payload, "before_playlist_entry_id", "before_local_playlist_entry_id"
    )
    rows = list(
        session.scalars(
            select(PlaylistEntryRow)
            .where(
                PlaylistEntryRow.playlist_id == playlist_id,
                PlaylistEntryRow.removed_at.is_(None),
            )
            .order_by(PlaylistEntryRow.position_key, PlaylistEntryRow.playlist_entry_id)
        )
    )
    self_row = next((item for item in rows if item.playlist_entry_id == self_id), None)
    ordered = [item for item in rows if item.playlist_entry_id != self_id]
    if before is not None:
        insert_at = next(
            (index for index, item in enumerate(ordered) if item.playlist_entry_id == before),
            -1,
        )
        if insert_at < 0:
            raise _ProjectionConflict
    else:
        insert_at = len(ordered)

    ordered_entries: list[PlaylistEntryRow | None] = list(ordered)
    ordered_entries.insert(insert_at, self_row)
    desired_keys = {
        item.playlist_entry_id: f"{index:08d}:{item.playlist_entry_id}"
        for index, item in enumerate(ordered_entries)
        if item is not None
    }
    changed = [item for item in rows if item.position_key != desired_keys[item.playlist_entry_id]]

    # Re-key changed rows in two phases so the active unique index never observes
    # a collision. Unchanged rows keep their version and produce no synthetic event.
    for item in changed:
        item.position_key = f"~rebalance:{item.playlist_entry_id}"
    if changed:
        session.flush()
    for item in changed:
        item.position_key = desired_keys[item.playlist_entry_id]
    return (
        f"{insert_at:08d}:{self_id}",
        tuple(item for item in changed if item.playlist_entry_id != self_id),
    )


def _playlist_entry_sync_payload(entry: PlaylistEntryRow) -> dict[str, Any]:
    return {
        "server_playlist_id": str(entry.playlist_id),
        "server_user_track_ref_id": str(entry.user_track_ref_id),
        "position_key": entry.position_key,
    }


def _acquire_sync_owner_publish_lock(session: Session, owner_user_id: UUID) -> None:
    """Serialize commit-ordered sync publication for one owner transaction."""

    lock_key = int.from_bytes(
        hashlib.sha256(_SYNC_OWNER_PUBLISH_LOCK_NAMESPACE + owner_user_id.bytes).digest()[:8],
        "big",
        signed=True,
    )
    session.execute(text("SELECT pg_advisory_xact_lock(:lock_key)"), {"lock_key": lock_key})


def _validate_attribution(
    session: Session, principal: Principal, value: dict[str, Any] | None
) -> tuple[UUID, UUID, int, UUID | None, UUID | None] | None:
    """Validate request ownership and immutable recommendation item identity.

    Missing and foreign records intentionally have the same error upstream, preventing
    ownership probing through the sync endpoint.
    """
    if value is None:
        return None
    request_id = _uuid(value, "recommendation_request_id")
    recording_id = _uuid(value, "recording_id")
    rank = value.get("source_rank")
    if type(rank) is not int or not 1 <= rank <= 1000:
        raise ValueError("rank")
    if not isinstance(value.get("source"), str) or not _SAFE_KEY.fullmatch(value["source"]):
        raise ValueError("source")
    if not isinstance(value.get("surface"), str) or not _SAFE_KEY.fullmatch(value["surface"]):
        raise ValueError("surface")
    request = session.get(RecommendationRequestRow, request_id)
    item = session.get(RecommendationItemRow, (request_id, rank))
    if (
        request is None
        or request.user_id != principal.user_id
        or item is None
        or item.recording_id != recording_id
    ):
        raise _AttributionNotFound
    presentation = _uuid_optional(value, "presentation_id")
    # An interaction keeps its original event ID on the server. An ambiguous reference
    # cannot subsequently be replayed as evidence by the native history reader.
    server = _uuid_optional(value, "impression_event_server_id")
    local = _uuid_optional(value, "impression_event_local_id")
    if server is not None and local is not None and server != local:
        raise ValueError("impression reference")
    impression = server or local
    return request_id, recording_id, rank, presentation, impression


def _string(value: dict[str, Any], key: str, maximum: int) -> str:
    candidate = value.get(key)
    if not isinstance(candidate, str) or not 1 <= len(candidate) <= maximum:
        raise SyncError("REQUEST_VALIDATION_FAILED")
    return candidate


def _enum(value: dict[str, Any], key: str, allowed: set[str]) -> str:
    candidate = _string(value, key, 100)
    if candidate not in allowed:
        raise SyncError("REQUEST_VALIDATION_FAILED")
    return candidate


def _positive(value: dict[str, Any], key: str) -> int:
    candidate = value.get(key)
    if not isinstance(candidate, int) or candidate < 1:
        raise SyncError("REQUEST_VALIDATION_FAILED")
    return candidate


def _time(value: dict[str, Any], key: str) -> datetime:
    try:
        return datetime.fromisoformat(str(value[key]).replace("Z", "+00:00"))
    except KeyError, TypeError, ValueError:
        raise SyncError("REQUEST_VALIDATION_FAILED") from None


def _now() -> datetime:
    return datetime.now(UTC)


def _iso(value: datetime) -> str:
    return value.astimezone(UTC).isoformat().replace("+00:00", "Z")


def _binding_response(principal: Principal, body: dict[str, Any]) -> dict[str, Any]:
    return {**body, "user_id": str(principal.user_id), "device_id": str(principal.device_id)}


def _error(code: str, request_id: UUID, retryable: bool = False) -> dict[str, Any]:
    return {
        "code": code,
        "message": "The event could not be applied.",
        "retryable": retryable,
        "request_id": str(request_id),
    }


def _rejected(
    event: dict[str, Any], code: str, request_id: UUID, retryable: bool = False
) -> dict[str, Any]:
    return {
        "event_id": str(event["event_id"]),
        "device_sequence": event["device_sequence"],
        "aggregate_type": event["aggregate_type"],
        "aggregate_local_id": str(event["aggregate_local_id"]),
        "aggregate_server_id": None,
        "outcome": "REJECTED",
        "error": _error(code, request_id, retryable),
    }


def _applied(event: dict[str, Any], version: int) -> dict[str, Any]:
    return {
        "event_id": str(event["event_id"]),
        "device_sequence": event["device_sequence"],
        "aggregate_type": event["aggregate_type"],
        "aggregate_local_id": str(event["aggregate_local_id"]),
        "aggregate_server_id": str(event["aggregate_id"]),
        "outcome": "APPLIED",
        "server_row_version": version,
    }


def _duplicate(ack: Any, event: dict[str, Any]) -> dict[str, Any]:
    if not isinstance(ack, dict):
        raise SyncError("INBOX_CORRUPT")
    duplicate = dict(ack)
    duplicate["outcome"] = "DUPLICATE"
    duplicate["original_outcome"] = ack["outcome"]
    duplicate["event_id"] = str(event["event_id"])
    return duplicate


def _client_payload(row: SyncEventRow) -> object:
    # The accepted binding is server-side provenance, outside the sync wire contract.
    if (
        row.event_type == "USER_TRACK_PREFERENCE_SET"
        and isinstance(row.payload, dict)
        and "accepted_recording_id" in row.payload
    ):
        return {key: value for key, value in row.payload.items() if key != "accepted_recording_id"}
    return row.payload


def _server_event(
    row: SyncEventRow,
    tombstone: TombstoneRow | None = None,
    *,
    catalog_only: set[UUID] | None = None,
) -> dict[str, Any]:
    event = {
        "server_sequence": row.server_sequence,
        "event_id": str(row.event_id),
        "origin_device_id": str(row.origin_device_id) if row.origin_device_id else None,
        "event_type": row.event_type,
        "schema_version": row.schema_version,
        "aggregate_type": row.aggregate_type,
        "aggregate_server_id": str(row.aggregate_id),
        "server_row_version": row.server_row_version,
        "operation": row.operation,
        "payload": _client_payload(row),
        "created_at": _iso(row.created_at),
    }
    if (
        catalog_only is not None
        and row.aggregate_type == "LIBRARY_ENTRY"
        and row.operation == "UPSERT"
        and isinstance(row.payload, dict)
    ):
        event["payload"] = {**row.payload, "personal_save": row.aggregate_id not in catalog_only}
    if tombstone is not None:
        event["tombstone"] = {
            "tombstone_id": str(tombstone.tombstone_id),
            "deleted_by_event_id": str(tombstone.deleted_by_event_id),
            "deleted_at": _iso(tombstone.deleted_at),
            "retain_until": _iso(tombstone.retain_until),
        }
    return event


def _aggregate(row: SyncEventRow) -> dict[str, Any]:
    return {
        "aggregate_type": row.aggregate_type,
        "aggregate_server_id": str(row.aggregate_id),
        "server_row_version": row.server_row_version or 1,
        "payload": _client_payload(row),
    }


def _catalog_only_entries(session: Session, owner: UUID, ids: list[UUID]) -> set[UUID]:
    """Identify automatic acquisitions without treating ordinary imports as catalogue stock."""
    if not ids:
        return set()
    rows = session.execute(
        text("""
            WITH candidates AS (
                SELECT l.library_entry_id, e.raw_external_id, false AS automatic
                FROM library.library_entry l
                JOIN importing.import_entry e ON e.user_track_ref_id=l.user_track_ref_id
                JOIN importing.import_job j ON j.import_job_id=e.import_job_id
                    AND j.user_id=l.user_id
                WHERE l.user_id=:owner AND l.library_entry_id=ANY(:ids) AND l.source='IMPORT'
                  AND e.raw_external_id LIKE 'acquisition:%'
                UNION ALL
                SELECT l.library_entry_id, NULL, true FROM library.library_entry l
                JOIN discovery.candidate c ON c.library_entry_id=l.library_entry_id
                    AND c.user_id=l.user_id
                WHERE l.user_id=:owner AND l.library_entry_id=ANY(:ids) AND l.source='SEARCH'
                  AND c.selection_origin='AUTOMATIC'
            )
            SELECT library_entry_id, raw_external_id, automatic FROM candidates c
            WHERE NOT EXISTS (
                SELECT 1 FROM sync.sync_event s
                WHERE s.user_id=:owner AND s.aggregate_id=c.library_entry_id
                  AND s.event_type='LIBRARY_ENTRY_UPSERTED' AND s.origin_device_id IS NOT NULL
            )
            """),
        {"owner": owner, "ids": ids},
    )
    return {
        identity
        for identity, external, automatic in rows
        if automatic or uuid5(owner, external.removeprefix("acquisition:")) == identity
    }


def _bootstrap_projections(
    session: Session,
    user_id: UUID,
    *,
    include_catalog_artist: bool = False,
    include_editions: bool = False,
    personal_library: bool = False,
    include_preferences: bool = False,
) -> list[tuple[str, UUID, int, Any]]:
    """Materialize live owner projections, never replaying patch event payloads."""
    values: list[tuple[str, UUID, int, Any]] = []
    metadata_by_ref = {
        row.user_track_ref_id: metadata_view(row)
        for row in session.scalars(
            select(TrackMetadataRow)
            .join(
                UserTrackRefRow,
                UserTrackRefRow.user_track_ref_id == TrackMetadataRow.user_track_ref_id,
            )
            .where(UserTrackRefRow.user_id == user_id, UserTrackRefRow.deleted_at.is_(None))
        )
    }
    from autplay.adapters.postgresql.shared_catalog import (
        playlist_catalog_handles,
        published_playback_handles,
    )

    catalog_handles = playlist_catalog_handles(session, user_id) if include_editions else {}
    catalog_handles.update(published_playback_handles(session, user_id))
    for ref_row in session.scalars(
        select(UserTrackRefRow).where(
            UserTrackRefRow.user_id == user_id, UserTrackRefRow.deleted_at.is_(None)
        )
    ):
        values.append(
            (
                "USER_TRACK_REF",
                ref_row.user_track_ref_id,
                ref_row.row_version,
                {
                    "recording_id": str(ref_row.recording_id)
                    if ref_row.recording_id is not None
                    else None,
                    "title": ref_row.raw_title,
                    "artist": ref_row.raw_artist,
                    "album": ref_row.raw_album,
                    "duration_ms": ref_row.raw_duration_ms,
                    "resolution_status": ref_row.resolution_status,
                    **catalog_handles.get(ref_row.user_track_ref_id, {}),
                    **(
                        {"metadata_v1": metadata_by_ref[ref_row.user_track_ref_id]}
                        if ref_row.user_track_ref_id in metadata_by_ref
                        else {}
                    ),
                },
            )
        )
    entries = session.scalars(
        select(LibraryEntryRow).where(
            LibraryEntryRow.user_id == user_id, LibraryEntryRow.removed_at.is_(None)
        )
    ).all()
    catalog_only = (
        _catalog_only_entries(session, user_id, [entry.library_entry_id for entry in entries])
        if personal_library
        else set()
    )
    for entry_row in entries:
        values.append(
            (
                "LIBRARY_ENTRY",
                entry_row.library_entry_id,
                entry_row.row_version,
                {
                    "server_user_track_ref_id": str(entry_row.user_track_ref_id),
                    "source": entry_row.source,
                    **(
                        {"personal_save": entry_row.library_entry_id not in catalog_only}
                        if personal_library
                        else {}
                    ),
                    "availability_status": entry_row.availability_status,
                },
            )
        )
    for playlist_row in session.scalars(
        select(PlaylistRow).where(
            PlaylistRow.owner_user_id == user_id, PlaylistRow.deleted_at.is_(None)
        )
    ):
        values.append(
            (
                "PLAYLIST",
                playlist_row.playlist_id,
                playlist_row.row_version,
                {
                    "name": playlist_row.name,
                    "description": playlist_row.description,
                    "visibility": playlist_row.visibility,
                    "playlist_type": playlist_row.playlist_type,
                },
            )
        )
    playlist_entries = session.scalars(
        select(PlaylistEntryRow)
        .join(PlaylistRow)
        .where(
            PlaylistRow.owner_user_id == user_id,
            PlaylistRow.deleted_at.is_(None),
            PlaylistEntryRow.removed_at.is_(None),
        )
    )
    for playlist_entry_row in playlist_entries:
        values.append(
            (
                "PLAYLIST_ENTRY",
                playlist_entry_row.playlist_entry_id,
                playlist_entry_row.row_version,
                {
                    "server_playlist_id": str(playlist_entry_row.playlist_id),
                    "server_user_track_ref_id": str(playlist_entry_row.user_track_ref_id),
                    "position_key": playlist_entry_row.position_key,
                },
            )
        )
    for tombstone in session.scalars(
        select(TombstoneRow)
        .where(TombstoneRow.user_id == user_id, TombstoneRow.retain_until > _now())
        .order_by(TombstoneRow.deleted_at, TombstoneRow.tombstone_id)
    ):
        values.append(
            (
                "TOMBSTONE",
                tombstone.tombstone_id,
                1,
                {
                    "aggregate_type": tombstone.aggregate_type,
                    "aggregate_server_id": str(tombstone.aggregate_id),
                    "deleted_by_event_id": str(tombstone.deleted_by_event_id),
                    "deleted_at": _iso(tombstone.deleted_at),
                    "retain_until": _iso(tombstone.retain_until),
                },
            )
        )
    recording_ids = list(
        session.scalars(
            select(UserTrackRefRow.recording_id).where(
                UserTrackRefRow.user_id == user_id,
                UserTrackRefRow.deleted_at.is_(None),
                UserTrackRefRow.recording_id.is_not(None),
            )
        )
    )
    if recording_ids:
        for redirect in session.scalars(
            select(RecordingRedirectRow).where(
                RecordingRedirectRow.source_recording_id.in_(recording_ids)
            )
        ):
            values.append(
                (
                    "RECORDING_REDIRECT",
                    redirect.source_recording_id,
                    1,
                    {
                        "aggregate_type": "RECORDING",
                        "alias_server_id": str(redirect.source_recording_id),
                        "canonical_server_id": str(redirect.target_recording_id),
                    },
                )
            )
    if include_catalog_artist:
        values.extend(
            (item.aggregate_type, item.aggregate_id, item.row_version, item.payload)
            for item in _catalog_artist_projections(session, user_id)
        )
    if include_editions:
        values.extend(
            (item.aggregate_type, item.aggregate_id, item.row_version, item.payload)
            for item in _edition_tracks(session, user_id)
        )
    if include_preferences:
        preferences = session.scalars(
            select(UserTrackPreferenceRow)
            .join(
                UserTrackRefRow,
                UserTrackRefRow.user_track_ref_id == UserTrackPreferenceRow.user_track_ref_id,
            )
            .where(UserTrackRefRow.user_id == user_id, UserTrackRefRow.deleted_at.is_(None))
        )
        for pref in preferences:
            values.append(
                (
                    "USER_TRACK_PREFERENCE",
                    pref.user_track_ref_id,
                    pref.row_version,
                    {
                        "server_user_track_ref_id": str(pref.user_track_ref_id),
                        "preference": pref.preference,
                        "rating": pref.rating,
                        "liked_at_ms": pref.liked_at_ms,
                        "excluded_from_taste": pref.excluded_from_taste,
                        "updated_at_ms": int(pref.updated_at.timestamp() * 1000),
                    },
                )
            )

        # Deliver personal rows and their references before recommendation-only catalogue data.
        liked = {
            payload["server_user_track_ref_id"]
            for kind, _, _, payload in values
            if kind == "USER_TRACK_PREFERENCE" and payload["preference"] == "LIKED"
        }
        saved = {
            payload["server_user_track_ref_id"]
            for kind, _, _, payload in values
            if (kind == "LIBRARY_ENTRY" and payload.get("personal_save", True))
            or kind == "PLAYLIST_ENTRY"
        }

        track_order = {"USER_TRACK_REF": 0, "LIBRARY_ENTRY": 1, "USER_TRACK_PREFERENCE": 2}

        def library_order(item: tuple[str, UUID, int, Any]) -> tuple[int, str, int, str]:
            kind, identity, _, payload = item
            if kind in track_order:
                ref = (
                    str(identity)
                    if kind == "USER_TRACK_REF"
                    else payload["server_user_track_ref_id"]
                )
                priority = 0 if ref in liked else 1 if ref in saved else 2
                return (priority, ref, track_order[kind], str(identity))
            return (3, kind, 0, str(identity))

        values.sort(key=library_order)
    else:
        values.sort(key=lambda value: (value[0], str(value[1])))
    return values


def _edition_tracks(
    session: Session,
    user_id: UUID,
    recording_scope: tuple[UUID, ...] | None = None,
) -> list[CatalogArtistProjection]:
    """One bounded projection per owned disc position, including repeat appearances."""
    if recording_scope == ():
        return []
    scope_filter = "" if recording_scope is None else "AND t.recording_id = ANY(:recordings)"
    rows = session.execute(
        text(f"""
        SELECT t.release_track_id, t.row_version, t.recording_id, t.title, t.sequence_no,
               t.number_text, t.duration_ms, m.position AS disc, r.release_id, r.release_group_id,
               r.title AS album, r.release_date, r.date_precision, r.status AS release_status,
                 g.primary_type,
               ac.display_name AS album_artist, tc.display_name AS track_artist,
               coalesce(r.deleted_at, m.deleted_at, t.deleted_at) AS deleted_at,
               (SELECT min(x.external_id) FROM identity.external_reference x
                JOIN identity.source_provider p USING(provider_id)
                WHERE x.release_id=r.release_id AND lower(p.provider_key)='musicbrainz'
                  AND upper(x.external_entity_type)='RELEASE' AND x.deleted_at IS NULL
                  AND p.deleted_at IS NULL HAVING count(DISTINCT x.external_id)=1) AS release_mbid
        FROM catalog.release_track t JOIN catalog.medium m USING(medium_id)
        JOIN catalog.release r USING(release_id)
          JOIN catalog.release_group g USING(release_group_id)
        JOIN catalog.artist_credit ac ON ac.artist_credit_id=r.artist_credit_id
        JOIN catalog.artist_credit tc ON tc.artist_credit_id=t.artist_credit_id
        WHERE EXISTS (SELECT FROM library.user_track_ref u WHERE u.recording_id=t.recording_id
                      AND u.user_id=:owner AND u.deleted_at IS NULL) {scope_filter}
    """),
        {"owner": user_id, "recordings": recording_scope and list(recording_scope)},
    ).mappings()
    projections = []
    for row in rows:
        date = row["release_date"]
        date_text = date.isoformat() if date else None
        if date_text and row["date_precision"] in ("YEAR", "MONTH"):
            date_text = date_text[: 4 if row["date_precision"] == "YEAR" else 7]
        payload = {
            key: str(row[key])
            for key in (
                "release_track_id",
                "release_id",
                "release_group_id",
                "recording_id",
            )
        }
        details = {
            key: row[key]
            for key in (
                "title",
                "sequence_no",
                "number_text",
                "duration_ms",
                "disc",
                "album",
                "primary_type",
                "release_status",
                "album_artist",
                "track_artist",
                "release_mbid",
            )
        }
        projections.append(
            CatalogArtistProjection(
                "EDITION_TRACK",
                row["release_track_id"],
                row["row_version"],
                {
                    **payload,
                    **details,
                    "release_date": date_text,
                    "deleted_at": _iso(row["deleted_at"]) if row["deleted_at"] else None,
                },
            )
        )
    return projections


def _mobile_page_size(rows: Sequence[SyncEventRow | BootstrapSnapshotItemRow], limit: int) -> int:
    # Android bounds the decoded response to 2 MiB. Reserve space for the envelope,
    # cursors and per-row identifiers even when a whole page carries rich metadata.
    remaining = 1_800_000
    for index, row in enumerate(rows[:limit]):
        size = len(json.dumps(row.payload, ensure_ascii=False).encode("utf-8")) + 1024
        if index and size > remaining:
            return index
        remaining -= size
    return limit


def _capabilities(body: dict[str, Any]) -> set[str]:
    """Accept only a small additive capability vocabulary; unknown values remain inert."""
    values = body.get("capabilities", [])
    if not isinstance(values, list) or any(not isinstance(item, str) for item in values):
        return set()
    return {
        item
        for item in values
        if item
        in (CATALOG_ARTIST_ID_V1, CATALOG_EDITION_V1, PERSONAL_LIBRARY_V1, PERSONAL_LIBRARY_V2)
    }


def _catalog_enabled(body: dict[str, Any]) -> bool:
    return body.get("catalog_projection_version") == 1 or CATALOG_ARTIST_ID_V1 in _capabilities(
        body
    )


def _effective_capabilities(body: dict[str, Any]) -> set[str]:
    """Persist the negotiated projection, including the numeric compatibility alias."""
    capabilities = _capabilities(body)
    if body.get("catalog_projection_version") == 1:
        capabilities.add(CATALOG_ARTIST_ID_V1)
    return capabilities


def _owner_recording_pages(recording_ids: set[UUID] | list[UUID]) -> list[dict[str, Any]]:
    """Page a complete owner proof without truncating or creating an oversized payload."""
    ordered = sorted(set(recording_ids), key=str)
    if not ordered:
        raise ValueError("owner recording proof is empty")
    scope_id = hashlib.sha256("\0".join(map(str, ordered)).encode()).hexdigest()
    page_count = (len(ordered) + _OWNER_RECORDING_PAGE_SIZE - 1) // _OWNER_RECORDING_PAGE_SIZE
    return [
        {
            "owner_scope_id": scope_id,
            "owner_recording_page": page,
            "owner_recording_page_count": page_count,
            "owner_recording_ids": [
                str(value)
                for value in ordered[
                    page * _OWNER_RECORDING_PAGE_SIZE : (page + 1) * _OWNER_RECORDING_PAGE_SIZE
                ]
            ],
        }
        for page in range(page_count)
    ]


def _catalog_artist_projections(
    session: Session, user_id: UUID, recording_scope: tuple[UUID, ...] | None = None
) -> list[CatalogArtistProjection]:
    """Return the catalog closure reachable from one owner's resolved tracks.

    Names are display evidence only.  The canonical UUID from catalog.artist is the
    sole Artist identity and an empty child set remains an explicit unresolved credit.
    """
    recording_ids = sorted(
        set(
            session.scalars(
                select(UserTrackRefRow.recording_id).where(
                    UserTrackRefRow.user_id == user_id,
                    UserTrackRefRow.deleted_at.is_(None),
                    UserTrackRefRow.recording_id.is_not(None),
                    true()
                    if recording_scope is None
                    else UserTrackRefRow.recording_id.in_(recording_scope),
                )
            )
        ),
        key=str,
    )
    if not recording_ids:
        return []
    recordings = list(
        session.scalars(select(RecordingRow).where(RecordingRow.recording_id.in_(recording_ids)))
    )
    credit_ids = {row.artist_credit_id for row in recordings}
    release_rows = list(
        session.execute(
            select(ReleaseRow, ReleaseTrackRow.recording_id)
            .join(MediumRow, MediumRow.release_id == ReleaseRow.release_id)
            .join(ReleaseTrackRow, ReleaseTrackRow.medium_id == MediumRow.medium_id)
            .where(ReleaseTrackRow.recording_id.in_(recording_ids))
        )
    )
    releases_by_id = {release.release_id: release for release, _ in release_rows}
    release_owner_recordings: dict[UUID, set[UUID]] = {}
    for release, recording_id in release_rows:
        release_owner_recordings.setdefault(release.release_id, set()).add(recording_id)
    releases = list(releases_by_id.values())
    credit_ids.update(row.artist_credit_id for row in releases)
    credits = list(
        session.scalars(
            select(ArtistCreditRow).where(ArtistCreditRow.artist_credit_id.in_(credit_ids))
        )
    )
    names = list(
        session.scalars(
            select(ArtistCreditNameRow)
            .where(ArtistCreditNameRow.artist_credit_id.in_(credit_ids))
            .order_by(ArtistCreditNameRow.artist_credit_id, ArtistCreditNameRow.position)
        )
    )
    names_by_credit: dict[UUID, list[ArtistCreditNameRow]] = {}
    for name in names:
        names_by_credit.setdefault(name.artist_credit_id, []).append(name)
    artist_ids = {name.artist_id for name in names}
    artists = list(session.scalars(select(ArtistRow).where(ArtistRow.artist_id.in_(artist_ids))))
    values: list[CatalogArtistProjection] = []
    for artist in artists:
        values.append(
            CatalogArtistProjection(
                "ARTIST",
                artist.artist_id,
                artist.row_version,
                {
                    "artist_id": str(artist.artist_id),
                    "name": artist.name,
                    "sort_name": artist.sort_name,
                    "artist_type": artist.artist_type,
                    "disambiguation": artist.disambiguation,
                    "country_code": artist.country_code,
                    "identity_status": artist.identity_status,
                    "deleted_at": _iso(artist.deleted_at) if artist.deleted_at else None,
                },
            )
        )
    for credit in credits:
        values.append(
            CatalogArtistProjection(
                "ARTIST_CREDIT",
                credit.artist_credit_id,
                credit.row_version,
                {
                    "artist_credit_id": str(credit.artist_credit_id),
                    "display_name": credit.display_name,
                    "names": [
                        {
                            "artist_id": str(name.artist_id),
                            "position": name.position,
                            "credited_name": name.credited_name,
                            "join_phrase": name.join_phrase,
                            "role": name.role,
                        }
                        for name in names_by_credit.get(credit.artist_credit_id, [])
                    ],
                    "deleted_at": _iso(credit.deleted_at) if credit.deleted_at else None,
                },
            )
        )
    for recording in recordings:
        for owner_page in _owner_recording_pages({recording.recording_id}):
            values.append(
                CatalogArtistProjection(
                    "RECORDING_ARTIST_CREDIT",
                    recording.recording_id,
                    recording.row_version,
                    {
                        "recording_id": str(recording.recording_id),
                        "artist_credit_id": str(recording.artist_credit_id),
                        **owner_page,
                        "deleted_at": _iso(recording.deleted_at) if recording.deleted_at else None,
                    },
                )
            )
    for release in releases:
        for owner_page in _owner_recording_pages(release_owner_recordings[release.release_id]):
            values.append(
                CatalogArtistProjection(
                    "RELEASE_ARTIST_CREDIT",
                    release.release_id,
                    release.row_version,
                    {
                        "release_id": str(release.release_id),
                        "artist_credit_id": str(release.artist_credit_id),
                        **owner_page,
                        "deleted_at": _iso(release.deleted_at) if release.deleted_at else None,
                    },
                )
            )
    for projection in values:
        _canonical_payload_bytes(projection.payload)
    return sorted(
        values,
        key=lambda value: (
            value.aggregate_type,
            str(value.aggregate_id),
            int(value.payload.get("owner_recording_page", 0)),
        ),
    )


__all__ = (
    "CATALOG_ARTIST_ID_V1",
    "CatalogArtistProjection",
    "CatalogArtistSyncPublisher",
    "OpaqueCursor",
    "SyncError",
    "SyncService",
)
