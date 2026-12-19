"""Alembic environment for the AutPlay PostgreSQL schema."""

from __future__ import annotations

import os
from logging.config import fileConfig
from pathlib import Path

from alembic import context
from alembic.runtime.environment import NameFilterParentNames
from autplay.adapters.postgresql.metadata import metadata
from sqlalchemy import Connection, engine_from_config, pool

config = context.config

if config.config_file_name is not None and config.attributes.get("configure_logger", True):
    fileConfig(config.config_file_name)

REFERENCE_SCHEMAS = frozenset(
    {
        "account",
        "audit",
        "catalog",
        "discovery",
        "identity",
        "importing",
        "jobs",
        "library",
        "ml",
        "playlist",
        "social",
        "sync",
        "vault",
        "wave",
    }
)

target_metadata = metadata

_P09_AUTOGENERATE_EXCLUDED = {
    "bootstrap_session",
    "bootstrap_snapshot_item",
    "user_interaction_event",
    "sync_event",
    "room",
    "member",
    "invitation",
    "queue_entry",
    "command",
    "preflight",
    "timing_report",
    "server_instance",
    "enrollment_invitation",
    "enrollment_exchange_receipt",
    "session_rotation_receipt",
    "profile_lifecycle_command",
    "web_session_invitation",
    "web_login_challenge",
    "web_session",
    "web_session_rotation_evidence",
    "web_terminal_receipt",
    "web_login_rate_window",
}


def _include_object(
    object_: object,
    name: str | None,
    type_: str,
    reflected: bool,
    compare_to: object | None,
) -> bool:
    """P09 physical runtime DDL is additive and audited by dedicated integration tests."""
    del reflected, compare_to
    if type_ == "table":
        return name not in _P09_AUTOGENERATE_EXCLUDED
    table = getattr(object_, "table", None)
    return getattr(table, "name", None) not in _P09_AUTOGENERATE_EXCLUDED


def _database_url() -> str:
    """Return the explicitly supplied disposable/deployment database URL."""
    url = os.getenv("AUTPLAY_DATABASE_URL") or os.getenv("AUTPLAY_TEST_DATABASE_URL")
    url_file = os.getenv("AUTPLAY_DATABASE_URL_FILE")
    if url and url_file:
        raise RuntimeError("database URL value and file are mutually exclusive")
    if url_file:
        try:
            payload = Path(url_file).read_bytes()
        except OSError as error:
            raise RuntimeError("database URL file is unavailable") from error
        if not payload or len(payload) > 4096 or b"\x00" in payload:
            raise RuntimeError("database URL file is invalid")
        try:
            url = payload.decode("utf-8").strip()
        except UnicodeDecodeError as error:
            raise RuntimeError("database URL file is invalid") from error
        if not url or "\n" in url or "\r" in url:
            raise RuntimeError("database URL file is invalid")
    if not url:
        message = (
            "AUTPLAY_DATABASE_URL, AUTPLAY_DATABASE_URL_FILE or "
            "AUTPLAY_TEST_DATABASE_URL is required; "
            "no database URL is stored in alembic.ini"
        )
        raise RuntimeError(message)
    return url


def _include_name(
    name: str | None,
    type_: str,
    parent_names: NameFilterParentNames,
) -> bool:
    """Limit reflection to the accepted product data schemas."""
    if type_ == "schema":
        return name in REFERENCE_SCHEMAS
    schema_name = parent_names.get("schema_name")
    if schema_name is not None and schema_name not in REFERENCE_SCHEMAS:
        return False
    if type_ == "table":
        qualified_name = parent_names.get("schema_qualified_table_name")
        return qualified_name in target_metadata.tables
    return True


def _configure(connection: Connection | None, *, url: str | None = None) -> None:
    context.configure(
        connection=connection,
        url=url,
        literal_binds=url is not None,
        dialect_opts={"paramstyle": "named"} if url is not None else None,
        target_metadata=target_metadata,
        include_schemas=True,
        include_name=_include_name,
        compare_type=True,
        compare_server_default=True,
        version_table_schema=None,
        include_object=_include_object,
    )


def run_migrations_offline() -> None:
    """Render migrations without creating an Engine."""
    _configure(None, url=_database_url())
    with context.begin_transaction():
        context.run_migrations()


def run_migrations_online() -> None:
    """Apply migrations through a short-lived SQLAlchemy Engine."""
    section = config.get_section(config.config_ini_section, {})
    section["sqlalchemy.url"] = _database_url()
    connectable = engine_from_config(
        section,
        prefix="sqlalchemy.",
        poolclass=pool.NullPool,
    )
    with connectable.connect() as connection:
        _configure(connection)
        with context.begin_transaction():
            context.run_migrations()


if context.is_offline_mode():
    run_migrations_offline()
else:
    run_migrations_online()
