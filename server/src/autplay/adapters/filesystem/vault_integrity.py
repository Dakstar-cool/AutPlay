"""Verify immutable local CAS objects and publish missing ones without replacement."""

from __future__ import annotations

import errno
import hashlib
import os
import time
from collections.abc import Callable, Generator
from contextlib import closing
from datetime import UTC, datetime
from pathlib import Path
from typing import Literal
from uuid import UUID, uuid4

from autplay.domain.vault import (
    ByteRange,
    ImmutableObjectConflictError,
    OpaqueStorageKey,
    Sha256Digest,
    StorageOperationError,
    VaultLimits,
    VerifiedStagedFile,
)
from autplay.domain.vault_rules import VaultError

from .ingest_storage import ExistingIngestStorage
from .provider_staging import FilesystemProviderStorage

type VaultOutcome = Literal[
    "HEALTHY",
    "MISSING",
    "CORRUPT",
    "UNAVAILABLE",
    "RESTORED",
    "CAPACITY_LOW",
    "REPLICA_UNAVAILABLE",
    "REPLICA_ROOT_UNAVAILABLE",
    "CHANGED",
]


class _SourceUnavailable(VaultError):
    """Distinguish a failed source read from a failed staging write."""


class _Volume(ExistingIngestStorage):
    """Keep the original mount identities and refuse traversal through links."""

    publication_guard: Callable[[VerifiedStagedFile], None] | None = None

    def verify_staging(self, key: OpaqueStorageKey) -> VerifiedStagedFile:
        # commit_staging may spend minutes hashing before its no-replace link.
        # Request the final lease check after that read, not before it.
        actual = super().verify_staging(key)
        if self.publication_guard is not None:
            self.publication_guard(actual)
        return actual

    def observe(self, key: OpaqueStorageKey) -> os.stat_result | None:
        self.check_namespace()
        path = self._object_path(key)
        for directory in (path.parent.parent, path.parent):
            if FilesystemProviderStorage._stat(directory, directory=True) is None:
                return None
        return FilesystemProviderStorage._stat(path, directory=False)

    def read_source(self, key: OpaqueStorageKey, size: int) -> Generator[bytes]:
        try:
            with closing(
                self.open_range(
                    key, ByteRange(0, size - 1), expected_size=size, verified_at=datetime.now(UTC)
                )
            ) as reader:
                yield from reader
            self.check_namespace()
        except (OSError, VaultError) as error:
            raise _SourceUnavailable() from error

    def inspect(self, expected: VerifiedStagedFile) -> VaultOutcome:
        key = OpaqueStorageKey(expected.sha256.hex)
        before = self.observe(key)
        if before is None:
            return "MISSING" if self.observe(key) is None else "CHANGED"
        matches = before.st_size == expected.byte_size and self.verify_object(key) == expected
        after = self.observe(key)
        if (
            after is None
            or not os.path.samestat(before, after)
            or before.st_size != after.st_size
            or before.st_mtime_ns != after.st_mtime_ns
            or before.st_ctime_ns != after.st_ctime_ns
        ):
            return "CHANGED"
        if not matches:
            return "CORRUPT"
        # The stream reader also requires immutable mode and a valid mtime proof.
        if (os.name != "nt" and after.st_mode & 0o222) or after.st_mtime_ns > time.time_ns():
            return "UNAVAILABLE"
        return "HEALTHY"


def _failure(error: BaseException) -> VaultOutcome:
    cause: BaseException | None = error
    while cause is not None:
        if isinstance(cause, OSError) and cause.errno in {
            errno.ENOSPC,
            getattr(errno, "EDQUOT", -1),
        }:
            return "CAPACITY_LOW"
        cause = cause.__cause__
    return "UNAVAILABLE"


class FilesystemVaultIntegrity:
    """Only trusted, pre-provisioned roots are accepted. No storage keys come from the UI."""

    def __init__(
        self,
        root: Path,
        *,
        replica_root: Path | None = None,
        reserve_bytes: int = 0,
        limits: VaultLimits | None = None,
        before_publish: Callable[[], None] | None = None,
    ) -> None:
        if reserve_bytes < 0:
            raise ValueError("vault.reserve_invalid")
        self._root = root
        self._replica = replica_root
        self._reserve = reserve_bytes
        self._limits = limits or VaultLimits()
        self._before_publish = before_publish
        self._primary: _Volume | None = None
        self._source: _Volume | None = None

    def _open(self) -> _Volume:
        if self._primary is None:
            self._primary = _Volume(self._root, limits=self._limits)
        self._primary.check_namespace()
        return self._primary

    def verify(self, sha256: bytes, byte_size: int) -> VaultOutcome:
        if not 0 < byte_size <= self._limits.max_object_bytes:
            return "UNAVAILABLE"
        expected = VerifiedStagedFile(byte_size, Sha256Digest(sha256))
        try:
            return self._open().inspect(expected)
        except (OSError, VaultError) as error:
            return _failure(error)

    def restore(self, sha256: bytes, byte_size: int, operation_id: UUID) -> VaultOutcome:
        if self._replica is None or not 0 < byte_size <= self._limits.max_object_bytes:
            return "REPLICA_ROOT_UNAVAILABLE"
        expected = VerifiedStagedFile(byte_size, Sha256Digest(sha256))
        try:
            primary = self._open()
            status = primary.inspect(expected)
            if status != "MISSING":
                return "CHANGED" if status == "HEALTHY" else status
            if primary.available_bytes() < byte_size + self._reserve:
                return "CAPACITY_LOW"
            try:
                if self._source is None:
                    if (
                        self._root.is_relative_to(self._replica)
                        or self._replica.is_relative_to(self._root)
                        or (self._root / "objects").samefile(self._replica / "objects")
                    ):
                        return "REPLICA_ROOT_UNAVAILABLE"
                    self._source = _Volume(self._replica, limits=self._limits)
                replica = self._source
                source_status = replica.inspect(expected)
                if source_status in {"MISSING", "CORRUPT"}:
                    return "REPLICA_UNAVAILABLE"
                if source_status == "CHANGED":
                    return "CHANGED"
                if source_status != "HEALTHY":
                    return "REPLICA_ROOT_UNAVAILABLE"
            except OSError, VaultError:
                return "REPLICA_ROOT_UNAVAILABLE"
            return self._publish(primary, replica, operation_id, expected)
        except _SourceUnavailable:
            return "REPLICA_ROOT_UNAVAILABLE"
        except ImmutableObjectConflictError:
            return "CHANGED"
        except (OSError, VaultError) as error:
            return _failure(error)

    def _publish(
        self,
        primary: _Volume,
        replica: _Volume,
        operation_id: UUID,
        expected: VerifiedStagedFile,
    ) -> VaultOutcome:
        key = OpaqueStorageKey(expected.sha256.hex)
        # Every attempt owns only its new, exclusively created staging inode.
        staging = OpaqueStorageKey(f"restore-{operation_id.hex}-{uuid4().hex}")
        primary.create_staging(staging)
        path = self._root / "staging" / staging.value
        original = FilesystemProviderStorage._stat(path, directory=False)
        if original is None:
            raise StorageOperationError()

        def require_owned() -> None:
            primary.check_namespace()
            current = FilesystemProviderStorage._stat(path, directory=False)
            if current is None or not os.path.samestat(original, current):
                raise StorageOperationError()

        try:
            with closing(replica.read_source(key, expected.byte_size)) as reader:
                offset = 0
                for block in reader:
                    for start in range(0, len(block), self._limits.max_chunk_bytes):
                        require_owned()
                        chunk = block[start : start + self._limits.max_chunk_bytes]
                        if primary.available_bytes() < self._reserve + len(chunk):
                            return "CAPACITY_LOW"
                        primary.write_chunk(
                            staging,
                            offset=offset,
                            payload=chunk,
                            payload_sha256=Sha256Digest(hashlib.sha256(chunk).digest()),
                        )
                        offset += len(chunk)

            def authorize(actual: VerifiedStagedFile) -> None:
                require_owned()
                try:
                    replica.check_namespace()
                except (OSError, VaultError) as error:
                    raise _SourceUnavailable() from error
                if actual != expected:
                    raise ImmutableObjectConflictError()
                if self._before_publish is not None:
                    self._before_publish()
                require_owned()
                if primary.observe(key) is not None:
                    raise ImmutableObjectConflictError()

            primary.publication_guard = authorize
            # commit_staging hashes the staged bytes again and links without replacement.
            if primary.commit_staging(staging, expected).already_present:
                return "CHANGED"
            return "RESTORED" if primary.inspect(expected) == "HEALTHY" else "UNAVAILABLE"
        finally:
            primary.publication_guard = None
            require_owned()
            primary.cleanup_staging(staging)
