"""HTTP boundaries of the one-shot rescue console and the private agent socket."""

import secrets
import sqlite3
import sys
import tempfile
import threading
import time
from collections.abc import Iterator
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

import pytest
import uvicorn
from autplay.application.service_control import (
    Command,
    Control,
    ControlError,
    LocalControl,
    Overview,
    Plan,
    Reply,
    Result,
)
from autplay.entrypoints import service_agent
from autplay.entrypoints.service_control_http import RESCUE_PANEL
from autplay.runtime.web_security import encode_request_integrity_token
from starlette.testclient import TestClient

from .test_admin_web_http import _form

_ORIGIN = "http://127.0.0.1:18786"
_HEADERS = {"Origin": _ORIGIN}
_LOGIN = RESCUE_PANEL + "/login?lang=ru"
_HOME = RESCUE_PANEL + "?lang=ru"
_CLOSE = RESCUE_PANEL + "/close?lang=ru"
_PREVIEW = _HOME + "&preview=start_postgres"
_CODE = secrets.token_urlsafe(24)
_INSTANCE = uuid4()
_ROUTE = f"/v1/{_INSTANCE}"
_COMMAND = Command(operation=uuid4(), action="cleanup", revision="a" * 64)


@pytest.fixture
def operator() -> Mock:
    control = Mock(spec=Control)
    control.overview.return_value = Overview(
        services={"postgres": "stopped"},
        plans={"start_postgres": Plan(revision="a" * 64)},
    )
    return control


@pytest.fixture
def rescue(operator: Mock, monkeypatch: pytest.MonkeyPatch) -> Iterator[TestClient]:
    monkeypatch.setattr(service_agent, "time", SimpleNamespace(monotonic=lambda: 0))
    app = service_agent.rescue_app(operator, _CODE)
    with TestClient(app, base_url=_ORIGIN, follow_redirects=False) as client:
        yield client


@pytest.fixture
def socket_app(operator: Mock) -> Iterator[TestClient]:
    with TestClient(service_agent.create_socket_app(operator, _INSTANCE)) as client:
        yield client


def _login(client: TestClient) -> None:
    response = client.post(_LOGIN, data={"code": _CODE}, headers=_HEADERS)
    assert response.status_code == 303 and response.headers["location"] == _HOME
    cookie = response.headers["set-cookie"].lower()
    assert "httponly" in cookie and "samesite=strict" in cookie and "path=/admin/rescue" in cookie


def test_listeners_expose_only_their_own_routes(
    rescue: TestClient, socket_app: TestClient, operator: Mock
) -> None:
    for client in (rescue, socket_app):
        for path in ("/docs", "/openapi.json", "/redoc", "/admin/users", "/admin/login"):
            assert client.get(path).status_code == 404
    assert socket_app.get(_LOGIN).status_code == rescue.get(_ROUTE).status_code == 404
    assert rescue.get("/admin/static/users-v1.css").status_code == 404
    assert rescue.get("/admin/static/admin-v2.css").status_code == 200
    assert rescue.get("/admin/?lang=ru").headers["location"] == _HOME
    assert not operator.mock_calls


def test_rescue_exact_host_and_origin_precede_code_validation(
    rescue: TestClient, operator: Mock
) -> None:
    for headers in (
        [("Host", "localhost:18786")],
        [("Host", "127.0.0.1:18786"), ("Host", "127.0.0.1:18786")],
    ):
        blocked = rescue.get(_LOGIN, headers=headers)
        assert blocked.status_code == 403 and blocked.headers["cache-control"] == "no-store"
    for origins in ([], [("Origin", "null")], [("Origin", _ORIGIN)] * 2):
        denied = rescue.post(_LOGIN, data={"code": _CODE}, headers=origins)
        assert denied.status_code == 403 and "set-cookie" not in denied.headers
    assert (
        rescue.post(_LOGIN, data={"code": _CODE, "extra": "x"}, headers=_HEADERS).status_code == 403
    )
    _login(rescue)
    assert not operator.mock_calls


def test_fifth_incorrect_code_closes_the_prompt(rescue: TestClient, operator: Mock) -> None:
    for attempt in range(1, 6):
        bad = rescue.post(_LOGIN, data={"code": "invalid"}, headers=_HEADERS)
        assert bad.status_code == 403 and "set-cookie" not in bad.headers
        assert ('name="code"' in bad.text) == (attempt < 5)
    assert 'name="code"' not in rescue.get(_LOGIN).text
    assert rescue.post(_LOGIN, data={"code": _CODE}, headers=_HEADERS).status_code == 403
    assert not operator.mock_calls


def test_fifth_valid_attempt_is_single_use_and_session_expires_from_launch(
    rescue: TestClient, operator: Mock, monkeypatch: pytest.MonkeyPatch
) -> None:
    for _ in range(4):
        assert rescue.post(_LOGIN, data={"code": "invalid"}, headers=_HEADERS).status_code == 403
    monkeypatch.setattr(service_agent, "time", SimpleNamespace(monotonic=lambda: 590))
    _login(rescue)
    assert rescue.post(_LOGIN, data={"code": _CODE}, headers=_HEADERS).status_code == 403
    form = _form(rescue.get(_PREVIEW).text)
    operator.overview.assert_called_once_with(None)
    monkeypatch.setattr(service_agent, "time", SimpleNamespace(monotonic=lambda: 600))
    assert rescue.get(_LOGIN).status_code == rescue.get(_HOME).status_code == 403
    assert rescue.post(_HOME, data=form, headers=_HEADERS).status_code == 403
    operator.overview.assert_called_once()
    operator.submit.assert_not_called()


def test_no_session_and_saved_cookie_after_logout_cannot_run_a_prior_form(
    rescue: TestClient, operator: Mock
) -> None:
    for route in (_HOME, _PREVIEW):
        redirect = rescue.get(route)
        assert redirect.status_code == 303 and redirect.headers["location"] == _LOGIN
    assert not operator.mock_calls
    _login(rescue)
    cookie = rescue.cookies["sona_rescue"]
    preview = rescue.get(_PREVIEW)
    assert preview.headers["cache-control"] == "no-store"
    assert preview.headers["x-frame-options"] == "DENY"
    form = _form(preview.text)
    close = {"csrf_token": form["csrf_token"]}
    assert rescue.post(_CLOSE, data=close).status_code == 403
    assert rescue.post(_CLOSE, data={"csrf_token": "invalid"}, headers=_HEADERS).status_code == 403
    assert rescue.head(_HOME).status_code == 200
    closed = rescue.post(_CLOSE, data=close, headers=_HEADERS)
    assert closed.status_code == 303 and closed.headers["location"] == _LOGIN
    assert "sona_rescue" not in rescue.cookies
    assert rescue.post(_HOME, data=form, headers=_HEADERS).status_code == 403
    rescue.cookies.set("sona_rescue", cookie, path=RESCUE_PANEL)
    assert rescue.get(_HOME).status_code == 303
    assert rescue.post(_HOME, data=form, headers=_HEADERS).status_code == 403
    assert rescue.post(_LOGIN, data={"code": _CODE}, headers=_HEADERS).status_code == 403
    operator.overview.assert_called_once()
    operator.submit.assert_not_called()


def test_rescue_denies_non_start_actions_and_mismatched_form(
    rescue: TestClient, operator: Mock
) -> None:
    _login(rescue)
    for action in ("restart_worker", "cleanup"):
        assert rescue.get(f"{_HOME}&preview={action}").status_code == 400
    assert not operator.mock_calls
    form = _form(rescue.get(_PREVIEW).text)
    assert form["action"] == "start_postgres"
    assert rescue.post(_HOME, data=form).status_code == 403
    for override in (
        {"csrf_token": encode_request_integrity_token(b"x" * 32)},
        {"action": "restart_worker"},
        {"action": "cleanup"},
        {"action": "start_api"},
        {"operation_id": str(uuid4())},
        {"path": "/tmp/unused"},
    ):
        denied = rescue.post(_HOME, data=form | override, headers=_HEADERS)
        assert denied.status_code == 403 and "data-service-command" not in denied.text
    operator.submit.assert_not_called()


def test_socket_instance_and_closed_command_vocabulary(
    socket_app: TestClient, operator: Mock
) -> None:
    wrong = f"/v1/{uuid4()}"
    assert socket_app.get(wrong).status_code == 404
    payload = _COMMAND.model_dump(mode="json")
    assert socket_app.post(wrong, json=payload).status_code == 404
    denied = Reply(reason="forbidden").model_dump()
    for override in (
        {"path": "/tmp/unused"},
        {"script": "ignored"},
        {"action": "recover_stream", "automatic": True},
        {"action": "enable_postgres"},
        {"action": "recover_postgres"},
        {"action": "start_postgres"},
        {"action": "start_admin"},
        {"action": "unknown"},
        {"revision": "bad"},
    ):
        assert socket_app.post(_ROUTE, json=payload | override).json() == denied
    encoded = _COMMAND.model_dump_json().encode("ascii")
    for content in (b"{", encoded.ljust(513, b" ")):
        assert socket_app.post(_ROUTE, content=content).json() == denied
    assert not operator.mock_calls
    result = Result(
        operation=_COMMAND.operation, action=_COMMAND.action, created=0, state="running"
    )
    operator.submit.return_value = result
    response = socket_app.post(_ROUTE, content=encoded.ljust(512, b" "))
    assert Reply.model_validate_json(response.content) == Reply(result=result)
    operator.submit.assert_called_once_with(_COMMAND)
    view = socket_app.get(_ROUTE, params={"operation": str(_COMMAND.operation)})
    assert Overview.model_validate_json(view.content) == operator.overview.return_value
    operator.overview.assert_called_once_with(_COMMAND.operation)


@pytest.mark.parametrize(
    "failure", [ControlError("busy"), OSError("private"), sqlite3.Error("private")]
)
def test_socket_failures_are_bounded_and_do_not_disclose_exceptions(
    socket_app: TestClient, operator: Mock, failure: Exception
) -> None:
    operator.overview.side_effect = operator.submit.side_effect = failure
    response = socket_app.get(_ROUTE)
    assert response.status_code == 503 and not response.content
    reply = socket_app.post(_ROUTE, json=_COMMAND.model_dump(mode="json"))
    expected = Reply(reason="busy" if isinstance(failure, ControlError) else "unavailable")
    assert Reply.model_validate_json(reply.content) == expected
    operator.submit.assert_called_once_with(_COMMAND)


@pytest.mark.skipif(sys.platform != "linux", reason="Linux Unix socket listener and file locking")
def test_local_control_uses_real_private_socket(
    operator: Mock, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = Result(
        operation=_COMMAND.operation, action=_COMMAND.action, created=0, state="running"
    )
    operator.submit.return_value = result
    captured: list[uvicorn.Server] = []
    real = uvicorn.Server

    def create(config: uvicorn.Config) -> uvicorn.Server:
        server = real(config)
        captured.append(server)
        return server

    monkeypatch.setattr(uvicorn, "Server", create)
    with tempfile.TemporaryDirectory(dir="/tmp") as directory:
        path = Path(directory) / "control.sock"
        app = service_agent.create_socket_app(operator, _INSTANCE)
        thread = threading.Thread(
            target=service_agent._serve, args=(app, path), kwargs={"rescue": False}, daemon=True
        )
        thread.start()
        try:
            until = time.monotonic() + 8
            while (
                thread.is_alive()
                and time.monotonic() < until
                and not (captured and captured[0].started)
            ):
                time.sleep(0.01)
            assert captured and captured[0].started
            assert path.is_socket() and path.stat().st_mode & 0o777 == 0o660
            client = LocalControl(path, _INSTANCE)
            assert client.overview() == operator.overview.return_value
            assert client.submit(_COMMAND) == result
            operator.submit.assert_called_once_with(_COMMAND)
            with pytest.raises(ControlError, match="unavailable"):
                LocalControl(path, uuid4()).overview()
            with pytest.raises(BlockingIOError):
                service_agent._serve(app, path, rescue=False)
            assert client.overview() == operator.overview.return_value
        finally:
            if captured:
                captured[0].should_exit = True
            thread.join(timeout=5)
        assert not thread.is_alive() and not path.exists()
