"""A fresh LAN install may create evidence before migration. Restarts require its history."""

from pathlib import Path

import pytest
from autplay.adapters.filesystem.deletion_ledger import FilesystemDeletionLedger
from autplay.domain.privacy_deletion import DeletionEvidenceError
from autplay.entrypoints.privacy_admin import _prepare_installer_ledger
from sqlalchemy import create_engine, text

from .conftest import DatabaseHarness


def test_installer_creates_once_and_rejects_lost_or_wrong_evidence(
    database_harness: DatabaseHarness, tmp_path: Path
) -> None:
    name = database_harness.create_database()
    engine = create_engine(database_harness.database_url(name))
    ledger = FilesystemDeletionLedger(tmp_path / "deletion.sqlite3", b"k" * 32, "installer-v1")
    try:
        _prepare_installer_ledger(engine, ledger)
        coverage = ledger.request_coverage_started_at()
        with engine.begin() as connection:
            connection.execute(text("CREATE SCHEMA account"))
        _prepare_installer_ledger(engine, ledger)
        assert ledger.request_coverage_started_at() == coverage
        with pytest.raises(DeletionEvidenceError):
            _prepare_installer_ledger(
                engine, FilesystemDeletionLedger(ledger.path, b"z" * 32, "installer-v1")
            )
        ledger.path.unlink()
        with pytest.raises(DeletionEvidenceError):
            _prepare_installer_ledger(engine, ledger)
        assert not ledger.path.exists()
    finally:
        engine.dispose()
        database_harness.drop_database(name)
