"""Verify catalog changes and authority fences on isolated synthetic Vault rows."""

import hashlib
from collections.abc import Callable, Iterator
from datetime import UTC, datetime
from pathlib import Path
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.postgresql.admin_views import PostgreSqlAdminViews
from autplay.adapters.postgresql.models.vault import VaultObjectRow, VaultReplicaRow
from autplay.application.vault_integrity import (
    VaultAction,
    VaultIntegrityPort,
    VaultIntegrityService,
    VaultProgress,
)
from autplay.domain.admin_views import AdminVaultStatus
from autplay.domain.auth import AccountRole
from autplay.domain.jobs import JobCancellationRequested, TerminalJobError
from autplay.domain.vault import OpaqueStorageKey, Sha256Digest
from autplay.domain.web_admin import WebActor
from sqlalchemy import create_engine, select
from sqlalchemy.orm import Session, sessionmaker


@pytest.fixture
def sessions(database_url: str) -> Iterator[sessionmaker[Session]]:
    engine = create_engine(database_url)
    try:
        yield sessionmaker(engine, expire_on_commit=False)
    finally:
        engine.dispose()


def _insert(
    sessions: sessionmaker[Session],
    data: bytes,
    status: str | None = "AVAILABLE",
    *,
    backend: str = "LOCAL_FILESYSTEM",
    object_id: UUID | None = None,
) -> UUID:
    digest, now = hashlib.sha256(data).digest(), datetime.now(UTC)
    with sessions.begin() as session:
        obj = VaultObjectRow(
            sha256=digest,
            byte_size=len(data),
            detected_mime_type="audio/flac",
            commit_status="COMMITTED",
            committed_at=now,
        )
        if object_id is not None:
            obj.vault_object_id = object_id
        session.add(obj)
        session.flush()
        if status:
            session.add(
                VaultReplicaRow(
                    vault_object_id=obj.vault_object_id,
                    storage_backend=backend,
                    storage_key=digest.hex(),
                    replica_status=status,
                    verified_at=now if status == "AVAILABLE" else None,
                )
            )
        return obj.vault_object_id


def _publish(root: Path, data: bytes) -> None:
    storage = FilesystemVaultStorage(root)
    key = OpaqueStorageKey(uuid4().hex)
    storage.create_staging(key)
    storage.write_chunk(
        key, offset=0, payload=data, payload_sha256=Sha256Digest(hashlib.sha256(data).digest())
    )
    storage.commit_staging(key, storage.verify_staging(key))
    storage.cleanup_staging(key)


def _read(sessions: sessionmaker[Session], object_id: UUID) -> tuple[str | None, str | None, bool]:
    with sessions() as session:
        obj = session.get(VaultObjectRow, object_id)
        assert obj is not None
        replica = session.scalar(
            select(VaultReplicaRow).where(VaultReplicaRow.vault_object_id == object_id)
        )
        return (
            obj.verification_error,
            replica.replica_status if replica else None,
            bool(replica and replica.verified_at),
        )


def _summary(sessions: sessionmaker[Session]) -> AdminVaultStatus:
    with sessions() as session:
        actor = WebActor(uuid4(), uuid4(), uuid4(), AccountRole.OWNER, 0)
        return PostgreSqlAdminViews(session).vault(actor)


def _run(
    service: VaultIntegrityService,
    action: VaultAction,
    *,
    io: VaultIntegrityPort | None = None,
    guard: Callable[[Session], None] = lambda _: None,
) -> VaultProgress:
    plan = service.preview(action)
    assert plan.reason is None
    checkpoints: list[VaultProgress] = []
    result = service.run(
        action,
        revision=plan.revision,
        operation_id=uuid4(),
        io=io,
        checkpoint=checkpoints.append,
        guard=guard,
    )
    assert [p.checked for p in checkpoints] == list(range(plan.total + 1))
    assert checkpoints[-1] == result
    return result


def test_missing_available_replica_requires_separate_verified_reindex(
    sessions: sessionmaker[Session], tmp_path: Path
) -> None:
    primary, backup = tmp_path / "live", tmp_path / "second"
    data = b"synthetic missing tracked object"
    object_id = _insert(sessions, data)
    FilesystemVaultStorage(primary)
    _publish(backup, data)
    service = VaultIntegrityService(sessions, primary, replica_root=backup)
    assert service.preview("RESTORE").reason == "vault.no_candidates"
    assert _run(service, "VERIFY").missing == 1
    assert _read(sessions, object_id) == ("vault.missing", "AVAILABLE", True)
    summary = _summary(sessions)
    assert summary.available_replicas == 0
    assert summary.missing_replicas == summary.unhealthy_replicas == 1
    assert service.preview("REINDEX").reason == "vault.no_candidates"
    assert service.preview("RESTORE").bytes_required == len(data)
    assert _run(service, "RESTORE") == VaultProgress(total=1, checked=1, restored=1)
    assert service.preview("REINDEX").total == 1
    assert _run(service, "VERIFY") == VaultProgress(total=1, checked=1, needs_reindex=1)
    assert _read(sessions, object_id) == ("vault.reindex_required", "MISSING", False)
    summary = _summary(sessions)
    assert summary.missing_replicas == summary.available_replicas == 0
    assert summary.reindex_required == summary.unhealthy_replicas == 1
    assert [(issue.state, issue.count) for issue in summary.issues] == [("REINDEX_REQUIRED", 1)]
    assert service.preview("RESTORE").reason == "vault.no_candidates"
    assert _run(service, "REINDEX").reindexed == 1
    assert _read(sessions, object_id) == (None, "AVAILABLE", True)
    summary = _summary(sessions)
    assert summary.available_replicas == 1
    assert summary.unhealthy_replicas == summary.reindex_required == 0
    assert not summary.issues
    assert service.preview("REINDEX").reason == "vault.no_candidates"
    assert _run(service, "VERIFY").healthy == 1


@pytest.mark.parametrize("bad_copy", [None, b"cut", b"wrong"])
def test_partial_backup_recovers_later_valid_object_before_reporting_failure(
    sessions: sessionmaker[Session], tmp_path: Path, bad_copy: bytes | None
) -> None:
    primary, backup = tmp_path / "live", tmp_path / "second"
    FilesystemVaultStorage(primary)
    first = _insert(sessions, b"first", "MISSING", object_id=UUID(int=1))
    second = _insert(sessions, b"second", "MISSING", object_id=UUID(int=2))
    _publish(backup, b"second")
    if bad_copy is not None:
        digest = hashlib.sha256(b"first").hexdigest()
        path = backup / "objects" / digest[:2] / digest[2:4] / digest
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(bad_copy)
    service = VaultIntegrityService(sessions, primary, replica_root=backup)
    plan = service.preview("RESTORE")
    progress: list[VaultProgress] = []
    with pytest.raises(TerminalJobError, match=r"vault\.replica_unavailable"):
        service.run(
            "RESTORE",
            revision=plan.revision,
            operation_id=uuid4(),
            guard=lambda _: None,
            checkpoint=progress.append,
        )
    assert progress == [
        VaultProgress(total=2),
        VaultProgress(total=2, checked=1, unavailable=1),
        VaultProgress(total=2, checked=2, unavailable=1, restored=1),
    ]
    assert _read(sessions, first) == (None, "MISSING", False)
    assert _read(sessions, second) == ("vault.reindex_required", "MISSING", False)
    assert service.preview("RESTORE").total == 1
    assert service.preview("REINDEX").total == 1
    result = _run(service, "REINDEX")
    assert result.reindexed == 1
    assert _read(sessions, second) == (None, "AVAILABLE", True)


@pytest.mark.parametrize(
    ("outcome", "code"),
    [
        ("CAPACITY_LOW", "vault.capacity_low"),
        ("CHANGED", "vault.plan_changed"),
        ("UNAVAILABLE", "vault.storage_unavailable"),
        ("REPLICA_ROOT_UNAVAILABLE", "vault.replica_root_unavailable"),
    ],
)
def test_fatal_restore_error_stops_before_next_object(
    sessions: sessionmaker[Session], tmp_path: Path, outcome: str, code: str
) -> None:
    _insert(sessions, b"one", "MISSING")
    _insert(sessions, b"two", "MISSING")
    service = VaultIntegrityService(sessions, tmp_path, replica_configured=True)
    io = Mock()
    io.verify.return_value = "MISSING"
    io.restore.return_value = outcome
    with pytest.raises(TerminalJobError) as failure:
        _run(service, "RESTORE", io=io)
    assert failure.value.error.code == code
    io.verify.assert_called_once()
    io.restore.assert_called_once()


def test_verified_reindex_does_not_publish_unknown_bytes_or_protected_rows(
    sessions: sessionmaker[Session], tmp_path: Path
) -> None:
    _publish(tmp_path, b"local")
    valid = _insert(sessions, b"local", None)
    broken = _insert(sessions, b"bad")
    digest = hashlib.sha256(b"bad").hexdigest()
    path = tmp_path / "objects" / digest[:2] / digest[2:4] / digest
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(b"zzz")
    protected = _insert(sessions, b"quarantine", "QUARANTINED")
    _insert(sessions, b"in progress", "COPYING")
    _insert(sessions, b"remote", backend="OTHER")
    service = VaultIntegrityService(sessions, tmp_path)
    result = _run(service, "VERIFY")
    assert result == VaultProgress(
        total=5, checked=5, needs_reindex=1, corrupt=1, quarantined=1, skipped=2
    )
    assert _read(sessions, valid) == ("vault.reindex_required", None, False)
    assert _read(sessions, broken) == ("vault.corrupt", "CORRUPT", False)
    assert _read(sessions, protected) == (None, "QUARANTINED", False)
    summary = _summary(sessions)
    assert summary.reindex_required == summary.corrupt_replicas == 1
    assert summary.available_replicas == summary.quarantined_replicas == 1
    assert summary.unhealthy_replicas == 3 and summary.missing_replicas == 0
    assert service.preview("RESTORE").reason == "vault.replica_unconfigured"
    result = _run(service, "REINDEX")
    assert result == VaultProgress(total=1, checked=1, reindexed=1)
    assert _read(sessions, valid) == (None, "AVAILABLE", True)
    assert _read(sessions, broken) == ("vault.corrupt", "CORRUPT", False)


def test_vault_summary_does_not_apply_local_observations_to_other_replicas(
    sessions: sessionmaker[Session],
) -> None:
    local = _insert(sessions, b"local and remote")
    protected = _insert(sessions, b"quarantine", "QUARANTINED")
    with sessions.begin() as session:
        obj = session.get(VaultObjectRow, local)
        quarantine = session.get(VaultObjectRow, protected)
        assert obj is not None and quarantine is not None
        obj.verification_error = "vault.missing"
        quarantine.verification_error = "vault.reindex_required"
        session.add(
            VaultReplicaRow(
                vault_object_id=local,
                storage_backend="OTHER",
                storage_key=obj.sha256.hex(),
                replica_status="AVAILABLE",
                verified_at=datetime.now(UTC),
            )
        )
    summary = _summary(sessions)
    assert summary.available_replicas == summary.missing_replicas == 1
    assert summary.reindex_required == summary.corrupt_replicas == 0
    assert summary.quarantined_replicas == 1 and summary.unhealthy_replicas == 2


def test_bytes_returning_after_failed_check_require_index_refresh_not_restore(
    sessions: sessionmaker[Session], tmp_path: Path
) -> None:
    primary = tmp_path / "live"
    FilesystemVaultStorage(primary)
    data = b"available after mount recovery"
    object_id = _insert(sessions, data)
    service = VaultIntegrityService(sessions, primary, replica_root=tmp_path / "unused")
    assert _run(service, "VERIFY").missing == 1
    assert service.preview("RESTORE").total == 1
    _publish(primary, data)
    assert _run(service, "VERIFY") == VaultProgress(total=1, checked=1, needs_reindex=1)
    assert _read(sessions, object_id) == ("vault.reindex_required", "AVAILABLE", True)
    assert service.preview("RESTORE").reason == "vault.no_candidates"
    assert _run(service, "REINDEX").reindexed == 1
    assert _run(service, "VERIFY") == VaultProgress(total=1, checked=1, healthy=1)
    assert service.preview("REINDEX").reason == "vault.no_candidates"


def test_concurrent_change_and_revoked_lease_prevent_stale_metadata(
    sessions: sessionmaker[Session], tmp_path: Path
) -> None:
    object_id = _insert(sessions, b"test")
    service = VaultIntegrityService(sessions, tmp_path)
    original = service.preview("VERIFY")
    io = Mock()

    def race(_digest: bytes, _size: int) -> str:
        # A separate transaction can lock the target while file I/O is in progress.
        with sessions.begin() as session:
            row = session.get(VaultObjectRow, object_id, with_for_update={"nowait": True})
            assert row is not None
            row.commit_status = "QUARANTINED"
        return "MISSING"

    io.verify.side_effect = race
    with pytest.raises(TerminalJobError, match=r"vault\.plan_changed"):
        _run(service, "VERIFY", io=io)
    assert _read(sessions, object_id) == (None, "AVAILABLE", True)
    with pytest.raises(TerminalJobError, match=r"vault\.plan_changed"):
        service.run(
            "VERIFY",
            revision=original.revision,
            operation_id=uuid4(),
            guard=lambda _: None,
            checkpoint=lambda _: None,
            io=io,
        )
    io.verify.assert_called_once()

    second = _insert(sessions, b"another")
    guard = Mock(side_effect=[None, JobCancellationRequested()])
    io.verify.side_effect = None
    io.verify.return_value = "CORRUPT"
    with pytest.raises(JobCancellationRequested):
        _run(service, "VERIFY", io=io, guard=guard)
    assert _read(sessions, second) == (None, "AVAILABLE", True)


@pytest.mark.usefixtures("internal_io_budget")
def test_measured_requires_controlled_port_and_revalidates_current_target_before_publish(
    sessions: sessionmaker[Session], tmp_path: Path
) -> None:
    object_id = _insert(sessions, b"test", "MISSING")
    assert VaultIntegrityService(sessions, tmp_path).preview("VERIFY").reason == (
        "vault.measured_io_required"
    )
    controlled = VaultIntegrityService(sessions, tmp_path, replica_configured=True, controlled=True)
    with pytest.raises(TerminalJobError, match=r"vault\.measured_io_required"):
        _run(controlled, "VERIFY")
    checks: list[Callable[[Session], None]] = []
    io = Mock()
    io.verify.return_value = "MISSING"

    def restore(_digest: bytes, _size: int, _operation_id: UUID) -> str:
        with sessions.begin() as session:
            obj = session.get(VaultObjectRow, object_id)
            assert obj is not None
            obj.byte_size += 1
        with sessions.begin() as session:
            checks[-1](session)
        raise AssertionError("an invalid target received a publish grant")

    io.restore.side_effect = restore
    plan = controlled.preview("RESTORE")
    with pytest.raises(TerminalJobError, match=r"vault\.plan_changed"):
        controlled.run(
            "RESTORE",
            revision=plan.revision,
            operation_id=uuid4(),
            checkpoint=lambda _: None,
            guard=lambda _: None,
            io=io,
            authorize=checks.append,
        )
    io.restore.assert_called_once()
    assert _read(sessions, object_id) == (None, "MISSING", False)


def test_reindex_records_when_a_verified_file_disappears_or_is_damaged(
    sessions: sessionmaker[Session], tmp_path: Path
) -> None:
    primary, source = tmp_path / "current", tmp_path / "source"
    data = b"disappeared"
    damaged = b"damaged"
    _publish(primary, data)
    _publish(primary, damaged)
    first, second = _insert(sessions, data, None), _insert(sessions, damaged, None)
    service = VaultIntegrityService(sessions, primary, replica_root=source)
    assert _run(service, "VERIFY").needs_reindex == 2
    # The storage observations may change after the preview without a SQL version change.
    io = Mock(spec=VaultIntegrityPort)
    io.verify.side_effect = lambda digest, size: (
        "MISSING" if digest == hashlib.sha256(data).digest() else "CORRUPT"
    )
    assert _run(service, "REINDEX", io=io) == VaultProgress(
        total=2, checked=2, missing=1, corrupt=1
    )
    assert _read(sessions, first) == ("vault.missing", None, False)
    assert _read(sessions, second) == ("vault.corrupt", None, False)
    assert service.preview("REINDEX").total == 0
    assert service.preview("RESTORE").total == 1
    summary = _summary(sessions)
    assert sorted(i.state for i in summary.issues) == ["CORRUPT", "MISSING"]
    assert summary.unhealthy_replicas == 2 and summary.reindex_required == 0
