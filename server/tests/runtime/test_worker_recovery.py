"""CPU retries end at the claim COMMIT boundary, before any job side effects."""

import json
import logging
import os
from datetime import UTC, datetime
from functools import partial
from threading import Event
from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWork
from autplay.application.job_worker import (
    JobHandlerRegistry,
    JobWorker,
    WorkerProgress,
    WorkerStage,
)
from autplay.domain.jobs import JobKey, JobLease, LeaseFence, LeaseTransition
from autplay.entrypoints.ingest_composition import IngestWorkerRuntime
from autplay.entrypoints.worker_cpu import run_cpu_worker
from autplay.runtime.logging import JsonLogFormatter
from autplay.runtime.worker_recovery import capture_backend_pid, database_fields, retry_poll
from sqlalchemy.exc import DBAPIError, OperationalError, SQLAlchemyError


class _DriverError(Exception):
    def __init__(self, state: str | None) -> None:
        super().__init__("private-database-message")
        self.sqlstate = state
        self.pgconn = SimpleNamespace(backend_pid=47)


def _failure(state: str | None = "55P03") -> OperationalError:
    return OperationalError("private-query", ("private-argument",), _DriverError(state))


class _Stop(Event):
    def __init__(self, *, interrupt: bool = False) -> None:
        super().__init__()
        self.interrupt = interrupt
        self.delays: list[float] = []

    def wait(self, timeout: float | None = None) -> bool:
        assert timeout is not None
        self.delays.append(timeout)
        if self.interrupt:
            self.set()
        return self.is_set()


@pytest.mark.parametrize(
    "error",
    [
        *map(
            _failure,
            [
                None,
                "08001",
                "08006",
                "40001",
                "40P01",
                "55P03",
                "57014",
                "53300",
                "57P01",
                "57P02",
                "57P03",
            ],
        ),
        DBAPIError(None, None, Exception(), connection_invalidated=True),
    ],
)
def test_bounded_backoff(error: SQLAlchemyError) -> None:
    operation = Mock(side_effect=error)
    stop = _Stop()
    with pytest.raises(SQLAlchemyError):
        retry_poll(operation, WorkerProgress(WorkerStage.CLAIM), stop)
    assert operation.call_count == 4
    assert stop.delays == [0.25, 0.5, 1.0]


@pytest.mark.parametrize("state", ["28P01", "42501", "42P01", "23505", "08007", "08P01", "bad"])
def test_known_nontransient_or_unknown_commit_is_not_replayed(state: str) -> None:
    error = _failure(state)
    error.connection_invalidated = True
    operation = Mock(side_effect=error)
    with pytest.raises(OperationalError):
        retry_poll(operation, WorkerProgress(WorkerStage.RECOVER), _Stop())
    operation.assert_called_once()


def test_stop_interrupts_retry_and_skips_work() -> None:
    stop = _Stop(interrupt=True)
    operation = Mock(side_effect=_failure())
    assert retry_poll(operation, WorkerProgress(WorkerStage.RECOVER), stop) is None
    assert retry_poll(operation, WorkerProgress(WorkerStage.RECOVER), stop) is None
    operation.assert_called_once()
    assert stop.delays == [0.25]


def test_cleanup_retries_read_only_and_never_replays_clean() -> None:
    progress = WorkerProgress()
    runtime = object.__new__(IngestWorkerRuntime)
    runtime._after = runtime._pass_cutoff = None
    runtime.cleanup_repository = Mock()
    runtime.service = Mock()
    intent = uuid4()
    runtime.cleanup_repository.next_pending.side_effect = [
        _failure(),
        (intent, datetime.now(UTC)),
    ]
    runtime.service.clean.side_effect = _failure()
    stop = _Stop()
    assert retry_poll(partial(runtime.drain_cleanup, progress=progress), progress, stop) == 0
    assert stop.delays == [0.25]
    assert progress.stage == WorkerStage.INGEST_CLEANUP
    runtime.service.clean.assert_called_once_with(intent)


@pytest.mark.parametrize(
    ("failure_at", "stage", "expected_calls"),
    [
        ("recover", WorkerStage.RECOVER, 1),
        ("claim", WorkerStage.CLAIM, 1),
        ("rollback", WorkerStage.ROLLBACK, 0),
        ("recover_commit", WorkerStage.RECOVER_COMMIT, 0),
        ("claim_commit", WorkerStage.CLAIM_COMMIT, 0),
        ("complete", WorkerStage.FINALIZE, 1),
        ("complete_commit", WorkerStage.FINALIZE, 1),
    ],
)
def test_cpu_loop_transaction_boundaries(
    failure_at: str, stage: WorkerStage, expected_calls: int, caplog: pytest.LogCaptureFixture
) -> None:
    stop = _Stop()
    progress = WorkerProgress()
    key = JobKey("test.job", 1)
    lease = JobLease(LeaseFence(uuid4(), "cpu", 1), key, None, 1, {}, None, datetime.now(UTC), None)
    handler = Mock()
    events: list[str] = []
    cleanup = Mock(return_value=0)

    def note(event: str) -> None:
        events.append(event)
        if failure_at == "rollback" and event == "recover":
            raise _failure()
        if failure_at == event and events.count(event) == 1:
            assert progress.stage == stage
            raise _failure()
        if event == "complete_commit":
            stop.set()

    def factory() -> SqlAlchemyJobUnitOfWork:
        session = Mock()
        session.rollback.side_effect = lambda: note("rollback")
        session.close.side_effect = lambda: note("close")
        session.commit.side_effect = lambda: note(events[-1] + "_commit")
        return SqlAlchemyJobUnitOfWork(Mock(return_value=session))

    def perform[T](event: str, result: T) -> T:
        note(event)
        return result

    jobs = Mock()
    jobs.recover_expired.side_effect = lambda **kwargs: perform("recover", ())
    jobs.claim.side_effect = lambda **kwargs: perform("claim", (lease,))
    jobs.complete.side_effect = lambda fence: perform("complete", LeaseTransition.APPLIED)
    worker = JobWorker(
        uow_factory=factory, worker_id="cpu", registry=JobHandlerRegistry({key: handler})
    )
    run = partial(run_cpu_worker, worker, stop, ingest_cleanup=cleanup, poll_progress=progress)
    with pytest.MonkeyPatch.context() as patch:
        patch.setattr(
            "autplay.adapters.postgresql.jobs_uow.PostgresJobRepository", Mock(return_value=jobs)
        )
        if failure_at in {"recover", "claim"}:
            caplog.set_level(logging.INFO, logger="autplay.worker_cpu")
            run()
            start = events.index(failure_at)
            assert events[start + 1 : start + 4] == ["rollback", "close", "recover"]
            assert stop.delays == [0.25]
            logs = [JsonLogFormatter().format(record) for record in caplog.records]
            assert "private-" not in "".join(logs)
            retry, recovered = map(json.loads, logs)
            assert retry["worker_stage"] == stage
            assert retry["sqlstate"] == "55P03"
            assert retry["worker_pid"] == os.getpid()
            assert retry["database_pid"] == 47
            assert recovered["event"] == "worker_database_recovered"
        else:
            with pytest.raises(OperationalError):
                run()
            assert not stop.delays
            assert events.count("recover") == 1
    cleanup.assert_called_once()
    assert handler.call_count == expected_calls


def test_unsafe_database_diagnostics_are_dropped() -> None:
    original = _DriverError("private-state")
    original.pgconn.backend_pid = "private-pid"
    fields = database_fields(OperationalError(None, None, original), WorkerStage.CLAIM)
    assert "sqlstate" not in fields
    assert "database_pid" not in fields
    assert "private" not in str(fields)


def test_query_failure_keeps_cursor_pid_without_checking_out_a_connection() -> None:
    context = Mock()
    context.sqlalchemy_exception = _failure("57014")
    context.execution_context.cursor.connection.info.backend_pid = 81
    capture_backend_pid(context)
    context.execution_context = None
    fields = database_fields(context.sqlalchemy_exception, WorkerStage.CLAIM)
    assert fields["database_pid"] == 81
    assert "private" not in str(fields)
    assert context.mock_calls == []
