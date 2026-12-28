"""Shared Vault checks for value objects and the isolated stream reader."""

from __future__ import annotations

import re

# Local acquisition only. HTTP requests, pipe frames and database receipts keep
# their per-chunk limits. This bounds the lifetime and memory of one admitted GO.
BRIDGE_BATCH_CHUNKS = 8

_OPAQUE_KEY = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,199}\Z")


class VaultError(RuntimeError):
    """Base class for expected Vault failures safe to map to API errors."""

    code: str = "vault_error"

    def __init__(self) -> None:
        super().__init__(self.code)


class InvalidStorageKeyError(VaultError):
    code = "invalid_storage_key"


class StorageSafetyError(VaultError):
    code = "vault_storage_unsafe"


class StorageOperationError(VaultError):
    code = "vault_storage_unavailable"


class StagedFileNotFoundError(VaultError):
    code = "staged_file_not_found"


def check_storage_key(value: str) -> None:
    if _OPAQUE_KEY.fullmatch(value) is None:
        raise InvalidStorageKeyError()


def check_limits(
    max_object_bytes: int, max_chunk_bytes: int, max_chunks: int, io_block_bytes: int
) -> None:
    if min(max_object_bytes, max_chunk_bytes, max_chunks, io_block_bytes) < 1:
        raise ValueError("Vault limits must be positive")
    if max_chunk_bytes > max_object_bytes:
        raise ValueError("chunk limit cannot exceed object limit")


def check_range(start: int, end: int) -> None:
    if start < 0 or end < start:
        raise ValueError("invalid inclusive byte range")
