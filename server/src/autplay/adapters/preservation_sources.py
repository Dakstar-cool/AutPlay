"""Sources provide evidence only. Acquisition grants come from a separate operator-owned file."""

import hashlib
import json
import re
import threading
import time
from collections.abc import Callable, Iterable, Iterator
from datetime import date
from email.utils import parsedate_to_datetime
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit
from urllib.request import Request, urlopen
from uuid import UUID
from xml.etree import ElementTree

MAX_BYTES = 1_048_576
_MUSICBRAINZ_LOCK = threading.Lock()
_next_musicbrainz_request = 0.0
NEWS = "https://www.theguardian.com/music/rss"
# Dates describe the evidence, not a claim that a historical restriction remains in force.
_GAGA = "https://www.thefader.com/2019/01/11/lady-gaga-r-kelly-do-what-u-want-deleted"
_ARCHIVE = (
    (
        "gaga-dwuw-track-2019",
        "track",
        "Lady Gaga feat. R. Kelly",
        "Do What U Want",
        "2013 ARTPOP recording",
        "Spotify and iTunes",
        "2019-01-11",
        "Artist withdrew the collaboration.",
        _GAGA,
    ),
    (
        "gaga-dwuw-ep-2019",
        "album",
        "Lady Gaga",
        "Do What U Want",
        "remix EP",
        "digital services",
        "2019-01-11",
        "The remix EP was withdrawn alongside the single.",
        _GAGA,
    ),
    (
        "young-spotify-2022",
        "catalog",
        "Neil Young",
        "Artist catalogue",
        "Spotify catalogue",
        "Spotify",
        "2024-03-13",
        "Withdrawn in 2022. Return announced in March 2024.",
        "https://www.theguardian.com/music/2024/mar/13/neil-young-to-return-music-to-spotify-as-he-attacks-disinformation-across-streaming-services",
    ),
    (
        "pogues-radio1-2020",
        "track",
        "The Pogues feat. Kirsty MacColl",
        "Fairytale of New York",
        "1987 original",
        "UK BBC Radio 1",
        "2020-11-19",
        "The station selected an edited version for its 2020 broadcasts.",
        "https://www.theguardian.com/music/2020/nov/19/fairytale-of-new-york-pogues-censored-radio-1-radio-2",
    ),
    (
        "lizzo-grrrls-2022",
        "track",
        "Lizzo",
        "Grrrls",
        "initial June 2022 recording",
        "digital single",
        "2022-08-01",
        "Artist issued a revised vocal after the first release.",
        "https://time.com/6202642/beyonce-lizzo-lyrics-ableist-changed/",
    ),
    (
        "mb-65601948-c476-4c47-9424-fada811ac114",
        "album",
        "Kanye West",
        "Nah Nah Nah",
        "2020 digital single",
        "US iTunes",
        "2021-08-07",
        "Original digital single withdrawn from streaming and download.",
        "https://musicbrainz.org/release/65601948-c476-4c47-9424-fada811ac114",
    ),
    (
        "mb-790bb9c1-dda3-483d-b5bb-06181c77d91f",
        "album",
        "Lady Gaga",
        "ARTPOP",
        "original explicit digital album",
        "digital stores",
        "2019-02-08",
        "The replacement edition omits Do What U Want.",
        "https://musicbrainz.org/release/790bb9c1-dda3-483d-b5bb-06181c77d91f",
    ),
    (
        "prince-sexy-mf-streaming-edit",
        "track",
        "Prince and The New Power Generation",
        "Sexy M.F.",
        "original album intro",
        "reported streaming album edition",
        "",
        "Listeners report that the compilation edit replaced the album version.",
        "https://community.metabrainz.org/t/how-best-to-handle-different-versions-of-albums-on-deezer-spotify-itunes/744894",
    ),
    (
        "kakao-spotify-2021",
        "catalog",
        "Various Artists",
        "Kakao M distributed repertoire",
        "March 2021 catalogue",
        "Spotify global service",
        "2021-03-11",
        "Global licence expired. Distribution agreement subsequently renewed.",
        "https://en.yna.co.kr/view/AEN20210311003200320",
    ),
)


def archive() -> Iterator[dict[str, Any]]:
    for event, kind, artist, title, version, scope, when, reason, url in _ARCHIVE:
        row: dict[str, Any] = dict(
            event=event,
            kind=kind,
            artist=artist,
            title=title,
            version=version,
            scope=scope,
            date=when,
            reason=reason,
            url=url,
            confidence="review" if event.startswith("prince-") else "confirmed",
            status="historical",
        )
        if event == "mb-65601948-c476-4c47-9424-fada811ac114":
            row["tracks"] = [
                dict(
                    event="nah-nah-nah-2020-original",
                    artist=artist,
                    title=title,
                    version="original 2020 digital single",
                )
            ]
        yield row


def https(url: object) -> str:
    if not isinstance(url, str) or len(url) > 2048:
        raise ValueError("invalid_source_url")
    parsed = urlsplit(url)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password:
        raise ValueError("invalid_source_url")
    return url


def _unique_fields(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate_source_field")
    return result


def read_document(path: Path) -> object:
    with path.open("rb") as stream:
        value = stream.read(MAX_BYTES + 1)
    if len(value) > MAX_BYTES:
        raise ValueError("source_too_large")
    return json.loads(value, object_pairs_hook=_unique_fields)


class IncompleteResponse(ValueError):
    """A partial snapshot must never displace the previously validated one."""


def fetch(url: str) -> bytes:
    # Retry scheduling is persisted by the monitor, not multiplied by local retries.
    request = Request(
        https(url),
        headers={"User-Agent": "AutPlay-MPW/2.0 (https://github.com/Dakstar-cool/AutPlay)"},
    )
    with urlopen(request, timeout=8) as response:
        https(response.geturl())
        data: bytes = response.read(MAX_BYTES + 1)
        if len(data) > MAX_BYTES:
            raise ValueError("source_too_large")
        length = response.getheader("Content-Length")
        if response.status != 200 or (length is not None and int(length) != len(data)):
            raise IncompleteResponse
        return data


def news(url: str = NEWS) -> Iterator[dict[str, Any]]:
    data = fetch(url)
    if b"<!DOCTYPE" in data.upper() or b"<!ENTITY" in data.upper():
        raise ValueError("invalid_news_xml")
    channel = ElementTree.fromstring(data).find("./channel")
    if channel is None:
        raise IncompleteResponse
    for item in channel.findall("item")[:100]:
        headline = (item.findtext("title") or "").strip()
        link = item.findtext("link") or ""
        if not re.search(
            r"\b(pull(?:s|ed)?|remov(?:e|es|ed)|ban(?:ned|s)?|censor\w*|withdraw\w*|"
            r"chang\w* lyrics)\b",
            headline,
            re.I,
        ):
            continue
        https(link)
        published = item.findtext("pubDate")
        key = hashlib.sha256(link.encode()).hexdigest()
        yield dict(
            event="news-" + key,
            kind="lead",
            artist="",
            title=headline[:450],
            version="",
            scope="press report",
            date=parsedate_to_datetime(published).date().isoformat() if published else "",
            reason="Report requires corroboration.",
            url=link,
            confidence="review",
            status="reported",
        )


def wait_musicbrainz_slot() -> None:
    """Share the process-local request budget with optional recording searches."""
    global _next_musicbrainz_request
    with _MUSICBRAINZ_LOCK:
        delay = _next_musicbrainz_request - time.monotonic()
        if delay > 0:
            time.sleep(delay)
        _next_musicbrainz_request = time.monotonic() + 1.1


def _musicbrainz_pages(progress: dict[str, Any]) -> Iterator[tuple[int, list[dict[str, Any]]]]:
    offset = progress.get("offset", 0)
    total = progress.get("count")
    seen = {item["event"].removeprefix("mb-") for item in progress.get("rows", ())}
    while total is None or offset < total:
        wait_musicbrainz_slot()
        data = json.loads(
            fetch(
                "https://musicbrainz.org/ws/2/release/?query=status%3Awithdrawn"
                f"&limit=100&fmt=json&offset={offset}"
            )
        )
        count = data["count"]
        rows = data["releases"]
        if (
            type(count) is not int
            or count < 0
            or (total is not None and count != total)
            or data["offset"] != offset
            or not isinstance(rows, list)
            or len(rows) != min(100, count - offset)
        ):
            raise IncompleteResponse
        for release in rows:
            if release["id"] in seen:
                raise IncompleteResponse
            seen.add(release["id"])
        yield count, rows
        total = count
        offset += len(rows)


def _withdrawn_rows(rows: list[dict[str, Any]]) -> Iterator[dict[str, Any]]:
    for release in rows:
        if str(release.get("status", "")).casefold() != "withdrawn":
            continue
        mbid = str(UUID(release["id"]))
        artist = "".join(
            c.get("name", "") + c.get("joinphrase", "") for c in release.get("artist-credit", [])
        )
        yield dict(
            event="mb-" + mbid,
            kind="album",
            artist=artist,
            title=release["title"],
            version="release " + mbid,
            scope=release.get("country") or "catalogue",
            region=release.get("country") or "",
            date="",
            reason="MusicBrainz marks this edition as withdrawn.",
            url="https://musicbrainz.org/release/" + mbid,
            confidence="review",
            status="reported",
        )


def withdrawn_releases(*, progress: dict[str, Any] | None = None) -> Iterator[dict[str, Any]]:
    """Keep only complete pages for a bounded retry. Never publish a partial census."""
    cursor = {} if progress is None else progress
    ready = cursor.setdefault("rows", [])
    yield from ready
    for count, page in _musicbrainz_pages(cursor):
        rows = list(_withdrawn_rows(page))
        yield from rows
        ready.extend(rows)
        cursor.update(count=count, offset=cursor.get("offset", 0) + len(page))


def apple_listings() -> Iterator[dict[str, Any]]:
    ids = {
        "mb-65601948-c476-4c47-9424-fada811ac114": 1536234310,
        "mb-790bb9c1-dda3-483d-b5bb-06181c77d91f": 687591810,
    }
    url = "https://itunes.apple.com/lookup?country=us&id=" + ",".join(map(str, ids.values()))
    result = json.loads(fetch(url))
    listings = result["results"]
    if not isinstance(listings, list) or len(listings) != result["resultCount"]:
        raise IncompleteResponse
    for row in archive():
        catalog_id = ids.get(row["event"])
        if catalog_id is None:
            continue
        listed = any(
            item.get("collectionId") == catalog_id and item.get("artistName") == row["artist"]
            for item in listings
        )
        yield dict(row, region="US", listing="listed" if listed else "absent", listing_url=url)


def validate(record: object) -> dict[str, str]:
    required = (
        "event",
        "kind",
        "artist",
        "title",
        "version",
        "scope",
        "date",
        "reason",
        "url",
        "confidence",
        "status",
    )
    if not isinstance(record, dict) or not all(
        isinstance(record.get(k), str) and len(record[k]) <= 2048 for k in required
    ):
        raise ValueError("invalid_preservation_record")
    row = {k: record[k].strip() for k in required}
    if (
        not re.fullmatch(r"[a-z0-9][a-z0-9.-]{0,95}", row["event"])
        or row["kind"] not in {"track", "album", "catalog", "lead"}
        or row["confidence"] not in {"review", "confirmed"}
        or not row["title"]
        or not row["reason"]
        or row["status"] not in {"reported", "historical", "active", "restored", "retracted"}
        or (row["kind"] == "track" and not (row["artist"] and row["version"]))
    ):
        raise ValueError("invalid_preservation_record")
    if "original_sha256" in record:
        digest = record["original_sha256"]
        if not isinstance(digest, str) or not re.fullmatch("[0-9a-f]{64}", digest):
            raise ValueError("invalid_original_digest")
        row["original_sha256"] = digest
    for key in ("edition_id", "release_id", "recording_id", "isrc"):
        if key in record:
            value = record[key]
            if not isinstance(value, str) or not 1 <= len(value.strip()) <= 128:
                raise ValueError("invalid_preservation_identity")
            row[key] = value.strip()
    if record.get("listing") in ("listed", "absent"):
        row["listing"] = record["listing"]
        row["listing_url"] = https(record["listing_url"])
    if "region" in record:
        region = record["region"]
        if not isinstance(region, str) or len(region) > 80:
            raise ValueError("invalid_preservation_region")
        row["region"] = region.strip()
    https(row["url"])
    if row["date"]:
        date.fromisoformat(row["date"])
    return row


def observations(record: dict[str, Any]) -> Iterator[dict[str, Any]]:
    row = validate(record)
    if "tracks" not in record:
        yield row
        return
    tracks = record["tracks"]
    if (
        row["kind"] not in {"album", "catalog"}
        or not isinstance(tracks, list)
        or len(tracks) > 10000
    ):
        raise ValueError("invalid_collection_tracklist")
    members: dict[str, dict[str, str]] = {}
    for track in tracks:
        if not isinstance(track, dict):
            raise ValueError("invalid_collection_track")
        # Each member inherits the evidence and scope of this specific withdrawn edition.
        identity = {key: track[key] for key in ("event", "artist", "title", "version")}
        document = {**row, **identity, "kind": "track"}
        for key in ("original_sha256", "recording_id", "isrc"):
            document.pop(key, None)
        for key in ("original_sha256", "edition_id", "release_id", "recording_id", "isrc"):
            if key in track:
                document[key] = track[key]
        member = validate(document)
        event = member["event"]
        if event == row["event"] or (event in members and members[event] != member):
            raise ValueError("conflicting_collection_track")
        members[event] = member
    yield {**row, "track_events": list(members)}
    for member in members.values():
        yield {**member, "collection_event": row["event"]}


def adapters(root: Path) -> Iterator[tuple[str, Callable[[], Iterable[dict[str, Any]]]]]:
    yield "archive", archive
    yield "guardian", news
    yield "musicbrainz", withdrawn_releases
    yield "itunes-us", apple_listings
    # Each file holds up to 500 observations keyed by stable event ID.
    # Supplemental feeds are evidence only, even when they claim confirmation.
    for path in sorted((root / "feeds").glob("*.json"))[:32]:

        def records(path: Path = path) -> list[dict[str, Any]]:
            source = read_document(path)
            rows = json.loads(fetch(source["url"])) if isinstance(source, dict) else source
            if not isinstance(rows, list) or len(rows) > 500:
                raise ValueError("invalid_preservation_feed")
            return [dict(row, confidence="review") for row in rows]

        key = hashlib.sha256(path.name.encode()).hexdigest()[:16]
        yield "feed:" + key, records
