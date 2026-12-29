"""Verify lock recovery, backend attribution and rollback on a disposable database."""

import json
import logging
from functools import partial
from threading import Event
from time import monotonic
from typing import Any
from unittest.mock import Mock

import pytest
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.application.job_worker import (
    JobHandlerRegistry,
    JobWorker,
    WorkerOutcome,
    WorkerProgress,
)
from autplay.domain.jobs import JobKey
from autplay.runtime.logging import JsonLogFormatter
from autplay.runtime.worker_recovery import capture_backend_pid, retry_poll
from psycopg import Connection
from sqlalchemy import create_engine, event, text
from sqlalchemy.orm import sessionmaker


def test_real_poll_lock_timeout(
    database_url: str, database_connection: Connection[Any], caplog: pytest.LogCaptureFixture
) -> None:
    engine = create_engine(
        database_url,
        pool_size=1,
        max_overflow=0,
        pool_timeout=2,
        connect_args={"options": "-c lock_timeout=150 -c statement_timeout=5000"},
    )
    event.listen(engine, "handle_error", capture_backend_pid)
    waits: list[float] = []

    class ReleaseLock(Event):
        def wait(self, timeout: float | None = None) -> bool:
            assert timeout is not None
            waits.append(timeout)
            # The failed session must already have been returned to its pool.
            with engine.connect() as connection:
                assert connection.scalar(text("SELECT pg_backend_pid()")) == pid
            database_connection.rollback()
            return super().wait(timeout)

    try:
        with engine.connect() as connection:
            pid = connection.scalar(text("SELECT pg_backend_pid()"))
        handler = Mock()
        worker = JobWorker(
            uow_factory=SqlAlchemyJobUnitOfWorkFactory(sessionmaker(engine)),
            worker_id="test-lock-recovery",
            registry=JobHandlerRegistry({JobKey("test.job", 1): handler}),
        )
        database_connection.execute("LOCK TABLE jobs.job IN ACCESS EXCLUSIVE MODE")
        progress = WorkerProgress()
        caplog.set_level(logging.INFO, logger="autplay.worker_cpu")
        start = monotonic()
        tick = retry_poll(partial(worker.run_once, progress=progress), progress, ReleaseLock())
        elapsed = monotonic() - start
        assert tick is not None and tick.outcome == WorkerOutcome.IDLE
        handler.assert_not_called()
        assert waits == [0.25]
        retry, recovered = [
            json.loads(JsonLogFormatter().format(record))
            for record in caplog.records
            if record.name == "autplay.worker_cpu"
        ]
        assert retry["event"] == "worker_database_retry"
        assert retry["sqlstate"] == "55P03"
        assert retry["database_pid"] == pid
        assert retry["worker_stage"] == "recover_expired"
        assert recovered["event"] == "worker_database_recovered"
        print(f"55P03 backend PID verified, one retry, IDLE in {elapsed:.3f}s")
    finally:
        database_connection.rollback()
        engine.dispose()
