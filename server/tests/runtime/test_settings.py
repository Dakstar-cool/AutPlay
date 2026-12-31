"""Typed runtime configuration precedence and safety tests."""

from __future__ import annotations

from pathlib import Path

import pytest
from autplay.runtime.settings import (
    ApiSettings,
    RuntimeProfile,
    SettingsLoadError,
    WorkerSettings,
    audit_acoustid_keys,
    load_api_settings,
    load_worker_settings,
)
from pydantic import SecretStr

DATABASE_URL = "postgresql+psycopg://runtime_user:database-password@127.0.0.1:5432/autplay"
AUTH_SECRET = "api-signing-secret-with-at-least-thirty-two-bytes"
PUBLIC_SOURCE_SECRET = "public-access-source-hmac-secret-at-least-thirty-two-bytes"


def test_artist_lookup_can_be_disabled_independently(tmp_path: Path) -> None:
    overrides = {
        "database_url": DATABASE_URL,
        "auth_signing_secret": AUTH_SECRET,
        "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
    }
    default = load_api_settings(overrides=overrides, environ={})
    assert not default.artist_subscriptions_enabled
    assert load_api_settings(
        overrides=overrides, environ={"AUTPLAY_ARTIST_SUBSCRIPTIONS_ENABLED": "1"}
    ).artist_subscriptions_enabled
    assert not default.internet_music_enabled and default.yandex_artist_lookup
    config = tmp_path / "api.toml"
    config.write_text("[api]\ninternet_music_enabled = true\nyandex_artist_lookup = false\n")
    disabled = load_api_settings(config_file=config, overrides=overrides, environ={})
    assert disabled.internet_music_enabled and not disabled.yandex_artist_lookup
    assert load_api_settings(
        config_file=config, overrides=overrides, environ={"AUTPLAY_YANDEX_ARTIST_LOOKUP": "1"}
    ).yandex_artist_lookup


def test_legacy_wave_push_configuration_ignores_retired_token_files(tmp_path: Path) -> None:
    config = tmp_path / "old-api.toml"
    config.write_text(
        '[api]\nwave_push_origin = "https://push.example.test"\n'
        'wave_push_publish_origin = "https://publish.example.test"\n'
        'wave_push_publish_token_file = "retired-token"\n',
        encoding="utf-8",
    )
    settings = load_api_settings(
        config_file=config,
        overrides={
            "database_url": DATABASE_URL,
            "auth_signing_secret": AUTH_SECRET,
            "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
        },
        environ={
            "AUTPLAY_WAVE_PUSH_ORIGIN": "https://older.example.test",
            "AUTPLAY_WAVE_PUSH_PUBLISH_TOKEN_FILE": str(tmp_path / "removed"),
        },
    )
    assert not any(key.startswith("wave_push_") for key in settings.model_dump())


def test_native_capture_is_opt_in_and_requires_consent_authority(tmp_path: Path) -> None:
    overrides = {
        "database_url": DATABASE_URL,
        "auth_signing_secret": AUTH_SECRET,
        "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
    }
    default = load_api_settings(overrides=overrides, environ={})
    assert not default.native_recommendation_capture_enabled
    assert default.native_history_start_utc is None
    boundary = "2026-11-01T00:00:00Z"
    key = "AUTPLAY_NATIVE_HISTORY_START_UTC"
    rollback = load_api_settings(overrides=overrides, environ={key: boundary})
    assert rollback.native_history_start_utc == boundary
    assert not rollback.native_recommendation_capture_enabled
    for bad in (
        "2026-11-01",
        "2026-02-29T00:00:00Z",
        "2026-11-01T01:00:00+01:00",
        "2026-11-01T00:00:00.001Z",
        "1969-12-31T23:59:59Z",
    ):
        with pytest.raises(SettingsLoadError):
            load_api_settings(overrides=overrides, environ={key: bad})
    with pytest.raises(SettingsLoadError):
        load_api_settings(
            overrides=overrides,
            environ={
                "AUTPLAY_NATIVE_RECOMMENDATION_CAPTURE_ENABLED": "true",
            },
        )
    settings = load_api_settings(
        overrides=overrides,
        environ={
            key: boundary,
            "AUTPLAY_NATIVE_RECOMMENDATION_CAPTURE_ENABLED": "true",
            "AUTPLAY_SHARED_TRAINING_CONSENT_ENABLED": "true",
            "AUTPLAY_TRAINING_CONSENT_LEDGER_PATH": str(tmp_path / "consent.sqlite3"),
            "AUTPLAY_TRAINING_CONSENT_LEDGER_KEY": "c" * 32,
            "AUTPLAY_TRAINING_CONSENT_LEDGER_KEY_ID": "fixture",
        },
    )
    assert settings.native_recommendation_capture_enabled
    assert settings.native_history_start_utc == boundary


@pytest.mark.parametrize(
    "enabled,origin,valid",
    [
        (True, "https://admin.example.test", True),
        (False, "https://admin.example.test", False),
        (True, "http://127.0.0.1:8787", False),
    ],
)
def test_passkeys_environment_switch_requires_enabled_https_admin(
    enabled: bool,
    origin: str,
    valid: bool,
) -> None:
    overrides = {
        "database_url": DATABASE_URL,
        "auth_signing_secret": AUTH_SECRET,
        "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
        "admin_web_enabled": enabled,
        "admin_web_origin": origin,
        "admin_web_source_hmac_secret": "b" * 32,
        "admin_web_csrf_hmac_secret": "c" * 32,
    }
    if valid:
        assert load_api_settings(
            overrides=overrides,
            environ={"AUTPLAY_ADMIN_PASSKEYS_ENABLED": "true"},
        ).admin_passkeys_enabled
        assert not load_api_settings(overrides=overrides, environ={}).admin_passkeys_enabled
    else:
        with pytest.raises(SettingsLoadError):
            load_api_settings(
                overrides=overrides,
                environ={"AUTPLAY_ADMIN_PASSKEYS_ENABLED": "true"},
            )


def test_missing_required_settings_raise_one_sanitized_error() -> None:
    with pytest.raises(SettingsLoadError) as exc_info:
        load_api_settings(environ={})

    assert exc_info.value.code == "runtime_configuration_invalid"
    assert str(exc_info.value) == "runtime_configuration_invalid"


def test_direct_vault_compatibility_modes_are_explicit_and_component_scoped() -> None:
    api = load_api_settings(
        overrides={
            "database_url": DATABASE_URL,
            "auth_signing_secret": AUTH_SECRET,
            "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
        },
        environ={"AUTPLAY_DIRECT_VAULT_UPLOAD_ENABLED": "true"},
    )
    worker = load_worker_settings(
        overrides={"database_url": DATABASE_URL},
        environ={"AUTPLAY_DIRECT_VAULT_INGEST_ENABLED": "true"},
    )

    assert api.direct_vault_upload_enabled is True
    assert worker.direct_vault_ingest_enabled is True
    assert "direct_vault_ingest_enabled" not in ApiSettings.model_fields
    assert "direct_vault_upload_enabled" not in WorkerSettings.model_fields


def test_explicit_precedence_and_secret_files(tmp_path: Path) -> None:
    database_secret = tmp_path / "database.secret"
    auth_secret = tmp_path / "auth.secret"
    public_source_secret = tmp_path / "public-source.secret"
    database_secret.write_text(DATABASE_URL + "\n", encoding="utf-8")
    auth_secret.write_text(AUTH_SECRET + "\n", encoding="utf-8")
    public_source_secret.write_text(PUBLIC_SOURCE_SECRET + "\n", encoding="utf-8")
    config_file = tmp_path / "autplay.toml"
    config_file.write_text(
        """
profile = "development"

[common]
database_url_file = "database.secret"
log_level = "warning"

[api]
auth_signing_secret_file = "auth.secret"
public_access_source_hmac_secret_file = "public-source.secret"
port = 8000

[profiles.test.common]
log_level = "error"

[profiles.test.api]
port = 8001
""".strip(),
        encoding="utf-8",
    )

    settings = load_api_settings(
        config_file=config_file,
        environ={
            "AUTPLAY_PROFILE": "test",
            "AUTPLAY_DATABASE_URL": DATABASE_URL.replace("database-password", "env-password"),
            "AUTPLAY_API_PORT": "8002",
        },
        overrides={"port": 8003},
    )

    assert settings.profile is RuntimeProfile.TEST
    assert settings.port == 8003
    assert settings.log_level == "ERROR"
    assert "env-password" in settings.database_url.get_secret_value()
    assert settings.auth_signing_secret.get_secret_value() == AUTH_SECRET
    assert settings.public_access_source_hmac_secret.get_secret_value() == PUBLIC_SOURCE_SECRET


def test_direct_secret_precedence_discards_lower_file_key(tmp_path: Path) -> None:
    config_file = tmp_path / "autplay.toml"
    config_file.write_text(
        """
[common]
database_url_file = "missing-database.secret"

[api]
auth_signing_secret_file = "missing-auth.secret"
""".strip(),
        encoding="utf-8",
    )

    settings = load_api_settings(
        config_file=config_file,
        environ={
            "AUTPLAY_DATABASE_URL": DATABASE_URL,
            "AUTPLAY_AUTH_SIGNING_SECRET": AUTH_SECRET,
            "AUTPLAY_PUBLIC_ACCESS_SOURCE_HMAC_SECRET": PUBLIC_SOURCE_SECRET,
        },
    )

    assert settings.database_url.get_secret_value() == DATABASE_URL
    assert settings.auth_signing_secret.get_secret_value() == AUTH_SECRET
    assert settings.public_access_source_hmac_secret.get_secret_value() == PUBLIC_SOURCE_SECRET


def test_secret_values_are_redacted_from_model_representations() -> None:
    settings = ApiSettings(
        database_url=SecretStr(DATABASE_URL),
        auth_signing_secret=SecretStr(AUTH_SECRET),
        public_access_source_hmac_secret=SecretStr(PUBLIC_SOURCE_SECRET),
    )

    rendered = f"{settings!r}\n{settings.model_dump()}\n{settings.model_dump_json()}"

    assert "database-password" not in rendered
    assert AUTH_SECRET not in rendered
    assert PUBLIC_SOURCE_SECRET not in rendered
    assert "**********" in rendered


@pytest.mark.parametrize("shared_field", ("auth", "admin_source", "admin_csrf"))
def test_public_access_source_hmac_secret_must_be_dedicated(shared_field: str) -> None:
    shared = "shared-public-authority-secret-at-least-thirty-two-bytes"
    auth = shared if shared_field == "auth" else AUTH_SECRET
    public = shared
    admin_source = shared if shared_field == "admin_source" else "b" * 32
    admin_csrf = shared if shared_field == "admin_csrf" else "c" * 32
    with pytest.raises(ValueError, match="must differ"):
        ApiSettings(
            database_url=SecretStr(DATABASE_URL),
            auth_signing_secret=SecretStr(auth),
            public_access_source_hmac_secret=SecretStr(public),
            admin_web_enabled=True,
            admin_web_origin="http://127.0.0.1:8787",
            admin_web_source_hmac_secret=SecretStr(admin_source),
            admin_web_csrf_hmac_secret=SecretStr(admin_csrf),
        )


def test_password_login_cannot_be_enabled_without_persistence_contract() -> None:
    with pytest.raises(SettingsLoadError) as exc_info:
        load_api_settings(
            environ={
                "AUTPLAY_DATABASE_URL": DATABASE_URL,
                "AUTPLAY_AUTH_SIGNING_SECRET": AUTH_SECRET,
                "AUTPLAY_PUBLIC_ACCESS_SOURCE_HMAC_SECRET": PUBLIC_SOURCE_SECRET,
                "AUTPLAY_PASSWORD_LOGIN_ENABLED": "true",
            }
        )

    assert exc_info.value.code == "password_login_persistence_contract_missing"


def test_admin_web_requires_exact_origin_and_separate_secret() -> None:
    base = {
        "database_url": DATABASE_URL,
        "auth_signing_secret": AUTH_SECRET,
        "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
        "admin_web_enabled": True,
    }
    with pytest.raises(SettingsLoadError):
        load_api_settings(overrides=base, environ={})

    settings = load_api_settings(
        overrides=base
        | {
            "admin_web_origin": "http://127.0.0.1:8787",
            "admin_web_source_hmac_secret": "b" * 32,
            "admin_web_csrf_hmac_secret": "c" * 32,
        },
        environ={},
    )

    assert settings.admin_web_enabled is True
    assert settings.admin_web_origin == "http://127.0.0.1:8787"


@pytest.mark.parametrize(
    ("origin", "profile"),
    (
        ("http://192.168.1.2:8787", RuntimeProfile.DEVELOPMENT),
        ("http://127.0.0.1:8787", RuntimeProfile.PRODUCTION),
        ("https://example.test:443", RuntimeProfile.PRODUCTION),
        ("https://Example.test", RuntimeProfile.PRODUCTION),
        ("https://example.test/admin", RuntimeProfile.PRODUCTION),
    ),
)
def test_admin_web_rejects_ambiguous_or_unsafe_origin(origin: str, profile: RuntimeProfile) -> None:
    with pytest.raises(ValueError):
        ApiSettings(
            profile=profile,
            database_url=SecretStr(DATABASE_URL),
            auth_signing_secret=SecretStr(AUTH_SECRET),
            public_access_source_hmac_secret=SecretStr(PUBLIC_SOURCE_SECRET),
            admin_web_enabled=True,
            admin_web_origin=origin,
            admin_web_source_hmac_secret=SecretStr("b" * 32),
            admin_web_csrf_hmac_secret=SecretStr("c" * 32),
        )


def test_admin_web_requires_distinct_source_and_csrf_hmac_secrets() -> None:
    with pytest.raises(ValueError):
        ApiSettings(
            database_url=SecretStr(DATABASE_URL),
            auth_signing_secret=SecretStr(AUTH_SECRET),
            public_access_source_hmac_secret=SecretStr(PUBLIC_SOURCE_SECRET),
            admin_web_enabled=True,
            admin_web_origin="http://127.0.0.1:8787",
            admin_web_source_hmac_secret=SecretStr("b" * 32),
            admin_web_csrf_hmac_secret=SecretStr("b" * 32),
        )


def test_production_shared_training_accepts_independent_consent_evidence(
    tmp_path: Path,
) -> None:
    settings = ApiSettings(
        profile=RuntimeProfile.PRODUCTION,
        privacy_ledger_path=tmp_path / "deletion.sqlite3",
        privacy_ledger_key=SecretStr("privacy-ledger-fixture-secret-at-least-32bytes"),
        privacy_ledger_key_id="fixture-v1",
        training_consent_ledger_path=tmp_path / "consent.sqlite3",
        training_consent_ledger_key=SecretStr("consent-ledger-fixture-secret-at-least-32bytes"),
        training_consent_ledger_key_id="fixture-v1",
        database_url=SecretStr(DATABASE_URL),
        auth_signing_secret=SecretStr(AUTH_SECRET),
        public_access_source_hmac_secret=SecretStr(PUBLIC_SOURCE_SECRET),
        shared_training_consent_enabled=True,
    )

    assert settings.shared_training_consent_enabled


def test_direct_vault_upload_requires_explicit_environment_opt_in() -> None:
    overrides = {
        "database_url": DATABASE_URL,
        "auth_signing_secret": AUTH_SECRET,
        "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
    }

    assert not load_api_settings(overrides=overrides, environ={}).direct_vault_upload_enabled
    assert load_api_settings(
        overrides=overrides,
        environ={"AUTPLAY_DIRECT_VAULT_UPLOAD_ENABLED": "true"},
    ).direct_vault_upload_enabled


@pytest.mark.parametrize(
    ("origin", "profile", "expected"),
    (
        ("HTTP://192.168.1.2:80/", RuntimeProfile.DEVELOPMENT, "http://192.168.1.2"),
        ("http://172.16.4.5:18787", RuntimeProfile.TEST, "http://172.16.4.5:18787"),
        ("http://[::1]:18787/", RuntimeProfile.TEST, "http://[::1]:18787"),
        ("HTTPS://Example.TEST:443/", RuntimeProfile.PRODUCTION, "https://example.test"),
        ("https://bücher.example", RuntimeProfile.PRODUCTION, "https://xn--bcher-kva.example"),
    ),
)
def test_profile_origins_are_normalized_by_transport_contract(
    origin: str, profile: RuntimeProfile, expected: str, tmp_path: Path
) -> None:
    settings = ApiSettings(
        profile=profile,
        privacy_ledger_path=tmp_path / "independent.sqlite3",
        privacy_ledger_key=SecretStr("privacy-ledger-fixture-secret-at-least-32bytes"),
        privacy_ledger_key_id="fixture-v1",
        training_consent_ledger_path=tmp_path / "consent.sqlite3",
        training_consent_ledger_key=SecretStr("consent-ledger-fixture-secret-at-least-32bytes"),
        training_consent_ledger_key_id="fixture-v1",
        database_url=SecretStr(DATABASE_URL),
        auth_signing_secret=SecretStr(AUTH_SECRET),
        public_access_source_hmac_secret=SecretStr(PUBLIC_SOURCE_SECRET),
        profile_api_origin=origin,
        profile_stream_origin=origin,
    )

    assert settings.profile_api_origin == expected
    assert settings.profile_stream_origin == expected


@pytest.mark.parametrize(
    ("value", "expected"),
    (
        ("172.30.77.2", "172.30.77.2"),
        ("2001:db8::2", "2001:db8::2"),
        (None, None),
    ),
)
def test_public_access_trusted_proxy_requires_one_canonical_ip(
    value: str | None, expected: str | None
) -> None:
    settings = ApiSettings(
        database_url=SecretStr(DATABASE_URL),
        auth_signing_secret=SecretStr(AUTH_SECRET),
        public_access_source_hmac_secret=SecretStr(PUBLIC_SOURCE_SECRET),
        public_access_trusted_proxy_ip=value,
    )

    assert settings.public_access_trusted_proxy_ip == expected


@pytest.mark.parametrize(
    "value",
    ("proxy", "172.030.077.002", "2001:0db8::2", "172.30.77.0/24", "172.30.77.2:443"),
)
def test_public_access_trusted_proxy_rejects_ambiguous_values(value: str) -> None:
    with pytest.raises(ValueError, match="trusted proxy"):
        ApiSettings(
            database_url=SecretStr(DATABASE_URL),
            auth_signing_secret=SecretStr(AUTH_SECRET),
            public_access_source_hmac_secret=SecretStr(PUBLIC_SOURCE_SECRET),
            public_access_trusted_proxy_ip=value,
        )


@pytest.mark.parametrize(
    ("origin", "profile"),
    (
        ("http://8.8.8.8:18787", RuntimeProfile.DEVELOPMENT),
        ("http://example.test:18787", RuntimeProfile.DEVELOPMENT),
        ("http://192.168.1.2:18787", RuntimeProfile.PRODUCTION),
        ("https://user@example.test", RuntimeProfile.PRODUCTION),
        ("https://example.test/api", RuntimeProfile.PRODUCTION),
        ("https://example.test?query=yes", RuntimeProfile.PRODUCTION),
        ("https://example.test#fragment", RuntimeProfile.PRODUCTION),
        ("https://exa%6dple.test", RuntimeProfile.PRODUCTION),
        ("https://-example.test", RuntimeProfile.PRODUCTION),
        ("https://example_.test", RuntimeProfile.PRODUCTION),
    ),
)
def test_profile_origins_reject_unsafe_transport_or_authority(
    origin: str, profile: RuntimeProfile
) -> None:
    with pytest.raises(ValueError):
        ApiSettings(
            profile=profile,
            database_url=SecretStr(DATABASE_URL),
            auth_signing_secret=SecretStr(AUTH_SECRET),
            public_access_source_hmac_secret=SecretStr(PUBLIC_SOURCE_SECRET),
            profile_api_origin=origin,
            profile_stream_origin="https://stream.example.test",
        )


def test_jamendo_is_disabled_by_default_and_requires_non_vault_staging(tmp_path: Path) -> None:
    base = {
        "database_url": SecretStr(DATABASE_URL),
        "auth_signing_secret": SecretStr(AUTH_SECRET),
        "public_access_source_hmac_secret": SecretStr(PUBLIC_SOURCE_SECRET),
        "admin_web_enabled": True,
        "admin_web_origin": "http://127.0.0.1:8787",
        "admin_web_source_hmac_secret": SecretStr("b" * 32),
        "admin_web_csrf_hmac_secret": SecretStr("c" * 32),
        "vault_root": tmp_path / "vault",
    }
    defaults = ApiSettings.model_validate(base)
    assert defaults.jamendo_enabled is False
    assert defaults.discovery_automation_enabled is False

    with pytest.raises(ValueError, match="automation requires"):
        ApiSettings.model_validate(base | {"discovery_automation_enabled": True})

    with pytest.raises(ValueError, match="outside the Vault"):
        ApiSettings.model_validate(
            base
            | {
                "jamendo_enabled": True,
                "jamendo_client_id": SecretStr("private-client-id"),
                "jamendo_staging_root": tmp_path / "vault" / "provider",
            }
        )

    enabled = ApiSettings.model_validate(
        base
        | {
            "jamendo_enabled": True,
            "jamendo_client_id": SecretStr("private-client-id"),
            "jamendo_staging_root": tmp_path / "provider-staging",
        }
    )
    assert enabled.jamendo_enabled is True
    assert enabled.discovery_automation_enabled is False
    assert "private-client-id" not in repr(enabled)


def test_admin_backup_control_requires_web_targets_and_absolute_spool(tmp_path: Path) -> None:
    base = {
        "database_url": SecretStr(DATABASE_URL),
        "auth_signing_secret": SecretStr(AUTH_SECRET),
        "public_access_source_hmac_secret": SecretStr(PUBLIC_SOURCE_SECRET),
    }
    targets = '[{"id":"workstation-usb-e","label":"External USB E","kind":"external-agent"}]'
    with pytest.raises(ValueError, match="targets and a control root"):
        ApiSettings.model_validate(base | {"admin_backup_targets_json": targets})
    with pytest.raises(ValueError, match="enabled Admin Web"):
        ApiSettings.model_validate(
            base
            | {
                "admin_backup_targets_json": targets,
                "admin_backup_control_root": tmp_path / "control",
            }
        )
    enabled = ApiSettings.model_validate(
        base
        | {
            "admin_web_enabled": True,
            "admin_web_origin": "http://127.0.0.1:8787",
            "admin_web_source_hmac_secret": SecretStr("b" * 32),
            "admin_web_csrf_hmac_secret": SecretStr("c" * 32),
            "admin_backup_targets_json": targets,
            "admin_backup_control_root": tmp_path / "control",
        }
    )

    assert enabled.admin_backup_control_root == tmp_path / "control"
    assert enabled.admin_backup_targets_json == targets


def test_admin_acquisition_control_requires_enabled_web_and_absolute_root(tmp_path: Path) -> None:
    base = {
        "database_url": SecretStr(DATABASE_URL),
        "auth_signing_secret": SecretStr(AUTH_SECRET),
        "public_access_source_hmac_secret": SecretStr(PUBLIC_SOURCE_SECRET),
    }
    with pytest.raises(ValueError, match="Admin acquisition control requires enabled Web"):
        ApiSettings.model_validate(base | {"admin_acquisition_control_root": tmp_path / "control"})
    with pytest.raises(ValueError, match="Admin acquisition control requires enabled Web"):
        ApiSettings.model_validate(
            base
            | {
                "admin_web_enabled": True,
                "admin_web_origin": "http://127.0.0.1:8787",
                "admin_web_source_hmac_secret": SecretStr("b" * 32),
                "admin_web_csrf_hmac_secret": SecretStr("c" * 32),
                "admin_acquisition_control_root": Path("relative-control"),
            }
        )
    enabled = ApiSettings.model_validate(
        base
        | {
            "admin_web_enabled": True,
            "admin_web_origin": "http://127.0.0.1:8787",
            "admin_web_source_hmac_secret": SecretStr("b" * 32),
            "admin_web_csrf_hmac_secret": SecretStr("c" * 32),
            "admin_acquisition_control_root": tmp_path / "control",
        }
    )
    assert enabled.admin_acquisition_control_root == tmp_path / "control"


def test_worker_settings_never_receive_api_signing_secret() -> None:
    settings = load_worker_settings(
        environ={
            "AUTPLAY_DATABASE_URL": DATABASE_URL,
            "AUTPLAY_AUTH_SIGNING_SECRET": AUTH_SECRET,
            "AUTPLAY_WORKER_LEASE_SECONDS": "90",
            "AUTPLAY_WORKER_HEARTBEAT_SECONDS": "20",
        }
    )

    assert isinstance(settings, WorkerSettings)
    assert "auth_signing_secret" not in WorkerSettings.model_fields
    assert settings.lease_seconds == 90
    assert settings.heartbeat_seconds == 20


def test_worker_jamendo_is_explicit_and_uses_secret_file(tmp_path: Path) -> None:
    secret_file = tmp_path / "jamendo-client-id"
    secret_file.write_text("private-client-id\n", encoding="utf-8")
    proxy = "socks5://j-test-user:j-test-credential@proxy.example:1080"

    settings = load_worker_settings(
        environ={
            "AUTPLAY_DATABASE_URL": DATABASE_URL,
            "AUTPLAY_JAMENDO_ENABLED": "true",
            "AUTPLAY_JAMENDO_CLIENT_ID_FILE": str(secret_file),
            "AUTPLAY_JAMENDO_DOWNLOAD_PROXY": proxy,
            "AUTPLAY_JAMENDO_STAGING_ROOT": str(tmp_path / "provider-staging"),
        },
        overrides={"vault_root": tmp_path / "vault"},
    )

    assert settings.jamendo_enabled is True
    assert settings.discovery_automation_enabled is False
    assert settings.jamendo_client_id is not None
    assert settings.jamendo_client_id.get_secret_value() == "private-client-id"
    assert "private-client-id" not in repr(settings)
    assert settings.jamendo_download_proxy is not None
    assert settings.jamendo_download_proxy.get_secret_value() == proxy
    assert "j-test-credential" not in repr(settings)


def test_acoustid_keys_are_distinct_file_only_secrets(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    config = {"AUTPLAY_DATABASE_URL": DATABASE_URL}
    for kind in ("CLIENT", "USER"):
        name = f"AUTPLAY_ACOUSTID_{kind}_KEY"
        key_file = tmp_path / kind
        key_file.write_text(f"fixture-{kind}\n", encoding="utf-8")
        config[name + "_FILE"] = str(key_file)
        monkeypatch.delenv(name, raising=False)
        monkeypatch.setenv(name + "_FILE", str(key_file))
    settings = load_worker_settings(environ=config, overrides={"vault_root": tmp_path})
    assert audit_acoustid_keys() == (settings.acoustid_client_key, settings.acoustid_user_key)
    assert settings.acoustid_user_key.get_secret_value() == "fixture-USER"
    assert "fixture-" not in repr(settings)
    with pytest.raises(SettingsLoadError):
        load_worker_settings(
            environ=config | {"AUTPLAY_ACOUSTID_USER_KEY": "inline"},
            overrides={"vault_root": tmp_path},
        )
    monkeypatch.setenv("AUTPLAY_ACOUSTID_USER_KEY_FILE", config["AUTPLAY_ACOUSTID_CLIENT_KEY_FILE"])
    with pytest.raises(SettingsLoadError):
        audit_acoustid_keys()


def test_worker_automation_gate_is_explicit_and_requires_provider(tmp_path: Path) -> None:
    with pytest.raises(SettingsLoadError):
        load_worker_settings(
            environ={
                "AUTPLAY_DATABASE_URL": DATABASE_URL,
                "AUTPLAY_DISCOVERY_AUTOMATION_ENABLED": "true",
            },
            overrides={"vault_root": tmp_path / "vault"},
        )

    secret_file = tmp_path / "jamendo-automation-client-id"
    secret_file.write_text("private-client-id\n", encoding="utf-8")
    settings = load_worker_settings(
        environ={
            "AUTPLAY_DATABASE_URL": DATABASE_URL,
            "AUTPLAY_JAMENDO_ENABLED": "true",
            "AUTPLAY_DISCOVERY_AUTOMATION_ENABLED": "true",
            "AUTPLAY_JAMENDO_CLIENT_ID_FILE": str(secret_file),
            "AUTPLAY_JAMENDO_STAGING_ROOT": str(tmp_path / "provider-staging"),
        },
        overrides={"vault_root": tmp_path / "vault"},
    )
    assert settings.discovery_automation_enabled is True

    with pytest.raises(SettingsLoadError, match="runtime_configuration_invalid"):
        load_worker_settings(
            environ={
                "AUTPLAY_DATABASE_URL": DATABASE_URL,
                "AUTPLAY_JAMENDO_ENABLED": "true",
                "AUTPLAY_DISCOVERY_AUTOMATION_ENABLED": "true",
                "AUTPLAY_JAMENDO_CLIENT_ID_FILE": str(secret_file),
                "AUTPLAY_JAMENDO_STAGING_ROOT": str(tmp_path / "provider-staging"),
                "AUTPLAY_WORKER_MAX_ATTEMPTS": "6",
            },
            overrides={"vault_root": tmp_path / "vault"},
        )

    for field, value in (
        ("AUTPLAY_WORKER_RETRY_BASE_SECONDS", "3"),
        ("AUTPLAY_WORKER_RETRY_MAX_SECONDS", "301"),
    ):
        with pytest.raises(SettingsLoadError, match="runtime_configuration_invalid"):
            load_worker_settings(
                environ={
                    "AUTPLAY_DATABASE_URL": DATABASE_URL,
                    "AUTPLAY_JAMENDO_ENABLED": "true",
                    "AUTPLAY_DISCOVERY_AUTOMATION_ENABLED": "true",
                    "AUTPLAY_JAMENDO_CLIENT_ID_FILE": str(secret_file),
                    "AUTPLAY_JAMENDO_STAGING_ROOT": str(tmp_path / "provider-staging"),
                    field: value,
                },
                overrides={"vault_root": tmp_path / "vault"},
            )


def test_jamendo_client_id_rejects_direct_environment_secret(tmp_path: Path) -> None:
    with pytest.raises(SettingsLoadError):
        load_worker_settings(
            environ={
                "AUTPLAY_DATABASE_URL": DATABASE_URL,
                "AUTPLAY_JAMENDO_ENABLED": "true",
                "AUTPLAY_JAMENDO_CLIENT_ID": "private-client-id",
                "AUTPLAY_JAMENDO_STAGING_ROOT": str(tmp_path / "provider-staging"),
            },
            overrides={"vault_root": tmp_path / "vault"},
        )


def test_worker_jamendo_staging_must_stay_outside_vault(tmp_path: Path) -> None:
    secret_file = tmp_path / "jamendo-client-id"
    secret_file.write_text("private-client-id\n", encoding="utf-8")
    with pytest.raises(SettingsLoadError):
        load_worker_settings(
            environ={
                "AUTPLAY_DATABASE_URL": DATABASE_URL,
                "AUTPLAY_JAMENDO_ENABLED": "true",
                "AUTPLAY_JAMENDO_CLIENT_ID_FILE": str(secret_file),
                "AUTPLAY_JAMENDO_STAGING_ROOT": str(tmp_path / "vault" / "provider"),
            },
            overrides={"vault_root": tmp_path / "vault"},
        )


@pytest.mark.parametrize(
    ("overrides", "expected_code"),
    (
        ({"database_url": "sqlite:///:memory:", "auth_signing_secret": AUTH_SECRET}, None),
        (
            {
                "database_url": DATABASE_URL,
                "auth_signing_secret": "too-short",
            },
            None,
        ),
    ),
)
def test_invalid_values_never_escape_in_startup_error(
    overrides: dict[str, object], expected_code: str | None
) -> None:
    del expected_code
    with pytest.raises(SettingsLoadError) as exc_info:
        load_api_settings(overrides=overrides, environ={})

    assert str(exc_info.value) == "runtime_configuration_invalid"
    assert "sqlite" not in str(exc_info.value)
    assert "too-short" not in str(exc_info.value)


def test_worker_timing_is_bounded() -> None:
    with pytest.raises(SettingsLoadError):
        load_worker_settings(
            environ={"AUTPLAY_DATABASE_URL": DATABASE_URL},
            overrides={"lease_seconds": 60, "heartbeat_seconds": 30},
        )


def test_device_v2_switch_defaults_off_and_uses_the_existing_api_env_prefix() -> None:
    overrides = {
        "database_url": DATABASE_URL,
        "auth_signing_secret": AUTH_SECRET,
        "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
    }
    assert not load_api_settings(overrides=overrides, environ={}).device_compatibility_v2_enabled
    # The map stores the suffix; the loader supplies the established AUTPLAY_ prefix.
    assert not load_api_settings(
        overrides=overrides, environ={"DEVICE_COMPATIBILITY_V2_ENABLED": "true"}
    ).device_compatibility_v2_enabled
    settings = load_api_settings(
        overrides=overrides, environ={"AUTPLAY_DEVICE_COMPATIBILITY_V2_ENABLED": "true"}
    )
    assert settings.device_compatibility_v2_enabled
    assert settings.profile_identity_private_key_pem is None
    assert not settings.portable_accounts_enabled
    assert not settings.self_device_pairing_enabled
    assert not settings.account_recovery_enabled
    assert not settings.account_deletion_enabled
    assert "device_compatibility_v2_enabled" not in WorkerSettings.model_fields


def test_vault_recovery_source_must_be_separate_and_absolute(tmp_path: Path) -> None:
    root = tmp_path / "current"
    replica = tmp_path / "snapshot"
    env = {
        "AUTPLAY_VAULT_ROOT": str(root),
        "AUTPLAY_VAULT_REPLICA_ROOT": str(replica),
        "AUTPLAY_DATABASE_URL": DATABASE_URL,
    }
    worker = load_worker_settings(environ=env)
    api = load_api_settings(
        environ=env,
        overrides={
            "auth_signing_secret": AUTH_SECRET,
            "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
        },
    )
    assert api.vault_replica_root == worker.vault_replica_root == replica
    assert str(replica) not in repr(worker)
    assert not replica.exists()
    for path in (root, root / "nested", tmp_path, Path("relative"), replica / ".." / "other"):
        with pytest.raises(SettingsLoadError):
            load_worker_settings(environ={**env, "AUTPLAY_VAULT_REPLICA_ROOT": str(path)})


def _admin_access_settings(**options: object) -> ApiSettings:
    return load_api_settings(
        overrides={
            "database_url": DATABASE_URL,
            "auth_signing_secret": AUTH_SECRET,
            "public_access_source_hmac_secret": PUBLIC_SOURCE_SECRET,
            "admin_web_enabled": True,
            "admin_passkeys_enabled": True,
            "admin_web_origin": "https://old.example.test",
            "profile_api_origin": "https://mobile.example.test",
            "profile_stream_origin": "https://audio.example.test",
            "admin_web_source_hmac_secret": "b" * 32,
            "admin_web_csrf_hmac_secret": "c" * 32,
            **options,
        },
        environ={"AUTPLAY_ADMIN_WEB_NEXT_ORIGIN": "https://admin.example.test"},
    )


def test_staged_domain_never_changes_the_configured_origin() -> None:
    candidate = _admin_access_settings()
    assert candidate.admin_web_origin == "https://old.example.test"
    assert candidate.admin_web_next_origin == "https://admin.example.test"
    assert _admin_access_settings(admin_web_next_origin="https://old.example.test:8443")
    with pytest.raises(SettingsLoadError):
        _admin_access_settings(admin_passkeys_enabled=False)


@pytest.mark.parametrize(
    "address",
    [
        "https://old.example.test",
        "https://mobile.example.test:444",
        "https://audio.example.test",
        "https://localhost:0",
        "http://127.0.0.1:8080",
        "https://127.0.0.1",
        "https://[::1]",
        "https://admin.example.test/",
        "https://admin.example.test?",
        "https://admin.example.test#",
        "https://admin.example.test:443",
        "https://admin.example.test:0",
        "https://*.example.test",
        "https://admin.example.test.",
        "https://a%2eb.test",
        "https://a..test",
        "https://a.test\n",
        " https://a.test",
        "HTTPS://a.test",
        "https://a_test",
        "https://a.test:08081",
        "https://\u0430.test",
        "https://elsewhere@a.test",
        "https://a.test/admin",
        "https://a.test,other",
    ],
)
def test_admin_next_origin_rejects_ambiguous_names_and_mobile_hosts(address: str) -> None:
    with pytest.raises(SettingsLoadError):
        _admin_access_settings(admin_web_next_origin=address)
