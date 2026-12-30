"""Bind a single Vault pass to its exact CPU lease and the shared maintenance slot."""

from collections.abc import Callable
from dataclasses import asdict
from pathlib import Path
from typing import cast
from uuid import UUID

from sqlalchemy import func, select
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.models import JobRow, UserAccountRow
from autplay.adapters.postgresql.provider_maintenance import PostgresProviderMaintenanceRepository
from autplay.application.job_worker import JobExecutionContext, JobLeaseLost
from autplay.application.vault_integrity import VaultAction, VaultIntegrityService, VaultProgress
from autplay.application.vault_integrity_jobs import ACTIONS, INTEGRITY
from autplay.domain.jobs import (
    JobCancellationRequested,
    JobLease,
    RetryableJobError,
    TerminalJobError,
)
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.vault import VaultLimits
from autplay.runtime.vault_integrity import ProcessVaultIntegrity


class VaultIntegrityHandler:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        root: Path,
        *,
        replica_root: Path | None,
        reserve_bytes: int,
        limits: VaultLimits,
        controlled: bool,
        stop_requested: Callable[[], bool],
    ) -> None:
        self.sessions, self.root, self.replica_root = sessions, root, replica_root
        self.reserve, self.limits, self.controlled = reserve_bytes, limits, controlled
        self.service = VaultIntegrityService(
            sessions,
            root,
            replica_root=replica_root,
            reserve_bytes=reserve_bytes,
            limits=limits,
            controlled=controlled,
        )
        self.stop_requested = stop_requested
        self._active: ProcessVaultIntegrity | None = None

    def shutdown(self, timeout: float) -> tuple[UUID, ...]:
        child = self._active
        return child.shutdown(timeout=timeout) if child else ()

    def __call__(self, context: JobExecutionContext, lease: JobLease) -> None:
        action, revision = lease.payload.get("action"), lease.payload.get("revision")
        fence = lease.fence
        if (
            lease.key != INTEGRITY
            or action not in ACTIONS
            or not isinstance(revision, str)
            or not lease.user_id
            or context.fence != fence
        ):
            raise TerminalJobError("vault.authority_lost")
        if self._active and self._active.pending():
            raise TerminalJobError("vault.execution_unconfirmed")

        def guard(session: Session) -> None:
            context.raise_if_cancelled()
            if self.stop_requested():
                raise TerminalJobError("vault.interrupted")
            owner = session.get(UserAccountRow, lease.user_id, with_for_update={"read": True})
            if (
                not owner
                or owner.status != "ACTIVE"
                or owner.role != "OWNER"
                or owner.deleted_at is not None
            ):
                raise TerminalJobError("vault.authority_lost")
            job = session.scalar(
                select(JobRow)
                .where(
                    JobRow.job_id == fence.job_id,
                    JobRow.state == "RUNNING",
                    JobRow.lease_owner == fence.worker_id,
                    JobRow.attempt_count == fence.attempt_no,
                    JobRow.lease_deadline > func.clock_timestamp(),
                )
                .with_for_update()
            )
            if not job:
                raise JobLeaseLost
            if job.cancel_requested_at is not None:
                raise JobCancellationRequested
            if (
                job.user_id != lease.user_id
                or job.job_type != INTEGRITY.job_type
                or job.schema_version != 1
                or job.payload != lease.payload
            ):
                raise TerminalJobError("vault.authority_lost")

        def checkpoint(progress: VaultProgress) -> None:
            context.checkpoint(
                asdict(progress), progress_current=progress.checked, progress_total=progress.total
            )

        target: Callable[[Session], None] | None = None

        def bind(check: Callable[[Session], None]) -> None:
            nonlocal target
            target = check

        authority_error: JobLeaseLost | JobCancellationRequested | TerminalJobError | None = None

        def authorize(digest: bytes | None, size: int) -> None:
            nonlocal authority_error
            try:
                check_authority(digest)
            except (JobLeaseLost, JobCancellationRequested, TerminalJobError) as error:
                authority_error = error
                raise
            except SQLAlchemyError as error:
                authority_error = TerminalJobError("vault.database")
                raise authority_error from error

        def check_authority(digest: bytes | None) -> None:
            with self.sessions.begin() as session:
                if digest is not None:
                    if action != "RESTORE" or target is None:
                        raise TerminalJobError("vault.authority_lost")
                    target(session)
                else:
                    guard(session)

        child = (
            ProcessVaultIntegrity(
                PostgresProviderMaintenanceRepository(self.sessions),
                self.root,
                job_id=fence.job_id,
                replica_root=self.replica_root if action == "RESTORE" else None,
                reserve_bytes=self.reserve,
                limits=self.limits,
                authorize=authorize,
            )
            if self.controlled
            else None
        )
        self._active = child
        try:
            with self.sessions.begin() as session:
                guard(session)
            self.service.run(
                cast(VaultAction, action),
                revision=revision,
                operation_id=fence.job_id,
                checkpoint=checkpoint,
                guard=guard,
                io=child,
                authorize=bind,
            )
            if child:
                child.finish()
        except ResourceAdmissionError as error:
            if authority_error is not None:
                raise authority_error from error
            # Only a pre-admission refusal is eligible for automatic retry.
            if error.code in ("maintenance_busy", "internal_io_busy"):
                raise RetryableJobError("vault.maintenance_busy") from error
            raise TerminalJobError("vault.storage_unavailable") from error
        except SQLAlchemyError as error:
            raise TerminalJobError("vault.database") from error
        finally:
            if child and child.shutdown(timeout=5):
                raise TerminalJobError("vault.execution_unconfirmed")
            self._active = None
