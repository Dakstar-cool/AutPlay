"""A temporary authority-store failure must not trigger device reauthentication."""

from __future__ import annotations

from datetime import timedelta
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.auth_runtime import SqlAlchemyAuthUnitOfWorkFactory
from autplay.application.auth import AuthService
from autplay.domain.auth import (
    AccessAuthenticationUnavailableError,
    AccountReauthenticationRequiredError,
    AccountRole,
    InvalidAccessTokenError,
    Principal,
)
from autplay.entrypoints.auth_http import bearer_authentication, create_auth_router
from autplay.entrypoints.catalog_view_http import (
    CatalogViewDatabaseRuntime,
    CatalogViewIngressMiddleware,
    create_catalog_view_router,
)
from autplay.entrypoints.device_deletion_v2_http import create_device_deletion_v2_router
from autplay.runtime.http import RequestRuntimeMiddleware, install_error_handlers
from autplay.runtime.metrics import RuntimeMetrics
from fastapi import Depends, FastAPI
from psycopg.errors import IdleInTransactionSessionTimeout, LockNotAvailable, QueryCanceled
from sqlalchemy.exc import InternalError, OperationalError
from sqlalchemy.exc import TimeoutError as PoolTimeout
from sqlalchemy.orm import Session
from starlette.testclient import TestClient


@pytest.mark.parametrize(
    "failure",
    [
        OperationalError("private query", None, LockNotAvailable("private lock")),
        OperationalError("private query", None, QueryCanceled("private timeout")),
        InternalError("private query", None, IdleInTransactionSessionTimeout("private timeout")),
        PoolTimeout("private pool"),
    ],
)
def test_temporary_bearer_store_failure_is_retryable_and_observable(failure: Exception) -> None:
    session = Mock(spec=Session)
    session.execute.side_effect = failure
    auth = AuthService(
        unit_of_work_factory=SqlAlchemyAuthUnitOfWorkFactory(lambda: session),
        clock=Mock(),
        ids=Mock(),
        access_tokens=Mock(),
        refresh_tokens=Mock(),
        access_token_ttl=timedelta(minutes=5),
        refresh_token_ttl=timedelta(days=1),
    )
    metrics = RuntimeMetrics()
    app = FastAPI()
    app.add_middleware(RequestRuntimeMiddleware, metrics=metrics)
    install_error_handlers(app)

    @app.post("/api/v1/devices/bind", dependencies=[Depends(bearer_authentication(auth))])
    def bind() -> None:
        pytest.fail("the protected operation must not run")

    with TestClient(app) as client:
        response = client.post("/api/v1/devices/bind", headers={"Authorization": "Bearer private"})
    assert response.status_code == 503
    assert response.headers["retry-after"] == "5"
    assert response.headers["cache-control"] == "no-store"
    assert "www-authenticate" not in response.headers
    assert b"private" not in response.content
    error = response.json()["error"]
    assert error["code"] == "server_unavailable" and error["retryable"] is True
    assert error["request_id"] == response.headers["x-request-id"]
    session.rollback.assert_called_once()
    session.close.assert_called_once()
    (item,) = (d for point in metrics.api_history() for d in point.diagnostics)
    assert (item.stage, item.reason, item.status) == ("sync", "unavailable", 503)


def test_bearer_rejection_and_account_reauthentication_keep_their_contracts() -> None:
    auth = Mock(spec=AuthService)
    app = FastAPI()
    app.add_middleware(RequestRuntimeMiddleware, metrics=RuntimeMetrics())
    install_error_handlers(app)
    app.include_router(create_auth_router(auth), prefix="/api/v1")
    with TestClient(app) as client:
        auth.authenticate_access.side_effect = InvalidAccessTokenError
        denied = client.post("/api/v1/auth/logout", headers={"Authorization": "Bearer expired"})
        assert denied.status_code == 401 and denied.headers["www-authenticate"] == "Bearer"
        assert denied.json()["error"]["code"] == "authentication_required"
        auth.authenticate_access.side_effect = None
        auth.authenticate_access.return_value = Principal(
            uuid4(), uuid4(), uuid4(), AccountRole.USER
        )
        auth.decode_access.return_value.token_id = uuid4()
        auth.logout.side_effect = AccountReauthenticationRequiredError
        forbidden = client.post("/api/v1/auth/logout", headers={"Authorization": "Bearer valid"})
        assert forbidden.status_code == 403
        assert forbidden.json()["error"]["code"] == "account_reauthentication_required"


def test_catalog_store_timeout_preserves_route_unavailable_contract() -> None:
    auth = Mock()
    database = Mock(spec=CatalogViewDatabaseRuntime)
    database.run.side_effect = AccessAuthenticationUnavailableError
    app = FastAPI()
    app.add_middleware(CatalogViewIngressMiddleware)
    app.include_router(
        create_catalog_view_router(auth, database, configure_sessions=Mock()), prefix="/api/v1"
    )
    with TestClient(app) as client:
        response = client.get(
            f"/api/v1/catalog-view/recordings/{uuid4()}/detail",
            headers={"Authorization": "Bearer synthetic"},
        )
    database.run.assert_awaited_once()
    assert response.status_code == 503
    assert response.json()["error"]["code"] == "catalog_view_unavailable"
    assert "www-authenticate" not in response.headers


def test_temporary_authentication_failure_never_reaches_deletion(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    service = Mock()
    authenticate = Mock(side_effect=AccessAuthenticationUnavailableError)
    monkeypatch.setattr(
        "autplay.entrypoints.device_deletion_v2_http.parse_deletion_request", Mock()
    )
    app = FastAPI()
    install_error_handlers(app)
    app.include_router(
        create_device_deletion_v2_router(service, authenticate=authenticate), prefix="/api/v1"
    )
    with TestClient(app) as client:
        response = client.post(
            "/api/v1/device-compatibility/v2/deletion/requests",
            headers={"Authorization": "Bearer synthetic", "X-AutPlay-Recovery-Code": "synthetic"},
            json={},
        )
    authenticate.assert_called_once()
    service.request.assert_not_called()
    assert response.status_code == 503
    assert response.json()["error"]["code"] == "device_contract_unavailable"
    assert "www-authenticate" not in response.headers
