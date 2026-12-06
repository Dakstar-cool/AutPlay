"""Inspect popular-release sources without a database connection or audio download."""

from __future__ import annotations

import argparse
import json
import sys
from collections.abc import Sequence
from datetime import UTC, datetime
from pathlib import Path

from autplay.application.popular_releases import read_release_settings, scan_document, scan_releases


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--check-config", action="store_true")
    options = parser.parse_args(argv)
    try:
        settings = read_release_settings(options.config)
        if options.check_config:
            print(
                json.dumps(
                    {
                        "valid": True,
                        "sources": settings.policy.sources,
                        "auto_download": settings.auto_download,
                    }
                )
            )
            return 0
        today = datetime.now(UTC).date()
        scan = scan_releases(settings, today)
        print(json.dumps(scan_document(scan, settings.policy, today), ensure_ascii=False))
        return 0 if scan.tracks else 1
    except OSError, ValueError, TypeError, KeyError:
        print('{"error":"release_configuration_or_source_invalid"}', file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
