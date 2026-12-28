"""Reusable, auditable normalization before provider lookup and queue deduplication."""

from __future__ import annotations

import json
import math
import re
import unicodedata
from dataclasses import asdict, replace
from pathlib import Path
from typing import Any

from .acquisition_policy import MAX_REFERENCE_SECONDS
from .models import PlaylistItem

_TYPOGRAPHY = str.maketrans(
    {
        "\u2018": "'",
        "\u2019": "'",
        "\u201c": '"',
        "\u201d": '"',
        "\u00ab": '"',
        "\u00bb": '"',
        "\u2013": "-",
        "\u2014": "-",
    }
)


def normalize_text(value: str) -> str:
    """Normalize presentation only; never guess truncated words or recording versions."""
    value = unicodedata.normalize("NFKC", value).translate(_TYPOGRAPHY)
    value = "".join(character for character in value if unicodedata.category(character) != "Cf")
    return " ".join(value.split())


def normalize_artist(value: str) -> str:
    """Treat a spaced vs./versus credit as collaboration, preserving every artist."""
    return re.sub(r"\s+(?:vs\.?|versus)\s+", ", ", normalize_text(value), flags=re.I)


_CYRILLIC = re.compile(r"[\u0400-\u04ff]")
_LATIN = re.compile(r"[A-Za-z]")
_TO_CYRILLIC = str.maketrans(
    "ABCEHKMOPTXYaceopxy",
    "\u0410\u0412\u0421\u0415\u041d\u041a\u041c\u041e\u0420\u0422\u0425\u0423"
    "\u0430\u0441\u0435\u043e\u0440\u0445\u0443",
)


def normalize_query(value: str) -> str:
    """Repair contextual OCR confusables for search only, never persisted identity."""
    value = normalize_text(value)
    cyrillic_context = len(_CYRILLIC.findall(value)) > len(_LATIN.findall(value))

    def repair(match: re.Match[str]) -> str:
        word = match.group()
        mixed = bool(_CYRILLIC.search(word) and _LATIN.search(word))
        if mixed or (cyrillic_context and len(word) <= 3):
            converted = word.translate(_TO_CYRILLIC)
            if not _LATIN.search(converted):
                return converted
        return word

    return re.sub(r"[^\W\d_]+", repair, value).strip(" ,;")


def search_variants(item: PlaylistItem) -> tuple[PlaylistItem, ...]:
    """Bound discovery to two queries; incomplete suffixes are only search hints."""
    first = replace(item, artist=normalize_query(item.artist), title=normalize_query(item.title))
    artist = first.artist.split(",", 1)[0].strip()
    title = re.sub(r"\s*[\[(][^\])]*$", "", first.title).strip()
    title = re.sub(r"[\u2026\u2039\u203a]+$", "", title).strip()
    second = replace(first, artist=artist, title=title)
    return (first,) if second == first or not title else (first, second)


def _identity(artist: str, title: str) -> tuple[str, str]:
    return normalize_artist(artist).casefold(), normalize_text(title).casefold()


def _checked_text(value: Any) -> str:
    if not isinstance(value, str) or not value.strip() or len(value) > 4000:
        raise ValueError
    if re.search(r"[\r\n\t\x00]", value) or not normalize_text(value):
        raise ValueError
    return value


def _duration_index(entries: list[Any]) -> dict[tuple[str, str], dict[str, Any]]:
    """Only explicit, reviewed aliases may share a duration. Never rewrite their credits."""
    index: dict[tuple[str, str], dict[str, Any]] = {}
    for entry in entries:
        if not isinstance(entry, dict):
            raise ValueError
        seconds = entry["duration_seconds"]
        if type(seconds) not in (int, float) or not 0 < seconds <= MAX_REFERENCE_SECONDS:
            raise ValueError
        _checked_text(entry["evidence"])
        aliases = entry.get("aliases", [])
        if not isinstance(aliases, list) or len(aliases) > 32:
            raise ValueError
        for name in [entry, *aliases]:
            if not isinstance(name, dict):
                raise ValueError
            key = _identity(_checked_text(name["artist"]), _checked_text(name["title"]))
            if key in index and index[key] != entry:
                raise ValueError
            index[key] = entry
    return index


def _read_catalog(
    path: Path | None,
) -> tuple[dict[tuple[str, str], dict[str, Any]], dict[tuple[str, str], dict[str, Any]]]:
    """Read a local reviewed correction catalog; reject conflicts and unbounded data."""
    if path is None:
        return {}, {}
    try:
        with path.open("rb") as handle:
            payload = handle.read(2 * 1024 * 1024 + 1)
        if len(payload) > 2 * 1024 * 1024:
            raise ValueError
        document = json.loads(payload)
        entries = document.get("corrections", [] if "duration_references" in document else None)
        references = document.get("duration_references", [])
        if (
            document.get("schema_version") != 1
            or not isinstance(entries, list)
            or not isinstance(references, list)
            or len(entries) + len(references) > 10000
        ):
            raise ValueError
        durations = _duration_index(references)
        if len(entries) + len(durations) > 10000:
            raise ValueError
        result: dict[tuple[str, str], dict[str, Any]] = {}
        for entry in entries:
            if not isinstance(entry, dict):
                raise ValueError
            for field in ("source_artist", "source_title", "artist", "title", "evidence"):
                _checked_text(entry.get(field))
            duration = entry.get("duration_seconds")
            if duration is not None and (
                type(duration) not in {int, float} or not math.isfinite(duration) or duration <= 0
            ):
                raise ValueError
            ref = durations.get(_identity(entry["artist"], entry["title"]))
            if ref and duration is not None and ref["duration_seconds"] != duration:
                raise ValueError
            key = _identity(entry["source_artist"], entry["source_title"])
            if key in result and result[key] != entry:
                raise ValueError
            result[key] = entry
        return result, durations
    except (OSError, ValueError, KeyError, TypeError, AttributeError, OverflowError) as error:
        raise ValueError("normalization_catalog_invalid") from error


def load_catalog(path: Path | None) -> dict[tuple[str, str], dict[str, Any]]:
    """Return spelling corrections after validating the entire catalog."""
    return _read_catalog(path)[0]


def normalize_items(
    rows: tuple[PlaylistItem, ...], *, catalog_path: Path | None = None
) -> tuple[tuple[PlaylistItem, ...], list[dict[str, Any]]]:
    catalog, durations = _read_catalog(catalog_path)
    normalized, changes = [], []
    for item in rows:
        if item.error_code:
            normalized.append(item)
            continue
        current = replace(
            item,
            artist=normalize_artist(item.artist),
            title=normalize_text(item.title),
            album=normalize_text(item.album) if item.album else None,
        )
        correction = catalog.get(_identity(current.artist, current.title))
        if correction:
            current = replace(
                current,
                artist=normalize_artist(correction["artist"]),
                title=normalize_text(correction["title"]),
                expected_duration_seconds=correction.get("duration_seconds")
                or item.expected_duration_seconds,
            )
        reference = None
        if current.expected_duration_seconds is None:
            reference = durations.get(_identity(current.artist, current.title))
        if reference:
            current = replace(current, expected_duration_seconds=reference["duration_seconds"])
        if not current.artist or not current.title:
            current = replace(current, error_code="import.identity_missing")
        if current != item:
            changes.append(
                {
                    "row_number": item.row_number,
                    "original": asdict(item),
                    "normalized": asdict(current),
                    "evidence": correction["evidence"] if correction else "typography-v1",
                    **({"duration_evidence": reference["evidence"]} if reference else {}),
                }
            )
        normalized.append(current)
    return tuple(normalized), changes
