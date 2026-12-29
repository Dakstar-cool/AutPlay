"""Only known operation and outcome labels can reach the administrator."""

import pytest
from autplay.runtime.api_diagnostics import REASONS, STAGES, classify_api_request

_PORTABLE = "/api/v1/portable-accounts/{kind}"


@pytest.mark.parametrize(
    ("kind", "status", "code", "expected"),
    [
        ("login-challenge", 403, "account_authentication_failed", ("login", "login_probe")),
        ("login-challenge", 401, "account_authentication_failed", ("login", "auth")),
        ("register-challenge", 200, None, ("register", "ok")),
        ("register-challenge", 409, "account_identity_conflict", ("register", "identity")),
        ("complete", 403, "account_authentication_failed", ("complete", "auth")),
        ("complete", 403, "account_challenge_expired", ("complete", "expired")),
        ("complete", 403, "account_receipt_expired", ("complete", "expired")),
        ("complete", 403, "device_key_blocked", ("complete", "revoked")),
        ("complete", 409, "account_device_limit_reached", ("complete", "device_limit")),
        ("complete", 409, "account_limit_reached", ("complete", "account_limit")),
        ("complete", 409, "account_music_reset_required", ("complete", "reset_required")),
        ("records", 403, "account_data_limit_reached", ("sync", "data_limit")),
        ("complete", 409, "operation_conflict", ("complete", "conflict")),
        ("complete", 429, "rate_limited", ("complete", "rate_limit")),
        ("complete", 200, None, ("complete", "ok")),
        ("records", 403, "account_request_invalid", ("sync", "invalid")),
    ],
)
def test_portable_outcome(
    kind: str, status: int, code: str | None, expected: tuple[str, str]
) -> None:
    assert classify_api_request(_PORTABLE, status, kind=kind, code=code) == expected


@pytest.mark.parametrize(
    ("route", "stage"),
    [
        ("pairing/discovery", "discovery"),
        ("account/sessions/rotate", "refresh"),
        ("profile/capabilities", "capabilities"),
        ("account/devices", "devices"),
        ("account/sessions", "devices"),
        ("account/device-pairings/{ceremony_id}", "pairing"),
        ("social/admission-requests/{request_id}/exchange", "pairing"),
        ("account/recovery", "recovery"),
        ("portable-accounts/current", "account"),
    ],
)
def test_connection_results(route: str, stage: str) -> None:
    template = "/api/v1/" + route
    assert classify_api_request(template, 200) == (stage, "ok")
    assert classify_api_request(template, 307) is None
    assert classify_api_request(template, 503) == (stage, "unavailable")


@pytest.mark.parametrize(
    ("route", "stage"),
    [
        ("portable-accounts/records", "sync"),
        ("sync/pull", "sync"),
        ("stream/audio-variants/{audio_variant_id}", "stream"),
        ("vault/uploads/{upload_id}", "vault"),
        ("music/internet/search", "search"),
        ("music/discovery/artist-identity", "search"),
        ("music/discovery/artists/{artist_id}/overview", "search"),
        ("artist-onboarding/wheel-profile", "wave"),
        ("recommendations", "wave"),
        ("recommendation-packs", "wave"),
        ("wave/guest", "wave"),
        ("unknown", "other"),
    ],
)
def test_background_traffic_reports_only_failures(route: str, stage: str) -> None:
    template = "/api/v1/" + route
    assert classify_api_request(template, 206) is None
    assert classify_api_request(template, 206, failed=True) == (stage, "server")
    assert classify_api_request(template, 206, disconnected=True, failed=True) == (
        stage,
        "disconnect",
    )
    assert classify_api_request(template, 408) == (stage, "timeout")
    assert classify_api_request(template, 503, code="database_timeout") == (stage, "timeout")
    assert classify_api_request(template, 404) == (stage, "client")
    assert classify_api_request(template, 500) == (stage, "server")


def test_untrusted_labels_never_become_diagnostic_values() -> None:
    for unknown in ("secret-fixture", "complete/secret", ["login-challenge"], None):
        result = classify_api_request(_PORTABLE, 403, kind=unknown, code=unknown)
        assert result == ("other", "forbidden")
        assert result[0] in STAGES and result[1] in REASONS
    assert classify_api_request("/api/v1/account-secret", 401) == ("other", "auth")
    assert classify_api_request("/admin/login", 403) is None


@pytest.mark.parametrize(
    ("route", "status", "code", "expected"),
    [
        ("auth/refresh", 401, "refresh_token_replay", ("refresh", "refresh_replay")),
        ("account/sessions/current/logout", 401, "session_revoked", ("devices", "revoked")),
        ("sync-binding", 403, "sync_binding_identity_changed", ("sync", "identity")),
        ("account/device-pairings", 404, "self_pairing_unavailable", ("pairing", "unavailable")),
        ("online-playback", 504, None, ("stream", "timeout")),
    ],
)
def test_specific_error_causes(
    route: str, status: int, code: str | None, expected: tuple[str, str]
) -> None:
    assert classify_api_request("/api/v1/" + route, status, code=code) == expected
