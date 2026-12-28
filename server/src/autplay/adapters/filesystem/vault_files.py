"""Shared Vault layout, safe descriptors and checked immutable range reads."""

from __future__ import annotations

import os
import stat
from collections.abc import Callable, Iterator
from datetime import UTC, datetime
from pathlib import Path

from autplay.domain.vault_rules import (
    StagedFileNotFoundError,
    StorageOperationError,
    StorageSafetyError,
)


class _FileRangeReader:
    """Private descriptor-backed range iterator which closes on cancellation."""

    def __init__(
        self,
        descriptor: int,
        *,
        length: int,
        block_size: int,
        cancelled: Callable[[], bool] | None,
    ) -> None:
        self._descriptor = descriptor
        self._remaining = length
        self._block_size = block_size
        self._cancelled = cancelled
        self._closed = False

    def fileno(self) -> int:
        """Lend the already verified file to a local decoder until close()."""
        if self._closed:
            raise ValueError("closed Vault reader")
        return self._descriptor

    def __iter__(self) -> Iterator[bytes]:
        try:
            while self._remaining > 0:
                if self._cancelled is not None and self._cancelled():
                    return
                payload = os.read(self._descriptor, min(self._remaining, self._block_size))
                if not payload:
                    raise StorageSafetyError()
                self._remaining -= len(payload)
                yield payload
        finally:
            self.close()

    def close(self) -> None:
        """Close exactly once, including after a client-disconnect cancellation."""

        if not self._closed:
            os.close(self._descriptor)
            self._closed = True


class VaultFiles:
    """Common filesystem checks. The stream process only opens a provisioned layout."""

    _STAGING = "staging"
    _OBJECTS = "objects"
    _QUARANTINE = "quarantine"
    _BINARY = getattr(os, "O_BINARY", 0)

    def __init__(self, root: Path) -> None:
        self._open_layout(root, initialize=False)

    def _open_layout(self, root: Path, *, initialize: bool) -> None:
        self._root = root.resolve(strict=False)
        try:
            if initialize:
                self._root.mkdir(mode=0o700, parents=True, exist_ok=True)
            self._require_directory(self._root)
            for name in (self._STAGING, self._OBJECTS, self._QUARANTINE):
                directory = self._root / name
                if initialize:
                    directory.mkdir(mode=0o700, exist_ok=True)
                self._require_directory(directory)
            if (
                os.stat(self._root / self._STAGING).st_dev
                != os.stat(self._root / self._OBJECTS).st_dev
            ):
                raise StorageSafetyError()
        except OSError as error:
            raise StorageOperationError() from error

    def _cas_path(self, key: str) -> Path:
        if len(key) != 64 or any(character not in "0123456789abcdef" for character in key):
            raise StorageSafetyError()
        return self._root / self._OBJECTS / key[:2] / key[2:4] / key

    def _open_regular(self, path: Path, *, missing_as_staged: bool, writable: bool) -> int:
        self._assert_safe_file(path, missing_as_staged=missing_as_staged)
        flags = os.O_RDWR if writable else os.O_RDONLY
        nofollow = getattr(os, "O_NOFOLLOW", 0)
        try:
            descriptor = os.open(path, flags | nofollow | self._BINARY)
        except FileNotFoundError as error:
            if missing_as_staged:
                raise StagedFileNotFoundError() from error
            raise StorageSafetyError() from error
        except OSError as error:
            raise StorageOperationError() from error
        try:
            if not stat.S_ISREG(os.fstat(descriptor).st_mode):
                raise StorageSafetyError()
            return descriptor
        except BaseException:
            os.close(descriptor)
            raise

    def _assert_safe_file(self, path: Path, *, missing_as_staged: bool) -> None:
        self._require_safe_ancestors(path.parent)
        try:
            observed = os.lstat(path)
        except FileNotFoundError as error:
            if missing_as_staged:
                raise StagedFileNotFoundError() from error
            raise StorageSafetyError() from error
        except OSError as error:
            raise StorageOperationError() from error
        if not stat.S_ISREG(observed.st_mode) or self._is_reparse(observed):
            raise StorageSafetyError()

    def _require_safe_ancestors(self, directory: Path) -> None:
        try:
            directory.relative_to(self._root)
        except ValueError as error:
            raise StorageSafetyError() from error
        current = self._root
        self._require_directory(current)
        for part in directory.relative_to(self._root).parts:
            current = current / part
            self._require_directory(current)

    @staticmethod
    def _require_directory(path: Path) -> None:
        try:
            observed = os.lstat(path)
        except OSError as error:
            raise StorageSafetyError() from error
        if not stat.S_ISDIR(observed.st_mode) or VaultFiles._is_reparse(observed):
            raise StorageSafetyError()

    @staticmethod
    def _is_reparse(observed: os.stat_result) -> bool:
        return bool(
            getattr(observed, "st_file_attributes", 0)
            & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400)
        )

    def _open_verified_range(
        self,
        key: str,
        start: int,
        end: int,
        *,
        block_bytes: int,
        expected_size: int,
        verified_at: datetime,
        cancelled: Callable[[], bool] | None = None,
    ) -> _FileRangeReader:
        """Use the same descriptor, replica proof and pull limits on both read paths."""

        path = self._cas_path(key)
        descriptor = self._open_regular(path, missing_as_staged=False, writable=False)
        try:
            observed = os.fstat(descriptor)
            if verified_at.tzinfo is None or expected_size < 1:
                raise StorageSafetyError()
            verified_utc = verified_at.astimezone(UTC)
            verified_ns = (
                int(verified_utc.timestamp()) * 1_000_000_000 + verified_utc.microsecond * 1_000
            )
            if (
                observed.st_size != expected_size
                or end >= observed.st_size
                or observed.st_mtime_ns > verified_ns
                or (os.name != "nt" and observed.st_mode & 0o222)
            ):
                raise StorageSafetyError()
            os.lseek(descriptor, start, os.SEEK_SET)
            return _FileRangeReader(
                descriptor,
                length=end - start + 1,
                block_size=block_bytes,
                cancelled=cancelled,
            )
        except OSError, StorageSafetyError:
            os.close(descriptor)
            raise
