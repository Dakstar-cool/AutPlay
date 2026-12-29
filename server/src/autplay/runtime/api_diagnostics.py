"""Bounded categories for the administration dashboard. Never retain request data."""

from __future__ import annotations

from typing import NamedTuple


class ApiDiagnostic(NamedTuple):
    stage: str
    reason: str
    status: int
    requests: int
    last_second: int
    max_ms: int


_CONNECTION = frozenset(
    {
        "discovery",
        "login",
        "register",
        "complete",
        "refresh",
        "capabilities",
        "devices",
        "pairing",
        "recovery",
        "account",
    }
)
STAGES: frozenset[str] = _CONNECTION | {"sync", "stream", "vault", "search", "wave", "other"}
REASONS: frozenset[str] = frozenset(
    {
        "ok",
        "login_probe",
        "auth",
        "expired",
        "revoked",
        "identity",
        "device_limit",
        "account_limit",
        "data_limit",
        "refresh_replay",
        "reset_required",
        "conflict",
        "rate_limit",
        "invalid",
        "forbidden",
        "unavailable",
        "timeout",
        "disconnect",
        "server",
        "client",
        "other",
    }
)

_PORTABLE = {
    "login-challenge": "login",
    "register-challenge": "register",
    "claim-challenge": "register",
    "complete": "complete",
    "rotation-challenge": "recovery",
    "reauth-challenge": "account",
    "current": "account",
    "records": "sync",
}
_ROUTES = {
    "pairing/discovery": "discovery",
    "profile/capabilities": "capabilities",
    "profile/developer-mode": "account",
    "auth/refresh": "refresh",
    "devices/bind": "sync",
    "account/sessions/rotate": "refresh",
    "account/sessions": "devices",
    "public-access/account-invitations/redeem": "register",
    "device-compatibility/v2/discovery": "discovery",
    "device-compatibility/v2/capabilities": "capabilities",
    "device-compatibility/v2/sessions/rotate": "refresh",
    "device-compatibility/v2/portable/login-challenge": "login",
    "device-compatibility/v2/portable/register-challenge": "register",
    "device-compatibility/v2/portable/login": "complete",
    "device-compatibility/v2/portable/register": "complete",
}
_FAMILIES = {
    "account/devices": "devices",
    "account/sessions": "devices",
    "account/device-pairings": "pairing",
    "account/recovery": "recovery",
    "account/resource-admissions": "stream",
    "account": "account",
    "auth": "account",
    "public-access": "account",
    "pairing": "pairing",
    "social/admission-requests": "pairing",
    "social/trusted-keys": "pairing",
    "device-compatibility/v2/recovery": "recovery",
    "device-compatibility/v2/deletion": "account",
    "device-compatibility/v2": "pairing",
    "recovery": "recovery",
    "sync": "sync",
    "sync-binding": "sync",
    "stream": "stream",
    "media-source": "stream",
    "online-playback": "stream",
    "vault": "vault",
    "music/discovery/search": "search",
    "music/discovery/artist-identity": "search",
    "music/discovery/artists": "search",
    "artist-onboarding/wheel-profile": "wave",
    "music/internet/search": "search",
    "library/search": "search",
    "wave": "wave",
    "wave-answers": "wave",
    "recommendations": "wave",
    "recommendation-packs": "wave",
}
_ERRORS = {
    "account_authentication_failed": "auth",
    "account_reauthentication_required": "auth",
    "invalid_refresh_token": "auth",
    "refresh_token_replay": "refresh_replay",
    "authentication_required": "auth",
    "auth_attention_required": "auth",
    "account_challenge_expired": "expired",
    "account_receipt_expired": "expired",
    "device_key_blocked": "revoked",
    "device_revoked": "revoked",
    "session_revoked": "revoked",
    "account_identity_conflict": "identity",
    "account_record_identity_conflict": "identity",
    "sync_binding_identity_changed": "identity",
    "identity_changed": "identity",
    "account_device_limit_reached": "device_limit",
    "account_limit_reached": "account_limit",
    "account_data_limit_reached": "data_limit",
    "account_music_reset_required": "reset_required",
    "self_pairing_revision_conflict": "conflict",
    "recovery_generation_conflict": "conflict",
    "sync_binding_platform_conflict": "conflict",
    "operation_conflict": "conflict",
    "public_id_unavailable": "conflict",
    "enrollment_rate_limited": "rate_limit",
    "self_pairing_rate_limited": "rate_limit",
    "account_recovery_rate_limited": "rate_limit",
    "rate_limited": "rate_limit",
    "account_request_invalid": "invalid",
    "account_document_invalid": "invalid",
    "self_pairing_request_invalid": "invalid",
    "recovery_request_invalid": "invalid",
    "recovery_code_invalid": "invalid",
    "request_validation_failed": "invalid",
    "capability_missing": "unavailable",
    "enrollment_invitation_unavailable": "unavailable",
    "self_pairing_unavailable": "unavailable",
    "sync_binding_unavailable": "unavailable",
    "server_unavailable": "unavailable",
    "database_timeout": "timeout",
}
_STATUS = {
    400: "invalid",
    401: "auth",
    403: "forbidden",
    408: "timeout",
    409: "conflict",
    413: "invalid",
    422: "invalid",
    429: "rate_limit",
    502: "unavailable",
    503: "unavailable",
    504: "timeout",
}


def _stage(route: str, kind: object) -> str:
    if route == "portable-accounts/{kind}":
        return _PORTABLE.get(kind, "other") if isinstance(kind, str) else "other"
    if route.startswith("portable-accounts/"):
        return _PORTABLE.get(route.removeprefix("portable-accounts/"), "other")
    if route in _ROUTES:
        return _ROUTES[route]
    while route:
        if route in _FAMILIES:
            return _FAMILIES[route]
        route = route.rpartition("/")[0]
    return "other"


def classify_api_request(
    route: str,
    status: int,
    *,
    kind: object = None,
    code: object = None,
    disconnected: bool = False,
    failed: bool = False,
) -> tuple[str, str] | None:
    """Classify a route template, including interruptions after response headers."""
    if not route.startswith("/api/v1/"):
        return None
    stage = _stage(route.removeprefix("/api/v1/"), kind)
    if disconnected:
        return stage, "disconnect"
    if failed:
        return stage, "server"
    if 200 <= status < 300 and stage in _CONNECTION:
        return stage, "ok"
    if not 400 <= status < 600:
        return None
    if isinstance(code, str):
        # A first login probe can lead to normal registration of a local account.
        if stage == "login" and status == 403 and code == "account_authentication_failed":
            return stage, "login_probe"
        if code in _ERRORS:
            return stage, _ERRORS[code]
    return stage, _STATUS.get(status, "client" if status < 500 else "server")
