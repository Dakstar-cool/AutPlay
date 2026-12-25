"""Fenced PostgreSQL runtime repository for durable jobs."""

from __future__ import annotations

import json
from collections.abc import Collection, Mapping
from datetime import UTC, datetime, timedelta
from typing import Any, Final, cast
from uuid import UUID

from sqlalchemy import bindparam, text
from sqlalchemy.dialects.postgresql import INTERVAL, JSONB, TIMESTAMP
from sqlalchemy.engine import RowMapping
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.dispatch_limits import (
    JOB_CLASS_SQL,
    JOB_TYPES,
    job_counts,
    read_control,
)
from autplay.adapters.postgresql.resource_limits import (
    lock_resource_admission,
    require_unmeasured_vault,
)
from autplay.domain.jobs import (
    MAX_WORKER_ID_LENGTH,
    CancelRequestResult,
    CheckpointSaved,
    Heartbeat,
    JobAttemptOutcome,
    JobError,
    JobKey,
    JobLease,
    JobPersistenceInvariantError,
    JobState,
    JsonValue,
    LeaseFence,
    LeaseTransition,
    ResourceWaitTransition,
    RetryPolicy,
    TerminalJobError,
    validate_job_document,
)
from autplay.ports.jobs import (
    EnqueueJob,
    EnqueueResult,
    JobIdempotencyConflict,
    RecoveredJob,
)

_MAX_CLAIM_BATCH: Final = 100
_MAX_RECOVERY_BATCH: Final = 100
_MAX_LEASE_INTERVAL: Final = timedelta(hours=1)
_MAX_IDEMPOTENCY_SCOPE_LENGTH: Final = 100
_MAX_IDEMPOTENCY_KEY_LENGTH: Final = 200

_ENQUEUE = text(
    """
    INSERT INTO jobs.job (
        job_type, schema_version, user_id, priority, scheduled_at,
        idempotency_scope, idempotency_key, payload
    ) VALUES (
        :job_type, :schema_version, :user_id, :priority,
        COALESCE(:scheduled_at, now()), :idempotency_scope, :idempotency_key,
        :payload
    )
    ON CONFLICT (idempotency_scope, idempotency_key)
        WHERE idempotency_key IS NOT NULL
    DO NOTHING
    RETURNING job_id
    """
).bindparams(
    bindparam("scheduled_at", type_=TIMESTAMP(timezone=True)),
    bindparam("payload", type_=JSONB()),
)

_FIND_IDEMPOTENT = text(
    """
    SELECT job_id, job_type, schema_version, user_id, priority,
           scheduled_at, created_at, payload
    FROM jobs.job
    WHERE idempotency_scope = :idempotency_scope
      AND idempotency_key = :idempotency_key
    """
)

# A row lock may outlive the lease. Check the wall clock only after FOR UPDATE
# has returned the current attempt, even if the transaction began much earlier.
_CHECK_LEASE: Final = """
    WITH locked AS MATERIALIZED (
        SELECT job_id, lease_deadline, cancel_requested_at
        FROM jobs.job
        WHERE job_id = :job_id
          AND state = 'RUNNING'
          AND lease_owner = :worker_id
          AND attempt_count = :attempt_no
        FOR UPDATE
    ), checked AS MATERIALIZED (
        SELECT *, clock_timestamp() AS checked_at FROM locked
    )
    """

_HEARTBEAT = text(
    _CHECK_LEASE
    + """
    UPDATE jobs.job AS j
    SET heartbeat_at = checked.checked_at,
        lease_deadline = checked.checked_at + :lease_interval
    FROM checked
    WHERE j.job_id = checked.job_id AND checked.lease_deadline > checked.checked_at
    RETURNING j.lease_deadline, j.cancel_requested_at
    """
).bindparams(bindparam("lease_interval", type_=INTERVAL()))

_SAVE_CHECKPOINT = text(
    _CHECK_LEASE
    + """
    UPDATE jobs.job AS j
    SET checkpoint = CASE WHEN job_type = 'music.internet.acquire'
        THEN (CAST(:checkpoint AS jsonb) - 'catalogue_consumers' - 'follow_until') ||
            CASE WHEN checkpoint ? 'catalogue_consumers'
                THEN jsonb_build_object('catalogue_consumers',checkpoint->'catalogue_consumers')
                ELSE '{}'::jsonb END ||
            CASE WHEN checkpoint ? 'follow_until'
                THEN jsonb_build_object('follow_until',checkpoint->'follow_until')
                ELSE '{}'::jsonb END
        ELSE :checkpoint END,
        progress_current = :progress_current,
        progress_total = :progress_total
    FROM checked
    WHERE j.job_id = checked.job_id AND checked.lease_deadline > checked.checked_at
    RETURNING j.cancel_requested_at
    """
).bindparams(bindparam("checkpoint", type_=JSONB()))

_LOCK_ACTIVE_LEASE = text(
    _CHECK_LEASE
    + """
    SELECT cancel_requested_at FROM checked WHERE lease_deadline > checked_at
    """
)

_CLOSE_ATTEMPT = text(
    """
    UPDATE jobs.job_attempt
    SET finished_at = clock_timestamp(),
        outcome = :outcome,
        error_code = :error_code,
        metrics = :metrics
    WHERE job_id = :job_id
      AND attempt_no = :attempt_no
      AND worker_id = :worker_id
      AND finished_at IS NULL
      AND outcome IS NULL
    RETURNING job_attempt_id
    """
).bindparams(bindparam("metrics", type_=JSONB()))

_SET_JOB_STATE = text(
    """
    UPDATE jobs.job
    SET state = :state,
        resource_waiting = false,
        resource_wake_until = NULL,
        scheduled_at = CASE
            WHEN :state = 'RETRY_WAIT' THEN clock_timestamp() + :retry_delay
            ELSE scheduled_at
        END,
        lease_owner = NULL,
        lease_deadline = NULL,
        heartbeat_at = NULL,
        completed_at = CASE
            WHEN :state IN ('COMPLETED', 'FAILED', 'CANCELLED') THEN clock_timestamp()
            ELSE NULL
        END,
        error_code = :error_code,
        error_detail = :error_detail
    WHERE job_id = :job_id
      AND state = 'RUNNING'
      AND lease_owner = :worker_id
      AND attempt_count = :attempt_no
    RETURNING job_id
    """
).bindparams(
    bindparam("retry_delay", type_=INTERVAL()),
    bindparam("error_detail", type_=JSONB()),
)

_LOCK_OWNER_JOB = text(
    """
    SELECT state
    FROM jobs.job
    WHERE job_id = :job_id AND user_id = :owner_user_id
    FOR UPDATE
    """
)

_REQUEST_RUNNING_CANCEL = text(
    """
    UPDATE jobs.job
    SET cancel_requested_at = COALESCE(cancel_requested_at, now())
    WHERE job_id = :job_id
      AND user_id = :owner_user_id
      AND state = 'RUNNING'
    RETURNING job_id
    """
)

_CANCEL_PENDING_JOB = text(
    """
    UPDATE jobs.job
    SET state = 'CANCELLED',
        resource_waiting = false,
        resource_wake_until = NULL,
        cancel_requested_at = COALESCE(cancel_requested_at, now()),
        completed_at = now(),
        error_code = NULL,
        error_detail = NULL
    WHERE job_id = :job_id
      AND user_id IS NOT DISTINCT FROM :owner_user_id
      AND state IN :states
    RETURNING job_id
    """
).bindparams(bindparam("states", expanding=True))


class PostgresJobRepository:
    """Implement durable job operations inside a caller-owned ``Session``."""

    def __init__(
        self, session: Session, *, claim_owner: UUID | None = None, direct_vault: bool = False
    ) -> None:
        self._session = session
        self._claim_owner = claim_owner
        self._direct_vault = direct_vault

    def enqueue(self, command: EnqueueJob) -> EnqueueResult:
        """Insert or safely replay one job without committing the transaction."""

        payload = validate_job_document(command.payload, field="payload")
        _validate_enqueue(command)
        params: dict[str, Any] = {
            "job_type": command.key.job_type,
            "schema_version": command.key.schema_version,
            "user_id": command.user_id,
            "priority": command.priority,
            "scheduled_at": command.scheduled_at,
            "idempotency_scope": command.idempotency_scope,
            "idempotency_key": command.idempotency_key,
            "payload": payload,
        }
        inserted = self._session.execute(_ENQUEUE, params).scalar_one_or_none()
        if inserted is not None:
            return EnqueueResult(_as_uuid(inserted, "job_id"), replayed=False)
        if command.idempotency_scope is None or command.idempotency_key is None:
            raise JobPersistenceInvariantError("non-idempotent enqueue returned no row")

        stored = (
            self._session.execute(
                _FIND_IDEMPOTENT,
                {
                    "idempotency_scope": command.idempotency_scope,
                    "idempotency_key": command.idempotency_key,
                },
            )
            .mappings()
            .one_or_none()
        )
        if stored is None:
            raise JobPersistenceInvariantError("idempotent enqueue conflict row is missing")
        if not _same_enqueue(stored, command, payload):
            raise JobIdempotencyConflict
        return EnqueueResult(_mapping_uuid(stored, "job_id"), replayed=True)

    def claim(
        self,
        *,
        worker_id: str,
        supported: Collection[JobKey],
        lease_interval: timedelta,
        limit: int,
    ) -> tuple[JobLease, ...]:
        """Claim jobs and append their attempt rows in the same transaction."""

        _validate_worker_id(worker_id)
        _validate_lease_interval(lease_interval)
        _validate_limit(limit, maximum=_MAX_CLAIM_BATCH, field="claim limit")
        supported_keys = tuple(
            sorted(set(supported), key=lambda key: (key.job_type, key.schema_version))
        )
        if not supported_keys:
            return ()

        predicates: list[str] = []
        params: dict[str, Any] = {
            "worker_id": worker_id,
            "lease_interval": lease_interval,
            "limit": limit,
        }
        for index, key in enumerate(supported_keys):
            predicates.append(
                f"(j.job_type = :job_type_{index} AND j.schema_version = :schema_version_{index})"
            )
            params[f"job_type_{index}"] = key.job_type
            params[f"schema_version_{index}"] = key.schema_version
        predicate = " OR ".join(predicates)
        if self._claim_owner is not None:
            predicate = f"({predicate}) AND j.user_id = :claim_owner"
            params["claim_owner"] = self._claim_owner
        if any(key.job_type == "music.internet.acquire" for key in supported_keys):
            # Take the next READ COMMITTED snapshot only after the previous claim committed.
            # Do not keep this lock during the provider call.
            self._session.execute(
                text(
                    "SELECT pg_advisory_xact_lock(hashtextextended('autplay:internet-claim:v1',0))"
                )
            )
        if self._direct_vault:
            # Even an already running legacy worker must not take another assignment.
            require_unmeasured_vault(self._session)
        # Serialize managed batches before reading RUNNING, including unrecovered attempts.
        # Jobs outside this policy (e.g. authority cleanup) keep their existing claim path.
        if any(key.job_type in JOB_TYPES for key in supported_keys):
            control = read_control(self._session, exclusive=True)
            if control is not None:
                counts = job_counts(self._session)
                tiers = [
                    i
                    for i, cap in enumerate(control.limits.jobs, 1)
                    if counts.get(i, (0, 0))[0] < cap
                ]
                params.update(
                    managed_types=list(JOB_TYPES),
                    open_tiers=tiers if control.assigning else [],
                    allow_enrichment=control.state.enrichment is True,
                    second_internet=control.second_internet,
                )
                predicate = f"""({predicate}) AND (j.job_type<>ALL(:managed_types) OR (
                    ({JOB_CLASS_SQL})=ANY(CAST(:open_tiers AS integer[]))
                    AND (:allow_enrichment OR j.job_type<>'music.metadata.enrich')
                    AND ((:second_internet AND j.job_type='music.internet.acquire' AND j.priority=2)
                      OR NOT EXISTS (SELECT FROM jobs.job active WHERE active.state='RUNNING'
                         AND active.job_type=j.job_type))))"""
                # One claim per locked snapshot, including the optional manual slot.
                params["limit"] = 1
        statement = text(_claim_sql(predicate)).bindparams(
            bindparam("lease_interval", type_=INTERVAL())
        )
        rows = self._session.execute(statement, params).mappings().all()
        return tuple(_lease_from_row(row) for row in rows)

    def heartbeat(self, fence: LeaseFence, lease_interval: timedelta) -> Heartbeat | None:
        """Renew only the exact current, unexpired attempt."""

        _validate_lease_interval(lease_interval)
        row = (
            self._session.execute(
                _HEARTBEAT,
                {**_fence_params(fence), "lease_interval": lease_interval},
            )
            .mappings()
            .one_or_none()
        )
        if row is None:
            return None
        return Heartbeat(
            lease_deadline=_mapping_datetime(row, "lease_deadline"),
            cancel_requested_at=_mapping_optional_datetime(row, "cancel_requested_at"),
        )

    def save_checkpoint(
        self,
        fence: LeaseFence,
        checkpoint: Mapping[str, JsonValue],
        *,
        progress_current: int | None,
        progress_total: int | None,
    ) -> CheckpointSaved | None:
        """Persist a bounded checkpoint and observe cancellation in the same statement."""

        normalized = validate_job_document(checkpoint, field="checkpoint")
        _validate_progress(progress_current, progress_total)
        row = (
            self._session.execute(
                _SAVE_CHECKPOINT,
                {
                    **_fence_params(fence),
                    "checkpoint": normalized,
                    "progress_current": progress_current,
                    "progress_total": progress_total,
                },
            )
            .mappings()
            .one_or_none()
        )
        if row is None:
            return None
        return CheckpointSaved(
            cancel_requested_at=_mapping_optional_datetime(row, "cancel_requested_at")
        )

    def complete(self, fence: LeaseFence) -> LeaseTransition:
        """Complete the current attempt, with cancellation winning at a safe point."""

        cancel_requested = self._lock_active_lease(fence)
        if cancel_requested is None:
            return LeaseTransition.LOST_LEASE
        if cancel_requested:
            self._finish(
                fence,
                outcome=JobAttemptOutcome.CANCELLED,
                state=JobState.CANCELLED,
                error=None,
            )
            return LeaseTransition.CANCELLED
        self._finish(
            fence,
            outcome=JobAttemptOutcome.SUCCESS,
            state=JobState.COMPLETED,
            error=None,
        )
        return LeaseTransition.APPLIED

    def fail_retryable(
        self,
        fence: LeaseFence,
        error: JobError,
        policy: RetryPolicy,
    ) -> LeaseTransition:
        """Close an attempt and either schedule retry or exhaust it safely."""

        cancel_requested = self._lock_active_lease(fence)
        if cancel_requested is None:
            return LeaseTransition.LOST_LEASE
        if cancel_requested:
            self._finish(
                fence,
                outcome=JobAttemptOutcome.CANCELLED,
                state=JobState.CANCELLED,
                error=None,
            )
            return LeaseTransition.CANCELLED
        retry_attempt = self._retry_attempt_no(fence)
        if retry_attempt >= policy.max_attempts:
            exhausted = JobError(
                "job.retry_exhausted",
                {"last_error_code": error.code, "retry_exhausted": True},
            )
            self._finish(
                fence,
                outcome=JobAttemptOutcome.RETRYABLE_ERROR,
                state=JobState.FAILED,
                error=exhausted,
                attempt_error_code=error.code,
            )
        else:
            self._finish(
                fence,
                outcome=JobAttemptOutcome.RETRYABLE_ERROR,
                state=JobState.RETRY_WAIT,
                error=error,
                retry_delay=max(
                    policy.delay_for(fence.job_id, retry_attempt),
                    timedelta(seconds=_retry_after_seconds(error)),
                ),
            )
        return LeaseTransition.APPLIED

    def defer_for_resource(
        self, fence: LeaseFence, operation_id: UUID, delay: timedelta
    ) -> ResourceWaitTransition:
        """Yield only a matching WAITING admission; a concurrent grant keeps the CPU claim."""
        if not timedelta(seconds=1) <= delay <= timedelta(seconds=30):
            raise ValueError("resource wait delay must be between one and 30 seconds")
        lock_resource_admission(self._session)
        job = (
            self._session.execute(
                text("""
SELECT user_id, job_type, cancel_requested_at, lease_deadline FROM jobs.job
WHERE job_id=:job_id AND state='RUNNING' AND lease_owner=:worker_id
  AND attempt_count=:attempt_no
FOR UPDATE
            """),
                _fence_params(fence),
            )
            .mappings()
            .one_or_none()
        )
        if job is None:
            return ResourceWaitTransition.LOST_LEASE
        now = self._session.scalar(text("SELECT clock_timestamp()"))
        if not isinstance(now, datetime) or _mapping_datetime(job, "lease_deadline") <= now:
            return ResourceWaitTransition.LOST_LEASE
        if job["cancel_requested_at"] is not None:
            self._finish(
                fence,
                outcome=JobAttemptOutcome.CANCELLED,
                state=JobState.CANCELLED,
                error=None,
            )
            return ResourceWaitTransition.CANCELLED
        operation = (
            self._session.execute(
                text("""
SELECT state, lease_until, claim_until, claimed_at FROM account.resource_admission
WHERE operation_id=:operation_id AND user_id=:user_id AND job_id=:job_id
  AND job_worker_id=:worker_id AND job_attempt=:attempt_no AND kind='TRANSFER'
  AND ((resource_type='INTERNET_ACQUISITION' AND :job_type='music.internet.acquire')
       OR (resource_type='DISCOVERY_ACQUISITION' AND :job_type='discovery.acquire'))
FOR UPDATE
            """),
                {
                    **_fence_params(fence),
                    "operation_id": operation_id,
                    "user_id": job["user_id"],
                    "job_type": job["job_type"],
                },
            )
            .mappings()
            .one_or_none()
        )
        if operation is None or operation["state"] not in {"ACTIVE", "WAITING", "EXPIRED"}:
            raise JobPersistenceInvariantError("resource wait has no matching admission")
        if operation["state"] == "EXPIRED":
            return ResourceWaitTransition.RECHECK
        if operation["state"] == "ACTIVE":
            checked_at = self._session.scalar(text("SELECT clock_timestamp()"))
            live = (
                isinstance(checked_at, datetime)
                and _mapping_datetime(operation, "lease_until") > checked_at
                and (
                    operation["claimed_at"] is not None
                    or _mapping_datetime(operation, "claim_until") > checked_at
                )
            )
            return ResourceWaitTransition.GRANTED if live else ResourceWaitTransition.RECHECK
        self._finish(
            fence,
            outcome=JobAttemptOutcome.RESOURCE_WAIT,
            state=JobState.RETRY_WAIT,
            error=None,
            retry_delay=delay,
        )
        self._session.execute(
            text("""
UPDATE jobs.job SET resource_wait_count=resource_wait_count+1, resource_waiting=true
WHERE job_id=:job_id
            """),
            {"job_id": fence.job_id},
        )
        return ResourceWaitTransition.DEFERRED

    def defer_for_agent(self, fence: LeaseFence) -> ResourceWaitTransition:
        cancelled = self._lock_active_lease(fence)
        if cancelled is None:
            return ResourceWaitTransition.LOST_LEASE
        if cancelled:
            self._finish(
                fence, outcome=JobAttemptOutcome.CANCELLED, state=JobState.CANCELLED, error=None
            )
            return ResourceWaitTransition.CANCELLED
        self._finish(
            fence,
            outcome=JobAttemptOutcome.RESOURCE_WAIT,
            state=JobState.RETRY_WAIT,
            error=None,
            retry_delay=timedelta(seconds=10),
        )
        self._session.execute(
            text("UPDATE jobs.job SET resource_wait_count=resource_wait_count+1 WHERE job_id=:job"),
            {"job": fence.job_id},
        )
        return ResourceWaitTransition.DEFERRED

    def defer_for_ingest(self, fence: LeaseFence, upload_id: UUID) -> ResourceWaitTransition:
        """Wait for this acquisition's sealed upload without polling or burning attempts."""
        cancelled = self._lock_active_lease(fence)
        if cancelled is None:
            return ResourceWaitTransition.LOST_LEASE
        if cancelled:
            self._finish(
                fence, outcome=JobAttemptOutcome.CANCELLED, state=JobState.CANCELLED, error=None
            )
            return ResourceWaitTransition.CANCELLED
        child = self._session.execute(
            text("""
            SELECT i.job_id,i.state
            FROM jobs.job p JOIN discovery.internet_acquisition a
                ON a.job_id=p.job_id AND a.user_id=p.user_id
            JOIN vault.upload_session u ON u.upload_session_id=a.upload_id AND u.user_id=p.user_id
            JOIN jobs.job i ON i.job_id=u.job_id AND i.user_id=p.user_id
            WHERE p.job_id=:parent AND p.job_type='music.internet.acquire'
              AND p.payload->>'acquisition_id'=CAST(a.acquisition_id AS text)
              AND u.upload_session_id=:upload
              AND (u.source_internet_acquisition_id IS NULL
                   OR u.source_internet_acquisition_id=a.acquisition_id)
              AND i.job_type='vault.ingest'
              AND i.payload->>'upload_session_id'=CAST(u.upload_session_id AS text)
            """),
            {"parent": fence.job_id, "upload": upload_id},
        ).one_or_none()
        if child is None:
            raise JobPersistenceInvariantError("unbound ingest dependency")
        if child.state in ("FAILED", "CANCELLED"):
            raise TerminalJobError("music_ingest_failed")
        self._session.execute(
            text("""
            INSERT INTO jobs.job_dependency(job_id,depends_on_job_id,dependency_policy)
            VALUES (:parent,:child,'REQUIRE_TERMINAL') ON CONFLICT DO NOTHING
            """),
            {"parent": fence.job_id, "child": child.job_id},
        )
        self._finish(
            fence, outcome=JobAttemptOutcome.RESOURCE_WAIT, state=JobState.RETRY_WAIT, error=None
        )
        self._session.execute(
            text(
                "UPDATE jobs.job SET resource_wait_count=resource_wait_count+1 WHERE job_id=:parent"
            ),
            {"parent": fence.job_id},
        )
        return ResourceWaitTransition.DEFERRED

    def _retry_attempt_no(self, fence: LeaseFence) -> int:
        waits = self._session.scalar(
            text("SELECT resource_wait_count FROM jobs.job WHERE job_id=:job_id"),
            {"job_id": fence.job_id},
        )
        if type(waits) is not int or not 0 <= waits < fence.attempt_no:
            raise JobPersistenceInvariantError("invalid resource wait count")
        return fence.attempt_no - waits

    def fail_terminal(self, fence: LeaseFence, error: JobError) -> LeaseTransition:
        """Close an attempt as terminal unless cancellation is already pending."""

        cancel_requested = self._lock_active_lease(fence)
        if cancel_requested is None:
            return LeaseTransition.LOST_LEASE
        if cancel_requested:
            self._finish(
                fence,
                outcome=JobAttemptOutcome.CANCELLED,
                state=JobState.CANCELLED,
                error=None,
            )
            return LeaseTransition.CANCELLED
        self._finish(
            fence,
            outcome=JobAttemptOutcome.TERMINAL_ERROR,
            state=JobState.FAILED,
            error=error,
        )
        return LeaseTransition.APPLIED

    def request_cancel_for_owner(self, *, job_id: UUID, owner_user_id: UUID) -> CancelRequestResult:
        """Request cancellation while hiding cross-owner job existence."""

        params = {"job_id": job_id, "owner_user_id": owner_user_id}
        row = self._session.execute(_LOCK_OWNER_JOB, params).mappings().one_or_none()
        if row is None:
            return CancelRequestResult.NOT_FOUND
        state = JobState(_mapping_str(row, "state"))
        if state.is_terminal:
            return CancelRequestResult.ALREADY_TERMINAL
        if state is JobState.RUNNING:
            updated = self._session.execute(_REQUEST_RUNNING_CANCEL, params).first()
            if updated is None:
                raise JobPersistenceInvariantError("locked running job was not cancellable")
            return CancelRequestResult.REQUESTED
        updated = self._session.execute(
            _CANCEL_PENDING_JOB, params | {"states": ("QUEUED", "RETRY_WAIT", "PAUSED")}
        ).first()
        if updated is None:
            raise JobPersistenceInvariantError("locked pending job was not cancellable")
        return CancelRequestResult.CANCELLED

    def cancel_waiting_job(self, *, job_id: UUID, owner_user_id: UUID | None) -> bool:
        return (
            self._session.execute(
                _CANCEL_PENDING_JOB,
                {
                    "job_id": job_id,
                    "owner_user_id": owner_user_id,
                    "states": ("QUEUED", "RETRY_WAIT"),
                },
            ).first()
            is not None
        )

    def acknowledge_cancel(self, fence: LeaseFence) -> LeaseTransition:
        """Close the current attempt only when cancellation is durably requested."""

        cancel_requested = self._lock_active_lease(fence)
        if cancel_requested is None or not cancel_requested:
            return LeaseTransition.LOST_LEASE
        self._finish(
            fence,
            outcome=JobAttemptOutcome.CANCELLED,
            state=JobState.CANCELLED,
            error=None,
        )
        return LeaseTransition.CANCELLED

    def recover_expired(
        self,
        *,
        supported: Collection[JobKey],
        limit: int,
        policy: RetryPolicy,
    ) -> tuple[RecoveredJob, ...]:
        """Recover a bounded expired-lease batch exactly once under row locks."""

        _validate_limit(limit, maximum=_MAX_RECOVERY_BATCH, field="recovery limit")
        supported_keys = tuple(
            sorted(set(supported), key=lambda key: (key.job_type, key.schema_version))
        )
        if not supported_keys:
            return ()
        predicates: list[str] = []
        params: dict[str, Any] = {"limit": limit}
        for index, key in enumerate(supported_keys):
            predicates.append(
                f"(job_type = :job_type_{index} AND schema_version = :schema_version_{index})"
            )
            params[f"job_type_{index}"] = key.job_type
            params[f"schema_version_{index}"] = key.schema_version
        rows = (
            self._session.execute(text(_lock_expired_sql(" OR ".join(predicates))), params)
            .mappings()
            .all()
        )
        recovered: list[RecoveredJob] = []
        for row in rows:
            job_id = _mapping_uuid(row, "job_id")
            attempt_no = _mapping_int(row, "attempt_count")
            retry_attempt = attempt_no - _mapping_int(row, "resource_wait_count")
            worker_id = _mapping_str(row, "lease_owner")
            fence = LeaseFence(job_id, worker_id, attempt_no)
            cancel_requested = row["cancel_requested_at"] is not None
            if cancel_requested:
                state = JobState.CANCELLED
                closed = self._try_close_attempt(
                    fence,
                    outcome=JobAttemptOutcome.CANCELLED,
                    error_code=None,
                )
                error: JobError | None = None
            else:
                state = (
                    JobState.FAILED if retry_attempt >= policy.max_attempts else JobState.RETRY_WAIT
                )
                closed = self._try_close_attempt(
                    fence,
                    outcome=JobAttemptOutcome.LEASE_EXPIRED,
                    error_code="job.lease_expired",
                )
                error = (
                    JobError(
                        "job.retry_exhausted",
                        {"last_error_code": "job.lease_expired", "retry_exhausted": True},
                    )
                    if state is JobState.FAILED
                    else JobError("job.lease_expired", {})
                )
            if not closed:
                state = JobState.FAILED
                error = JobError("job.persistence_invariant", {"missing_open_attempt": True})
            self._set_job_state(
                fence,
                state=state,
                error=error,
                retry_delay=(
                    policy.delay_for(job_id, retry_attempt)
                    if state is JobState.RETRY_WAIT
                    else timedelta(0)
                ),
            )
            recovered.append(RecoveredJob(job_id, attempt_no, state))
        return tuple(recovered)

    def _lock_active_lease(self, fence: LeaseFence) -> bool | None:
        row = (
            self._session.execute(_LOCK_ACTIVE_LEASE, _fence_params(fence)).mappings().one_or_none()
        )
        if row is None:
            return None
        return row["cancel_requested_at"] is not None

    def _finish(
        self,
        fence: LeaseFence,
        *,
        outcome: JobAttemptOutcome,
        state: JobState,
        error: JobError | None,
        retry_delay: timedelta = timedelta(0),
        attempt_error_code: str | None = None,
    ) -> None:
        if not self._try_close_attempt(
            fence,
            outcome=outcome,
            error_code=attempt_error_code or (error.code if error is not None else None),
        ):
            raise JobPersistenceInvariantError("active job has no matching open attempt")
        self._set_job_state(
            fence,
            state=state,
            error=error,
            retry_delay=retry_delay,
        )

    def _try_close_attempt(
        self,
        fence: LeaseFence,
        *,
        outcome: JobAttemptOutcome,
        error_code: str | None,
    ) -> bool:
        row = self._session.execute(
            _CLOSE_ATTEMPT,
            {
                **_fence_params(fence),
                "outcome": outcome.value,
                "error_code": error_code,
                "metrics": {},
            },
        ).first()
        return row is not None

    def _set_job_state(
        self,
        fence: LeaseFence,
        *,
        state: JobState,
        error: JobError | None,
        retry_delay: timedelta,
    ) -> None:
        row = self._session.execute(
            _SET_JOB_STATE,
            {
                **_fence_params(fence),
                "state": state.value,
                "retry_delay": retry_delay,
                "error_code": error.code if error is not None else None,
                "error_detail": error.detail if error is not None else None,
            },
        ).first()
        if row is None:
            raise JobPersistenceInvariantError("locked job transition lost its lease fence")


def _claim_sql(supported_predicate: str) -> str:
    return f"""
    WITH eligible AS MATERIALIZED (
        SELECT j.job_id, j.job_type, j.user_id, j.priority, j.scheduled_at, j.created_at,
               j.resource_waiting, coalesce(j.resource_wake_until>now(),false) AS resource_ready,
               j.job_type='music.internet.acquire' AND j.priority<>2 AS bulk_internet,
               {JOB_CLASS_SQL} AS work_class
        FROM jobs.job AS j
        WHERE j.state IN ('QUEUED', 'RETRY_WAIT')
          AND j.scheduled_at <= now()
          AND j.cancel_requested_at IS NULL
          AND ({supported_predicate})
          AND NOT EXISTS (
              SELECT 1
              FROM jobs.job_dependency AS dependency
              JOIN jobs.job AS prerequisite
                ON prerequisite.job_id = dependency.depends_on_job_id
              WHERE dependency.job_id = j.job_id
                AND (
                    (dependency.dependency_policy = 'REQUIRE_SUCCESS'
                     AND prerequisite.state <> 'COMPLETED')
                    OR
                    (dependency.dependency_policy = 'REQUIRE_TERMINAL'
                     AND prerequisite.state NOT IN ('COMPLETED', 'FAILED', 'CANCELLED'))
                )
          )
    -- Cold queues can have no statistics yet. Never rescan attempt history per eligible job.
    ), served AS MATERIALIZED (
        SELECT h.user_id,h.priority, max(a.started_at) AS last_turn
        FROM jobs.job h JOIN jobs.job_attempt a USING(job_id)
        JOIN (SELECT DISTINCT user_id FROM eligible WHERE user_id IS NOT NULL
            AND job_type='music.internet.acquire') owners
          ON owners.user_id=h.user_id
        WHERE h.job_type='music.internet.acquire' AND a.started_at>now()-interval '1 hour'
        GROUP BY h.user_id,h.priority
    ), ranked AS (
        SELECT e.*, s.last_turn,
            row_number() OVER (PARTITION BY e.job_type,e.work_class,e.user_id
                ORDER BY e.resource_waiting AND NOT e.resource_ready,
                         e.scheduled_at,e.created_at,e.job_id) AS owner_turn
        FROM eligible e LEFT JOIN served s ON s.user_id=e.user_id AND s.priority=e.priority
            AND e.job_type='music.internet.acquire'
    ), ordered AS (
        SELECT r.*, row_number() OVER (
            ORDER BY r.resource_waiting AND NOT r.resource_ready,
                     r.work_class,
                     CASE WHEN r.job_type='music.internet.acquire' THEN r.owner_turn ELSE 1 END,
                     r.last_turn ASC NULLS FIRST, r.resource_ready DESC, r.priority,
                     r.scheduled_at,r.created_at,r.job_id
        ) AS position
        FROM ranked r
        WHERE NOT r.bulk_internet OR NOT EXISTS (
            SELECT 1 FROM jobs.job active WHERE active.job_type='music.internet.acquire'
              AND active.state='RUNNING' AND active.priority<>2
        )
    ), choices AS MATERIALIZED (
        SELECT job_id, position FROM ordered
        WHERE NOT bulk_internet OR position=(
            SELECT min(position) FROM ordered WHERE bulk_internet)
    ), candidate AS MATERIALIZED (
        SELECT j.job_id, choices.position
        FROM jobs.job AS j JOIN choices USING (job_id)
        WHERE j.state IN ('QUEUED','RETRY_WAIT') AND j.scheduled_at<=now()
          AND j.cancel_requested_at IS NULL
        ORDER BY choices.position
        FOR UPDATE OF j SKIP LOCKED
        LIMIT :limit
    ),
    -- Waiting for the dispatch lock and ranking candidates do not consume a new lease.
    ready AS MATERIALIZED (
        SELECT job_id, position, clock_timestamp() AS claimed_at FROM candidate
    ),
    claimed AS (
        UPDATE jobs.job AS j
        SET state = 'RUNNING',
            resource_waiting = false,
            resource_wake_until = NULL,
            lease_owner = :worker_id,
            lease_deadline = ready.claimed_at + :lease_interval,
            heartbeat_at = ready.claimed_at,
            started_at = COALESCE(j.started_at, ready.claimed_at),
            attempt_count = j.attempt_count + 1,
            completed_at = NULL,
            error_code = NULL,
            error_detail = NULL
        FROM ready
        WHERE j.job_id = ready.job_id
        RETURNING j.job_id, j.job_type, j.schema_version, j.user_id, j.priority,
                  j.payload, j.checkpoint, j.attempt_count, j.lease_owner,
                  j.lease_deadline, j.cancel_requested_at, j.scheduled_at,
                  j.created_at, j.resource_wait_count,
                  j.heartbeat_at, ready.position AS dispatch_position
    ),
    attempts AS (
        INSERT INTO jobs.job_attempt (job_id, attempt_no, worker_id, started_at)
        SELECT job_id, attempt_count, lease_owner, heartbeat_at
        FROM claimed
        RETURNING job_id, attempt_no
    )
    SELECT claimed.*
    FROM claimed
    JOIN attempts
      ON attempts.job_id = claimed.job_id
     AND attempts.attempt_no = claimed.attempt_count
    ORDER BY claimed.dispatch_position
    """


def _lock_expired_sql(supported_predicate: str) -> str:
    return f"""
    SELECT job_id, attempt_count, lease_owner, cancel_requested_at, resource_wait_count
    FROM jobs.job
    WHERE state = 'RUNNING'
      AND lease_deadline <= now()
      AND ({supported_predicate})
    ORDER BY lease_deadline ASC, job_id ASC
    FOR UPDATE SKIP LOCKED
    LIMIT :limit
    """


def _lease_from_row(row: RowMapping) -> JobLease:
    payload = _mapping_json_object(row, "payload")
    checkpoint_value = row["checkpoint"]
    checkpoint = (
        None if checkpoint_value is None else _as_json_object(checkpoint_value, "checkpoint")
    )
    return JobLease(
        fence=LeaseFence(
            _mapping_uuid(row, "job_id"),
            _mapping_str(row, "lease_owner"),
            _mapping_int(row, "attempt_count"),
        ),
        key=JobKey(
            _mapping_str(row, "job_type"),
            _mapping_int(row, "schema_version"),
        ),
        user_id=_mapping_optional_uuid(row, "user_id"),
        priority=_mapping_int(row, "priority"),
        payload=payload,
        checkpoint=checkpoint,
        lease_deadline=_mapping_datetime(row, "lease_deadline"),
        cancel_requested_at=_mapping_optional_datetime(row, "cancel_requested_at"),
        resource_wait_count=_mapping_int(row, "resource_wait_count"),
    )


def _validate_enqueue(command: EnqueueJob) -> None:
    if not 0 <= command.priority <= 4:
        raise ValueError("priority must be between zero and four")
    if command.scheduled_at is not None and (
        command.scheduled_at.tzinfo is None or command.scheduled_at.utcoffset() is None
    ):
        raise ValueError("scheduled_at must be timezone-aware")
    if (command.idempotency_scope is None) != (command.idempotency_key is None):
        raise ValueError("idempotency scope and key must be supplied together")
    if command.idempotency_scope is not None:
        _validate_bounded_text(
            command.idempotency_scope,
            "idempotency_scope",
            _MAX_IDEMPOTENCY_SCOPE_LENGTH,
        )
        assert command.idempotency_key is not None
        _validate_bounded_text(
            command.idempotency_key,
            "idempotency_key",
            _MAX_IDEMPOTENCY_KEY_LENGTH,
        )


def _same_enqueue(stored: RowMapping, command: EnqueueJob, payload: dict[str, JsonValue]) -> bool:
    if (
        _mapping_str(stored, "job_type") != command.key.job_type
        or _mapping_int(stored, "schema_version") != command.key.schema_version
        or _mapping_optional_uuid(stored, "user_id") != command.user_id
        or _mapping_int(stored, "priority") != command.priority
        or not _same_json_document(_mapping_json_object(stored, "payload"), payload)
    ):
        return False
    stored_at = _mapping_datetime(stored, "scheduled_at")
    if command.scheduled_at is None:
        created_at = _mapping_datetime(stored, "created_at")
        return _same_instant(stored_at, created_at)
    return _same_instant(stored_at, command.scheduled_at)


def _same_instant(left: datetime, right: datetime) -> bool:
    return left.astimezone(UTC) == right.astimezone(UTC)


def _same_json_document(left: Mapping[str, JsonValue], right: Mapping[str, JsonValue]) -> bool:
    def encoded(value: Mapping[str, JsonValue]) -> str:
        return json.dumps(
            value,
            allow_nan=False,
            ensure_ascii=False,
            separators=(",", ":"),
            sort_keys=True,
        )

    return encoded(left) == encoded(right)


def _validate_worker_id(worker_id: str) -> None:
    _validate_bounded_text(worker_id, "worker_id", MAX_WORKER_ID_LENGTH)


def _validate_bounded_text(value: str, field: str, maximum: int) -> None:
    if not 1 <= len(value) <= maximum:
        raise ValueError(f"{field} length must be between one and {maximum}")


def _validate_lease_interval(value: timedelta) -> None:
    if value < timedelta(seconds=1) or value > _MAX_LEASE_INTERVAL:
        raise ValueError("lease interval must be between one second and one hour")


def _validate_limit(value: int, *, maximum: int, field: str) -> None:
    if not 1 <= value <= maximum:
        raise ValueError(f"{field} must be between one and {maximum}")


def _validate_progress(current: int | None, total: int | None) -> None:
    if current is not None and current < 0:
        raise ValueError("progress_current must not be negative")
    if total is not None and total < 0:
        raise ValueError("progress_total must not be negative")
    if current is not None and total is not None and current > total:
        raise ValueError("progress_current must not exceed progress_total")


def _fence_params(fence: LeaseFence) -> dict[str, object]:
    return {
        "job_id": fence.job_id,
        "worker_id": fence.worker_id,
        "attempt_no": fence.attempt_no,
    }


def _as_json_object(value: object, field: str) -> dict[str, JsonValue]:
    if not isinstance(value, dict) or any(not isinstance(key, str) for key in value):
        raise JobPersistenceInvariantError(f"{field} is not a JSON object")
    return cast(dict[str, JsonValue], value)


def _mapping_json_object(row: RowMapping, field: str) -> dict[str, JsonValue]:
    return _as_json_object(row[field], field)


def _as_uuid(value: object, field: str) -> UUID:
    if not isinstance(value, UUID):
        raise JobPersistenceInvariantError(f"{field} is not a UUID")
    return value


def _mapping_uuid(row: RowMapping, field: str) -> UUID:
    return _as_uuid(row[field], field)


def _mapping_optional_uuid(row: RowMapping, field: str) -> UUID | None:
    value = row[field]
    return None if value is None else _as_uuid(value, field)


def _mapping_str(row: RowMapping, field: str) -> str:
    value = row[field]
    if not isinstance(value, str):
        raise JobPersistenceInvariantError(f"{field} is not text")
    return value


def _mapping_int(row: RowMapping, field: str) -> int:
    value = row[field]
    if isinstance(value, bool) or not isinstance(value, int):
        raise JobPersistenceInvariantError(f"{field} is not an integer")
    return value


def _mapping_datetime(row: RowMapping, field: str) -> datetime:
    value = row[field]
    if not isinstance(value, datetime):
        raise JobPersistenceInvariantError(f"{field} is not a timestamp")
    if value.tzinfo is None or value.utcoffset() is None:
        raise JobPersistenceInvariantError(f"{field} is not timezone-aware")
    return value


def _mapping_optional_datetime(row: RowMapping, field: str) -> datetime | None:
    value = row[field]
    if value is None:
        return None
    return _mapping_datetime(row, field)


def _retry_after_seconds(error: JobError) -> int:
    value = error.detail.get("retry_after_seconds", 0)
    return (
        min(86400, max(0, value)) if isinstance(value, int) and not isinstance(value, bool) else 0
    )


__all__ = ("PostgresJobRepository",)
