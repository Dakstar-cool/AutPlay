"""Verify the role boundary and explicit fields of both maintenance responses."""

from dataclasses import replace
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.readiness import ReadinessResult
from autplay.domain.admin_views import (
    AdminDashboard,
    AdminDiskUsage,
    AdminJobQueue,
    AdminVaultIssue,
    AdminVaultStatus,
    AdminVaultUploadCase,
    AdminWaitingJob,
    AdminWorkerHealth,
)
from autplay.domain.auth import AccountRole
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.runtime.web_security import ADMIN_SECURITY_HEADERS, RELEASE_SESSION_COOKIE
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy.exc import SQLAlchemyError
from starlette.testclient import TestClient

from .test_admin_web_http import _Commands, _Views, _Web

_PAGE = "/admin/maintenance"
_DOWNLOAD = _PAGE + "/report.json"
_SECRET = "never-include-this"


@pytest.fixture
def owner() -> tuple[TestClient, _Web, Mock, Mock]:
    web = _Web()
    views = Mock(spec=_Views)
    views.dashboard.return_value = AdminDashboard(_SECRET, True, 3, True)
    probe = Mock(return_value=ReadinessResult(True, "postgresql"))
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=web,
            views=views,
            commands=_Commands(),
            renderer=AdminTemplateRenderer(),
            origin="https://admin.test",
            source_secret=b"s" * 32,
            readiness_check=probe,
            vault_low_disk_bytes=10,
        )
    )
    client = TestClient(app, base_url="https://admin.test", follow_redirects=False)
    client.cookies.set(RELEASE_SESSION_COOKIE, "session")
    return client, web, views, probe


@pytest.mark.parametrize("path", [_PAGE, _DOWNLOAD])
@pytest.mark.parametrize("method", ["GET", "HEAD"])
def test_authority_precedes_checks(
    owner: tuple[TestClient, _Web, Mock, Mock], path: str, method: str
) -> None:
    client, web, views, probe = owner
    assert _PAGE in client.get("/admin/server").text
    for role in (AccountRole.ADMIN, AccountRole.USER):
        web.actor = replace(web.actor, role=role)
        if role is AccountRole.ADMIN:
            assert _PAGE not in client.get("/admin/server").text
        denied = client.request(method, path)
        assert denied.status_code == 403
        assert "content-disposition" not in denied.headers
        assert denied.headers["cache-control"] == "no-store"
    web.actor = replace(web.actor, role=AccountRole.OWNER)
    web.revoked = True
    assert client.request(method, path).status_code == 303
    web.revoked = False
    client.cookies.clear()
    assert client.request(method, path).headers["location"] == "/admin/login"
    probe.assert_not_called()
    views.dashboard.assert_not_called()


@pytest.mark.parametrize("path", [_PAGE, _DOWNLOAD])
def test_rotation_and_headers(owner: tuple[TestClient, _Web, Mock, Mock], path: str) -> None:
    client, web, views, probe = owner
    web.rotate = True
    head = client.head(path)
    assert head.status_code == 200 and not head.content
    assert "set-cookie" not in head.headers
    probe.assert_not_called()
    views.dashboard.assert_not_called()
    response = client.get(path)
    assert response.status_code == 200
    assert web.head_calls == [True, False]
    assert web.mutation_calls == 0
    assert "rotated" in response.headers["set-cookie"]
    for name, value in ADMIN_SECURITY_HEADERS.items():
        assert head.headers[name] == response.headers[name] == value
    probe.assert_called_once_with()
    views.dashboard.assert_called_once_with(web.actor)
    assert client.post(path).status_code == 405


@pytest.mark.parametrize(
    ("failure", "api", "database"),
    [
        ("postgresql_schema", "api_unavailable", "database_mismatch"),
        ("postgresql", "api_unavailable", "database_unavailable"),
        ("privacy_deletion", "ledger_unavailable", "database_ready"),
        ("music_catalog", "catalog_unavailable", "database_ready"),
        (_SECRET, "api_unavailable", "database_unknown"),
    ],
)
def test_probe_failures(
    owner: tuple[TestClient, _Web, Mock, Mock], failure: str, api: str, database: str
) -> None:
    client, _, views, probe = owner
    probe.return_value = ReadinessResult(False, failure, _SECRET)
    response = client.get(_DOWNLOAD)
    checks = response.json()["checks"]
    assert checks["api"]["code"] == api
    assert checks["postgresql"]["code"] == database
    assert _SECRET not in response.text
    for lang in ("ru", "en"):
        page = client.get(_PAGE, params={"lang": lang})
        assert page.status_code == 200 and _SECRET not in page.text
        assert 'data-check="api" data-tone="bad"' in page.text
    if failure.startswith("postgresql"):
        views.dashboard.assert_not_called()


def test_missing_data_is_not_success(owner: tuple[TestClient, _Web, Mock, Mock]) -> None:
    client, _, views, probe = owner
    probe.side_effect = OSError(_SECRET)
    views.dashboard.side_effect = SQLAlchemyError(_SECRET)
    response = client.get(_DOWNLOAD)
    assert _SECRET not in response.text
    assert all(check["status"] == "unknown" for check in response.json()["checks"].values())
    page = client.get(_PAGE + "?lang=ru")
    assert "Часть данных недоступна" in page.text and _SECRET not in page.text


def test_download_excludes_private_data_and_keeps_scope_and_freshness(
    owner: tuple[TestClient, _Web, Mock, Mock],
) -> None:
    client, web, views, _ = owner
    now = datetime.now(UTC)
    job = AdminWaitingJob(uuid4(), _SECRET, "QUEUED", now, now, 0, False, False, _SECRET)
    upload = AdminVaultUploadCase(uuid4(), _SECRET, _SECRET, now)
    issue = AdminVaultIssue(_SECRET, _SECRET, _SECRET, 1, now, (upload,))
    disk = AdminDiskUsage(100, 91, 9, now)
    vault = AdminVaultStatus(
        4, 500, 0, 3, 1, 0, 0, now, False, missing_replicas=1, issues=(issue,), disk=disk
    )
    worker = AdminWorkerHealth(now - timedelta(minutes=5), False, True, None, None, None, 2, 1)
    views.dashboard.return_value = AdminDashboard(
        _SECRET,
        True,
        6,
        True,
        _SECRET,
        worker=worker,
        vault=vault,
        queue=AdminJobQueue(2, 1, 0, (job,)),
    )
    response = client.get(_DOWNLOAD)
    assert response.headers["content-disposition"] == 'attachment; filename="sona-diagnostics.json"'
    assert response.headers["content-type"] == "application/json"
    for private in (
        _SECRET,
        str(web.actor.user_id),
        str(web.actor.web_session_id),
        str(job.job_id),
        str(upload.upload_id),
    ):
        assert private not in response.text
    report = response.json()
    assert set(report) == {"schema_version", "checked_at", "scope", "checks"}
    assert datetime.fromisoformat(report["checked_at"]).utcoffset() == timedelta(0)
    assert report["scope"] == {"job_queue": "server", "replicas": "server", "uploads": "owner"}
    checks = report["checks"]
    assert set(checks) == {"api", "postgresql", "worker", "job_queue", "vault", "disk"}
    assert all(
        set(check) == {"status", "code", "counts", "observed_at"} for check in checks.values()
    )
    assert checks["worker"]["code"] == "worker_stale"
    assert checks["worker"]["observed_at"] == worker.observed_at.isoformat()
    assert checks["job_queue"]["status"] == "ok"
    assert checks["job_queue"]["counts"] == {"queued": 2, "retry_wait": 1, "resource_wait": 0}
    assert checks["vault"]["counts"]["missing_replicas"] == 1
    assert checks["disk"]["code"] == "disk_low"
    assert checks["disk"]["counts"] == {"free_bytes": 9, "reserve_bytes": 10}
    page = client.get(_PAGE + "?lang=ru")
    assert _SECRET not in page.text
    assert page.text.index('data-check="disk"') < page.text.index('data-check="api"')
    assert "/admin/recovery" not in page.text
    views.dashboard.return_value = replace(
        views.dashboard.return_value,
        worker=replace(worker, fresh=True, observed_at=now),
        vault=replace(
            vault,
            unhealthy_replicas=0,
            missing_replicas=0,
            issues=(),
            disk=AdminDiskUsage(100, 90, 10, now),
        ),
    )
    assert "All checks passed" in client.get(_PAGE + "?lang=en").text
