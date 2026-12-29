"""Offline logout must be usable without keeping credentials for the previous server."""

from __future__ import annotations

import base64
import hashlib
import json
from collections.abc import Iterator
from typing import Any, cast
from uuid import uuid4

import pytest
import rfc8785
from autplay.application.deferred_logout import verify_deferred_logout
from autplay.domain.profile_pairing import ProfilePairingError, public_spki, sign_p1363
from autplay.entrypoints.profile_pairing_http import create_profile_pairing_router
from autplay.runtime.http import RequestRuntimeMiddleware, install_error_handlers
from autplay.runtime.metrics import RuntimeMetrics
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from .test_profile_pairing_api import _example, _validate

PATH = "/api/v1/account/sessions/deferred-logout"


def signed_logout(
    request: dict[str, Any], account: ec.EllipticCurvePrivateKey, device: ec.EllipticCurvePrivateKey
) -> dict[str, Any]:
    """The two independent signatures cover only the same canonical inner request."""
    payload = rfc8785.dumps(request)
    proof = account.sign(
        b"autplay:portable-account:deferred-logout:v1\n" + payload, ec.ECDSA(hashes.SHA256())
    )
    return {
        "request": request,
        "proof": base64.b64encode(proof).decode("ascii"),
        "device_signature_b64url": sign_p1363(
            device, "AutPlay deferred logout v1\n", hashlib.sha256(payload).digest()
        ),
    }


class _Service:
    def __init__(self) -> None:
        self.account = ec.generate_private_key(ec.SECP256R1())
        self.device = ec.generate_private_key(ec.SECP256R1())
        self.command = signed_logout(
            {
                "contract_version": "v1",
                "schema_version": 1,
                "action": "LOGOUT_DEFERRED",
                "operation_id": str(uuid4()),
                "server_instance_id": str(uuid4()),
                "identity_epoch": 1,
                "identity_thumbprint_sha256": "a" * 64,
                "account_id": str(uuid4()),
                "device_id": str(uuid4()),
                "session_id": str(uuid4()),
                "family_id": str(uuid4()),
            },
            self.account,
            self.device,
        )
        self.calls = 0
        self.rate_limited = False

    def deferred_logout(
        self, envelope: dict[str, Any], *, source: str | None = None
    ) -> dict[str, object]:
        self.calls += 1
        assert source
        if self.rate_limited:
            raise ProfilePairingError("rate_limited", retryable=True)
        verify_deferred_logout(envelope, public_spki(self.account), public_spki(self.device))
        assert envelope == self.command
        return {
            **_example("lifecycle-result.schema.json"),
            "operation_id": envelope["request"]["operation_id"],
        }


@pytest.fixture
def endpoint() -> Iterator[tuple[TestClient, _Service]]:
    def authenticate(_: Request) -> None:
        pytest.fail("A deferred logout cannot depend on a live bearer token")

    app = FastAPI()
    app.add_middleware(RequestRuntimeMiddleware, metrics=RuntimeMetrics())
    install_error_handlers(app)
    service = _Service()
    app.include_router(
        create_profile_pairing_router(cast(Any, service), authenticated=authenticate),
        prefix="/api/v1",
    )
    with TestClient(app) as client:
        yield client, service


def test_deferred_logout_without_bearer_returns_only_the_matching_receipt(
    endpoint: tuple[TestClient, _Service],
) -> None:
    client, service = endpoint
    response = client.post(PATH, json=service.command)
    assert response.status_code == 200 and service.calls == 1
    assert response.json()["operation_id"] == service.command["request"]["operation_id"]
    _validate("lifecycle-result.schema.json", response.json())
    assert response.headers["cache-control"] == "no-store"
    assert response.headers["pragma"] == "no-cache"


def test_deferred_logout_preserves_rate_limit_for_background_retry(
    endpoint: tuple[TestClient, _Service],
) -> None:
    client, service = endpoint
    service.rate_limited = True
    response = client.post(PATH, json=service.command)
    assert response.status_code == 429
    assert response.json()["error"]["code"] == "rate_limited"
    assert response.json()["error"]["retryable"] is True


@pytest.mark.parametrize("change", ["account_key", "device_key", "session_id", "family_id"])
def test_deferred_logout_requires_both_signatures_for_the_exact_session(
    endpoint: tuple[TestClient, _Service], change: str
) -> None:
    client, service = endpoint
    request = service.command["request"]
    if change == "account_key":
        command = signed_logout(request, ec.generate_private_key(ec.SECP256R1()), service.device)
    elif change == "device_key":
        command = signed_logout(request, service.account, ec.generate_private_key(ec.SECP256R1()))
    else:
        command = {**service.command, "request": {**request, change: str(uuid4())}}
    response = client.post(PATH, json=command)
    assert response.status_code == 401
    assert response.json()["error"]["code"] == "session_revoked"
    assert response.headers["cache-control"] == "no-store"
    assert command["proof"] not in response.text
    assert command["device_signature_b64url"] not in response.text


def test_deferred_logout_rejects_ambiguous_or_unbounded_commands_before_dispatch(
    endpoint: tuple[TestClient, _Service],
) -> None:
    client, service = endpoint
    command = service.command
    request = command["request"]
    for invalid in (
        {**command, "refresh_token": "must-never-be-stored"},
        {**command, "request": {**request, "action": "LOGOUT_ALL"}},
        {**command, "request": {**request, "identity_epoch": True}},
        {**command, "request": {**request, "schema_version": "1"}},
        {**command, "request": {**request, "family_id": "invalid"}},
        {**command, "request": {**request, "target_device_id": str(uuid4())}},
        {key: value for key, value in command.items() if key != "device_signature_b64url"},
    ):
        response = client.post(PATH, json=invalid)
        assert response.status_code == 400
        assert response.headers["cache-control"] == "no-store"
        assert command["proof"] not in response.text
    headers = {"Content-Type": "application/json"}
    raw = json.dumps(command)
    duplicate = raw.replace('"request": {', '"request": {"action":"LOGOUT_ALL",')
    assert client.post(PATH, content=duplicate, headers=headers).status_code == 400
    assert client.post(PATH, content=raw.ljust(2049), headers=headers).status_code == 413
    chunks = iter((raw.encode("ascii").ljust(2048), b" "))
    assert client.post(PATH, content=chunks, headers=headers).status_code == 413
    assert client.post(PATH, content=raw, headers={"Content-Type": "text/plain"}).status_code == 400
    bearer = {"Authorization": "Bearer synthetic"}
    assert client.post(PATH, json=command, headers=bearer).status_code == 400
    assert service.calls == 0
