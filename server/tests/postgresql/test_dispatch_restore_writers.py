"""Restore static 4 + 2 with a rolled-back write and a second child still awaiting GO."""

from __future__ import annotations

import hashlib
import shutil
from contextlib import ExitStack
from pathlib import Path

import pytest
from autplay.adapters.postgresql.dispatch_limits import read_control
from autplay.adapters.postgresql.models import JobRow, UploadChunkRow, UploadSessionRow
from autplay.adapters.postgresql.models.resource_admission import (
    ResourceAdmissionRow,
    ResourceIoExecutionRow,
    ResourceIoPermitRow,
)
from autplay.adapters.postgresql.resource_admission import (
    SqlAlchemyResourceAdmissionUnitOfWorkFactory,
)
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application.resource_admission import ResourceAdmissionService
from autplay.application.vault_uploads import VaultPrincipal, VaultUploadService
from autplay.domain.resource_admission import ResourceAdmissionError, ResourceKind, ResourceRequest
from autplay.domain.resource_execution import ExecutionState
from sqlalchemy import create_engine, func, select
from sqlalchemy.orm import sessionmaker
from starlette.testclient import TestClient

from .conftest import DatabaseHarness
from .test_resource_admission_runtime import AdmissionHarness, admission, fence
from .test_resource_execution import shift_clock
from .test_resource_process import wait_exit
from .test_resource_stream_http import PAYLOAD as OBJECT
from .test_resource_stream_http import idle, seed_variant
from .test_resource_upload_http import PAYLOAD, application, chunk_headers
from .test_resource_upload_process import DIGEST, Upload, prepare
from .test_resource_upload_process import PAYLOAD as SUFFIX

__all__ = ["admission"]


def _write_without_receipt(h: AdmissionHarness, upload: Upload) -> None:
    with h.sessions() as session:
        service = VaultUploadService(
            repository=PostgresVaultRuntime(session, upload_execution=upload.registered),
            chunk_writer=upload.writer,
        )
        result = service.append(
            VaultPrincipal(upload.actor.user_id, upload.actor.device_id),
            upload.ticket.actual_target_id,
            offset=0,
            chunk_index=0,
            payload=SUFFIX,
            payload_sha256=DIGEST,
        )
        assert not result.idempotent
        session.rollback()  # The child has synced the bytes, but no receipt survives.


def _resume_once(h: AdmissionHarness, upload: Upload, root: Path) -> None:
    actor, target = upload.actor, upload.ticket.actual_target_id
    old = upload.ticket.permit.fence
    with h.sessions() as session:
        row = session.get_one(ResourceAdmissionRow, old.operation_id)
        request = ResourceRequest(
            old.operation_id, ResourceKind.TRANSFER, "UPLOAD_INTENT", row.resource_id, target
        )
    fresh = fence(h.service.acquire(actor, request))
    assert fresh.generation == old.generation + 1 and fresh.activation_id != old.activation_id
    assert fence(h.service.acquire(actor, request)) == fresh
    with pytest.raises(ResourceAdmissionError, match="resource_activation_stale"):
        h.service.renew(actor, old)
    app, coordinator, control = application(h, actor, root)
    try:
        with TestClient(app) as client:
            path = f"/api/v1/vault/uploads/{target}"
            headers = {
                **chunk_headers(),
                "AutPlay-Resource-Type": "UPLOAD_INTENT",
                "AutPlay-Operation-ID": str(fresh.operation_id),
                "AutPlay-Activation-ID": str(fresh.activation_id),
                "AutPlay-Generation": str(fresh.generation),
            }
            for _ in range(2):
                reply = client.patch(path, headers=headers, content=PAYLOAD)
                assert reply.status_code == 204 and reply.headers["upload-offset"] == "100"
                idle(coordinator)
            assert h.service.release(actor, fresh).usage.server == 0
            for _ in range(2):
                response = client.post(
                    path + "/complete", headers={"Authorization": headers["Authorization"]}
                )
                assert response.status_code == 202 and response.json()["state"] == "SEALED"
    finally:
        control.dispose()
    assert (root / "staging" / target.hex).read_bytes() == PAYLOAD
    with h.sessions() as session:
        current = session.get_one(UploadSessionRow, target)
        assert current.received_size == len(PAYLOAD) and current.chunk_count == 1
        receipt = session.get_one(UploadChunkRow, (target, 0))
        assert receipt.sha256 == hashlib.sha256(PAYLOAD).digest()
        assert current.job_id is not None
        job = session.get_one(JobRow, current.job_id)
        assert job.job_type == "vault.ingest" and job.payload == {"upload_session_id": str(target)}


def test_restore_two_registered_uploads_reconciles_only_uncommitted_bytes(
    admission: AdmissionHarness,
    database_harness: DatabaseHarness,
    database_name: str,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    source, restored = tmp_path / "source", tmp_path / "restored"
    with ExitStack() as cleanup:
        seed_variant(admission, admission.actor(), source)
        written = prepare(admission, source)
        cleanup.callback(written.cleanup, admission)
        _write_without_receipt(admission, written)
        waiting = prepare(admission, source)
        cleanup.callback(waiting.cleanup, admission)
        admission.budget(playbacks=4, transfers=2)
        assert waiting.child.exit_evidence(waiting.registered.child) is None
        # The second registered child has not received GO. No writer can mutate the snapshot.
        admission.engine.dispose()
        clone = database_harness.create_database(template=database_name)
        cleanup.callback(database_harness.drop_database, clone)
        shutil.copytree(source, restored)
        engine = create_engine(database_harness.database_url(clone))
        cleanup.callback(engine.dispose)
        sessions = sessionmaker(engine, expire_on_commit=False)
        service = ResourceAdmissionService(SqlAlchemyResourceAdmissionUnitOfWorkFactory(sessions))
        h = AdmissionHarness(engine, sessions, service)
        staging = restored / "staging"
        suffix = written.ticket.actual_target_id.hex
        assert SUFFIX != PAYLOAD and (staging / suffix).read_bytes() == SUFFIX
        assert not (staging / waiting.ticket.actual_target_id.hex).exists()
        with sessions() as session:
            assert read_control(session) is None
            assert session.scalar(select(func.count()).select_from(UploadChunkRow)) == 0

        with monkeypatch.context() as clock:
            shift_clock(clock, 60)
            service.sweep()
            for item in (written, waiting):
                assert service.inspect_execution(item.ticket).state == ExecutionState.ORPHANED
                with pytest.raises(ResourceAdmissionError, match="resource_execution_unconfirmed"):
                    service.close_io(item.ticket.permit)
            old = written.ticket.permit.fence
            assert service.poll(written.actor, old.operation_id).usage.server == 2
            with pytest.raises(ResourceAdmissionError):
                service.poll(waiting.actor, old.operation_id)

        for remaining, item in enumerate((written, waiting)):
            if item is waiting:
                assert item.child.exit_evidence(item.registered.child) is None
                item.child.request_stop()
            proof = wait_exit(item.child, item.registered.child)
            assert service.confirm_execution_exit(item.ticket, proof).state == ExecutionState.CLOSED
            service.close_io(item.ticket.permit)
            status = service.poll(item.actor, item.ticket.permit.fence.operation_id)
            assert status.usage.server == 1 - remaining

        for item in (written, waiting):
            _resume_once(h, item, restored)
        with sessions() as session:
            assert session.scalar(select(func.count()).select_from(UploadChunkRow)) == 2
            assert session.scalar(select(func.count()).select_from(ResourceIoExecutionRow)) == 0
            assert session.scalar(select(func.count()).select_from(ResourceIoPermitRow)) == 0
            jobs = select(func.count()).select_from(JobRow).where(JobRow.job_type == "vault.ingest")
            assert session.scalar(jobs) == 2
        digest = hashlib.sha256(OBJECT).hexdigest()
        assert (restored / "objects" / digest[:2] / digest[2:4] / digest).read_bytes() == OBJECT
        assert (source / "staging" / suffix).read_bytes() == SUFFIX
