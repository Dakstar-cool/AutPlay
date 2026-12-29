"""Owner-scoped descriptive metadata commands, revision history and job fencing."""

from __future__ import annotations

import hashlib
from dataclasses import asdict
from datetime import UTC, datetime
from typing import Any
from uuid import UUID

import rfc8785
from sqlalchemy import String, case, cast, exists, func, select, true, update
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.acquisition_authority import require_acquisition_session
from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.metadata_authority import lock_metadata_job
from autplay.adapters.postgresql.metadata_cancellation import (
    cancel_removed_metadata,
    live_metadata_ref,
    removed_metadata_targets,
)
from autplay.adapters.postgresql.metadata_execution import (
    MetadataStatus,
    require_metadata_execution,
)
from autplay.adapters.postgresql.models import (
    InternetAcquisitionRow,
    JobRow,
    LibraryEntryRow,
    ProviderStagingRow,
    RecordingCanonicalVariantRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.account import UserAccountRow
from autplay.adapters.postgresql.models.metadata_execution import MetadataExecutionRow
from autplay.adapters.postgresql.models.resource_admission import ResourceIoExecutionRow
from autplay.adapters.postgresql.models.track_metadata import (
    MetadataArtworkRow,
    TrackMetadataRevisionRow,
    TrackMetadataRow,
)
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application.catalog_artwork import attach_images
from autplay.application.internet_acquisition import InternetAcquisitionTarget
from autplay.application.job_worker import JobExecutionContext, JobLeaseLost
from autplay.application.metadata_projection import (
    coherent_album_group,
    metadata_view,
    moods_locked,
)
from autplay.application.metadata_publication import publish_metadata_revision
from autplay.application.music_library import MusicError, MusicLibraryService
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.application.vault_uploads import VaultNotFoundError
from autplay.domain.auth import Principal
from autplay.domain.catalog_artwork import ArtMatch
from autplay.domain.catalogue_context import CatalogueLookupContext
from autplay.domain.jobs import JobKey, RetryableJobError
from autplay.domain.original_artwork import original_artwork_source
from autplay.domain.resource_admission import AcquisitionClaim, ResourceAdmissionError
from autplay.domain.track_metadata import (
    AUDIO_MOOD_VERSION,
    MUZMO_PLACEHOLDER_ARTWORK_SHA256,
    FieldEvidence,
    MetadataCandidate,
    MetadataDocument,
    MetadataFields,
    sanitize_source_metadata,
    source_metadata_document,
    validate_fields,
)
from autplay.ports.jobs import EnqueueJob
from autplay.ports.track_metadata import PlaybackWindow, TrackLoudness

METADATA_JOB = JobKey("music.metadata.enrich", 1)
METADATA_DISCOVERY_BATCH = 10
# Independent of AUDIO_MOOD_VERSION. Updating mood analysis must not trigger a library sweep.
METADATA_ENRICHMENT_VERSION = 3


def acquisition_sha256(document: dict[str, Any]) -> str:
    """A worker result belongs to the acquisition evidence it actually observed."""
    return hashlib.sha256(rfc8785.dumps(document.get("acquisition_evidence", {}))).hexdigest()


def _finish_acquisition_refresh(row: TrackMetadataRow) -> None:
    # An older job may finish after a new publication, even with identical native tags.
    if row.document.get("mood_analysis_generation") == row.generation + 1:
        return
    row.document = {
        **row.document,
        "processed_acquisition_sha256": acquisition_sha256(row.document),
        "acquisition_refresh_pending": False,
    }


def _group_locked(group: dict[str, object] | None) -> bool:
    proof = group.get("evidence") if group is not None else None
    return isinstance(proof, dict) and proof.get("locked") is True


def document_from(row: TrackMetadataRow) -> MetadataDocument:
    return MetadataDocument(
        validate_fields(row.document.get("fields", {})),
        {key: FieldEvidence(**value) for key, value in row.document.get("provenance", {}).items()},
    )


class TrackMetadataService:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        *,
        execution: MetadataStatus | None = None,
    ) -> None:
        self.sessions, self.execution = sessions, execution

    @staticmethod
    def catalogue_context(
        session: Session,
        ref: UserTrackRefRow,
        row: TrackMetadataRow,
        *,
        audio_variant_id: UUID | None,
    ) -> CatalogueLookupContext | None:
        """Read lookup bounds only through the actual published original acquisition."""
        identity = row.document.get("published_acquisition_id")
        if not identity or audio_variant_id is None:
            return None
        try:
            acquisition_id = UUID(str(identity))
        except ValueError:
            return None
        source = session.get(InternetAcquisitionRow, acquisition_id)
        if (
            source is None
            or source.user_id != ref.user_id
            or source.user_track_ref_id != ref.user_track_ref_id
            or source.state != "READY"
            or source.audio_variant_id != audio_variant_id
        ):
            return None
        try:
            return PostgresCatalogueContextRepository(session).for_acquisition(
                ref.user_id, acquisition_id
            )
        except MusicError:
            # A corrupt optional catalogue receipt cannot fabricate source facts.
            return None

    @staticmethod
    def _set_acquisition_evidence(row: TrackMetadataRow, normalized: dict[str, object]) -> bool:
        changed = (
            "acquisition_evidence" not in row.document
            or row.document.get("acquisition_evidence") != normalized
        )
        if not changed:
            return False
        previous_group = coherent_album_group(row.document)
        selected_group = previous_group if _group_locked(previous_group) else None
        fields, provenance = row.document.get("fields", {}), row.document.get("provenance", {})
        stale_native = {
            key
            for key, proof in provenance.items()
            if proof.get("source") == "SOURCE_NATIVE"
            and not proof.get("locked")
            and key not in {"genres", "moods"}
        }
        row.document = {
            **row.document,
            "fields": {key: value for key, value in fields.items() if key not in stale_native},
            "provenance": {
                key: value for key, value in provenance.items() if key not in stale_native
            },
            "acquisition_evidence": normalized,
            "acquisition_refresh_pending": True,
            "album_group_v1": selected_group,
        }
        native = normalized.get("fields")
        if isinstance(native, dict):
            names = validate_fields(
                {key: native[key] for key in ("title", "artist", "composer") if key in native}
            )
            if names:
                proof = FieldEvidence(
                    "SOURCE_NATIVE",
                    f"{normalized['provider']}:{normalized['source_id']}",
                    datetime.now(UTC).isoformat(),
                )
                doc = document_from(row).merge(names, proof, fill_only=True)
                row.document = {
                    **row.document,
                    "fields": doc.fields,
                    "provenance": {key: asdict(value) for key, value in doc.provenance.items()},
                }
        art = row.document.get("artwork_source") or {}
        stale_edition_art = selected_group is None and art.get("source") == "MUSICBRAINZ"
        if (stale_edition_art or original_artwork_source(art)) and not art.get("locked"):
            row.artwork_sha256 = None
            row.document = {**row.document, "artwork_source": None}
        return True

    @staticmethod
    def stage_acquisition_in_transaction(
        session: Session,
        *,
        claim: AcquisitionClaim,
        target: InternetAcquisitionTarget,
        execution_id: UUID,
        evidence: dict[str, object],
    ) -> None:
        """Retain exited producer evidence atomically with its internal ingest handoff."""
        _acquire_sync_owner_publish_lock(session, target.user_id)
        job = session.get(JobRow, claim.fence.job_id, with_for_update=True, populate_existing=True)
        source = session.get(InternetAcquisitionRow, target.acquisition_id, with_for_update=True)
        account = session.get(UserAccountRow, target.user_id, populate_existing=True)
        now = session.scalar(select(func.clock_timestamp()))
        if (
            not isinstance(now, datetime)
            or claim.resource_type != "INTERNET_ACQUISITION"
            or claim.acquisition_id != target.acquisition_id
            or job is None
            or source is None
            or account is None
            or account.status != "ACTIVE"
            or account.deleted_at is not None
            or source.authority_generation != account.authority_generation
            or job.user_id != target.user_id
            or job.job_type != "music.internet.acquire"
            or job.schema_version != 1
            or job.state != "RUNNING"
            or job.lease_owner != claim.fence.worker_id
            or job.attempt_count != claim.fence.attempt_no
            or job.lease_deadline is None
            or job.lease_deadline <= now
            or job.cancel_requested_at is not None
            or not isinstance(job.payload, dict)
            or job.payload.get("acquisition_id") != str(target.acquisition_id)
            or source.job_id != job.job_id
            or source.user_id != target.user_id
            or source.user_track_ref_id != target.ref_id
            or source.candidate_id != target.candidate_id
            or source.state != "DOWNLOADING"
        ):
            raise JobLeaseLost
        require_acquisition_session(
            session,
            user_id=target.user_id,
            device_id=source.device_id,
            family_id=source.source_session_family_id,
            mode=source.source_session_mode,
            now=now,
        )
        ref = MusicLibraryService._owned_ref(session, target.user_id, target.ref_id)
        if ref.recording_id != target.recording_id or ref.resolution_status != "RESOLVED":
            raise JobLeaseLost
        staging = session.get(ProviderStagingRow, execution_id, with_for_update=True)
        execution = session.get(ResourceIoExecutionRow, execution_id)
        if (
            staging is None
            or staging.state != "EXITED"
            or staging.exit_code != 0
            or staging.closed_at is None
            or staging.closure_kind not in {"PROCESS_EXIT", "SUPERVISOR_EXIT"}
            or (
                staging.user_id,
                staging.resource_type,
                staging.acquisition_id,
                staging.job_id,
                staging.job_worker_id,
                staging.job_attempt,
            )
            != (
                target.user_id,
                claim.resource_type,
                target.acquisition_id,
                claim.fence.job_id,
                claim.fence.worker_id,
                claim.fence.attempt_no,
            )
            or (
                execution is not None
                and (
                    execution.closed_at is None
                    or execution.state != "CLOSED"
                    or execution.kind != "PROVIDER"
                    or execution.actual_target_id != target.acquisition_id
                    or execution.owner_run_id != staging.owner_run_id
                )
            )
            or session.scalar(
                select(
                    exists().where(
                        ResourceIoExecutionRow.kind == "PROVIDER",
                        ResourceIoExecutionRow.actual_target_id == target.acquisition_id,
                        ResourceIoExecutionRow.closed_at.is_(None),
                    )
                )
            )
        ):
            raise JobLeaseLost
        try:
            normalized = (
                source_metadata_document(sanitize_source_metadata(evidence)) if evidence else {}
            )
        except ValueError:
            normalized = {}
        row = session.get(TrackMetadataRow, target.ref_id, with_for_update=True)
        if row is None:
            row = TrackMetadataRow(
                user_track_ref_id=target.ref_id,
                revision=1,
                generation=1,
                document={},
                candidates=[],
                state="QUEUED",
                updated_at=now,
            )
            session.add(row)
        if row.document.get("pending_acquisition_execution_id") == str(execution_id):
            if row.document.get("pending_acquisition_evidence") != normalized:
                raise MusicError("metadata_operation_conflict", "The operation conflicts.", 409)
            return
        row.document = {
            **row.document,
            "pending_acquisition_evidence": normalized,
            "pending_acquisition_execution_id": str(execution_id),
            "pending_acquisition_id": str(target.acquisition_id),
            "source_artist_explicit": False,
        }
        row.updated_at = now

    @staticmethod
    def _activate_staged_acquisition(
        session: Session, ref: UserTrackRefRow, row: TrackMetadataRow
    ) -> None:
        source_id = row.document.get("pending_acquisition_id")
        if not source_id:
            return
        source = session.scalar(
            select(InternetAcquisitionRow).where(
                cast(InternetAcquisitionRow.acquisition_id, String) == source_id,
                InternetAcquisitionRow.user_id == ref.user_id,
                InternetAcquisitionRow.user_track_ref_id == ref.user_track_ref_id,
                InternetAcquisitionRow.state == "READY",
                InternetAcquisitionRow.audio_variant_id.is_not(None),
            )
        )
        if source is None:
            return
        try:
            variant = PostgresVaultRuntime(session).resolve_owner_playback_variant(
                ref.user_id, ref.user_track_ref_id
            )
        except VaultNotFoundError:
            return
        if variant != source.audio_variant_id:
            return
        native = row.document.get("pending_acquisition_evidence", {})
        TrackMetadataService._set_acquisition_evidence(row, native)
        if not (native.get("fields") or {}).get("artist"):
            artist_proof = (row.document.get("provenance") or {}).get("artist") or {}
            if artist_proof.get("source") == "MUSICBRAINZ" and not artist_proof.get("locked"):
                row.document = {
                    **row.document,
                    "fields": {
                        key: value
                        for key, value in row.document.get("fields", {}).items()
                        if key != "artist"
                    },
                    "provenance": {
                        key: value
                        for key, value in row.document.get("provenance", {}).items()
                        if key != "artist"
                    },
                }
        row.document = {
            **{
                key: value
                for key, value in row.document.items()
                if key
                not in {
                    "pending_acquisition_evidence",
                    "pending_acquisition_execution_id",
                    "pending_acquisition_id",
                }
            },
            "acquisition_evidence": native,
            "published_acquisition_id": str(source.acquisition_id),
            "source_artist_explicit": bool((native.get("fields") or {}).get("artist")),
            "acquisition_refresh_pending": True,
        }

    @staticmethod
    def publish_staged_names(session: Session, ref_id: UUID) -> None:
        """The ingest transaction holds the owner lock and has made the verified source ready."""
        row = session.get(TrackMetadataRow, ref_id, with_for_update=True)
        if row is None or not row.document.get("pending_acquisition_id"):
            return
        ref = session.get(UserTrackRefRow, ref_id)
        if ref is None:
            return
        TrackMetadataService._activate_staged_acquisition(session, ref, row)
        if not row.document.get("pending_acquisition_id"):
            # Only the next job for this verified publication may request audio analysis.
            row.document = {**row.document, "mood_analysis_generation": row.generation + 1}
            publish_metadata_revision(session, ref, row)

    def accept_acquisition(
        self,
        principal: Principal,
        ref_id: UUID,
        *,
        operation_id: UUID,
        evidence: dict[str, object],
    ) -> dict[str, Any]:
        """Accept bounded evidence after publication, without provider or filesystem I/O."""
        try:
            normalized = (
                source_metadata_document(sanitize_source_metadata(evidence)) if evidence else {}
            )
        except ValueError:
            # Optional native evidence cannot turn published audio into a failure.
            normalized = {}
        request: dict[str, Any] = {"action": "ACCEPT_ACQUISITION", "evidence": normalized}
        digest = hashlib.sha256(rfc8785.dumps(request)).digest()
        with self.sessions.begin() as session:
            _acquire_sync_owner_publish_lock(session, principal.user_id)
            ref = MusicLibraryService._owned_ref(session, principal.user_id, ref_id)
            account = session.get(UserAccountRow, principal.user_id)
            entry = session.scalar(
                select(LibraryEntryRow).where(
                    LibraryEntryRow.user_track_ref_id == ref_id,
                    LibraryEntryRow.user_id == principal.user_id,
                    LibraryEntryRow.removed_at.is_(None),
                    LibraryEntryRow.availability_status == "VAULT",
                )
            )
            if account is None or account.status != "ACTIVE" or account.deleted_at is not None:
                raise MusicError("music_track_not_found", "The track is unavailable.", 404)
            if entry is None:
                raise MusicError("metadata_audio_unpublished", "Published audio is required.", 409)
            try:
                PostgresVaultRuntime(session).resolve_owner_playback_variant(
                    principal.user_id, ref_id
                )
            except VaultNotFoundError as error:
                raise MusicError(
                    "metadata_audio_unpublished", "Published audio is required.", 409
                ) from error
            receipt = session.scalar(
                select(TrackMetadataRevisionRow).where(
                    TrackMetadataRevisionRow.user_track_ref_id == ref_id,
                    TrackMetadataRevisionRow.operation_id == operation_id,
                )
            )
            if receipt is not None:
                if receipt.request_sha256 != digest:
                    raise MusicError("metadata_operation_conflict", "The operation conflicts.", 409)
                return receipt.snapshot
            row = session.get(TrackMetadataRow, ref_id, with_for_update=True)
            new = row is None
            if row is None:
                row = TrackMetadataRow(
                    user_track_ref_id=ref_id,
                    revision=0,
                    generation=0,
                    document={},
                    candidates=[],
                    state="QUEUED",
                    updated_at=datetime.now(UTC),
                )
                session.add(row)
            changed = self._set_acquisition_evidence(row, normalized)
            if new or changed:
                row.document = {**row.document, "mood_analysis_generation": row.generation + 1}
                job = session.get(JobRow, row.job_id) if row.job_id else None
                if job is None or job.state in {"COMPLETED", "FAILED", "CANCELLED"}:
                    self._enqueue(session, ref, row, row.document.get("selection"))
            self._publish(session, ref, row, operation_id=operation_id, digest=digest)
            return metadata_view(row)

    def get(self, principal: Principal, ref_id: UUID) -> dict[str, Any]:
        with self.sessions.begin() as session:
            MusicLibraryService._owned_ref(session, principal.user_id, ref_id)
            row = session.get(TrackMetadataRow, ref_id)
            return (
                metadata_view(row)
                if row
                else {
                    "revision": 0,
                    "state": "MISSING",
                    "fields": {},
                    "provenance": {},
                    "candidates": [],
                }
            )

    def command(
        self,
        principal: Principal,
        ref_id: UUID,
        *,
        operation_id: UUID,
        expected_revision: int,
        action: str,
        fields: dict[str, Any] | None = None,
        candidate_id: str | None = None,
    ) -> dict[str, Any]:
        if action not in {"REFRESH", "EDIT", "SELECT"}:
            raise MusicError("metadata_action_invalid", "Unknown metadata action.", 422)
        try:
            validated = validate_fields(fields or {}, manual=True)
        except ValueError as error:
            raise MusicError(str(error), "Check the metadata fields.", 422) from error
        digest = hashlib.sha256(
            rfc8785.dumps(
                {
                    "action": action,
                    "fields": validated,
                    "candidate_id": candidate_id,
                    "expected_revision": expected_revision,
                }
            )
        ).digest()
        with self.sessions.begin() as session:
            _acquire_sync_owner_publish_lock(session, principal.user_id)
            ref = MusicLibraryService._owned_ref(session, principal.user_id, ref_id)
            receipt = session.scalar(
                select(TrackMetadataRevisionRow).where(
                    TrackMetadataRevisionRow.user_track_ref_id == ref_id,
                    TrackMetadataRevisionRow.operation_id == operation_id,
                )
            )
            if receipt:
                if receipt.request_sha256 != digest:
                    raise MusicError("metadata_operation_conflict", "The operation conflicts.", 409)
                return receipt.snapshot
            row = session.get(TrackMetadataRow, ref_id)
            if (row.revision if row else 0) != expected_revision:
                raise MusicError(
                    "metadata_revision_conflict", "Metadata changed; reload before editing.", 409
                )
            if row is None:
                row = TrackMetadataRow(
                    user_track_ref_id=ref_id,
                    revision=0,
                    generation=0,
                    document={},
                    candidates=[],
                    state="QUEUED",
                    updated_at=datetime.now(UTC),
                )
                session.add(row)
            if action == "EDIT":
                prior_fields = row.document.get("fields", {})
                doc = document_from(row).merge(
                    validated,
                    FieldEvidence("USER", f"edit:{operation_id}", datetime.now(UTC).isoformat()),
                )
                row.document = {
                    **row.document,
                    "fields": doc.fields,
                    "provenance": {key: asdict(value) for key, value in doc.provenance.items()},
                }
                original = {
                    "title": ref.raw_title,
                    "artist": ref.raw_artist,
                    "album": ref.raw_album,
                }
                changed = {
                    key
                    for key in original
                    if key in validated and prior_fields.get(key, original[key]) != validated[key]
                }
                if (
                    changed
                    and (row.document.get("artwork_source") or {}).get("source") == "PUBLIC_CATALOG"
                ):
                    row.artwork_sha256 = None
                    row.document = {**row.document, "artwork_source": None}
                if "artist" in changed:
                    row.document = {
                        k: v for k, v in row.document.items() if k != "catalog_artist_image_v1"
                    }
                row.generation = max(1, row.generation)
                if row.job_id is None:
                    row.state = "READY"
            else:
                selection = next(
                    (item for item in row.candidates if item.get("candidate_id") == candidate_id),
                    None,
                )
                if action == "SELECT" and selection is None:
                    raise MusicError(
                        "metadata_candidate_missing", "Choose a current metadata result.", 409
                    )
                self._enqueue(
                    session,
                    ref,
                    row,
                    selection if action == "SELECT" else row.document.get("selection"),
                    interactive=True,
                )
                row.document = {**row.document, "mood_analysis_generation": row.generation}
            self._publish(session, ref, row, operation_id=operation_id, digest=digest)
            return metadata_view(row)

    @staticmethod
    def catalog_backfill_page(
        session: Session, owner_id: UUID, *, after: UUID | None, limit: int, apply: bool = False
    ) -> dict[str, object]:
        """Report or enqueue one stable page of previously confirmed, unprojected editions."""
        from autplay.adapters.postgresql.confirmed_edition import current_snapshot

        if not 1 <= limit <= 200:
            raise ValueError("limit must be between 1 and 200")
        if apply:
            _acquire_sync_owner_publish_lock(session, owner_id)
        query = (
            select(UserTrackRefRow, TrackMetadataRow)
            .join(
                TrackMetadataRow,
                TrackMetadataRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
            )
            .where(UserTrackRefRow.user_id == owner_id, live_metadata_ref())
            .order_by(UserTrackRefRow.user_track_ref_id)
            .limit(limit + 1)
        )
        if after is not None:
            query = query.where(UserTrackRefRow.user_track_ref_id > after)
        rows = session.execute(query.with_for_update() if apply else query).all()
        counts = {"already_processed": 0, "awaiting_review": 0, "eligible": 0, "queued": 0}
        for ref, metadata in rows[:limit]:
            if current_snapshot(metadata) or metadata.document.get("catalog_backfill_version") == 1:
                counts["already_processed"] += 1
                continue
            group = coherent_album_group(metadata.document)
            if (
                not group
                or group["provider"] != "MUSICBRAINZ"
                or metadata.state != "READY"
                or not (metadata.document.get("fields") or {}).get("mb_recording_id")
            ):
                counts["awaiting_review"] += 1
                continue
            counts["eligible"] += 1
            if apply:
                metadata.document = {**metadata.document, "catalog_backfill_version": 1}
                TrackMetadataService._enqueue(
                    session, ref, metadata, metadata.document.get("selection")
                )
                TrackMetadataService._publish(session, ref, metadata)
                counts["queued"] += 1
        return {
            **counts,
            "scanned": min(len(rows), limit),
            "next_cursor": str(rows[limit - 1][0].user_track_ref_id) if len(rows) > limit else None,
        }

    def enqueue_missing(
        self, owner_id: UUID | None = None, *, limit: int = METADATA_DISCOVERY_BATCH
    ) -> int:
        # Repeated bounded sweep also observes imports from older acquisition workers.
        self.reconcile_finished(owner_id)
        document = TrackMetadataRow.document
        variant = RecordingCanonicalVariantRow.audio_variant_id
        staged = exists().where(
            cast(InternetAcquisitionRow.acquisition_id, String)
            == document["pending_acquisition_id"].astext,
            InternetAcquisitionRow.user_id == UserTrackRefRow.user_id,
            InternetAcquisitionRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
            InternetAcquisitionRow.state == "READY",
            InternetAcquisitionRow.audio_variant_id == variant,
        )
        new_version = (
            document["enrichment_version"]
            .as_integer()
            .is_distinct_from(METADATA_ENRICHMENT_VERSION)
        )
        pending = document["acquisition_refresh_pending"].as_boolean().is_(True)
        # No worker output does not imply a new input. A missing key marks a legacy job,
        # whereas JSON null records a track that was still local when the job was queued.
        requested = JobRow.payload["requested_audio_variant_id"]
        changed_audio = case(
            (
                requested.is_(None),
                RecordingCanonicalVariantRow.selected_at
                > func.coalesce(JobRow.completed_at, JobRow.updated_at),
            ),
            else_=requested.astext.is_distinct_from(cast(variant, String)),
        )
        # A later publication can have identical native tags.
        published_again = pending & (
            document["mood_analysis_generation"].as_integer() == TrackMetadataRow.generation + 1
        )
        unfinished = pending | document["audio_variant_id"].astext.is_distinct_from(
            cast(variant, String)
        )
        can_retry = JobRow.error_code.is_distinct_from("job.retry_exhausted") | changed_audio
        refresh = (
            variant.is_not(None)
            & (LibraryEntryRow.availability_status == "VAULT")
            & (JobRow.job_id.is_(None) | JobRow.state.in_(("COMPLETED", "FAILED", "CANCELLED")))
            & (staged | new_version | published_again | (unfinished & can_retry))
        )
        targets = (
            select(UserTrackRefRow, TrackMetadataRow, staged)
            .join(
                LibraryEntryRow,
                LibraryEntryRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
            )
            .outerjoin(
                TrackMetadataRow,
                TrackMetadataRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
            )
            .outerjoin(
                RecordingCanonicalVariantRow,
                RecordingCanonicalVariantRow.recording_id == UserTrackRefRow.recording_id,
            )
            .outerjoin(JobRow, JobRow.job_id == TrackMetadataRow.job_id)
            .where(
                UserTrackRefRow.deleted_at.is_(None),
                LibraryEntryRow.removed_at.is_(None),
                LibraryEntryRow.user_id == UserTrackRefRow.user_id,
                true() if owner_id is None else UserTrackRefRow.user_id == owner_id,
                TrackMetadataRow.user_track_ref_id.is_(None) | refresh,
            )
        )
        # Apply the same eligibility check before LIMIT and again under the owner lock.
        with self.sessions() as session:
            refs = list(
                session.execute(
                    targets.with_only_columns(
                        UserTrackRefRow.user_track_ref_id, UserTrackRefRow.user_id
                    )
                    .order_by(UserTrackRefRow.created_at.desc())
                    .limit(max(1, min(limit, METADATA_DISCOVERY_BATCH)))
                )
            )
        count = 0
        for ref_id, user_id in refs:
            with self.sessions.begin() as session:
                _acquire_sync_owner_publish_lock(session, user_id)
                target = session.execute(
                    targets.where(
                        UserTrackRefRow.user_track_ref_id == ref_id,
                        UserTrackRefRow.user_id == user_id,
                    )
                ).first()
                if target is None:
                    continue
                ref, row, needs_activation = target
                if row is not None and needs_activation:
                    # READY alone cannot authorize an unavailable or unverified stream.
                    self._activate_staged_acquisition(session, ref, row)
                    if row.document.get("pending_acquisition_id"):
                        continue
                if row is None:
                    row = TrackMetadataRow(
                        user_track_ref_id=ref_id,
                        revision=0,
                        generation=0,
                        document={},
                        candidates=[],
                        state="QUEUED",
                        updated_at=datetime.now(UTC),
                    )
                    session.add(row)
                self._enqueue(session, ref, row, row.document.get("selection"))
                self._publish(session, ref, row)
                count += 1
        return count

    def reconcile_finished(self, owner_id: UUID | None = None) -> None:
        # Check before the batch limit so tombstones cannot starve the next live job.
        # Repeat under the owner lock in case deletion raced with candidate selection.
        live = live_metadata_ref()
        with self.sessions() as session:
            removed = removed_metadata_targets(session, owner_id)
            refs = list(
                session.execute(
                    select(UserTrackRefRow.user_track_ref_id, UserTrackRefRow.user_id)
                    .join(
                        TrackMetadataRow,
                        TrackMetadataRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
                    )
                    .join(JobRow, JobRow.job_id == TrackMetadataRow.job_id)
                    .where(
                        TrackMetadataRow.state.in_(("QUEUED", "RETRY")),
                        JobRow.state.in_(("FAILED", "CANCELLED", "COMPLETED")),
                        live,
                        true() if owner_id is None else UserTrackRefRow.user_id == owner_id,
                    )
                    .limit(100)
                )
            )
        for user_id, ref_id in removed:
            with self.sessions.begin() as session:
                _acquire_sync_owner_publish_lock(session, user_id)
                cancel_removed_metadata(session, user_id, ref_id)
        for ref_id, user_id in refs:
            with self.sessions.begin() as session:
                _acquire_sync_owner_publish_lock(session, user_id)
                ref = session.scalar(
                    select(UserTrackRefRow).where(
                        UserTrackRefRow.user_track_ref_id == ref_id,
                        UserTrackRefRow.user_id == user_id,
                        live,
                    )
                )
                if ref is None:
                    continue
                row = session.get(TrackMetadataRow, ref_id)
                job = session.get(JobRow, row.job_id) if row and row.job_id else None
                if (
                    row is not None
                    and job is not None
                    and row.state in {"QUEUED", "RETRY"}
                    and job.state in {"FAILED", "CANCELLED", "COMPLETED"}
                ):
                    row.state, row.error_code = "FAILED", "metadata_job_ended"
                    if row.document.get("worker_acquisition_sha256") == acquisition_sha256(
                        row.document
                    ):
                        _finish_acquisition_refresh(row)
                    self._publish(session, ref, row)

    @staticmethod
    def _enqueue(
        session: Session,
        ref: UserTrackRefRow,
        row: TrackMetadataRow,
        selection: dict[str, Any] | None,
        *,
        interactive: bool = False,
    ) -> None:
        TrackMetadataService._activate_staged_acquisition(session, ref, row)
        row.generation += 1
        # New rows must satisfy constraints when enqueue performs its database flush.
        row.revision = max(1, row.revision)
        row.state, row.error_code = "QUEUED", None
        document = dict(row.document)
        # A previous job (even one with identical empty tags) cannot acknowledge this job.
        document.pop("worker_acquisition_sha256", None)
        if (
            document.get("acquisition_refresh_pending")
            and document.get("mood_analysis_generation") == row.generation - 1
        ):
            # A replacement for a job lost before the handler started inherits its request.
            document["mood_analysis_generation"] = row.generation
        row.document = {
            **document,
            "selection": selection,
            "enrichment_version": METADATA_ENRICHMENT_VERSION,
        }
        # Keep the requested variant separate from the result published by the worker.
        requested = session.scalar(
            select(RecordingCanonicalVariantRow.audio_variant_id).where(
                RecordingCanonicalVariantRow.recording_id == ref.recording_id,
                exists().where(
                    LibraryEntryRow.user_id == ref.user_id,
                    LibraryEntryRow.user_track_ref_id == ref.user_track_ref_id,
                    LibraryEntryRow.removed_at.is_(None),
                    LibraryEntryRow.availability_status == "VAULT",
                ),
            )
        )
        row.job_id = (
            PostgresJobRepository(session)
            .enqueue(
                EnqueueJob(
                    key=METADATA_JOB,
                    user_id=ref.user_id,
                    payload={
                        "user_track_ref_id": str(ref.user_track_ref_id),
                        "requested_audio_variant_id": str(requested) if requested else None,
                        "generation": row.generation,
                        "authority_generation": session.scalar(
                            select(UserAccountRow.authority_generation).where(
                                UserAccountRow.user_id == ref.user_id,
                                UserAccountRow.status == "ACTIVE",
                                UserAccountRow.deleted_at.is_(None),
                            )
                        ),
                    },
                    priority=0 if interactive else 3,
                    idempotency_scope=f"metadata:{ref.user_track_ref_id}",
                    idempotency_key=str(row.generation),
                )
            )
            .job_id
        )

    def artwork(self, principal: Principal, ref_id: UUID, sha256: str) -> bytes:
        with self.sessions.begin() as session:
            MusicLibraryService._owned_ref(session, principal.user_id, ref_id)
            row = session.get(TrackMetadataRow, ref_id)
            if row is None or sha256 not in {
                row.artwork_sha256,
                (row.document.get("catalog_artist_image_v1") or {}).get("sha256"),
            }:
                raise MusicError("metadata_artwork_missing", "The artwork is unavailable.", 404)
            art = session.get(MetadataArtworkRow, sha256)
            if art is None:
                raise MusicError("metadata_artwork_missing", "The artwork is unavailable.", 404)
            return art.content

    _publish = staticmethod(publish_metadata_revision)

    def locked_job(
        self,
        session: Session,
        ref_id: UUID,
        generation: int,
        context: JobExecutionContext,
    ) -> tuple[UserTrackRefRow, TrackMetadataRow]:
        ref, row, _ = lock_metadata_job(session, ref_id, generation, context.fence)
        if self.execution is not None:
            ticket = self.execution.ticket
            if (ticket.user_track_ref_id, ticket.generation, ticket.fence) != (
                ref_id,
                generation,
                context.fence,
            ):
                raise JobLeaseLost
            require_metadata_execution(session, self.execution)
        elif (
            session.scalar(
                select(MetadataExecutionRow.execution_id)
                .where(
                    MetadataExecutionRow.user_track_ref_id == ref_id,
                    MetadataExecutionRow.closed_at.is_(None),
                )
                .limit(1)
            )
            is not None
        ):
            raise ResourceAdmissionError("metadata_execution_busy")
        return ref, row

    def apply_worker(
        self,
        ref_id: UUID,
        generation: int,
        context: JobExecutionContext,
        *,
        fields: MetadataFields | None = None,
        evidence: FieldEvidence | None = None,
        artwork: bytes | None = None,
        public_images: tuple[ArtMatch, bytes | None, bytes | None] | None = None,
        state: str | None = None,
        candidates: list[dict[str, Any]] | None = None,
        error_code: str | None = None,
        explicit_selection: bool = False,
        audio_variant_id: UUID | None = None,
        loudness: TrackLoudness | None = None,
        playback_window: PlaybackWindow | None = None,
        inferred_moods: tuple[str, ...] | None = None,
        catalogue_moods: tuple[str, str, tuple[str, ...]] | None = None,
        album_group: dict[str, object] | None = None,
        expected_acquisition_sha256: str | None = None,
        clear_album_group: bool = False,
        catalog_candidate: MetadataCandidate | None = None,
        performance: dict[str, object] | None = None,
    ) -> None:
        with self.sessions.begin() as session:
            ref, row = self.locked_job(session, ref_id, generation, context)
            # EDIT can commit during audio analysis or a catalogue lookup without
            # changing the job generation. Drop only the late mood observations.
            if moods_locked(row.document):
                inferred_moods = None
                catalogue_moods = None
            if (
                expected_acquisition_sha256 is not None
                and acquisition_sha256(row.document) != expected_acquisition_sha256
            ):
                raise RetryableJobError("metadata_evidence_changed", {"retry_after_seconds": 1})
            if expected_acquisition_sha256 is not None:
                row.document = {
                    **row.document,
                    "worker_acquisition_sha256": expected_acquisition_sha256,
                }
            if audio_variant_id is not None:
                document = dict(row.document)
                if document.get("audio_variant_id") != str(audio_variant_id):
                    document.pop("loudness_v1", None)
                    document.pop("playback_window_v1", None)
                    document.pop("audio_moods_v1", None)
                    document.pop("audio_mood_version", None)
                    document.pop("audio_mood_generation", None)
                    proof = document.get("provenance", {}).get("moods", {})
                    if proof.get("source") == "EMBEDDED" and not proof.get("locked"):
                        for name in ("fields", "provenance"):
                            document[name] = {
                                k: v for k, v in document[name].items() if k != "moods"
                            }
                if inferred_moods is not None:
                    document["audio_moods_v1"] = list(inferred_moods)
                    document["audio_mood_version"] = AUDIO_MOOD_VERSION
                    document["audio_mood_generation"] = generation
                qa = document.get("qa167_v1")
                if not isinstance(qa, dict) or qa.get("audio_variant_id") != str(audio_variant_id):
                    document.pop("qa167_v1", None)
                document["audio_variant_id"] = str(audio_variant_id)
                if evidence is not None and evidence.source == "EMBEDDED":
                    document.pop("playback_window_v1", None)
                    if playback_window is not None:
                        document["playback_window_v1"] = {
                            "audio_variant_id": str(audio_variant_id),
                            "sha256": evidence.source_id.removeprefix("sha256:"),
                            "start_ms": playback_window.start_ms,
                            "end_ms": playback_window.end_ms,
                            "duration_ms": playback_window.duration_ms,
                        }
                if loudness is not None and evidence is not None:
                    document["loudness_v1"] = {
                        "audio_variant_id": str(audio_variant_id),
                        "sha256": evidence.source_id.removeprefix("sha256:"),
                        "gain_db": loudness.gain_db,
                        "true_peak": loudness.true_peak,
                    }
                row.document = document
            native_changed = False
            if fields is not None and evidence is not None:
                previous = document_from(row)
                if evidence.source == "SOURCE_NATIVE":
                    # A refreshed source snapshot replaces its old observations
                    # and public fills for supplied fields. Embedded/user/locked
                    # values remain authoritative.
                    has_native_album = (
                        (row.document.get("acquisition_evidence") or {})
                        .get("external_ids", {})
                        .get("native_album_id")
                    )
                    native_changed = row.document.get(
                        "native_acquisition_sha256"
                    ) != acquisition_sha256(row.document)
                    recording_changed = any(
                        key in fields and previous.fields.get(key) != fields[key]
                        for key in ("title", "artist")
                    )
                    stale = {
                        key
                        for key, old in previous.provenance.items()
                        if not old.locked
                        and (
                            (
                                old.source == "SOURCE_NATIVE"
                                and (key not in {"genres", "moods"} or key in fields)
                            )
                            or (
                                old.source == "MUSICBRAINZ"
                                and (
                                    key in fields
                                    or (
                                        has_native_album
                                        and native_changed
                                        and key
                                        in {
                                            "album",
                                            "album_artist",
                                            "release_date",
                                            "original_release_date",
                                            "track_number",
                                            "disc_number",
                                            "mb_release_id",
                                            "mb_release_group_id",
                                        }
                                    )
                                    or (recording_changed and key == "mb_recording_id")
                                )
                            )
                        )
                    }
                    previous = MetadataDocument(
                        {key: value for key, value in previous.fields.items() if key not in stale},
                        {
                            key: value
                            for key, value in previous.provenance.items()
                            if key not in stale
                        },
                    )
                if explicit_selection:
                    # A chosen edition replaces all automatic description as one snapshot.
                    # User values, including explicit clears, survive that choice.
                    previous = MetadataDocument(
                        {
                            k: v
                            for k, v in previous.fields.items()
                            if previous.provenance[k].source == "USER"
                        },
                        {k: v for k, v in previous.provenance.items() if v.source == "USER"},
                    )
                if explicit_selection:
                    old = document_from(row)
                    for tag in ("genres", "moods", "composer"):
                        if tag in fields or tag not in old.fields:
                            continue
                        if tag == "composer" and old.provenance[tag].source not in {
                            "USER",
                            "EMBEDDED",
                            "SOURCE_NATIVE",
                        }:
                            continue
                        previous = MetadataDocument(
                            {**previous.fields, tag: old.fields[tag]},
                            {**previous.provenance, tag: old.provenance[tag]},
                        )
                doc = previous.merge(
                    fields,
                    evidence,
                    fill_only=(
                        evidence.source in {"MUSICBRAINZ", "SOURCE_NATIVE"}
                        and not explicit_selection
                    ),
                )
                if original_artwork_source(row.document.get("artwork_source")):
                    prior = row.document.get("fields") or {}
                    defaults = {
                        "title": ref.raw_title,
                        "artist": ref.raw_artist,
                        "mb_recording_id": None,
                    }
                    if any(
                        prior.get(key, default) != doc.fields.get(key, default)
                        for key, default in defaults.items()
                    ):
                        row.artwork_sha256 = None
                        row.document = {**row.document, "artwork_source": None}
                row.document = {
                    **row.document,
                    "fields": doc.fields,
                    "provenance": {key: asdict(value) for key, value in doc.provenance.items()},
                }
                if evidence.source == "SOURCE_NATIVE":
                    row.document = {
                        **row.document,
                        "native_acquisition_sha256": acquisition_sha256(row.document),
                    }
            if catalogue_moods is not None:
                source, identity, labels = catalogue_moods
                observed = {
                    **row.document.get("catalogue_moods_v1", {}),
                    source: {
                        "id": identity,
                        "labels": list(labels),
                        "version": AUDIO_MOOD_VERSION,
                    },
                }
                row.document = {**row.document, "catalogue_moods_v1": observed}
            if performance is not None and performance.get("recording_id") == document_from(
                row
            ).fields.get("mb_recording_id"):
                row.document = {**row.document, "musicbrainz_performance_v1": performance}
            if explicit_selection and not (
                artwork is None
                and evidence is not None
                and (row.document.get("artwork_source") or {}).get("source") == "MUSICBRAINZ"
                and (row.document.get("artwork_source") or {}).get("source_id")
                == evidence.source_id
            ):
                row.artwork_sha256 = None
                row.document = {**row.document, "artwork_source": None}
            current_group = coherent_album_group(row.document)
            preserve_selected_group = not explicit_selection and (
                _group_locked(current_group)
                or (
                    evidence is not None
                    and evidence.source == "SOURCE_NATIVE"
                    and not native_changed
                    and current_group is not None
                    and current_group.get("provider") == "MUSICBRAINZ"
                )
            )
            if album_group is not None and not preserve_selected_group:
                row.document = {**row.document, "album_group_v1": album_group}
            elif not preserve_selected_group and (
                clear_album_group or state in {"REVIEW", "NOT_FOUND"} or explicit_selection
            ):
                row.document = {**row.document, "album_group_v1": None}
            if (
                album_group is not None
                and coherent_album_group(row.document) is None
                and evidence is not None
                and evidence.source == "MUSICBRAINZ"
            ):
                # Do not attach selected-release art to a contradictory embedded album.
                artwork = None
            if (
                artwork is not None
                and evidence is not None
                and evidence.source == "MUSICBRAINZ"
                and fields is not None
            ):
                actual_fields = row.document.get("fields", {})
                if any(
                    actual_fields.get(key) != fields.get(key) for key in ("album", "mb_release_id")
                ):
                    artwork = None
            if (
                catalog_candidate is not None
                and catalog_candidate.recording_members
                and album_group is not None
                and coherent_album_group(row.document) == album_group
                and evidence is not None
                and evidence.source == "MUSICBRAINZ"
            ):
                from autplay.adapters.postgresql.confirmed_edition import store_confirmed_edition

                store_confirmed_edition(session, ref, row, catalog_candidate)
            sha = hashlib.sha256(artwork).hexdigest() if artwork is not None else None
            if (
                artwork is not None
                and evidence is not None
                and sha
                not in (
                    MUZMO_PLACEHOLDER_ARTWORK_SHA256,
                    row.document.get("rejected_artwork_sha256"),
                )
            ):
                session.execute(
                    insert(MetadataArtworkRow)
                    .values(sha256=sha, content=artwork)
                    .on_conflict_do_nothing()
                )
                previous_artwork = row.document.get("artwork_source") or {}
                # A verified repair must survive re-reading the old audio or acquisition art.
                prefer_embedded = not previous_artwork.get("replaces_legacy_cover")
                replace_fallback = previous_artwork.get("source") == "PUBLIC_CATALOG" and (
                    evidence.source == "MUSICBRAINZ"
                    or (prefer_embedded and evidence.source == "SOURCE_NATIVE")
                )
                if row.artwork_sha256 is None or (
                    not previous_artwork.get("locked")
                    and ((prefer_embedded and evidence.source == "EMBEDDED") or replace_fallback)
                ):
                    row.artwork_sha256 = sha
                    art_source = asdict(evidence)
                    if previous_artwork.get("replaces_legacy_cover"):
                        art_source["replaces_legacy_cover"] = previous_artwork[
                            "replaces_legacy_cover"
                        ]
                    row.document = {**row.document, "artwork_source": art_source}
            if public_images:
                match, cover_image, portrait_image = public_images
                if cover_image is not None and hashlib.sha256(cover_image).hexdigest() in (
                    MUZMO_PLACEHOLDER_ARTWORK_SHA256,
                    row.document.get("rejected_artwork_sha256"),
                ):
                    cover_image = None
                attach_images(session, row, match, cover_image, portrait_image)
            if candidates is not None:
                row.candidates = candidates
            if state is not None:
                row.state = state
                if state in {"READY", "REVIEW", "NOT_FOUND", "FAILED"}:
                    _finish_acquisition_refresh(row)
            row.error_code = error_code
            self._publish(session, ref, row)
            if self.execution is not None:
                # Flush all publication first, then run the SQL authority/expiry
                # guard without extending the grant. A late failure rolls it all back.
                session.flush()
                session.execute(
                    update(MetadataExecutionRow)
                    .where(MetadataExecutionRow.execution_id == self.execution.ticket.execution_id)
                    .values(io_deadline_at=MetadataExecutionRow.io_deadline_at)
                )
