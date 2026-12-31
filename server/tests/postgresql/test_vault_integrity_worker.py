"""Owner requests exercise the real controlled CPU worker, child and durable exit proof."""

import hashlib
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.filesystem.vault_integrity import FilesystemVaultIntegrity
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.adapters.postgresql.models import JobRow, ProviderMaintenanceRow, UserAccountRow
from autplay.adapters.postgresql.web_admin_uow import SqlAlchemyWebAdminUnitOfWorkFactory
from autplay.application.job_worker import JobHandlerRegistry, JobWorker, WorkerOutcome
from autplay.application.vault_integrity import VaultAction, VaultOutcome
from autplay.application.vault_integrity_jobs import INTEGRITY, IntegrityJob, VaultIntegrityJobs
from autplay.application.web_admin import WebAdminService
from autplay.domain.vault import VaultLimits
from autplay.domain.web_admin import WebActor, WebAdminError
from autplay.entrypoints.vault_integrity import VaultIntegrityHandler
from autplay.runtime.vault_integrity import ProcessVaultIntegrity
from sqlalchemy import select
from sqlalchemy.orm import Session, sessionmaker

from .test_vault_integrity_service import _insert, _publish, _read
from .test_vault_integrity_service import sessions as sessions

pytestmark = pytest.mark.usefixtures("internal_io_budget")
_DATA = b"synthetic object for controlled verification"
_KEY = hashlib.sha256(_DATA).hexdigest()


@dataclass
class _Harness:
    sessions: sessionmaker[Session]
    actor: WebActor
    queue: VaultIntegrityJobs
    worker: JobWorker
    primary: Path
    backup: Path

    def enqueue(self, action: VaultAction, *, count: int = 1) -> IntegrityJob:
        plan = self.queue.preview(self.actor, action)
        assert plan.reason is None and plan.total == count
        operation = uuid4()
        for _ in range(2):
            self.queue.request(
                self.actor,
                action=action,
                revision=plan.revision,
                operation=operation,
                digest=hashlib.sha256(operation.bytes).digest(),
            )
        (job,) = self.queue.recent(self.actor, operation=operation)
        assert job.state == "QUEUED"
        with pytest.raises(WebAdminError, match=r"vault\.maintenance_busy"):
            self.queue.request(
                self.actor,
                action=action,
                revision=plan.revision,
                operation=uuid4(),
                digest=b"x" * 32,
            )
        return job

    def execute(
        self, job: IntegrityJob, outcome: WorkerOutcome = WorkerOutcome.COMPLETED
    ) -> IntegrityJob:
        actual = self.worker.run_once().outcome
        (result,) = self.queue.recent(self.actor, operation=job.operation_id)
        assert actual == outcome, (result.state, result.error)
        assert self.worker.run_once().outcome == WorkerOutcome.IDLE
        with self.sessions() as session:
            row = session.get(JobRow, job.job_id)
            assert row is not None and row.attempt_count == 1
            (reservation,) = session.scalars(
                select(ProviderMaintenanceRow).where(ProviderMaintenanceRow.claim_id == job.job_id)
            )
            assert reservation.action == "INTEGRITY"
            assert reservation.state == "CLOSED" and reservation.closed_at is not None
            assert reservation.child_pid is not None and reservation.child_identity_sha256
            assert reservation.closure_kind == "PROCESS_EXIT"
            assert reservation.closure_evidence_sha256 and reservation.exit_code is not None
            if outcome == WorkerOutcome.COMPLETED:
                assert reservation.exit_code == 0
                assert result.state == "COMPLETED" and result.progress.checked == 1
        return result


@pytest.fixture
def controlled(sessions: sessionmaker[Session], tmp_path: Path) -> Iterator[_Harness]:
    primary, backup = tmp_path / "live", tmp_path / "secondary"
    FilesystemVaultStorage(primary)
    _publish(backup, _DATA)
    owner = uuid4()
    with sessions.begin() as session:
        session.add(UserAccountRow(user_id=owner, role="OWNER", display_name="Test owner"))
    web = WebAdminService(
        SqlAlchemyWebAdminUnitOfWorkFactory(sessions), b"test-vault-integrity-browser-secret"
    )
    invitation = web.issue_invitation(owner)
    actor = web.login(web.begin_login(), invitation.bearer, b"r" * 32).actor
    handler = VaultIntegrityHandler(
        sessions,
        primary,
        replica_root=backup,
        reserve_bytes=0,
        limits=VaultLimits(max_object_bytes=2**31),
        controlled=True,
        stop_requested=lambda: False,
    )
    worker = JobWorker(
        uow_factory=SqlAlchemyJobUnitOfWorkFactory(sessions),
        worker_id="vault-integrity-test",
        registry=JobHandlerRegistry({INTEGRITY: handler}),
    )
    try:
        yield _Harness(
            sessions, actor, VaultIntegrityJobs(sessions, handler.service), worker, primary, backup
        )
    finally:
        assert not handler.shutdown(timeout=5)


def _cas(root: Path) -> Path:
    return root / "objects" / _KEY[:2] / _KEY[2:4] / _KEY


def test_controlled_integrity_recovery_publishes_only_after_reindex(
    controlled: _Harness, monkeypatch: pytest.MonkeyPatch
) -> None:
    h = controlled
    object_id = _insert(h.sessions, _DATA)

    def forbidden(*_args: object, **_kwargs: object) -> None:
        pytest.fail("the CPU parent accessed file contents directly")

    monkeypatch.setattr(FilesystemVaultIntegrity, "verify", forbidden)
    monkeypatch.setattr(FilesystemVaultIntegrity, "restore", forbidden)
    assert h.execute(h.enqueue("VERIFY")).progress.missing == 1
    assert _read(h.sessions, object_id) == ("vault.missing", "AVAILABLE", True)
    assert h.execute(h.enqueue("RESTORE")).progress.restored == 1
    assert _cas(h.primary).read_bytes() == _DATA
    assert not _cas(h.primary).samefile(_cas(h.backup))
    assert _read(h.sessions, object_id) == ("vault.reindex_required", "MISSING", False)
    verified = h.execute(h.enqueue("VERIFY"))
    assert verified.progress.needs_reindex == 1 and verified.progress.healthy == 0
    assert h.queue.preview(h.actor, "RESTORE").reason == "vault.no_candidates"
    assert h.execute(h.enqueue("REINDEX")).progress.reindexed == 1
    assert _read(h.sessions, object_id) == (None, "AVAILABLE", True)
    assert h.execute(h.enqueue("VERIFY")).progress.healthy == 1
    assert not list((h.primary / "staging").iterdir())


def test_controlled_wrong_source_fails_without_exposing_or_overwriting_bytes(
    controlled: _Harness,
) -> None:
    h = controlled
    object_id = _insert(h.sessions, _DATA, "MISSING")
    replica = _cas(h.backup)
    replica.chmod(0o600)
    replica.write_bytes(b"x" * len(_DATA))
    result = h.execute(h.enqueue("RESTORE"), WorkerOutcome.FAILED)
    assert result.error == "replica_unavailable" and result.progress.unavailable == 1
    assert _read(h.sessions, object_id) == (None, "MISSING", False)
    assert not _cas(h.primary).exists()
    assert not list((h.primary / "staging").iterdir())
    assert replica.read_bytes() == b"x" * len(_DATA)


def test_controlled_partial_copy_records_success_alongside_terminal_failure(
    controlled: _Harness,
) -> None:
    h = controlled
    first = _insert(h.sessions, b"not in secondary", "MISSING", object_id=UUID(int=1))
    second = _insert(h.sessions, _DATA, "MISSING", object_id=UUID(int=2))
    result = h.execute(h.enqueue("RESTORE", count=2), WorkerOutcome.FAILED)
    assert result.error == "replica_unavailable"
    assert result.progress.checked == result.progress.total == 2
    assert result.progress.unavailable == result.progress.restored == 1
    assert _read(h.sessions, first) == (None, "MISSING", False)
    assert _read(h.sessions, second) == ("vault.reindex_required", "MISSING", False)
    assert _cas(h.primary).read_bytes() == _DATA
    assert not list((h.primary / "staging").iterdir())
    assert h.queue.preview(h.actor, "RESTORE").total == 1
    assert h.execute(h.enqueue("REINDEX")).progress.reindexed == 1
    assert _read(h.sessions, second) == (None, "AVAILABLE", True)


def test_cancel_after_real_child_probe_prevents_publication(
    controlled: _Harness, monkeypatch: pytest.MonkeyPatch
) -> None:
    h = controlled
    object_id = _insert(h.sessions, _DATA, "MISSING")
    job = h.enqueue("RESTORE")
    original = ProcessVaultIntegrity.verify

    def cancel_after_probe(
        process: ProcessVaultIntegrity, sha256: bytes, byte_size: int
    ) -> VaultOutcome:
        result = original(process, sha256, byte_size)
        assert result == "MISSING"
        h.queue.request(
            h.actor,
            action="CANCEL",
            operation=uuid4(),
            revision=str(job.job_id),
            digest=b"c" * 32,
        )
        return result

    monkeypatch.setattr(ProcessVaultIntegrity, "verify", cancel_after_probe)
    assert h.execute(job, WorkerOutcome.CANCELLED).state == "CANCELLED"
    assert _read(h.sessions, object_id) == (None, "MISSING", False)
    assert not _cas(h.primary).exists()
    assert not list((h.primary / "staging").iterdir())


def test_slow_read_renews_permit_while_the_pipe_is_busy(
    controlled: _Harness, monkeypatch: pytest.MonkeyPatch
) -> None:
    from time import sleep

    from autplay.adapters.filesystem.vault_process import RetainedVaultProcess
    from autplay.domain.provider_maintenance import MaintenanceTicket
    from autplay.domain.resource_admission import IO_PERMIT_TTL

    h = controlled
    _insert(h.sessions, _DATA)
    original = RetainedVaultProcess.integrity_exchange

    def slow(
        child: RetainedVaultProcess[MaintenanceTicket], command: dict[str, object]
    ) -> tuple[bytes, bytes]:
        if command.get("operation") == "VERIFY":
            sleep(IO_PERMIT_TTL.total_seconds() + 0.3)
        return original(child, command)

    monkeypatch.setattr(RetainedVaultProcess, "integrity_exchange", slow)
    assert h.execute(h.enqueue("VERIFY")).progress.missing == 1


def test_cancel_before_final_link_preserves_reason_and_receipt(
    controlled: _Harness, monkeypatch: pytest.MonkeyPatch
) -> None:
    from autplay.adapters.filesystem.vault_process import RetainedVaultProcess
    from autplay.domain.provider_maintenance import MaintenanceTicket

    h = controlled
    _insert(h.sessions, _DATA, "MISSING")
    job = h.enqueue("RESTORE")
    operation = uuid4()
    original = RetainedVaultProcess.integrity_exchange

    def intercept(
        child: RetainedVaultProcess[MaintenanceTicket], command: dict[str, object]
    ) -> tuple[bytes, bytes]:
        tag, payload = original(child, command)
        if tag == b"P":
            h.queue.request(
                h.actor,
                action="CANCEL",
                operation=operation,
                revision=str(job.job_id),
                digest=b"c" * 32,
            )
        return tag, payload

    monkeypatch.setattr(RetainedVaultProcess, "integrity_exchange", intercept)
    result = h.execute(job, WorkerOutcome.CANCELLED)
    assert result.state == "CANCELLED" and result.error is None
    assert h.queue.recent(h.actor, operation=operation) == (result,)
    assert not _cas(h.primary).exists()
    assert not list((h.primary / "staging").iterdir())
