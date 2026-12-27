"""Use typed public YouTube Music catalogue records to admit studio audio."""

import json
import os
import re
import sys
from typing import Any

from ytmusicapi import YTMusic

from autplay.domain.acquisition_policy import track_review_reasons
from autplay.domain.featured_artists import featured_names
from autplay.domain.music_discovery import source_preference
from autplay.domain.music_search import MAX_INTERNET_TRACKS
from autplay.domain.music_variations import cover_evidence
from autplay.domain.track_names import strip_source_site

_PROVIDER_SCAN_LIMIT = 2 * MAX_INTERNET_TRACKS
_AUDIO_TRACK = "MUSIC_VIDEO_TYPE_ATV"


def _catalog() -> YTMusic:
    proxy = os.environ.get("AUTPLAY_MUSIC_PROXY")
    return YTMusic(proxies={"https": proxy, "http": proxy} if proxy else None)


def song_candidates(
    query: str,
    *,
    released_performance: bool = False,
    include_explicit: bool = False,
    release_details: bool = False,
    favorites: bool = False,
    search_artwork: bool = False,
    artwork_only: bool = False,
    catalog: YTMusic | None = None,
) -> list[dict[str, Any]]:
    query = strip_source_site(query)
    if not query.strip() or track_review_reasons(
        1, query, released_performance=released_performance
    ):
        return []
    # The interactive page consumes at most 25 candidates. Background searches
    # retain their deeper scan, including favorites and enrichment.
    scan = MAX_INTERNET_TRACKS if search_artwork else _PROVIDER_SCAN_LIMIT
    if search_artwork and artwork_only:
        # Exact artist + track queries for visible artwork need only the first page.
        scan = 15
    rows = (catalog if catalog is not None else _catalog()).search(
        query, filter="songs", limit=scan
    )
    candidates: list[dict[str, Any]] = []
    seen = set()
    for row in rows[:scan]:
        identity, title = row.get("videoId"), row.get("title")
        if isinstance(title, str):
            title = strip_source_site(title).strip()
        seconds, artists, album = row.get("duration_seconds"), row.get("artists"), row.get("album")
        if (
            row.get("resultType") != "song"
            or row.get("videoType") != _AUDIO_TRACK
            or row.get("isAvailable") is False
            or not isinstance(identity, str)
            or not re.fullmatch(r"[A-Za-z0-9_-]{11}", identity)
            or identity in seen
            or not isinstance(title, str)
            or not 1 <= len(title.strip()) <= 500
            or not isinstance(artists, list)
            or not isinstance(album, dict)
            or not isinstance(album.get("name"), str)
            or not 1 <= len(album["name"].strip()) <= 500
            or type(seconds) is not int
            or track_review_reasons(
                seconds, title, album["name"], released_performance=released_performance
            )
        ):
            continue
        names = [
            strip_source_site(a["name"]).strip()
            for a in artists
            if isinstance(a, dict) and isinstance(a.get("name"), str)
        ]
        if not names or len(names) != len(artists) or not all(names):
            # A missing guest must not turn a collaboration into a solo recording.
            continue
        artist = ", ".join(names)
        if not 1 <= len(artist) <= 500:
            continue
        if favorites and cover_evidence(
            {**row, "title": title, "artist": artist, "_primary_artist": names[0]}
        ):
            continue
        title, artist = featured_names(title, artist)
        seen.add(identity)
        candidates.append(
            {
                "candidate_id": identity,
                "provider": "YouTube",
                "title": title.strip(),
                "artist": artist,
                "duration_ms": seconds * 1000,
            }
        )
        # Keep release metadata inside the source search. IDs indicate a structured
        # catalogue credit, never an identity match with another provider.
        if search_artwork and isinstance(row.get("thumbnails"), list):
            for entry in row["thumbnails"][:6]:
                if not isinstance(entry, dict):
                    continue
                photo = entry.get("url")
                if isinstance(photo, str) and (
                    match := re.fullmatch(
                        r"https://(yt3|lh3)\.googleusercontent\.com/([a-zA-Z0-9_-]{20,240})=w[0-9]+-h[0-9]+[-a-z0-9]*",
                        photo,
                    )
                ):
                    candidates[-1]["cover_ref"] = f"{match[1]}:{match[2]}"
                    break
        album_id = album.get("id")
        linked = (
            isinstance(album_id, str)
            and bool(re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", album_id))
            and all(
                isinstance(member.get("id"), str)
                and re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", member["id"])
                for member in artists
            )
        )
        candidates[-1]["_linked"] = linked
        if favorites:
            candidates[-1]["_primary_artist"] = names[0]
            candidates[-1]["_album"] = album["name"].strip()
        if release_details:
            candidates[-1]["_album"] = album["name"].strip()
        if include_explicit and type(row.get("isExplicit")) is bool:
            candidates[-1]["explicit"] = row["isExplicit"]

    def preference(candidate: dict[str, Any]) -> tuple[bool, ...]:
        priority = source_preference(query, candidate["title"], candidate["artist"])
        # Do not reorder unrelated songs in an artist browse.
        return (*priority, not priority[1] and not candidate["_linked"])

    candidates.sort(key=preference)
    if not release_details:
        for candidate in candidates:
            del candidate["_linked"]
        candidates = candidates[:MAX_INTERNET_TRACKS]
    return [dict(candidate, rank=rank) for rank, candidate in enumerate(candidates, 1)]


def current_song_duration(
    candidate_id: str, *, released_performance: bool = False, exclude_covers: bool = False
) -> int | None:
    """A player response for this exact ID must still classify it as an audio track."""
    song = _catalog().get_song(candidate_id)
    status = song.get("playabilityStatus", {}).get("status")
    if status in {"LOGIN_REQUIRED", "ERROR"}:
        raise RuntimeError("music_catalog_unavailable")
    details = song.get("videoDetails") or {}
    raw = details.get("lengthSeconds")
    if (
        details.get("videoId") != candidate_id
        or details.get("musicVideoType") != _AUDIO_TRACK
        or details.get("isLiveContent") is not False
        or not isinstance(raw, str)
        or not re.fullmatch(r"[0-9]{1,6}", raw)
        or not isinstance(details.get("title"), str)
        or not details["title"].strip()
        or (exclude_covers and cover_evidence(details))
        or track_review_reasons(
            int(raw), details["title"], released_performance=released_performance
        )
    ):
        return None
    return int(raw)


def _serve_interactive(*, artwork_only: bool, release_details: bool) -> None:
    """One public catalogue session per child. A null frame prepares the session."""
    catalog = _catalog()
    while raw := sys.stdin.buffer.readline(4097):
        if len(raw) > 4096 or not raw.endswith(b"\n"):
            return
        query = json.loads(raw)
        if query is None:
            # ytmusicapi lazily obtains the anonymous visitor header on first use.
            # Keep it inside this reader and never submit a synthetic search.
            _ = catalog.base_headers
            print("[]", flush=True)
            continue
        if not isinstance(query, str) or not 1 <= len(query) <= 200:
            return
        rows = song_candidates(
            query,
            search_artwork=True,
            artwork_only=artwork_only,
            release_details=release_details,
            catalog=catalog,
        )
        print(json.dumps(rows, ensure_ascii=True, allow_nan=False), flush=True)


if __name__ == "__main__" and sys.argv[1:3] == ["--interactive-session", "--json-lines"]:
    _serve_interactive(
        artwork_only="--thumbnail-match" in sys.argv[2:],
        release_details="--release-details" in sys.argv[2:],
    )
elif __name__ == "__main__":
    print(
        json.dumps(
            song_candidates(
                sys.argv[1],
                released_performance="--released-performance" in sys.argv[2:],
                include_explicit="--include-explicit" in sys.argv[2:],
                release_details="--release-details" in sys.argv[2:],
                favorites="--favorites-expansion" in sys.argv[2:],
                search_artwork="--search-artwork" in sys.argv[2:],
                artwork_only="--thumbnail-match" in sys.argv[2:],
            ),
            ensure_ascii=True,
            allow_nan=False,
        )
    )
