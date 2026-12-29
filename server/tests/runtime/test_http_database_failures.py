"""Transient database failures have a safe public contract and a bounded private reason."""

import logging

import pytest
from autplay.runtime.http import RequestRuntimeMiddleware, install_error_handlers
from autplay.runtime.metrics import RuntimeMetrics
from fastapi import FastAPI
from psycopg import errors
from sqlalchemy.exc import OperationalError
from sqlalchemy.exc import TimeoutError as PoolTimeout
from starlette.testclient import TestClient
from starlette.types import Receive, Scope, Send


def _failure_app(metrics: RuntimeMetrics, error: Exception) -> FastAPI:
    app = FastAPI()
    install_error_handlers(app)
    app.add_middleware(RequestRuntimeMiddleware, metrics=metrics)
    app.state.attempts = 0

    @app.get("/api/v1/portable-accounts/records")
    @app.post("/api/v1/devices/bind")
    async def unavailable() -> None:
        app.state.attempts += 1
        raise error

    return app


@pytest.mark.parametrize(
    ("failure", "reason"),
    [
        (errors.IdleInTransactionSessionTimeout("private-row"), "timeout"),
        (errors.TransactionTimeout("private-row"), "timeout"),
        (errors.LockNotAvailable("private-row"), "timeout"),
        (errors.QueryCanceled("private-row"), "timeout"),
        (errors.DeadlockDetected("private-row"), "unavailable"),
        (errors.SerializationFailure("private-row"), "unavailable"),
    ],
)
def test_transient_database_error_is_not_an_auth_failure_or_replayed_write(
    failure: errors.DatabaseError, reason: str, caplog: pytest.LogCaptureFixture
) -> None:
    metrics = RuntimeMetrics()
    app = _failure_app(metrics, OperationalError("private-query", {"id": "secret-id"}, failure))
    with TestClient(app) as client, caplog.at_level(logging.WARNING):
        read = client.get("/api/v1/portable-accounts/records")
        write = client.post("/api/v1/devices/bind")
    assert app.state.attempts == 2
    for response, safe in ((read, True), (write, False)):
        assert response.status_code == 503
        assert "no-store" in response.headers["cache-control"]
        assert response.headers["vary"] == "Authorization"
        assert response.headers["pragma"] == "no-cache"
        assert "www-authenticate" not in response.headers
        assert response.headers.get("retry-after") == ("5" if safe else None)
        error = response.json()["error"]
        assert error["code"] == "server_unavailable"
        assert error["request_id"] == response.headers["x-request-id"]
        assert error["retryable"] is safe
        assert not any(
            value in response.text + caplog.text
            for value in ("private-row", "private-query", "secret-id")
        )
    assert all(record.exc_info is None for record in caplog.records)
    assert [getattr(row, "sqlstate", None) for row in caplog.records] == [failure.sqlstate] * 2
    labels = {
        (row.stage, row.reason, row.status)
        for point in metrics.api_history()
        for row in point.diagnostics
    }
    assert labels == {("sync", reason, 503)}


def test_database_pool_timeout_is_temporary_but_application_timeout_is_not_reclassified() -> None:
    for exc, status in (
        (errors.LockNotAvailable("private-row"), 503),
        (PoolTimeout("pool details"), 503),
        (TimeoutError("other component"), 500),
        (OperationalError("invalid", {}, errors.UndefinedTable("private-table")), 500),
        (OperationalError("unknown", {}, Exception("unknown")), 500),
    ):
        with TestClient(_failure_app(RuntimeMetrics(), exc)) as client:
            response = client.get("/api/v1/portable-accounts/records")
        assert response.status_code == status
        assert str(exc) not in response.text


def test_started_response_is_interrupted_without_a_second_response(
    caplog: pytest.LogCaptureFixture,
) -> None:
    async def partial_response(scope: Scope, receive: Receive, send: Send) -> None:
        await send({"type": "http.response.start", "status": 206, "headers": []})
        raise errors.QueryCanceled("private-row")

    app = FastAPI()
    app.add_middleware(RequestRuntimeMiddleware, metrics=RuntimeMetrics())
    app.mount("/api/v1/stream", partial_response)
    with (
        TestClient(app) as client,
        caplog.at_level(logging.WARNING),
        pytest.raises(errors.QueryCanceled),
    ):
        client.get("/api/v1/stream/chunk")
    assert "private-row" not in caplog.text
    assert [record.getMessage() for record in caplog.records] == ["request_database_unavailable"]
