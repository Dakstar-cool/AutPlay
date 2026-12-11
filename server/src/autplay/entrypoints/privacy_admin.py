"""Explicit local operator commands for independent deletion evidence and bounded purge."""

import argparse
import json
from collections.abc import Sequence

from sqlalchemy import Engine, text
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from autplay.adapters.filesystem.deletion_ledger import FilesystemDeletionLedger
from autplay.adapters.postgresql.readiness import PostgreSQLReadinessProbe
from autplay.adapters.postgresql.runtime_database import create_runtime_engine
from autplay.application.account_recovery import database_now
from autplay.domain.privacy_deletion import DeletionEvidenceError
from autplay.entrypoints.privacy_deletion import (
    build_deletion_ledger,
    build_privacy_deletion_service,
)
from autplay.runtime.settings import SettingsLoadError, load_worker_settings


def _prepare_installer_ledger(engine: Engine, ledger: FilesystemDeletionLedger) -> None:
    # Called before migrate. Any pre-existing schema or public relation makes this an
    # existing installation, even if its users were subsequently removed.
    with Session(engine) as session, session.begin():
        session.execute(text("SELECT pg_advisory_xact_lock(hashtext('installer-privacy-ledger'))"))
        if not ledger.path.exists():
            empty = session.scalar(
                text("""
                SELECT NOT EXISTS (
                    SELECT 1 FROM pg_namespace
                    WHERE nspname <> 'public' AND nspname <> 'information_schema'
                      AND left(nspname, 3) <> 'pg_'
                ) AND NOT EXISTS (
                    SELECT 1 FROM pg_class WHERE relnamespace = to_regnamespace('public')
                )
            """)
            )
            if not empty:
                raise DeletionEvidenceError()
            ledger.initialize(coverage_started_at=database_now(session))
        # read() verifies the deletion and request chains, including signed coverage.
        ledger.read()


def main(arguments: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="autplay-privacy-admin")
    parser.add_argument(
        "command",
        choices=("initialize-ledger", "prepare-installer-ledger", "restore-guard", "purge-due"),
    )
    parser.add_argument("--limit", type=int, default=10)
    args = parser.parse_args(arguments)
    result: dict[str, bool | int]
    try:
        settings = load_worker_settings()
        ledger = build_deletion_ledger(settings)
        if ledger is None:
            raise DeletionEvidenceError()
        engine = create_runtime_engine(settings)
        try:
            if args.command == "prepare-installer-ledger":
                _prepare_installer_ledger(engine, ledger)
                print('{"ready":true}')
                return 0
            if not PostgreSQLReadinessProbe(engine).check().ready:
                raise DeletionEvidenceError()
            if args.command == "initialize-ledger":
                # Offline cutover: old acceptors must already be stopped. The same
                # PostgreSQL clock defines their freshness window and this boundary.
                with Session(engine) as session, session.begin():
                    coverage_started_at = database_now(session)
                ledger.initialize(coverage_started_at=coverage_started_at)
                result = {"initialized": True}
            else:
                service = build_privacy_deletion_service(settings, engine)
                if service is None:
                    raise DeletionEvidenceError()
                result = {"reapplied": service.restore_guard()}
                if args.command == "purge-due":
                    result["purged"] = service.run_due(args.limit)
        finally:
            engine.dispose()
    except DeletionEvidenceError, SettingsLoadError, SQLAlchemyError, ValueError:
        print('{"error":"privacy_deletion_unavailable"}')
        return 2
    print(json.dumps(result, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
