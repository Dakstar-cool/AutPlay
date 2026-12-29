"""Verify the actual driver error, rollback and subsequent request on a reused connection."""

from autplay.runtime.http import RequestRuntimeMiddleware, install_error_handlers
from autplay.runtime.metrics import RuntimeMetrics
from fastapi import FastAPI
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text


def test_http_lock_timeout_recovers_after_release(database_url: str) -> None:
    engine = create_engine(database_url, pool_size=2, max_overflow=0)
    app = FastAPI()
    metrics = RuntimeMetrics()
    install_error_handlers(app)
    app.add_middleware(RequestRuntimeMiddleware, metrics=metrics)
    attempts = 0
    lock = text("SELECT pg_advisory_xact_lock(1110, 23)")

    @app.get("/api/v1/portable-accounts/records")
    def read() -> bool:
        nonlocal attempts
        attempts += 1
        with engine.begin() as connection:
            connection.execute(text("SET LOCAL lock_timeout = '100ms'"))
            connection.execute(lock)
        return True

    try:
        with TestClient(app) as client, engine.connect() as blocker:
            with blocker.begin():
                blocker.execute(lock)
                response = client.get("/api/v1/portable-accounts/records")
                assert response.status_code == 503
                assert response.headers["retry-after"] == "5"
                assert response.json()["error"]["request_id"] == response.headers["x-request-id"]
                assert "advisory" not in response.text
            # Keep the first pool slot checked out, forcing reuse of the failed one.
            retry = client.get("/api/v1/portable-accounts/records")
            assert retry.status_code == 200 and retry.json() is True
            assert attempts == 2
        assert [
            (row.stage, row.reason, row.status)
            for point in metrics.api_history()
            for row in point.diagnostics
        ] == [("sync", "timeout", 503)]
    finally:
        engine.dispose()
