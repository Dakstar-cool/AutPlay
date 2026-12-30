"""PostgreSQL snapshot, trace and offline-pack adapters for P11."""

from __future__ import annotations

from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, replace
from datetime import UTC, datetime
from decimal import Decimal
from hashlib import sha256
from typing import cast
from uuid import UUID, uuid7

import rfc8785
from sqlalchemy import Select, select, text
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.engine import RowMapping
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.listening_context import (
    EXPLICIT_TASTE,
    GENERAL_LISTEN,
    ORGANIC_LISTEN,
)
from autplay.application.recommendation_affinity import freeze_related_likes
from autplay.application.recommendation_selection import balanced_library
from autplay.application.recommendations import (
    RECOMMENDATION_MAX_SNAPSHOT_TRACKS,
    OwnerVerifiedRecommendationFilter,
    pipeline_manifest_document,
    recommendation_availability_snapshot_document,
    recommendation_input_snapshot_document,
    recommendation_policy_snapshot_document,
    recommendation_snapshot_limit,
)
from autplay.domain.artist_affinity import snapshot_artist_acts
from autplay.domain.recommendations import (
    FAVORITES_PLAYBACK_SOURCE,
    MAX_RECOMMENDATION_ITEMS,
    SHORT_TERM_EXPIRY_MS,
    Candidate,
    CandidateContribution,
    ComponentVersionRef,
    JsonValue,
    PipelineDefinition,
    RankedRecommendation,
    RecommendationInputSnapshot,
    RecommendationQuery,
    RecommendationRequestTrace,
    RecommendationResponse,
    RecommendationSnapshotRef,
    RecommendationSurface,
    ScoredCandidate,
    SnapshotTrack,
    decode_recommendation_exclusions,
    decode_unfamiliar_only,
)

from .artist_onboarding import starter_evidence
from .models import (
    OfflineRecommendationPackRow,
    RecommendationInputSnapshotRow,
    RecommendationItemRow,
    RecommendationPipelineVersionRow,
    RecommendationRequestRow,
)
from .qa167_vectors import MODEL as QA167_MODEL
from .recommendation_audio import PROFILE_RECORDINGS_SQL, audio_index_available, audio_scores
from .recommendation_credits import (
    CREDIT_ACTS_SQL,
    CREDIT_MEMBERS_SQL,
    credit_acts,
    diversity_credit_keys,
    unstructured_credit_keys,
)
from .recommendation_json import canonical_records
from .recommendation_rotation import (
    LIKED_ROUNDS,
    RELEASE_ROTATION_INPUTS,
    SEEDED_ROUNDS,
    SHARED_ROTATION_INPUTS,
)
from .sona_native_capture import SqlAlchemySonaNativeCapture

_MAX_SNAPSHOT_TRACKS = RECOMMENDATION_MAX_SNAPSHOT_TRACKS
_SNAPSHOT_CLEANUP_BATCH = 100


@dataclass(frozen=True, slots=True)
class _CapturedSnapshot:
    snapshot: RecommendationInputSnapshot
    canonical_input: bytes
    row: RecommendationInputSnapshotRow


class SqlAlchemyRecommendationRuntime:
    """Short-transaction owner-filtered P11 persistence adapter."""

    def __init__(
        self,
        sessions: Callable[[], Session],
        native_capture: SqlAlchemySonaNativeCapture | None = None,
        snapshot_policy_version: str = "1",
    ) -> None:
        self._sessions = sessions
        self._native_capture = native_capture
        self._snapshot_policy_version = snapshot_policy_version
        self._snapshot_limit = recommendation_snapshot_limit(snapshot_policy_version)

    def capture(
        self,
        user_id: UUID,
        *,
        retained_until: datetime,
        include_short_term_interest: bool = False,
        offline_pack: bool = False,
        excluded_recording_ids: tuple[UUID, ...] = (),
        seed: int = 0,
        page_size: int = 25,
        unfamiliar_only: bool = False,
    ) -> RecommendationInputSnapshot:
        """Capture one bounded immutable ACL/catalog/history snapshot."""
        self._purge_expired(user_id)
        with self._sessions() as session:
            # Keep the catalog/history rows and their watermark on one MVCC view.
            session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"))
            captured = self._capture_in_session(
                session,
                user_id,
                retained_until=retained_until,
                include_short_term_interest=include_short_term_interest,
                offline_pack=offline_pack,
                excluded_recording_ids=excluded_recording_ids,
                seed=seed,
                page_size=page_size,
                unfamiliar_only=unfamiliar_only,
            )
            session.add(captured.row)
            session.commit()
            return captured.snapshot

    def preview_snapshot(self, user_id: UUID, now: datetime) -> RecommendationInputSnapshot:
        """Use the same snapshot inputs without retaining sharing activity or training traces."""
        with self._sessions() as session:
            session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
            captured = self._capture_in_session(session, user_id, retained_until=now)
            return captured.snapshot

    def _purge_expired(self, user_id: UUID) -> None:
        # Release cleanup locks before ranking. Under READ COMMITTED another
        # device may finish deleting the same expired rows without invalidating
        # the serving snapshot or waiting behind its publication lock.
        params = {"user_id": user_id, "limit": _SNAPSHOT_CLEANUP_BATCH}
        with self._sessions() as session, session.begin():
            session.execute(text("SET TRANSACTION ISOLATION LEVEL READ COMMITTED"))
            session.execute(text(_PURGE_EXPIRED_TEMPORAL_SNAPSHOTS_SQL), params)
            session.execute(text(_PURGE_EXPIRED_SNAPSHOTS_SQL), params)

    def _capture_in_session(
        self,
        session: Session,
        user_id: UUID,
        *,
        retained_until: datetime,
        include_short_term_interest: bool = False,
        offline_pack: bool = False,
        excluded_recording_ids: tuple[UUID, ...] = (),
        seed: int = 0,
        page_size: int = 25,
        unfamiliar_only: bool = False,
    ) -> _CapturedSnapshot:
        params: dict[str, object] = {"user_id": user_id, "limit": self._snapshot_limit}
        sql = _SNAPSHOT_SQL if self._snapshot_policy_version == "1" else _SNAPSHOT_SQL_V2
        audio = self._snapshot_policy_version == "11"
        rotate_liked = audio or self._snapshot_policy_version == "10"
        related = rotate_liked or self._snapshot_policy_version == "9"
        seeded = related or self._snapshot_policy_version == "8"
        balanced = seeded or self._snapshot_policy_version == "7"
        owner_plays = None
        if balanced:
            # Count only the owner's general, deliberate history in the same
            # transaction, independent of availability, exclusions and rotation.
            owner_plays = int(
                session.scalar(text(_OWNER_ORGANIC_PLAYS_SQL), {"user_id": user_id}) or 0
            )
            sql, recovery = _BALANCED_QUERIES[self._snapshot_policy_version]
            if unfamiliar_only:
                sql, recovery = _UNFAMILIAR_QUERIES
                params.update(owner=user_id, model=QA167_MODEL)
            if seeded:
                params["seed"] = seed
            params.update(
                offline_pack=offline_pack,
                queued=list(excluded_recording_ids),
                favorites_source=FAVORITES_PLAYBACK_SOURCE,
                expiry_ms=SHORT_TERM_EXPIRY_MS if include_short_term_interest else 0,
            )
        elif self._snapshot_policy_version == "6":
            params["artist_reserve"] = MAX_RECOMMENDATION_ITEMS
            params["offline_pack"] = offline_pack
            params["queued"] = list(excluded_recording_ids)
            sql = _SNAPSHOT_SQL_V6
        if self._snapshot_policy_version in {"4", "5", "6"} and include_short_term_interest:
            sql = (
                _SNAPSHOT_SQL_V6_WITH_FAVORITES
                if self._snapshot_policy_version == "6"
                else _SNAPSHOT_SQL_V4
            )
            params.update(
                favorites_source=FAVORITES_PLAYBACK_SOURCE, expiry_ms=SHORT_TERM_EXPIRY_MS
            )
        # A discovery page requires the optional QA167 index. Never probe a
        # missing table or silently substitute the regular library on failure.
        tracks: tuple[SnapshotTrack, ...] = ()
        likes: dict[UUID, tuple[str, str | None]] = {}
        played: set[UUID] = set()
        indexed = audio and audio_index_available(session)
        shared_inputs = indexed and not unfamiliar_only
        if shared_inputs:
            page: list[SnapshotTrack] = []
            for item in session.execute(text(_PAGE_AND_SIGNALS_SQL), params).mappings():
                if item["recording_id"] is not None:
                    page.append(_track_from_mapping(item))
                if item["signal_liked"]:
                    likes[item["signal_id"]] = (str(item["signal_credit"]), item["signal_release"])
                if item["signal_played"]:
                    played.add(item["signal_id"])
            tracks = tuple(page)
        elif not unfamiliar_only or indexed:
            rows = session.execute(text(sql), params).mappings()
            tracks = tuple(_track_from_mapping(row) for row in rows)
        # Only repeat the query if the bounded audio probe was exhausted
        # by rejected candidates. Verify before LIMIT on this rare path.
        if (
            balanced
            and len(tracks) == 2 * self._snapshot_limit
            and len(_eligible_v7(user_id, tracks, offline_pack)) < self._snapshot_limit
        ):
            rows = session.execute(text(recovery), params).mappings()
            tracks = tuple(_track_from_mapping(row) for row in rows)
        # Historical V1 captures can run before the artist onboarding schema exists.
        weights, published = (
            starter_evidence(session, user_id, explicit_only=balanced)
            if self._snapshot_policy_version != "1"
            else ({}, ())
        )
        if weights:
            by_id = {track.recording_id: track for track in tracks}
            if not unfamiliar_only:
                for public in published:
                    track = _track_from_mapping(public)
                    by_id.setdefault(track.recording_id, track)
            prioritized = list(by_id.values())
            if not balanced:
                prioritized.sort(
                    key=lambda track: (
                        track.favorites_play_age_ms
                        if track.favorites_play_age_ms is not None
                        else SHORT_TERM_EXPIRY_MS,
                        -weights.get(track.artist_key, 0),
                        -track.added_at_ms,
                        track.recording_id,
                    ),
                )
                prioritized = prioritized[: self._snapshot_limit]
            tracks = tuple(
                replace(track, starter_artist_weight=weights.get(track.artist_key, 0))
                for track in sorted(prioritized, key=lambda track: track.recording_id)
            )
        if balanced:
            allowed = _eligible_v7(user_id, tracks, offline_pack)
            use_audio = indexed and bool(allowed)
            credits = {c.track.artist_key for c in allowed}
            if related and allowed:
                # Taste is independent of the current device, seed and queue.
                # Only eligible, explicit likes in the same MVCC snapshot count.
                like_params = dict(params, offline_pack=False, queued=[], expiry_ms=0)
                if use_audio and not shared_inputs:
                    for recording, credit, release, liked, organic in session.execute(
                        text(_OWNER_SIGNALS_SQL), like_params
                    ):
                        if liked:
                            likes[recording] = (str(credit), release)
                        if organic:
                            played.add(recording)
                elif not use_audio:
                    likes = {
                        recording: (str(credit), release)
                        for recording, credit, release in session.execute(
                            text(_OWNER_LIKED_TRACKS_SQL), like_params
                        )
                    }
                credits.update(credit for credit, _ in likes.values())
            acts = credit_acts(session, credits)
            keys = diversity_credit_keys(session, credits, acts)
            tracks = balanced_library(
                tuple(
                    replace(
                        c.track,
                        artist_acts=acts.get(c.track.artist_key, ()),
                        diversity_artist_key=keys.get(c.track.artist_key),
                    )
                    for c in allowed
                ),
                seed=seed,
                page_size=page_size,
                limit=self._snapshot_limit,
                queued=frozenset(excluded_recording_ids),
                expanded=seeded,
                rotate_liked=rotate_liked,
            )
            if related:
                tracks = freeze_related_likes(tracks, likes, keys)
            if use_audio:
                scores = audio_scores(
                    session,
                    user_id,
                    {t.recording_id for t in tracks},
                    set(likes),
                    played,
                    index_checked=True,
                )
                tracks = tuple(
                    replace(
                        t,
                        audio_similarity_ppm=scores[t.recording_id][0],
                        audio_profile=scores[t.recording_id][1],
                    )
                    if t.recording_id in scores
                    else t
                    for t in tracks
                )
        elif self._snapshot_policy_version in {"3", "4", "5", "6"}:
            credits = {track.artist_key for track in tracks}
            acts = credit_acts(session, credits)
            tracks = tuple(replace(t, artist_acts=acts.get(t.artist_key, ())) for t in tracks)
            if self._snapshot_policy_version in {"5", "6"}:
                fallback = unstructured_credit_keys(session, credits - acts.keys())
                tracks = tuple(
                    replace(
                        track,
                        diversity_artist_key=track.artist_acts[0]
                        if track.artist_acts
                        else fallback.get(track.artist_key),
                    )
                    for track in tracks
                )
        watermark = int(
            session.scalar(
                text(
                    "SELECT COALESCE(max(server_sequence), 0) FROM sync.sync_event "
                    "WHERE user_id = :user_id AND event_type IN "
                    "('LISTENING_EVENT_RECORDED', 'RECOMMENDATION_IMPRESSION_RECORDED', "
                    "'RECOMMENDATION_FEEDBACK_RECORDED', 'USER_TRACK_PREFERENCE_SET')"
                ),
                {"user_id": user_id},
            )
            or 0
        )
        document = recommendation_input_snapshot_document(
            user_id,
            interaction_watermark=watermark,
            tracks=tracks,
            policy_version=self._snapshot_policy_version,
            owner_organic_play_count=owner_plays,
        )
        encoded = _canonical_bytes(document)
        availability_document = recommendation_availability_snapshot_document(tracks)
        policy_document = recommendation_policy_snapshot_document(tracks)
        snapshot_id = uuid7()
        input_digest = sha256(encoded)
        availability_digest = sha256(_canonical_bytes(availability_document)).hexdigest()
        policy_digest = sha256(_canonical_bytes(policy_document))
        catalog_snapshot = max(
            (max(track.added_at_ms, track.last_played_at_ms or 0) for track in tracks),
            default=0,
        )
        row = RecommendationInputSnapshotRow(
            recommendation_input_snapshot_id=snapshot_id,
            user_id=user_id,
            input_snapshot_sha256=input_digest.digest(),
            interaction_watermark=watermark,
            catalog_snapshot=catalog_snapshot,
            availability_snapshot=availability_digest,
            policy_snapshot_sha256=policy_digest.digest(),
            snapshot_document=document,
            retained_until=retained_until,
        )
        snapshot = RecommendationInputSnapshot(
            RecommendationSnapshotRef(
                snapshot_id,
                input_digest.hexdigest(),
                watermark,
                catalog_snapshot,
                availability_digest,
                policy_digest.hexdigest(),
            ),
            tracks,
            retained_until,
            self._snapshot_policy_version,
            owner_plays,
        )
        return _CapturedSnapshot(snapshot, encoded, row)

    def load(self, user_id: UUID, snapshot_id: UUID) -> RecommendationInputSnapshot | None:
        """Load an unexpired retained snapshot without substituting current state."""
        with self._sessions() as session:
            row = session.scalar(
                select(RecommendationInputSnapshotRow).where(
                    RecommendationInputSnapshotRow.user_id == user_id,
                    RecommendationInputSnapshotRow.recommendation_input_snapshot_id == snapshot_id,
                    RecommendationInputSnapshotRow.retained_until > datetime.now(UTC),
                )
            )
            if row is None:
                return None
            document = _json_object(row.snapshot_document)
            track_values = document.get("tracks")
            if not isinstance(track_values, list) or len(track_values) > _MAX_SNAPSHOT_TRACKS:
                return None
            try:
                policy_version = str(_integer(document, "schema_version"))
                owner_plays = (
                    _integer(document, "owner_organic_play_count")
                    if "owner_organic_play_count" in document
                    else None
                )
                if policy_version in {"8", "9", "10", "11"} and owner_plays is None:
                    return None
                if owner_plays is not None and (
                    policy_version not in {"7", "8", "9", "10", "11"} or owner_plays < 0
                ):
                    return None
                if len(track_values) > recommendation_snapshot_limit(policy_version):
                    return None
                tracks = tuple(
                    _track_from_document(
                        _json_object(value),
                        related=policy_version in {"9", "10", "11"},
                        audio=policy_version == "11",
                    )
                    for value in track_values
                )
            except KeyError, TypeError, ValueError:
                return None
            return RecommendationInputSnapshot(
                RecommendationSnapshotRef(
                    row.recommendation_input_snapshot_id,
                    row.input_snapshot_sha256.hex(),
                    row.interaction_watermark,
                    row.catalog_snapshot,
                    row.availability_snapshot,
                    row.policy_snapshot_sha256.hex(),
                ),
                tracks,
                row.retained_until,
                policy_version,
                owner_plays,
            )

    def ensure_pipeline(self, pipeline: PipelineDefinition) -> None:
        """Idempotently register one immutable manifest and reject identity reuse."""
        manifest = pipeline_manifest_document(pipeline)
        digest = sha256(_canonical_bytes(manifest)).digest()
        if digest.hex() != pipeline.manifest_sha256:
            raise ValueError("pipeline manifest hash mismatch")
        with self._sessions() as session:
            session.execute(
                pg_insert(RecommendationPipelineVersionRow)
                .values(
                    pipeline_key=pipeline.pipeline_key,
                    version=pipeline.version,
                    implementation_revision=pipeline.implementation_revision,
                    request_schema_version=1,
                    canonicalization_version=1,
                    manifest=manifest,
                    manifest_sha256=digest,
                    lifecycle_status=pipeline.lifecycle_status,
                )
                .on_conflict_do_nothing(index_elements=["pipeline_key", "version"])
            )
            session.commit()
            row = session.get(
                RecommendationPipelineVersionRow,
                (pipeline.pipeline_key, pipeline.version),
            )
            if row is None or (
                row.manifest_sha256 != digest
                or row.implementation_revision != pipeline.implementation_revision
                or row.lifecycle_status != pipeline.lifecycle_status
            ):
                raise ValueError("pipeline version identity is already registered")

    def save(self, response: RecommendationResponse) -> None:
        """Atomically save the request and every final ranked item."""
        with self._sessions() as session:
            self._save_in_session(session, response)
            session.commit()

    def _save_in_session(self, session: Session, response: RecommendationResponse) -> None:
        trace = response.request
        pipeline = trace.pipeline
        session.add(
            RecommendationRequestRow(
                recommendation_request_id=trace.recommendation_request_id,
                user_id=trace.query.user_id,
                context=trace.query.context,
                surface=trace.query.surface.value,
                pipeline_key=pipeline.pipeline_key,
                pipeline_version=pipeline.version,
                pipeline_manifest_sha256=bytes.fromhex(pipeline.manifest_sha256),
                request_schema_version=trace.query.schema_version,
                request_canonicalization_version=trace.query.canonicalization_version,
                request_sha256=bytes.fromhex(trace.request_sha256),
                recommendation_input_snapshot_id=trace.snapshot.snapshot_id,
                input_snapshot_sha256=bytes.fromhex(trace.snapshot.input_snapshot_sha256),
                interaction_watermark=trace.snapshot.interaction_watermark,
                catalog_snapshot=trace.snapshot.catalog_snapshot,
                availability_snapshot_ref=trace.snapshot.availability_snapshot,
                policy_snapshot_sha256=bytes.fromhex(trace.snapshot.policy_snapshot_sha256),
                request_document=trace.canonical_request,
                shadow=trace.query.shadow,
                model_bundle_version=f"{pipeline.pipeline_key}:{pipeline.version}",
                candidate_policy_version=_component_version(pipeline, "candidate_generator"),
                filter_policy_version=_component_version(pipeline, "filter"),
                reranker_version=_component_version(pipeline, "reranker"),
                seed=trace.query.seed,
                request_features={
                    "limit": trace.query.limit,
                    "exploration": trace.query.exploration,
                },
                created_at=trace.created_at,
            )
        )
        session.flush()
        for item in response.items:
            session.add(
                RecommendationItemRow(
                    recommendation_request_id=trace.recommendation_request_id,
                    rank=item.source_rank,
                    recording_id=item.recording_id,
                    score=Decimal(str(item.score)),
                    candidate_sources=[value.source_key for value in item.contributions],
                    explanation_code=item.reason_code,
                    availability_snapshot={"snapshot_sha256": trace.snapshot.availability_snapshot},
                    contributions=[_contribution_document(value) for value in item.contributions],
                    reason_codes=list(item.reason_codes),
                    item_provenance={
                        "artist_key": item.artist_key,
                        "release_key": item.release_key,
                        "section": item.section,
                    },
                )
            )
        session.flush()

    def serve_atomic(
        self,
        query: RecommendationQuery,
        *,
        retained_until: datetime,
        serve: Callable[
            [RecommendationInputSnapshot],
            tuple[RecommendationResponse, tuple[ScoredCandidate, ...]],
        ],
        include_short_term_interest: bool = False,
    ) -> RecommendationResponse:
        """A failure leaves no original-request trace or partial capture behind."""
        self._purge_expired(query.user_id)
        with self._sessions() as session, session.begin():
            session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"))
            capture = None if query.shadow else self._native_capture
            revision = capture.preview_grant(session, query.user_id) if capture else None
            captured = self._capture_in_session(
                session,
                query.user_id,
                retained_until=retained_until,
                include_short_term_interest=include_short_term_interest,
                offline_pack=query.surface is RecommendationSurface.OFFLINE_PACK,
                excluded_recording_ids=query.excluded_recording_ids,
                seed=query.seed,
                page_size=query.limit,
                unfamiliar_only=query.unfamiliar_only,
            )
            response, scored = serve(captured.snapshot)
            prepared = None
            if capture is not None and revision is not None:
                prepared = capture.prepare(
                    session,
                    response,
                    captured.snapshot,
                    revision,
                    canonical_input=captured.canonical_input,
                    scored=scored,
                )
            if capture is not None:
                # Take the owner lock only after ranking and encoding. Even a
                # snapshot INSERT would acquire an FK row lock before this point.
                capture.lock_for_publication(session, query.user_id, prepared)
            session.add(captured.row)
            session.flush()
            self._save_in_session(session, response)
            if capture is not None and prepared is not None:
                capture.save(session, response, prepared)
            return response

    def exact(self, user_id: UUID, request_id: UUID) -> RecommendationResponse | None:
        """Return persisted response bytes semantically, never rerunning the pipeline."""
        with self._sessions() as session:
            trace = self._trace(session, user_id, request_id)
            if trace is None:
                return None
            rows = list(
                session.scalars(
                    select(RecommendationItemRow)
                    .where(RecommendationItemRow.recommendation_request_id == request_id)
                    .order_by(RecommendationItemRow.rank)
                )
            )
            return RecommendationResponse(trace, tuple(_ranked_from_row(row) for row in rows))

    def request(self, user_id: UUID, request_id: UUID) -> RecommendationRequestTrace | None:
        """Return one replay-complete owner-filtered request trace."""
        with self._sessions() as session:
            return self._trace(session, user_id, request_id)

    def save_pack(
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
        """Persist one owner/device-bound canonical pack."""
        trace = response.request
        with self._sessions() as session:
            session.add(
                OfflineRecommendationPackRow(
                    offline_pack_id=offline_pack_id,
                    user_id=user_id,
                    device_id=device_id,
                    recommendation_request_id=trace.recommendation_request_id,
                    pipeline_key=trace.pipeline.pipeline_key,
                    pipeline_version=trace.pipeline.version,
                    input_snapshot_sha256=bytes.fromhex(trace.snapshot.input_snapshot_sha256),
                    catalog_snapshot=trace.snapshot.catalog_snapshot,
                    model_bundle_version=(
                        f"{trace.pipeline.pipeline_key}:{trace.pipeline.version}"
                    ),
                    payload_version=1,
                    payload_encoding="RAW_JSON",
                    payload=payload,
                    payload_sha256=payload_sha256,
                    created_at=created_at,
                    expires_at=expires_at,
                )
            )
            session.commit()

    def _trace(
        self, session: Session, user_id: UUID, request_id: UUID
    ) -> RecommendationRequestTrace | None:
        statement: Select[tuple[RecommendationRequestRow]] = select(RecommendationRequestRow).where(
            RecommendationRequestRow.recommendation_request_id == request_id,
            RecommendationRequestRow.user_id == user_id,
        )
        row = session.scalar(statement)
        if row is None or not _is_replay_complete(row):
            return None
        pipeline_row = session.get(
            RecommendationPipelineVersionRow,
            (cast(str, row.pipeline_key), cast(str, row.pipeline_version)),
        )
        if pipeline_row is None:
            return None
        request_document = _json_object(row.request_document)
        snapshot_id = row.recommendation_input_snapshot_id or _snapshot_id(request_document)
        if snapshot_id is None:
            return None
        query = _query_from_document(request_document)
        pipeline = _pipeline_from_row(pipeline_row)
        return RecommendationRequestTrace(
            recommendation_request_id=row.recommendation_request_id,
            query=query,
            pipeline=pipeline,
            snapshot=RecommendationSnapshotRef(
                snapshot_id,
                cast(bytes, row.input_snapshot_sha256).hex(),
                cast(int, row.interaction_watermark),
                cast(int, row.catalog_snapshot),
                cast(str, row.availability_snapshot_ref),
                cast(bytes, row.policy_snapshot_sha256).hex(),
            ),
            request_sha256=cast(bytes, row.request_sha256).hex(),
            canonical_request=request_document,
            created_at=row.created_at,
        )


class SqlAlchemyOfflinePackRepository:
    """Named adapter avoiding ambiguity between trace and pack ``save`` methods."""

    def __init__(self, runtime: SqlAlchemyRecommendationRuntime) -> None:
        self._runtime = runtime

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
        self._runtime.save_pack(
            user_id=user_id,
            device_id=device_id,
            response=response,
            offline_pack_id=offline_pack_id,
            payload=payload,
            payload_sha256=payload_sha256,
            created_at=created_at,
            expires_at=expires_at,
        )


def _is_replay_complete(row: RecommendationRequestRow) -> bool:
    return all(
        value is not None
        for value in (
            row.surface,
            row.pipeline_key,
            row.pipeline_version,
            row.pipeline_manifest_sha256,
            row.request_schema_version,
            row.request_canonicalization_version,
            row.request_sha256,
            row.input_snapshot_sha256,
            row.interaction_watermark,
            row.catalog_snapshot,
            row.availability_snapshot_ref,
            row.policy_snapshot_sha256,
            row.request_document,
        )
    )


def _snapshot_id(request_document: Mapping[str, JsonValue]) -> UUID | None:
    value = request_document.get("snapshot")
    if not isinstance(value, dict):
        return None
    raw = value.get("snapshot_id")
    if not isinstance(raw, str):
        return None
    try:
        return UUID(raw)
    except ValueError:
        return None


def _query_from_document(value: Mapping[str, JsonValue]) -> RecommendationQuery:
    return RecommendationQuery(
        user_id=UUID(_string(value, "user_id")),
        surface=RecommendationSurface(_string(value, "surface")),
        context=_string(value, "context"),
        limit=_integer(value, "limit"),
        exploration=_number(value, "exploration"),
        seed=_integer(value, "seed"),
        schema_version=_integer(value, "schema_version"),
        canonicalization_version=_integer(value, "canonicalization_version"),
        shadow=_boolean(value, "shadow"),
        excluded_recording_ids=decode_recommendation_exclusions(
            value.get("exclude_recording_ids", [])
        ),
        unfamiliar_only=decode_unfamiliar_only(value.get("unfamiliar_only", False)),
    )


def _pipeline_from_row(row: RecommendationPipelineVersionRow) -> PipelineDefinition:
    manifest = _json_object(row.manifest)
    component_values = manifest.get("components")
    budget_values = manifest.get("generator_budgets")
    if not isinstance(component_values, list) or not isinstance(budget_values, list):
        raise ValueError("pipeline manifest is invalid")
    components = tuple(
        ComponentVersionRef(
            _string(_json_object(value), "key"),
            _string(_json_object(value), "kind"),
            _string(_json_object(value), "version"),
            _string(_json_object(value), "config_sha256"),
        )
        for value in component_values
    )
    budgets: list[tuple[str, int]] = []
    for value in budget_values:
        if (
            not isinstance(value, list)
            or len(value) != 2
            or not isinstance(value[0], str)
            or not isinstance(value[1], int)
        ):
            raise ValueError("pipeline generator budget is invalid")
        budgets.append((value[0], value[1]))
    return PipelineDefinition(
        row.pipeline_key,
        row.version,
        row.implementation_revision,
        row.manifest_sha256.hex(),
        components,
        tuple(budgets),
        _integer(manifest, "max_artist_repeat"),
        _integer(manifest, "max_release_repeat"),
        row.lifecycle_status,
    )


def _ranked_from_row(row: RecommendationItemRow) -> RankedRecommendation:
    contribution_values = row.contributions
    if not isinstance(contribution_values, list):
        raise ValueError("recommendation contributions are invalid")
    contributions = tuple(
        CandidateContribution(
            _string(_json_object(value), "source_key"),
            _string(_json_object(value), "source_version"),
            _integer(_json_object(value), "source_rank"),
            _number(_json_object(value), "raw_score"),
            _json_object(_json_object(value).get("provenance")),
        )
        for value in contribution_values
    )
    provenance = _json_object(row.item_provenance)
    release = provenance.get("release_key")
    return RankedRecommendation(
        row.recording_id,
        row.rank,
        float(row.score),
        row.explanation_code,
        tuple(row.reason_codes),
        contributions,
        _string(provenance, "artist_key"),
        release if isinstance(release, str) else None,
        _string(provenance, "section"),
    )


def _component_version(pipeline: PipelineDefinition, kind: str) -> str:
    return ",".join(
        f"{value.key}:{value.version}:{value.config_sha256}"
        for value in pipeline.components
        if value.kind == kind
    )


def _contribution_document(value: CandidateContribution) -> dict[str, JsonValue]:
    return {
        "source_key": value.source_key,
        "source_version": value.source_version,
        "source_rank": value.source_rank,
        "raw_score": value.raw_score,
        "provenance": value.provenance,
    }


def _track_from_mapping(value: RowMapping) -> SnapshotTrack:
    return SnapshotTrack(
        recording_id=cast(UUID, value["recording_id"]),
        user_track_ref_id=cast(UUID | None, value["user_track_ref_id"]),
        artist_key=str(value["artist_key"]),
        release_key=None if value["release_key"] is None else str(value["release_key"]),
        metadata_tokens=tuple(
            str(item) for item in cast(Sequence[object], value["metadata_tokens"])
        ),
        availability=str(value["availability"]),
        authorized=bool(value["authorized"]),
        identity_status=str(value["identity_status"]),
        preference="NEUTRAL"
        if value["excluded"] and value["preference"] == "LIKED"
        else str(value["preference"]),
        excluded=bool(value["excluded"]),
        play_count=cast(int, value["play_count"]),
        organic_play_count=cast(int, value["organic_play_count"]),
        recommended_play_count=cast(int, value["recommended_play_count"]),
        last_played_at_ms=(
            None if value["last_played_at_ms"] is None else cast(int, value["last_played_at_ms"])
        ),
        added_at_ms=cast(int, value["added_at_ms"]),
        release_date_ordinal=(
            None
            if value["release_date_ordinal"] is None
            else cast(int, value["release_date_ordinal"])
        ),
        owner_identity_decision_id=cast(UUID | None, value.get("owner_identity_decision_id")),
        verified_audio_variant_id=cast(UUID | None, value.get("verified_audio_variant_id")),
        favorites_play_age_ms=cast(int | None, value.get("favorites_play_age_ms")),
    )


def _track_from_document(
    value: Mapping[str, JsonValue], *, related: bool = False, audio: bool = False
) -> SnapshotTrack:
    ref = value.get("user_track_ref_id")
    release = value.get("release_key")
    tokens = value.get("metadata_tokens")
    if not isinstance(tokens, list) or not all(isinstance(token, str) for token in tokens):
        raise ValueError("snapshot metadata tokens are invalid")
    return SnapshotTrack(
        UUID(_string(value, "recording_id")),
        UUID(ref) if isinstance(ref, str) else None,
        _string(value, "artist_key"),
        release if isinstance(release, str) else None,
        tuple(cast(list[str], tokens)),
        _string(value, "availability"),
        _boolean(value, "authorized"),
        _string(value, "identity_status"),
        _string(value, "preference"),
        _boolean(value, "excluded"),
        _integer(value, "play_count"),
        _integer(value, "organic_play_count"),
        _integer(value, "recommended_play_count"),
        _optional_integer(value, "last_played_at_ms"),
        _integer(value, "added_at_ms"),
        _optional_integer(value, "release_date_ordinal"),
        _optional_uuid(value, "owner_identity_decision_id"),
        _optional_uuid(value, "verified_audio_variant_id"),
        _integer(value, "starter_artist_weight") if "starter_artist_weight" in value else 0,
        snapshot_artist_acts(value.get("artist_acts", [])),
        _optional_integer(value, "favorites_play_age_ms"),
        _string(value, "diversity_artist_key") if "diversity_artist_key" in value else None,
        _integer(value, "other_artist_likes") if related else 0,
        _integer(value, "other_release_likes") if related else 0,
        _integer(value, "audio_similarity_ppm")
        if audio and value["audio_similarity_ppm"] is not None
        else None,
        _string(value, "audio_profile") if audio and value["audio_profile"] is not None else None,
    )


def _optional_uuid(value: Mapping[str, JsonValue], key: str) -> UUID | None:
    return None if value.get(key) is None else UUID(_string(value, key))


def _json_object(value: object) -> dict[str, JsonValue]:
    if not isinstance(value, dict) or not all(isinstance(key, str) for key in value):
        raise ValueError("expected JSON object")
    return cast(dict[str, JsonValue], value)


def _string(value: Mapping[str, JsonValue], key: str) -> str:
    item = value.get(key)
    if not isinstance(item, str):
        raise ValueError(key)
    return item


def _integer(value: Mapping[str, JsonValue], key: str) -> int:
    item = value.get(key)
    if not isinstance(item, int) or isinstance(item, bool):
        raise ValueError(key)
    return item


def _optional_integer(value: Mapping[str, JsonValue], key: str) -> int | None:
    item = value.get(key)
    if item is None:
        return None
    return _integer(value, key)


def _number(value: Mapping[str, JsonValue], key: str) -> float:
    item = value.get(key)
    if not isinstance(item, int | float) or isinstance(item, bool):
        raise ValueError(key)
    return float(item)


def _boolean(value: Mapping[str, JsonValue], key: str) -> bool:
    item = value.get(key)
    if not isinstance(item, bool):
        raise ValueError(key)
    return item


def _canonical_bytes(value: dict[str, JsonValue]) -> bytes:
    try:
        return canonical_records(value)
    except (rfc8785.CanonicalizationError, TypeError, ValueError) as error:
        raise ValueError("recommendation persistence document is invalid") from error


_OWNER_ORGANIC_PLAYS_SQL = f"""
SELECT count(*) FROM library.listening_event e
WHERE e.user_id=:user_id AND e.started_at<=transaction_timestamp()
  AND NOT e.excluded_from_taste
  AND {ORGANIC_LISTEN} AND ({GENERAL_LISTEN})
"""


def _eligible_v7(
    user_id: UUID, tracks: Sequence[SnapshotTrack], offline_pack: bool
) -> Sequence[Candidate]:
    surface = (
        RecommendationSurface.OFFLINE_PACK
        if offline_pack
        else RecommendationSurface.RECOMMENDATIONS
    )
    return OwnerVerifiedRecommendationFilter().apply(
        RecommendationQuery(user_id, surface),
        tuple(Candidate(t, ()) for t in tracks),
    )


_PREFERRED_SOURCE = """
combined AS (
    SELECT * FROM library_candidates
    UNION ALL
    SELECT * FROM vault_candidates
), preferred_source AS (
    SELECT DISTINCT ON (recording_id) recording_id, user_track_ref_id, availability, added_at_ms
    FROM combined
    ORDER BY recording_id, source_priority, added_at_ms DESC
"""

# uq_library_entry_active and uq_user_track_ref_active_recording make the
# owner's live library unique. Only Vault-only recordings need deduplication.
# Preserve even a PENDING library entry's precedence over a playable variant.
_SHARED_SOURCE = """
preferred_source AS (
    SELECT recording_id, user_track_ref_id, availability, added_at_ms FROM library_candidates
    UNION ALL
    (SELECT DISTINCT ON (v.recording_id)
            v.recording_id, v.user_track_ref_id, v.availability, v.added_at_ms
     FROM vault_candidates v
     WHERE NOT EXISTS (SELECT FROM library_candidates l WHERE l.recording_id=v.recording_id)
     ORDER BY v.recording_id, v.added_at_ms DESC)
"""


def _snapshot_catalog_sql(*, explicit_only: bool, shared: bool = False) -> str:
    return f"""
WITH portable_preferences AS (
    SELECT DISTINCT ON (ref.recording_id)
           ref.recording_id, signal.updated_at,
           CASE WHEN signal.interaction IN ('LIKE','COMPLETE') AND signal.weight>0 THEN 'LIKED'
                WHEN signal.interaction IN ('DISLIKE','SKIP') AND signal.weight<0 THEN 'DISLIKED'
                ELSE 'NEUTRAL' END AS preference,
           signal.interaction='EXCLUDE' AS excluded
    FROM library.portable_taste_signal signal
    JOIN library.user_track_ref ref ON ref.user_track_ref_id=signal.user_track_ref_id
                                  AND ref.user_id=signal.user_id
    WHERE signal.user_id=:user_id AND ref.recording_id IS NOT NULL
      AND ref.resolution_status='RESOLVED' AND ref.deleted_at IS NULL
      AND signal.occurred_at_ms<=floor(extract(epoch FROM now())*1000)::bigint
      AND signal.updated_at<=now()
      AND {EXPLICIT_TASTE if explicit_only else "true"}
    ORDER BY ref.recording_id,signal.occurred_at_ms DESC,signal.record_id ASC
), library_candidates AS (
    SELECT ref.recording_id, ref.user_track_ref_id, entry.availability_status AS availability,
           floor(extract(epoch FROM entry.added_at) * 1000)::bigint AS added_at_ms,
           0 AS source_priority
    FROM library.library_entry entry
    JOIN library.user_track_ref ref ON ref.user_track_ref_id = entry.user_track_ref_id
    WHERE entry.user_id = :user_id
      {"AND ref.user_id = :user_id" if shared else ""}
      AND entry.removed_at IS NULL
      AND ref.deleted_at IS NULL AND ref.recording_id IS NOT NULL
), vault_candidates AS (
    SELECT variant.recording_id, owned_ref.user_track_ref_id, 'VAULT'::text AS availability,
           floor(extract(epoch FROM variant.created_at) * 1000)::bigint AS added_at_ms,
           1 AS source_priority
    FROM vault.acquisition_record acquisition
    JOIN vault.audio_variant variant ON variant.audio_variant_id = acquisition.audio_variant_id
    JOIN vault.vault_object object ON object.vault_object_id = variant.vault_object_id
    -- uq_user_track_ref_active_recording guarantees at most one live owner reference.
    LEFT JOIN library.user_track_ref owned_ref
      ON owned_ref.user_id = :user_id AND owned_ref.recording_id = variant.recording_id
     AND owned_ref.deleted_at IS NULL
    WHERE acquisition.authorized_by_user_id = :user_id
      AND variant.validation_status = 'VALID'
      AND variant.deleted_at IS NULL
      AND object.commit_status = 'COMMITTED'
      AND EXISTS (
          SELECT 1 FROM vault.vault_replica replica
          WHERE replica.vault_object_id = object.vault_object_id
            AND replica.replica_status = 'AVAILABLE'
      )
), {_SHARED_SOURCE if shared else _PREFERRED_SOURCE}
), deduped AS (
    SELECT source.*, recording.artist_credit_id, recording.identity_status, true AS authorized,
           CASE WHEN portable.updated_at>coalesce(preference.updated_at,'epoch'::timestamptz)
                THEN portable.preference
                ELSE coalesce(preference.preference,'NEUTRAL') END AS preference,
           CASE WHEN portable.updated_at>coalesce(preference.updated_at,'epoch'::timestamptz)
                THEN portable.excluded
                ELSE coalesce(preference.excluded_from_taste,false) END AS excluded
    FROM preferred_source source
    JOIN catalog.recording recording ON recording.recording_id = source.recording_id
                                   AND recording.deleted_at IS NULL
    LEFT JOIN library.user_track_preference preference
        ON preference.user_track_ref_id = source.user_track_ref_id
    LEFT JOIN portable_preferences portable ON portable.recording_id = source.recording_id
)
"""


# History, release dates and tokens do not participate in page or artist selection.
# Fetch them once for the bounded page inside the original statement's MVCC snapshot.
def _snapshot_page_sql(
    selection: str,
    *,
    favorites: bool = False,
    reserve: bool = False,
    balanced: bool = False,
    seeded: bool = False,
    catalog: str | None = None,
) -> str:
    organic = ORGANIC_LISTEN if balanced else "event_origin <> 'RECOMMENDED'"
    recommended = (
        "event_origin IN ('RECOMMENDED','WAVE')" if balanced else "event_origin = 'RECOMMENDED'"
    )
    fields = ", page.favorites_play_age_ms" if favorites else ""
    if reserve:
        fields += ", page.reserved"
    if balanced:
        fields += ", page.queued, page.lane"
    release_key = "page.rotation_release" if seeded else "release.release_id::text"
    return f"""
WITH page AS MATERIALIZED (
{_snapshot_catalog_sql(explicit_only=balanced) if catalog is None else catalog}
{selection}
), history AS (
    SELECT recording_id,
           count(*) FILTER (WHERE NOT excluded_from_taste) AS play_count,
           count(*) FILTER (
               WHERE NOT excluded_from_taste AND {organic}
           ) AS organic_play_count,
           count(*) FILTER (
               WHERE NOT excluded_from_taste AND {recommended}
           ) AS recommended_play_count,
           max(started_at) FILTER (WHERE NOT excluded_from_taste) AS last_played_at
    FROM library.listening_event e
    WHERE user_id = :user_id AND recording_id IS NOT NULL
      AND e.recording_id IN (SELECT recording_id FROM page)
      AND {GENERAL_LISTEN}
    GROUP BY recording_id
), release_metadata AS (
    SELECT DISTINCT ON (rt.recording_id)
           rt.recording_id, rel.release_id, rel.release_date
    FROM catalog.release_track rt
    JOIN catalog.medium medium ON medium.medium_id = rt.medium_id
    JOIN catalog.release rel ON rel.release_id = medium.release_id
    WHERE rt.deleted_at IS NULL AND medium.deleted_at IS NULL AND rel.deleted_at IS NULL
      AND rt.recording_id IN (SELECT recording_id FROM page)
    ORDER BY rt.recording_id, rel.release_date DESC NULLS LAST, rel.release_id
)
SELECT page.recording_id, page.user_track_ref_id, page.artist_credit_id::text AS artist_key,
       {release_key} AS release_key,
       ARRAY[recording.recording_kind, coalesce(recording.version_text, ''),
             recording.normalized_title]::text[] AS metadata_tokens,
       page.availability, page.authorized, page.identity_status, page.preference, page.excluded,
       coalesce(history.play_count, 0)::bigint AS play_count,
       coalesce(history.organic_play_count, 0)::bigint AS organic_play_count,
       coalesce(history.recommended_play_count, 0)::bigint AS recommended_play_count,
       floor(extract(epoch FROM history.last_played_at) * 1000)::bigint AS last_played_at_ms,
       page.added_at_ms,
       (release.release_date - DATE '0001-01-01' + 1)::integer AS release_date_ordinal{fields}
FROM page
JOIN catalog.recording recording ON recording.recording_id = page.recording_id
LEFT JOIN history ON history.recording_id = page.recording_id
LEFT JOIN release_metadata release ON release.recording_id = page.recording_id
"""


_SNAPSHOT_SQL = (
    _snapshot_page_sql("SELECT * FROM deduped ORDER BY added_at_ms DESC, recording_id LIMIT :limit")
    + "ORDER BY page.recording_id"
)


def _favorite_recency_sql(*, explicit_only: bool) -> str:
    return f""",
favorite_recency AS (
    SELECT coalesce(e.recording_id, ref.recording_id) AS recording_id,
           floor(extract(epoch FROM (transaction_timestamp() - max(e.started_at)))
                 * 1000)::bigint AS favorites_play_age_ms
    FROM library.listening_event e
    JOIN sync.sync_event event ON event.event_id = e.listening_event_id
                              AND event.user_id = e.user_id
    JOIN library.user_track_ref ref ON ref.user_track_ref_id = e.user_track_ref_id
                                   AND ref.user_id = e.user_id AND ref.deleted_at IS NULL
    WHERE e.user_id = :user_id
      AND e.started_at > transaction_timestamp()
                              - CAST(:expiry_ms AS bigint) * interval '1 millisecond'
      AND e.started_at <= transaction_timestamp()
      AND e.event_origin = 'ORGANIC' AND e.recommendation_request_id IS NULL
      AND NOT e.excluded_from_taste
      AND {ORGANIC_LISTEN if explicit_only else "true"}
      AND {GENERAL_LISTEN if explicit_only else "true"}
      AND event.event_type = 'LISTENING_EVENT_RECORDED'
      AND event.payload ->> 'playback_source' = :favorites_source
    GROUP BY coalesce(e.recording_id, ref.recording_id)
)
"""


_FAVORITE_RECENCY_SQL = _favorite_recency_sql(explicit_only=False)

_SNAPSHOT_SQL_WITH_FAVORITES = _snapshot_page_sql(
    _FAVORITE_RECENCY_SQL
    + """
SELECT deduped.*, recency.favorites_play_age_ms
FROM deduped
LEFT JOIN favorite_recency recency ON recency.recording_id = deduped.recording_id
                                 AND NOT deduped.excluded AND deduped.preference <> 'DISLIKED'
ORDER BY recency.favorites_play_age_ms NULLS LAST, deduped.added_at_ms DESC, deduped.recording_id
LIMIT :limit
""",
    favorites=True,
)

# Preserve V1 selection and ordering verbatim for historical replay. Evidence is
# evaluated in the same MVCC snapshot, only for the explicitly bounded V2 universe.
_OWNER_DECISION_SQL = """
)
SELECT selected_tracks.*, decision.decision_id AS owner_identity_decision_id,
       audio.audio_variant_id AS verified_audio_variant_id
FROM selected_tracks
LEFT JOIN library.user_track_ref ref
  ON ref.user_track_ref_id = selected_tracks.user_track_ref_id
 AND ref.user_id = :user_id AND ref.recording_id = selected_tracks.recording_id
 AND ref.deleted_at IS NULL AND ref.resolution_status = 'RESOLVED'
LEFT JOIN identity.match_decision decision
  ON decision.decision_id = ref.current_match_decision_id
 AND decision.owner_user_id = :user_id
 AND decision.user_track_ref_id = ref.user_track_ref_id
 AND decision.candidate_recording_id = selected_tracks.recording_id
 AND decision.query_type = 'USER_TRACK_REF'
 AND decision.decision_kind = 'REVIEW_ACTION' AND decision.execution_mode = 'APPLIED'
 AND decision.review_action IN ('CREATE_RECORDING', 'ACCEPT')
 AND decision.actor_type = 'USER' AND decision.actor_user_id = :user_id
"""
_SNAPSHOT_VERIFIED_AUDIO_SQL = (
    _OWNER_DECISION_SQL
    + """
LEFT JOIN LATERAL (
    SELECT variant.audio_variant_id
    FROM vault.recording_canonical_variant canonical
    JOIN vault.audio_variant variant ON variant.audio_variant_id = canonical.audio_variant_id
    JOIN vault.vault_object object ON object.vault_object_id = variant.vault_object_id
    WHERE canonical.recording_id = selected_tracks.recording_id
      AND variant.recording_id = selected_tracks.recording_id
      AND variant.validation_status = 'VALID' AND variant.deleted_at IS NULL
      AND object.commit_status = 'COMMITTED'
      AND EXISTS (
          SELECT 1 FROM library.library_entry entry
          WHERE entry.user_track_ref_id = ref.user_track_ref_id
            AND entry.user_id = :user_id AND entry.removed_at IS NULL
      )
      AND NOT EXISTS (
          SELECT 1 FROM identity.recording_redirect redirect
          WHERE redirect.source_recording_id = selected_tracks.recording_id
      )
      AND EXISTS (
          SELECT 1 FROM vault.vault_replica replica
          WHERE replica.vault_object_id = object.vault_object_id
            AND replica.replica_status = 'AVAILABLE'
            AND replica.storage_backend = 'LOCAL_FILESYSTEM'
            AND replica.verified_at IS NOT NULL
      )
) audio ON true
ORDER BY selected_tracks.recording_id
"""
)

_SNAPSHOT_SQL_V2 = "WITH selected_tracks AS (" + _SNAPSHOT_SQL + _SNAPSHOT_VERIFIED_AUDIO_SQL
# Give older recordings a turn without scanning their audio on every request.
# The UTC day rotates the shortlist. The session seed selects within it in Python.
_OFFLINE_ELIGIBILITY = """
          (NOT :offline_pack OR d.availability='LOCAL'
           OR (d.availability='VAULT' AND d.user_track_ref_id IS NOT NULL))
"""
_ONLINE_POOL_PREFIX = (
    _favorite_recency_sql(explicit_only=True)
    + """,
pool AS (
    SELECT d.*, f.favorites_play_age_ms,
           d.recording_id = ANY(CAST(:queued AS uuid[])) AS queued,
           hashtextextended(d.recording_id::text,
               (now() AT TIME ZONE 'UTC')::date - DATE '2000-01-01') AS rotation,
           coalesce(nullif(lower(trim(c.display_name)), ''),d.artist_credit_id::text) AS artist
    FROM deduped d
    LEFT JOIN favorite_recency f USING(recording_id)
    LEFT JOIN catalog.artist_credit c ON c.artist_credit_id=d.artist_credit_id
    WHERE d.authorized AND NOT d.excluded AND d.preference<>'DISLIKED'
      AND d.availability IN ('LOCAL','VAULT','EXTERNAL')
      AND (d.identity_status='ACTIVE'
           OR (d.identity_status='PROVISIONAL' AND d.user_track_ref_id IS NOT NULL))
"""
)
_BALANCED_POOL_PREFIX = _ONLINE_POOL_PREFIX + " AND " + _OFFLINE_ELIGIBILITY
_BALANCED_POOL = _BALANCED_POOL_PREFIX + ")"

# Build one owner-scoped set across all contexts, including special Waves and
# short skips. An imported alias may never receive a resolved reference. Prefer
# the recording actually played, then the current match, then the import link.
_FAMILIAR_RECORDINGS = f""",
owner_refs AS MATERIALIZED (
    SELECT ref.user_track_ref_id,
           coalesce(ref.recording_id, imported.source_recording_id) AS recording_id
    FROM library.user_track_ref ref
    LEFT JOIN playlist.imported_track_reference imported USING(user_track_ref_id)
    WHERE ref.user_id=:user_id
), familiar AS MATERIALIZED (
    SELECT coalesce(e.recording_id, ref.recording_id) AS recording_id
    FROM library.listening_event e LEFT JOIN owner_refs ref USING(user_track_ref_id)
    WHERE e.user_id=:user_id
    UNION
    SELECT ref.recording_id
    FROM library.portable_taste_signal signal JOIN owner_refs ref USING(user_track_ref_id)
    WHERE signal.user_id=:user_id AND signal.updated_at<=now()
      AND signal.occurred_at_ms<=floor(extract(epoch FROM now())*1000)::bigint
      AND (signal.interaction IN ('COMPLETE','SKIP') OR {EXPLICIT_TASTE})
    UNION
    SELECT ref.recording_id
    FROM library.user_track_preference p JOIN owner_refs ref USING(user_track_ref_id)
    WHERE p.excluded_from_taste OR p.preference<>'NEUTRAL' OR p.rating IS NOT NULL
)
"""

# Restrict only the candidate pool. The owner's full signals still define QA167
# centres and related likes, and they stay independent of the current queue.
# Compute the eligible set once. EXCEPT also handles unresolved history (NULL).
# IS TRUE keeps membership as a predicate: a semi join may otherwise rescan
# the entire profile per candidate when live recordings are underestimated.
_UNFAMILIAR_POOL = (
    _FAMILIAR_RECORDINGS
    + _BALANCED_POOL_PREFIX
    + """
      AND d.preference='NEUTRAL'
      AND (d.recording_id IN (
"""
    + PROFILE_RECORDINGS_SQL
    + " EXCEPT SELECT recording_id FROM familiar)) IS TRUE)"
    + RELEASE_ROTATION_INPUTS
    + LIKED_ROUNDS
)
_V7_POOL = (
    _BALANCED_POOL
    + """, rounds AS (
    SELECT pool.*, row_number() OVER (
        PARTITION BY queued, artist, preference ORDER BY rotation, recording_id
    ) AS turn
    FROM pool
), candidates AS (
    SELECT rounds.*, row_number() OVER (
        PARTITION BY queued, preference ORDER BY turn,
        hashtextextended(artist, (now() AT TIME ZONE 'UTC')::date - DATE '2000-01-01'),
        recording_id
    ) AS lane
    FROM rounds
)
SELECT * FROM candidates
"""
)
_V7_ORDER = """
ORDER BY queued, favorites_play_age_ms NULLS LAST,
         (preference='LIKED' AND lane<=:limit/4) DESC,
         preference='LIKED', lane, recording_id
LIMIT (2 * :limit)
"""
_V8_INPUTS = _BALANCED_POOL + RELEASE_ROTATION_INPUTS
_V8_POOL = _V8_INPUTS + SEEDED_ROUNDS
_V10_POOL = _V8_INPUTS + LIKED_ROUNDS

# Interest evidence is read before either selection limit. Keep the online
# owner and identity checks, without fetching history, tokens or audio payloads.
_OWNER_LIKED_TRACKS_SQL = (
    "WITH verified AS (WITH selected_tracks AS ("
    + _snapshot_catalog_sql(explicit_only=True)
    + _V8_INPUTS
    + """
    SELECT recording_id,user_track_ref_id,artist_credit_id,rotation_release,identity_status
    FROM rotation_inputs WHERE preference='LIKED'
    """
    + _SNAPSHOT_VERIFIED_AUDIO_SQL
    + """
    )
    SELECT recording_id,artist_credit_id,rotation_release FROM verified
    WHERE identity_status='ACTIVE'
       OR (owner_identity_decision_id IS NOT NULL AND verified_audio_variant_id IS NOT NULL)
    """
)


# A song contributes at most once to each reference group, regardless of
# play count. Both groups pass the same owner, veto and audio checks as V9.
_SIGNAL_INPUTS = f"""organic AS (
        SELECT DISTINCT e.recording_id
        FROM library.listening_event e
        WHERE e.user_id=:user_id AND e.recording_id IS NOT NULL
          AND e.started_at<=transaction_timestamp() AND NOT e.excluded_from_taste
          AND {ORGANIC_LISTEN} AND ({GENERAL_LISTEN})
    ), verified AS (WITH selected_tracks AS (
    SELECT r.recording_id,r.user_track_ref_id,r.artist_credit_id,r.rotation_release,
           r.identity_status,r.preference='LIKED' AS liked,o.recording_id IS NOT NULL AS played
    FROM rotation_inputs r LEFT JOIN organic o USING(recording_id)
    WHERE r.preference='LIKED' OR o.recording_id IS NOT NULL
    """
_VERIFIED_SIGNALS = """
    )
    SELECT recording_id,artist_credit_id,rotation_release,liked,played FROM verified
    WHERE identity_status='ACTIVE'
       OR (owner_identity_decision_id IS NOT NULL AND verified_audio_variant_id IS NOT NULL)
    """
_OWNER_SIGNALS_SQL = (
    _snapshot_catalog_sql(explicit_only=True)
    + _V8_INPUTS
    + ", "
    + _SIGNAL_INPUTS
    + _SNAPSHOT_VERIFIED_AUDIO_SQL
    + _VERIFIED_SIGNALS
)

# Resolve the same evidence as the bounded LATERAL probe above for both
# consumers. The canonical variant is unique; check its recording separately
# so PostgreSQL does not treat the two correlated keys as independent.
_SHARED_AUDIO = """
, approved AS MATERIALIZED (
    SELECT u.recording_id, u.user_track_ref_id, v.audio_variant_id
    FROM library.user_track_ref u
    JOIN library.library_entry l USING(user_id,user_track_ref_id)
    JOIN vault.recording_canonical_variant c USING(recording_id)
    JOIN vault.audio_variant v ON v.audio_variant_id=c.audio_variant_id
                              AND coalesce(v.recording_id=c.recording_id,false)
    JOIN vault.vault_object o USING(vault_object_id)
    WHERE u.user_id=:user_id AND u.deleted_at IS NULL AND u.resolution_status='RESOLVED'
      AND l.removed_at IS NULL
      AND v.deleted_at IS NULL AND v.validation_status='VALID'
      AND o.commit_status='COMMITTED'
      AND NOT EXISTS (SELECT FROM identity.recording_redirect d
                      WHERE d.source_recording_id=u.recording_id)
      AND EXISTS (SELECT FROM vault.vault_replica vr WHERE vr.vault_object_id=o.vault_object_id
                  AND vr.replica_status='AVAILABLE' AND vr.storage_backend='LOCAL_FILESYSTEM'
                  AND vr.verified_at IS NOT NULL)
)
"""
_SHARED_VERIFICATION = (
    _OWNER_DECISION_SQL
    + """
LEFT JOIN approved audio ON audio.user_track_ref_id=selected_tracks.user_track_ref_id
    AND coalesce(audio.recording_id=selected_tracks.recording_id,false)
"""
)

# The owner evidence must see the whole online library, even for an offline
# pack. Resolve the artist, release and preference only once per recording.
# Both consumers share rotation_inputs in this statement. Apply the device
# filter before computing the page lanes, never to the independent evidence.
_SHARED_PAGE = _snapshot_page_sql(
    LIKED_ROUNDS + _V7_ORDER,
    favorites=True,
    balanced=True,
    seeded=True,
    catalog=(
        "WITH rotation_inputs AS (SELECT * FROM owner_inputs d WHERE " + _OFFLINE_ELIGIBILITY + ")"
    ),
)
_PAGE_AND_SIGNALS_SQL = (
    _snapshot_catalog_sql(explicit_only=True, shared=True)
    + _ONLINE_POOL_PREFIX
    + ")"
    + SHARED_ROTATION_INPUTS
    + _SHARED_AUDIO
    + """, owner_inputs AS (SELECT * FROM rotation_inputs),
    page_tracks AS (WITH selected_tracks AS ("""
    + _SHARED_PAGE
    + _SHARED_VERIFICATION
    + """), signals AS (WITH """
    + _SIGNAL_INPUTS
    + _SHARED_VERIFICATION
    + _VERIFIED_SIGNALS
    + """)
    SELECT p.*, s.recording_id AS signal_id, s.artist_credit_id AS signal_credit,
           s.rotation_release AS signal_release, s.liked AS signal_liked, s.played AS signal_played
    FROM page_tracks p FULL JOIN signals s ON s.recording_id=p.recording_id
    ORDER BY p.recording_id
    """
)


def _balanced_snapshot_sql(pool: str, *, seeded: bool, recover: bool) -> str:
    page = _snapshot_page_sql(
        pool if recover else pool + _V7_ORDER, favorites=True, balanced=True, seeded=seeded
    )
    verified = "WITH selected_tracks AS (" + page + _SNAPSHOT_VERIFIED_AUDIO_SQL
    if not recover:
        return verified
    return (
        "WITH verified AS ("
        + verified
        + """
)
SELECT * FROM verified
WHERE (identity_status='ACTIVE' AND (NOT :offline_pack OR availability='LOCAL'))
   OR (owner_identity_decision_id IS NOT NULL AND verified_audio_variant_id IS NOT NULL)
"""
        + _V7_ORDER
    )


_SNAPSHOT_SQL_V7 = _balanced_snapshot_sql(_V7_POOL, seeded=False, recover=False)
_SNAPSHOT_SQL_V7_RECOVERY = _balanced_snapshot_sql(_V7_POOL, seeded=False, recover=True)
_SNAPSHOT_SQL_V8 = _balanced_snapshot_sql(_V8_POOL, seeded=True, recover=False)
_SNAPSHOT_SQL_V8_RECOVERY = _balanced_snapshot_sql(_V8_POOL, seeded=True, recover=True)
_SNAPSHOT_SQL_V10 = _balanced_snapshot_sql(_V10_POOL, seeded=True, recover=False)
_SNAPSHOT_SQL_V10_RECOVERY = _balanced_snapshot_sql(_V10_POOL, seeded=True, recover=True)
_UNFAMILIAR_QUERIES = (
    _balanced_snapshot_sql(_UNFAMILIAR_POOL, seeded=True, recover=False),
    _balanced_snapshot_sql(_UNFAMILIAR_POOL, seeded=True, recover=True),
)
_BALANCED_QUERIES = {
    "7": (_SNAPSHOT_SQL_V7, _SNAPSHOT_SQL_V7_RECOVERY),
    "8": (_SNAPSHOT_SQL_V8, _SNAPSHOT_SQL_V8_RECOVERY),
    "9": (_SNAPSHOT_SQL_V8, _SNAPSHOT_SQL_V8_RECOVERY),
    "10": (_SNAPSHOT_SQL_V10, _SNAPSHOT_SQL_V10_RECOVERY),
    "11": (_SNAPSHOT_SQL_V10, _SNAPSHOT_SQL_V10_RECOVERY),
}
_SNAPSHOT_SQL_V4 = (
    "WITH selected_tracks AS (" + _SNAPSHOT_SQL_WITH_FAVORITES + _SNAPSHOT_VERIFIED_AUDIO_SQL
)

# Keep at most one page of recent artist representatives inside the existing cap.
# A large import can otherwise evict every other artist before the reranker runs.
# This only orders the owner's deduplicated candidates. The verified-audio join and
# mandatory per-surface filters still run for every selected recording.
# An exclusive duo can occupy at most two first-artist buckets, one per billing
# order. Inspect at most two pages of heads before reserving one page of audio.
_ARTIST_RESERVE_SQL = (
    """,
credit_heads AS (
    SELECT DISTINCT ON (artist_credit_id) artist_credit_id, recording_id, added_at_ms
    FROM deduped
    WHERE authorized AND NOT excluded AND preference <> 'DISLIKED'
      AND recording_id <> ALL(CAST(:queued AS uuid[]))
      AND (NOT :offline_pack OR availability = 'LOCAL'
           OR (availability = 'VAULT' AND user_track_ref_id IS NOT NULL))
      AND (identity_status = 'ACTIVE'
           OR (identity_status = 'PROVISIONAL' AND user_track_ref_id IS NOT NULL))
      AND availability IN ('LOCAL', 'VAULT', 'EXTERNAL')
    ORDER BY artist_credit_id, added_at_ms DESC, recording_id
), representatives AS (
    SELECT head.recording_id, head.added_at_ms, c.artist_credit_id, m.members,
           CASE WHEN m.members IS NOT NULL THEN 'artist:' || m.members[1]
                WHEN m.artist_credit_id IS NOT NULL THEN 'credit:' || head.artist_credit_id::text
                WHEN trim(c.normalized_name) <> ''
                     AND lower(trim(c.normalized_name))
                         NOT IN ('unknown', 'unknown artist', '<unknown>')
                THEN 'name:' || lower(trim(c.normalized_name))
                ELSE 'credit:' || head.artist_credit_id::text END AS artist_bucket
    FROM credit_heads head
    JOIN catalog.artist_credit c ON c.artist_credit_id = head.artist_credit_id
                               AND c.deleted_at IS NULL
    LEFT JOIN LATERAL (
"""
    + CREDIT_MEMBERS_SQL
    + """
        WHERE n.artist_credit_id = c.artist_credit_id GROUP BY n.artist_credit_id
    ) m ON true
), recent_heads AS (
    SELECT * FROM (
        SELECT DISTINCT ON (artist_bucket) *
        FROM representatives
        ORDER BY artist_bucket, added_at_ms DESC, recording_id
    ) heads
    ORDER BY added_at_ms DESC, recording_id
    LIMIT (2 * :artist_reserve)
), resolved_heads AS MATERIALIZED (
    WITH wanted AS (
        SELECT artist_credit_id, members FROM recent_heads WHERE members IS NOT NULL
    ),
"""
    + CREDIT_ACTS_SQL
    + """
), artist_reserve AS (
    SELECT recording_id FROM (
        SELECT DISTINCT ON (coalesce(r.acts[1], h.artist_bucket)) h.recording_id, h.added_at_ms
        FROM recent_heads h LEFT JOIN resolved_heads r USING (artist_credit_id)
        ORDER BY coalesce(r.acts[1], h.artist_bucket), h.added_at_ms DESC, h.recording_id
    ) acts
    ORDER BY added_at_ms DESC, recording_id
    LIMIT :artist_reserve
)
"""
)

# Verify the union of the ordinary page and at most one reserve page. An
# unplayable representative must not displace a playable ordinary candidate.
# History, including queued items, can still take an ordinary slot. The
# pipeline independently applies all mandatory filters before returning items.
_V6_VERIFIED_SELECTION_SQL = (
    _SNAPSHOT_VERIFIED_AUDIO_SQL
    + """
), prioritized AS (
    SELECT verified.*,
           user_track_ref_id IS NOT NULL AND owner_identity_decision_id IS NOT NULL
               AND verified_audio_variant_id IS NOT NULL AS owned_audio
    FROM verified
)
SELECT * FROM (
    SELECT * FROM prioritized
    ORDER BY favorites_play_age_ms NULLS LAST,
             (reserved AND (identity_status = 'ACTIVE' OR owned_audio)
                  AND (NOT :offline_pack OR availability = 'LOCAL' OR owned_audio)) DESC,
             added_at_ms DESC, recording_id
    LIMIT :limit
) retained
ORDER BY recording_id
"""
)

_SNAPSHOT_SQL_V6 = (
    "WITH verified AS (WITH selected_tracks AS ("
    + _snapshot_page_sql(
        _ARTIST_RESERVE_SQL
        + """
SELECT deduped.*, NULL::bigint AS favorites_play_age_ms,
       reserve.recording_id IS NOT NULL AS reserved
FROM deduped
LEFT JOIN artist_reserve reserve USING (recording_id)
ORDER BY reserve.recording_id IS NULL, deduped.added_at_ms DESC, deduped.recording_id
LIMIT (:limit + :artist_reserve)
""",
        favorites=True,
        reserve=True,
    )
    + _V6_VERIFIED_SELECTION_SQL
)
_SNAPSHOT_SQL_V6_WITH_FAVORITES = (
    "WITH verified AS (WITH selected_tracks AS ("
    + _snapshot_page_sql(
        _ARTIST_RESERVE_SQL
        + _FAVORITE_RECENCY_SQL
        + """
SELECT deduped.*, recency.favorites_play_age_ms, reserve.recording_id IS NOT NULL AS reserved
FROM deduped
LEFT JOIN artist_reserve reserve USING (recording_id)
LEFT JOIN favorite_recency recency ON recency.recording_id = deduped.recording_id
                                 AND NOT deduped.excluded AND deduped.preference <> 'DISLIKED'
ORDER BY recency.favorites_play_age_ms NULLS LAST, reserve.recording_id IS NULL,
         deduped.added_at_ms DESC, deduped.recording_id
LIMIT (:limit + :artist_reserve)
""",
        favorites=True,
        reserve=True,
    )
    + _V6_VERIFIED_SELECTION_SQL
)

_PURGE_EXPIRED_TEMPORAL_SNAPSHOTS_SQL = """
WITH expired AS (
    SELECT recommendation_temporal_snapshot_id
    FROM ml.recommendation_temporal_snapshot
    WHERE user_id = :user_id AND retained_until <= now()
    ORDER BY retained_until, recommendation_temporal_snapshot_id
    LIMIT :limit
    FOR UPDATE SKIP LOCKED
)
DELETE FROM ml.recommendation_temporal_snapshot snapshot
USING expired
WHERE snapshot.recommendation_temporal_snapshot_id =
      expired.recommendation_temporal_snapshot_id
"""

_PURGE_EXPIRED_SNAPSHOTS_SQL = """
WITH expired AS (
    SELECT recommendation_input_snapshot_id
    FROM ml.recommendation_input_snapshot
    WHERE user_id = :user_id AND retained_until <= now()
    ORDER BY retained_until, recommendation_input_snapshot_id
    LIMIT :limit
    FOR UPDATE SKIP LOCKED
)
DELETE FROM ml.recommendation_input_snapshot snapshot
USING expired
WHERE snapshot.recommendation_input_snapshot_id = expired.recommendation_input_snapshot_id
"""


__all__ = ("SqlAlchemyOfflinePackRepository", "SqlAlchemyRecommendationRuntime")
