"""Metadata retry exhaustion across discovery sweeps before the first worker write."""

from collections.abc import Iterator
from datetime import timedelta
from time import monotonic, sleep
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.vault_child import ChildProtocolError
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.adapters.postgresql.metadata_execution import PostgresMetadataExecutionRepository
from autplay.adapters.postgresql.models import (
    JobRow,
    LibraryEntryRow,
    RecordingCanonicalVariantRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.application.job_worker import (
    JobHandlerRegistry,
    JobWorker,
    JobWorkerSettings,
    WorkerOutcome,
)
from autplay.application.track_metadata import METADATA_JOB, TrackMetadataService
from autplay.domain.auth import Principal
from autplay.domain.jobs import RetryPolicy
from autplay.runtime.controlled_metadata import ControlledMetadataHandler
from autplay.runtime.metadata_io import MetadataProcessCoordinator
from sqlalchemy import text
from sqlalchemy.orm import Session, sessionmaker

from .test_track_metadata import setup
from .test_track_metadata_acquisition import claim, native, publish_audio

type Exhausted = tuple[sessionmaker[Session], Principal, UUID, TrackMetadataService, UUID]


def _exhaust(sessions: sessionmaker[Session], ref_id: UUID, variant: UUID) -> None:
    # Fail before the action runs. No audio, provider or external child is needed.
    coordinator = Mock(spec=MetadataProcessCoordinator)
    coordinator.run.side_effect = ChildProtocolError
    handler = ControlledMetadataHandler(
        sessions, PostgresMetadataExecutionRepository(sessions), coordinator
    )
    delay = timedelta(milliseconds=10)
    worker = JobWorker(
        worker_id="metadata-exhaustion",
        uow_factory=SqlAlchemyJobUnitOfWorkFactory(sessions),
        registry=JobHandlerRegistry({METADATA_JOB: handler}),
        settings=JobWorkerSettings(
            retry_policy=RetryPolicy(
                max_attempts=6, base_delay=delay, max_delay=delay, jitter_ratio=0
            )
        ),
    )
    deadline = monotonic() + 30
    for expected in [WorkerOutcome.RETRY_SCHEDULED] * 5 + [WorkerOutcome.FAILED]:
        while (tick := worker.run_once()).outcome == WorkerOutcome.IDLE:
            assert monotonic() < deadline, "retry did not become runnable"
            sleep(0.01)
        assert tick.outcome == expected

    assert coordinator.run.call_count == 6
    with sessions() as session:
        row = session.get_one(TrackMetadataRow, ref_id)
        assert row.job_id is not None
        job = session.get_one(JobRow, row.job_id)
        assert (job.state, job.error_code) == ("FAILED", "job.retry_exhausted")
        assert (job.attempt_count, job.resource_wait_count) == (6, 0)
        for attempt, call in enumerate(coordinator.run.call_args_list, start=1):
            ticket = call.args[0]
            assert (ticket.fence.job_id, ticket.fence.attempt_no) == (job.job_id, attempt)
            assert ticket.audio.audio_variant_id == variant


@pytest.fixture
def exhausted(database_url: str) -> Iterator[Exhausted]:
    engine, sessions, principal, ref_id, service = setup(database_url)
    try:
        variant = publish_audio(sessions, principal, ref_id)
        assert service.enqueue_missing(principal.user_id) == 1
        _exhaust(sessions, ref_id, variant)
        yield sessions, principal, ref_id, service, variant
    finally:
        engine.dispose()


def test_sweep_cannot_reset_exhausted_vault_attempts(exhausted: Exhausted) -> None:
    sessions, principal, ref_id, service, _ = exhausted
    for _ in range(2):
        assert service.enqueue_missing(principal.user_id) == 0
        assert service.get(principal, ref_id)["state"] == "FAILED"
    with sessions() as session:
        assert session.get_one(TrackMetadataRow, ref_id).generation == 1


def test_exhausted_vault_track_does_not_consume_discovery_limit(exhausted: Exhausted) -> None:
    sessions, principal, ref_id, service, _ = exhausted
    with sessions.begin() as session:
        older = UserTrackRefRow(
            user_id=principal.user_id,
            raw_title="Older",
            raw_artist="Other",
            resolution_status="UNRESOLVED",
            created_at=session.get_one(UserTrackRefRow, ref_id).created_at - timedelta(days=1),
        )
        session.add(older)
        session.flush()
        session.add(
            LibraryEntryRow(
                user_id=principal.user_id,
                user_track_ref_id=older.user_track_ref_id,
                source="IMPORT",
                availability_status="LOCAL",
            )
        )
    assert service.enqueue_missing(principal.user_id, limit=1) == 1
    lease, _ = claim(sessions)
    assert lease.payload["user_track_ref_id"] == str(older.user_track_ref_id)
    assert service.get(principal, ref_id)["state"] == "FAILED"


def _replace_variant(
    sessions: sessionmaker[Session], principal: Principal, ref_id: UUID, variant: UUID
) -> UUID:
    with sessions.begin() as session:
        session.execute(
            text("DELETE FROM vault.recording_canonical_variant WHERE audio_variant_id=:id"),
            {"id": variant},
        )
    replacement = publish_audio(sessions, principal, ref_id)
    assert replacement != variant
    return replacement


@pytest.mark.parametrize("change", ["audio", "tags", "refresh"])
def test_new_input_can_restart_exhausted_vault_track(exhausted: Exhausted, change: str) -> None:
    sessions, principal, ref_id, service, variant = exhausted
    service.reconcile_finished(principal.user_id)
    failed = service.get(principal, ref_id)
    assert failed["state"] == "FAILED"
    if change == "audio":
        _replace_variant(sessions, principal, ref_id, variant)
        assert service.enqueue_missing(principal.user_id) == 1
    elif change == "tags":
        service.accept_acquisition(principal, ref_id, operation_id=uuid4(), evidence=native())
    else:
        service.command(
            principal,
            ref_id,
            operation_id=uuid4(),
            expected_revision=failed["revision"],
            action="REFRESH",
        )
    assert service.enqueue_missing(principal.user_id) == 0
    lease, _ = claim(sessions)
    assert lease.payload["user_track_ref_id"] == str(ref_id)
    assert lease.payload["generation"] == 2
    assert lease.retry_attempt_no == 1


@pytest.mark.parametrize("origin", ["legacy_same", "legacy_replaced", "local"])
def test_exhaustion_across_upgrade_and_publication(database_url: str, origin: str) -> None:
    engine, sessions, principal, ref_id, service = setup(database_url)
    try:
        variant = None if origin == "local" else publish_audio(sessions, principal, ref_id)
        assert service.enqueue_missing(principal.user_id) == 1
        with sessions.begin() as session:
            job_id = session.get_one(TrackMetadataRow, ref_id).job_id
            assert job_id is not None
            job = session.get_one(JobRow, job_id)
            assert isinstance(job.payload, dict)
            if variant is None:
                # The key exists and records that no Vault variant was requested at enqueue.
                assert job.payload["requested_audio_variant_id"] is None
            else:
                # Reproduce a pending pre-upgrade job, preserving all authority fields.
                assert job.payload["requested_audio_variant_id"] == str(variant)
                legacy = dict(job.payload)
                del legacy["requested_audio_variant_id"]
                job.payload = legacy
        if variant is None:
            # Publish before exhaustion to distinguish explicit null from the legacy fallback.
            variant = publish_audio(sessions, principal, ref_id)
        _exhaust(sessions, ref_id, variant)
        if origin == "legacy_replaced":
            variant = _replace_variant(sessions, principal, ref_id, variant)
        with sessions() as session:
            job = session.get_one(JobRow, job_id)
            recording = session.get_one(UserTrackRefRow, ref_id).recording_id
            assert recording is not None
            canonical = session.get_one(RecordingCanonicalVariantRow, recording)
            assert canonical.audio_variant_id == variant
            finished = job.completed_at or job.updated_at
            assert (canonical.selected_at > finished) == (origin == "legacy_replaced")
        if origin == "legacy_same":
            assert service.enqueue_missing(principal.user_id) == 0
            assert service.get(principal, ref_id)["state"] == "FAILED"
        else:
            assert service.enqueue_missing(principal.user_id) == 1
            assert service.enqueue_missing(principal.user_id) == 0
            lease, _ = claim(sessions)
            assert lease.payload["user_track_ref_id"] == str(ref_id)
            assert lease.payload["requested_audio_variant_id"] == str(variant)
            assert lease.payload["generation"] == 2
            assert lease.retry_attempt_no == 1
    finally:
        engine.dispose()
