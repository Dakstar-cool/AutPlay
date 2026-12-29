"""Bounded recovery for CPU queue polling after transaction cleanup."""

import logging
import os
import re
from collections.abc import Callable
from contextlib import suppress
from threading import Event

from sqlalchemy.engine import ExceptionContext
from sqlalchemy.exc import DBAPIError, DisconnectionError, OperationalError, SQLAlchemyError

from autplay.application.job_worker import WorkerProgress, WorkerStage

_LOGGER = logging.getLogger("autplay.worker_cpu")
_DELAYS = (0.25, 0.5, 1.0)
_RETRYABLE = frozenset(
    {
        "08000",
        "08001",
        "08003",
        "08006",  # connection interrupted/unavailable
        "40001",
        "40P01",
        "55P03",
        "57014",  # serialization, deadlock, lock, cancellation
        "53300",
        "57P01",
        "57P02",
        "57P03",  # connection limit, shutdown/startup
    }
)
_POLL_STAGES = {WorkerStage.INGEST_PENDING, WorkerStage.RECOVER, WorkerStage.CLAIM}


def capture_backend_pid(context: ExceptionContext) -> None:
    """Keep only the cursor's local libpq PID before SQLAlchemy closes the cursor."""
    error = context.sqlalchemy_exception
    if error is None:
        return
    # Never ask an invalidated SQLAlchemy connection for a replacement connection.
    with suppress(Exception):
        cursor = getattr(context.execution_context, "cursor", None)
        connection = getattr(cursor, "connection", None)
        pid = getattr(getattr(connection, "info", None), "backend_pid", None)
        if type(pid) is int and 0 < pid < 2**31:
            error.__dict__["_autplay_backend_pid"] = pid


def _sqlstate(error: SQLAlchemyError) -> object:
    original = getattr(error, "orig", None)
    return getattr(original, "sqlstate", None) or getattr(original, "pgcode", None)


def _temporary(error: SQLAlchemyError) -> bool:
    state = _sqlstate(error)
    if state is not None:
        # A known permanent error takes precedence over a discarded connection.
        return isinstance(state, str) and state in _RETRYABLE
    return isinstance(error, (OperationalError, DisconnectionError)) or (
        isinstance(error, DBAPIError) and error.connection_invalidated
    )


def database_fields(error: SQLAlchemyError, stage: WorkerStage) -> dict[str, object]:
    fields: dict[str, object] = {
        "worker_stage": stage.value,
        "worker_pid": os.getpid(),
        "exception_type": type(error).__name__,
    }
    state = _sqlstate(error)
    if isinstance(state, str) and re.fullmatch("[0-9A-Z]{5}", state):
        fields["sqlstate"] = state
    # libpq can already have discarded the connection. Never probe the server
    # during error reporting or attach the original exception to a log record.
    pid = getattr(error, "_autplay_backend_pid", None)
    if pid is None:
        with suppress(Exception):
            connection = getattr(getattr(error, "orig", None), "pgconn", None)
            pid = getattr(connection, "backend_pid", None)
    if type(pid) is int and 0 < pid < 2**31:
        fields["database_pid"] = pid
    return fields


def retry_poll[T](operation: Callable[[], T], progress: WorkerProgress, stop: Event) -> T | None:
    """Retry only after the operation's context managers have unwound."""
    failures = 0
    while not stop.is_set():
        try:
            result = operation()
        except SQLAlchemyError as error:
            if progress.stage not in _POLL_STAGES or not _temporary(error):
                raise
            if stop.is_set():
                return None
            if failures == len(_DELAYS):
                raise
            delay = _DELAYS[failures]
            failures += 1
            _LOGGER.warning(
                "worker_database_retry",
                extra={
                    **database_fields(error, progress.stage),
                    "retry_attempt": failures,
                    "retry_delay_ms": int(delay * 1000),
                },
            )
        else:
            if failures:
                _LOGGER.info("worker_database_recovered", extra={"retry_attempt": failures})
            return result
        if stop.wait(delay):
            return None
    return None
