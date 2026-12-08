"""Use two independently authenticated devices against the real playback lease."""

from concurrent.futures import ThreadPoolExecutor
from uuid import UUID, uuid4

from autplay.adapters.postgresql.models import DeviceRow
from autplay.adapters.postgresql.online_playback import OnlinePlaybackService
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.online_playback_http import create_online_playback_router
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session, sessionmaker

from .test_wave_runtime import _principal


def test_online_playback_handoff_fences_the_first_device(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
    try:
        with sessions.begin() as s:
            first = _principal(s, "Phone")
            other = _principal(s, "Unrelated")
            tablet = uuid4()
            s.add(
                DeviceRow(
                    device_id=tablet,
                    user_id=first.user_id,
                    device_name="Tablet",
                    platform="ANDROID",
                    app_version="1.1.4",
                )
            )
        second = Principal(first.user_id, tablet, uuid4(), AccountRole.USER)
        actors = {str(p.device_id): p for p in (first, second, other)}

        def authenticate(request: Request) -> None:
            request.state.principal = actors[request.headers["authorization"]]

        app = FastAPI()
        app.include_router(
            create_online_playback_router(OnlinePlaybackService(sessions), authenticate)
        )
        entry = str(uuid4())
        track_ref_id = str(uuid4())
        checkpoint = {
            "items": [{"entry_id": entry, "track_ref_id": track_ref_id}],
            "current_entry_id": entry,
            "position_ms": 1200,
        }
        with TestClient(app) as http:

            def command(
                device: Principal,
                action: str,
                lease: str | None = None,
                details: dict[str, object] | None = None,
            ) -> dict[str, object]:
                result = http.post(
                    "/online-playback",
                    headers={"authorization": str(device.device_id)},
                    json={"action": action, "lease_id": lease, "checkpoint": details},
                )
                assert result.status_code == 200
                return dict(result.json())

            # An unrelated account cannot view or transfer this checkpoint.
            assert command(other, "transfer")["state"] == "empty"
            with ThreadPoolExecutor(max_workers=2) as pool:
                results = list(
                    pool.map(lambda p: command(p, "acquire", details=checkpoint), (first, second))
                )
            assert {result["state"] for result in results} == {"busy", "granted"}
            index = next(i for i, result in enumerate(results) if result["state"] == "granted")
            old = (first, second)[index]
            new = (second, first)[index]
            original_lease = str(results[index]["lease_id"])
            assert command(new, "transfer")["state"] == "pending"
            assert command(old, "checkpoint", original_lease)["state"] == "yield"
            assert command(new, "transfer")["state"] == "pending"
            assert (
                command(old, "release", original_lease, {**checkpoint, "position_ms": 8700})[
                    "state"
                ]
                == "idle"
            )
            accepted = command(new, "transfer")
            assert accepted["state"] == "granted"
            assert accepted["lease_id"] != original_lease
            saved = accepted["checkpoint"]
            assert isinstance(saved, dict)
            assert saved["current_entry_id"] == entry
            queue = saved["items"]
            assert isinstance(queue, list) and len(queue) == 1
            assert queue[0]["entry_id"] == entry
            assert queue[0]["track_ref_id"] == track_ref_id
            assert saved["position_ms"] == 8700
            assert command(old, "checkpoint", original_lease, checkpoint)["state"] == "lost"
            assert command(old, "acquire")["state"] == "busy"
            UUID(str(accepted["lease_id"]))

            # A device that disappears cannot indefinitely block an explicit takeover.
            assert command(old, "transfer")["state"] == "pending"
            with sessions.begin() as s:
                s.execute(
                    text("UPDATE account.online_playback SET expires_at=now() WHERE user_id=:user"),
                    {"user": first.user_id},
                )
            recovered = command(old, "transfer")
            assert recovered["state"] == "granted"
            assert recovered["checkpoint"] == saved
    finally:
        engine.dispose()
