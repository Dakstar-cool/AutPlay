"""Owner-scoped resumable-upload use cases for the P06 Vault boundary."""

from __future__ import annotations

import hashlib
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Protocol
from uuid import UUID

from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.vault import (
    ChunkWriteResult,
    OpaqueStorageKey,
    Sha256Digest,
    VaultCapacityError,
    VaultLimits,
)
from autplay.domain.vault_rules import BRIDGE_BATCH_CHUNKS
from autplay.ports.vault import ReconciledChunkWriter


class VaultNotFoundError(RuntimeError):
    """Indistinguishable owner/resource denial used at the HTTP boundary."""

    code = "vault_resource_not_found"


class UploadConflictError(RuntimeError):
    """A stable conflict which does not reveal another owner's state."""

    code = "upload_idempotency_conflict"


class UploadStateError(RuntimeError):
    """The request is not permitted in the upload's durable state."""

    code = "upload_invalid_state"


@dataclass(frozen=True, slots=True)
class VaultPrincipal:
    """Authenticated user and the active device which owns an operation."""

    user_id: UUID
    device_id: UUID


@dataclass(frozen=True, slots=True)
class CreateUploadCommand:
    """Bounded, hashable upload intent; bytes are appended separately."""

    recording_id: UUID
    expected_size: int
    idempotency_key: str
    declared_sha256: Sha256Digest | None = None

    def __post_init__(self) -> None:
        if self.expected_size < 1:
            raise ValueError("expected_size must be positive")
        if not 1 <= len(self.idempotency_key) <= 200:
            raise ValueError("idempotency_key length must be between one and 200")

    @property
    def request_hash(self) -> bytes:
        """Return a non-secret canonical request fingerprint."""

        declared = "" if self.declared_sha256 is None else self.declared_sha256.hex
        document = f"{self.recording_id}:{self.expected_size}:{declared}"
        return hashlib.sha256(document.encode("ascii")).digest()


@dataclass(frozen=True, slots=True)
class UploadInfo:
    """Redacted owner-facing upload progress state."""

    upload_session_id: UUID
    expected_size: int
    received_size: int
    state: str
    expires_at: datetime
    chunk_size: int
    job_id: UUID | None = None


class UploadRepository(Protocol):
    """Transactional persistence required by :class:`VaultUploadService`."""

    def authorize_target(self, principal: VaultPrincipal, recording_id: UUID) -> bool: ...
    def create_or_replay(
        self,
        principal: VaultPrincipal,
        command: CreateUploadCommand,
        staging_key: OpaqueStorageKey,
        expires_at: datetime,
        limits: VaultLimits,
    ) -> tuple[UploadInfo, bool]: ...
    def get_owned_for_update(
        self, principal: VaultPrincipal, upload_session_id: UUID
    ) -> UploadInfo: ...
    def record_chunk(
        self,
        principal: VaultPrincipal,
        upload_session_id: UUID,
        *,
        offset: int,
        chunk_index: int,
        byte_size: int,
        sha256: Sha256Digest,
    ) -> ChunkWriteResult: ...
    def staging_key_for_owned(
        self, principal: VaultPrincipal, upload_session_id: UUID
    ) -> OpaqueStorageKey: ...
    def seal_and_enqueue(
        self, principal: VaultPrincipal, upload_session_id: UUID
    ) -> UploadInfo: ...
    def expire_open(
        self, principal: VaultPrincipal, upload_session_id: UUID
    ) -> tuple[UploadInfo, OpaqueStorageKey]: ...
    def cancel(self, principal: VaultPrincipal, upload_session_id: UUID) -> None: ...


class VaultUploadService:
    """Coordinates durable staging bytes with owner-scoped receipt rows.

    Creation commits metadata without touching storage. An admitted writer creates
    staging on the first chunk and reconciles uncommitted suffixes before appending.
    Its exact process exit must precede the chunk receipt commit.
    """

    def __init__(
        self,
        *,
        repository: UploadRepository,
        limits: VaultLimits | None = None,
        ttl: timedelta = timedelta(hours=24),
        chunk_writer: ReconciledChunkWriter | None = None,
    ) -> None:
        if ttl <= timedelta(0):
            raise ValueError("ttl must be positive")
        self._repository = repository
        self._limits = limits or VaultLimits()
        self._ttl = ttl
        self._chunk_writer = chunk_writer

    def create(
        self,
        principal: VaultPrincipal,
        command: CreateUploadCommand,
        *,
        now: datetime,
        staging_key: OpaqueStorageKey,
    ) -> tuple[UploadInfo, bool]:
        """Create/replay an authorized session before any staging bytes exist."""

        if command.expected_size > self._limits.max_object_bytes:
            raise ValueError("expected_size exceeds vault limit")
        if not self._repository.authorize_target(principal, command.recording_id):
            raise VaultNotFoundError()
        return self._repository.create_or_replay(
            principal, command, staging_key, now + self._ttl, self._limits
        )

    def append(
        self,
        principal: VaultPrincipal,
        upload_session_id: UUID,
        *,
        offset: int,
        chunk_index: int,
        payload: bytes,
        payload_sha256: Sha256Digest,
    ) -> ChunkWriteResult:
        """Durably append bytes, then persist exactly one matching receipt."""

        info = self._repository.get_owned_for_update(principal, upload_session_id)
        if info.state != "OPEN":
            raise UploadStateError()
        if offset != info.received_size:
            # A duplicate retry verifies the durable receipt without storage access.
            return self._repository.record_chunk(
                principal,
                upload_session_id,
                offset=offset,
                chunk_index=chunk_index,
                byte_size=len(payload),
                sha256=payload_sha256,
            )
        if len(payload) > info.chunk_size or info.received_size + len(payload) > info.expected_size:
            raise UploadStateError()
        key = self._repository.staging_key_for_owned(principal, upload_session_id)
        if self._chunk_writer is None:
            raise ResourceAdmissionError("capability_missing")
        self._chunk_writer.append_reconciled_chunk(
            key,
            committed_size=info.received_size,
            expected_size=info.expected_size,
            offset=offset,
            payload=payload,
            payload_sha256=payload_sha256,
        )
        return self._repository.record_chunk(
            principal,
            upload_session_id,
            offset=offset,
            chunk_index=chunk_index,
            byte_size=len(payload),
            sha256=payload_sha256,
        )

    def append_bridge_batch(
        self,
        principal: VaultPrincipal,
        info: UploadInfo,
        *,
        offset: int,
        chunk_index: int,
        payload: bytes,
        payload_sha256: Sha256Digest,
    ) -> ChunkWriteResult:
        """One locked local write, with the original per-chunk durable receipts.

        The caller holds the upload row throughout and commits all receipts under
        one live execution fence. A rollback leaves only an uncommitted file tail,
        reconciled to received_size by the next admitted writer.
        """
        size = info.chunk_size
        if (
            info.state != "OPEN"
            or size < 1
            or offset != info.received_size
            or offset % size
            or chunk_index != offset // size
            or not size < len(payload) <= size * BRIDGE_BATCH_CHUNKS
            or offset + len(payload) > info.expected_size
            or (len(payload) % size and offset + len(payload) != info.expected_size)
        ):
            raise UploadStateError()
        if self._chunk_writer is None:
            raise ResourceAdmissionError("capability_missing")
        upload_id = info.upload_session_id
        key = self._repository.staging_key_for_owned(principal, upload_id)
        written = self._chunk_writer.append_reconciled_chunk(
            key,
            committed_size=offset,
            expected_size=info.expected_size,
            offset=offset,
            payload=payload,
            payload_sha256=payload_sha256,
        )
        if written.next_offset != offset + len(payload) or written.idempotent:
            raise UploadStateError()
        for index, start in enumerate(range(0, len(payload), size)):
            part = memoryview(payload)[start : start + size]
            receipt = self._repository.record_chunk(
                principal,
                upload_id,
                offset=offset + start,
                chunk_index=chunk_index + index,
                byte_size=len(part),
                sha256=Sha256Digest(hashlib.sha256(part).digest()),
            )
            if receipt.idempotent or receipt.next_offset != offset + start + len(part):
                raise UploadStateError()
        return written

    def complete(self, principal: VaultPrincipal, upload_session_id: UUID) -> UploadInfo:
        """Seal a fully received upload and enqueue the unique ingest job."""

        info = self._repository.get_owned_for_update(principal, upload_session_id)
        if info.state in {"SEALED", "PROCESSING", "COMMIT_PREPARED", "COMMITTED", "REUSED"}:
            return info
        if info.state != "OPEN" or info.received_size != info.expected_size:
            raise UploadStateError()
        return self._repository.seal_and_enqueue(principal, upload_session_id)

    def expire_if_due(
        self, principal: VaultPrincipal, upload_session_id: UUID, *, now: datetime
    ) -> tuple[UploadInfo, OpaqueStorageKey] | None:
        """Persist an OPEN session's terminal expiry before callers report a conflict."""

        info = self._repository.get_owned_for_update(principal, upload_session_id)
        if info.state == "OPEN" and info.expires_at <= now:
            return self._repository.expire_open(principal, upload_session_id)
        return None

    def status(self, principal: VaultPrincipal, upload_session_id: UUID) -> UploadInfo:
        """Return owner-scoped state without exposing cross-owner existence."""

        return self._repository.get_owned_for_update(principal, upload_session_id)

    def cancel(self, principal: VaultPrincipal, upload_session_id: UUID) -> None:
        """Cancel only a still-owned, non-terminal upload."""

        self._repository.cancel(principal, upload_session_id)


__all__ = (
    "CreateUploadCommand",
    "UploadConflictError",
    "UploadInfo",
    "UploadRepository",
    "UploadStateError",
    "VaultCapacityError",
    "VaultNotFoundError",
    "VaultPrincipal",
    "VaultUploadService",
)
