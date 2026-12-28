"""Queue recovery, consumer ownership and durable cancellation on PostgreSQL."""

from collections import Counter
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import CatalogDownloadRow, InternetAcquisitionRow, JobRow
from autplay.adapters.postgresql.models.resource_admission import ResourceAdmissionRow
from autplay.application.acquisition_progress import receipt
from autplay.application.catalog_downloads import CatalogDownloads
from autplay.application.internet_music import INTERNET_ACQUIRE_JOB, InternetMusicService
from autplay.application.music_library import MusicError
from autplay.domain.jobs import LeaseTransition
from autplay.domain.resource_admission import AcquisitionClaim, AdmissionState
from sqlalchemy import func, select

from .test_music_library import Provider
from .test_resource_admission_runtime import AdmissionHarness, admission

__all__ = ["admission"]


def test_reconcile_81_downloads_and_seven_imports_after_restart(
    admission: AdmissionHarness,
) -> None:
    actor = admission.actor()
    service = InternetMusicService(admission.sessions, object(), Provider())
    search = UUID(service.search(actor, "test", uuid4())["search_id"])
    keys = [uuid4() for _ in range(88)]
    with admission.sessions.begin() as session:
        for index, key in enumerate(keys):
            state = ("RUNNING", "RETRY_WAIT")[index] if index < 2 else "FAILED"
            now = datetime.now(UTC)
            job = JobRow(
                job_type="music.internet.acquire",
                schema_version=1,
                user_id=actor.user_id,
                payload={"acquisition_id": str(key)},
                state=state,
                attempt_count=1,
            )
            if state == "RUNNING":
                job.lease_owner = "recovery"
                job.lease_deadline = now + timedelta(minutes=1)
                job.heartbeat_at = now
            session.add(job)
            session.flush()
            session.add(
                InternetAcquisitionRow(
                    acquisition_id=key,
                    job_id=job.job_id,
                    user_id=actor.user_id,
                    device_id=actor.device_id,
                    search_id=search,
                    candidate_id=f"track{index:06d}",
                    selected_snapshot={"title": "Test"},
                    state="DOWNLOADING" if index < 81 else "PROCESSING",
                )
            )
    restarted = InternetMusicService(admission.sessions, object(), Provider())
    views = [restarted.status(actor, key) for key in keys]
    assert Counter(view["progress"]["state"] for view in views) == {
        "RUNNING": 1,
        "RETRY_WAIT": 1,
        "FAILED": 86,
    }
    assert sum(view["state"] == "FAILED" for view in views) == 86
    with admission.sessions() as session:
        assert session.scalar(select(func.count()).select_from(JobRow)) == 88
        assert session.get_one(InternetAcquisitionRow, keys[4]).state == "DOWNLOADING"


def test_device_publication_and_receipt_rollback_together(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
    from autplay.adapters.postgresql.models import (
        AudioVariantRow,
        LibraryEntryRow,
        SyncEventRow,
        UploadSessionRow,
    )
    from autplay.application.internet_music import InternetMusicHandler
    from autplay.application.job_worker import JobExecutionContext
    from autplay.application.music_library import MusicLibraryService

    from .test_track_metadata import setup
    from .test_track_metadata_acquisition import publish_audio

    engine, sessions, actor, ref_id, _ = setup(database_url)
    try:
        service = InternetMusicService(sessions, object(), Provider())
        search = UUID(service.search(actor, "test", uuid4())["search_id"])
        identity = UUID(service.select(actor, search, "candidate00")["acquisition_id"])
        variant_id = publish_audio(sessions, actor, ref_id)
        now = datetime.now(UTC)
        upload = uuid4()
        with sessions.begin() as session:
            source = session.get_one(InternetAcquisitionRow, identity)
            variant = session.get_one(AudioVariantRow, variant_id)
            child = JobRow(
                job_type="vault.ingest",
                schema_version=1,
                user_id=actor.user_id,
                payload={"upload_session_id": str(upload)},
                state="COMPLETED",
                completed_at=now,
            )
            session.add(child)
            session.flush()
            session.add(
                UploadSessionRow(
                    upload_session_id=upload,
                    user_id=actor.user_id,
                    actor_kind="DEVICE",
                    device_id=actor.device_id,
                    target_recording_id=variant.recording_id,
                    idempotency_key=str(upload),
                    request_hash=b"r" * 32,
                    computed_sha256=b"d" * 32,
                    expected_size=1024,
                    received_size=1024,
                    chunk_size=1024,
                    max_chunks=1,
                    chunk_count=1,
                    staging_key=upload.hex,
                    state="COMMITTED",
                    job_id=child.job_id,
                    audio_variant_id=variant_id,
                    vault_object_id=variant.vault_object_id,
                    sealed_at=now,
                    completed_at=now,
                    expires_at=now + timedelta(days=1),
                )
            )
            session.flush()
            source.upload_id, source.user_track_ref_id, source.state = upload, ref_id, "PROCESSING"
            entry = session.scalars(
                select(LibraryEntryRow).where(LibraryEntryRow.user_track_ref_id == ref_id)
            ).one()
            entry.availability_status = "PENDING"
            lease = PostgresJobRepository(session).claim(
                worker_id="publication",
                supported=(INTERNET_ACQUIRE_JOB,),
                lease_interval=timedelta(minutes=1),
                limit=1,
            )[0]
        context = JobExecutionContext(
            uow_factory=SqlAlchemyJobUnitOfWorkFactory(sessions),
            fence=lease.fence,
            lease_interval=timedelta(minutes=1),
        )
        handler = InternetMusicHandler(service)
        project = MusicLibraryService._project_publication
        from sqlalchemy.orm import Session

        def fail_after_sync(db: Session, user: UUID, ref: UUID, uploaded: UUID) -> None:
            project(db, user, ref, uploaded)
            raise RuntimeError("interrupted")

        with monkeypatch.context() as patch:
            patch.setattr(
                MusicLibraryService, "_project_publication", staticmethod(fail_after_sync)
            )
            with pytest.raises(RuntimeError, match="interrupted"):
                handler._publish(identity, context, ref_id, upload)
        with sessions() as session:
            assert session.get_one(InternetAcquisitionRow, identity).state == "PROCESSING"
            assert (
                session.scalar(
                    select(LibraryEntryRow.availability_status).where(
                        LibraryEntryRow.user_track_ref_id == ref_id
                    )
                )
                == "PENDING"
            )
        for _ in range(2):
            handler._publish(identity, context, ref_id, upload)
        assert service.status(actor, identity)["state"] == "READY"
        with sessions() as session:
            assert (
                session.scalar(
                    select(func.count())
                    .select_from(SyncEventRow)
                    .where(SyncEventRow.event_type == "LIBRARY_ENTRY_UPSERTED")
                )
                == 1
            )
    finally:
        engine.dispose()


def test_cancel_after_lost_selection_response(admission: AdmissionHarness) -> None:
    actor, operation = admission.actor(), uuid4()
    service = InternetMusicService(admission.sessions, object(), Provider())
    downloads = CatalogDownloads(admission.sessions, Mock(), Mock(), service)
    downloads.preview(actor, operation, "artist", uuid4(), False)
    search = UUID(service.search(actor, "test", uuid4())["search_id"])
    selection = service.select(actor, search, "candidate00", catalog_operation=operation)
    assert downloads.command(actor, operation, "cancel")["phase"] == "cancelled"
    assert (
        service.status(actor, UUID(selection["acquisition_id"]))["error_code"]
        == "music_acquisition_cancelled"
    )


def test_heartbeat_does_not_mask_stalled_bytes_or_condemn_imports() -> None:
    now = datetime.now(UTC)
    old = (now - timedelta(hours=2)).isoformat()
    job = JobRow(
        state="RUNNING",
        attempt_count=3,
        heartbeat_at=now,
        lease_deadline=now + timedelta(seconds=30),
        checkpoint={
            "checkpoint_at": old,
            "stage_changed_at": old,
            "last_byte_at": old,
            "stage": "UPLOADING",
            "accepted_bytes": 8192,
        },
    )
    assert receipt(job, now)["review"] == "progress_overdue"
    assert receipt(job, now)["last_byte_at"] == old
    job.checkpoint = {"stage": "PROCESSING", "checkpoint_at": old}
    assert "review" not in receipt(job, now)
    job.lease_deadline = now
    assert receipt(job, now)["state"] == "RECOVERY_PENDING"
    job.state = "PAUSED"
    assert receipt(job, now)["state"] == "PAUSED"


@pytest.mark.parametrize("recipient", ["exclusive", "catalogue", "direct", "running"])
def test_cancel_detaches_only_last_catalogue_consumer(
    admission: AdmissionHarness, recipient: str
) -> None:
    actor = admission.actor()
    service = InternetMusicService(admission.sessions, object(), Provider())
    downloads = CatalogDownloads(admission.sessions, Mock(), Mock(), service)
    search = UUID(service.search(actor, "test", uuid4())["search_id"])
    operations = [uuid4(), uuid4()] if recipient == "catalogue" else [uuid4()]
    for operation in operations:
        downloads.preview(actor, operation, "artist", uuid4(), False)
        chosen = service.select(actor, search, "candidate00", catalog_operation=operation)
        with admission.sessions.begin() as session:
            row = session.get_one(CatalogDownloadRow, operation)
            row.document = {
                **row.document,
                "phase": "downloading",
                "recordings": {
                    str(uuid4()): {
                        "title": "Test",
                        "state": "queued",
                        "acquisition": chosen["acquisition_id"],
                    }
                },
            }
    identity = UUID(chosen["acquisition_id"])
    if recipient == "direct":
        assert service.select(actor, search, "candidate00") == chosen
    if recipient == "running":
        with admission.sessions.begin() as session:
            repo = PostgresJobRepository(session)
            lease = repo.claim(
                worker_id="worker",
                supported=(INTERNET_ACQUIRE_JOB,),
                lease_interval=timedelta(minutes=1),
                limit=1,
            )[0]
            repo.save_checkpoint(
                lease.fence, {"stage": "DOWNLOADING"}, progress_current=None, progress_total=None
            )
        admission.budget(transfers=1)
        claim = AcquisitionClaim(lease.fence, "INTERNET_ACQUISITION", identity)
        assert admission.service.acquire_worker(claim).operation.state is AdmissionState.ACTIVE
    for operation in operations:
        expected = "cancelling" if recipient == "running" else "cancelled"
        assert downloads.command(actor, operation, "cancel")["phase"] == expected
        assert downloads.command(actor, operation, "cancel")["phase"] == expected
        if recipient == "catalogue" and operation == operations[0]:
            assert service.status(actor, identity)["state"] == "QUEUED"
    if recipient == "running":
        with pytest.raises(MusicError, match="music_search_expired"):
            service.select(actor, search, "candidate00")
        with admission.sessions.begin() as session:
            slot = session.get_one(ResourceAdmissionRow, claim.request.operation_id)
            assert slot.state == "EXPIRED" and slot.terminal_at is not None
            assert PostgresJobRepository(session).complete(lease.fence) is LeaseTransition.CANCELLED
        assert downloads.command(actor, operation, "status")["phase"] == "cancelled"
        assert downloads.command(actor, operation, "advance")["phase"] == "cancelled"
    result = service.status(actor, identity)
    if recipient == "direct":
        assert result["state"] == "QUEUED"
    else:
        assert result["error_code"] == "music_acquisition_cancelled"


def test_cancel_waits_for_agent_acknowledgement(admission: AdmissionHarness) -> None:
    actor, operation = admission.actor(), uuid4()
    control = Mock()
    downloads = CatalogDownloads(
        admission.sessions, Mock(), Mock(), Mock(), catalogue_acquisition=control
    )
    downloads.preview(actor, operation, "artist", uuid4(), False)
    with admission.sessions.begin() as session:
        row = session.get_one(CatalogDownloadRow, operation)
        row.document = {
            **row.document,
            "phase": "paused",
            "operator_submitted": True,
            "recordings": {str(uuid4()): {"operator_card": {"test": True}, "state": "available"}},
        }
    control.catalogue_cancelled.return_value = False
    for action in ("cancel", "cancel", "resume", "advance"):
        assert downloads.command(actor, operation, action)["phase"] == "cancelling"
    assert control.control_catalogue.call_count == 1
    assert control.control_catalogue.call_args.args[-1] == "cancel"
    control.catalogue_cancelled.return_value = True
    assert downloads.command(actor, operation, "advance")["phase"] == "cancelled"
