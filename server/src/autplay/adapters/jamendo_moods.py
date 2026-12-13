"""Optional MTG-Jamendo mood/theme index for acquired Jamendo track IDs."""

import csv
import logging
import os
from functools import lru_cache
from pathlib import Path

_TAGS = {
    "calm": "calm",
    "relaxing": "calm",
    "meditative": "calm",
    "energetic": "energy",
    "running": "running",
    "sport": "energy",
}


@lru_cache(maxsize=1)
def _load(path: Path, modified_ns: int) -> dict[str, tuple[str, ...]]:
    del modified_ns
    index = {}
    with path.open(encoding="utf-8-sig", newline="") as stream:
        rows = csv.reader(stream, delimiter="\t")
        if next(rows, []) != ["TRACK_ID", "ARTIST_ID", "ALBUM_ID", "PATH", "DURATION", "TAGS"]:
            raise ValueError("invalid MTG-Jamendo header")
        for row in rows:
            if len(row) < 6 or not row[0].startswith("track_"):
                continue
            identity = row[0].removeprefix("track_")
            if identity.isascii() and identity.isdigit():
                index[identity.lstrip("0") or "0"] = tuple(
                    sorted(
                        {
                            _TAGS[tag[13:]]
                            for tag in row[5:]
                            if tag.startswith("mood/theme---") and tag[13:] in _TAGS
                        }
                    )
                )
    return index


def jamendo_moods(track_id: str) -> tuple[str, ...] | None:
    track_id = track_id.removeprefix("track:")
    configured = os.environ.get("AUTPLAY_MTG_JAMENDO_MOOD_TSV")
    if not configured or not track_id.isascii() or not track_id.isdigit():
        return None
    path = Path(configured)
    try:
        return _load(path, path.stat().st_mtime_ns).get(track_id.lstrip("0") or "0", ())
    except OSError, UnicodeError, csv.Error, ValueError:
        logging.getLogger(__name__).warning("mtg_jamendo_mood_index_unavailable")
        return None
