"""PostgreSQL repository for P06 owner-scoped Vault runtime operations."""

from __future__ import annotations

from collections.abc import Iterator
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from uuid import NAMESPACE_URL, UUID, uuid5

from sqlalchemy import exists, func, select, text
from sqlalchemy.exc import DBAPIError
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.discovery_runtime import (
    BulkDiscoveryError,
    PostgresBulkDiscoveryRepository,
    refresh_bulk_operations,
)
from autplay.adapters.postgresql.ingest_execution_guard import require_ingest_execution
from autplay.adapters.postgresql.internet_ingest_authority import (
    lock_internet_ingest_scope,
    require_internet_ingest_authority,
)
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models.audit import AuditEventRow
from autplay.adapters.postgresql.models.catalog import RecordingRow
from autplay.adapters.postgresql.models.discovery import (
    AcquisitionAttemptRow,
    DiscoveryCandidateRow,
)
from autplay.adapters.postgresql.models.identity import RecordingRedirectRow
from autplay.adapters.postgresql.models.internet_music import InternetAcquisitionRow
from autplay.adapters.postgresql.models.jobs import JobRow
from autplay.adapters.postgresql.models.library import LibraryEntryRow, UserTrackRefRow
from autplay.adapters.postgresql.models.resource_admission import ResourceAdmissionRow
from autplay.adapters.postgresql.models.sync import SyncEventRow
from autplay.adapters.postgresql.models.vault import (
    AcquisitionRecordRow,
    AudioFingerprintRow,
    AudioVariantRow,
    RecordingCanonicalVariantRow,
    UploadChunkRow,
    UploadSessionRow,
    VaultObjectRow,
    VaultReplicaRow,
)
from autplay.adapters.postgresql.orphan_object_retirement import (
    lock_cas_digest,
    require_cas_unclaimed,
)
from autplay.adapters.postgresql.resource_limits import lock_resource_admission
from autplay.adapters.postgresql.resource_upload_guard import (
    require_upload_writer,
)
from autplay.adapters.postgresql.shared_catalog import (
    ACCOUNT_CATALOG,
    OWNER_AUDIO,
    PUBLISHED_AUDIO,
    account_catalog,
    owner_catalog_download,
)
from autplay.adapters.postgresql.upload_cleanup import expire_locked_upload, queue_upload_cleanup
from autplay.application.follow_policy import record_follow_addition
from autplay.application.job_worker import JobLeaseLost
from autplay.application.music_library import MusicLibraryService
from autplay.application.sync import CatalogArtistSyncPublisher
from autplay.application.vault_ingest import IngestSession
from autplay.application.vault_names import project_owner_names, refresh_recording
from autplay.application.vault_streaming import AuthorizedStream
from autplay.application.vault_uploads import (
    CreateUploadCommand,
    UploadConflictError,
    UploadInfo,
    UploadRepository,
    UploadStateError,
    VaultNotFoundError,
    VaultPrincipal,
)
from autplay.domain.acquisition_policy import has_non_track_label
from autplay.domain.discovery import AcquisitionAuthorizationReceipt, DiscoveryError
from autplay.domain.dispatch import ingest_priority
from autplay.domain.ingest_execution import IngestExecutionStatus
from autplay.domain.jobs import JobKey, LeaseFence, RetryableJobError
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.resource_execution import ExecutionStatus
from autplay.domain.vault import (
    AudioTechnicalMetadata,
    ChromaprintEvidence,
    ChunkWriteResult,
    NonTrackLabelError,
    OpaqueStorageKey,
    Sha256Digest,
    VaultLimits,
    VerifiedStagedFile,
)
from autplay.ports.jobs import EnqueueJob


class PostgresVaultRuntime(UploadRepository):
    """Short-transaction upload state operations backed by PostgreSQL rows."""

    def __init__(
        self, session: Session, *, upload_execution: ExecutionStatus | None = None
    ) -> None:
        self._session = session
        self._upload_execution = upload_execution

    def authorize_target(self, principal: VaultPrincipal, recording_id: UUID) -> bool:
        statement = (
            select(LibraryEntryRow.library_entry_id)
            .join(
                UserTrackRefRow,
                UserTrackRefRow.user_track_ref_id == LibraryEntryRow.user_track_ref_id,
            )
            .join(RecordingRow, RecordingRow.recording_id == UserTrackRefRow.recording_id)
            .where(
                LibraryEntryRow.user_id == principal.user_id,
                LibraryEntryRow.removed_at.is_(None),
                UserTrackRefRow.user_id == principal.user_id,
                UserTrackRefRow.deleted_at.is_(None),
                UserTrackRefRow.resolution_status == "RESOLVED",
                UserTrackRefRow.recording_id == recording_id,
                RecordingRow.deleted_at.is_(None),
                ~exists().where(RecordingRedirectRow.source_recording_id == recording_id),
            )
            .limit(1)
        )
        return self._session.execute(statement).scalar_one_or_none() is not None

    def create_or_replay(
        self,
        principal: VaultPrincipal,
        command: CreateUploadCommand,
        staging_key: OpaqueStorageKey,
        expires_at: datetime,
        limits: VaultLimits,
    ) -> tuple[UploadInfo, bool]:
        existing = self._session.execute(
            select(UploadSessionRow)
            .where(
                UploadSessionRow.user_id == principal.user_id,
                UploadSessionRow.idempotency_key == command.idempotency_key,
            )
            .with_for_update()
        ).scalar_one_or_none()
        if existing is not None:
            if existing.actor_kind != "DEVICE" or existing.device_id != principal.device_id:
                raise VaultNotFoundError()
            if existing.request_hash != command.request_hash:
                raise UploadConflictError()
            return _info(existing), False
        row = UploadSessionRow(
            user_id=principal.user_id,
            device_id=principal.device_id,
            target_recording_id=command.recording_id,
            idempotency_key=command.idempotency_key,
            request_hash=command.request_hash,
            declared_sha256=None
            if command.declared_sha256 is None
            else command.declared_sha256.value,
            expected_size=command.expected_size,
            received_size=0,
            chunk_size=limits.max_chunk_bytes,
            max_chunks=limits.max_chunks,
            chunk_count=0,
            staging_key=staging_key.value,
            state="OPEN",
            expires_at=expires_at,
        )
        self._session.add(row)
        self._session.flush()
        return _info(row), True

    def get_owned_for_update(
        self, principal: VaultPrincipal, upload_session_id: UUID
    ) -> UploadInfo:
        return _info(self._owned_row(principal, upload_session_id, lock=True))

    def staging_key_for_owned(
        self, principal: VaultPrincipal, upload_session_id: UUID
    ) -> OpaqueStorageKey:
        row = self._owned_row(principal, upload_session_id, lock=True)
        require_upload_writer(self._session, upload_session_id, expected=self._upload_execution)
        return OpaqueStorageKey(row.staging_key)

    def record_chunk(
        self,
        principal: VaultPrincipal,
        upload_session_id: UUID,
        *,
        offset: int,
        chunk_index: int,
        byte_size: int,
        sha256: Sha256Digest,
    ) -> ChunkWriteResult:
        row = self._owned_row(principal, upload_session_id, lock=True)
        require_upload_writer(self._session, upload_session_id, expected=self._upload_execution)
        if row.state != "OPEN" or row.expires_at <= datetime.now(UTC):
            raise UploadStateError()
        existing = self._session.execute(
            select(UploadChunkRow).where(
                UploadChunkRow.upload_session_id == row.upload_session_id,
                UploadChunkRow.chunk_index == chunk_index,
            )
        ).scalar_one_or_none()
        if existing is not None:
            if (
                existing.start_offset == offset
                and existing.byte_size == byte_size
                and existing.sha256 == sha256.value
            ):
                return ChunkWriteResult(next_offset=row.received_size, idempotent=True)
            raise UploadStateError()
        if (
            offset != row.received_size
            or byte_size < 1
            or byte_size > row.chunk_size
            or row.chunk_count >= row.max_chunks
            or offset + byte_size > row.expected_size
        ):
            raise UploadStateError()
        self._session.add(
            UploadChunkRow(
                upload_session_id=row.upload_session_id,
                chunk_index=chunk_index,
                start_offset=offset,
                byte_size=byte_size,
                sha256=sha256.value,
            )
        )
        row.received_size += byte_size
        row.chunk_count += 1
        self._session.flush()
        return ChunkWriteResult(next_offset=row.received_size, idempotent=False)

    def seal_and_enqueue(self, principal: VaultPrincipal, upload_session_id: UUID) -> UploadInfo:
        row = self._owned_row(principal, upload_session_id, lock=True)
        require_upload_writer(self._session, upload_session_id)
        if row.state in {"SEALED", "PROCESSING", "COMMIT_PREPARED", "COMMITTED", "REUSED"}:
            return _info(row)
        if row.state != "OPEN" or row.received_size != row.expected_size:
            raise UploadStateError()
        source_priority = self._session.scalar(
            select(JobRow.priority)
            .join(InternetAcquisitionRow, InternetAcquisitionRow.job_id == JobRow.job_id)
            .where(
                InternetAcquisitionRow.upload_id == row.upload_session_id,
                InternetAcquisitionRow.user_id == principal.user_id,
                JobRow.user_id == principal.user_id,
                JobRow.job_type == "music.internet.acquire",
            )
        )
        if source_priority is None and row.actor_kind == "DEVICE":
            # A local bridge also owns a device. Only an actual admitted device transfer
            # proves a device import. Unknown and direct legacy uploads stay in P3.
            a = ResourceAdmissionRow
            if self._session.scalar(
                select(
                    exists().where(
                        a.user_id == row.user_id,
                        a.device_id == row.device_id,
                        a.resource_type == "UPLOAD_INTENT",
                        a.target_id == row.upload_session_id,
                        a.authority_kind == "DEVICE_SESSION",
                        a.claimed_at.is_not(None),
                    )
                )
            ):
                source_priority = 3
        job = PostgresJobRepository(self._session).enqueue(
            EnqueueJob(
                key=JobKey("vault.ingest", 1),
                user_id=principal.user_id,
                priority=ingest_priority(source_priority),
                payload={"upload_session_id": str(row.upload_session_id)},
                idempotency_scope="vault.ingest",
                idempotency_key=str(row.upload_session_id),
            )
        )
        row.job_id = job.job_id
        row.state = "SEALED"
        row.sealed_at = datetime.now(UTC)
        self._session.flush()
        return _info(row)

    def expire_open(
        self, principal: VaultPrincipal, upload_session_id: UUID
    ) -> tuple[UploadInfo, OpaqueStorageKey]:
        """Make an elapsed OPEN session terminal without deleting its recoverable bytes."""

        row = self._owned_row(principal, upload_session_id, lock=True)
        if row.state == "OPEN":
            expire_locked_upload(self._session, row, datetime.now(UTC))
        if row.state == "EXPIRED":
            queue_upload_cleanup(self._session, row)
        return _info(row), OpaqueStorageKey(row.staging_key)

    def cancel(self, principal: VaultPrincipal, upload_session_id: UUID) -> None:
        row = self._owned_row(principal, upload_session_id, lock=True)
        require_upload_writer(self._session, upload_session_id)
        if row.state in {"OPEN", "SEALED"}:
            row.state = "CANCELLED"
            row.error_code = "upload_cancelled"
            row.completed_at = datetime.now(UTC)
            self._session.flush()
            queue_upload_cleanup(self._session, row)
            return
        if row.state == "CANCELLED":
            queue_upload_cleanup(self._session, row)
            return
        raise UploadStateError()

    def _owned_row(
        self, principal: VaultPrincipal, upload_session_id: UUID, *, lock: bool
    ) -> UploadSessionRow:
        statement = select(UploadSessionRow).where(
            UploadSessionRow.upload_session_id == upload_session_id,
            UploadSessionRow.user_id == principal.user_id,
            UploadSessionRow.device_id == principal.device_id,
        )
        if lock:
            statement = statement.with_for_update().execution_options(populate_existing=True)
        row = self._session.execute(statement).scalar_one_or_none()
        if row is None:
            raise VaultNotFoundError()
        return row

    def acquire_sha_lock(self, digest: Sha256Digest) -> None:
        """Serialize one exact-byte CAS decision without exposing the digest."""

        lock_cas_digest(self._session, digest)
        require_cas_unclaimed(self._session, digest)

    def _require_ingest_fence(self, fence: LeaseFence | None, upload_id: UUID) -> None:
        """Validate the exact ingest claim after its job lock, before upload/CAS locks."""
        if fence is None:
            return
        job = self._session.scalar(
            select(JobRow)
            .where(JobRow.job_id == fence.job_id)
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        now = self._session.scalar(select(func.clock_timestamp()))
        owner = self._session.scalar(
            select(UploadSessionRow.user_id).where(UploadSessionRow.upload_session_id == upload_id)
        )
        if (
            job is None
            or not isinstance(now, datetime)
            or owner is None
            or job.job_type != "vault.ingest"
            or job.schema_version != 1
            or job.user_id != owner
            or not isinstance(job.payload, dict)
            or job.payload.get("upload_session_id") != str(upload_id)
            or job.state != "RUNNING"
            or job.lease_owner != fence.worker_id
            or job.attempt_count != fence.attempt_no
            or job.cancel_requested_at is not None
            or job.lease_deadline is None
            or job.lease_deadline <= now
        ):
            raise JobLeaseLost

    @contextmanager
    def _ingest_transaction(
        self,
        fence: LeaseFence | None,
        upload_id: UUID,
        execution: IngestExecutionStatus | None = None,
    ) -> Iterator[None]:
        lock_resource_admission(self._session)
        self._require_ingest_fence(fence, upload_id)
        lock_internet_ingest_scope(self._session, upload_id)
        if execution is not None and execution.ticket.fence != fence:
            raise ResourceAdmissionError("ingest_execution_stale")
        require_ingest_execution(self._session, upload_id, execution)
        terminal_before = self._session.scalar(
            select(UploadSessionRow.state).where(UploadSessionRow.upload_session_id == upload_id)
        ) in {"COMMITTED", "REUSED"}
        yield
        # Upload/CAS locks and writes can outlast the lease while the job lock is held.
        # Flush first, then reject the entire caller-owned transaction on expiry.
        self._session.flush()
        upload = self._session.get(UploadSessionRow, upload_id, populate_existing=True)
        if (
            not terminal_before
            and upload is not None
            and upload.source_internet_acquisition_id is not None
            and upload.state in {"COMMIT_PREPARED", "COMMITTED", "REUSED"}
        ):
            require_internet_ingest_authority(self._session, upload)
        self._require_ingest_fence(fence, upload_id)
        require_ingest_execution(self._session, upload_id, execution)

    def start_ingest(
        self,
        upload_session_id: UUID,
        job_id: UUID,
        *,
        fence: LeaseFence | None = None,
        execution: IngestExecutionStatus | None = None,
    ) -> IngestSession | None:
        """Claim a sealed upload; terminal/replayed sessions require no work."""
        if fence is not None and fence.job_id != job_id:
            raise JobLeaseLost
        with self._ingest_transaction(fence, upload_session_id, execution):
            return self._start_ingest(upload_session_id, job_id, fence=fence, execution=execution)

    def _start_ingest(
        self,
        upload_session_id: UUID,
        job_id: UUID,
        *,
        fence: LeaseFence | None,
        execution: IngestExecutionStatus | None = None,
    ) -> IngestSession | None:
        row = self._session.execute(
            select(UploadSessionRow)
            .where(UploadSessionRow.upload_session_id == upload_session_id)
            .with_for_update()
            .execution_options(populate_existing=True)
        ).scalar_one_or_none()
        if row is None or row.job_id != job_id:
            return None
        require_upload_writer(self._session, upload_session_id, ingest=execution)
        if row.state in {"COMMITTED", "REUSED", "QUARANTINED", "FAILED", "CANCELLED"}:
            return None
        if row.actor_kind != "DEVICE" and not self._source_commit_authorized(row):
            self.quarantine(
                IngestSession(
                    upload_session_id=row.upload_session_id,
                    target_recording_id=row.target_recording_id,
                    staging_key=OpaqueStorageKey(row.staging_key),
                    expected_size=row.expected_size,
                    declared_sha256=row.declared_sha256,
                    lease_fence=fence,
                    execution=execution,
                ),
                "source_authorization_unavailable",
            )
            return None
        if row.state == "SEALED":
            row.state = "PROCESSING"
        if row.state not in {"PROCESSING", "COMMIT_PREPARED"}:
            return None
        self._session.flush()
        source_provider_track_id = None
        if row.source_candidate_id is not None:
            source_provider_track_id = self._session.scalar(
                select(DiscoveryCandidateRow.provider_track_id).where(
                    DiscoveryCandidateRow.candidate_id == row.source_candidate_id,
                    DiscoveryCandidateRow.user_id == row.user_id,
                )
            )
            if source_provider_track_id is None:
                return None
        return IngestSession(
            upload_session_id=row.upload_session_id,
            target_recording_id=row.target_recording_id,
            staging_key=OpaqueStorageKey(row.staging_key),
            expected_size=row.expected_size,
            declared_sha256=row.declared_sha256,
            source_candidate_id=row.source_candidate_id,
            source_provider_track_id=source_provider_track_id,
            source_owner_user_id=row.user_id if row.source_candidate_id is not None else None,
            source_acquisition_attempt_id=row.source_acquisition_attempt_id,
            lease_fence=fence,
            execution=execution,
        )

    def prepare_commit(
        self,
        ingest: IngestSession,
        verified: VerifiedStagedFile,
        metadata: AudioTechnicalMetadata,
        evidence: ChromaprintEvidence,
    ) -> str:
        """Record a pre-publish intent after the SHA advisory fence is acquired."""
        del evidence
        with self._ingest_transaction(
            ingest.lease_fence, ingest.upload_session_id, ingest.execution
        ):
            return self._prepare_commit(ingest, verified, metadata)

    def _prepare_commit(
        self,
        ingest: IngestSession,
        verified: VerifiedStagedFile,
        metadata: AudioTechnicalMetadata,
    ) -> str:
        self.acquire_sha_lock(verified.sha256)
        session = self._session.execute(
            select(UploadSessionRow)
            .where(UploadSessionRow.upload_session_id == ingest.upload_session_id)
            .with_for_update()
        ).scalar_one()
        require_upload_writer(self._session, ingest.upload_session_id, ingest=ingest.execution)
        if session.state in {"COMMITTED", "REUSED"}:
            return (
                "REUSED"
                if (
                    session.computed_sha256 == verified.sha256.value
                    and session.expected_size == verified.byte_size
                    and session.target_recording_id == ingest.target_recording_id
                )
                else "CONFLICT"
            )
        if session.actor_kind != "DEVICE" and not self._source_commit_authorized(session):
            self._quarantine_finalize_conflict(session, code="source_authorization_unavailable")
            return "SOURCE_UNAVAILABLE"
        recording = self._session.get(RecordingRow, session.target_recording_id)
        if recording and has_non_track_label(recording.title, f"({recording.version_text or ''})"):
            raise NonTrackLabelError
        existing = self._session.execute(
            select(VaultObjectRow)
            .where(VaultObjectRow.sha256 == verified.sha256.value)
            .with_for_update()
        ).scalar_one_or_none()
        if existing is not None:
            if (
                existing.vault_object_id == session.vault_object_id
                and existing.commit_status == "STAGING"
                and existing.byte_size == verified.byte_size
            ):
                prepared_replica = self._session.execute(
                    select(VaultReplicaRow.vault_replica_id)
                    .where(
                        VaultReplicaRow.vault_object_id == existing.vault_object_id,
                        VaultReplicaRow.storage_backend == "LOCAL_FILESYSTEM",
                        VaultReplicaRow.storage_key == verified.sha256.hex,
                        VaultReplicaRow.replica_status == "COPYING",
                    )
                    .limit(1)
                ).scalar_one_or_none()
                return "PUBLISH" if prepared_replica is not None else "CONFLICT"
            if existing.commit_status == "STAGING":
                return "WAIT"
            variant = self._eligible_reuse_variant(
                existing.vault_object_id, ingest.target_recording_id
            )
            replicas = (
                self._session.execute(
                    select(VaultReplicaRow)
                    .where(
                        VaultReplicaRow.vault_object_id == existing.vault_object_id,
                        VaultReplicaRow.storage_backend == "LOCAL_FILESYSTEM",
                        VaultReplicaRow.replica_status == "AVAILABLE",
                    )
                    .with_for_update()
                )
                .scalars()
                .all()
            )
            if (
                existing.commit_status == "COMMITTED"
                and existing.byte_size == verified.byte_size
                and variant is not None
                and len(replicas) == 1
                and replicas[0].storage_key == verified.sha256.hex
            ):
                session.vault_object_id = existing.vault_object_id
                session.computed_sha256 = verified.sha256.value
                session.state = "COMMIT_PREPARED"
                self._session.flush()
                return "REUSED"
            return "CONFLICT"
        created = VaultObjectRow(
            sha256=verified.sha256.value,
            byte_size=verified.byte_size,
            detected_mime_type=_mime(metadata.container),
            commit_status="STAGING",
        )
        self._session.add(created)
        self._session.flush()
        self._session.add(
            VaultReplicaRow(
                vault_object_id=created.vault_object_id,
                storage_backend="LOCAL_FILESYSTEM",
                storage_key=verified.sha256.hex,
                replica_status="COPYING",
            )
        )
        session.vault_object_id = created.vault_object_id
        session.computed_sha256 = verified.sha256.value
        session.state = "COMMIT_PREPARED"
        self._session.flush()
        return "PUBLISH"

    def finalize_published(
        self,
        ingest: IngestSession,
        storage_key: OpaqueStorageKey,
        metadata: AudioTechnicalMetadata,
        evidence: ChromaprintEvidence,
        *,
        reused: bool,
        authorization_receipt: AcquisitionAuthorizationReceipt | None = None,
    ) -> bool:
        """Make the prepared CAS metadata streamable only after a file publish."""
        try:
            with self._ingest_transaction(
                ingest.lease_fence, ingest.upload_session_id, ingest.execution
            ):
                return self._finalize_published(
                    ingest,
                    storage_key,
                    metadata,
                    evidence,
                    reused=reused,
                    authorization_receipt=authorization_receipt,
                )
        except DBAPIError as error:
            if getattr(error.orig, "sqlstate", None) == "55P03":
                raise RetryableJobError("vault.canonical_busy") from error
            raise

    def _finalize_published(
        self,
        ingest: IngestSession,
        storage_key: OpaqueStorageKey,
        metadata: AudioTechnicalMetadata,
        evidence: ChromaprintEvidence,
        *,
        reused: bool,
        authorization_receipt: AcquisitionAuthorizationReceipt | None,
    ) -> bool:
        session = self._session.execute(
            select(UploadSessionRow)
            .where(UploadSessionRow.upload_session_id == ingest.upload_session_id)
            .with_for_update()
        ).scalar_one()
        require_upload_writer(self._session, ingest.upload_session_id, ingest=ingest.execution)
        if session.state in {"COMMITTED", "REUSED"}:
            return True
        if session.vault_object_id is None or session.computed_sha256 is None:
            raise UploadStateError()
        if session.actor_kind != "DEVICE" and not self._source_commit_authorized(
            session,
            authorization_receipt=authorization_receipt,
            receipt_required=True,
        ):
            self._quarantine_finalize_conflict(session, code="source_authorization_unavailable")
            return False
        if session.source_internet_acquisition_id is not None:
            # Never wait for a second CAS set while reconciliation may hold a batch.
            self._lock_publication_object(session.vault_object_id)
            self._lock_publication_canonical(session.target_recording_id)
        obj = self._session.get(VaultObjectRow, session.vault_object_id, populate_existing=True)
        if obj is None:
            raise UploadStateError()
        replica = self._session.scalar(
            select(VaultReplicaRow)
            .where(
                VaultReplicaRow.vault_object_id == obj.vault_object_id,
                VaultReplicaRow.storage_backend == "LOCAL_FILESYSTEM",
                VaultReplicaRow.storage_key == storage_key.value,
            )
            .execution_options(populate_existing=True)
        )
        if session.source_internet_acquisition_id is not None and (
            replica is None
            or obj.sha256 != session.computed_sha256
            or obj.byte_size != session.expected_size
            or storage_key.value != obj.sha256.hex()
            or (
                reused
                and (
                    obj.commit_status != "COMMITTED"
                    or replica.replica_status != "AVAILABLE"
                    or replica.verified_at is None
                )
            )
            or (
                not reused
                and (obj.commit_status != "STAGING" or replica.replica_status != "COPYING")
            )
        ):
            # Reconciliation may have moved or invalidated bytes after file publication.
            # A finalize retry must never undo that independently committed decision.
            self._quarantine_finalize_conflict(session)
            return False
        if replica is None:
            raise UploadStateError()
        existing_variants = (
            self._session.execute(
                select(AudioVariantRow)
                .where(AudioVariantRow.vault_object_id == obj.vault_object_id)
                .with_for_update(nowait=session.source_internet_acquisition_id is not None)
            )
            .scalars()
            .all()
        )
        if reused:
            variant = self._eligible_reuse_variant(obj.vault_object_id, ingest.target_recording_id)
            if variant is None or len(existing_variants) != 1:
                self._quarantine_finalize_conflict(session)
                return False
        elif existing_variants:
            self._quarantine_finalize_conflict(session)
            return False
        else:
            variant = AudioVariantRow(
                recording_id=ingest.target_recording_id,
                vault_object_id=obj.vault_object_id,
                codec=metadata.codec,
                container=metadata.container,
                bitrate_bps=metadata.bitrate_bps,
                bit_depth=metadata.bit_depth,
                sample_rate_hz=metadata.sample_rate_hz,
                channels=metadata.channels,
                duration_ms=metadata.duration_ms,
                validation_status="VALID",
            )
            self._session.add(variant)
            self._session.flush()
            self._session.add(
                AudioFingerprintRow(
                    audio_variant_id=variant.audio_variant_id,
                    algorithm=evidence.algorithm,
                    algorithm_version=evidence.algorithm_version,
                    duration_ms=evidence.duration_ms,
                    fingerprint_payload=evidence.payload,
                )
            )
        obj.commit_status = "COMMITTED"
        obj.committed_at = datetime.now(UTC)
        replica.replica_status = "AVAILABLE"
        replica.verified_at = datetime.now(UTC)
        session.audio_variant_id = variant.audio_variant_id
        session.state = "REUSED" if reused else "COMMITTED"
        session.completed_at = datetime.now(UTC)
        if session.source_candidate_id is not None:
            self._finalize_discovery_candidate(session, variant)
        elif session.source_internet_acquisition_id is not None:
            source = require_internet_ingest_authority(self._session, session)
            if source.user_track_ref_id is None:
                raise DiscoveryError("source_authorization_unavailable")
            canonical = MusicLibraryService.publish_in_transaction(
                self._session,
                session.user_id,
                source.user_track_ref_id,
                session.upload_session_id,
                resolve_variant=self._resolve_publication_variant,
            )
            source.state, source.audio_variant_id, source.error_code = "READY", canonical, None
            source.updated_at = datetime.now(UTC)
            from autplay.application.track_metadata import TrackMetadataService

            self._session.flush()
            TrackMetadataService.publish_staged_names(self._session, source.user_track_ref_id)
            if not reused and self._follow_only(source):
                record_follow_addition(
                    self._session,
                    user_id=source.user_id,
                    request_id=source.acquisition_id,
                    track_id=source.user_track_ref_id,
                    added_at=source.updated_at,
                )
        refresh_recording(self._session, variant.recording_id, apply=True, ingest=True)
        self._audit(session, "vault.ingest_reused" if reused else "vault.ingest_committed")
        self._session.flush()
        return True

    def _follow_only(self, source: InternetAcquisitionRow) -> bool:
        # Source job was locked and its live authority verified immediately before publication.
        job = self._session.get_one(JobRow, source.job_id)
        data = job.checkpoint
        consumers = data.get("catalogue_consumers") if isinstance(data, dict) else None
        return (
            job.priority == 4
            and isinstance(consumers, list)
            and bool(consumers)
            and all(isinstance(key, str) and key.startswith("follow:") for key in consumers)
        )

    def quarantine(self, ingest: IngestSession, code: str) -> None:
        with self._ingest_transaction(
            ingest.lease_fence, ingest.upload_session_id, ingest.execution
        ):
            self._quarantine(ingest, code)

    def _quarantine(self, ingest: IngestSession, code: str) -> None:
        row = self._session.execute(
            select(UploadSessionRow)
            .where(UploadSessionRow.upload_session_id == ingest.upload_session_id)
            .with_for_update()
        ).scalar_one()
        require_upload_writer(self._session, ingest.upload_session_id, ingest=ingest.execution)
        if row.state not in {"COMMITTED", "REUSED", "CANCELLED"}:
            self._detach_uncommitted_object(row)
            row.state = "QUARANTINED"
            row.error_code = code[:100]
            row.completed_at = datetime.now(UTC)
            self._fail_source_acquisition(row, row.error_code)
            self._audit(row, "vault.ingest_quarantined")
            self._session.flush()

    def resolve_stream(self, principal: VaultPrincipal, audio_variant_id: UUID) -> AuthorizedStream:
        stream, _ = self.resolve_stream_with_recording(principal, audio_variant_id)
        return stream

    def resolve_stream_with_recording(
        self, principal: VaultPrincipal, audio_variant_id: UUID
    ) -> tuple[AuthorizedStream, UUID]:
        """Bind the admission target to the exact replica authorized by this read."""
        return self._resolve_owner_stream(principal.user_id, audio_variant_id, include_catalog=True)

    def _resolve_owner_stream(
        self, owner_user_id: UUID, audio_variant_id: UUID, *, include_catalog: bool = False
    ) -> tuple[AuthorizedStream, UUID]:
        """Authorize by owner projection before returning a filesystem replica."""

        statement = (
            select(
                VaultReplicaRow.storage_key,
                VaultObjectRow.sha256,
                VaultObjectRow.byte_size,
                VaultObjectRow.detected_mime_type,
                VaultReplicaRow.verified_at,
                AudioVariantRow.duration_ms,
                AudioVariantRow.recording_id,
            )
            .join(VaultObjectRow, VaultObjectRow.vault_object_id == VaultReplicaRow.vault_object_id)
            .join(
                AudioVariantRow, AudioVariantRow.vault_object_id == VaultObjectRow.vault_object_id
            )
            .join(RecordingRow, RecordingRow.recording_id == AudioVariantRow.recording_id)
            .join(UserTrackRefRow, UserTrackRefRow.recording_id == AudioVariantRow.recording_id)
            .join(
                LibraryEntryRow,
                LibraryEntryRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
            )
            .where(
                AudioVariantRow.audio_variant_id == audio_variant_id,
                AudioVariantRow.validation_status == "VALID",
                AudioVariantRow.deleted_at.is_(None),
                RecordingRow.deleted_at.is_(None),
                ~exists().where(
                    RecordingRedirectRow.source_recording_id == AudioVariantRow.recording_id
                ),
                VaultObjectRow.commit_status == "COMMITTED",
                VaultReplicaRow.storage_backend == "LOCAL_FILESYSTEM",
                VaultReplicaRow.replica_status == "AVAILABLE",
                VaultReplicaRow.verified_at.is_not(None),
                UserTrackRefRow.user_id == owner_user_id,
                UserTrackRefRow.resolution_status == "RESOLVED",
                UserTrackRefRow.deleted_at.is_(None),
                LibraryEntryRow.user_id == owner_user_id,
                LibraryEntryRow.removed_at.is_(None),
            )
            .limit(1)
        )
        row = self._session.execute(statement).one_or_none()
        if row is None and include_catalog:
            row = self._session.execute(
                text(f"""
                SELECT replica.storage_key, obj.sha256, obj.byte_size, obj.detected_mime_type,
                       replica.verified_at, variant.duration_ms, variant.recording_id
                FROM ({PUBLISHED_AUDIO}) published
                JOIN vault.audio_variant variant USING(audio_variant_id)
                JOIN vault.vault_object obj USING(vault_object_id)
                JOIN vault.vault_replica replica USING(vault_object_id)
                JOIN account.user_account actor ON actor.user_id=:owner
                  AND actor.status='ACTIVE' AND actor.deleted_at IS NULL
                WHERE published.audio_variant_id=:variant AND replica.replica_status='AVAILABLE'
                  AND replica.storage_backend='LOCAL_FILESYSTEM' AND replica.verified_at IS NOT NULL
                LIMIT 1
            """),
                {"owner": owner_user_id, "variant": audio_variant_id},
            ).one_or_none()
        if row is None or row[6] is None:
            raise VaultNotFoundError()
        stream = AuthorizedStream(
            OpaqueStorageKey(row[0]), Sha256Digest(row[1]), row[2], row[3], row[4], row[5]
        )
        return stream, row[6]

    def resolve_playback_variant(self, principal: VaultPrincipal, user_track_ref_id: UUID) -> UUID:
        return self.resolve_owner_playback_variant(
            principal.user_id, user_track_ref_id, include_catalog=True
        )

    def resolve_owner_playback_variant(
        self, owner_user_id: UUID, user_track_ref_id: UUID, *, include_catalog: bool = False
    ) -> UUID:
        """Return the canonical servable Variant for one owned active library Track."""

        audio_variant_id = self._session.scalar(
            select(RecordingCanonicalVariantRow.audio_variant_id)
            .join(
                UserTrackRefRow,
                UserTrackRefRow.recording_id == RecordingCanonicalVariantRow.recording_id,
            )
            .join(
                LibraryEntryRow,
                LibraryEntryRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
            )
            .where(
                UserTrackRefRow.user_track_ref_id == user_track_ref_id,
                UserTrackRefRow.user_id == owner_user_id,
                UserTrackRefRow.resolution_status == "RESOLVED",
                UserTrackRefRow.deleted_at.is_(None),
                LibraryEntryRow.user_id == owner_user_id,
                LibraryEntryRow.removed_at.is_(None),
            )
            .limit(1)
        )
        if audio_variant_id is None and include_catalog:
            audio_variant_id = self._session.scalar(
                text(f"""
                SELECT audio_variant_id FROM ({ACCOUNT_CATALOG}) catalog
                WHERE catalog.user_id=:owner AND catalog.user_track_ref_id=:ref
            """),
                {"owner": owner_user_id, "ref": user_track_ref_id},
            )
        if audio_variant_id is None:
            raise VaultNotFoundError()
        # Reuse the exact stream authorization predicate so discovery never advertises
        # a corrupt, unverified, redirected, deleted, or otherwise unservable Variant.
        self._resolve_owner_stream(owner_user_id, audio_variant_id, include_catalog=include_catalog)
        return audio_variant_id

    def resolve_device_playback_variants(
        self, owner_user_id: UUID, refs: list[UUID]
    ) -> dict[UUID, UUID]:
        """Resolve one offline page with a single scan of the owner's download history."""
        if not refs:
            return {}
        matches = owner_catalog_download(":owner", "ARRAY(SELECT external_id FROM linked_mbids)")
        catalog = account_catalog("SELECT * FROM download_matches")
        rows = self._session.execute(
            text(f"""
                WITH requested AS MATERIALIZED (
                    SELECT * FROM library.user_track_ref ref
                    WHERE ref.user_id=:owner AND ref.user_track_ref_id=ANY(:refs)
                      AND ref.deleted_at IS NULL
                ), direct AS MATERIALIZED (
                    SELECT ref.user_track_ref_id, cv.audio_variant_id
                    FROM requested ref
                    JOIN library.library_entry entry USING(user_track_ref_id, user_id)
                    JOIN vault.recording_canonical_variant cv USING(recording_id)
                    WHERE ref.resolution_status='RESOLVED' AND entry.removed_at IS NULL
                ), fallback_refs AS MATERIALIZED (
                    SELECT user_track_ref_id FROM requested
                    EXCEPT SELECT user_track_ref_id FROM direct
                ), linked_mbids AS MATERIALIZED (
                    SELECT DISTINCT x.external_id FROM fallback_refs
                    JOIN library.user_track_ref_external_reference link USING(user_track_ref_id)
                    JOIN identity.external_reference x USING(external_reference_id)
                    JOIN identity.source_provider p USING(provider_id)
                    WHERE link.relation_role='IMPORT_EVIDENCE' AND p.provider_key='musicbrainz'
                      AND p.deleted_at IS NULL AND x.external_entity_type='RECORDING'
                      AND x.deleted_at IS NULL
                ), download_matches AS MATERIALIZED ({matches}), candidates AS MATERIALIZED (
                    SELECT * FROM direct
                    UNION ALL
                    SELECT catalog.user_track_ref_id, catalog.audio_variant_id
                    FROM ({catalog}) catalog JOIN fallback_refs USING(user_track_ref_id)
                    WHERE catalog.user_id=:owner
                )
                SELECT DISTINCT ON (user_track_ref_id) user_track_ref_id, audio_variant_id
                FROM candidates c
                WHERE EXISTS (SELECT FROM ({OWNER_AUDIO}) own
                              WHERE own.user_id=:owner AND own.audio_variant_id=c.audio_variant_id)
                   OR (EXISTS (SELECT FROM account.user_account actor
                               WHERE actor.user_id=:owner AND actor.status='ACTIVE'
                                 AND actor.deleted_at IS NULL)
                       AND EXISTS (SELECT FROM ({PUBLISHED_AUDIO}) published
                                   WHERE published.audio_variant_id=c.audio_variant_id))
                ORDER BY user_track_ref_id, audio_variant_id
            """),
            {"owner": owner_user_id, "refs": refs},
        )
        return {ref: variant for ref, variant in rows}

    def _lock_publication_object(self, object_id: UUID) -> None:
        self._session.execute(
            select(VaultObjectRow.vault_object_id)
            .where(VaultObjectRow.vault_object_id == object_id)
            .with_for_update(nowait=True)
        )
        self._session.execute(
            select(VaultReplicaRow.vault_replica_id)
            .where(VaultReplicaRow.vault_object_id == object_id)
            .order_by(VaultReplicaRow.vault_replica_id)
            .with_for_update(nowait=True)
        )

    def _lock_publication_canonical(self, recording_id: UUID) -> None:
        variant_id = self._session.scalar(
            select(RecordingCanonicalVariantRow.audio_variant_id)
            .where(RecordingCanonicalVariantRow.recording_id == recording_id)
            .with_for_update(nowait=True)
        )
        if variant_id is None:
            return
        object_id = self._session.scalar(
            select(AudioVariantRow.vault_object_id)
            .where(
                AudioVariantRow.audio_variant_id == variant_id,
                AudioVariantRow.recording_id == recording_id,
            )
            .with_for_update(nowait=True)
        )
        if object_id is None:
            raise RetryableJobError("vault.canonical_unavailable")
        self._lock_publication_object(object_id)

    def _resolve_publication_variant(self, owner_user_id: UUID, ref_id: UUID) -> UUID:
        recording = self._session.scalar(
            select(UserTrackRefRow.recording_id).where(
                UserTrackRefRow.user_track_ref_id == ref_id,
                UserTrackRefRow.user_id == owner_user_id,
            )
        )
        if recording is None:
            raise RetryableJobError("vault.canonical_unavailable")
        self._lock_publication_canonical(recording)
        try:
            # Separate statement snapshot after the nonblocking locks; locks survive commit.
            return self.resolve_owner_playback_variant(owner_user_id, ref_id)
        except VaultNotFoundError as error:
            raise RetryableJobError("vault.canonical_unavailable") from error

    def _recording_is_active(self, recording_id: UUID) -> bool:
        return (
            self._session.execute(
                select(RecordingRow.recording_id)
                .where(
                    RecordingRow.recording_id == recording_id,
                    RecordingRow.deleted_at.is_(None),
                    ~exists().where(RecordingRedirectRow.source_recording_id == recording_id),
                )
                .limit(1)
            ).scalar_one_or_none()
            is not None
        )

    def _eligible_reuse_variant(
        self, vault_object_id: UUID, target_recording_id: UUID
    ) -> AudioVariantRow | None:
        """Return the sole Variant-A candidate, otherwise fail closed without guessing."""

        variants = (
            self._session.execute(
                select(AudioVariantRow)
                .join(RecordingRow, RecordingRow.recording_id == AudioVariantRow.recording_id)
                .where(
                    AudioVariantRow.vault_object_id == vault_object_id,
                    AudioVariantRow.validation_status == "VALID",
                    AudioVariantRow.deleted_at.is_(None),
                    RecordingRow.deleted_at.is_(None),
                    ~exists().where(
                        RecordingRedirectRow.source_recording_id == AudioVariantRow.recording_id
                    ),
                )
                .with_for_update(of=AudioVariantRow)
            )
            .scalars()
            .all()
        )
        if len(variants) != 1 or variants[0].recording_id != target_recording_id:
            return None
        return variants[0]

    def _quarantine_finalize_conflict(
        self, session: UploadSessionRow, *, code: str = "vault.integrity_conflict"
    ) -> None:
        self._detach_uncommitted_object(session)
        session.state = "QUARANTINED"
        session.error_code = code
        session.completed_at = datetime.now(UTC)
        self._fail_source_acquisition(session, code)
        self._audit(session, "vault.ingest_quarantined")
        self._session.flush()

    def _source_commit_authorized(
        self,
        upload: UploadSessionRow,
        *,
        authorization_receipt: AcquisitionAuthorizationReceipt | None = None,
        receipt_required: bool = False,
    ) -> bool:
        if upload.source_internet_acquisition_id is not None:
            try:
                require_internet_ingest_authority(self._session, upload)
            except DiscoveryError:
                return False
            return True
        return self._discovery_commit_authorized(
            upload,
            authorization_receipt=authorization_receipt,
            receipt_required=receipt_required,
        )

    def _discovery_commit_authorized(
        self,
        upload: UploadSessionRow,
        *,
        authorization_receipt: AcquisitionAuthorizationReceipt | None = None,
        receipt_required: bool = False,
    ) -> bool:
        """Recheck durable provider authority immediately before Vault publication."""

        if upload.source_candidate_id is None:
            return False
        if upload.source_acquisition_attempt_id is None:
            return False
        try:
            candidate = PostgresBulkDiscoveryRepository(self._session).require_commit_authorization(
                candidate_id=upload.source_candidate_id,
                owner_user_id=upload.user_id,
                recording_id=upload.target_recording_id,
                acquisition_attempt_id=upload.source_acquisition_attempt_id,
            )
        except BulkDiscoveryError:
            return False
        if receipt_required and authorization_receipt is None:
            return False
        if authorization_receipt is not None:
            now = datetime.now(UTC)
            if (
                authorization_receipt.candidate_id != candidate.candidate_id
                or authorization_receipt.provider_track_id != candidate.provider_track_id
                or authorization_receipt.provider_artist_id != candidate.provider_artist_id
                or authorization_receipt.boundary != "PRE_MATERIALIZE"
                or authorization_receipt.checked_at > now
                or now - authorization_receipt.checked_at > timedelta(minutes=5)
            ):
                return False
        return True

    def _finalize_discovery_candidate(
        self, upload: UploadSessionRow, variant: AudioVariantRow
    ) -> None:
        """Commit the owner-visible A1A readiness predicate with Vault metadata."""

        candidate = self._session.scalar(
            select(DiscoveryCandidateRow)
            .where(
                DiscoveryCandidateRow.candidate_id == upload.source_candidate_id,
                DiscoveryCandidateRow.user_id == upload.user_id,
            )
            .with_for_update()
        )
        if (
            candidate is None
            or upload.source_acquisition_attempt_id is None
            or candidate.current_acquisition_attempt_id != upload.source_acquisition_attempt_id
            or candidate.acquisition_state not in {"INGESTING", "MATERIALIZING"}
            or candidate.recording_id != variant.recording_id
            or candidate.external_reference_id is None
            or candidate.user_track_ref_id is None
            or candidate.library_entry_id is None
        ):
            raise UploadStateError()
        attempt = self._session.get(AcquisitionAttemptRow, upload.source_acquisition_attempt_id)
        if (
            attempt is None
            or attempt.candidate_id != candidate.candidate_id
            or attempt.state not in {"QUEUED", "RUNNING"}
        ):
            raise UploadStateError()
        library_entry = self._session.scalar(
            select(LibraryEntryRow)
            .where(
                LibraryEntryRow.library_entry_id == candidate.library_entry_id,
                LibraryEntryRow.user_id == upload.user_id,
                LibraryEntryRow.user_track_ref_id == candidate.user_track_ref_id,
                LibraryEntryRow.removed_at.is_(None),
            )
            .with_for_update()
        )
        if library_entry is None:
            raise UploadStateError()
        now = datetime.now(UTC)
        self._session.add(
            AcquisitionRecordRow(
                acquisition_record_id=uuid5(
                    NAMESPACE_URL,
                    f"autplay:a1c-acquisition-record-v1:{upload.source_acquisition_attempt_id}",
                ),
                audio_variant_id=variant.audio_variant_id,
                provider_id=candidate.provider_id,
                external_reference_id=candidate.external_reference_id,
                authorized_by_user_id=upload.user_id,
                rights_capability="AUTHORIZED_DOWNLOAD",
                source_uri_encrypted=None,
                adapter_version="1.0.0",
            )
        )
        library_entry.availability_status = "VAULT"
        library_entry.updated_at = now
        library_entry.row_version += 1
        analysis_job = PostgresJobRepository(self._session).enqueue(
            EnqueueJob(
                key=JobKey("audio.standard_analysis", 1),
                user_id=upload.user_id,
                priority=2,
                payload={"candidate_id": str(candidate.candidate_id)},
                idempotency_scope=f"audio.standard_analysis:{upload.user_id}",
                idempotency_key=(
                    f"{candidate.candidate_id}:{candidate.source_authorization_revision}"
                ),
            )
        )
        del analysis_job
        candidate.audio_variant_id = variant.audio_variant_id
        candidate.staging_key = None
        candidate.error_code = None
        candidate.analysis_state = "QUEUED"
        candidate.acquisition_state = "READY"
        candidate.updated_at = now
        candidate.row_version += 1
        attempt.state = "COMPLETED"
        attempt.error_code = None
        attempt.completed_at = now
        attempt.updated_at = now
        attempt.row_version += 1
        CatalogArtistSyncPublisher().publish(self._session, upload.user_id)
        ref = self._session.get(UserTrackRefRow, candidate.user_track_ref_id, with_for_update=True)
        if ref is None or ref.user_id != upload.user_id or ref.recording_id != variant.recording_id:
            raise UploadStateError()
        project_owner_names(self._session, ref, variant.recording_id)
        self._session.add(
            SyncEventRow(
                event_id=uuid5(
                    NAMESPACE_URL,
                    "autplay:a1b-library-entry-v1:"
                    f"{upload.user_id}:{library_entry.library_entry_id}:{library_entry.row_version}",
                ),
                user_id=upload.user_id,
                origin_device_id=None,
                event_type="LIBRARY_ENTRY_UPSERTED",
                schema_version=1,
                aggregate_type="LIBRARY_ENTRY",
                aggregate_id=library_entry.library_entry_id,
                payload={
                    "availability_status": "VAULT",
                    "source": library_entry.source,
                    "user_track_ref_id": str(library_entry.user_track_ref_id),
                },
                operation="UPSERT",
                server_row_version=library_entry.row_version,
            )
        )
        refresh_bulk_operations(self._session, candidate.candidate_id, now)

    def _fail_source_acquisition(self, upload: UploadSessionRow, code: str) -> None:
        if upload.source_internet_acquisition_id is not None:
            source = self._session.get(
                InternetAcquisitionRow, upload.source_internet_acquisition_id
            )
            if (
                source is not None
                and source.user_id == upload.user_id
                and source.upload_id == upload.upload_session_id
                and source.state != "READY"
            ):
                source.state, source.error_code = "FAILED", code
                source.updated_at = datetime.now(UTC)
        elif upload.source_candidate_id is not None:
            self._fail_discovery_candidate(upload, code)

    def _fail_discovery_candidate(self, upload: UploadSessionRow, code: str) -> None:
        candidate = self._session.scalar(
            select(DiscoveryCandidateRow)
            .where(
                DiscoveryCandidateRow.candidate_id == upload.source_candidate_id,
                DiscoveryCandidateRow.user_id == upload.user_id,
            )
            .with_for_update()
        )
        if (
            candidate is None
            or upload.source_acquisition_attempt_id is None
            or candidate.current_acquisition_attempt_id != upload.source_acquisition_attempt_id
            or candidate.acquisition_state == "READY"
        ):
            return
        attempt = self._session.get(AcquisitionAttemptRow, upload.source_acquisition_attempt_id)
        if (
            attempt is None
            or attempt.candidate_id != candidate.candidate_id
            or attempt.state not in {"QUEUED", "RUNNING"}
        ):
            return
        now = datetime.now(UTC)
        candidate.acquisition_state = "FAILED_TERMINAL"
        candidate.error_code = code[:100]
        candidate.updated_at = now
        candidate.row_version += 1
        attempt.state = "FAILED"
        attempt.error_code = code[:100]
        attempt.completed_at = now
        attempt.updated_at = now
        attempt.row_version += 1
        refresh_bulk_operations(self._session, candidate.candidate_id, now)

    def _audit(self, session: UploadSessionRow, action: str) -> None:
        """Append a redacted operational event; payload/paths/digests stay out."""

        self._session.add(
            AuditEventRow(
                actor_type="WORKER",
                actor_user_id=session.user_id,
                actor_device_id=session.device_id,
                action=action,
                target_type="UPLOAD_SESSION",
                target_id=session.upload_session_id,
                metadata_sanitized={"phase": "A1B" if session.actor_kind == "PROVIDER" else "P06"},
            )
        )

    def _detach_uncommitted_object(self, session: UploadSessionRow) -> None:
        if session.vault_object_id is None:
            return
        obj = self._session.get(VaultObjectRow, session.vault_object_id)
        if obj is not None and obj.commit_status != "COMMITTED":
            obj.commit_status = "QUARANTINED"
            replicas = self._session.execute(
                select(VaultReplicaRow).where(
                    VaultReplicaRow.vault_object_id == obj.vault_object_id
                )
            ).scalars()
            for replica in replicas:
                replica.replica_status = "QUARANTINED"
        session.vault_object_id = None
        session.computed_sha256 = None


def _info(row: UploadSessionRow) -> UploadInfo:
    return UploadInfo(
        row.upload_session_id,
        row.expected_size,
        row.received_size,
        row.state,
        row.expires_at,
        row.chunk_size,
        row.job_id,
    )


def _mime(container: str) -> str:
    return {
        "aac": "audio/aac",
        "adts": "audio/aac",
        "flac": "audio/flac",
        "m4a": "audio/mp4",
        "matroska": "audio/x-matroska",
        "mov": "audio/mp4",
        "mp3": "audio/mpeg",
        "mp4": "audio/mp4",
        "ogg": "audio/ogg",
        "webm": "audio/webm",
        "wav": "audio/wav",
    }[container.lower()]


__all__ = ("PostgresVaultRuntime",)
