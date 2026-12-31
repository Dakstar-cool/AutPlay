"""Owner-only previews, signed operations, precise cancellation and safe reports."""

from dataclasses import replace
from datetime import UTC, datetime
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.application.vault_integrity import VaultPlan, VaultProgress
from autplay.application.vault_integrity_jobs import IntegrityJob, VaultIntegrityJobs
from autplay.domain.admin_views import AdminDashboard
from autplay.domain.auth import AccountRole
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.runtime.diagnostic_history import (
    DiagnosticFilter,
    DiagnosticReport,
    DiagnosticSample,
    DiagnosticStore,
)
from autplay.runtime.web_security import RELEASE_SESSION_COOKIE
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy.exc import SQLAlchemyError
from starlette.testclient import TestClient

from .test_admin_web_http import _Commands, _form, _Views, _Web

_PATH = "/admin/vault/integrity"
_ORIGIN = "https://admin.test"
_HEADERS = {"Origin": _ORIGIN}
_SUMMARY = "/admin/maintenance"
_DOWNLOAD = _SUMMARY + "/report.json"
type Panel = tuple[TestClient, _Web, Mock, Mock]


@pytest.fixture
def panel() -> Panel:
    web = _Web()
    views = Mock(spec=_Views)
    views.dashboard.return_value = AdminDashboard("private", True, 1, True)
    jobs = Mock(spec=VaultIntegrityJobs)
    jobs.recent.return_value = ()
    jobs.preview.return_value = VaultPlan(2, 8192, "a" * 64)
    history = Mock(spec=DiagnosticStore)
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=web,
            views=views,
            commands=_Commands(),
            renderer=AdminTemplateRenderer(),
            origin=_ORIGIN,
            source_secret=b"x" * 32,
            integrity_jobs=jobs,
            diagnostic_store=history,
        )
    )
    client = TestClient(app, base_url=_ORIGIN, follow_redirects=False)
    client.cookies.set(RELEASE_SESSION_COOKIE, "session")
    return client, web, jobs, history


def _running() -> IntegrityJob:
    return IntegrityJob(
        uuid4(),
        uuid4(),
        "VERIFY",
        "RUNNING",
        datetime.now(UTC),
        VaultProgress(total=2, checked=1, missing=1),
        False,
        None,
    )


@pytest.mark.parametrize("role", (AccountRole.ADMIN, AccountRole.USER))
def test_requires_owner_for_every_request(panel: Panel, role: AccountRole) -> None:
    client, web, jobs, history = panel
    form = _form(client.get(_PATH + "?preview=VERIFY").text)
    jobs.reset_mock()
    web.actor = replace(web.actor, role=role)
    for path in (_PATH + "?preview=VERIFY", _DOWNLOAD):
        assert client.head(path).status_code == 403
        assert client.get(path).status_code == 403
    assert client.post(_PATH, data=form, headers=_HEADERS).status_code == 403
    assert not jobs.mock_calls and not history.mock_calls
    web.revoked = True
    assert client.get(_PATH).headers["location"] == "/admin/login"


@pytest.mark.parametrize("action", ("VERIFY", "RESTORE", "REINDEX"))
def test_plan_is_bound_to_session_and_operation(panel: Panel, action: str) -> None:
    client, web, jobs, _ = panel
    assert client.head(_PATH + "?preview=" + action).status_code == 200
    jobs.preview.assert_not_called()
    page = client.get(_PATH + "?preview=" + action)
    assert page.status_code == 200 and page.headers["cache-control"] == "no-store"
    form = _form(page.text)
    assert form["action"] == action
    for changes in (
        {"revision": "b" * 64},
        {"proof": "проверка"},
        {"action": "CANCEL"},
        {"operation_id": str(uuid4())},
        {"csrf_token": "invalid"},
        {"path": "forbidden"},
    ):
        assert client.post(_PATH, data=form | changes, headers=_HEADERS).status_code == 403
    assert (
        client.post(_PATH, data=form, headers={"Origin": "https://other.test"}).status_code == 403
    )
    actor = web.actor
    web.actor = replace(actor, token_generation=actor.token_generation + 1)
    assert client.post(_PATH, data=form, headers=_HEADERS).status_code == 403
    jobs.request.assert_not_called()
    web.actor = actor
    response = client.post(_PATH + "?lang=ru", data=form, headers=_HEADERS)
    assert (
        response.status_code == 303
        and "operation=" + form["operation_id"] in response.headers["location"]
    )
    jobs.request.assert_called_once()
    jobs.request.side_effect = SQLAlchemyError("private")
    failed = client.post(_PATH, data=form, headers=_HEADERS)
    assert failed.status_code == 503 and "private" not in failed.text
    assert "operation=" + form["operation_id"] in failed.text


def test_select_exact_job_for_cancellation_and_no_second_command_when_unknown(panel: Panel) -> None:
    client, web, jobs, _ = panel
    job = _running()
    lookup = f"?operation={job.operation_id}"
    url = _PATH + lookup + "&preview=CANCEL"
    for query in (
        "?preview=CANCEL",
        lookup + "&preview=VERIFY",
        "?preview=DELETE",
        "?preview=VERIFY&preview=RESTORE",
    ):
        assert client.get(_PATH + query).status_code == 400
    assert client.get(url).status_code == 409
    missing = client.get(_PATH + lookup)
    assert "data-plan=" not in missing.text and "data-vault-command" not in missing.text
    jobs.recent.return_value = (job,)
    form = _form(client.get(url).text)
    jobs.recent.assert_called_with(web.actor, operation=job.operation_id)
    assert form["revision"] == str(job.job_id)
    assert (
        client.post(_PATH, data=form | {"revision": str(uuid4())}, headers=_HEADERS).status_code
        == 403
    )
    assert client.get(_PATH + "?preview=REINDEX").status_code == 409
    assert client.post(_PATH, data=form, headers=_HEADERS).status_code == 303
    jobs.request.assert_called_once()
    jobs.recent.return_value = (replace(job, state="COMPLETED"),)
    assert client.get(url).status_code == 409
    assert "preview=RESTORE" in client.get(_PATH + lookup).text


@pytest.mark.parametrize("days", (7, 30))
def test_maintenance_download_only_known_aggregates(panel: Panel, days: int) -> None:
    client, _, jobs, history = panel
    for query in ("?days=1", "?days=30&days=7"):
        assert client.get(_DOWNLOAD + query).status_code == 400
    history.report.assert_not_called()
    job = _running()
    jobs.recent.return_value = (job,)
    sample = DiagnosticSample(31, "android", "vault", "timeout", 0, "1.1.12", 8, 5, 6000)
    history.report.return_value = DiagnosticReport(
        (sample, replace(sample, reason="private")),
        ("private",),
        10,
        10,
        2,
        (("2026-12-29", 10, 10),),
    )
    for language in ("ru", "en"):
        page = client.get(f"{_SUMMARY}?lang={language}&days={days}")
        assert "1.1.12" in page.text and f"report.json?days={days}" in page.text
    response = client.get(f"{_DOWNLOAD}?days={days}")
    history.report.assert_called_with(DiagnosticFilter(days=days, reason="errors"))
    assert response.status_code == 200
    for value in ("private", str(job.operation_id), str(job.job_id)):
        assert value not in response.text
    report = response.json()
    assert report["connection_errors"]["daily"] == [{"date": "2026-12-29", "errors": 10}]
    assert report["connection_errors"]["top"] == [
        {
            "source": "android",
            "stage": "vault",
            "reason": "timeout",
            "events": 8,
            "status": 0,
            "version": "1.1.12",
        }
    ]
    assert report["connection_errors"]["truncated"]
    assert report["vault_operations"] == [job.summary()]
    jobs.recent.side_effect = history.report.side_effect = SQLAlchemyError("private")
    partial = client.get(_DOWNLOAD).json()
    assert partial["connection_errors"] is None and partial["vault_operations"] is None


def test_partial_recovery_offers_index_before_next_restore(panel: Panel) -> None:
    client, _, jobs, _ = panel
    job = replace(
        _running(),
        action="RESTORE",
        state="FAILED",
        error="replica_unavailable",
        progress=VaultProgress(total=2, checked=2, restored=1, unavailable=1),
    )
    jobs.recent.return_value = (job,)
    for language, notice in (
        ("ru", "Восстановлена часть файлов"),
        ("en", "Some files were restored"),
    ):
        result = client.get(f"{_PATH}?lang={language}&operation={job.operation_id}")
        assert result.status_code == 200 and notice in result.text
        panel_html = result.text.split("data-vault-result", 1)[1].split("</section>", 1)[0]
        assert "preview=REINDEX" in panel_html and "preview=RESTORE" not in panel_html
    jobs.request.assert_not_called()
