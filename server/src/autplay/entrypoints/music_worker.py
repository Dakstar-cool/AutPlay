"""CPU acquisition with an explicit compatibility path for unmeasured installations."""

import asyncio
from threading import Event
from uuid import UUID

from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.internet_acquisition import PostgresInternetAcquisitionRepository
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.adapters.postgresql.readiness import PostgreSQLReadinessProbe
from autplay.adapters.postgresql.resource_limits import require_unmeasured_vault
from autplay.adapters.postgresql.runtime_database import create_runtime_engine
from autplay.adapters.system import Uuid7Generator
from autplay.application.internet_acquisition import ControlledInternetAcquisitionHandler
from autplay.application.internet_music import (
    INTERNET_ACQUIRE_JOB,
    InternetMusicHandler,
    InternetMusicService,
)
from autplay.application.job_worker import JobExecutionContext, JobHandler, JobWorkerSettings
from autplay.application.shared_acquisition import AgentRecording, SharedAcquisition
from autplay.application.vault_uploads import VaultNotFoundError
from autplay.domain.jobs import JobLease, RetryableJobError, RetryPolicy, TerminalJobError
from autplay.domain.resource_admission import AcquisitionClaim
from autplay.entrypoints.catalog_composition import catalog_process_tree
from autplay.entrypoints.composition import _vault_limits, build_vault_http_service
from autplay.entrypoints.privacy_deletion import enforce_privacy_restore_guard
from autplay.entrypoints.resource_composition import ResourceIoRuntime
from autplay.entrypoints.worker_cpu import build_cpu_worker, run_cpu_worker, worker_stop_scope
from autplay.runtime.provider_io import ProviderIoExecutor
from autplay.runtime.settings import load_api_settings


class MusicSourceRouter:
    def __init__(
        self,
        native: JobHandler,
        repository: PostgresInternetAcquisitionRepository,
        agent: SharedAcquisition | None,
    ) -> None:
        self.native, self.repository, self.agent = native, repository, agent

    def __call__(self, context: JobExecutionContext, lease: JobLease) -> None:
        if lease.payload.get("agent") is not True:
            self.native(context, lease)
            return
        if context.fence != lease.fence:
            raise TerminalJobError("music_acquisition_invalid")
        try:
            identity = UUID(str(lease.payload["acquisition_id"]))
        except (ValueError, KeyError) as error:
            raise TerminalJobError("music_acquisition_invalid") from error
        claim = AcquisitionClaim(lease.fence, "INTERNET_ACQUISITION", identity)
        try:
            context.raise_if_cancelled()
            selection = self.repository.agent_selection(claim)
            if selection is None:
                return
            actor, snapshot = selection
            if self.agent is None:
                raise RetryableJobError("agent_unavailable")
            item = AgentRecording.from_candidate(snapshot)
            if item is None:
                try:
                    request_id = UUID(str(snapshot.get("candidate_id"))[6:])
                except ValueError:
                    raise TerminalJobError("agent_recording_not_authorized") from None
                self.agent.cancel(actor, lease.fence.job_id, request_id)
                raise TerminalJobError("agent_recording_not_authorized")
            result = self.agent.acquire(actor, context, item, waits=lease.resource_wait_count)
            context.raise_if_cancelled()
            self.repository.agent_selection(claim, published=(result.ref, result.variant))
        except VaultNotFoundError as error:
            self.repository.record_error(claim, "agent_publication_missing", terminal=True)
            raise TerminalJobError("agent_publication_missing") from error
        except (TerminalJobError, RetryableJobError) as error:
            self.repository.record_error(
                claim, error.error.code, terminal=isinstance(error, TerminalJobError)
            )
            raise


def main() -> None:
    settings = load_api_settings()
    if not settings.internet_music_enabled:
        raise RuntimeError("music_search_disabled")
    engine = create_runtime_engine(settings)
    runtime = None
    try:
        enforce_privacy_restore_guard(settings, engine)
        if not PostgreSQLReadinessProbe(engine).check().ready:
            raise RuntimeError("music_worker_not_ready")
        sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
        handler: JobHandler
        direct = settings.direct_vault_upload_enabled
        if direct:
            with sessions() as preflight:
                require_unmeasured_vault(preflight)
            handler = InternetMusicHandler(
                InternetMusicService(sessions, build_vault_http_service(settings, engine))
            )
        else:
            tree = catalog_process_tree(settings)
            limits = _vault_limits(settings)
            runtime = ResourceIoRuntime(settings, maximum=1)
            runtime.start()
            handler = ControlledInternetAcquisitionHandler(
                PostgresInternetAcquisitionRepository(sessions, limits=limits),
                runtime.service,
                ProviderIoExecutor(
                    runtime.coordinator, root=settings.vault_root, limits=limits, tree_factory=tree
                ),
            )
        root, owner = (
            settings.catalogue_acquisition_control_root,
            settings.catalogue_acquisition_owner_id,
        )
        agent = SharedAcquisition(root, owner, sessions) if root and owner else None
        handler = MusicSourceRouter(handler, PostgresInternetAcquisitionRepository(sessions), agent)
        worker = build_cpu_worker(
            uow_factory=SqlAlchemyJobUnitOfWorkFactory(sessions, direct_vault=direct),
            ids=Uuid7Generator(),
            handlers={INTERNET_ACQUIRE_JOB: handler},
            settings=JobWorkerSettings(retry_policy=RetryPolicy(max_attempts=12)),
        )
        if runtime is None:
            run_cpu_worker(worker)
        else:
            stop = Event()
            with worker_stop_scope(stop, runtime.coordinator.request_stop):
                run_cpu_worker(worker, stop)
    finally:
        try:
            if (
                runtime is not None
                and not runtime.disposed
                and asyncio.run(runtime.shutdown(timeout=5))
            ):
                raise RuntimeError("music_provider_exit_unconfirmed")
        finally:
            engine.dispose()


if __name__ == "__main__":
    main()
