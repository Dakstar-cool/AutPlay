"""The HTTP adapter must pass Android's exact signed timestamp to admission."""

from uuid import uuid4

import pytest
from autplay.entrypoints.device_admission_http import AdmissionRequest
from pydantic import ValidationError


def _request(timestamp: str) -> AdmissionRequest:
    return AdmissionRequest.model_validate(
        {
            "request_id": str(uuid4()),
            "expected_server_instance_id": str(uuid4()),
            "expected_identity_epoch": 1,
            "expected_identity_thumbprint_sha256": "a" * 64,
            "client_nonce_b64url": "a" * 43,
            "api_major": 1,
            "device_key_thumbprint_sha256": "b" * 64,
            "device_public_key_jwk": {},
            "proof_b64url": "a" * 86,
            "nickname": "Test",
            "platform": "ANDROID",
            "app_version": "1.1.13",
            "requested_at": timestamp,
        }
    )


@pytest.mark.parametrize("fraction", ["", ".123", ".123456", ".123456789"])
def test_admission_preserves_signed_instant(fraction: str) -> None:
    instant = f"2026-12-31T12:34:56{fraction}Z"
    assert _request(instant).model_dump(mode="json", exclude_none=True)["requested_at"] == instant


@pytest.mark.parametrize("invalid", ["invalid", "2026-12-31T12:34:56", "2026-02-31T12:34:56Z"])
def test_admission_requires_valid_zoned_time(invalid: str) -> None:
    with pytest.raises(ValidationError):
        _request(invalid)
