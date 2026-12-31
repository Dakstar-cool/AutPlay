"""Read artist/title pairs on stdin. Emit only Watcher's bounded public metadata."""

import json
import re
import sys
import time
from typing import Any

from . import preservation_youtube
from .preservation_catalogues import Catalogues

type Row = dict[str, Any]
_PROVIDERS = ("youtube", "soundcloud", "jamendo")
_PRIVATE = re.compile(
    r"(?i)://|www\.|\S+@\S+|\\|(?:^|\s)/|"
    r"(?:bearer\s|(?:client_id|token|secret|password|signature|api[_-]?key)\s*[:=])"
)
_LIMIT = 128 * 1024


def _label(value: Any) -> bool:
    return (
        isinstance(value, str)
        and 0 < len(value) <= 300
        and bool(value.strip())
        and value.isprintable()
        and not _PRIVATE.search(value)
    )


def collect(provider: str, queries: list[Row]) -> Row:
    if provider not in _PROVIDERS or not isinstance(queries, list) or not 1 <= len(queries) <= 30:
        raise ValueError("invalid_batch")
    pairs: dict[tuple[str, str], Row] = {}
    for item in queries:
        if (
            not isinstance(item, dict)
            or item.keys() != {"artist", "title"}
            or not all(_label(v) for v in item.values())
        ):
            raise ValueError("invalid_query")
        artist, title = item["artist"].strip(), item["title"].strip()
        pairs.setdefault((artist.casefold(), title.casefold()), {"artist": artist, "title": title})
    catalogues = Catalogues()
    pages: list[Row] = []
    failures = 0
    for pair in pairs.values():
        if failures >= 3:
            pages.append({**pair, "error": "unavailable"})
            continue
        if pages:
            time.sleep(1)
        try:
            if provider == "youtube":
                rows = preservation_youtube.search(pair["artist"], pair["title"])
            else:
                rows = catalogues.search(provider, pair["artist"] + " " + pair["title"])
            results = [
                row
                for row in rows
                if _label(row.get("title")) and _label(row.get("artist") or row.get("channel"))
            ]
            pages.append({**pair, "results": results})
            failures = 0
        except Exception:
            # Never include transport errors, client settings or queries in diagnostics.
            pages.append({**pair, "error": "unavailable"})
            failures += 1
    return {"schema": "watcher-loader-v1", "provider": provider, "queries": pages}


def main() -> int:
    if len(sys.argv) != 2:
        return 2
    try:
        data = sys.stdin.buffer.read(_LIMIT + 1)
        if len(data) > _LIMIT:
            return 2
        response = collect(sys.argv[1], json.loads(data.decode("utf-8")))
    except (ValueError, RecursionError):
        return 2
    sys.stdout.buffer.write(json.dumps(response, ensure_ascii=False).encode("utf-8"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
