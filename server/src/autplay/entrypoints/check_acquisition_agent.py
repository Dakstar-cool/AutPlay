"""Verify the deployed agent from the candidate API image before switching traffic."""

import argparse
import json
import os
from pathlib import Path
from uuid import UUID

from autplay.application.acquisition_control import DIRECT_HTTP_SOURCES, AcquisitionControlService

ROLLOUT_SOURCES = ("hitmo", "soundcloud", "jamendo", "yt_dlp", "bandcamp")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path)
    parser.add_argument("--require-yandex", action="store_true")
    parser.add_argument("--require-search-bar", action="store_true")
    parser.add_argument("--require-round-robin", action="store_true")
    parser.add_argument(
        "--require-source", choices=DIRECT_HTTP_SOURCES, action="append", default=[]
    )
    args = parser.parse_args(argv)
    configured = os.environ.get("AUTPLAY_CATALOGUE_ACQUISITION_CONTROL_ROOT")
    root = args.root or (Path(configured) if configured else None)
    if not root or not root.is_absolute() or root.is_symlink() or root.is_junction():
        parser.error("an absolute agent control directory is required")
    status = AcquisitionControlService.catalogue_status(root)
    required = (*ROLLOUT_SOURCES, "yandex") if args.require_yandex else ROLLOUT_SOURCES
    required = (*required, *dict.fromkeys(args.require_source))
    missing = [key for key in required if key not in status.sources]
    raw_owner = os.environ.get("AUTPLAY_CATALOGUE_ACQUISITION_OWNER_ID", "")
    try:
        owner = UUID(raw_owner)
    except ValueError:
        owner = None
    unauthorized = [
        key for key in required if key in status.sources and key not in status.authorized_sources
    ]
    capabilities = list(status.missing)
    if not status.shared_supported:
        capabilities.append("shared_acquisition_version")
    if args.require_search_bar and not status.search_bar:
        capabilities.append("search_bar_version")
    if args.require_round_robin and status.source_order != "round-robin":
        capabilities.append("round-robin")
    ready = (
        status.shared_ready
        and owner is not None
        and not missing
        and not unauthorized
        and not capabilities
    )
    print(
        json.dumps(
            {
                "ready": ready,
                "search_bar": status.search_bar,
                "source_order": status.source_order,
                "sources": status.sources,
                "missing_capabilities": capabilities,
                "missing_sources": missing,
                "owner_configured": owner is not None,
                "authorized_sources": status.authorized_sources,
                "declared_sources": status.declared_sources,
                "direct_http_sources": status.direct_http_sources,
                "unauthorized_sources": unauthorized,
            }
        )
    )
    return 0 if ready else 1


if __name__ == "__main__":
    raise SystemExit(main())
