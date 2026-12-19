"""A phone's verified upload, library availability and sync event publish together."""

from __future__ import annotations

import hashlib
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    DeviceRow,
    LibraryEntryRow,
    RecordingCanonicalVariantRow,
    SyncEventRow,
    UploadSessionRow,
    UserSessionRow,
    UserTrackRefRow,
    VaultObjectRow,
)
from autplay.application.music_library import MusicError, MusicLibraryService
from autplay.domain.auth import Principal
from autplay.domain.jobs import JobKey
from autplay.ports.jobs import EnqueueJob
from sqlalchemy import func, select
from sqlalchemy.orm import Session
from starlette.testclient import TestClient

from .test_resource_admission_runtime import AdmissionHarness, admission, present
from .test_resource_upload_http import application

__all__ = ["admission"]


def verified_upload(h: AdmissionHarness, actor: Principal) -> tuple[UUID, UUID, UUID]:
    variant_id = h.variant(actor)
    upload_id = uuid4()
    with h.sessions.begin() as session:
        variant = present(session.get(AudioVariantRow, variant_id))
        obj = present(session.get(VaultObjectRow, variant.vault_object_id))
        ref = present(
            session.scalar(
                select(UserTrackRefRow.user_track_ref_id).where(
                    UserTrackRefRow.recording_id == variant.recording_id,
                    UserTrackRefRow.user_id == actor.user_id,
                )
            )
        )
        job = PostgresJobRepository(session).enqueue(
            EnqueueJob(
                key=JobKey("vault.ingest", 1),
                user_id=actor.user_id,
                payload={"upload_session_id": str(upload_id)},
            )
        )
        now = datetime.now(UTC)
        session.add(
            UploadSessionRow(
                upload_session_id=upload_id,
                user_id=actor.user_id,
                device_id=actor.device_id,
                target_recording_id=variant.recording_id,
                idempotency_key=str(upload_id),
                request_hash=hashlib.sha256(upload_id.bytes).digest(),
                computed_sha256=obj.sha256,
                expected_size=obj.byte_size,
                received_size=obj.byte_size,
                chunk_size=1024,
                chunk_count=1,
                max_chunks=1,
                staging_key=upload_id.hex,
                expires_at=now + timedelta(days=1),
                state="COMMITTED",
                audio_variant_id=variant_id,
                vault_object_id=obj.vault_object_id,
                job_id=job.job_id,
                sealed_at=now,
                completed_at=now,
            )
        )
    return ref, upload_id, variant_id


def projection(h: AdmissionHarness, ref: UUID) -> tuple[str, int, int, int]:
    with h.sessions() as session:
        entry = session.scalars(
            select(LibraryEntryRow).where(LibraryEntryRow.user_track_ref_id == ref)
        ).one()
        canonical = present(
            session.scalar(select(func.count()).select_from(RecordingCanonicalVariantRow))
        )
        events = present(
            session.scalar(
                select(func.count())
                .select_from(SyncEventRow)
                .where(
                    SyncEventRow.aggregate_id == entry.library_entry_id,
                    SyncEventRow.event_type == "LIBRARY_ENTRY_UPSERTED",
                )
            )
        )
        return entry.availability_status, entry.row_version, canonical, events


def test_projection_failure_rolls_back_canonical_before_parallel_retries(
    admission: AdmissionHarness,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    actor = admission.actor()
    ref, upload, variant = verified_upload(admission, actor)
    library = MusicLibraryService(admission.sessions, None)
    project = MusicLibraryService._project_publication

    def abort(session: Session, owner: UUID, track: UUID, source: UUID) -> None:
        project(session, owner, track, source)
        session.flush()
        raise RuntimeError("abort_projection")

    with monkeypatch.context() as patch:
        patch.setattr(MusicLibraryService, "_project_publication", staticmethod(abort))
        with pytest.raises(RuntimeError, match="abort_projection"):
            library.publish(actor, ref, upload)
    assert projection(admission, ref) == ("LOCAL", 1, 0, 0)
    with ThreadPoolExecutor(max_workers=4) as pool:
        replies = [pool.submit(library.publish, actor, ref, upload) for _ in range(4)]
        assert all(reply.result(timeout=12) == variant for reply in replies)
    assert projection(admission, ref) == ("VAULT", 2, 1, 1)


@pytest.mark.parametrize("revoke", ["device", "session"])
def test_already_authenticated_phone_loses_write_access_after_revocation(
    admission: AdmissionHarness,
    tmp_path: Path,
    revoke: str,
) -> None:
    actor = admission.actor()
    ref, upload, _ = verified_upload(admission, actor)
    app, _, control = application(admission, actor, tmp_path)
    try:
        # The HTTP fixture returns the principal captured before revocation.
        with admission.sessions.begin() as session:
            if revoke == "device":
                present(session.get(DeviceRow, actor.device_id)).revoked_at = datetime.now(UTC)
            else:
                present(session.get(UserSessionRow, actor.session_id)).revoked_at = datetime.now(
                    UTC
                )
        path = f"/api/v1/music/user-tracks/{ref}"
        with TestClient(app, headers={"Authorization": "Bearer synthetic-access"}) as client:
            assert client.post(f"{path}/prepare-upload").status_code == 401
            result = client.post(f"{path}/publish-upload", json={"upload_id": str(upload)})
            assert result.status_code == 401
        assert projection(admission, ref) == ("LOCAL", 1, 0, 0)
    finally:
        control.dispose()


def test_writer_holding_device_does_not_deadlock_publication(admission: AdmissionHarness) -> None:
    actor = admission.actor()
    ref, upload, variant = verified_upload(admission, actor)
    service = MusicLibraryService(admission.sessions, None)
    with ThreadPoolExecutor(max_workers=1) as pool, admission.sessions.begin() as writer:
        present(writer.get(DeviceRow, actor.device_id, with_for_update=True))
        reply = pool.submit(service.publish, actor, ref, upload)
        with pytest.raises(MusicError) as busy:
            reply.result(timeout=5)
        assert busy.value.status_code == 503 and busy.value.retryable
    assert projection(admission, ref) == ("LOCAL", 1, 0, 0)
    assert service.publish(actor, ref, upload) == variant
    assert projection(admission, ref) == ("VAULT", 2, 1, 1)
