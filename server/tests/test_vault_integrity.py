"""Use real temporary CAS files. Never consult configured Vault directories."""

import hashlib
import os
from pathlib import Path
from uuid import uuid4

import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.filesystem.vault_integrity import FilesystemVaultIntegrity
from autplay.domain.jobs import JobCancellationRequested
from autplay.domain.vault import OpaqueStorageKey, Sha256Digest, VaultLimits

_DATA = b"bounded immutable synthetic replica"
_SHA = hashlib.sha256(_DATA).digest()
_SIZE = len(_DATA)


def _cas(root: Path) -> Path:
    key = _SHA.hex()
    return root / "objects" / key[:2] / key[2:4] / key


def _seed(root: Path) -> None:
    storage = FilesystemVaultStorage(root)
    key = OpaqueStorageKey(uuid4().hex)
    storage.create_staging(key)
    storage.write_chunk(key, offset=0, payload=_DATA, payload_sha256=Sha256Digest(_SHA))
    storage.commit_staging(key, storage.verify_staging(key))
    storage.cleanup_staging(key)


def test_missing_mount_and_replaced_namespace_are_not_missing_replicas(tmp_path: Path) -> None:
    primary = tmp_path / "primary"
    storage = FilesystemVaultIntegrity(primary)
    assert storage.verify(_SHA, _SIZE) == "UNAVAILABLE"
    assert not primary.exists()
    FilesystemVaultStorage(primary)
    assert storage.verify(_SHA, _SIZE) == "MISSING"
    (primary / "objects").rename(primary / "disconnected")
    (primary / "objects").mkdir()
    assert storage.verify(_SHA, _SIZE) == "UNAVAILABLE"


def test_restore_uses_exact_sha_size_and_preserves_existing_cas(tmp_path: Path) -> None:
    primary, backup = tmp_path / "primary", tmp_path / "backup"
    FilesystemVaultStorage(primary)
    _seed(backup)
    storage = FilesystemVaultIntegrity(
        primary,
        replica_root=backup,
        limits=VaultLimits(max_object_bytes=1024, max_chunk_bytes=7, io_block_bytes=10),
    )
    assert storage.verify(_SHA, _SIZE) == "MISSING"
    assert storage.restore(_SHA, _SIZE, uuid4()) == "RESTORED"
    assert storage.verify(_SHA, _SIZE) == "HEALTHY"
    assert storage.verify(_SHA, _SIZE + 1) == "CORRUPT"
    assert not _cas(primary).samefile(_cas(backup))
    assert storage.restore(_SHA, _SIZE, uuid4()) == "CHANGED"
    _cas(primary).chmod(0o600)
    _cas(primary).write_bytes(b"x" * _SIZE)
    assert storage.verify(_SHA, _SIZE) == "CORRUPT"
    assert storage.restore(_SHA, _SIZE, uuid4()) == "CORRUPT"
    assert _cas(primary).read_bytes() == b"x" * _SIZE
    assert _cas(backup).read_bytes() == _DATA
    assert not list((primary / "staging").iterdir())


def test_invalid_replica_or_capacity_never_publishes(tmp_path: Path) -> None:
    primary, backup = tmp_path / "primary", tmp_path / "backup"
    FilesystemVaultStorage(primary)
    _seed(backup)
    constrained = FilesystemVaultIntegrity(primary, replica_root=backup, reserve_bytes=2**62)
    assert constrained.restore(_SHA, _SIZE, uuid4()) == "CAPACITY_LOW"
    storage = FilesystemVaultIntegrity(primary, replica_root=backup)
    _cas(backup).chmod(0o600)
    _cas(backup).write_bytes(b"a" * _SIZE)
    assert storage.restore(_SHA, _SIZE, uuid4()) == "REPLICA_UNAVAILABLE"
    assert (
        FilesystemVaultIntegrity(primary).restore(_SHA, _SIZE, uuid4())
        == "REPLICA_ROOT_UNAVAILABLE"
    )
    assert storage.verify(_SHA, _SIZE) == "MISSING"
    assert not list((primary / "staging").iterdir())


def test_missing_source_file_differs_from_disconnected_or_unreadable_source(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    primary, backup = tmp_path / "live", tmp_path / "second"
    FilesystemVaultStorage(primary)
    storage = FilesystemVaultIntegrity(primary, replica_root=backup)
    assert storage.restore(_SHA, _SIZE, uuid4()) == "REPLICA_ROOT_UNAVAILABLE"
    FilesystemVaultStorage(backup)
    assert storage.restore(_SHA, _SIZE, uuid4()) == "REPLICA_UNAVAILABLE"
    _seed(backup)

    def deny(_fd: int, _amount: int) -> bytes:
        raise PermissionError()

    with monkeypatch.context() as patch:
        patch.setattr(os, "read", deny)
        assert storage.restore(_SHA, _SIZE, uuid4()) == "REPLICA_ROOT_UNAVAILABLE"
    with monkeypatch.context() as patch:

        def disconnected(*_args: object, **_kwargs: object) -> None:
            raise PermissionError()

        patch.setattr(FilesystemVaultStorage, "open_range", disconnected)
        assert storage.restore(_SHA, _SIZE, uuid4()) == "REPLICA_ROOT_UNAVAILABLE"
        assert not list((primary / "staging").iterdir())
    (backup / "objects").rename(backup / "offline")
    (backup / "objects").mkdir()
    assert storage.restore(_SHA, _SIZE, uuid4()) == "REPLICA_ROOT_UNAVAILABLE"
    assert not _cas(primary).exists()


def test_last_guard_can_cancel_and_cannot_replace_a_concurrent_publication(tmp_path: Path) -> None:
    primary, backup = tmp_path / "primary", tmp_path / "backup"
    FilesystemVaultStorage(primary)
    _seed(backup)
    unrelated = primary / "staging" / "active-upload"
    unrelated.write_bytes(b"untouched")
    calls = []

    def cancel() -> None:
        calls.append("cancel")
        raise JobCancellationRequested()

    def concurrent() -> None:
        calls.append("publish")
        _cas(primary).parent.mkdir(parents=True)
        _cas(primary).write_bytes(b"concurrent")

    storage = FilesystemVaultIntegrity(primary, replica_root=backup, before_publish=cancel)
    with pytest.raises(JobCancellationRequested):
        storage.restore(_SHA, _SIZE, uuid4())
    assert storage.verify(_SHA, _SIZE) == "MISSING"
    storage = FilesystemVaultIntegrity(primary, replica_root=backup, before_publish=concurrent)
    assert storage.restore(_SHA, _SIZE, uuid4()) == "CHANGED"
    assert calls == ["cancel", "publish"]
    assert _cas(primary).read_bytes() == b"concurrent"
    assert list((primary / "staging").iterdir()) == [unrelated]
    assert unrelated.read_bytes() == b"untouched"


def test_read_failure_and_special_paths_are_not_classified_as_absent(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _seed(tmp_path)
    storage = FilesystemVaultIntegrity(tmp_path)

    def fail(_fd: int, _amount: int) -> bytes:
        raise PermissionError()

    with monkeypatch.context() as patch:
        patch.setattr(os, "read", fail)
        assert storage.verify(_SHA, _SIZE) == "UNAVAILABLE"
    target = _cas(tmp_path)
    target.rename(target.with_name("unrelated"))
    target.mkdir()
    assert storage.verify(_SHA, _SIZE) == "UNAVAILABLE"
    assert target.is_dir()


@pytest.mark.skipif(os.name == "nt", reason="symlinks require Windows developer privileges")
def test_shard_symlink_never_grants_read_or_write(tmp_path: Path) -> None:
    primary, backup = tmp_path / "primary", tmp_path / "backup"
    FilesystemVaultStorage(primary)
    _seed(backup)
    shard = _SHA.hex()[:2]
    (primary / "objects" / shard).symlink_to(backup / "objects" / shard, target_is_directory=True)
    storage = FilesystemVaultIntegrity(primary, replica_root=backup)
    assert storage.verify(_SHA, _SIZE) == "UNAVAILABLE"
    assert storage.restore(_SHA, _SIZE, uuid4()) == "UNAVAILABLE"
    assert _cas(backup).read_bytes() == _DATA
