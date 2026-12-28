"""Opt-in public song metadata for missing queue durations. Never fetch previews."""

from __future__ import annotations

import json
import re
import threading
import time
from pathlib import Path
from statistics import median
from typing import Any, TypeGuard

import requests

from .acquisition_policy import MAX_REFERENCE_SECONDS, album_edit_conflict, track_review_reasons
from .http_identity import USER_AGENT
from .matching import normalize, recording_identity
from .models import PlaylistItem
from .orchestrator import PlaylistDownloadError
from .queue_store import make_directory, read_json, write_json
from .recording import TOLERANCE

_MAX_RESPONSE = 1_500_000
_INTERVAL = 3.2
_COMPILATION = re.compile(
    r"\b(?:greatest hits|best of|very best|remaster\w*|singles|collection|collected"
    r"|сборник|лучшие песни|лучшие хиты|top \d+|karaoke|tribute|sped up|slowed)\b",
    re.I,
)


def _identifier(value: object) -> TypeGuard[int]:
    return type(value) is int and 0 < value < 10**18


def choose(item: PlaylistItem, results: list[Any], country: str) -> dict[str, Any]:
    """Never infer credits. Require a clear choice among the earliest matching editions."""
    target = recording_identity(item.artist, item.title)
    eligible: dict[int, tuple[int, int, int, str]] = {}
    for entry in results[:30]:
        if not isinstance(entry, dict) or entry.get("kind") != "song":
            continue
        artist, title, album, date = (
            entry.get(k) for k in ("artistName", "trackName", "collectionName", "releaseDate")
        )
        if not all(isinstance(s, str) and 0 < len(s) <= 500 for s in (artist, title, album, date)):
            continue
        ms = entry.get("trackTimeMillis")
        collection, song = entry.get("collectionId"), entry.get("trackId")
        if (
            not _identifier(collection)
            or not _identifier(song)
            or type(ms) is not int
            or not 10000 <= ms <= MAX_REFERENCE_SECONDS * 1000
            or not re.fullmatch(r"[12][0-9]{3}-[0-9]{2}-[0-9]{2}T[0-9:]+Z", str(date))
            or entry.get("trackExplicitness") == "cleaned"
            or recording_identity(str(artist), str(title)) != target
            or (item.album and normalize(item.album) != normalize(str(album)))
            or (not item.album and _COMPILATION.search(str(album)))
            or album_edit_conflict(album, item.title, item.album)
            or track_review_reasons(ms / 1000, title, album, reference=ms / 1000)
        ):
            continue
        eligible[song] = (int(str(date)[:4]), ms, collection, str(album))
    if not eligible:
        return {"status": "no_match"}
    year = min(v[0] for v in eligible.values())
    first = {k: v for k, v in eligible.items() if v[0] == year}
    named = {k: v for k, v in first.items() if normalize(v[3]) == normalize(item.title)}
    if named:
        first = named
    center = median(v[1] for v in first.values())
    close = {k: v for k, v in first.items() if abs(v[1] - center) <= TOLERANCE * 1000}
    if len(close) * 2 <= len(first) or (
        max(v[1] for v in close.values()) - min(v[1] for v in close.values()) > TOLERANCE * 1000
    ):
        return {"status": "ambiguous"}
    track = min(close, key=lambda k: abs(close[k][1] - center))
    _, duration, release, label = close[track]
    return {
        "status": "matched",
        "duration_ms": duration,
        "album": label,
        "evidence": f"https://music.apple.com/{country}/album/{release}?i={track}",
    }


def lookup(session: requests.Session, item: PlaylistItem) -> dict[str, Any]:
    term = f"{item.artist} {item.title}"
    country = "ru" if re.search(r"[\u0400-\u04ff]", term) else "us"
    if len(term) > 500:
        return {"status": "too_long"}
    try:
        with session.get(
            "https://itunes.apple.com/search",
            params={
                "term": term,
                "country": country,
                "media": "music",
                "entity": "song",
                "limit": "30",
            },
            timeout=(5, 10),
            stream=True,
            allow_redirects=False,
        ) as response:
            if response.status_code in {403, 429}:
                return {"status": "limited"}
            if response.status_code != 200:
                return {"status": "unavailable"}
            body = bytearray()
            for chunk in response.iter_content(32768):
                if len(body) + len(chunk) > _MAX_RESPONSE:
                    return {"status": "unavailable"}
                body.extend(chunk)
            doc = json.loads(body)
            if isinstance(doc, dict) and isinstance(doc.get("results"), list):
                return choose(item, doc["results"], country)
    except (requests.RequestException, ValueError, RecursionError):
        pass
    return {"status": "unavailable"}


def _apply(job: dict[str, Any], result: dict[str, Any]) -> None:
    if result.get("status") == "matched":
        ms = result.get("duration_ms")
        if (
            type(ms) is not int
            or not 10000 <= ms <= MAX_REFERENCE_SECONDS * 1000
            or not re.fullmatch(
                r"https://music\.apple\.com/(?:ru|us)/album/[0-9]{1,18}\?i=[0-9]{1,18}",
                str(result.get("evidence")),
            )
        ):
            raise PlaylistDownloadError("duration_snapshot_invalid")
        job["expected_duration_seconds"] = ms / 1000
    elif result.get("status") not in (
        "ambiguous",
        "no_match",
        "limited",
        "too_long",
        "unavailable",
    ):
        raise PlaylistDownloadError("duration_snapshot_invalid")


def enrich(
    root: Path,
    jobs: dict[str, dict[str, Any]],
    *,
    resume: bool,
    stop: threading.Event | None = None,
) -> None:
    """Called under the queue lock, once per unique identity. Resume is offline."""
    directory = root / "duration-lookup"
    make_directory(directory)
    with requests.Session() as session:
        session.trust_env = False
        session.headers.update({"User-Agent": USER_AGENT, "Accept": "application/json"})
        failures = 0
        next_call = 0.0
        for key, job in jobs.items():
            if job.get("expected_duration_seconds") is not None:
                continue
            path = directory / f"{key}.json"
            if resume or path.exists():
                result = read_json(path, max_bytes=8192)
            else:
                if failures >= 3:
                    result = {"status": "unavailable"}
                else:
                    delay = max(0.0, next_call - time.monotonic())
                    if stop is None:
                        time.sleep(delay)
                    elif stop.wait(delay):
                        raise PlaylistDownloadError("duration_lookup_interrupted")
                    next_call = time.monotonic() + _INTERVAL
                    result = lookup(session, PlaylistItem(**job))
                    status = result["status"]
                    failures = failures + 1 if status == "unavailable" else 0
                    if status == "limited":
                        failures = 3
                write_json(path, result)
            _apply(job, result)
