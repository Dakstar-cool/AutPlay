"""Explicit admitted HTTP services for a disposable joint resource measurement stack."""

from __future__ import annotations

import argparse
import json
import sys
from collections.abc import Sequence
from contextlib import ExitStack

import uvicorn

from autplay.adapters.postgresql.runtime_database import create_runtime_engine
from autplay.domain.vault import VaultLimits
from autplay.entrypoints.resource_benchmark_topology import (
    BenchmarkTopologyError,
    require_benchmark_topology,
)
from autplay.runtime.logging import configure_json_logging
from autplay.runtime.resource_io_transport import ResourceIoH11Protocol
from autplay.runtime.settings import (
    ApiSettings,
    SettingsLoadError,
    StreamSettings,
    load_api_settings,
    load_stream_settings,
)


def _run_http(settings: ApiSettings | StreamSettings) -> int:
    from autplay.entrypoints.resource_composition import ResourceIoRuntime

    require_benchmark_topology(settings)
    component = "api" if isinstance(settings, ApiSettings) else "stream"
    configure_json_logging(service=f"autplay-benchmark-{component}", level=settings.log_level)
    runtime = ResourceIoRuntime(settings)
    with ExitStack() as stack:
        if isinstance(settings, ApiSettings):
            from autplay.entrypoints.api import create_app

            app = create_app(settings, resource_runtime=runtime)
        else:
            from autplay.entrypoints.composition import (
                build_stream_auth_service,
                build_stream_lookup,
            )
            from autplay.entrypoints.resource_stream_http import ProcessStreamGateway
            from autplay.entrypoints.stream import create_stream_app

            engine = create_runtime_engine(settings)
            stack.callback(engine.dispose)
            gateway = ProcessStreamGateway(
                runtime.coordinator,
                root=settings.vault_root,
                limits=VaultLimits(
                    max_object_bytes=settings.vault_max_object_bytes,
                    max_chunk_bytes=settings.vault_max_chunk_bytes,
                    io_block_bytes=settings.vault_stream_block_bytes,
                ),
            )
            app = create_stream_app(
                settings,
                lookup=build_stream_lookup(engine),
                auth_service=build_stream_auth_service(settings, engine),
                resource_runtime=runtime,
                process_gateway=gateway,
            )
        uvicorn.run(
            app,
            http=ResourceIoH11Protocol,
            host=settings.host,
            port=settings.port,
            access_log=False,
            date_header=True,
            limit_concurrency=32,
            log_config=None,
            proxy_headers=False,
            server_header=False,
            timeout_graceful_shutdown=10,
            timeout_keep_alive=5,
            workers=1,
        )
    return 0


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    roles = parser.add_subparsers(dest="role", required=True)
    roles.add_parser("api")
    roles.add_parser("stream")
    roles.add_parser("music").add_argument("--once", action="store_true")
    args = parser.parse_args(argv)
    try:
        if args.role == "music":
            from autplay.entrypoints.resource_benchmark_music import run_music

            return run_music(once=args.once)
        return _run_http(load_api_settings() if args.role == "api" else load_stream_settings())
    except (SettingsLoadError, BenchmarkTopologyError) as error:
        code = error.code if isinstance(error, SettingsLoadError) else str(error)
        sys.stderr.write(json.dumps({"event": code, "service": f"benchmark-{args.role}"}) + "\n")
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
