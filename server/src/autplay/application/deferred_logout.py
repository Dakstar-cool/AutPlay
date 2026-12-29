"""A signed, single-family logout instruction with no reusable login credentials."""

from __future__ import annotations

import base64
import re
from uuid import UUID

from autplay.adapters.portable_account_crypto import verify_account_proof
from autplay.domain.profile_pairing import ProfilePairingError, verify_p1363

_IDS = {"operation_id", "server_instance_id", "account_id", "device_id", "session_id", "family_id"}
_FIELDS = _IDS | {
    "contract_version",
    "schema_version",
    "action",
    "identity_epoch",
    "identity_thumbprint_sha256",
}


def deferred_logout_request(envelope: dict[str, object]) -> dict[str, object]:
    """Reject coercions and unknown fields before looking up any account."""
    request = envelope.get("request")
    proof = envelope.get("proof")
    signature = envelope.get("device_signature_b64url")
    if (
        set(envelope) != {"request", "proof", "device_signature_b64url"}
        or not isinstance(request, dict)
        or set(request) != _FIELDS
        or request["contract_version"] != "v1"
        or type(request["schema_version"]) is not int
        or request["schema_version"] != 1
        or request["action"] != "LOGOUT_DEFERRED"
        or type(request["identity_epoch"]) is not int
        or not 1 <= request["identity_epoch"] <= 2**53 - 1
        or not isinstance(request["identity_thumbprint_sha256"], str)
        or not re.fullmatch(r"[0-9a-f]{64}", request["identity_thumbprint_sha256"])
        or not isinstance(proof, str)
        or not 12 <= len(proof) <= 96
        or not isinstance(signature, str)
        or not re.fullmatch(r"[A-Za-z0-9_-]{86}", signature)
    ):
        raise ValueError("invalid deferred logout")
    for key in _IDS:
        value = request[key]
        if not isinstance(value, str) or str(UUID(value)) != value:
            raise ValueError("invalid deferred logout")
    return request


def verify_deferred_logout(
    envelope: dict[str, object], account_key: bytes, device_key: bytes
) -> None:
    """Both keys must authorize the same RFC 8785 bytes under logout-only domains."""
    try:
        request = deferred_logout_request(envelope)
        digest = verify_account_proof(account_key, "deferred-logout", request, envelope["proof"])
        signature = str(envelope["device_signature_b64url"])
        raw = base64.urlsafe_b64decode(signature + "==")
        if base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii") != signature:
            raise ValueError("invalid device signature")
        verify_p1363(device_key, "AutPlay deferred logout v1\n", digest, signature)
    except ValueError, ProfilePairingError:
        raise ProfilePairingError("session_revoked") from None
