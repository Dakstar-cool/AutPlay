"""Read-only preflight shared by the isolated HTTP and worker compositions."""

import os
import re
from collections.abc import Mapping
from uuid import UUID

from sqlalchemy import make_url, text
from sqlalchemy.exc import SQLAlchemyError

from autplay.adapters.postgresql.readiness import EXPECTED_MIGRATION_HEAD
from autplay.adapters.postgresql.runtime_database import RuntimeSettings, create_runtime_engine
from autplay.runtime.settings import ApiSettings, WorkerSettings


class BenchmarkTopologyError(ValueError):
    """Report stable diagnostics without exposing database URLs or credentials."""


def require_benchmark_topology(
    settings: RuntimeSettings, environment: Mapping[str, str] | None = None
) -> None:
    """Check current connection, public identity and the two preconfigured policies read-only."""
    values = os.environ if environment is None else environment
    if values.get("AUTPLAY_BENCH_ISOLATED_STACK") != "1":
        raise BenchmarkTopologyError("benchmark_isolation_required")
    database = make_url(settings.database_url.get_secret_value()).database
    if database is None or re.fullmatch(r"autplay_bench_[a-f0-9]{16,32}", database) is None:
        raise BenchmarkTopologyError("benchmark_database_required")
    if (isinstance(settings, ApiSettings) and settings.direct_vault_upload_enabled) or (
        isinstance(settings, WorkerSettings) and settings.direct_vault_ingest_enabled
    ):
        raise BenchmarkTopologyError("benchmark_direct_vault_incompatible")
    raw_id = values.get("AUTPLAY_BENCH_SERVER_INSTANCE_ID", "")
    try:
        identifier = UUID(raw_id)
    except ValueError:
        raise BenchmarkTopologyError("benchmark_identity_invalid") from None
    epoch = values.get("AUTPLAY_BENCH_IDENTITY_EPOCH", "")
    if str(identifier) != raw_id or not re.fullmatch(r"[1-9][0-9]{0,15}", epoch):
        raise BenchmarkTopologyError("benchmark_identity_invalid")
    environment_sha = values.get("AUTPLAY_BENCH_ENVIRONMENT_SHA256", "")
    workload_sha = values.get("AUTPLAY_BENCH_WORKLOAD_SHA256", "")
    if not all(re.fullmatch(r"[a-f0-9]{64}", digest) for digest in (environment_sha, workload_sha)):
        raise BenchmarkTopologyError("benchmark_recipe_digest_invalid")

    engine = create_runtime_engine(settings)
    try:
        with engine.begin() as connection:
            connection.exec_driver_sql("SET TRANSACTION READ ONLY")
            verified = connection.scalar(
                text(
                    """
                    SELECT EXISTS (
                      SELECT 1 FROM account.server_instance s
                      JOIN account.internal_io_policy i
                        ON i.server_instance_id=s.server_instance_id
                        AND i.identity_epoch=s.identity_epoch
                      CROSS JOIN account.resource_quota_policy q
                      WHERE current_database()=:database AND s.server_instance_id=:identifier
                        AND s.identity_epoch=:epoch AND i.singleton_id=1 AND q.singleton_id=1
                        AND (SELECT count(*)=1 AND min(version_num)=:head FROM alembic_version)
                        AND i.workload_version=3 AND i.active_limit BETWEEN 1 AND i.measured_ceiling
                        AND i.environment_sha256=:environment_sha
                        AND i.workload_sha256=:workload_sha
                        AND i.initialized_at IS NOT NULL AND i.report_sha256 ~ '^[0-9a-f]{64}$'
                        AND q.global_playbacks BETWEEN 1 AND q.playback_ceiling
                        AND q.global_transfers BETWEEN 1 AND q.transfer_ceiling
                        AND q.playback_ceiling <= i.playback_ceiling
                        AND q.transfer_ceiling <= i.transfer_ceiling
                    )
                    """
                ),
                {
                    "database": database,
                    "head": EXPECTED_MIGRATION_HEAD,
                    "identifier": identifier,
                    "epoch": int(epoch),
                    "environment_sha": environment_sha,
                    "workload_sha": workload_sha,
                },
            )
    except SQLAlchemyError:
        raise BenchmarkTopologyError("benchmark_database_unavailable") from None
    finally:
        engine.dispose()
    if verified is not True:
        raise BenchmarkTopologyError("benchmark_identity_or_policy_mismatch")
