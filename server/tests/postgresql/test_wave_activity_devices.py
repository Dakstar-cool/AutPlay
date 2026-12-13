"""Opt-in loopback companion for two WaveActivityDeviceTest QA installations."""

import asyncio
import os
from collections import Counter
from pathlib import Path

import pytest
import uvicorn
from autplay.adapters.postgresql.models import ListeningEventRow, PortableAccountRecordRow
from autplay.application.portable_account import PortableAccountService
from autplay.entrypoints.portable_account_http import create_portable_account_router
from autplay.runtime.http import ApiError, install_error_handlers
from fastapi import FastAPI, Request
from sqlalchemy import func, select
from starlette.middleware.base import RequestResponseEndpoint
from starlette.responses import JSONResponse, Response

from .test_portable_accounts import services
from .test_wave_activity_sync import _devices

HOST = "127.0.0.1"
RECORDS = "/portable-accounts/records"


async def _exchange(account: PortableAccountService) -> None:
    sender, receiver = _devices(account)
    assert sender.user_id == receiver.user_id and sender.device_id != receiver.device_id
    devices = {"Bearer qa-sender": sender, "Bearer qa-receiver": receiver}
    reads: Counter[str] = Counter()
    complete = asyncio.Event()
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    install_error_handlers(app)

    def authenticate(request: Request) -> None:
        device = devices.get(request.headers.get("authorization", ""))
        if device is None:
            raise ApiError("account_authentication_failed", "Unknown test device.", 401)
        request.state.principal = device

    @app.middleware("http")
    async def restrict(request: Request, call_next: RequestResponseEndpoint) -> Response:
        if request.client is None or request.client.host != HOST:
            return Response(status_code=403)
        if (request.method, request.url.path) not in {
            ("GET", "/fixture"),
            ("GET", RECORDS),
            ("POST", RECORDS),
        }:
            return Response(status_code=404)
        response = await call_next(request)
        if (
            request.method == "GET"
            and request.url.path == RECORDS
            and request.query_params.get("source") == "records"
            and response.status_code == 200
            and response.headers.get("X-AutPlay-Wave-Activity") == "1"
        ):
            reads[request.headers["authorization"]] += 1
            # Each phone makes two passes, each followed by an explicit first-page replay.
            if all(reads[key] >= 4 for key in devices):
                complete.set()
        return response

    @app.get("/fixture")
    def fixture() -> JSONResponse:
        return JSONResponse(
            {"account_id": str(sender.user_id)}, headers={"Cache-Control": "no-store"}
        )

    app.include_router(create_portable_account_router(account, authenticated=authenticate))
    server = uvicorn.Server(
        uvicorn.Config(
            app,
            host=HOST,
            port=18537,
            proxy_headers=False,
            access_log=False,
            log_config=None,
            server_header=False,
            ws="none",
            timeout_graceful_shutdown=5,
        )
    )
    task = asyncio.create_task(server.serve())
    try:
        async with asyncio.timeout(10):
            while not server.started and not task.done():
                await asyncio.sleep(0.1)
        assert server.started
        print("WaveActivityDeviceTest ready on 127.0.0.1:18537", flush=True)
        await asyncio.wait_for(complete.wait(), timeout=300)
    finally:
        server.should_exit = True
        await asyncio.wait_for(task, timeout=10)

    with account.sessions() as session:
        documents = session.scalars(
            select(PortableAccountRecordRow.document).where(
                PortableAccountRecordRow.user_id == sender.user_id,
                PortableAccountRecordRow.kind == "LISTENING",
            )
        ).all()
        assert len(documents) == 5
        assert (
            session.scalar(
                select(func.count())
                .select_from(ListeningEventRow)
                .where(ListeningEventRow.user_id == sender.user_id)
            )
            == 5
        )
        outcomes: Counter[tuple[str, str]] = Counter()
        for document in documents:
            if document["excluded_from_taste"]:
                assert "wave_activity" not in document
                continue
            signal = document["wave_activity"]
            assert isinstance(signal, dict) and signal["metadata_revision"] == 42
            outcomes[signal["id"], signal["end_reason"]] += 1
        assert outcomes == {
            ("sleep", "MANUAL_NEXT"): 2,
            ("sleep", "SLEEP_TIMER"): 1,
            ("calm", "AUTO"): 1,
        }


@pytest.mark.skipif(
    os.environ.get("AUTPLAY_WAVE_ACTIVITY_DEVICES") != "1",
    reason="requires two opt-in Android QA installations",
)
def test_wave_activity_devices(database_url: str, tmp_path: Path) -> None:
    engine, account, _ = services(database_url, tmp_path)
    try:
        asyncio.run(_exchange(account))
    finally:
        engine.dispose()
