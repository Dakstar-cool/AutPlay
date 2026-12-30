"""Network report boundary, aggregation and delivery under failure."""

from __future__ import annotations

import asyncio
import json
from dataclasses import replace
from time import time
from unittest.mock import Mock
from uuid import UUID, uuid4

from autplay.application.auth import AuthService
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.auth_http import bearer_authentication
from autplay.entrypoints.network_diagnostics_http import network_diagnostics_router
from autplay.runtime.api_diagnostics import ApiDiagnostic
from autplay.runtime.diagnostic_history import (
    DiagnosticRecorder,
    DiagnosticSample,
    DiagnosticStore,
    active_alerts,
    recording,
)
from autplay.runtime.http import RequestRuntimeMiddleware, install_error_handlers
from autplay.runtime.metrics import RuntimeMetrics
from fastapi import FastAPI
from sqlalchemy.exc import SQLAlchemyError
from starlette.testclient import TestClient

_PATH = "/api/v1/diagnostics/network"
_AUTH = {"Authorization": "Bearer fixture"}
_VERSION = "X-AutPlay-Android-Version"
_SAMPLE = DiagnosticSample(20000000, "api", "complete", "auth", 403, "1.1.10", 2, 45, 50)


def _client(store: Mock, metrics: RuntimeMetrics) -> TestClient:
    app = FastAPI()
    install_error_handlers(app)
    app.add_middleware(RequestRuntimeMiddleware, metrics=metrics)
    auth = Mock(spec=AuthService)
    auth.authenticate_access.return_value = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    app.include_router(
        network_diagnostics_router(store, bearer_authentication(auth)), prefix="/api/v1"
    )
    return TestClient(app)


def _event() -> dict[str, object]:
    return dict(
        minute=int(time()) // 60 - 9, stage="login", version="1.1.10", reason="tls", count=3
    )


def test_authenticated_report_is_idempotent_and_excluded_from_its_own_diagnostics() -> None:
    store = Mock(spec=DiagnosticStore)
    metrics = RuntimeMetrics(recorder=DiagnosticRecorder(store))
    batch = uuid4()
    event = _event()
    payload = {"batch_id": str(batch), "events": [event]}
    with _client(store, metrics) as client:
        assert client.post(_PATH, json=payload).status_code == 401
        assert client.post(_PATH, content=b"x" * 8193, headers=_AUTH).status_code == 413
        store.append.assert_not_called()
        for _ in range(2):
            response = client.post(_PATH, json=payload, headers=_AUTH)
            assert response.status_code == 204 and not response.content
            assert response.headers["cache-control"] == "no-store"
        assert store.append.call_args_list[0] == store.append.call_args_list[1]
        assert store.append.call_args.kwargs == {"batch_id": batch}
        (sample,) = store.append.call_args.args[0]
        assert isinstance(event["minute"], int)
        assert sample == DiagnosticSample(
            event["minute"], "android", "login", "tls", 0, "1.1.10", 3, 0, 0
        )
        store.append.return_value = False
        result = client.post(_PATH, json=payload, headers=_AUTH)
        assert result.status_code == 429 and result.headers["retry-after"] == "60"
        store.append.side_effect = SQLAlchemyError("secret_db_url")
        result = client.post(_PATH, json=payload, headers=_AUTH)
        assert result.status_code == 503 and "secret_db_url" not in result.text
    assert not any(point.requests for point in metrics.api_history())


def test_invalid_or_unbounded_payloads_are_never_saved_or_echoed() -> None:
    store = Mock(spec=DiagnosticStore)
    batch = str(uuid4())
    event = _event()
    bad: list[dict[str, object]] = [
        {"version": "private_text"},
        {"version": "01.1.3"},
        {"version": "1.0.1000"},
        {"stage": "private_text"},
        {"reason": "server"},
        {"reason": "errors"},
        {"reason": []},
        {"count": True},
        {"count": 0},
        {"count": 1001},
        {"minute": 0},
        {"minute": int(time()) // 60 + 7},
        {"url": "private_text"},
        {"token": "private_text"},
        {"user_id": "private_text"},
    ]
    with _client(store, RuntimeMetrics()) as client:
        for events in [[], [event] * 33, [event, event], *[[event | diff] for diff in bad]]:
            response = client.post(_PATH, headers=_AUTH, json={"batch_id": batch, "events": events})
            assert response.status_code == 400
            assert "private_text" not in response.text
        for payload in [
            {"batch_id": str(UUID(int=0)), "events": [event]},
            {"batch_id": batch, "events": [event], "private_text": 1},
        ]:
            assert client.post(_PATH, headers=_AUTH, json=payload).status_code == 400
        duplicate = '{"events":[],"events":[' + json.dumps(event) + '],"batch_id":"' + batch + '"}'
        for content in [duplicate, "[" * 1500, "not json"]:
            response = client.post(
                _PATH, headers={**_AUTH, "Content-Type": "application/json"}, content=content
            )
            assert response.status_code == 400
    store.append.assert_not_called()


def test_alerts_distinguish_sources_and_merge_versions_but_not_normal_login_probes() -> None:
    store = Mock(spec=DiagnosticStore)
    network = replace(_SAMPLE, source="android", reason="dns", status=0, count=4)
    store.recent.return_value = (
        _SAMPLE,
        replace(_SAMPLE, status=401, version="1.1.9", count=3, last_second=56),
        replace(_SAMPLE, reason="ok", count=300),
        replace(_SAMPLE, reason="login_probe", count=50),
        network,
        replace(network, source="api", status=500),
    )
    assert active_alerts(store) == (
        replace(_SAMPLE, count=5, version="mixed", status=0, last_second=56),
    )
    store.recent.return_value = ()
    assert not active_alerts(store)


def test_writer_keeps_ambiguous_flush_id_and_bounds_new_groups() -> None:
    store = Mock(spec=DiagnosticStore)
    recorder = DiagnosticRecorder(store)
    item = ApiDiagnostic("devices", "auth", 401, 1, 6, 104)
    recorder.observe(1, item, "1.1.10")
    recorder.observe(1, item._replace(last_second=8, max_ms=3), "1.1.10")
    store.append.side_effect = [SQLAlchemyError(), True, True]
    recorder.flush()
    for index in range(200):
        recorder.observe(2, item, f"1.0.{index}")
    recorder.flush()
    recorder.flush()
    first, retry, next_batch = store.append.call_args_list
    assert first == retry
    assert first.args[0] == (
        DiagnosticSample(1, "api", "devices", "auth", 401, "1.1.10", 2, 8, 104),
    )
    assert first.kwargs["flush_id"] != next_batch.kwargs["flush_id"]
    assert len(next_batch.args[0]) == 128


def test_http_history_flushes_at_shutdown_and_drops_untrusted_version_labels() -> None:
    store = Mock(spec=DiagnosticStore)
    recorder = DiagnosticRecorder(store)
    metrics = RuntimeMetrics(recorder=recorder)
    app = FastAPI()
    app.add_middleware(RequestRuntimeMiddleware, metrics=metrics)

    @app.get("/api/v1/account/devices")
    def devices() -> dict[str, str]:
        return {}

    async def exercise() -> None:
        async with recording(recorder):
            with TestClient(app) as client:
                for headers in [
                    [(_VERSION, "1.1.10")],
                    [(_VERSION, "private_value")],
                    [(_VERSION, "1.0.0"), (_VERSION, "1.1.1")],
                    [],
                ]:
                    assert client.get("/api/v1/account/devices", headers=headers).status_code == 200
            store.append.assert_not_called()

    asyncio.run(exercise())
    rows = store.append.call_args.args[0]
    assert sum(r.count for r in rows if r.version == "1.1.10") == 1
    assert sum(r.count for r in rows if r.version == "unknown") == 3
    assert all(r.reason == "ok" and r.stage == "devices" for r in rows)
    assert b"private_value" not in metrics.render()[0]
