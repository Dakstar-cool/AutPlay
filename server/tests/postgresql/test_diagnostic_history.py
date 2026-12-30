"""Persistence, retention and multi-process delivery rules for admin diagnostics."""

from __future__ import annotations

from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from datetime import UTC, datetime
from uuid import uuid4

import pytest
from autplay.adapters.postgresql import diagnostic_history as history
from autplay.runtime.api_diagnostics import REASONS, STAGES
from autplay.runtime.diagnostic_history import NETWORK_REASONS, DiagnosticFilter, DiagnosticSample
from sqlalchemy import Engine, create_engine, text
from sqlalchemy.exc import IntegrityError

from .conftest import DatabaseHarness

_MINUTE = int(datetime(2026, 1, 2, 0, 2, tzinfo=UTC).timestamp()) // 60
_API = DiagnosticSample(_MINUTE, "api", "complete", "expired", 403, "1.1.10", 2, 12, 340)
_PHONE = DiagnosticSample(_MINUTE, "android", "login", "dns", 0, "1.1.9", 1, 0, 0)


@pytest.fixture
def engine(database_url: str, monkeypatch: pytest.MonkeyPatch) -> Iterator[Engine]:
    monkeypatch.setattr(history, "_now", lambda _: _MINUTE * 60 + 30)
    db = create_engine(database_url)
    try:
        yield db
    finally:
        db.dispose()


def test_history_report_groups_filters_and_utc_days(engine: Engine) -> None:
    store = history.PostgresDiagnosticStore(engine)
    delivery = uuid4()
    samples = (
        _API,
        replace(_API, count=3, last_second=26, max_ms=40),
        replace(_API, minute=_MINUTE - 3, last_second=55, max_ms=510),
        replace(_API, minute=_MINUTE - 5, stage="refresh", reason="auth", status=401),
        replace(_API, stage="login", reason="login_probe"),
        replace(_API, status=200, reason="ok", count=100),
        replace(_API, minute=_MINUTE - 8 * 1440, version="1.1.8"),
    )
    assert store.append(samples, flush_id=delivery)
    assert store.append(samples, flush_id=delivery)
    assert store.append((_PHONE,), batch_id=delivery)
    report = store.report(DiagnosticFilter())
    assert (report.total, report.errors, report.groups) == (112, 10, 5)
    assert report.daily == (("2026-01-01", 4, 4), ("2026-01-02", 108, 6))
    assert report.rows[0] == replace(_API, count=7, last_second=26, max_ms=510)
    assert store.recent() == (report.rows[0], _PHONE)
    failures = store.report(DiagnosticFilter(reason="errors"))
    assert (failures.total, failures.errors, failures.groups) == (10, 10, 3)
    assert failures.daily == (("2026-01-01", 4, 4), ("2026-01-02", 6, 6))
    assert {row.reason for row in failures.rows} == {"expired", "auth", "dns"}
    assert store.report(DiagnosticFilter(reason="errors", stage="login")).rows == (_PHONE,)
    assert store.report(DiagnosticFilter(reason="login_probe")).total == 2
    assert store.report(DiagnosticFilter(days=30)).total == 114
    selected = store.report(
        DiagnosticFilter(source="android", stage="login", reason="dns", version="1.1.9")
    )
    assert selected.rows == (_PHONE,)
    assert (selected.total, selected.errors, selected.groups) == (1, 1, 1)
    assert selected.versions == ("1.1.10", "1.1.9")


def test_all_runtime_labels_fit_the_schema(engine: Engine) -> None:
    store = history.PostgresDiagnosticStore(engine)
    assert store.append(tuple(replace(_API, reason=reason) for reason in REASONS))
    assert store.append(tuple(replace(_API, stage=stage) for stage in STAGES))
    assert store.append(
        tuple(replace(_PHONE, reason=reason) for reason in NETWORK_REASONS),
        batch_id=uuid4(),
    )
    rows = store.report(DiagnosticFilter()).rows
    assert {row.stage for row in rows} == STAGES
    assert {row.reason for row in rows if row.source == "api"} == REASONS
    assert {row.reason for row in rows if row.source == "android"} == NETWORK_REASONS


def test_shared_retries_and_atomic_android_limit(engine: Engine) -> None:
    store = history.PostgresDiagnosticStore(engine)
    delivery = uuid4()
    with engine.begin() as connection:
        connection.execute(
            text(
                "INSERT INTO audit.diagnostic_batch "
                "SELECT 'android', gen_random_uuid(), :second FROM generate_series(1,119)"
            ),
            {"second": _MINUTE * 60},
        )

    def retry(_: int) -> bool:
        return history.PostgresDiagnosticStore(engine).append((_PHONE,), batch_id=delivery)

    with ThreadPoolExecutor(max_workers=4) as pool:
        assert all(pool.map(retry, range(4)))
    assert not store.append((_PHONE,), batch_id=uuid4())
    assert store.append((_API,), flush_id=uuid4())
    assert store.report(DiagnosticFilter()).total == 3


def test_row_and_version_bounds_do_not_truncate_totals(engine: Engine) -> None:
    store = history.PostgresDiagnosticStore(engine)
    versions = tuple(replace(_API, version=f"1.0.{i}") for i in range(128))
    assert store.append(versions)
    report = store.report(DiagnosticFilter())
    assert report.total == 256 and report.groups == 17
    assert report.rows[0].version == "unknown" and report.rows[0].count == 224
    assert store.append(tuple(replace(_API, minute=_MINUTE - 1, status=i) for i in range(400, 528)))
    report = store.report(DiagnosticFilter())
    assert len(report.rows) == 100 and report.groups == 145
    assert report.errors == report.total == 512
    assert not store.append((_API, replace(_API, minute=_MINUTE - 1, status=599)))
    assert store.report(DiagnosticFilter()).total == report.total


def test_failed_batch_neither_counts_nor_consumes_receipt(engine: Engine) -> None:
    store = history.PostgresDiagnosticStore(engine)
    delivery = uuid4()
    for bad in (
        replace(_PHONE, version="1.01.9"),
        replace(_PHONE, stage="unexpected"),
        replace(_PHONE, reason="unexpected"),
        replace(_PHONE, reason="errors"),
        replace(_PHONE, status=403),
    ):
        with pytest.raises(IntegrityError):
            store.append((_PHONE, bad), batch_id=delivery)
    assert store.append((_PHONE,), batch_id=delivery)
    assert store.report(DiagnosticFilter()).rows == (_PHONE,)


def test_purge_and_expired_receipt_reuse(engine: Engine, monkeypatch: pytest.MonkeyPatch) -> None:
    store = history.PostgresDiagnosticStore(engine)
    delivery = uuid4()
    assert store.append((_PHONE,), batch_id=delivery)
    assert store.append((_API,), flush_id=delivery)
    monkeypatch.setattr(history, "_now", lambda _: _MINUTE * 60 + 31 + 3600)
    assert store.append((_API,), flush_id=delivery)
    store.purge()
    assert store.append((_PHONE,), batch_id=delivery)
    assert store.report(DiagnosticFilter()).total == 5
    monkeypatch.setattr(history, "_now", lambda _: _MINUTE * 60 + 31 + 7 * 86400)
    store.purge()
    with engine.connect() as connection:
        assert connection.scalar(text("SELECT count(*) FROM audit.diagnostic_batch")) == 0
    monkeypatch.setattr(history, "_now", lambda _: _MINUTE * 60 + 30 * 86400)
    assert store.report(DiagnosticFilter(days=30)).total == 0
    store.purge()
    with engine.connect() as connection:
        assert connection.scalar(text("SELECT count(*) FROM audit.diagnostic_minute")) == 0


def test_diagnostic_upgrade_and_rollback(
    database_harness: DatabaseHarness, database_name: str
) -> None:
    database_harness.downgrade(database_name, "0099_portable_kinds")
    with database_harness.connect(database_name) as connection:
        assert connection.execute(
            "SELECT to_regclass('audit.diagnostic_minute'),to_regclass('audit.diagnostic_batch')"
        ).fetchone() == (None, None)
    database_harness.upgrade(database_name, "0100_diagnostic_history")
    with database_harness.connect(database_name) as connection:
        assert connection.execute("SELECT count(*) FROM audit.diagnostic_minute").fetchone() == (0,)
        assert connection.execute("SELECT count(*) FROM audit.diagnostic_batch").fetchone() == (0,)
