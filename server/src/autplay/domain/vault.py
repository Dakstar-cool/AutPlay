"""Pure values and stable failures for the P06 Vault boundary."""

from __future__ import annotations

from dataclasses import dataclass

from .vault_rules import (
    InvalidStorageKeyError,
    StagedFileNotFoundError,
    StorageOperationError,
    StorageSafetyError,
    VaultError,
    check_limits,
    check_range,
    check_storage_key,
)


class UploadOffsetError(VaultError):
    code = "upload_offset_mismatch"


class ChunkIntegrityError(VaultError):
    code = "upload_chunk_hash_mismatch"


class UploadLimitError(VaultError):
    code = "upload_limit_exceeded"


class VaultCapacityError(VaultError):
    """The configured free-space reserve would be violated by an upload."""

    code = "vault_capacity_low"


class ImmutableObjectConflictError(VaultError):
    code = "immutable_object_conflict"


class MediaValidationError(VaultError):
    code = "media_validation_failed"


class NonTrackLabelError(MediaValidationError):
    code = "non_track_label"


class MediaToolTimeoutError(MediaValidationError):
    code = "media_tool_timeout"


class MediaToolOutputError(MediaValidationError):
    code = "media_tool_output_invalid"


@dataclass(frozen=True, slots=True)
class OpaqueStorageKey:
    """Generated server storage key; it is deliberately not a user path."""

    value: str

    def __post_init__(self) -> None:
        check_storage_key(self.value)


@dataclass(frozen=True, slots=True)
class Sha256Digest:
    """Exactly one SHA-256 digest."""

    value: bytes

    def __post_init__(self) -> None:
        if len(self.value) != 32:
            raise ValueError("SHA-256 digests must contain 32 bytes")

    @property
    def hex(self) -> str:
        """Return the canonical lowercase hexadecimal encoding."""

        return self.value.hex()


@dataclass(frozen=True, slots=True)
class VaultLimits:
    """Resource bounds applied before untrusted uploaded bytes reach media tools."""

    max_object_bytes: int = 4 * 1024 * 1024 * 1024
    max_chunk_bytes: int = 1024 * 1024
    max_chunks: int = 4096
    io_block_bytes: int = 128 * 1024

    def __post_init__(self) -> None:
        check_limits(
            self.max_object_bytes, self.max_chunk_bytes, self.max_chunks, self.io_block_bytes
        )


@dataclass(frozen=True, slots=True)
class ChunkWriteResult:
    """The durable result of one resumable chunk attempt."""

    next_offset: int
    idempotent: bool


@dataclass(frozen=True, slots=True)
class VerifiedStagedFile:
    """Exact bytes observed while streaming a safe regular staging file."""

    byte_size: int
    sha256: Sha256Digest


@dataclass(frozen=True, slots=True)
class CommitResult:
    """The immutable object key selected by a commit attempt."""

    storage_key: OpaqueStorageKey
    already_present: bool


@dataclass(frozen=True, slots=True)
class ByteRange:
    """Inclusive byte range with a caller-validated total length."""

    start: int
    end: int

    def __post_init__(self) -> None:
        check_range(self.start, self.end)

    @property
    def length(self) -> int:
        """Return the number of bytes in this inclusive range."""

        return self.end - self.start + 1


@dataclass(frozen=True, slots=True)
class VaultInventory:
    """Safe, key-only filesystem reconciliation snapshot."""

    staging_keys: tuple[OpaqueStorageKey, ...]
    object_keys: tuple[OpaqueStorageKey, ...]
    quarantine_keys: tuple[OpaqueStorageKey, ...]


@dataclass(frozen=True, slots=True)
class AudioTechnicalMetadata:
    """Bounded metadata extracted by ffprobe after a successful decode check."""

    codec: str
    container: str
    sample_rate_hz: int
    channels: int
    duration_ms: int
    bitrate_bps: int | None
    bit_depth: int | None


@dataclass(frozen=True, slots=True)
class ChromaprintEvidence:
    """Versioned fingerprint evidence, never a Recording identity assertion."""

    algorithm: str
    algorithm_version: str
    duration_ms: int
    payload: bytes


__all__ = (
    "AudioTechnicalMetadata",
    "ByteRange",
    "ChromaprintEvidence",
    "ChunkIntegrityError",
    "ChunkWriteResult",
    "CommitResult",
    "ImmutableObjectConflictError",
    "InvalidStorageKeyError",
    "MediaToolOutputError",
    "MediaToolTimeoutError",
    "MediaValidationError",
    "OpaqueStorageKey",
    "Sha256Digest",
    "StagedFileNotFoundError",
    "StorageOperationError",
    "StorageSafetyError",
    "UploadLimitError",
    "UploadOffsetError",
    "VaultCapacityError",
    "VaultError",
    "VaultInventory",
    "VaultLimits",
    "VerifiedStagedFile",
)
