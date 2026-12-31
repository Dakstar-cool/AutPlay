"""Verify a backup by actually restoring and reading it in a fresh filesystem Vault."""

import hashlib
import os
import re
import stat
from contextlib import closing
from datetime import UTC, datetime
from pathlib import Path
from tempfile import TemporaryDirectory

from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.domain.vault import (
    ByteRange,
    OpaqueStorageKey,
    Sha256Digest,
    VaultLimits,
    VerifiedStagedFile,
)
from autplay.domain.vault_rules import VaultError


def _restore(root: Path, digest: str, destination: Path) -> None:
    if not re.fullmatch("[0-9a-f]{64}", digest):
        raise ValueError("invalid_digest")
    backups = root / "backups"
    source = backups / digest
    directory = backups.lstat()
    reparse = getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400)
    if not stat.S_ISDIR(directory.st_mode) or getattr(directory, "st_file_attributes", 0) & reparse:
        raise ValueError("unsafe_backup")
    info = source.lstat()
    limits = VaultLimits()
    if (
        not stat.S_ISREG(info.st_mode)
        or getattr(info, "st_file_attributes", 0) & reparse
        or info.st_nlink != 1
        or not 0 < info.st_size <= limits.max_object_bytes
        or destination.resolve().is_relative_to(root.resolve())
    ):
        raise ValueError("unsafe_backup")
    with source.open("rb") as stream:
        if not os.path.samestat(info, os.fstat(stream.fileno())):
            raise ValueError("backup_changed")
        # Never initialize or attach an existing destination, including an empty one.
        destination.mkdir(mode=0o700)
        storage = FilesystemVaultStorage(destination, limits=limits)
        key = OpaqueStorageKey(digest)
        storage.create_staging(key)
        try:
            size = 0
            while payload := stream.read(limits.max_chunk_bytes):
                size = storage.write_chunk(
                    key,
                    offset=size,
                    payload=payload,
                    payload_sha256=Sha256Digest(hashlib.sha256(payload).digest()),
                ).next_offset
            expected = VerifiedStagedFile(info.st_size, Sha256Digest(bytes.fromhex(digest)))
            storage.commit_staging(key, expected)
        finally:
            storage.cleanup_staging(key)
    # The Vault has validated staging. Read the independently published CAS file too.
    restored = hashlib.sha256()
    reader = storage.open_range(
        key,
        ByteRange(0, info.st_size - 1),
        expected_size=info.st_size,
        verified_at=datetime.now(UTC),
    )
    with closing(reader):
        for block in reader:
            restored.update(block)
    if restored.hexdigest() != digest:
        raise ValueError("backup_changed")


def restore_backup(root: Path, digest: str, destination: Path) -> bool:
    """Keep the restored Vault in a new private directory for operator inspection."""
    try:
        _restore(root, digest, destination)
    except OSError, ValueError, VaultError:
        return False
    return True


def verify_backup(root: Path, digest: str) -> bool:
    """A missing, unsafe, corrupt or untestable backup cannot earn a verified status."""
    try:
        with TemporaryDirectory(prefix="autplay-restore-") as directory:
            return restore_backup(root, digest, Path(directory) / "vault")
    except OSError:
        return False
