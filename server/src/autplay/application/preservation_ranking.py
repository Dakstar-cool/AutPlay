"""Compare recording and edition evidence before considering an upload timestamp."""

import re
import unicodedata
from collections.abc import Iterable
from datetime import UTC, date, datetime, time
from typing import Any

from autplay.adapters.preservation_search import YOUTUBE_UPLOAD, public_link

type Document = dict[str, Any]
_MAX = datetime.max.replace(tzinfo=UTC)
_STRENGTH = ("fingerprint", "recording_id", "isrc", "metadata", "uncertain", "conflict")
_CONTEXT = ("artist", "title", "version", "created_at", "published_at", "release_date")
_EDITS = re.compile(
    r"\b(explicit|clean|remaster(?:ed)?|remix|re[- ]?record(?:ing|ed)|cover|live|acoustic|"
    r"radio (?:edit|version)|album (?:edit|version)|karaoke|instrumental|sped up|slowed|"
    r"перезапись|ремикс|ремастер|кавер)\b"
)


def _normal(value: str | None) -> str:
    return " ".join(unicodedata.normalize("NFKC", value or "").casefold().split())


def identity(track: Document) -> tuple[str, str]:
    return (track.get("provider") or track.get("source", "library")).lower(), str(
        track.get("provider_object_id") or track.get("object_id") or track["event"]
    )


def upload_window(raw: str) -> tuple[datetime, datetime] | None:
    """A date alone is a whole calendar day. Never invent a midnight upload."""
    if not raw:
        return None
    try:
        if len(raw) == 10:
            day = date.fromisoformat(raw)
            return datetime.combine(day, time.min, UTC), datetime.combine(day, time.max, UTC)
        stamp = datetime.fromisoformat(raw)
        if stamp.tzinfo:
            point = stamp.astimezone(UTC)
            return point, point
    except ValueError, TypeError, OverflowError:
        pass
    return None


def _match(track: Document, candidate: Document) -> str:
    # Provider-local IDs are not globally comparable. Only stable recording
    # identifiers and same-algorithm acoustic evidence cross this boundary.
    same = set()
    for key in ("recording_id", "isrc", "release_id", "version"):
        if key == "recording_id" and track.get("source") == "upload":
            # Device uploads carry an internal Sona UUID, not a MusicBrainz ID.
            continue
        left, right = track.get(key), candidate.get(key)
        if left and right:
            if _normal(left) != _normal(right):
                return "conflict"
            same.add(key)
    if (
        track.get("acoustic_algorithm")
        and track.get("acoustic_algorithm") == candidate.get("acoustic_algorithm")
        and track.get("acoustic_hash")
        and candidate.get("acoustic_hash")
    ):
        if track["acoustic_hash"] != candidate["acoustic_hash"]:
            return "conflict"
        same.add("fingerprint")
    if (
        track.get("duration_ms")
        and candidate.get("duration_ms")
        and abs(track["duration_ms"] - candidate["duration_ms"]) > 2000
    ):
        return "conflict"
    artist = _normal(track.get("artist", ""))
    title = _normal(track.get("title", ""))
    other = _normal(candidate.get("title", ""))
    other = re.sub(r"\s*[\[(]official (?:audio|video|music video)[\])]$", "", other)
    credited = _normal(candidate.get("artist") or candidate.get("channel", "")).removesuffix(
        " - topic"
    )
    for delimiter in (" - ", " \u2013 ", " \u2014 "):
        if artist and other.startswith(artist + delimiter):
            other = other.removeprefix(artist + delimiter)
            if not candidate.get("artist"):
                credited = artist
            break
    labels = set(_EDITS.findall(title + " " + _normal(track.get("version", ""))))
    observed = set(_EDITS.findall(other + " " + _normal(candidate.get("version", ""))))
    if observed - labels:
        return "conflict"
    if candidate.get("artist") and artist and credited != artist:
        return "conflict"
    if not title or title != other or labels - observed:
        return "uncertain"
    for evidence in _STRENGTH[:3]:
        if evidence in same:
            return evidence
    if _normal(track.get("version")) and not _normal(candidate.get("version")):
        return "uncertain"
    if not artist or artist != credited:
        return "uncertain"
    return "metadata"


def _contradictory(rows: list[Document]) -> bool:
    """Compare reports of one provider object, including facts missing from the reference."""
    for field in ("artist", "title", "version", "isrc", "recording_id", "release_id"):
        if len({value for row in rows if (value := _normal(row.get(field)))}) > 1:
            return True
    durations = [row["duration_ms"] for row in rows if row.get("duration_ms")]
    if durations and max(durations) - min(durations) > 2000:
        return True
    prints: dict[str, str] = {}
    for row in rows:
        algorithm, digest = row.get("acoustic_algorithm"), row.get("acoustic_hash")
        if algorithm and digest and prints.setdefault(algorithm, digest) != digest:
            return True
    return False


def rank_origins(track: Document, candidates: Iterable[Document], errors: list[str]) -> Document:
    """Select only unambiguous uploads. Other dates are for display only."""
    matches: dict[tuple[str, str], Document] = {}
    evidence: dict[tuple[str, str], list[Document]] = {}
    for raw in candidates:
        source, object_id = identity(raw)
        evidence.setdefault((source, object_id), []).append(raw)
        match = _match(track, raw)
        uploaded_at = raw.get("uploaded_at") or ""
        basis = raw.get("upload_basis")
        context_fields = (*_CONTEXT, "displayed_at") if source == "soundcloud" else _CONTEXT
        item: Document = dict(
            **{k: raw.get(k) or "" for k in context_fields},
            uploaded_at=uploaded_at,
            upload_basis=(
                basis if source == "youtube" and uploaded_at and basis == YOUTUBE_UPLOAD else ""
            ),
            source=source,
            object_id=object_id,
            official=raw.get("official") is True,
            link=public_link(source, object_id),
            match=match,
            selected=False,
        )
        previous = matches.get((source, object_id))
        if previous:
            left, right = upload_window(previous["uploaded_at"]), upload_window(item["uploaded_at"])
            if "conflict" in (previous["match"], match) or (
                left and right and (left[1] < right[0] or right[1] < left[0])
            ):
                previous["match"] = "conflict"
                continue
            # Keep provenance paired with the chosen precision, even when a
            # library entry and a provider report describe the same video.
            if left and (
                not right
                or (left == right and previous["upload_basis"])
                or (left != right and left[0] == left[1])
            ):
                item["uploaded_at"] = previous["uploaded_at"]
                item["upload_basis"] = previous["upload_basis"]
            if _STRENGTH.index(previous["match"]) < _STRENGTH.index(match):
                item["match"] = previous["match"]
            for field in context_fields:
                item[field] = item[field] or previous[field]
        matches[(source, object_id)] = item
    for key, reports in evidence.items():
        if len(reports) > 1 and _contradictory(reports):
            matches[key]["match"] = "conflict"

    def order(item: Document) -> tuple[Any, ...]:
        start = (upload_window(item["uploaded_at"]) or (_MAX, _MAX))[0]
        return (
            item["match"] in ("conflict", "uncertain"),
            start,
            _STRENGTH.index(item["match"]),
            not item["official"],
            item["source"],
            item["object_id"],
        )

    rows = sorted(matches.values(), key=order)
    dated = [
        (item, window)
        for item in rows
        if item["match"] not in ("conflict", "uncertain")
        and (window := upload_window(item["uploaded_at"])) is not None
    ]
    status = "empty"
    if dated:
        first, (_, end) = dated[0]
        if len(dated) > 1 and dated[1][1][0] <= end:
            status = "tie"
        else:
            status = "earliest"
            first["selected"] = True
    elif rows:
        status = (
            "conflict"
            if all(item["match"] in ("uncertain", "conflict") for item in rows)
            else "undated"
        )
    return {"candidates": rows[:20], "status": status, "errors": sorted(set(errors))}
