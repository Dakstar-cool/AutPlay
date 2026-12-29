"""Use two independently authenticated devices against the real playback lease."""

from concurrent.futures import ThreadPoolExecutor
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.models import DeviceRow
from autplay.adapters.postgresql.online_playback import OnlinePlaybackService
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.online_playback_http import (
    PlaybackCheckpoint,
    create_online_playback_router,
)
from autplay.runtime.http import install_error_handlers
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient
from pydantic import ValidationError
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session, sessionmaker

from .test_wave_runtime import _principal


@pytest.mark.parametrize(
    "genre",
    [
        None,
        "workout",
        "hip_hop",
        "a" * 24,
        "tag:post rock",
        "tag:deathcore",
        "tag:r&b",
        "tag:фолк/эмбиент",
        "tag:90s (lo\u2019fi)",
        "tag:" + "a" * 100,
    ],
)
def test_checkpoint_accepts_wave_keys_without_rewriting(genre: str | None) -> None:
    entry = uuid4()
    checkpoint = PlaybackCheckpoint.model_validate(
        {
            "items": [{"entry_id": entry}],
            "current_entry_id": entry,
            "position_ms": 1000,
            "wave_mode": "GENERAL",
            "genre": genre,
        }
    )
    assert checkpoint.model_dump(mode="json")["genre"] == genre


@pytest.mark.parametrize(
    "genre",
    [
        "a" * 25,
        "post rock",
        "tag:",
        "tag:123",
        "tag:rock",
        "tag:unknown",
        "tag:дэткор",
        "tag:Post Rock",
        "tag:post-rock",
        "tag:post  rock",
        "tag:post rock ",
        "tag:ambient|private",
        "tag:ambient\n",
        "tag:ambient\u202e",
        "tag:https://example.invalid",
        "tag:" + "a" * 101,
    ],
)
def test_checkpoint_rejects_noncanonical_genre(genre: str) -> None:
    entry = uuid4()
    with pytest.raises(ValidationError):
        PlaybackCheckpoint.model_validate(
            {
                "items": [{"entry_id": entry}],
                "current_entry_id": entry,
                "position_ms": 0,
                "wave_mode": "GENERAL",
                "genre": genre,
            }
        )


def test_checkpoint_only_accepts_custom_tags_in_a_wave() -> None:
    entry = uuid4()
    with pytest.raises(ValidationError):
        PlaybackCheckpoint.model_validate(
            {
                "items": [{"entry_id": entry}],
                "current_entry_id": entry,
                "position_ms": 0,
                "genre": "tag:metal",
            }
        )


def test_unfamiliar_flag_preserves_legacy_checkpoint_shape() -> None:
    entry = uuid4()
    payload = {"items": [{"entry_id": entry}], "current_entry_id": entry, "position_ms": 0}
    old = PlaybackCheckpoint.model_validate(payload)
    explicit = PlaybackCheckpoint.model_validate({**payload, "unfamiliar_only": False})
    assert old.unfamiliar_only is False
    assert "unfamiliar_only" not in old.model_dump()
    assert old.model_dump(mode="json") == explicit.model_dump(mode="json")


@pytest.mark.parametrize(
    "fields",
    [
        {"unfamiliar_only": 1},
        {"unfamiliar_only": "false"},
        {"unfamiliar_only": None},
        {"wave_mode": "GENERAL"},
        {"genre": "workout"},
        {"album_title": "Album"},
        {"album_artist": ""},
    ],
)
def test_unfamiliar_checkpoint_rejects_mixed_modes_and_non_boolean_flags(
    fields: dict[str, object],
) -> None:
    entry = uuid4()
    with pytest.raises(ValidationError):
        PlaybackCheckpoint.model_validate(
            {
                "items": [{"entry_id": entry}],
                "current_entry_id": entry,
                "position_ms": 0,
                "unfamiliar_only": True,
                **fields,
            }
        )


@pytest.mark.parametrize("kind", ["ordinary", "thematic", "unfamiliar"])
def test_online_playback_handoff_fences_the_first_device(database_url: str, kind: str) -> None:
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
        install_error_handlers(app)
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
        wave = kind == "thematic"
        if wave:
            checkpoint.update(wave_mode="GENERAL", genre="tag:post rock")
        elif kind == "unfamiliar":
            checkpoint.update(wave_mode=None, unfamiliar_only=True)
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
            if kind == "unfamiliar":
                rejected = http.post(
                    "/online-playback",
                    headers={"authorization": str(old.device_id)},
                    json={
                        "action": "release",
                        "lease_id": original_lease,
                        "checkpoint": {
                            **checkpoint,
                            "items": [
                                {"entry_id": entry},
                                {"entry_id": str(uuid4()), "album_track": True},
                            ],
                        },
                    },
                )
                assert rejected.status_code == 422
                assert command(other, "transfer")["state"] == "empty"
            if wave:
                rejected = http.post(
                    "/online-playback",
                    headers={"authorization": str(old.device_id)},
                    json={
                        "action": "checkpoint",
                        "lease_id": original_lease,
                        "checkpoint": {**checkpoint, "genre": "tag:private|label"},
                    },
                )
                assert rejected.status_code == 422
                assert "private" not in rejected.text
                assert command(other, "transfer")["state"] == "empty"
                assert command(old, "checkpoint", original_lease, checkpoint)["state"] == "granted"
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
            assert saved["genre"] == ("tag:post rock" if wave else None)
            assert saved["wave_mode"] == ("GENERAL" if wave else None)
            if kind == "unfamiliar":
                assert saved["unfamiliar_only"] is True
            else:
                assert "unfamiliar_only" not in saved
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
