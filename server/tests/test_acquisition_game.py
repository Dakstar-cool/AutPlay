"""Owner-only game control goes through a single command slot, never a worker database."""

from __future__ import annotations

import json
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import cast
from urllib.parse import urlencode
from uuid import UUID, uuid4

import pytest
from autplay.application.acquisition_control import AcquisitionControlService
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import AuthenticatedWebSession, WebActor, WebAdminError
from autplay.entrypoints.acquisition_control_http import create_acquisition_control_router
from autplay.entrypoints.admin_web_http import WebAdminHttp
from autplay.runtime.web_security import MAX_FORM_BYTES, encode_request_integrity_token
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from starlette.testclient import TestClient

_ORIGIN = "http://127.0.0.1:8787"
_ROUTE = "/admin/acquisition/game-mode"
_HEADERS = {"Origin": _ORIGIN}
_SLOT = "requests/network-game.request"
_CSRF = b"x" * 32


def _actor(role: AccountRole = AccountRole.OWNER) -> WebActor:
    return WebActor(uuid4(), uuid4(), uuid4(), role, 0)


def _heartbeat(root: Path, **patch: object) -> None:
    age = patch.pop("age", 0)
    assert type(age) is int
    game = {
        "version": 1,
        "operation_id": None,
        "result": None,
        "base_kib_s": 1024,
        "remaining_ms": 0,
        **patch,
    }
    value = {
        "schema_version": 1,
        "last_seen_unix": time.time() - age,
        "sources": ["jamendo"],
        "network_game": game,
    }
    (root / "agent.json").write_text(json.dumps(value), encoding="utf-8")


class _Web:
    def __init__(self, actor: WebActor) -> None:
        self.actor = actor

    def authenticate_safe_get(
        self, bearer: bytes, *, head: bool = False
    ) -> AuthenticatedWebSession:
        assert head, "background reads may not rotate the session"
        if bearer != b"owner":
            raise WebAdminError("authentication_required")
        return AuthenticatedWebSession(self.actor, _CSRF)

    def authenticate(self, bearer: bytes, *, mutation: bool) -> AuthenticatedWebSession:
        assert mutation
        if bearer != b"owner":
            raise WebAdminError("authentication_required")
        return AuthenticatedWebSession(self.actor, _CSRF)

    def validate_csrf(self, actor: WebActor, csrf: bytes, operation_id: UUID) -> None:
        assert actor == self.actor and isinstance(operation_id, UUID)
        if csrf != _CSRF:
            raise WebAdminError("csrf_invalid")


def _client(root: Path, role: AccountRole = AccountRole.OWNER) -> TestClient:
    app = FastAPI()
    app.include_router(
        create_acquisition_control_router(
            web=cast(WebAdminHttp, _Web(_actor(role))),
            acquisition=AcquisitionControlService(root),
            renderer=AdminTemplateRenderer(),
            origin=_ORIGIN,
        )
    )
    client = TestClient(app, base_url=_ORIGIN)
    client.cookies.set("autplay_admin_dev", "owner")
    return client


def _form(action: str = "game", operation: str | None = None) -> dict[str, str]:
    fields = {
        "operation_id": operation or str(uuid4()),
        "action": action,
        "csrf_token": encode_request_integrity_token(_CSRF),
    }
    if action == "game":
        fields["minutes"] = "75"
    return fields


def test_acknowledged_start_stop_and_no_optimistic_status(tmp_path: Path) -> None:
    _heartbeat(tmp_path)
    slot = tmp_path / _SLOT
    with _client(tmp_path) as client:
        first = client.get(_ROUTE)
        assert first.status_code == 200 and first.headers["cache-control"] == "no-store"
        assert "set-cookie" not in first.headers
        state = first.json()
        assert state["available"] and not state["pending"]
        assert state["remaining_ms"] == 0 and state["base_kib_s"] == 1024
        form = _form(operation=state["operation_id"])
        accepted = client.post(_ROUTE, data=form, headers=_HEADERS)
        assert accepted.status_code == 202 and accepted.headers["cache-control"] == "no-store"
        assert accepted.json()["pending"] and accepted.json()["remaining_ms"] == 0
        assert accepted.json()["operation_id"] != form["operation_id"]
        payload = json.loads(slot.read_bytes())
        assert payload == {
            "version": 1,
            "operation_id": form["operation_id"],
            "issued_at": payload["issued_at"],
            "minutes": 75,
        }
        assert type(payload["issued_at"]) is int and 0 <= time.time() - payload["issued_at"] < 30
        assert not list((tmp_path / "requests").glob("*.json"))
        assert client.get(_ROUTE).json()["pending"]
        assert client.post(_ROUTE, data=form, headers=_HEADERS).status_code == 409
        assert client.post(_ROUTE, data=_form("resume"), headers=_HEADERS).status_code == 409
        assert json.loads(slot.read_bytes()) == payload
        _heartbeat(
            tmp_path,
            age=4,
            remaining_ms=60_000,
            base_kib_s=2048,
            operation_id=form["operation_id"],
            result="applied",
        )
        slot.unlink()
        current = client.get(_ROUTE).json()
        assert not current["pending"] and current["base_kib_s"] == 2048
        assert current["last_operation_id"] == form["operation_id"]
        assert current["result"] == "applied" and 0 < current["remaining_ms"] <= 56_000
        assert client.post(_ROUTE, data=_form(), headers=_HEADERS).status_code == 409
        stop = _form("resume", current["operation_id"])
        assert client.post(_ROUTE, data=stop, headers=_HEADERS).status_code == 202
        assert json.loads(slot.read_bytes())["minutes"] == 0
        _heartbeat(tmp_path, operation_id=stop["operation_id"], result="applied")
        slot.unlink()
        assert client.get(_ROUTE).json()["remaining_ms"] == 0
        assert client.post(_ROUTE, data=stop, headers=_HEADERS).status_code == 409


def test_game_authorization_origin_and_exact_form(tmp_path: Path) -> None:
    _heartbeat(tmp_path)
    with _client(tmp_path, AccountRole.ADMIN) as client:
        assert client.get(_ROUTE).status_code == 403
        assert client.post(_ROUTE, data=_form(), headers=_HEADERS).status_code == 403
    with _client(tmp_path) as client:
        assert client.post(_ROUTE, data=_form()).status_code == 403
        assert (
            client.post(_ROUTE, data=_form(), headers={"Origin": "https://example.org"}).status_code
            == 403
        )
        bad_csrf = {**_form(), "csrf_token": encode_request_integrity_token(b"y" * 32)}
        assert client.post(_ROUTE, data=bad_csrf, headers=_HEADERS).status_code == 403
        for changes in [
            {"operation_id": uuid4().hex},
            {"unknown": "field"},
            {"action": "resume"},
            {"action": "auto"},
            *({"minutes": s} for s in ("", "0", "-1", "1.5", "\u0661", "1441", "123456789")),
        ]:
            response = client.post(_ROUTE, data={**_form(), **changes}, headers=_HEADERS)
            assert response.status_code == 400
            assert response.json() == {"error": "game_mode_invalid"}
        for body in (urlencode(_form()) + "&minutes=60", "a" * (MAX_FORM_BYTES + 1)):
            response = client.post(
                _ROUTE,
                content=body,
                headers={**_HEADERS, "Content-Type": "application/x-www-form-urlencoded"},
            )
            assert response.status_code == 400
        client.cookies.clear()
        assert client.get(_ROUTE).status_code == 401
        assert client.post(_ROUTE, data=_form(), headers=_HEADERS).status_code == 401
    assert not (tmp_path / _SLOT).exists()


def test_unavailable_stale_legacy_and_invalid_agent_fail_closed(tmp_path: Path) -> None:
    heartbeat = tmp_path / "agent.json"
    with _client(tmp_path) as client:
        assert client.get(_ROUTE).json()["available"] is False
        invalid: list[dict[str, object]] = [
            {"age": 31},
            {"age": -60},
            {"version": True},
            {"remaining_ms": True},
            {"remaining_ms": 86_400_001},
            {"base_kib_s": 2048.0},
            {"base_kib_s": 512},
            {"result": "applied"},
            {"operation_id": "invalid", "result": "applied"},
            {"unexpected": "private-clue"},
        ]
        for changes in invalid:
            _heartbeat(tmp_path, **changes)
            status = client.get(_ROUTE)
            assert status.json()["available"] is False and "private-clue" not in status.text
            assert client.post(_ROUTE, data=_form(), headers=_HEADERS).status_code == 503
        heartbeat.write_text(json.dumps({"schema_version": 1, "last_seen_unix": time.time()}))
        assert client.post(_ROUTE, data=_form(), headers=_HEADERS).status_code == 503
        assert not (tmp_path / _SLOT).exists()


def test_concurrent_commands_have_one_winner_and_rejection_is_not_replayed(tmp_path: Path) -> None:
    control = AcquisitionControlService(tmp_path)
    actor = _actor()
    previous = uuid4()
    _heartbeat(tmp_path, remaining_ms=2, age=1, operation_id=str(previous), result="rejected")
    assert control.game_mode(actor)["remaining_ms"] == 0
    with pytest.raises(WebAdminError, match="game_mode_conflict"):
        control.request_game_mode(actor, previous, minutes=1)

    def submit(minutes: int) -> bool:
        try:
            control.request_game_mode(actor, uuid4(), minutes=minutes)
        except WebAdminError as exc:
            assert exc.code == "game_mode_conflict"
            return False
        return True

    with ThreadPoolExecutor(4) as pool:
        assert sum(pool.map(submit, [1, 1440, 60, 75])) == 1
    assert json.loads((tmp_path / _SLOT).read_bytes())["minutes"] in (1, 1440, 60, 75)
