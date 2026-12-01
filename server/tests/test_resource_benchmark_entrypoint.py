"""Exercise the actual module entry point before any non-benchmark connection is opened."""

import json
import os
import subprocess
import sys

import pytest
from autplay.entrypoints.resource_benchmark_topology import (
    BenchmarkTopologyError,
    require_benchmark_topology,
)
from autplay.runtime.settings import ApiSettings, WorkerSettings


@pytest.mark.parametrize("role", ["api", "worker"])
def test_direct_vault_mode_cannot_open_an_admitted_stack(role: str) -> None:
    url = "postgresql+psycopg://user:fixture-only@127.0.0.1:1/autplay_bench_0123456789abcdef"
    settings = (
        ApiSettings.model_validate(
            {
                "database_url": url,
                "auth_signing_secret": "synthetic-benchmark-only-signing-value",
                "public_access_source_hmac_secret": "synthetic-benchmark-only-source-value",
                "direct_vault_upload_enabled": True,
            }
        )
        if role == "api"
        else WorkerSettings.model_validate(
            {"database_url": url, "direct_vault_ingest_enabled": True}
        )
    )
    with pytest.raises(BenchmarkTopologyError, match="benchmark_direct_vault_incompatible"):
        require_benchmark_topology(settings, {"AUTPLAY_BENCH_ISOLATED_STACK": "1"})


@pytest.mark.parametrize("role", ["api", "stream", "music"])
def test_benchmark_roles_deny_the_normal_database_without_traceback(role: str) -> None:
    env = {name: value for name, value in os.environ.items() if not name.startswith("AUTPLAY_")}
    env.update(
        AUTPLAY_DATABASE_URL="postgresql+psycopg://user:fixture-only@127.0.0.1:1/autplay",
        AUTPLAY_AUTH_SIGNING_SECRET="synthetic-benchmark-only-signing-value",
        AUTPLAY_PUBLIC_ACCESS_SOURCE_HMAC_SECRET="synthetic-benchmark-only-source-value",
        AUTPLAY_BENCH_ISOLATED_STACK="1",
    )
    command = [sys.executable, "-m", "autplay.entrypoints.resource_benchmark", role]
    if role == "music":
        command.append("--once")
    result = subprocess.run(command, env=env, capture_output=True, check=False, timeout=30)
    assert result.returncode == 2
    assert json.loads(result.stderr) == {
        "event": "benchmark_database_required",
        "service": f"benchmark-{role}",
    }
    assert not result.stdout
