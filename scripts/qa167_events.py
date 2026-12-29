"""Manage optional Vault wakeups with python -m scripts.qa167_events in Sona.

Run without flags for read-only status. Use --install or --remove as the table
owner. The caller of install/remove owns the transaction. Notifications are
lossy hints only: consumers must reconcile pending_audio on startup and timeout.
"""

import argparse
import json
import os
from pathlib import Path

from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session

CHANNEL = "autplay_qa167_vault"
_FUNCTION = "vault.autplay_qa167_notify"
_BODY = f"""
BEGIN
    PERFORM pg_catalog.pg_notify('{CHANNEL}', '');
    RETURN NULL;
END;
"""

# The acquisition bridge can commit the canonical mapping and library state in
# separate transactions. Quality upgrades may replace just the canonical audio.
# Filter before invoking PL/pgSQL on ordinary sync and metadata writes.
_ACTIVE = "NEW.availability_status = 'VAULT' AND NEW.removed_at IS NULL"
_ENTRY = "library.library_entry"
_CANONICAL = "vault.recording_canonical_variant"
_TRIGGERS = {
    "qa167_entry_insert": (_ENTRY, "INSERT", f"WHEN ({_ACTIVE})"),
    "qa167_entry_update": (
        _ENTRY,
        "UPDATE OF availability_status, removed_at, user_track_ref_id",
        f"""WHEN ({_ACTIVE} AND (
            OLD.availability_status IS DISTINCT FROM NEW.availability_status
            OR OLD.removed_at IS NOT NULL
            OR OLD.user_track_ref_id IS DISTINCT FROM NEW.user_track_ref_id))""",
    ),
    "qa167_canonical_insert": (_CANONICAL, "INSERT", ""),
    "qa167_canonical_update": (
        _CANONICAL,
        "UPDATE OF recording_id, audio_variant_id",
        """WHEN (OLD.audio_variant_id IS DISTINCT FROM NEW.audio_variant_id
            OR OLD.recording_id IS DISTINCT FROM NEW.recording_id)""",
    ),
}


def _inventory(session: Session) -> tuple[bool, dict[str, bool]]:
    """Reject name collisions before changing any existing database objects."""
    body = session.scalar(
        text("SELECT prosrc FROM pg_catalog.pg_proc WHERE oid = pg_catalog.to_regprocedure(:fn)"),
        {"fn": f"{_FUNCTION}()"},
    )
    if body is not None and body != _BODY:
        raise RuntimeError("QA167 function name already in use")
    triggers = {}
    for name, (table, _, _) in _TRIGGERS.items():
        row = session.execute(
            text("""
                SELECT tgfoid = pg_catalog.to_regprocedure(:fn) AS ours,
                       tgenabled IN ('O', 'A') AS enabled
                FROM pg_catalog.pg_trigger
                WHERE tgrelid = pg_catalog.to_regclass(:relation) AND tgname = :name
            """),
            {"fn": f"{_FUNCTION}()", "relation": table, "name": name},
        ).one_or_none()
        if row is not None:
            if not row.ours:
                raise RuntimeError("QA167 trigger name already in use")
            triggers[name] = row.enabled
    return body is not None, triggers


def installed(session: Session) -> bool:
    """True only when both arrival paths have active insert and update triggers."""
    exists, triggers = _inventory(session)
    return exists and triggers.keys() == _TRIGGERS.keys() and all(triggers.values())


def _lock(session: Session) -> None:
    session.execute(text("SET LOCAL lock_timeout = '650ms'"))
    session.execute(
        text("SELECT pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtext(:key))"), {"key": CHANNEL}
    )


def install(session: Session) -> None:
    _lock(session)
    exists, triggers = _inventory(session)
    if not exists:
        session.execute(
            text(f"""
            CREATE FUNCTION {_FUNCTION}() RETURNS trigger
            LANGUAGE plpgsql SET search_path = pg_catalog AS $qa167${_BODY}$qa167$
        """)
        )
    for name, (table, event, condition) in _TRIGGERS.items():
        if name not in triggers:
            session.execute(
                text(f"""
                CREATE TRIGGER {name} AFTER {event} ON {table}
                FOR EACH ROW {condition} EXECUTE FUNCTION {_FUNCTION}()
            """)
            )
        elif not triggers[name]:
            session.execute(text(f"ALTER TABLE {table} ENABLE TRIGGER {name}"))


def remove(session: Session) -> None:
    _lock(session)
    exists, triggers = _inventory(session)
    for name in triggers:
        table = _TRIGGERS[name][0]
        session.execute(text(f"DROP TRIGGER {name} ON {table}"))
    if exists:
        session.execute(text(f"DROP FUNCTION {_FUNCTION}() RESTRICT"))


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    actions = parser.add_mutually_exclusive_group()
    actions.add_argument("--install", action="store_true")
    actions.add_argument("--remove", action="store_true")
    args = parser.parse_args(argv)
    url, file = os.getenv("AUTPLAY_DATABASE_URL"), os.getenv("AUTPLAY_DATABASE_URL_FILE")
    if bool(url) == bool(file):
        parser.error("Configure precisely one database URL source")
    try:
        engine = create_engine(
            url or Path(str(file)).read_text().strip(),
            hide_parameters=True,
            connect_args={"connect_timeout": 5},
        )
        try:
            with Session(engine) as session, session.begin():
                if not (args.install or args.remove):
                    session.execute(text("SET TRANSACTION READ ONLY"))
                session.execute(text("SET LOCAL statement_timeout = '5s'"))
                if args.install:
                    install(session)
                elif args.remove:
                    remove(session)
                active = installed(session)
        finally:
            engine.dispose()
    except Exception as error:
        parser.exit(1, f"QA167 events operation failed ({type(error).__name__})\n")
    print(json.dumps({"installed": active, "channel": CHANNEL}))


if __name__ == "__main__":
    main()
