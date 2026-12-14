"""Opt-in loopback Sona for a round trip between two real QA playback services."""

import asyncio
import os
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest
import uvicorn
from autplay.adapters.postgresql.online_playback import OnlinePlaybackAction, OnlinePlaybackService
from autplay.application.portable_account import PortableAccountService
from autplay.domain.auth import Principal
from autplay.entrypoints.online_playback_http import create_online_playback_router
from autplay.runtime.http import ApiError, install_error_handlers
from fastapi import FastAPI, Request
from sqlalchemy import text
from starlette.responses import JSONResponse

from .test_portable_accounts import services
from .test_wave_activity_sync import _devices

HOST = "127.0.0.1"


class _PlaybackLog(OnlinePlaybackService):
    """Keep the original SQL transactions and record only successful changes of ownership."""

    def __init__(self, account: PortableAccountService) -> None:
        super().__init__(account.sessions)
        self.yielded: list[UUID] = []
        self.releases: list[tuple[UUID, dict[str, Any]]] = []
        self.transfers: list[tuple[UUID, dict[str, Any]]] = []

    def change(
        self,
        actor: Principal,
        action: OnlinePlaybackAction,
        lease_id: UUID | None,
        checkpoint: dict[str, Any] | None,
    ) -> dict[str, object]:
        reply = super().change(actor, action, lease_id, checkpoint)
        if reply["state"] == "yield":
            self.yielded.append(actor.device_id)
        if action == OnlinePlaybackAction.RELEASE and reply["state"] == "idle":
            assert checkpoint is not None
            self.releases.append((actor.device_id, checkpoint))
        if action == OnlinePlaybackAction.TRANSFER and reply["state"] == "granted":
            received = reply["checkpoint"]
            assert isinstance(received, dict)
            self.transfers.append((actor.device_id, received))
        return reply


async def _exchange(account: PortableAccountService) -> None:
    sender, receiver = _devices(account)
    assert sender.user_id == receiver.user_id and sender.device_id != receiver.device_id
    devices = {"Bearer qa-sender": sender, "Bearer qa-receiver": receiver}
    recordings = [str(uuid4()) for _ in range(4)]
    playback = _PlaybackLog(account)
    complete = asyncio.Event()
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    install_error_handlers(app)
    stage = 0

    def principal(request: Request) -> Principal:
        actor = devices.get(request.headers.get("authorization", ""))
        if actor is None or request.client is None or request.client.host != HOST:
            raise ApiError("account_authentication_failed", "Unknown test device.", 401)
        return actor

    def authenticate(request: Request) -> None:
        request.state.principal = principal(request)

    @app.get("/fixture")
    async def fixture(request: Request) -> JSONResponse:
        actor = principal(request)
        return JSONResponse(
            {
                "account_id": str(actor.user_id),
                "device_id": str(actor.device_id),
                "recordings": recordings,
                "stage": stage,
                "positions": [state["position_ms"] for _, state in playback.transfers],
            },
            headers={"Cache-Control": "no-store"},
        )

    @app.post("/advance/{step}")
    async def advance(request: Request, step: int) -> JSONResponse:
        nonlocal stage
        # Receiver ready, sender playing, receiver playing, sender resumed, receiver paused,
        # sender paused and lease released. Only the Android tests advance these barriers.
        if (
            step != stage + 1
            or step > 6
            or principal(request) != (receiver if step % 2 else sender)
        ):
            raise ApiError("conflict", "Unexpected playback step.", 409)
        stage = step
        if stage == 6:
            complete.set()
        return JSONResponse({"stage": stage})

    app.include_router(create_online_playback_router(playback, authenticate), prefix="/api/v1")
    server = uvicorn.Server(
        uvicorn.Config(
            app,
            host=HOST,
            port=18539,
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
        print("PlaybackTransferDeviceTest ready on 127.0.0.1:18539", flush=True)
        await asyncio.wait_for(complete.wait(), timeout=300)
    finally:
        server.should_exit = True
        await asyncio.wait_for(task, timeout=10)

    assert playback.yielded == [sender.device_id, receiver.device_id]
    assert [device for device, _ in playback.releases] == [
        sender.device_id,
        receiver.device_id,
        sender.device_id,
    ]
    assert [device for device, _ in playback.transfers] == [receiver.device_id, sender.device_id]
    for index, (_, state) in enumerate(playback.transfers):
        assert state == playback.releases[index][1]
        assert state["genre"] == "calm" and state["wave_mode"] == "GENERAL"
        assert state["repeat_mode"] == "ALL"
        assert [item["recording_id"] for item in state["items"]] == [
            recordings[i] for i in (0, 1, 2, 1, 3)
        ]
        assert state["current_entry_id"] == state["items"][index + 1]["entry_id"]
        assert 7000 * (index + 1) <= state["position_ms"] < 40000
    with account.sessions() as session:
        row = session.execute(
            text(
                "SELECT device_id, lease_id, checkpoint FROM account.online_playback "
                "WHERE user_id=:user"
            ),
            {"user": sender.user_id},
        ).one()
        assert row.device_id is None and row.lease_id is None
        assert row.checkpoint == playback.releases[-1][1]


@pytest.mark.skipif(
    os.environ.get("AUTPLAY_PLAYBACK_DEVICES") != "1",
    reason="requires two opt-in Android QA installations",
)
def test_playback_devices(database_url: str, tmp_path: Path) -> None:
    engine, account, _ = services(database_url, tmp_path)
    try:
        asyncio.run(_exchange(account))
    finally:
        engine.dispose()
