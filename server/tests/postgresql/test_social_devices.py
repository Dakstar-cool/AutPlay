"""Opt-in loopback Sona fixture for the two-installation SocialDeviceTest."""

import asyncio
import os
from collections import Counter
from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid4

import pytest
import uvicorn
from autplay.adapters.postgresql.models import (
    FriendRequestRow,
    FriendRoomInvitationRow,
    FriendshipRow,
    SocialOperationReceiptRow,
)
from autplay.adapters.postgresql.wave import SqlAlchemyWaveService
from autplay.application.social import SocialService
from autplay.entrypoints.social_http import create_social_router
from autplay.runtime.http import ApiError, install_error_handlers
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi import FastAPI, Request
from sqlalchemy import create_engine, func, select, text
from sqlalchemy.orm import Session, sessionmaker
from starlette.responses import JSONResponse

from .test_social_s1c import _instance, _make_friends, _principal

HOST = "127.0.0.1"


async def _exchange(sessions: sessionmaker[Session]) -> None:
    now = datetime.now(UTC).replace(microsecond=0)
    screens = os.environ.get("AUTPLAY_SOCIAL_DEVICES") == "ui"
    # Keep the initial friendship outside the 15-minute window for the UI's nine actions.
    initial = now - timedelta(minutes=16) if screens else now
    key = ec.generate_private_key(ec.SECP256R1())
    with sessions.begin() as session:
        alice = _principal(session, "Alice", initial)
        bob = _principal(session, "Bob", initial)
        _instance(session, key, initial)
    social = SocialService(sessions, key)
    _make_friends(social, alice, bob, initial)
    for user in (alice, bob):
        social.set_settings(
            user,
            {
                "operation_id": str(uuid4()),
                "friend_presence_visibility_enabled": False,
                "room_activity_sharing_enabled": False,
                "invite_availability_enabled": True,
            },
            now,
        )
    live = os.environ.get("AUTPLAY_SOCIAL_DEVICES") == "live"
    wave = SqlAlchemyWaveService(sessions)
    room = wave.create(alice, now, ())
    fixture: dict[str, object] = {
        "alice": str(alice.user_id),
        "bob": str(bob.user_id),
        "room_id": str(room.room_id),
        "alice_card": social.contact_card(alice, now),
        "bob_card": social.contact_card(bob, now),
    }
    devices = {"Bearer qa-alice": alice, "Bearer qa-bob": bob}
    complete = asyncio.Event()
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    install_error_handlers(app)

    def authenticate(request: Request) -> None:
        device = devices.get(request.headers.get("authorization", ""))
        if device is None or request.client is None or request.client.host != HOST:
            raise ApiError("account_authentication_failed", "Unknown test device.", 401)
        request.state.principal = device

    @app.get("/fixture")
    def setup() -> JSONResponse:
        return JSONResponse(fixture, headers={"Cache-Control": "no-store"})

    if live:
        fixture["stage"] = 0

        @app.post("/stage/{stage}")
        async def advance(request: Request, stage: int) -> JSONResponse:
            authenticate(request)
            if (
                stage not in range(1, 12)
                or fixture["stage"] != stage - 1
                or request.state.principal != (bob if stage % 2 else alice)
            ):
                raise ApiError("conflict", "Unexpected screen step.", 409)
            fixture["stage"] = stage
            print(f"SocialDeviceTest ready stage {stage}", flush=True)
            return JSONResponse({"stage": stage})

    if screens:

        @app.post("/next-room")
        def next_room(request: Request) -> JSONResponse:
            authenticate(request)
            assert request.state.principal == alice
            current = datetime.now(UTC)
            wave.close(UUID(str(fixture["room_id"])), alice, current)
            fixture["room_id"] = str(wave.create(alice, current, ()).room_id)
            return JSONResponse(fixture, headers={"Cache-Control": "no-store"})

        @app.post("/replace-request")
        def replace_request(request: Request) -> JSONResponse:
            authenticate(request)
            assert request.state.principal == alice
            current = datetime.now(UTC)
            outgoing = social.snapshot(bob, current)["outgoing_requests"]
            assert isinstance(outgoing, list) and len(outgoing) == 1
            social.command(
                bob,
                {
                    "operation_id": str(uuid4()),
                    "action": "CANCEL_REQUEST",
                    "target_account_id": str(alice.user_id),
                    "expected_request_id": outgoing[0]["request_id"],
                },
                current,
            )
            social.command(
                bob,
                {
                    "operation_id": str(uuid4()),
                    "action": "SEND_REQUEST",
                    "contact_card": fixture["alice_card"],
                },
                current,
            )
            fresh = social.snapshot(bob, current)["outgoing_requests"]
            assert isinstance(fresh, list) and len(fresh) == 1
            return JSONResponse(
                {"request_id": fresh[0]["request_id"]}, headers={"Cache-Control": "no-store"}
            )

        @app.post("/shorten")
        def shorten(request: Request) -> JSONResponse:
            authenticate(request)
            deadline = datetime.now(UTC).replace(microsecond=0) + timedelta(seconds=8)
            with sessions.begin() as session:
                if request.state.principal == bob:
                    invitation = session.scalars(
                        select(FriendRoomInvitationRow).where(
                            FriendRoomInvitationRow.room_id == UUID(str(fixture["room_id"])),
                            FriendRoomInvitationRow.state == "PENDING",
                        )
                    ).one()
                    invitation.expires_at = deadline
                else:
                    pending = session.scalars(
                        select(FriendRequestRow).where(FriendRequestRow.state == "PENDING")
                    ).one()
                    pending.expires_at = deadline
            return JSONResponse({}, headers={"Cache-Control": "no-store"})

        @app.post("/cleanup")
        def cleanup(request: Request) -> JSONResponse:
            authenticate(request)
            social.cleanup(datetime.now(UTC))
            return JSONResponse({}, headers={"Cache-Control": "no-store"})

    @app.post("/finish")
    async def finish(request: Request) -> JSONResponse:
        authenticate(request)
        if request.state.principal != alice:
            raise ApiError("forbidden", "Only the test host may finish.", 403)
        complete.set()
        return JSONResponse({"finished": True}, headers={"Cache-Control": "no-store"})

    app.include_router(create_social_router(social, authenticated=authenticate))
    server = uvicorn.Server(
        uvicorn.Config(
            app,
            host=HOST,
            port=18538,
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
        print("SocialDeviceTest ready on 127.0.0.1:18538", flush=True)
        await asyncio.wait_for(complete.wait(), timeout=600 if screens or live else 300)
    finally:
        server.should_exit = True
        await asyncio.wait_for(task, timeout=10)

    with sessions() as session:
        assert session.scalar(select(func.count()).select_from(FriendshipRow)) == int(live)
        requests = Counter({"ACCEPTED": 2, "DECLINED": 1})
        invitations = Counter({"CANCELLED": 1})
        if live:
            assert fixture["stage"] == 11
            invitations.update({"CANCELLED": 1})
        if screens:
            requests.update({"EXPIRED": 1, "CANCELLED": 1})
            # Removing the friend cancels the invitation to the already closed room.
            invitations.update({"CANCELLED": 1, "ACCEPTED": 1, "EXPIRED": 1})
            assert (
                session.scalar(
                    select(FriendRoomInvitationRow.accepted_device_id).where(
                        FriendRoomInvitationRow.state == "ACCEPTED"
                    )
                )
                == bob.device_id
            )
        assert Counter(session.scalars(select(FriendRequestRow.state))) == requests
        assert Counter(session.scalars(select(FriendRoomInvitationRow.state))) == invitations
        # Removing a friend also cancels invitations. Require Alice's explicit revocation.
        assert session.scalar(
            select(func.count())
            .select_from(SocialOperationReceiptRow)
            .where(
                SocialOperationReceiptRow.actor_user_id == alice.user_id,
                SocialOperationReceiptRow.action == "CANCEL_ROOM_INVITATION",
            )
        ) == (2 if live else 1)
        assert session.scalar(text("SELECT count(*) FROM social.wave_push_delivery")) == 0
        assert session.scalar(text("SELECT count(*) FROM social.friend_request_push_delivery")) == 0


@pytest.mark.skipif(
    os.environ.get("AUTPLAY_SOCIAL_DEVICES") not in {"1", "ui", "live"},
    reason="requires two opt-in Android QA installations",
)
def test_social_devices(database_url: str) -> None:
    engine = create_engine(database_url)
    try:
        asyncio.run(_exchange(sessionmaker(engine, class_=Session, expire_on_commit=False)))
    finally:
        engine.dispose()
