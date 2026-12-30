"""Typed, explicit configuration loading for CPU-only processes.

Configuration is merged in this order, from lowest to highest precedence:
safe model defaults, base TOML sections, selected-profile TOML sections,
secret files, environment variables, and explicit caller overrides.  TOML and
secret files are read only when their paths are supplied explicitly; ``.env``
files and ambient Pydantic secret directories are intentionally disabled.
"""

from __future__ import annotations

import os
import re
import tomllib
from collections.abc import Mapping
from datetime import datetime
from enum import StrEnum
from ipaddress import IPv4Address, ip_address, ip_network
from pathlib import Path
from typing import Any, ClassVar, Final, Self
from urllib.parse import urlsplit
from uuid import UUID

from pydantic import Field, SecretStr, ValidationInfo, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict
from sqlalchemy.engine import make_url
from sqlalchemy.exc import ArgumentError

_ENV_PREFIX: Final = "AUTPLAY_"
_MAX_CONFIG_BYTES: Final = 1_048_576
_MAX_SECRET_BYTES: Final = 65_536
_COMMON_ENV_FIELDS: Final = {
    "training_consent_ledger_path": "TRAINING_CONSENT_LEDGER_PATH",
    "training_consent_ledger_key": "TRAINING_CONSENT_LEDGER_KEY",
    "training_consent_ledger_key_id": "TRAINING_CONSENT_LEDGER_KEY_ID",
    "privacy_ledger_path": "PRIVACY_LEDGER_PATH",
    "privacy_ledger_key": "PRIVACY_LEDGER_KEY",
    "privacy_ledger_key_id": "PRIVACY_LEDGER_KEY_ID",
    "database_url": "DATABASE_URL",
    "database_connect_timeout_seconds": "DATABASE_CONNECT_TIMEOUT_SECONDS",
    "database_statement_timeout_ms": "DATABASE_STATEMENT_TIMEOUT_MS",
    "log_level": "LOG_LEVEL",
    "vault_root": "VAULT_ROOT",
    "vault_replica_root": "VAULT_REPLICA_ROOT",
    "vault_max_object_bytes": "VAULT_MAX_OBJECT_BYTES",
    "vault_max_chunk_bytes": "VAULT_MAX_CHUNK_BYTES",
    "vault_session_ttl_seconds": "VAULT_SESSION_TTL_SECONDS",
    "vault_tool_timeout_seconds": "VAULT_TOOL_TIMEOUT_SECONDS",
    "vault_tool_max_output_bytes": "VAULT_TOOL_MAX_OUTPUT_BYTES",
    "vault_stream_block_bytes": "VAULT_STREAM_BLOCK_BYTES",
    "vault_reconcile_batch_size": "VAULT_RECONCILE_BATCH_SIZE",
    "vault_low_disk_bytes": "VAULT_LOW_DISK_BYTES",
}
_API_ENV_FIELDS: Final = {
    "discogs_token": "DISCOGS_TOKEN",
    "catalog_cgroup_root": "CATALOG_CGROUP_ROOT",
    "dispatch_metrics": "DISPATCH_METRICS",
    "dispatch_shadow": "DISPATCH_SHADOW",
    "dispatch_audio_sample": "DISPATCH_AUDIO_SAMPLE",
    "dispatch_host_sample": "DISPATCH_HOST_SAMPLE",
    "acoustid_client_key": "ACOUSTID_CLIENT_KEY",
    "metadata_proxy": "METADATA_PROXY",
    "artist_subscriptions_enabled": "ARTIST_SUBSCRIPTIONS_ENABLED",
    "artist_release_approvals_path": "ARTIST_RELEASE_APPROVALS_PATH",
    "internet_music_enabled": "INTERNET_MUSIC_ENABLED",
    "yandex_artist_lookup": "YANDEX_ARTIST_LOOKUP",
    "host": "API_HOST",
    "port": "API_PORT",
    "auth_signing_secret": "AUTH_SIGNING_SECRET",
    "public_access_source_hmac_secret": "PUBLIC_ACCESS_SOURCE_HMAC_SECRET",
    "public_access_trusted_proxy_ip": "PUBLIC_ACCESS_TRUSTED_PROXY_IP",
    "auth_issuer": "AUTH_ISSUER",
    "auth_audience": "AUTH_AUDIENCE",
    "access_token_ttl_seconds": "ACCESS_TOKEN_TTL_SECONDS",
    "refresh_token_ttl_seconds": "REFRESH_TOKEN_TTL_SECONDS",
    "password_login_enabled": "PASSWORD_LOGIN_ENABLED",
    "portable_accounts_enabled": "PORTABLE_ACCOUNTS_ENABLED",
    "artist_exclusion_writes": "ARTIST_EXCLUSION_WRITES",
    "device_compatibility_v2_enabled": "DEVICE_COMPATIBILITY_V2_ENABLED",
    "sync_binding_v2_enabled": "SYNC_BINDING_V2_ENABLED",
    "media_source_snapshot_v1_enabled": "MEDIA_SOURCE_SNAPSHOT_V1_ENABLED",
    "profile_identity_private_key_pem": "PROFILE_IDENTITY_PRIVATE_KEY_PEM",
    "profile_label_hint": "PROFILE_LABEL_HINT",
    "profile_api_origin": "PROFILE_API_ORIGIN",
    "profile_stream_origin": "PROFILE_STREAM_ORIGIN",
    "admin_web_enabled": "ADMIN_WEB_ENABLED",
    "admin_passkeys_enabled": "ADMIN_PASSKEYS_ENABLED",
    "self_device_pairing_enabled": "SELF_DEVICE_PAIRING_ENABLED",
    "account_recovery_enabled": "ACCOUNT_RECOVERY_ENABLED",
    "account_deletion_enabled": "ACCOUNT_DELETION_ENABLED",
    "shared_training_consent_enabled": "SHARED_TRAINING_CONSENT_ENABLED",
    "native_recommendation_capture_enabled": "NATIVE_RECOMMENDATION_CAPTURE_ENABLED",
    "native_history_start_utc": "NATIVE_HISTORY_START_UTC",
    "direct_vault_upload_enabled": "DIRECT_VAULT_UPLOAD_ENABLED",
    "admin_web_origin": "ADMIN_WEB_ORIGIN",
    "admin_web_next_origin": "ADMIN_WEB_NEXT_ORIGIN",
    "admin_api_metrics_peers": "ADMIN_API_METRICS_PEERS",
    "admin_web_source_hmac_secret": "ADMIN_WEB_SOURCE_HMAC_SECRET",
    "admin_web_csrf_hmac_secret": "ADMIN_WEB_CSRF_HMAC_SECRET",
    "admin_backup_targets_json": "ADMIN_BACKUP_TARGETS_JSON",
    "admin_service_socket": "ADMIN_SERVICE_SOCKET",
    "admin_backup_control_root": "ADMIN_BACKUP_CONTROL_ROOT",
    "admin_acquisition_control_root": "ADMIN_ACQUISITION_CONTROL_ROOT",
    "catalogue_acquisition_control_root": "CATALOGUE_ACQUISITION_CONTROL_ROOT",
    "catalogue_acquisition_owner_id": "CATALOGUE_ACQUISITION_OWNER_ID",
    "jamendo_enabled": "JAMENDO_ENABLED",
    "discovery_automation_enabled": "DISCOVERY_AUTOMATION_ENABLED",
    "jamendo_client_id": "JAMENDO_CLIENT_ID",
    "jamendo_download_proxy": "JAMENDO_DOWNLOAD_PROXY",
    "jamendo_staging_root": "JAMENDO_STAGING_ROOT",
    "jamendo_timeout_seconds": "JAMENDO_TIMEOUT_SECONDS",
    "jamendo_max_download_bytes": "JAMENDO_MAX_DOWNLOAD_BYTES",
    "jamendo_minimum_request_interval_seconds": "JAMENDO_MINIMUM_REQUEST_INTERVAL_SECONDS",
}
_STREAM_ENV_FIELDS: Final = {
    "host": "STREAM_HOST",
    "port": "STREAM_PORT",
    "auth_signing_secret": "AUTH_SIGNING_SECRET",
    "auth_issuer": "AUTH_ISSUER",
    "auth_audience": "AUTH_AUDIENCE",
}
_WORKER_ENV_FIELDS: Final = {
    "account_purge_enabled": "ACCOUNT_PURGE_ENABLED",
    "direct_vault_ingest_enabled": "DIRECT_VAULT_INGEST_ENABLED",
    "acoustid_client_key": "ACOUSTID_CLIENT_KEY",
    "acoustid_user_key": "ACOUSTID_USER_KEY",
    "metadata_proxy": "METADATA_PROXY",
    "worker_cgroup_root": "WORKER_CGROUP_ROOT",
    "worker_id": "WORKER_ID",
    "service_gate_file": "SERVICE_GATE_FILE",
    "poll_interval_seconds": "WORKER_POLL_INTERVAL_SECONDS",
    "lease_seconds": "WORKER_LEASE_SECONDS",
    "heartbeat_seconds": "WORKER_HEARTBEAT_SECONDS",
    "max_attempts": "WORKER_MAX_ATTEMPTS",
    "retry_base_seconds": "WORKER_RETRY_BASE_SECONDS",
    "retry_max_seconds": "WORKER_RETRY_MAX_SECONDS",
    "profile_receipt_cleanup_interval_seconds": "PROFILE_RECEIPT_CLEANUP_INTERVAL_SECONDS",
    "jamendo_enabled": "JAMENDO_ENABLED",
    "discovery_automation_enabled": "DISCOVERY_AUTOMATION_ENABLED",
    "jamendo_client_id": "JAMENDO_CLIENT_ID",
    "jamendo_download_proxy": "JAMENDO_DOWNLOAD_PROXY",
    "jamendo_staging_root": "JAMENDO_STAGING_ROOT",
    "jamendo_timeout_seconds": "JAMENDO_TIMEOUT_SECONDS",
    "jamendo_max_download_bytes": "JAMENDO_MAX_DOWNLOAD_BYTES",
    "jamendo_minimum_request_interval_seconds": "JAMENDO_MINIMUM_REQUEST_INTERVAL_SECONDS",
}
_SECRET_FIELDS: Final = frozenset(
    {
        "discogs_token",
        "training_consent_ledger_key",
        "privacy_ledger_key",
        "database_url",
        "auth_signing_secret",
        "public_access_source_hmac_secret",
        "profile_identity_private_key_pem",
        "admin_web_source_hmac_secret",
        "admin_web_csrf_hmac_secret",
        "jamendo_client_id",
        "jamendo_download_proxy",
        "acoustid_client_key",
        "acoustid_user_key",
        "metadata_proxy",
    }
)
_FILE_ONLY_SECRET_FIELDS: Final = frozenset(
    {"jamendo_client_id", "acoustid_client_key", "acoustid_user_key", "discogs_token"}
)


class RuntimeProfile(StrEnum):
    """Named runtime profiles with no implicit environment behavior."""

    DEVELOPMENT = "development"
    TEST = "test"
    PRODUCTION = "production"


class SettingsLoadError(RuntimeError):
    """A sanitized configuration error safe to report at process startup."""

    default_code: ClassVar[str] = "runtime_configuration_invalid"

    def __init__(self, code: str | None = None) -> None:
        self.code = code or self.default_code
        super().__init__(self.code)


class _ExplicitSettings(BaseSettings):
    """Base class whose only Pydantic source is the already-merged input."""

    model_config = SettingsConfigDict(
        extra="forbid",
        frozen=True,
        env_file=None,
        secrets_dir=None,
        validate_default=True,
    )

    profile: RuntimeProfile = RuntimeProfile.DEVELOPMENT
    training_consent_ledger_path: Path | None = None
    training_consent_ledger_key: SecretStr | None = Field(default=None, repr=False)
    training_consent_ledger_key_id: str | None = None
    privacy_ledger_path: Path | None = None
    privacy_ledger_key: SecretStr | None = Field(default=None, repr=False)
    privacy_ledger_key_id: str | None = None
    database_url: SecretStr = Field(repr=False)
    database_connect_timeout_seconds: float = Field(default=2.0, ge=0.1, le=30.0)
    database_statement_timeout_ms: int = Field(default=5_000, ge=100, le=120_000)
    log_level: str = "INFO"
    vault_root: Path = Field(default_factory=lambda: Path.cwd() / "var" / "vault")
    vault_replica_root: Path | None = Field(default=None, repr=False)
    vault_max_object_bytes: int = Field(
        default=2 * 1024 * 1024 * 1024, ge=1, le=2 * 1024 * 1024 * 1024
    )
    vault_max_chunk_bytes: int = Field(default=1024 * 1024, ge=1, le=1024 * 1024)
    vault_session_ttl_seconds: int = Field(default=86_400, ge=60, le=604_800)
    vault_tool_timeout_seconds: float = Field(default=60.0, ge=1.0, le=600.0)
    vault_tool_max_output_bytes: int = Field(default=1_048_576, ge=1_024, le=16_777_216)
    vault_stream_block_bytes: int = Field(default=131_072, ge=4_096, le=1_048_576)
    vault_reconcile_batch_size: int = Field(default=100, ge=1, le=10_000)
    vault_low_disk_bytes: int = Field(default=1_073_741_824, ge=0, le=1_099_511_627_776)

    @classmethod
    def settings_customise_sources(
        cls,
        settings_cls: type[BaseSettings],
        init_settings: Any,
        env_settings: Any,
        dotenv_settings: Any,
        file_secret_settings: Any,
    ) -> tuple[Any, ...]:
        """Disable implicit env, dotenv, and Pydantic secret-directory reads."""

        del settings_cls, env_settings, dotenv_settings, file_secret_settings
        return (init_settings,)

    @field_validator("database_url")
    @classmethod
    def _validate_database_url(cls, value: SecretStr) -> SecretStr:
        try:
            url = make_url(value.get_secret_value())
        except ArgumentError as error:
            raise ValueError("database URL must be a valid SQLAlchemy URL") from error
        if url.drivername != "postgresql+psycopg":
            raise ValueError("database URL must use postgresql+psycopg")
        if not url.database or not url.host or url.port is None or not url.username:
            raise ValueError("database URL must include user, host, port, and database")
        return value

    @field_validator("log_level")
    @classmethod
    def _validate_log_level(cls, value: str) -> str:
        normalized = value.upper()
        if normalized not in {"DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL"}:
            raise ValueError("unsupported log level")
        return normalized

    @model_validator(mode="after")
    def _separate_replica(self) -> Self:
        if self.vault_replica_root is not None:
            root = self.vault_root
            replica = self.vault_replica_root
            # The API configuration does not require the offline volume to be mounted.
            if (
                not replica.is_absolute()
                or ".." in replica.parts
                or replica.is_relative_to(root)
                or root.is_relative_to(replica)
            ):
                raise ValueError("the read-only Vault replica must have a separate absolute root")
        return self

    @field_validator("vault_root")
    @classmethod
    def _validate_vault_root(cls, value: Path) -> Path:
        if not value.is_absolute():
            raise ValueError("vault root must be an absolute path")
        return value

    @model_validator(mode="after")
    def _validate_vault_bounds(self) -> Self:
        if self.vault_max_chunk_bytes > self.vault_max_object_bytes:
            raise ValueError("vault chunk limit cannot exceed object limit")
        return self

    @model_validator(mode="after")
    def _validate_privacy_ledger(self) -> Self:
        if self.profile is RuntimeProfile.PRODUCTION and self.privacy_ledger_path is None:
            raise ValueError("production processes require independent deletion evidence")
        supplied = (
            self.privacy_ledger_path is not None,
            self.privacy_ledger_key is not None,
            self.privacy_ledger_key_id is not None,
        )
        if any(supplied) and not all(supplied):
            raise ValueError("independent deletion ledger requires path, key and key identifier")
        if self.privacy_ledger_path is not None:
            if (
                not self.privacy_ledger_path.is_absolute()
                or self.privacy_ledger_path.resolve().is_relative_to(self.vault_root.resolve())
            ):
                raise ValueError("deletion ledger must be an absolute path outside the Vault")
            if (
                self.privacy_ledger_key is None
                or len(self.privacy_ledger_key.get_secret_value().encode()) < 32
            ):
                raise ValueError("deletion ledger key is too short")
            if not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", self.privacy_ledger_key_id or ""):
                raise ValueError("deletion ledger key identifier is invalid")
        return self

    @model_validator(mode="after")
    def _validate_training_consent_ledger(self) -> Self:
        if self.profile is RuntimeProfile.PRODUCTION and self.training_consent_ledger_path is None:
            raise ValueError("production processes require independent training consent evidence")
        supplied = (
            self.training_consent_ledger_path is not None,
            self.training_consent_ledger_key is not None,
            self.training_consent_ledger_key_id is not None,
        )
        if any(supplied) and not all(supplied):
            raise ValueError("independent training consent requires path, key and key identifier")
        path = self.training_consent_ledger_path
        if path is not None:
            if not path.is_absolute() or path.resolve().is_relative_to(self.vault_root.resolve()):
                raise ValueError(
                    "training consent ledger must be an absolute path outside the Vault"
                )
            if (
                self.privacy_ledger_path is not None
                and path.resolve() == self.privacy_ledger_path.resolve()
            ):
                raise ValueError("training consent and deletion require separate ledger files")
            key = self.training_consent_ledger_key
            if key is None or len(key.get_secret_value().encode()) < 32:
                raise ValueError("training consent ledger key is too short")
            if (
                self.privacy_ledger_key is not None
                and key.get_secret_value() == self.privacy_ledger_key.get_secret_value()
            ):
                raise ValueError("training consent and deletion require separate keys")
            if not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", self.training_consent_ledger_key_id or ""):
                raise ValueError("training consent ledger key identifier is invalid")
        return self


class ApiSettings(_ExplicitSettings):
    """Validated settings available only to the HTTP API process."""

    discogs_token: SecretStr = Field(default=SecretStr(""), repr=False)
    artist_subscriptions_enabled: bool = False
    artist_release_approvals_path: Path | None = Field(default=None, repr=False)
    internet_music_enabled: bool = False
    yandex_artist_lookup: bool = True
    catalog_cgroup_root: Path | None = None
    dispatch_metrics: bool = False
    dispatch_shadow: bool = False
    dispatch_audio_sample: Path | None = None
    dispatch_host_sample: Path | None = None
    acoustid_client_key: SecretStr = Field(default=SecretStr(""), repr=False)
    metadata_proxy: SecretStr | None = Field(default=None, repr=False)

    host: str = "127.0.0.1"
    port: int = Field(default=8787, ge=1, le=65_535)
    auth_signing_secret: SecretStr = Field(repr=False, min_length=32, max_length=4_096)
    public_access_source_hmac_secret: SecretStr = Field(repr=False, min_length=32, max_length=4_096)
    public_access_trusted_proxy_ip: str | None = Field(default=None, min_length=2, max_length=45)
    auth_issuer: str = Field(default="autplay", min_length=1, max_length=200)
    auth_audience: str = Field(default="autplay-android", min_length=1, max_length=200)
    access_token_ttl_seconds: int = Field(default=900, ge=60, le=900)
    refresh_token_ttl_seconds: int = Field(default=2_592_000, ge=3_600, le=7_776_000)
    password_login_enabled: bool = False
    portable_accounts_enabled: bool = False
    artist_exclusion_writes: bool = True
    device_compatibility_v2_enabled: bool = False
    sync_binding_v2_enabled: bool = False
    media_source_snapshot_v1_enabled: bool = False
    profile_identity_private_key_pem: SecretStr | None = Field(
        default=None, repr=False, max_length=16_384
    )
    profile_label_hint: str = Field(default="AutPlay server", min_length=1, max_length=80)
    profile_api_origin: str = Field(
        default="https://autplay.invalid", min_length=1, max_length=2048
    )
    profile_stream_origin: str = Field(
        default="https://autplay.invalid", min_length=1, max_length=2048
    )
    admin_web_enabled: bool = False
    admin_passkeys_enabled: bool = False
    self_device_pairing_enabled: bool = False
    account_recovery_enabled: bool = False
    account_deletion_enabled: bool = False
    shared_training_consent_enabled: bool = False
    native_recommendation_capture_enabled: bool = False
    # Opt-in UTC start of an independently reviewed V2 collection period.
    native_history_start_utc: str | None = None
    # Transitional compatibility path for deployments whose reviewed resource
    # budget has not been initialized yet. It restores the pre-admission Vault
    # writer only when an operator opts in explicitly.
    direct_vault_upload_enabled: bool = False
    admin_web_origin: str | None = Field(default=None, min_length=1, max_length=2048)
    admin_web_next_origin: str | None = Field(default=None, min_length=1, max_length=2048)
    admin_api_metrics_peers: str | None = Field(default=None, min_length=1, max_length=280)
    admin_web_source_hmac_secret: SecretStr | None = Field(
        default=None, repr=False, min_length=32, max_length=4_096
    )
    admin_web_csrf_hmac_secret: SecretStr | None = Field(
        default=None, repr=False, min_length=32, max_length=4_096
    )
    admin_backup_targets_json: str | None = Field(default=None, min_length=2, max_length=32_768)
    admin_service_socket: Path | None = Field(default=None, repr=False)

    @field_validator("admin_service_socket")
    @classmethod
    def _service_socket(cls, value: Path | None) -> Path | None:
        if value is not None and (not value.is_absolute() or ".." in value.parts):
            raise ValueError("invalid service socket")
        return value

    admin_backup_control_root: Path | None = None
    admin_acquisition_control_root: Path | None = None
    catalogue_acquisition_control_root: Path | None = None
    catalogue_acquisition_owner_id: UUID | None = None
    jamendo_enabled: bool = False
    discovery_automation_enabled: bool = False
    jamendo_client_id: SecretStr | None = Field(
        default=None, repr=False, min_length=4, max_length=100
    )
    jamendo_download_proxy: SecretStr | None = Field(default=None, repr=False)
    jamendo_staging_root: Path | None = None
    jamendo_timeout_seconds: float = Field(default=15.0, ge=1.0, le=15.0)
    jamendo_max_download_bytes: int = Field(
        default=150 * 1024 * 1024, ge=1_024, le=1024 * 1024 * 1024
    )
    jamendo_minimum_request_interval_seconds: float = Field(default=1.0, ge=1.0, le=60.0)

    @field_validator("catalog_cgroup_root")
    @classmethod
    def _validate_catalog_cgroup_root(cls, value: Path | None) -> Path | None:
        if value is not None and (not value.is_absolute() or ".." in value.parts):
            raise ValueError("catalog cgroup root must be an absolute delegated directory")
        return value

    @field_validator("host")
    @classmethod
    def _validate_host(cls, value: str) -> str:
        if not value or any(character.isspace() for character in value):
            raise ValueError("API host must be a non-empty host literal")
        return value

    @field_validator("profile_api_origin", "profile_stream_origin")
    @classmethod
    def _normalize_profile_origin_field(cls, value: str, info: ValidationInfo) -> str:
        profile = info.data.get("profile", RuntimeProfile.DEVELOPMENT)
        if not isinstance(profile, RuntimeProfile):
            profile = RuntimeProfile(profile)
        return _normalize_profile_origin(value, profile=profile)

    @field_validator("public_access_trusted_proxy_ip")
    @classmethod
    def _normalize_public_access_trusted_proxy_ip(cls, value: str | None) -> str | None:
        if value is None:
            return None
        try:
            address = ip_address(value)
        except ValueError as error:
            raise ValueError("public access trusted proxy must be one exact IP address") from error
        canonical = address.compressed.lower()
        if value != canonical:
            raise ValueError("public access trusted proxy must use canonical IP syntax")
        return canonical

    @model_validator(mode="after")
    def _validate_auth_contract(self) -> Self:
        approvals = self.artist_release_approvals_path
        if approvals is not None and (
            not self.artist_subscriptions_enabled
            or not self.internet_music_enabled
            or not approvals.is_absolute()
            or ".." in approvals.parts
            or approvals.resolve().is_relative_to(self.vault_root.resolve())
        ):
            raise ValueError("release approvals require subscriptions and a path outside Vault")
        if self.portable_accounts_enabled and self.profile_identity_private_key_pem is None:
            raise ValueError("portable accounts require a persistent profile identity")
        if self.native_recommendation_capture_enabled and not self.shared_training_consent_enabled:
            raise ValueError("native capture requires shared training consent enabled")
        if self.native_history_start_utc is not None:
            start = self.native_history_start_utc
            # Keep the pin inert when capture is switched off during rollback.
            if (
                not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z", start)
                or datetime.fromisoformat(start).year < 1970
            ):
                raise ValueError("native history start requires a UTC instant")
        if self.shared_training_consent_enabled and self.training_consent_ledger_path is None:
            raise ValueError("shared training requires independent consent evidence")
        if self.account_deletion_enabled and not self.account_recovery_enabled:
            raise ValueError("account deletion requires enabled account recovery")
        if self.account_deletion_enabled and self.privacy_ledger_path is None:
            raise ValueError("account deletion requires independent deletion evidence")
        if self.account_recovery_enabled and self.profile_identity_private_key_pem is None:
            raise ValueError("account recovery requires a persistent profile identity")
        if self.self_device_pairing_enabled and self.profile_identity_private_key_pem is None:
            raise ValueError("self-device pairing requires a persistent profile identity")
        if self.admin_passkeys_enabled and (
            not self.admin_web_enabled
            or self.admin_web_origin is None
            or not self.admin_web_origin.startswith("https://")
        ):
            raise ValueError("passkeys require enabled Admin Web with a canonical HTTPS origin")
        public_source_secret = self.public_access_source_hmac_secret.get_secret_value()
        reserved_secrets = [self.auth_signing_secret.get_secret_value()]
        reserved_secrets.extend(
            secret.get_secret_value()
            for secret in (
                self.admin_web_source_hmac_secret,
                self.admin_web_csrf_hmac_secret,
            )
            if secret is not None
        )
        if public_source_secret in reserved_secrets:
            raise ValueError(
                "public access source HMAC secret must differ from every other authority secret"
            )
        if self.password_login_enabled:
            raise ValueError("password login requires an approved credential persistence contract")
        if self.refresh_token_ttl_seconds <= self.access_token_ttl_seconds:
            raise ValueError("refresh token TTL must exceed access token TTL")
        if self.admin_web_enabled:
            if (
                self.admin_web_origin is None
                or self.admin_web_source_hmac_secret is None
                or self.admin_web_csrf_hmac_secret is None
            ):
                raise ValueError("admin Web requires an origin and separate HMAC secrets")
            if (
                self.admin_web_source_hmac_secret.get_secret_value()
                == self.admin_web_csrf_hmac_secret.get_secret_value()
            ):
                raise ValueError("admin Web source and CSRF HMAC secrets must differ")
            _validate_admin_web_origin(self.admin_web_origin, profile=self.profile)
        if self.admin_web_next_origin is not None:
            if (
                not self.admin_passkeys_enabled
                or self.admin_web_next_origin == self.admin_web_origin
            ):
                raise ValueError(
                    "the proposed origin requires passkeys and a distinct HTTPS address"
                )
            _validate_admin_web_origin(
                self.admin_web_next_origin, profile=RuntimeProfile.PRODUCTION
            )
        if self.admin_passkeys_enabled:
            mobile_hosts = {
                urlsplit(value).hostname
                for value in (self.profile_api_origin, self.profile_stream_origin)
            }
            for address in (self.admin_web_origin, self.admin_web_next_origin):
                if address is None:
                    continue
                name = urlsplit(address).hostname
                if (
                    not name
                    or name in mobile_hosts
                    or not _is_std3_ascii_host(name)
                    or name.rsplit(".", 1)[-1].isdigit()
                    or (
                        "." not in name
                        and not (
                            name == "localhost" and self.profile is not RuntimeProfile.PRODUCTION
                        )
                    )
                ):
                    raise ValueError("passkeys require a dedicated DNS host")
        if self.admin_service_socket is not None and not self.admin_web_enabled:
            raise ValueError("Admin service control requires enabled Admin Web")
        backup_values = (
            self.admin_backup_targets_json is not None,
            self.admin_backup_control_root is not None,
        )
        if any(backup_values) and not all(backup_values):
            raise ValueError("Admin backup control requires targets and a control root")
        if all(backup_values):
            if not self.admin_web_enabled:
                raise ValueError("Admin backup control requires enabled Admin Web")
            assert self.admin_backup_control_root is not None
            if not self.admin_backup_control_root.is_absolute():
                raise ValueError("Admin backup control root must be absolute")
            from autplay.application.backup_control import parse_backup_targets

            assert self.admin_backup_targets_json is not None
            parse_backup_targets(self.admin_backup_targets_json)
        if self.admin_acquisition_control_root is not None and (
            not self.admin_web_enabled or not self.admin_acquisition_control_root.is_absolute()
        ):
            raise ValueError("Admin acquisition control requires enabled Web and absolute root")
        catalogue_root = self.catalogue_acquisition_control_root
        if (catalogue_root is None) != (self.catalogue_acquisition_owner_id is None) or (
            catalogue_root is not None and not catalogue_root.is_absolute()
        ):
            raise ValueError(
                "Catalogue acquisition requires an absolute control root and its owner"
            )
        if self.jamendo_enabled:
            if not self.admin_web_enabled:
                raise ValueError("Jamendo manual discovery requires admin Web")
            if self.jamendo_client_id is None or self.jamendo_staging_root is None:
                raise ValueError("Jamendo manual discovery requires a client ID and staging root")
            if (
                re.fullmatch(r"[A-Za-z0-9_-]{4,100}", self.jamendo_client_id.get_secret_value())
                is None
            ):
                raise ValueError("Jamendo client ID is invalid")
            if not self.jamendo_staging_root.is_absolute():
                raise ValueError("Jamendo staging root must be absolute")
            staging = self.jamendo_staging_root.resolve(strict=False)
            vault = self.vault_root.resolve(strict=False)
            if staging == vault or staging.is_relative_to(vault):
                raise ValueError("Jamendo staging root must stay outside the Vault")
        if self.discovery_automation_enabled and not self.jamendo_enabled:
            raise ValueError("discovery automation requires the Jamendo provider")
        return self


class WorkerSettings(_ExplicitSettings):
    """Validated settings available only to the CPU worker process."""

    account_purge_enabled: bool = False
    # Transitional compatibility path matching the API's direct-upload gate.
    # It is deliberately worker-only and defaults to the admitted ingest path.
    direct_vault_ingest_enabled: bool = False

    @model_validator(mode="after")
    def _validate_account_purge(self) -> Self:
        if self.account_purge_enabled and self.privacy_ledger_path is None:
            raise ValueError("account purge requires independent deletion evidence")
        return self

    acoustid_client_key: SecretStr = Field(default=SecretStr(""), repr=False)
    metadata_proxy: SecretStr | None = Field(default=None, repr=False)
    acoustid_user_key: SecretStr = Field(default=SecretStr(""), repr=False)
    service_gate_file: Path | None = Field(default=None, repr=False)

    @field_validator("service_gate_file")
    @classmethod
    def _gate_path(cls, value: Path | None) -> Path | None:
        if value is not None and (not value.is_absolute() or ".." in value.parts):
            raise ValueError("invalid service gate")
        return value

    worker_id: str | None = Field(default=None, min_length=1, max_length=300)
    worker_cgroup_root: Path | None = None
    vault_tool_timeout_seconds: float = Field(default=60.0, ge=1.0, le=300.0)
    vault_tool_max_output_bytes: int = Field(default=262_144, ge=1_024, le=262_144)
    poll_interval_seconds: float = Field(default=1.0, ge=0.05, le=60.0)
    lease_seconds: int = Field(default=120, ge=10, le=3_600)
    heartbeat_seconds: int = Field(default=30, ge=1, le=1_800)
    max_attempts: int = Field(default=5, ge=1, le=20)
    retry_base_seconds: float = Field(default=2.0, ge=0.1, le=3_600.0)
    retry_max_seconds: float = Field(default=300.0, ge=1.0, le=86_400.0)
    profile_receipt_cleanup_interval_seconds: int = Field(default=300, ge=1, le=3_600)
    jamendo_enabled: bool = False
    discovery_automation_enabled: bool = False
    jamendo_client_id: SecretStr | None = Field(
        default=None, repr=False, min_length=4, max_length=100
    )
    jamendo_download_proxy: SecretStr | None = Field(default=None, repr=False)
    jamendo_staging_root: Path | None = None
    jamendo_timeout_seconds: float = Field(default=15.0, ge=1.0, le=15.0)
    jamendo_max_download_bytes: int = Field(
        default=150 * 1024 * 1024, ge=1_024, le=1024 * 1024 * 1024
    )
    jamendo_minimum_request_interval_seconds: float = Field(default=1.0, ge=1.0, le=60.0)

    @model_validator(mode="after")
    def _validate_worker_timing(self) -> Self:
        if self.direct_vault_ingest_enabled and self.jamendo_enabled:
            raise ValueError("direct Vault ingest cannot run provider acquisition")
        if self.worker_cgroup_root is not None and (
            not self.worker_cgroup_root.is_absolute() or ".." in self.worker_cgroup_root.parts
        ):
            raise ValueError("worker cgroup root must be an absolute delegated directory")
        if self.heartbeat_seconds * 2 >= self.lease_seconds:
            raise ValueError("worker heartbeat must be less than half the lease")
        if self.retry_max_seconds < self.retry_base_seconds:
            raise ValueError("retry maximum must not be less than retry base")
        if self.jamendo_enabled:
            if self.jamendo_client_id is None or self.jamendo_staging_root is None:
                raise ValueError("Jamendo acquisition requires a client ID and staging root")
            if (
                re.fullmatch(r"[A-Za-z0-9_-]{4,100}", self.jamendo_client_id.get_secret_value())
                is None
            ):
                raise ValueError("Jamendo client ID is invalid")
            if not self.jamendo_staging_root.is_absolute():
                raise ValueError("Jamendo staging root must be absolute")
            staging = self.jamendo_staging_root.resolve(strict=False)
            vault = self.vault_root.resolve(strict=False)
            if staging == vault or staging.is_relative_to(vault):
                raise ValueError("Jamendo staging root must stay outside the Vault")
        if self.discovery_automation_enabled and not self.jamendo_enabled:
            raise ValueError("discovery automation requires the Jamendo provider")
        if self.discovery_automation_enabled and self.max_attempts != 5:
            raise ValueError("discovery automation requires exactly five job attempts")
        if self.discovery_automation_enabled and (
            self.retry_base_seconds != 2.0 or self.retry_max_seconds != 300.0
        ):
            raise ValueError("discovery automation requires the exact bounded retry schedule")
        return self


class StreamSettings(_ExplicitSettings):
    """Validated settings for the isolated authorized streaming process."""

    host: str = "127.0.0.1"
    port: int = Field(default=8788, ge=1, le=65_535)
    auth_signing_secret: SecretStr = Field(repr=False, min_length=32, max_length=4_096)
    auth_issuer: str = Field(default="autplay", min_length=1, max_length=200)
    auth_audience: str = Field(default="autplay-android", min_length=1, max_length=200)

    @field_validator("host")
    @classmethod
    def _validate_host(cls, value: str) -> str:
        if not value or any(character.isspace() for character in value):
            raise ValueError("stream host must be a non-empty host literal")
        return value


def load_api_settings(
    *,
    overrides: Mapping[str, object] | None = None,
    environ: Mapping[str, str] | None = None,
    config_file: Path | None = None,
) -> ApiSettings:
    """Load API settings using the documented explicit precedence."""

    return _load_settings(
        ApiSettings,
        component="api",
        component_env_fields=_API_ENV_FIELDS,
        overrides=overrides,
        environ=environ,
        config_file=config_file,
    )


def load_worker_settings(
    *,
    overrides: Mapping[str, object] | None = None,
    environ: Mapping[str, str] | None = None,
    config_file: Path | None = None,
) -> WorkerSettings:
    """Load CPU-worker settings without reading any API signing secret."""

    return _load_settings(
        WorkerSettings,
        component="worker",
        component_env_fields=_WORKER_ENV_FIELDS,
        overrides=overrides,
        environ=environ,
        config_file=config_file,
    )


def load_stream_settings(
    *,
    overrides: Mapping[str, object] | None = None,
    environ: Mapping[str, str] | None = None,
    config_file: Path | None = None,
) -> StreamSettings:
    """Load stream settings without CPU worker-specific tool configuration."""

    return _load_settings(
        StreamSettings,
        component="stream",
        component_env_fields=_STREAM_ENV_FIELDS,
        overrides=overrides,
        environ=environ,
        config_file=config_file,
    )


def _load_settings[SettingsT: _ExplicitSettings](
    settings_type: type[SettingsT],
    *,
    component: str,
    component_env_fields: Mapping[str, str],
    overrides: Mapping[str, object] | None,
    environ: Mapping[str, str] | None,
    config_file: Path | None,
) -> SettingsT:
    environment = os.environ if environ is None else environ
    explicit = dict(overrides or {})
    selected_file = config_file
    if selected_file is None and (raw_file := environment.get(f"{_ENV_PREFIX}CONFIG_FILE")):
        selected_file = Path(raw_file)

    try:
        document = _read_config_document(selected_file)
        profile_value = explicit.get(
            "profile",
            environment.get(
                f"{_ENV_PREFIX}PROFILE",
                document.get("profile", RuntimeProfile.DEVELOPMENT.value),
            ),
        )
        profile = RuntimeProfile(str(profile_value))
        merged = _config_values(document, component=component, profile=profile)
        env_fields = {**_COMMON_ENV_FIELDS, **component_env_fields}
        _merge_secret_files(
            merged,
            environment=environment,
            env_fields=env_fields,
            config_directory=selected_file.parent if selected_file is not None else None,
            explicit=explicit,
        )
        for field_name, env_suffix in env_fields.items():
            if (value := environment.get(f"{_ENV_PREFIX}{env_suffix}")) is not None:
                merged[field_name] = value
        merged["profile"] = profile
        merged.update(explicit)
        if settings_type is ApiSettings:
            # Accept old API configuration files without loading retired publisher credentials.
            for retired in (
                "wave_push_origin",
                "wave_push_publish_origin",
                "wave_push_publish_token",
                "wave_push_publish_token_file",
            ):
                merged.pop(retired, None)
        if settings_type is ApiSettings and _is_true(merged.get("password_login_enabled")):
            raise SettingsLoadError("password_login_persistence_contract_missing")
        return settings_type.model_validate(merged)
    except SettingsLoadError:
        raise
    except OSError, UnicodeError, ValueError, TypeError, tomllib.TOMLDecodeError:
        raise SettingsLoadError from None


def _read_config_document(path: Path | None) -> dict[str, object]:
    if path is None:
        return {}
    if path.stat().st_size > _MAX_CONFIG_BYTES:
        raise ValueError("configuration file is too large")
    with path.open("rb") as stream:
        document = tomllib.load(stream)
    return dict(document)


def _config_values(
    document: Mapping[str, object],
    *,
    component: str,
    profile: RuntimeProfile,
) -> dict[str, object]:
    allowed_top_level = {"profile", "common", "api", "stream", "worker", "profiles"}
    if set(document) - allowed_top_level:
        raise ValueError("configuration contains unknown top-level keys")
    merged: dict[str, object] = {}
    _merge_table(merged, document.get("common"))
    _merge_table(merged, document.get(component))
    profiles = _require_table(document.get("profiles"), optional=True)
    if profiles is not None:
        profile_table = _require_table(profiles.get(profile.value), optional=True)
        if profile_table is not None:
            _merge_table(merged, profile_table.get("common"))
            _merge_table(merged, profile_table.get(component))
    return merged


def _merge_table(target: dict[str, object], value: object) -> None:
    table = _require_table(value, optional=True)
    if table is not None:
        target.update(table)


def _require_table(
    value: object,
    *,
    optional: bool,
) -> dict[str, object] | None:
    if value is None and optional:
        return None
    if not isinstance(value, dict) or not all(isinstance(key, str) for key in value):
        raise ValueError("configuration section must be a TOML table")
    return value


def _merge_secret_files(
    merged: dict[str, object],
    *,
    environment: Mapping[str, str],
    env_fields: Mapping[str, str],
    config_directory: Path | None,
    explicit: Mapping[str, object],
) -> None:
    for field_name in _SECRET_FIELDS.intersection(env_fields):
        config_file_key = f"{field_name}_file"
        env_suffix = env_fields[field_name]
        if field_name in _FILE_ONLY_SECRET_FIELDS and (
            field_name in explicit
            or field_name in merged
            or f"{_ENV_PREFIX}{env_suffix}" in environment
        ):
            raise ValueError("secret must be supplied through a file")
        if field_name in explicit:
            merged.pop(config_file_key, None)
            continue
        if f"{_ENV_PREFIX}{env_suffix}" in environment:
            merged.pop(config_file_key, None)
            continue
        file_value = environment.get(f"{_ENV_PREFIX}{env_suffix}_FILE")
        if file_value is None and config_file_key in merged:
            raw_config_file = merged.pop(config_file_key)
            if not isinstance(raw_config_file, str):
                raise ValueError("secret file path must be a string")
            secret_path = Path(raw_config_file)
            if not secret_path.is_absolute() and config_directory is not None:
                secret_path = config_directory / secret_path
        elif file_value is not None:
            merged.pop(config_file_key, None)
            secret_path = Path(file_value)
        else:
            continue
        merged[field_name] = _read_secret(secret_path)


def audit_acoustid_keys() -> tuple[SecretStr, SecretStr]:
    """Load only explicitly selected AcoustID files, without requiring a database."""
    data: dict[str, object] = {}
    try:
        _merge_secret_files(
            data,
            environment=os.environ,
            env_fields={k: v for k, v in _WORKER_ENV_FIELDS.items() if k.startswith("acoustid_")},
            config_directory=None,
            explicit={},
        )
        client = str(data.get("acoustid_client_key", ""))
        user = str(data.get("acoustid_user_key", ""))
        if not client or not user or client == user:
            raise ValueError("two different keys required")
        return SecretStr(client), SecretStr(user)
    except ValueError, OSError:
        raise SettingsLoadError() from None


def _read_secret(path: Path) -> str:
    if path.stat().st_size > _MAX_SECRET_BYTES:
        raise ValueError("secret file is too large")
    value = path.read_text(encoding="utf-8")
    if value.endswith("\r\n"):
        value = value[:-2]
    elif value.endswith("\n"):
        value = value[:-1]
    if not value or "\x00" in value:
        raise ValueError("secret file is empty or invalid")
    return value


def _is_true(value: object) -> bool:
    if value is True:
        return True
    return isinstance(value, str) and value.strip().lower() in {"1", "true", "yes", "on"}


def _validate_admin_web_origin(value: str, *, profile: RuntimeProfile) -> None:
    parsed = urlsplit(value)
    if (
        parsed.scheme not in {"http", "https"}
        or parsed.username is not None
        or parsed.password is not None
        or parsed.hostname is None
        or parsed.path not in {"", "/"}
        or parsed.query
        or parsed.fragment
        or value.endswith("/")
    ):
        raise ValueError("admin Web origin must be one canonical origin without a path")
    try:
        port = parsed.port
    except ValueError as error:
        raise ValueError("admin Web origin port is invalid") from error
    host = parsed.hostname
    assert host is not None
    canonical_host = f"[{host}]" if ":" in host else host
    canonical_authority = canonical_host if port is None else f"{canonical_host}:{port}"
    try:
        normalized = ip_address(host).compressed == host and "%" not in host
    except ValueError:
        normalized = _is_std3_ascii_host(host) and not host.endswith(".")
    if (
        not normalized
        or port == 0
        or not host.isascii()
        or value != f"{parsed.scheme}://{canonical_authority}"
    ):
        raise ValueError("admin Web origin host must be normalized ASCII lowercase")
    if parsed.scheme == "http" and (
        profile is RuntimeProfile.PRODUCTION or host not in {"127.0.0.1", "::1"}
    ):
        raise ValueError("cleartext admin Web is limited to non-production literal loopback")
    if parsed.scheme == "https" and port == 443:
        raise ValueError("admin Web origin must omit the default HTTPS port")
    if parsed.scheme == "http" and port == 80:
        raise ValueError("admin Web origin must omit the default HTTP port")


def _normalize_profile_origin(value: str, *, profile: RuntimeProfile) -> str:
    """Return the deterministic pairing origin permitted by the transport contract."""

    try:
        parsed = urlsplit(value)
        port = parsed.port
    except ValueError as error:
        raise ValueError("profile origin is invalid") from error
    scheme = parsed.scheme.lower()
    if (
        scheme not in {"http", "https"}
        or parsed.username is not None
        or parsed.password is not None
        or parsed.hostname is None
        or parsed.path not in {"", "/"}
        or parsed.query
        or parsed.fragment
        or "%" in parsed.netloc
    ):
        raise ValueError("profile origin must be one origin without credentials or a non-root path")

    raw_host = parsed.hostname
    assert raw_host is not None
    try:
        address = ip_address(raw_host)
    except ValueError:
        try:
            host = raw_host.encode("idna").decode("ascii").lower()
        except UnicodeError as error:
            raise ValueError("profile origin host is invalid") from error
        if not _is_std3_ascii_host(host):
            raise ValueError("profile origin host is invalid") from None
        canonical_host = host
    else:
        host = address.compressed.lower()
        canonical_host = f"[{host}]" if address.version == 6 else host

    if scheme == "http" and (
        profile is RuntimeProfile.PRODUCTION or not _is_debug_cleartext_host(host)
    ):
        raise ValueError("cleartext profile origin is limited to non-production trusted LAN")
    if port == (443 if scheme == "https" else 80):
        port = None
    authority = canonical_host if port is None else f"{canonical_host}:{port}"
    return f"{scheme}://{authority}"


def _is_debug_cleartext_host(host: str) -> bool:
    if host == "localhost":
        return True
    try:
        address = ip_address(host)
    except ValueError:
        return False
    if address.is_loopback:
        return True
    return isinstance(address, IPv4Address) and any(
        address in network
        for network in (
            ip_network("10.0.0.0/8"),
            ip_network("172.16.0.0/12"),
            ip_network("192.168.0.0/16"),
        )
    )


def _is_std3_ascii_host(host: str) -> bool:
    """Match Android's IDN.USE_STD3_ASCII_RULES acceptance for DNS hosts."""

    absolute = host.endswith(".")
    value = host[:-1] if absolute else host
    if not value or len(host) > 254 or (not absolute and len(host) > 253):
        return False
    return all(
        1 <= len(label) <= 63
        and re.fullmatch(r"[a-z0-9](?:[a-z0-9-]*[a-z0-9])?", label) is not None
        for label in value.split(".")
    )


__all__ = (
    "ApiSettings",
    "RuntimeProfile",
    "SettingsLoadError",
    "StreamSettings",
    "WorkerSettings",
    "load_api_settings",
    "load_stream_settings",
    "load_worker_settings",
)
