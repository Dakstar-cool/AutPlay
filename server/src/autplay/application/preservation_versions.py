"""Compare edition evidence independently of the right to store the bytes."""

import re
import unicodedata
from collections import defaultdict
from typing import Any

_FIELDS = (
    "artist",
    "title",
    "version",
    "edition_id",
    "recording_id",
    "release_id",
    "isrc",
    "year",
    "tracklist",
    "track_number",
    "duration_ms",
    "fingerprint",
    "sha256",
)


def _normal(value: Any) -> Any:
    if isinstance(value, str):
        return " ".join(unicodedata.normalize("NFKC", value).casefold().split())
    if isinstance(value, list):
        return [_normal(item) for item in value]
    return value


def version_candidates(entries: dict[str, dict[str, Any]]) -> dict[str, list[str]]:
    """Find comparison links only. Bound common titles to avoid quadratic reports."""
    groups: dict[tuple[str, str], list[str]] = defaultdict(list)
    keys: dict[str, list[tuple[str, str]]] = {}
    for event in sorted(entries):
        track = entries[event]
        keys[event] = [
            (field, _normal(track[field]))
            for field in ("title", "isrc", "recording_id", "fingerprint")
            if track.get(field)
        ]
        if track.get("acoustic_algorithm") and track.get("acoustic_hash"):
            keys[event].append((track["acoustic_algorithm"], track["acoustic_hash"]))
        for key in keys[event]:
            if len(groups[key]) < 9:
                groups[key].append(event)
    return {
        event: sorted({item for key in fields for item in groups[key]} - {event})[:8]
        for event, fields in keys.items()
    }


def compare_versions(expected: dict[str, Any], actual: dict[str, Any]) -> list[str]:
    """Return conflicts, retaining even a single disagreement despite a matched hash."""
    conflicts = [
        field
        for field in _FIELDS
        if expected.get(field)
        and actual.get(field)
        and _normal(expected[field]) != _normal(actual[field])
    ]
    # A track title may carry a version marker even where there is no version tag.
    label = _normal(expected.get("version", ""))
    evidence = _normal(actual.get("title", "") + " " + actual.get("version", ""))
    for first, second in (
        (r"\bexplicit\b", r"\bclean\b"),
        (r"\balbum (version|edit)\b", r"\bradio (version|edit)\b"),
        (r"\boriginal (mix|version)\b", r"\bremix\b"),
        (r"\boriginal (master|version)\b", r"\bremaster(ed)?\b"),
        (r"\boriginal (recording|version)\b", r"\bre[- ]?record(ing|ed)\b"),
    ):
        if (re.search(first, label) and re.search(second, evidence)) or (
            re.search(second, label) and re.search(first, evidence)
        ):
            if "version" not in conflicts:
                conflicts.append("version")
            break
    tracklist = expected.get("tracklist")
    number = expected.get("track_number")
    if (
        tracklist
        and (
            not number
            or number > len(tracklist)
            or _normal(tracklist[number - 1]) != _normal(expected.get("title"))
        )
        and "tracklist" not in conflicts
    ):
        conflicts.append("tracklist")
    return conflicts
