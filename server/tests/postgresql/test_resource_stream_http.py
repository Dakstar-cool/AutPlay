"""Real database authorization and isolated range bytes through the gated HTTP app."""

from __future__ import annotations

import asyncio
import hashlib
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from time import monotonic, sleep
from typing import cast
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.filesystem.vault_process import RetainedVaultProcess
from autplay.adapters.postgresql.models import AudioVariantRow, VaultObjectRow, VaultReplicaRow
from autplay.adapters.postgresql.models.resource_admission import ResourceIoPermitRow
from autplay.adapters.postgresql.resource_authority import ResourceAuthorityGate
from autplay.application.auth import AuthService
from autplay.application.resource_admission import ResourceAdmissionService
from autplay.domain.auth import InvalidAccessTokenError, Principal
from autplay.domain.resource_admission import (
    ActivationFence,
    IoPermit,
    ResourceAdmissionError,
    ResourceKind,
    ResourceRequest,
)
from autplay.domain.resource_execution import (
    ExecutionStatus,
    ExecutionTicket,
    ExitKind,
    ProcessExitEvidence,
)
from autplay.domain.vault import OpaqueStorageKey, Sha256Digest, VaultLimits
from autplay.entrypoints.composition import build_stream_lookup
from autplay.entrypoints.resource_stream_http import ProcessStreamGateway
from autplay.entrypoints.stream import create_stream_app
from autplay.runtime.settings import StreamSettings
from autplay.runtime.vault_io import VaultIoCoordinator
from pydantic import SecretStr
from sqlalchemy import event, func, select
from sqlalchemy.orm import ORMExecuteState
from starlette.testclient import TestClient

from .resource_io_support import InProcessResourceTransport
from .test_resource_admission_runtime import AdmissionHarness, admission, fence, play

__all__ = ["admission"]
PAYLOAD = b"0123456789" * 10000


@dataclass
class Authentication:
    actor: Principal

    def authenticate_access(self, token: str) -> Principal:
        if token != "synthetic-access":
            raise InvalidAccessTokenError()
        return self.actor


def seed_variant(harness: AdmissionHarness, actor: Principal, root: Path) -> tuple[UUID, UUID]:
    recording = harness.recording(actor)
    storage = FilesystemVaultStorage(root)
    staging = OpaqueStorageKey(uuid4().hex)
    storage.create_staging(staging)
    storage.write_chunk(
        staging,
        offset=0,
        payload=PAYLOAD,
        payload_sha256=Sha256Digest(hashlib.sha256(PAYLOAD).digest()),
    )
    verified = storage.verify_staging(staging)
    committed = storage.commit_staging(staging, verified)
    with harness.sessions.begin() as session:
        obj = VaultObjectRow(
            sha256=verified.sha256.value,
            byte_size=verified.byte_size,
            detected_mime_type="audio/flac",
            commit_status="COMMITTED",
            committed_at=datetime.now(UTC),
        )
        session.add(obj)
        session.flush()
        session.add(
            VaultReplicaRow(
                vault_object_id=obj.vault_object_id,
                storage_backend="LOCAL_FILESYSTEM",
                storage_key=committed.storage_key.value,
                replica_status="AVAILABLE",
                verified_at=datetime.now(UTC),
            )
        )
        variant = AudioVariantRow(
            recording_id=recording,
            vault_object_id=obj.vault_object_id,
            codec="flac",
            container="flac",
            sample_rate_hz=48000,
            channels=2,
            duration_ms=1000,
        )
        session.add(variant)
        session.flush()
        return variant.audio_variant_id, recording


def test_stream_target_is_part_of_the_authorized_replica_read(
    admission: AdmissionHarness, tmp_path: Path
) -> None:
    owner, stranger = admission.actor(), admission.actor()
    variant, recording = seed_variant(admission, owner, tmp_path)
    with admission.sessions.begin() as session:
        gate = ResourceAuthorityGate(session, automatic_acquisition_enabled=False)
        actor = gate.authenticate(owner, datetime.now(UTC))
        other = gate.authenticate(stranger, datetime.now(UTC))
        reads = 0

        def count_read(state: ORMExecuteState) -> None:
            nonlocal reads
            if state.is_select:
                reads += 1

        event.listen(session, "do_orm_execute", count_read)
        assert gate.stream_recording(actor, variant) == recording
        assert reads == 1
        event.remove(session, "do_orm_execute", count_read)
        with pytest.raises(ResourceAdmissionError, match="resource_target_unavailable"):
            gate.stream_recording(other, variant)
        with pytest.raises(ResourceAdmissionError, match="resource_target_unavailable"):
            gate.stream_recording(actor, uuid4())


def idle(coordinator: VaultIoCoordinator) -> None:
    until = monotonic() + 5
    while coordinator.pending():
        assert monotonic() < until, "owned stream did not release its exact process"
        sleep(0.02)


@pytest.mark.parametrize("resource_type", ["PLAY_INSTANCE", "DOWNLOAD_INTENT"])
def test_gated_http_preserves_ranges_and_heads_without_unadmitted_file_reads(
    admission: AdmissionHarness, tmp_path: Path, resource_type: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    closures: list[ProcessExitEvidence] = []
    original_confirm = ResourceAdmissionService.confirm_execution_exit
    observed_stops: list[ExecutionTicket] = []
    original_stop = ResourceAdmissionService.stop_execution

    def capture_stop(service: ResourceAdmissionService, ticket: ExecutionTicket) -> ExecutionStatus:
        observed_stops.append(ticket)
        return original_stop(service, ticket)

    def capture_confirm(
        service: ResourceAdmissionService, ticket: ExecutionTicket, proof: ProcessExitEvidence
    ) -> ExecutionStatus:
        status = original_confirm(service, ticket, proof)
        closures.append(proof)
        return status

    monkeypatch.setattr(ResourceAdmissionService, "confirm_execution_exit", capture_confirm)
    monkeypatch.setattr(ResourceAdmissionService, "stop_execution", capture_stop)
    admission.budget()
    actor = admission.actor()
    variant_id, recording_id = seed_variant(admission, actor, tmp_path)
    request = (
        play()
        if resource_type == "PLAY_INSTANCE"
        else ResourceRequest(uuid4(), ResourceKind.TRANSFER, resource_type, uuid4(), variant_id)
    )
    activation = fence(admission.service.acquire(actor, request))
    if resource_type == "PLAY_INSTANCE":
        admission.service.attach(actor, activation, 0, recording_id, None)
    # Saturate the worker pool for playback and the per-operation permit for downloads.
    maximum = 1 if resource_type == "PLAY_INSTANCE" else 2
    coordinator = VaultIoCoordinator(admission.service, maximum=maximum)
    gateway = ProcessStreamGateway(
        coordinator, root=tmp_path, limits=VaultLimits(io_block_bytes=32768)
    )
    settings = StreamSettings(
        database_url=SecretStr("postgresql+psycopg://test:test@127.0.0.1:1/test"),
        auth_signing_secret=SecretStr("synthetic-stream-signing-secret-at-least-32"),
    )
    app = create_stream_app(
        settings,
        lookup=build_stream_lookup(admission.engine),
        auth_service=cast(AuthService, Authentication(actor)),
        process_gateway=gateway,
    )
    app.add_middleware(InProcessResourceTransport)
    address = f"/api/v1/stream/audio-variants/{variant_id}"
    auth = {"Authorization": "Bearer synthetic-access"}
    headers = {
        **auth,
        "AutPlay-Resource-Type": resource_type,
        "AutPlay-Operation-ID": str(activation.operation_id),
        "AutPlay-Activation-ID": str(activation.activation_id),
        "AutPlay-Generation": str(activation.generation),
    }
    with TestClient(app) as client:
        assert client.get(address).status_code == 401
        assert client.head(address, headers=auth).status_code == 200
        assert client.get(address, headers={**auth, "Range": "bytes=200000-"}).status_code == 416
        missing = client.get(address, headers=auth)
        assert missing.status_code == 409
        assert missing.json()["error"]["code"] == "resource_admission_required"
        assert not coordinator.pending() and not coordinator.supervisor.snapshot()
        with admission.sessions() as session:
            assert session.scalar(select(func.count()).select_from(ResourceIoPermitRow)) == 0
        full = client.get(address, headers=headers)
        assert full.status_code == 200 and full.content == PAYLOAD
        assert full.headers["cache-control"] == "private, no-store"
        idle(coordinator)
        partial = client.get(address, headers={**headers, "Range": "bytes=17-90000"})
        assert partial.status_code == 206 and partial.content == PAYLOAD[17:90001]
        assert partial.headers["content-range"] == f"bytes 17-90000/{len(PAYLOAD)}"
        idle(coordinator)
        wrong = client.get(address, headers={**headers, "AutPlay-Resource-Type": "UPLOAD_INTENT"})
        assert wrong.status_code == 409
        assert [(proof.kind, proof.exit_code) for proof in closures] == [
            (ExitKind.PROCESS_EXIT, 0),
            (ExitKind.PROCESS_EXIT, 0),
        ]
        assert not observed_stops

        # A committed receipt can outlive a lost reply. Reconcile the same
        # process and permit without replaying the HTTP read or issuing STOP.
        confirm = admission.service.confirm_execution_exit
        replies: list[tuple[ExecutionTicket, ProcessExitEvidence]] = []

        def lose_first_reply(
            ticket: ExecutionTicket, proof: ProcessExitEvidence
        ) -> ExecutionStatus:
            status = confirm(ticket, proof)
            replies.append((ticket, proof))
            if len(replies) == 1:
                raise ConnectionError("synthetic lost exit acknowledgement")
            return status

        with monkeypatch.context() as patch:
            patch.setattr(admission.service, "confirm_execution_exit", lose_first_reply)
            verified = client.get(address, headers={**headers, "Range": "bytes=17-42"})
            assert verified.status_code == 206 and verified.content == PAYLOAD[17:43]
            idle(coordinator)
        assert len(replies) == 2 and replies[0] == replies[1]
        assert not observed_stops
        with admission.sessions() as session:
            assert session.scalar(select(func.count()).select_from(ResourceIoPermitRow)) == 0

        if resource_type == "DOWNLOAD_INTENT":
            # The previous reader finished, but its permit is still visible to
            # the next range. Close it only after the new request hits the cap.
            open_io = admission.service.open_io
            prior = open_io(actor, activation, variant_id, resource_type=resource_type)
            attempts = 0

            def open_after_exit(
                user: Principal, grant: ActivationFence, target: UUID, *, resource_type: str
            ) -> IoPermit:
                nonlocal attempts
                attempts += 1
                try:
                    return open_io(user, grant, target, resource_type=resource_type)
                except ResourceAdmissionError as error:
                    assert attempts == 1 and error.code == "resource_io_busy"
                    admission.service.close_io(prior)
                    raise

            with monkeypatch.context() as patch:
                patch.setattr(admission.service, "open_io", open_after_exit)
                resumed = client.get(address, headers={**headers, "Range": "bytes=90001-"})
            assert attempts == 2
            assert resumed.status_code == 206 and resumed.content == PAYLOAD[90001:]
            assert (
                resumed.headers["content-range"] == f"bytes 90001-{len(PAYLOAD) - 1}/{len(PAYLOAD)}"
            )
            idle(coordinator)

        held = asyncio.run(
            coordinator.open(actor, activation, resource_type=resource_type, target_id=variant_id)
        )
        retry_headers = {**headers, "Range": "bytes=17-42"}
        try:
            busy = client.get(address, headers=retry_headers)
            assert busy.status_code == 503
            assert busy.headers["retry-after"] == "5"
            assert busy.headers["cache-control"] == "no-store"
            assert "etag" not in busy.headers and "content-range" not in busy.headers
            error = busy.json()["error"]
            assert error["code"] == "resource_service_unavailable" and error["retryable"]
        finally:
            asyncio.run(held.close())
        idle(coordinator)

        def broken_pipe(child: RetainedVaultProcess[ExecutionTicket]) -> tuple[bytes, bytes]:
            raise BrokenPipeError()

        with monkeypatch.context() as patch:
            patch.setattr(RetainedVaultProcess, "read_result", broken_pipe)
            lost = client.get(address, headers=retry_headers)
        idle(coordinator)
        assert lost.status_code == 503 and "content-range" not in lost.headers
        error = lost.json()["error"]
        assert error["code"] == "vault_stream_unavailable" and error["retryable"]
        resumed = client.get(address, headers=retry_headers)
        assert resumed.status_code == 206 and resumed.content == PAYLOAD[17:43]
        idle(coordinator)
        admission.service.release(actor, activation)
        stale = client.get(address, headers=retry_headers)
        assert stale.status_code == 409 and "retry-after" not in stale.headers
        assert not stale.json()["error"]["retryable"]
        idle(coordinator)
    assert not coordinator.pending() and not coordinator.supervisor.snapshot()
    with admission.sessions() as session:
        assert session.scalar(select(func.count()).select_from(ResourceIoPermitRow)) == 0


def test_direct_stream_stops_before_file_io_when_admission_is_configured(
    admission: AdmissionHarness, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    actor = admission.actor()
    variant_id, _ = seed_variant(admission, actor, tmp_path)
    app = create_stream_app(
        StreamSettings(
            database_url=SecretStr("postgresql+psycopg://test:test@127.0.0.1:1/test"),
            auth_signing_secret=SecretStr("synthetic-stream-signing-secret-at-least-32"),
        ),
        lookup=build_stream_lookup(admission.engine),
        auth_service=cast(AuthService, Authentication(actor)),
        storage=FilesystemVaultStorage.open_existing(tmp_path),
    )
    address = f"/api/v1/stream/audio-variants/{variant_id}"
    auth = {"Authorization": "Bearer synthetic-access"}
    with TestClient(app) as client:
        before = client.get(address, headers={**auth, "Range": "bytes=4-9"})
        assert before.status_code == 206 and before.content == PAYLOAD[4:10]
        admission.budget()
        assert client.head(address, headers=auth).status_code == 200
        assert client.get(address).status_code == 401
        assert (
            client.get(f"/api/v1/stream/audio-variants/{uuid4()}", headers=auth).status_code == 404
        )
        denied = client.get(address, headers=auth)
        assert denied.status_code == 503
        assert denied.json()["error"]["code"] == "capability_missing"
        assert denied.headers["retry-after"] == "5"

        def forbidden(*args: object, **kwargs: object) -> None:
            pytest.fail("direct reads must not reach the filesystem")

        monkeypatch.setattr(FilesystemVaultStorage, "open_range", forbidden)
        assert client.get(address, headers={**auth, "Range": "bytes=4-9"}).status_code == 503
        assert client.get(address, headers={**auth, "AutPlay-Audio": "opus-128"}).status_code == 503
