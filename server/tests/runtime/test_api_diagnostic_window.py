"""Sona diagnostics use the existing private, bounded per-minute API window."""

from __future__ import annotations

import asyncio
import json
from dataclasses import asdict
from time import time
from types import SimpleNamespace

import pytest
from autplay.runtime.api_diagnostics import ApiDiagnostic
from autplay.runtime.api_metrics_peers import _MAX_RESPONSE_BYTES, _parse_buckets
from autplay.runtime.http import ApiError, RequestRuntimeMiddleware, install_error_handlers
from autplay.runtime.metrics import MAX_DIAGNOSTIC_GROUPS, RuntimeMetrics, api_window_points
from fastapi import FastAPI
from starlette.responses import JSONResponse, Response
from starlette.testclient import TestClient
from starlette.types import Message, Receive, Scope, Send


def _wire(metrics: RuntimeMetrics) -> bytes:
    return bytes(JSONResponse([asdict(row) for row in metrics.api_window_buckets()]).body)


def test_window_merges_peers_keeps_latest_and_expires(monkeypatch: pytest.MonkeyPatch) -> None:
    start = int(time()) // 60 * 60
    clock = start + 5
    monkeypatch.setattr("autplay.runtime.metrics.time", lambda: clock)
    primary, mobile = RuntimeMetrics(), RuntimeMetrics()
    for service, duration in [(primary, 1.0), (mobile, 0.125)]:
        service.observe_http(
            method="POST",
            route="/api/v1/portable-accounts/{kind}",
            kind="complete",
            code="account_device_limit_reached",
            status_code=409,
            duration_seconds=duration,
        )
        clock += 8
    rows = [row for m in (primary, mobile) for row in _parse_buckets(json.loads(_wire(m)))]
    merged = api_window_points(rows)[-1]
    assert merged.diagnostics == (ApiDiagnostic("complete", "device_limit", 409, 2, 13, 1000),)
    assert merged.requests == 2 and merged.server_errors == 0
    old = json.loads(_wire(mobile))[0]
    del old["diagnostics"], old["omitted"]
    mixed = api_window_points([*rows, *_parse_buckets([old])])[-1]
    assert not mixed.diagnostics_available and mixed.requests == 3
    clock += 30 * 60
    assert not any(point.diagnostics for point in primary.api_history())


def test_diagnostics_bound_and_overflow(monkeypatch: pytest.MonkeyPatch) -> None:
    clock = int(time()) // 60 * 60 - 29 * 60
    monkeypatch.setattr("autplay.runtime.metrics.time", lambda: clock)
    metrics = RuntimeMetrics()
    for _ in range(30):
        for index in range(MAX_DIAGNOSTIC_GROUPS + 2):
            metrics.observe_http(
                method="GET",
                route="/api/v1/profile/capabilities",
                status_code=400 + index,
                duration_seconds=5.0,
            )
        clock += 60
    clock -= 60
    data = _wire(metrics)
    assert len(data) <= _MAX_RESPONSE_BYTES
    buckets = _parse_buckets(json.loads(data))
    assert len(buckets) == 30
    for row in buckets:
        assert row.diagnostics and len(row.diagnostics) == MAX_DIAGNOSTIC_GROUPS
        assert row.omitted == 2
        assert sum(row.counts) == MAX_DIAGNOSTIC_GROUPS + 2


@pytest.mark.parametrize(
    ("index", "bad"),
    [
        (0, "private_url"),
        (1, "raw code"),
        (1, "ok"),
        (1, "login_probe"),
        (2, 200),
        (2, 999),
        (3, 2),
        (3, True),
        (4, 60),
        (5, -1),
    ],
)
def test_peer_cannot_supply_free_text_or_invalid_counts(index: int, bad: object) -> None:
    metrics = RuntimeMetrics()
    metrics.observe_http(
        method="GET", route="/api/v1/account/devices", status_code=401, duration_seconds=0.1
    )
    document = json.loads(_wire(metrics))
    document[0]["diagnostics"][0][index] = bad
    with pytest.raises(ValueError):
        _parse_buckets(document)


def test_route_template_and_error_codes_never_export_private_fields() -> None:
    app = FastAPI()
    metrics = RuntimeMetrics()
    app.add_middleware(RequestRuntimeMiddleware, metrics=metrics)
    install_error_handlers(app)

    @app.post("/api/v1/portable-accounts/{kind}")
    def handle(kind: str) -> None:
        code = "account_receipt_expired" if kind == "complete" else "private_code"
        raise ApiError(code, "private_message", 403)

    with TestClient(app) as client:
        for kind in ("complete", "private_login"):
            result = client.post(
                "/api/v1/portable-accounts/" + kind + "?key=private_query",
                json={"proof": "private_proof"},
            )
            assert result.status_code == 403
            assert result.headers["x-request-id"].encode() not in _wire(metrics)
    assert b"private" not in _wire(metrics)
    assert b"/api/" not in _wire(metrics)
    assert {(d.stage, d.reason) for p in metrics.api_history() for d in p.diagnostics} == {
        ("complete", "expired"),
        ("other", "forbidden"),
    }


def test_stream_failure_is_not_a_success_even_after_headers() -> None:
    app = FastAPI()
    metrics = RuntimeMetrics()
    app.add_middleware(RequestRuntimeMiddleware, metrics=metrics)

    class Interrupted(Response):
        async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
            await send({"type": "http.response.start", "status": 200, "headers": []})
            await send({"type": "http.response.body", "body": b"", "more_body": True})
            raise RuntimeError("private_stream_error")

    @app.get("/api/v1/stream/audio-variants/{variant}")
    def stream() -> Response:
        return Interrupted()

    with TestClient(app, raise_server_exceptions=False) as client:
        client.get("/api/v1/stream/audio-variants/private_variant")
    (item,) = (d for p in metrics.api_history() for d in p.diagnostics)
    assert (item.stage, item.reason, item.status) == ("stream", "server", 200)


@pytest.mark.parametrize("cut", ["receive", "send", "after_response"])
def test_observing_a_disconnect_does_not_consume_extra_frames_or_retry(cut: str) -> None:
    metrics = RuntimeMetrics()
    reads = 0
    sends = 0

    async def receive() -> Message:
        nonlocal reads
        reads += 1
        if reads == 1:
            return {"type": "http.request", "body": b""}
        return {"type": "http.disconnect"}

    async def send(message: Message) -> None:
        nonlocal sends
        sends += 1
        if cut == "send" and message["type"] == "http.response.body":
            raise BrokenPipeError()

    async def app(scope: Scope, read: Receive, write: Send) -> None:
        scope["route"] = SimpleNamespace(path="/account/devices")
        await read()
        await write({"type": "http.response.start", "status": 200, "headers": []})
        if cut == "receive":
            assert (await read())["type"] == "http.disconnect"
            return
        await write({"type": "http.response.body", "body": b""})
        assert (await read())["type"] == "http.disconnect"

    scope: Scope = {"type": "http", "method": "GET", "path": "/api/v1/account/devices"}
    call = RequestRuntimeMiddleware(app, metrics=metrics)(scope, receive, send)
    if cut == "send":
        with pytest.raises(BrokenPipeError):
            asyncio.run(call)
    else:
        asyncio.run(call)
    assert reads == (1 if cut == "send" else 2)
    assert sends == (1 if cut == "receive" else 2)
    (item,) = (d for p in metrics.api_history() for d in p.diagnostics)
    assert item.reason == ("ok" if cut == "after_response" else "disconnect")
