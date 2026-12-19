"""Verify the opt-in measurement guard against a real named, disposable database."""

from uuid import uuid4

import psycopg
import pytest
from autplay.entrypoints.resource_benchmark_topology import (
    BenchmarkTopologyError,
    require_benchmark_topology,
)
from autplay.runtime.settings import WorkerSettings
from psycopg import sql

from .conftest import DatabaseHarness


def test_only_matching_named_database_and_configured_v3_policy_can_start(
    database_harness: DatabaseHarness, database_name: str, internal_io_budget: None
) -> None:
    name = "autplay_bench_" + uuid4().hex
    url = database_harness.root_url.set(database=name)
    settings = WorkerSettings.model_validate(
        {"database_url": url.render_as_string(hide_password=False)}
    )
    with database_harness.connect(autocommit=True) as admin:
        admin.execute(
            sql.SQL("CREATE DATABASE {} TEMPLATE {}").format(
                sql.Identifier(name), sql.Identifier(database_name)
            )
        )
        try:
            dsn = url.set(drivername="postgresql").render_as_string(hide_password=False)
            with psycopg.connect(dsn) as db:
                row = db.execute(
                    "SELECT server_instance_id,identity_epoch,environment_sha256,workload_sha256 "
                    "FROM account.internal_io_policy WHERE singleton_id=1"
                ).fetchone()
                assert row is not None
                values = {
                    "AUTPLAY_BENCH_ISOLATED_STACK": "1",
                    "AUTPLAY_BENCH_SERVER_INSTANCE_ID": str(row[0]),
                    "AUTPLAY_BENCH_IDENTITY_EPOCH": str(row[1]),
                    "AUTPLAY_BENCH_ENVIRONMENT_SHA256": row[2],
                    "AUTPLAY_BENCH_WORKLOAD_SHA256": row[3],
                }
                with pytest.raises(BenchmarkTopologyError, match="identity_or_policy_mismatch"):
                    require_benchmark_topology(settings, values)
                db.execute("UPDATE account.internal_io_policy SET workload_version=3")
            require_benchmark_topology(settings, values)
            for field, wrong in {
                "AUTPLAY_BENCH_SERVER_INSTANCE_ID": str(uuid4()),
                "AUTPLAY_BENCH_IDENTITY_EPOCH": "2",
                "AUTPLAY_BENCH_ENVIRONMENT_SHA256": "f" * 64,
                "AUTPLAY_BENCH_WORKLOAD_SHA256": "d" * 64,
            }.items():
                with pytest.raises(BenchmarkTopologyError, match="identity_or_policy_mismatch"):
                    require_benchmark_topology(settings, {**values, field: wrong})
            for statement in (
                "INSERT INTO alembic_version(version_num) VALUES ('unexpected_branch')",
                "DELETE FROM alembic_version WHERE version_num!='unexpected_branch'",
                "DELETE FROM alembic_version",
            ):
                with psycopg.connect(dsn) as db:
                    db.execute(statement)
                with pytest.raises(BenchmarkTopologyError, match="identity_or_policy_mismatch"):
                    require_benchmark_topology(settings, values)
        finally:
            admin.execute(sql.SQL("DROP DATABASE {} WITH (FORCE)").format(sql.Identifier(name)))
