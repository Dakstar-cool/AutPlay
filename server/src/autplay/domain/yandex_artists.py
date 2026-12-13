"""Exact-name suggestions from one public track search, independent of MusicBrainz IDs."""

import re
import unicodedata
from typing import Any
from urllib.parse import parse_qs, urlsplit

from autplay.domain.track_names import display
from autplay.domain.web_artwork import yandex_search_url

_MAX_ARTISTS = 10
_MAX_EXAMPLES = 3
_LINK = re.compile(
    r"(?i)://|\\\\|//|\b(?:www\.|mailto:|data:|file:|javascript:)"
    r"|(?:^|[\s(@])(?:[\w-]+\.)+[a-z]{2,63}(?=[/?#:\s)]|$)"
)


def _label(value: object, limit: int) -> str:
    if (
        not isinstance(value, str)
        or not 1 <= len(value) <= limit
        or any(unicodedata.category(c) in {"Cc", "Cf", "Cs", "Zl", "Zp"} for c in value)
        or _LINK.search(value)
    ):
        return ""
    return display(value)


def artist_query(name: str) -> str:
    """Validate before sending any part of the user input to the provider."""
    query = _label(name, 160)
    if not query:
        raise ValueError("invalid artist name")
    return query


def is_artist_search_url(url: str) -> bool:
    """Allow only the exact serialization of one first-page track search."""
    if not url.startswith("https://api.music.yandex.net/search?text="):
        return False
    try:
        args = parse_qs(urlsplit(url).query, strict_parsing=True, errors="strict", max_num_fields=3)
        return url == yandex_search_url(artist_query(args["text"][0]))
    except ValueError, KeyError:
        return False


def artist_suggestions(query: str, document: dict[str, Any]) -> dict[str, object]:
    """Group by provider ID, never by display name. Titles are examples only."""
    result = document.get("result")
    if not isinstance(result, dict) or result.get("page", 0) != 0:
        raise ValueError("invalid search response")
    # An empty first page contains the search envelope but no tracks section.
    if "tracks" not in result and result.get("page") == 0 and isinstance(result.get("text"), str):
        return {"artists": [], "truncated": False}
    tracks = result.get("tracks")
    if not isinstance(tracks, dict):
        raise ValueError("invalid search response")
    total = tracks.get("total")
    rows = tracks.get("results", [] if total == 0 else None)
    if not isinstance(rows, list) or len(rows) > 100:
        raise ValueError("invalid search page")
    if total is not None and (type(total) is not int or total < len(rows)):
        raise ValueError("invalid search count")
    truncated = total is None or total > len(rows)
    exact = query.casefold()
    names: dict[str, str] = {}
    examples: dict[str, dict[str, str]] = {}
    for row in rows:
        if not isinstance(row, dict):
            continue
        artists = row.get("artists")
        title = _label(row.get("title"), 500)
        if not title or not isinstance(artists, list) or len(artists) > 100:
            continue
        for artist in artists:
            if not isinstance(artist, dict) or artist.get("various"):
                continue
            name = _label(artist.get("name"), 160)
            identity = artist.get("id")
            if (
                name.casefold() != exact
                or type(identity) not in (str, int)
                or not re.fullmatch(r"[1-9][0-9]{0,16}", str(identity))
            ):
                continue
            key = str(identity)
            if key not in names and len(names) >= _MAX_ARTISTS:
                truncated = True
                continue
            names.setdefault(key, name)
            titles = examples.setdefault(key, {})
            if len(titles) < _MAX_EXAMPLES:
                titles.setdefault(title.casefold(), title)
    return {
        "artists": [
            {"id": key, "name": name, "tracks": list(examples[key].values())}
            for key, name in names.items()
        ],
        "truncated": truncated,
    }
