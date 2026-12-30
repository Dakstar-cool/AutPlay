"""Job confirmation and result screens use the authenticated operation receipt."""

import re
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.domain.admin_views import (
    AdminConfirmationTarget,
    AdminJobItem,
    AdminJobOperation,
    AdminPage,
    AdminVaultIssue,
)
from autplay.domain.auth import AccountRole
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy.exc import SQLAlchemyError
from starlette.testclient import TestClient

from .test_admin_vault import _vault
from .test_admin_web_http import _Web

ORIGIN = "https://admin.test"


def _fields(html: str) -> dict[str, str]:
    return dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]+)"', html))


def _client(web: _Web, views: Mock, commands: Mock, *, acquisition: bool = False) -> TestClient:
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=web,
            views=views,
            commands=commands,
            renderer=AdminTemplateRenderer(),
            origin=ORIGIN,
            source_secret=b"j" * 32,
            acquisition_enabled=acquisition,
        )
    )
    client = TestClient(app, base_url=ORIGIN, headers={"origin": ORIGIN}, follow_redirects=False)
    client.cookies.set("__Host-autplay_admin", "session")
    return client


@pytest.mark.parametrize("locale", ["en", "ru"])
def test_job_result_distinguishes_acceptance_from_completion_and_failure(locale: str) -> None:
    web, views, commands = _Web(), Mock(), Mock()
    accepted = datetime.now(UTC)
    checked = accepted + timedelta(seconds=10)
    operation = uuid4()
    job = AdminJobItem(
        uuid4(), "music.metadata.enrich", "RUNNING", accepted, 1, 2, worker_signal="fresh"
    )
    views.page.return_value = AdminPage((job,), None)
    url = f"/admin/jobs/operations/{operation}?lang={locale}"
    with _client(web, views, commands) as client:
        page = client.get("/admin/jobs?lang=en&applied=retry")
        assert "Failed jobs returned to the queue" not in page.text
        commands.job_operation.return_value = None
        result = client.get(url)
        assert result.status_code == 200 and url in result.text
        assert "no-store" in result.headers["cache-control"]
        assert ("No confirmation" if locale == "en" else "Подтверждения операции") in result.text
        commands.job_operation.assert_called_once_with(web.actor, operation)
        cases = (
            ("RUNNING", "Wait for the jobs", "Дождитесь завершения"),
            ("FAILED", "The problem persists", "Проблема сохраняется"),
            ("COMPLETED", "All retried jobs completed", "повторённые задачи выполнены"),
        )
        for state, english, russian in cases:
            commands.job_operation.return_value = AdminJobOperation(
                "retry", accepted, checked, 2, 1, (replace(job, state=state),)
            )
            result = client.get(url)
            assert (english if locale == "en" else russian) in result.text
            assert "pick_" not in result.text and "csrf_token" not in result.text
            assert str(job.job_id)[-8:] in result.text
            if state == "RUNNING":
                assert '<progress value="1" max="2"' in result.text
        commands.job_operation.reset_mock()
        web.actor = replace(web.actor, role=AccountRole.USER)
        assert client.get(url).status_code == 403
        commands.job_operation.assert_not_called()
        web.revoked = True
        assert client.get(url).status_code == 403
        commands.job_operation.assert_not_called()


def test_retry_and_queue_commands_keep_a_lookup_link_when_commit_is_uncertain() -> None:
    web, views, commands = _Web(), Mock(), Mock()
    job = AdminJobItem(
        uuid4(), "music.metadata.enrich", "FAILED", datetime.now(UTC), 0, 1, command="retry"
    )
    views.page.return_value = AdminPage((job,), None)
    views.confirmation.return_value = AdminConfirmationTarget(
        job.job_id, "JOB", job.kind, job_version=3
    )
    commands.job_selection.side_effect = [
        {
            "eligible": 1,
            "dependencies": 0,
            "skipped": 0,
            "targets": [(job.kind, str(job.job_id)[-8:])],
            "digest": "1" * 64,
        },
        SQLAlchemyError("private connection"),
    ]
    commands.cancel_waiting_job.side_effect = SQLAlchemyError("private connection")
    commands.job_operation.side_effect = SQLAlchemyError("private connection")
    with _client(web, views, commands) as client:
        retry = "/admin/jobs/selection?lang=en"
        queue = f"/admin/confirm/job/{job.job_id}?lang=en"
        selection = _fields(client.get("/admin/jobs?lang=en").text)
        selection.update({"mode": "retry", f"pick_{job.job_id}": "1"})
        for path, preview in (
            (retry, client.post(retry, data=selection)),
            (queue, client.get(queue)),
        ):
            assert preview.status_code == 200 and "data-operation-lookup" in preview.text
            fields = _fields(preview.text)
            url = f"/admin/jobs/operations/{fields['operation_id']}?lang=en"
            assert url in preview.text
            assert client.post(path, data=fields | {"proof": "invalid"}).status_code == 403
            for response in (client.post(path, data=fields), client.get(url)):
                assert response.status_code == 503
                assert url in response.text and "private connection" not in response.text
                assert (
                    "No confirmation" in response.text
                    and "no-store" in response.headers["cache-control"]
                )
        assert commands.job_selection.call_count == 2
        commands.cancel_waiting_job.assert_called_once()


@pytest.mark.parametrize("locale", ["en", "ru"])
def test_vault_recommends_only_available_download_and_job_actions(locale: str) -> None:
    web, views, commands = _Web(), Mock(), Mock()
    expired = AdminVaultIssue("upload", "FAILED", "upload_expired", 2, None)
    delayed = replace(expired, error_code="vault.sha_commit_pending")
    views.status.return_value = replace(_vault(), issues=(expired, delayed))
    url = f"/admin/vault?lang={locale}&scope=upload"
    link = f"/admin/acquisition?lang={locale}#acquisition-dashboard-title"
    with _client(web, views, commands) as client:
        assert link not in client.get(url).text
    with _client(web, views, commands, acquisition=True) as client:
        result = client.get(url)
        assert result.text.count(link) == 1
        assert ("Retry failures" if locale == "en" else "Повторить ошибки") in result.text
        assert f"/admin/jobs?lang={locale}&amp;hide=1" in result.text
        assert f"/admin/job-queue?lang={locale}" in result.text
        assert web.mutation_calls == 0
        web.actor = replace(web.actor, role=AccountRole.ADMIN)
        assert link not in client.get(url).text
        web.actor = replace(web.actor, role=AccountRole.OWNER)
        views.status.return_value = replace(
            _vault(), issues=(delayed, replace(expired, error_code="vault.capacity_low"))
        )
        assert link not in client.get(url).text
