"""A mobile worker and a new admin reader see the same persisted aggregates."""

from time import time
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.diagnostic_history import PostgresDiagnosticStore
from autplay.application.auth import AuthService
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.api import create_app
from autplay.entrypoints.privacy_deletion import DeletionEvidenceRuntime
from autplay.runtime.diagnostic_history import DiagnosticFilter
from autplay.web.renderer import AdminTemplateRenderer
from pydantic import SecretStr
from runtime.test_admin_web_http import _client
from runtime.test_api import _admin_settings
from sqlalchemy import create_engine
from starlette.testclient import TestClient


def test_mobile_reports_and_server_failures_survive_restart(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    def restore(owner: DeletionEvidenceRuntime) -> None:
        owner._ready = True

    monkeypatch.setattr(DeletionEvidenceRuntime, "restore_guard", restore)
    auth = Mock(spec=AuthService)
    auth.authenticate_access.return_value = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    settings = _admin_settings().model_copy(update={"database_url": SecretStr(database_url)})
    app = create_app(settings, auth_service=auth)
    minute = int(time()) // 60
    batch_id = str(uuid4())
    payload = {
        "batch_id": batch_id,
        "events": [
            dict(minute=minute, version="1.1.10", stage="discovery", reason="tls", count=5),
            dict(minute=minute - 60, version="1.1.9", stage="refresh", reason="offline", count=9),
        ],
    }
    with TestClient(app) as client:
        for _ in range(2):
            receipt = client.post(
                "/api/v1/diagnostics/network",
                json=payload,
                headers={"Authorization": "Bearer fixture"},
            )
            assert receipt.status_code == 204
        denied = client.get(
            "/api/v1/account/devices", headers={"X-AutPlay-Android-Version": "1.1.10"}
        )
        assert denied.status_code == 401
    engine = create_engine(database_url)
    try:
        history = PostgresDiagnosticStore(engine)
        assert history.report(DiagnosticFilter()).total == 15
        assert history.report(DiagnosticFilter(version="1.1.9")).total == 9
        api = history.report(DiagnosticFilter(source="api"))
        assert api.errors == 1 and api.rows[0].version == "1.1.10"
        admin, _ = _client(AdminTemplateRenderer(), diagnostics=history)
        admin.cookies.set("__Host-autplay_admin", "session")
        overview = admin.get("/admin/?fragment=health&lang=ru")
        assert "reason=tls" in overview.text and "reason=offline" not in overview.text
        page = admin.get("/admin/connection-history?source=android&version=1.1.9&lang=ru")
        assert page.status_code == 200 and 'data-reason="offline"' in page.text
        assert 'data-reason="tls"' not in page.text
        assert batch_id not in page.text
    finally:
        engine.dispose()
