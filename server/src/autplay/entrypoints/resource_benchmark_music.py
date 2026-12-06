"""Run the retained Internet acquisition worker on the verified measurement stack."""

import asyncio
from datetime import timedelta
from threading import Event

from sqlalchemy.orm import sessionmaker

from autplay.adapters.postgresql.internet_acquisition import PostgresInternetAcquisitionRepository
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.adapters.postgresql.runtime_database import create_runtime_engine
from autplay.adapters.system import Uuid7Generator
from autplay.application.internet_acquisition import ControlledInternetAcquisitionHandler
from autplay.application.internet_music import INTERNET_ACQUIRE_JOB
from autplay.application.job_worker import JobWorkerSettings, WorkerOutcome
from autplay.domain.jobs import RetryPolicy
from autplay.domain.vault import VaultLimits
from autplay.entrypoints.ingest_composition import worker_process_tree
from autplay.entrypoints.privacy_deletion import enforce_privacy_restore_guard
from autplay.entrypoints.resource_benchmark_topology import require_benchmark_topology
from autplay.entrypoints.resource_composition import ResourceIoRuntime
from autplay.entrypoints.worker_cpu import build_cpu_worker, run_cpu_worker, worker_stop_scope
from autplay.runtime.provider_io import ProviderIoExecutor
from autplay.runtime.settings import load_worker_settings


def run_music(*, once: bool) -> int:
    settings = load_worker_settings()
    require_benchmark_topology(settings)
    tree = worker_process_tree(settings)
    engine = create_runtime_engine(settings)
    try:
        enforce_privacy_restore_guard(settings, engine)
        sessions = sessionmaker(engine, expire_on_commit=False)
        limits = VaultLimits(
            max_object_bytes=settings.vault_max_object_bytes,
            max_chunk_bytes=settings.vault_max_chunk_bytes,
            io_block_bytes=settings.vault_stream_block_bytes,
        )
        runtime = ResourceIoRuntime(settings, maximum=1)
        runtime.start()
        try:
            handler = ControlledInternetAcquisitionHandler(
                PostgresInternetAcquisitionRepository(sessions, limits=limits),
                runtime.service,
                ProviderIoExecutor(
                    runtime.coordinator, root=settings.vault_root, limits=limits, tree_factory=tree
                ),
            )
            worker = build_cpu_worker(
                uow_factory=SqlAlchemyJobUnitOfWorkFactory(sessions),
                ids=Uuid7Generator(),
                handlers={INTERNET_ACQUIRE_JOB: handler},
                worker_id=settings.worker_id,
                settings=JobWorkerSettings(
                    lease_interval=timedelta(seconds=settings.lease_seconds),
                    heartbeat_interval=timedelta(seconds=settings.heartbeat_seconds),
                    idle_poll_interval=timedelta(seconds=settings.poll_interval_seconds),
                    retry_policy=RetryPolicy(max_attempts=12),
                ),
            )
            stop = Event()
            with worker_stop_scope(stop, runtime.coordinator.request_stop):
                if once:
                    result = 0 if worker.run_once().outcome == WorkerOutcome.COMPLETED else 1
                else:
                    run_cpu_worker(worker, stop)
                    result = 0
        finally:
            pending = asyncio.run(runtime.shutdown(timeout=5))
            if pending:
                raise RuntimeError("benchmark_provider_exit_unconfirmed")
        return result
    finally:
        engine.dispose()
