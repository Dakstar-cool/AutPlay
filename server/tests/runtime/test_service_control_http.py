"""Ordinary AdminWeb service controls, using the production router and templates."""

from dataclasses import dataclass, replace
from pathlib import Path
from unittest.mock import Mock, call
from urllib.parse import urlencode
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.service_control import ServiceAuthorizations
from autplay.application.service_control import (
    NORMAL,
    Action,
    Command,
    Control,
    ControlError,
    Overview,
    Plan,
    Result,
)
from autplay.domain.auth import AccountRole
from autplay.entrypoints import service_control_http
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.entrypoints.service_control_http import PANEL
from autplay.runtime.web_security import MAX_FORM_BYTES, RELEASE_SESSION_COOKIE
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy.exc import SQLAlchemyError
from starlette.testclient import TestClient

from .test_admin_web_http import _Commands, _form, _Views, _Web

_ORIGIN = "https://admin.test"
_HEADERS = {"Origin": _ORIGIN}
_PATH = PANEL + "?lang=ru"
_SOCKET = Path("/private/control.sock")
_REVISION = "a" * 64
_NOW = 1_798_632_000


def _status() -> Overview:
    return Overview(
        services={
            "postgres": "healthy",
            "admin": "healthy",
            "api": "healthy",
            "stream": "stopped",
            "worker": "healthy",
        },
        plans={
            "start_api": Plan(revision=_REVISION, reason="changed"),
            "start_worker": Plan(revision=_REVISION, reason="changed"),
            "start_stream": Plan(revision=_REVISION),
            "restart_worker": Plan(revision=_REVISION),
            "cleanup": Plan(revision=_REVISION, count=12, size=3 * 1024**2, oldest=7),
        },
        jobs=0,
        heartbeat="idle",
    )


@dataclass
class _Panel:
    client: TestClient
    web: _Web
    connection: Mock
    control: Mock
    approvals: Mock

    def preview(self, action: str = "restart_worker") -> dict[str, str]:
        page = self.client.get(f"{_PATH}&preview={action}")
        assert page.status_code == 200 and "data-service-command" in page.text
        return _form(page.text)


def _panel(patch: pytest.MonkeyPatch, *, socket: bool = True, authorize: bool = True) -> _Panel:
    web = _Web()
    approvals = Mock(spec=ServiceAuthorizations)
    control = Mock(spec=Control)
    control.overview.return_value = _status()
    connection = Mock(return_value=control)
    patch.setattr(service_control_http, "LocalControl", connection)
    patch.setattr(service_control_http, "time", lambda: _NOW)
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=web,
            views=_Views(),
            commands=_Commands(),
            renderer=AdminTemplateRenderer(),
            origin=_ORIGIN,
            source_secret=b"s" * 32,
            service_authorizations=approvals if authorize else None,
            service_socket=_SOCKET if socket else None,
        )
    )
    client = TestClient(app, base_url=_ORIGIN, follow_redirects=False)
    client.cookies.set(RELEASE_SESSION_COOKIE, "session")
    return _Panel(client, web, connection, control, approvals)


@pytest.fixture
def panel(monkeypatch: pytest.MonkeyPatch) -> _Panel:
    return _panel(monkeypatch)


@pytest.mark.parametrize(
    ("lang", "title", "stopped"),
    [
        ("ru", "Службы и восстановление", "Остановлена"),
        ("en", "Services and recovery", "Stopped"),
    ],
)
def test_owner_overview_preserves_locale_and_distinguishes_head(
    panel: _Panel,
    lang: str,
    title: str,
    stopped: str,
) -> None:
    path = f"{PANEL}?lang={lang}"
    panel.web.rotate = True
    head = panel.client.head(path)
    assert head.status_code == 200 and "set-cookie" not in head.headers
    panel.control.overview.assert_not_called()
    page = panel.client.get(path)
    assert panel.web.head_calls == [True, False]
    assert page.status_code == 200 and page.headers["cache-control"] == "no-store"
    assert "rotated" in page.headers["set-cookie"]
    assert f'lang="{lang}"' in page.text and f"<h1>{title}</h1>" in page.text
    assert stopped in page.text and page.text.count("data-service=") == 6
    assert f'href="{path}&amp;preview=restart_worker"' in page.text
    assert f'href="{path}&amp;preview=start_stream"' in page.text
    assert f'href="{path}&amp;preview=cleanup"' in page.text
    assert "data-service-command" not in page.text and str(_SOCKET) not in page.text
    panel.connection.assert_called_with(_SOCKET, panel.web.actor.server_instance_id)
    panel.control.overview.assert_called_once_with(None)
    panel.control.submit.assert_not_called()
    panel.approvals.approve.assert_not_called()


@pytest.mark.parametrize("role", [AccountRole.ADMIN, AccountRole.USER])
def test_non_owner_and_revoked_session_never_reach_agent(panel: _Panel, role: AccountRole) -> None:
    form = panel.preview()
    panel.connection.reset_mock()
    panel.web.actor = replace(panel.web.actor, role=role)
    assert panel.client.head(_PATH).status_code == 403
    for query in ("", "&preview=cleanup", f"&operation={uuid4()}"):
        page = panel.client.get(_PATH + query)
        assert page.status_code == 403 and "data-service=" not in page.text
    assert panel.client.post(_PATH, data=form, headers=_HEADERS).status_code == 403
    panel.web.revoked = True
    revoked = panel.client.get(_PATH)
    assert revoked.status_code == 303 and revoked.headers["location"] == "/admin/login"
    assert RELEASE_SESSION_COOKIE in revoked.headers["set-cookie"]
    panel.connection.assert_not_called()
    panel.approvals.approve.assert_not_called()
    panel.control.submit.assert_not_called()


@pytest.mark.parametrize("action", NORMAL)
def test_only_signed_approved_command_is_submitted_and_result_lookup_keeps_language(
    panel: _Panel,
    action: Action,
) -> None:
    current = _status()
    current.plans[action] = Plan(revision=_REVISION)
    if action == "start_worker":
        current.services["worker"] = "stopped"
    if action == "start_api":
        current.services["api"] = "stopped"
    panel.control.overview.return_value = current
    path = PANEL + "?lang=en"
    preview = panel.client.get(f"{path}&preview={action}")
    assert f'action="{path}"' in preview.text
    assert f'href="{_PATH}&amp;preview={action}"' in preview.text
    form = _form(preview.text)
    assert set(form) == {"action", "revision", "csrf_token", "proof", "issued", "operation_id"}
    assert form["action"] == action and form["revision"] == _REVISION
    command = Command(operation=UUID(form["operation_id"]), action=action, revision=_REVISION)
    assert f'data-operation-lookup href="{path}&amp;operation={command.operation}"' in preview.text
    order = Mock()
    order.attach_mock(panel.approvals.approve, "approve")
    order.attach_mock(panel.control.submit, "submit")
    panel.approvals.approve.assert_not_called()
    panel.control.submit.assert_not_called()
    result = panel.client.post(path, data=form, headers=_HEADERS)
    assert result.status_code == 303 and result.headers["cache-control"] == "no-store"
    assert result.headers["location"] == f"{path}&operation={command.operation}"
    assert order.mock_calls == [call.approve(panel.web.actor, command), call.submit(command)]
    assert panel.web.mutation_calls == 1


@pytest.mark.parametrize("action", ["start_postgres", "start_admin"])
def test_emergency_actions_never_available_even_if_returned_in_plan(
    panel: _Panel, action: str
) -> None:
    current = _status()
    current.services["postgres"] = current.services["admin"] = "stopped"
    current.plans["start_postgres"] = current.plans["start_admin"] = Plan(revision=_REVISION)
    panel.control.overview.return_value = current
    assert f"preview={action}" not in panel.client.get(_PATH).text
    form = panel.preview("cleanup")
    panel.control.reset_mock()
    assert panel.client.get(f"{_PATH}&preview={action}").status_code == 400
    assert (
        panel.client.post(_PATH, data=form | {"action": action}, headers=_HEADERS).status_code
        == 403
    )
    assert not panel.control.mock_calls and not panel.approvals.mock_calls


def test_query_must_describe_a_single_known_preview_or_operation(panel: _Panel) -> None:
    for suffix in (
        "&operation=bad",
        "&preview=restart_worker&preview=cleanup",
        "&preview=other",
        f"&preview=cleanup&operation={uuid4()}",
        "&path=private",
        "&lang=en",
    ):
        page = panel.client.get(_PATH + suffix)
        assert page.status_code == 400 and "data-service-command" not in page.text
    assert not panel.control.mock_calls


def test_origin_csrf_session_signature_and_exact_body_are_required(panel: _Panel) -> None:
    form = panel.preview()
    for headers in ({}, {"Origin": "https://other.test"}, {"Origin": "null"}):
        assert panel.client.post(_PATH, data=form, headers=headers).status_code == 403
    for changes in (
        {"csrf_token": "invalid"},
        {"csrf_token": "A" * 43},
        {"proof": "неверно"},
        {"revision": "b" * 64},
        {"action": "cleanup"},
        {"issued": str(_NOW - 1)},
        {"operation_id": str(uuid4())},
        {"command": "start"},
        {"path": "private"},
    ):
        assert panel.client.post(_PATH, data=form | changes, headers=_HEADERS).status_code == 403
    headers = _HEADERS | {"Content-Type": "application/x-www-form-urlencoded"}
    for body in (urlencode(form) + "&action=cleanup", "action=cleanup", "x" * (MAX_FORM_BYTES + 1)):
        assert panel.client.post(_PATH, content=body, headers=headers).status_code == 403
    assert panel.client.post(_PATH, json=form, headers=_HEADERS).status_code == 403
    actor = panel.web.actor
    for other in (
        replace(actor, web_session_id=uuid4()),
        replace(actor, token_generation=actor.token_generation + 1),
        replace(actor, user_id=uuid4()),
        replace(actor, server_instance_id=uuid4()),
    ):
        panel.web.actor = other
        assert panel.client.post(_PATH, data=form, headers=_HEADERS).status_code == 403
    panel.approvals.approve.assert_not_called()
    panel.control.submit.assert_not_called()


@pytest.mark.parametrize("elapsed", [-1, 91])
def test_expired_or_future_preview_never_gets_approval(
    panel: _Panel,
    monkeypatch: pytest.MonkeyPatch,
    elapsed: int,
) -> None:
    form = panel.preview()
    monkeypatch.setattr(service_control_http, "time", lambda: _NOW + elapsed)
    page = panel.client.post(_PATH, data=form, headers=_HEADERS)
    assert page.status_code == 409 and "data-service-command" not in page.text
    panel.approvals.approve.assert_not_called()
    panel.control.submit.assert_not_called()


@pytest.mark.parametrize(
    ("failure", "status"), [(ControlError("forbidden"), 403), (SQLAlchemyError("private"), 503)]
)
def test_authorization_errors_do_not_start_or_leak_data(
    panel: _Panel,
    failure: Exception,
    status: int,
) -> None:
    form = panel.preview()
    panel.approvals.approve.side_effect = failure
    page = panel.client.post(_PATH, data=form, headers=_HEADERS)
    assert page.status_code == status and "private" not in page.text
    assert "operation=" not in page.text
    panel.control.submit.assert_not_called()


@pytest.mark.parametrize(("socket", "authorize"), [(False, True), (True, False)])
def test_disabled_control_does_not_attempt_a_connection(
    monkeypatch: pytest.MonkeyPatch,
    socket: bool,
    authorize: bool,
) -> None:
    panel = _panel(monkeypatch, socket=socket, authorize=authorize)
    page = panel.client.get(_PATH)
    assert page.status_code == 200 and "Управление отключено" in page.text
    assert "data-service-command" not in page.text and "data-service=" not in page.text
    panel.connection.assert_not_called()


def test_agent_offline_before_preview_or_after_dispatch_preserves_operation(panel: _Panel) -> None:
    form = panel.preview()
    operation = UUID(form["operation_id"])
    panel.control.submit.side_effect = ControlError("unavailable")
    response = panel.client.post(_PATH, data=form, headers=_HEADERS)
    panel.control.overview.side_effect = OSError("private")
    for page in (response, panel.client.get(f"{_PATH}&operation={operation}")):
        assert page.status_code == 503 and "private" not in page.text
        assert f'href="{_PATH}&amp;operation={operation}"' in page.text
        assert "data-service-command" not in page.text
    assert panel.client.get(_PATH + "&preview=cleanup").status_code == 503
    panel.control.submit.assert_called_once()


def test_stale_worker_plan_never_offers_confirmation(panel: _Panel) -> None:
    current = _status()
    current.plans["restart_worker"] = Plan(revision=_REVISION, reason="stale")
    panel.control.overview.return_value = current.model_copy(update={"heartbeat": "stale"})
    assert "preview=restart_worker" not in panel.client.get(_PATH).text
    page = panel.client.get(_PATH + "&preview=restart_worker")
    assert "Нет свежего сигнала" in page.text and "data-service-command" not in page.text
    panel.control.submit.assert_not_called()


def test_running_result_disables_other_commands_and_direct_preview(panel: _Panel) -> None:
    running = Result(operation=uuid4(), action="start_stream", created=_NOW, state="running")
    panel.control.overview.return_value = _status().model_copy(update={"recent": (running,)})
    page = panel.client.get(_PATH)
    target = f"{_PATH}&amp;operation={running.operation}"
    assert f'data-service-live="{target}"' in page.text and "data-service-plan" not in page.text
    blocked = panel.client.get(_PATH + "&preview=cleanup")
    assert blocked.status_code == 409 and target in blocked.text
    assert "data-service-command" not in blocked.text
    panel.control.submit.assert_not_called()


def test_lookup_uses_exact_id_never_substituting_a_recent_operation(panel: _Panel) -> None:
    failed = Result(
        operation=uuid4(), action="restart_worker", created=_NOW, state="failed", reason="timeout"
    )
    other = failed.model_copy(update={"operation": uuid4(), "state": "done", "reason": None})
    lookup = f"{_PATH}&operation={failed.operation}"
    for selected in (None, other, failed):
        panel.control.overview.return_value = _status().model_copy(
            update={"recent": (other,), "selected": selected}
        )
        page = panel.client.get(lookup)
        panel.control.overview.assert_called_with(failed.operation)
        if selected is not failed:
            assert "data-service-error" in page.text and "data-service-result" not in page.text
        else:
            assert 'data-state="failed"' in page.text and "data-service-live" not in page.text
            assert f'href="{PANEL}?lang=en&amp;operation={failed.operation}"' in page.text
    panel.control.submit.assert_not_called()


def test_cleanup_preview_and_result_distinguish_estimated_and_freed_bytes(panel: _Panel) -> None:
    page = panel.client.get(_PATH + "&preview=cleanup")
    assert "<dd>12</dd>" in page.text and "<dd>7</dd>" in page.text
    assert "3,0 MiB" in page.text and 'class="danger"' in page.text
    form = _form(page.text)
    result = Result(
        operation=UUID(form["operation_id"]),
        action="cleanup",
        created=_NOW,
        state="done",
        removed=10,
        skipped=2,
        freed=1024**2,
    )
    panel.control.submit.return_value = result
    response = panel.client.post(_PATH, data=form, headers=_HEADERS)
    panel.control.overview.return_value = _status().model_copy(update={"selected": result})
    status = panel.client.get(response.headers["location"])
    assert 'data-state="done"' in status.text and "data-service-live" not in status.text
    assert "<dd>10</dd>" in status.text and "<dd>2</dd>" in status.text
    assert "<dd>1,0 MiB</dd>" in status.text
    panel.control.submit.assert_called_once()


def test_control_disabled_until_configured_for_private_admin(tmp_path: Path) -> None:
    from autplay.runtime.settings import SettingsLoadError, load_api_settings

    from .test_settings import AUTH_SECRET, DATABASE_URL, PUBLIC_SOURCE_SECRET

    base = {
        "database_url": DATABASE_URL,
        "auth_signing_secret": AUTH_SECRET,
        "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
    }
    assert load_api_settings(overrides=base, environ={}).admin_service_socket is None
    socket_path = tmp_path / "web" / "control.sock"
    env = {"AUTPLAY_ADMIN_SERVICE_SOCKET": str(socket_path)}
    with pytest.raises(SettingsLoadError):
        load_api_settings(overrides=base, environ=env)
    admin = base | {
        "admin_web_enabled": True,
        "admin_web_origin": "http://127.0.0.1:8787",
        "admin_web_source_hmac_secret": "b" * 32,
        "admin_web_csrf_hmac_secret": "c" * 32,
    }
    assert load_api_settings(overrides=admin, environ=env).admin_service_socket == socket_path
    for bad in ("web/control.sock", str(tmp_path / "web" / ".." / "docker.sock")):
        with pytest.raises(SettingsLoadError):
            load_api_settings(overrides=admin, environ={"AUTPLAY_ADMIN_SERVICE_SOCKET": bad})
