"""The optional worker cannot resume restored owner jobs before the deletion gate."""

import json
from pathlib import Path

import pytest
from autplay.adapters.postgresql.readiness import EXPECTED_MIGRATION_HEAD, PostgreSQLReadinessProbe
from autplay.domain.privacy_deletion import DeletionEvidenceError
from autplay.runtime.settings import WorkerSettings
from pydantic import SecretStr
from sqlalchemy import Engine, create_engine, text
from test_devices import _runner

from autplay_gpu import entrypoint
from autplay_gpu.devices import NvidiaSmiInventory


@pytest.mark.parametrize("arguments", [["--once"], ["--serve-sona-shadow"], ["--playlist-themes"]])
def test_missing_ledger_blocks_gpu_composition(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
    arguments: list[str],
) -> None:
    selected = NvidiaSmiInventory(runner=_runner).select("auto")
    monkeypatch.setattr(NvidiaSmiInventory, "select", lambda self, selector: selected)
    settings = WorkerSettings(
        database_url=SecretStr("postgresql+psycopg://fixture:secret@127.0.0.1:1/autplay"),
        privacy_ledger_path=tmp_path / "missing.sqlite3",
        privacy_ledger_key=SecretStr("fixture-privacy-key-at-least-32-bytes"),
        privacy_ledger_key_id="v1",
    )
    monkeypatch.setattr(entrypoint, "load_worker_settings", lambda: settings)

    def forbidden(*args: object, **kwargs: object) -> None:
        pytest.fail("GPU job handlers constructed before deletion evidence was verified")

    monkeypatch.setattr(PostgreSQLReadinessProbe, "check", forbidden)
    assert entrypoint.main(arguments) == 3
    assert "deletion_evidence_unavailable" in capsys.readouterr().err
    assert settings.privacy_ledger_path is not None
    assert not settings.privacy_ledger_path.exists()


@pytest.mark.parametrize("arguments", [["--once"], ["--serve-sona-shadow"], ["--playlist-themes"]])
def test_missing_consent_ledger_blocks_gpu_before_readiness_and_handlers(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
    arguments: list[str],
) -> None:
    selected = NvidiaSmiInventory(runner=_runner).select("auto")
    monkeypatch.setattr(NvidiaSmiInventory, "select", lambda self, selector: selected)
    settings = WorkerSettings(
        database_url=SecretStr("postgresql+psycopg://fixture:secret@127.0.0.1:1/autplay"),
        training_consent_ledger_path=tmp_path / "missing-consent.sqlite3",
        training_consent_ledger_key=SecretStr("fixture-consent-key-at-least-32-bytes"),
        training_consent_ledger_key_id="v1",
    )
    monkeypatch.setattr(entrypoint, "load_worker_settings", lambda: settings)

    def forbidden(*args: object, **kwargs: object) -> None:
        pytest.fail("GPU readiness/handlers reached before consent evidence")

    monkeypatch.setattr(PostgreSQLReadinessProbe, "check", forbidden)
    assert entrypoint.main(arguments) == 3
    assert "training_consent_evidence_unavailable" in capsys.readouterr().err
    assert settings.training_consent_ledger_path is not None
    assert not settings.training_consent_ledger_path.exists()


@pytest.fixture
def worker_db(monkeypatch: pytest.MonkeyPatch) -> Engine:
    selected = NvidiaSmiInventory(runner=_runner).select("auto")
    monkeypatch.setattr(NvidiaSmiInventory, "select", lambda self, selector: selected)
    settings = WorkerSettings(
        database_url=SecretStr("postgresql+psycopg://fixture:secret@127.0.0.1:1/autplay")
    )
    engine = create_engine("sqlite://")
    with engine.begin() as connection:
        connection.execute(text("CREATE TABLE alembic_version (version_num TEXT)"))
    monkeypatch.setattr(entrypoint, "load_worker_settings", lambda: settings)
    monkeypatch.setattr(entrypoint, "create_runtime_engine", lambda settings: engine)
    return engine


@pytest.mark.parametrize(
    "arguments",
    [[], ["--check-readiness"], ["--once"], ["--serve-sona-shadow"], ["--playlist-themes"]],
)
def test_stale_worker_stops_before_restore_locks(
    worker_db: Engine,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
    arguments: list[str],
) -> None:
    with worker_db.begin() as connection:
        connection.execute(text("INSERT INTO alembic_version VALUES ('0089_account_music_reset')"))

    def forbidden(*args: object) -> None:
        pytest.fail("A worker with an incompatible schema attempted restore reconciliation")

    monkeypatch.setattr(entrypoint, "enforce_privacy_restore_guard", forbidden)
    assert entrypoint.main(arguments) == 3
    captured = capsys.readouterr()
    assert not captured.out
    assert json.loads(captured.err)["event"] == "database_migration_mismatch"


@pytest.mark.parametrize("blocked", [False, True])
def test_matching_schema_still_requires_restore_guard(
    worker_db: Engine,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
    blocked: bool,
) -> None:
    with worker_db.begin() as connection:
        connection.execute(
            text("INSERT INTO alembic_version VALUES (:head)"), {"head": EXPECTED_MIGRATION_HEAD}
        )
    calls = []

    def restore(settings: WorkerSettings, engine: Engine) -> None:
        calls.append(engine)
        if blocked:
            raise DeletionEvidenceError()

    monkeypatch.setattr(entrypoint, "enforce_privacy_restore_guard", restore)
    assert entrypoint.main(["--check-readiness"]) == (3 if blocked else 0)
    assert calls == [worker_db]
    captured = capsys.readouterr()
    if blocked:
        assert not captured.out
        assert json.loads(captured.err)["event"] == "deletion_evidence_unavailable"
    else:
        assert json.loads(captured.out)["status"] == "infrastructure_ready"
