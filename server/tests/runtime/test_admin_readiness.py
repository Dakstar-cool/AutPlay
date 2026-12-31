"""Only /health/ready may probe OS containment and publish readiness gauges."""

from unittest.mock import MagicMock, Mock
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.readiness import ReadinessResult
from autplay.entrypoints import api
from autplay.entrypoints.catalog_composition import CatalogRuntime
from autplay.entrypoints.privacy_deletion import DeletionEvidenceRuntime
from autplay.runtime.metrics import RuntimeMetrics
from sqlalchemy import Select
from sqlalchemy.exc import SQLAlchemyError
from starlette.testclient import TestClient

from .test_admin_web_http import _Views, _Web
from .test_api import _admin_settings

REPORT = "/admin/maintenance/report.json"


def test_admin_check_observes_live_dependencies_without_changing_gauges(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(DeletionEvidenceRuntime, "restore_guard", lambda self: None)
    evidence = Mock(return_value=False)
    monkeypatch.setattr(DeletionEvidenceRuntime, "evidence_ready", evidence)
    metrics = RuntimeMetrics()
    probe, tree_factory = Mock(), Mock()
    settings = _admin_settings().model_copy(update={"internet_music_enabled": True})
    catalog = CatalogRuntime(settings, tree_factory=tree_factory)
    tree_factory.assert_called_once_with()  # Startup checks containment.
    tree_factory.reset_mock()
    sessions = MagicMock()
    scalar = sessions.return_value.__enter__.return_value.scalar
    monkeypatch.setattr(catalog, "_sessions", sessions)
    app = api.create_app(
        settings,
        readiness_probe=probe,
        metrics=metrics,
        catalog_runtime=catalog,
        admin_web_service=Mock(wraps=_Web()),
        admin_view_service=_Views(),
    )

    def gauge(component: str) -> float | None:
        return metrics.registry.get_sample_value("autplay_readiness", {"component": component})

    with TestClient(app, base_url="https://admin.test") as client:
        client.cookies.set("__Host-autplay_admin", "session")
        for component, code in (
            ("postgresql", "database_unavailable"),
            ("postgresql_schema", "database_mismatch"),
        ):
            probe.check.return_value = ReadinessResult(False, component)
            assert client.get(REPORT).json()["checks"]["postgresql"]["code"] == code
            assert gauge(component) is None
        probe.check.return_value = ReadinessResult(True, "postgresql")
        assert client.get(REPORT).json()["checks"]["api"]["code"] == "ledger_unavailable"
        assert gauge("privacy_deletion") is None
        sessions.assert_not_called()

        evidence.return_value = True
        scalar.return_value = uuid4()
        assert client.get("/admin/maintenance").status_code == 200
        scalar.assert_called_once()
        assert isinstance(scalar.call_args.args[0], Select)
        assert client.get(REPORT).json()["checks"]["api"]["code"] == "catalog_unavailable"
        tree_factory.assert_not_called()
        assert gauge("music_catalog") is None
        response = client.get("/health/ready")
        assert response.status_code == 503
        assert response.json()["error"]["code"] == "metadata_catalog_exit_unconfirmed"
        tree_factory.assert_called_once_with()
        assert gauge("postgresql") == gauge("privacy_deletion") == 1
        assert gauge("music_catalog") == 0

        scalar.side_effect = SQLAlchemyError()
        assert client.get(REPORT).json()["checks"]["api"]["code"] == "catalog_unavailable"
        scalar.side_effect = None
        scalar.return_value = None
        assert client.get(REPORT).json()["checks"]["api"]["status"] == "ok"
        tree_factory.assert_called_once_with()
        assert gauge("music_catalog") == 0
        assert client.get("/health/ready").status_code == 200
        assert gauge("music_catalog") == 1

        scalar.reset_mock()
        tree_factory.return_value.seal_if_empty.return_value = None
        response = client.get("/health/ready")
        assert response.status_code == 503
        assert response.json()["error"]["code"] == "metadata_catalog_unavailable"
        scalar.assert_not_called()
        assert gauge("music_catalog") == 0
