"""Metadata admission races before any provider or child can start."""

from dataclasses import replace
from datetime import datetime, timedelta
from pathlib import Path
from time import monotonic, sleep
from typing import Never
from uuid import uuid4

import pytest
from autplay.adapters.filesystem.ingest_protocol import IngestChildSettings
from autplay.adapters.postgresql.internal_io import PostgresInternalIoBudget, internal_io_usage
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.adapters.postgresql.metadata_execution import (
    MetadataStatus,
    PostgresMetadataExecutionRepository,
)
from autplay.adapters.postgresql.models import JobRow
from autplay.adapters.postgresql.models.jobs import JobAttemptRow
from autplay.adapters.postgresql.provider_maintenance import PostgresProviderMaintenanceRepository
from autplay.application.job_worker import (
    JobExecutionContext,
    JobHandlerRegistry,
    JobLeaseLost,
    JobResourceWait,
    JobWorker,
    JobWorkerSettings,
    WorkerOutcome,
)
from autplay.application.track_metadata import METADATA_JOB
from autplay.domain.jobs import JobLease, RetryPolicy
from autplay.domain.metadata_execution import MetadataExecutionTicket
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.resource_execution import ExitKind, ProcessExitEvidence, ProcessIdentity
from autplay.ports.track_metadata import MetadataProviderError
from autplay.runtime.controlled_metadata import ControlledMetadataHandler
from autplay.runtime.metadata_io import MetadataProcessCoordinator
from sqlalchemy import func, select, text

from .test_internal_io import inventory_ticket
from .test_metadata_execution import MetadataFixture, metadata_budget, metadata_work
from .test_track_metadata import setup
from .test_track_metadata_acquisition import Provider, run

__all__ = ["metadata_budget", "metadata_work"]


@pytest.mark.usefixtures("internal_io_budget")
def test_last_slot_freed_before_defer_preserves_sixth_search(
    database_url: str, tmp_path: Path
) -> None:
    engine, sessions, principal, ref_id, service = setup(database_url)
    try:
        with sessions.begin() as session:
            session.execute(text("UPDATE account.internal_io_policy SET workload_version=3"))
        PostgresInternalIoBudget(sessions).set_limit(uuid4(), 2, 1)
        maintenance = PostgresProviderMaintenanceRepository(sessions)
        scanner = inventory_ticket()
        denied: list[MetadataExecutionTicket] = []
        searches: list[int] = []

        class ReleaseAfterDenial(PostgresMetadataExecutionRepository):
            def prepare(self, ticket: MetadataExecutionTicket) -> MetadataStatus:
                try:
                    return super().prepare(ticket)
                except ResourceAdmissionError as error:
                    assert error.code == "internal_io_busy"
                    maintenance.confirm(
                        scanner, ProcessExitEvidence(ExitKind.NOT_STARTED, b"n" * 32)
                    )
                    denied.append(ticket)
                    raise

        def unexpected_spawn() -> Never:
            raise AssertionError("no metadata child may start without admission")

        repository = ReleaseAfterDenial(sessions)
        coordinator = MetadataProcessCoordinator(
            repository, IngestChildSettings(tmp_path), tree_factory=unexpected_spawn
        )
        controlled = ControlledMetadataHandler(sessions, repository, coordinator)
        provider = Provider()
        provider.search_error = MetadataProviderError("provider_busy", retry_after_seconds=1)

        def handle(context: JobExecutionContext, lease: JobLease) -> None:
            if lease.fence.attempt_no == 6:
                maintenance.prepare(scanner)
                controlled(context, lease)
                raise AssertionError("expected resource wait")
            if denied:
                # The same worker now holds a new lease. A delayed duplicate cannot release it.
                with pytest.raises(JobLeaseLost):
                    repository.defer(denied[0])
            provider.query = None
            try:
                run(service, lease, context, provider)
            finally:
                if provider.query is not None:
                    searches.append(lease.retry_attempt_no)

        worker = JobWorker(
            worker_id="metadata-wait",
            uow_factory=SqlAlchemyJobUnitOfWorkFactory(sessions),
            registry=JobHandlerRegistry({METADATA_JOB: handle}),
            settings=JobWorkerSettings(
                retry_policy=RetryPolicy(
                    max_attempts=6, base_delay=timedelta(seconds=1), max_delay=timedelta(seconds=1)
                )
            ),
        )
        assert service.enqueue_missing(principal.user_id) == 1
        deadline = monotonic() + 40

        def next_outcome() -> WorkerOutcome:
            while monotonic() < deadline:
                tick = worker.run_once()
                assert tick.recovered_count == 0
                if tick.outcome != WorkerOutcome.IDLE:
                    return tick.outcome
                sleep(0.1)
            raise AssertionError("metadata retry did not become runnable")

        for _ in range(5):
            assert next_outcome() == WorkerOutcome.RETRY_SCHEDULED
        outcome = next_outcome()
        assert searches == [1, 2, 3, 4, 5]
        assert len(denied) == 1 and not coordinator.pending()
        job_id = denied[0].fence.job_id
        with sessions() as session:
            assert internal_io_usage(session) == 0
            job = session.get_one(JobRow, job_id)
            assert (outcome, job.state, job.error_code, job.resource_wait_count) == (
                WorkerOutcome.RESOURCE_WAIT,
                "RETRY_WAIT",
                None,
                1,
            )
            assert not job.resource_waiting
        assert next_outcome() == WorkerOutcome.FAILED
        assert searches == [1, 2, 3, 4, 5, 6]
        assert service.get(principal, ref_id)["state"] == "FAILED"
        assert worker.run_once().outcome == WorkerOutcome.IDLE
        with sessions() as session:
            job = session.get_one(JobRow, job_id)
            assert (job.attempt_count, job.resource_wait_count) == (7, 1)
            attempts = session.scalars(
                select(JobAttemptRow)
                .where(JobAttemptRow.job_id == job_id)
                .order_by(JobAttemptRow.attempt_no)
            )
            assert [a.outcome for a in attempts] == [
                *(["RETRYABLE_ERROR"] * 5),
                "RESOURCE_WAIT",
                "TERMINAL_ERROR",
            ]
    finally:
        engine.dispose()


@pytest.mark.usefixtures("metadata_budget")
def test_defer_cannot_release_existing_execution_or_refund_provider_work(
    metadata_work: MetadataFixture,
) -> None:
    repository, ticket = metadata_work.repository, metadata_work.ticket
    refusal = ResourceAdmissionError("internal_io_busy")
    repository.prepare(ticket)
    repository.defer(ticket, refusal=refusal)
    child = ProcessIdentity(4_000_000_000, b"p" * 32)
    repository.start(ticket, child)
    repository.defer(ticket, refusal=refusal)
    repository.confirm(ticket, ProcessExitEvidence(ExitKind.PROCESS_EXIT, b"e" * 32, 0, child))
    repository.defer(ticket, refusal=refusal)
    with metadata_work.sessions() as session:
        job = session.get_one(JobRow, ticket.fence.job_id)
        assert job.state == "RUNNING" and job.resource_wait_count == 0


@pytest.mark.usefixtures("metadata_budget")
def test_only_current_owner_can_defer_after_confirmed_no_spawn(
    metadata_work: MetadataFixture,
) -> None:
    repository, ticket = metadata_work.repository, metadata_work.ticket
    repository.prepare(ticket)
    repository.confirm(ticket, ProcessExitEvidence(ExitKind.NOT_STARTED, b"n" * 32))
    for stale in (
        replace(ticket, user_id=uuid4()),
        replace(ticket, owner_run_id=uuid4()),
        replace(ticket, generation=ticket.generation + 1),
        replace(ticket, authority_generation=ticket.authority_generation + 1),
    ):
        with pytest.raises(JobLeaseLost):
            repository.defer(stale)
    with pytest.raises(JobResourceWait):
        repository.defer(ticket, refusal=ResourceAdmissionError("internal_io_busy"))
    with pytest.raises(JobLeaseLost):
        repository.defer(ticket)
    with metadata_work.sessions() as session:
        job = session.get_one(JobRow, ticket.fence.job_id)
        assert job.state == "RETRY_WAIT" and not job.resource_waiting
        assert job.resource_wait_count == job.attempt_count == 1


@pytest.mark.usefixtures("metadata_budget")
def test_free_slot_and_unrelated_error_do_not_grant_voluntary_wait(
    metadata_work: MetadataFixture,
) -> None:
    repository, ticket = metadata_work.repository, metadata_work.ticket
    repository.defer(ticket)
    repository.defer(ticket, refusal=ResourceAdmissionError("metadata_execution_stale"))
    with metadata_work.sessions() as session:
        job = session.get_one(JobRow, ticket.fence.job_id)
        assert job.state == "RUNNING" and job.resource_wait_count == 0
        assert not job.resource_waiting


@pytest.mark.usefixtures("internal_io_budget")
def test_denial_cannot_release_expired_metadata_lease(database_url: str) -> None:
    engine, sessions, principal, ref_id, service = setup(database_url)
    try:
        assert service.enqueue_missing(principal.user_id) == 1
        with sessions.begin() as session:
            lease = PostgresJobRepository(session).claim(
                worker_id="expired-admission",
                supported=(METADATA_JOB,),
                lease_interval=timedelta(seconds=2),
                limit=1,
            )[0]
        repository = PostgresMetadataExecutionRepository(sessions)
        ticket = repository.plan(
            ref_id, int(str(lease.payload["generation"])), lease.fence, uuid4()
        )
        with pytest.raises(ResourceAdmissionError, match="metadata_budget_unconfigured") as denied:
            repository.prepare(ticket)
        with sessions() as session:
            now = session.scalar(select(func.clock_timestamp()))
            assert isinstance(now, datetime)
        sleep(max(0, (lease.lease_deadline - now).total_seconds()) + 0.05)
        with pytest.raises(JobLeaseLost):
            repository.defer(ticket, refusal=denied.value)
        with sessions() as session:
            job = session.get_one(JobRow, ticket.fence.job_id)
            assert job.state == "RUNNING" and job.resource_wait_count == 0
            assert not job.resource_waiting
    finally:
        engine.dispose()
