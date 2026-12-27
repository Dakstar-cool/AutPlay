"""Small JPEGs from search-scoped handles. No client-supplied URLs or audio locators."""

from __future__ import annotations

import ipaddress
import os
import re
import socket
import subprocess
import threading
import time
from collections import OrderedDict
from collections.abc import Callable
from concurrent.futures import Future
from contextlib import suppress
from typing import Any
from uuid import UUID

import requests

from autplay.adapters.filesystem.provider_media import validated_ffmpeg
from autplay.adapters.internet_music import InternetMusicProvider
from autplay.domain.music_discovery import song_version
from autplay.domain.track_metadata import normalized


def _video_thumb(ref: str) -> bytes | None:
    match = re.fullmatch(r"(yt3|lh3):([A-Za-z0-9_-]{20,240})", ref)
    if not match:
        return None
    host = match[1] + ".googleusercontent.com"
    url = f"https://{host}/{match[2]}=w120-h120-l90-rj"
    with requests.Session() as client:
        client.trust_env = False
        if proxy := os.environ.get("AUTPLAY_MUSIC_PROXY"):
            client.proxies["https"] = proxy
        else:
            ips = socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)
            if not ips or any(not ipaddress.ip_address(i[4][0]).is_global for i in ips):
                return None
        deadline = time.monotonic() + 4
        with client.get(
            url,
            stream=True,
            timeout=(2, 3),
            allow_redirects=False,
            headers={"Accept": "image/jpeg", "Accept-Encoding": "identity"},
        ) as response:
            if (
                response.status_code != 200
                or response.headers.get("Content-Type", "").split(";")[0] != "image/jpeg"
                or response.headers.get("Content-Encoding", "identity") != "identity"
            ):
                return None
            body = bytearray()
            for chunk in response.iter_content(32768):
                if len(body) + len(chunk) > 262144 or time.monotonic() > deadline:
                    return None
                body.extend(chunk)
            return bytes(body)


def _jpeg(data: bytes | None) -> bytes | None:
    if not data or len(data) > 524288:
        return None
    if data.startswith(b"\xff\xd8\xff"):
        decoder = "mjpeg"
    elif data.startswith(b"\x89PNG\r\n\x1a\n"):
        decoder = "png"
    else:
        return None
    run = subprocess.run(
        [
            validated_ffmpeg(),
            "-nostdin",
            "-v",
            "error",
            "-max_alloc",
            "33554432",
            "-protocol_whitelist",
            "pipe",
            "-f",
            "image2pipe",
            "-c:v",
            decoder,
            "-threads",
            "1",
            "-max_pixels",
            "4194304",
            "-i",
            "pipe:0",
            "-map_metadata",
            "-1",
            "-frames:v",
            "1",
            "-vf",
            "scale=160:160:force_original_aspect_ratio=decrease",
            "-c:v",
            "mjpeg",
            "-threads",
            "1",
            "-q:v",
            "3",
            "-f",
            "image2pipe",
            "pipe:1",
        ],
        input=data,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        timeout=3,
        check=False,
    )
    if run.returncode or not run.stdout.startswith(b"\xff\xd8\xff") or len(run.stdout) > 262144:
        return None
    return run.stdout


def _numbered_part(title: str) -> tuple[str, str, str, str] | None:
    """Keep the particular movement, key and work, not the collection range."""
    part = re.fullmatch(
        r"(?:(?:The )?Well[- ]Tempered Clavier,?\s*Book [IV]+,?\s*"
        r"BWV\s*(\d{3,4})\s*[-\u2013]\s*(\d{3,4})\s*[:;,]?\s*)?"
        r"(Prelude|Fugue)\s+(?:No\.?\s*)?(\d{1,2})\s+in\s+"
        r"([A-G](?:[- ](?:Sharp|Flat))? (?:Major|Minor)),?\s*BWV\s*(\d{3,4})",
        title,
        re.I,
    )
    if not part or (part[1] and not int(part[1]) <= int(part[6]) <= int(part[2])):
        return None
    return part[3].casefold(), part[4], normalized(part[5]), part[6]


def _named_mix(title: str) -> tuple[str, str] | None:
    # Accept a specific named edit. Do not look up generic covers, demos or clips.
    match = re.fullmatch(
        r"([^()]{1,120}?)\s*\(([^()]{1,64} (?:remix|mix|ремикс))\)"
        r"(?:\s*\((?:танцевальная музыка на [а-яё ]{2,40}|Europa Plus)\))?",  # noqa: RUF001
        title,
        re.I,
    )
    if not match or not normalized(match[1]):
        return None
    return match[1].strip(), match[2].strip()


def _mix_ref(row: dict[str, Any], mix: tuple[str, str], hits: list[dict[str, Any]]) -> str | None:
    artist = normalized(row["artist"])
    song, version = map(normalized, mix)
    if not artist or not song or not version:
        return None
    for hit in hits:
        handle, title = hit.get("cover_ref"), hit.get("title")
        length = hit.get("duration_ms")
        if not (
            isinstance(handle, str)
            and re.fullmatch("[0-9a-f]{64}", handle)
            and type(length) is int
            and abs(length - row["duration_ms"]) <= 2000
            and isinstance(title, str)
            and len(title) <= 500
            and isinstance(hit.get("artist"), str)
        ):
            continue
        # Some uploaders include a publisher tag in brackets. Never open it.
        title = re.sub(r"\s*\[www\.[A-Za-z0-9.-]{1,80}\]\s*$", "", title, flags=re.I)
        candidate = _named_mix(title)
        if not candidate or normalized(candidate[1]) != version:
            continue
        # A SoundCloud uploader need not be the performer. Require an explicit
        # complete artist/title pair in the caption or an exact artist credit.
        if normalized(hit["artist"]) == artist and normalized(candidate[0]) == song:
            return handle
        pair = re.split(r"\s+[-\u2013\u2014]\s+", candidate[0])
        if len(pair) == 2 and tuple(map(normalized, pair)) in ((artist, song), (song, artist)):
            return handle
    return None


def version_query(artist: str, title: str) -> str | None:
    """Target only labelled versions. Keep the complete credit in the query."""
    part = re.fullmatch(r"([^()]{1,120}?)\s*\(([^()]{1,64})\)", title)
    if not part or not normalized(part[1]):
        return None
    label = part[2].strip()
    if label.casefold() in {"instrumental", "minus", "минус"}:
        label = "instrumental"
    elif not re.search(r"\b(?:cover|кавер)\b", label, re.I) or len(label.split()) < 2:
        return None
    query = f"{artist} {part[1].strip()} {label}"
    return query if len(query) <= 200 else None


def _version_ref(row: dict[str, Any], hits: list[dict[str, Any]]) -> str | None:
    def key(title: str) -> str:
        # Equivalence is confined to the final, unqualified backing-track label.
        # Preserve punctuation in names, keys, pitch shifts and version numbers.
        text = " ".join(title.casefold().split())
        return re.sub(r"\s*\((?:minus|минус|instrumental)\)$", " (instrumental)", text)

    artist = row["artist"].casefold()
    title = key(row["title"])
    for hit in hits:
        handle, length = hit.get("cover_ref"), hit.get("duration_ms")
        if (
            isinstance(handle, str)
            and re.fullmatch("[0-9a-f]{64}", handle)
            and type(length) is int
            and abs(length - row["duration_ms"]) <= 2000
            and isinstance(hit.get("artist"), str)
            and artist == hit["artist"].casefold()
            and isinstance(hit.get("title"), str)
            and title == key(hit["title"])
        ):
            return handle
    return None


def _matching_release(
    provider: InternetMusicProvider,
    row: dict[str, Any],
    *,
    hits: list[dict[str, Any]] | None = None,
) -> str | None:
    title = row["title"]
    # A work and movement may be split across the album and track fields.
    # Require the work number in both places rather than accepting a similar title.
    movement = re.fullmatch(
        r"(.+?\b(?:BWV|RV|K|Op)\.?\s*\d+[a-z]?)\s*:\s*(.+)", title, re.IGNORECASE
    )
    query_title = movement[2] if movement else title
    part = _numbered_part(title)
    if part:
        query_title = f"{part[0].title()} BWV {part[3]}"
    # A playlist or soundtrack caption isn't part of the recording title.
    # Keep every named mix, performance and edit, including nested qualifiers.
    caption = re.fullmatch(
        r"(.+?)\s+\((?:музыка для [а-яё ]{2,40}|ОСТ из (?:фильма|сериала) "  # noqa: RUF001
        r'"[^"()]{1,80}"(?: / "[^"()]{1,80}")?)\)',
        title,
        re.I,
    )
    if caption and not movement:
        query_title = title = caption[1]
    query = f"{row['artist']} {query_title}"
    if len(query) > 200:
        return None

    def key(value: str) -> tuple[str, frozenset[str]]:
        base, version = song_version(value)
        return normalized(value if version else base), version

    album = row.get("_search_album") if row.get("_search_source") == "bandcamp" else None
    ordinary = None
    if hits is None:
        hits = provider.search_interactive(query, artwork_only=True)
    for hit in hits:
        if not (
            hit.get("_linked") is True
            and isinstance(hit.get("cover_ref"), str)
            and normalized(hit["artist"]) == normalized(row["artist"])
        ):
            continue
        hit_album = normalized(hit.get("_album") or "")
        same = key(hit["title"]) == key(title) or (
            part is not None and _numbered_part(hit["title"]) == part
        )
        if movement and not same:
            # Some catalogues repeat the numbered movement after its key.
            expanded = re.fullmatch(
                r"(.+?)\s*:\s*No\.\s*(\d+)\s+in [A-G](?:-Sharp|-Flat)? "
                r"(?:Major|Minor),\s*((?:Prelude|Fugue) No\.\s*\2)",
                hit["title"],
                re.I,
            )
            same = bool(
                expanded
                and normalized(expanded[1]) == normalized(movement[1])
                and key(expanded[3]) == key(query_title)
            )
        same_movement = (
            movement is not None
            and key(hit["title"]) == key(query_title)
            and f" {normalized(movement[1])} " in f" {hit_album} "
        )
        delta = abs(hit["duration_ms"] - row["duration_ms"])
        if same and album and hit_album and normalized(album) == hit_album and delta <= 5000:
            # Album art only. This never changes the track identity or duration tolerance.
            return str(hit["cover_ref"])
        if (same or same_movement) and delta <= 2000 and ordinary is None:
            ordinary = str(hit["cover_ref"])
    return ordinary


class SearchArtwork:
    """Process-local, bounded positive and negative cache. Always check grants first."""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.slots = threading.BoundedSemaphore(6)
        self.releases = threading.BoundedSemaphore(2)
        self.images: OrderedDict[tuple[UUID, str, str], tuple[float, bytes]] = OrderedDict()
        self.pending: dict[tuple[UUID, str, str], Future[bytes | None]] = {}
        self.cache: OrderedDict[
            tuple[UUID, str, int, tuple[tuple[str, str], ...], bool, str, bool, bool],
            tuple[float, bytes | None],
        ] = OrderedDict()

    def _image(
        self, owner: UUID, site: str, handle: str, native: Callable[[str, str], bytes | None]
    ) -> bytes | None:
        # Multiple tracks, pages and retries can refer to the very same album image.
        # Grant checks precede this method. Do not share across owners or sites.
        key = owner, site, handle
        with self.lock:
            cached = self.images.get(key)
            if cached and time.monotonic() < cached[0]:
                self.images.move_to_end(key)
                return cached[1]
            task = self.pending.get(key)
            leader = task is None
            if task is None:
                task = self.pending[key] = Future()
        if not leader:
            with suppress(TimeoutError):
                return task.result(timeout=8)
            return None
        image = None
        try:
            with suppress(Exception):
                image = _jpeg(_video_thumb(handle) if site == "yt_dlp" else native(site, handle))
            return image
        finally:
            with self.lock:
                self.pending.pop(key, None)
                if image:
                    self.images[key] = time.monotonic() + 600, image
                    self.images.move_to_end(key)
                    if len(self.images) > 128:
                        self.images.popitem(last=False)
            task.set_result(image)

    def _release_image(
        self,
        owner: UUID,
        row: dict[str, Any],
        provider: InternetMusicProvider,
        native: Callable[[str, str], bytes | None],
        query: str | None,
    ) -> bytes | None:
        # Check this query's structured catalogue first. The same strict
        # credit, recording version and duration checks apply to both paths.
        ref = None
        hits: list[dict[str, Any]] = []
        if query and not row.get("_search_album"):
            with suppress(Exception):
                hits = provider.recent_search(query)
                if hits:
                    ref = _matching_release(provider, row, hits=hits)
        if not ref:
            if not self.releases.acquire(timeout=5):
                return None
            try:
                ref = _matching_release(provider, row)
            except Exception:
                ref = None
            finally:
                # The thumbnail transfer and ffmpeg must not occupy a search slot.
                self.releases.release()
            # A slow primary catalogue may have finished during the fallback.
            if not ref and not hits and query and not row.get("_search_album"):
                with suppress(Exception):
                    hits = provider.recent_search(query, wait=False)
                    if hits:
                        ref = _matching_release(provider, row, hits=hits)
        return self._image(owner, "yt_dlp", ref, native) if ref else None

    def get(
        self,
        owner: UUID,
        row: dict[str, Any],
        allowed: tuple[str, ...],
        native: Callable[[str, str], bytes | None],
        provider: InternetMusicProvider,
        *,
        query: str | None = None,
        mix_search: Callable[[str], list[dict[str, Any]]] | None = None,
        version_search: Callable[[str], list[dict[str, Any]]] | None = None,
    ) -> bytes | None:
        refs = row.get("_search_art")
        source = row.get("_search_source")
        if not isinstance(refs, dict) or source not in allowed:
            return None
        # JSONB does not preserve key order. Preserve native credit and prefer
        # a structured album over an unrelated proxy image.
        choices = tuple(
            (name, refs[name])
            for name in dict.fromkeys(("yt_dlp", source, *allowed))
            if name in allowed
            and name in refs
            and isinstance(refs[name], str)
            and not (name == "hitmo" and row.get("_search_portrait") is True)
        )
        fallback = "yt_dlp" in allowed and "yt_dlp" not in refs and source != "yt_dlp"
        mix = (
            _named_mix(row["title"])
            if mix_search
            and "soundcloud" in allowed
            and source != "soundcloud"
            and "soundcloud" not in refs
            else None
        )
        version = (
            version_query(row["artist"], row["title"])
            if version_search
            and "lightaudio" in allowed
            and source != "lightaudio"
            and "lightaudio" not in refs
            else None
        )
        if not choices and not fallback and not mix and not version:
            return None
        album = str(row.get("_search_album") or "") if source == "bandcamp" else ""
        key = (
            owner,
            row["candidate_id"],
            row["duration_ms"],
            choices,
            fallback,
            album,
            bool(mix),
            bool(version),
        )
        with self.lock:
            old = self.cache.get(key)
        if old and time.monotonic() < old[0]:
            if old[1] or not fallback or not query or album:
                return old[1]
            # An early miss must not hide a matching release in the final page.
            # Never repeat a failed catalogue request just to check the cache.
            try:
                ref = _matching_release(
                    provider, row, hits=provider.recent_search(query, wait=False)
                )
            except Exception:
                return None
            if not ref:
                return None
            choices = (("yt_dlp", ref),)
            fallback = False
            mix = None
            version = None
        if not self.slots.acquire(timeout=0.25):
            return None
        try:
            image = None
            for site, handle in choices[:2]:
                if site == "bandcamp" and album and fallback:
                    image = self._release_image(owner, row, provider, native, query)
                    fallback = False
                    if image:
                        break
                image = self._image(owner, site, handle, native)
                if image:
                    break
            if not image and fallback:
                image = self._release_image(owner, row, provider, native, query)
            if not image and mix and mix_search:
                term = f"{row['artist']} {mix[0]} {mix[1]}"
                if len(term) <= 200:
                    with suppress(Exception):
                        handle = _mix_ref(row, mix, mix_search(term))
                        if handle:
                            image = self._image(owner, "soundcloud", handle, native)
            if not image and version and version_search:
                with suppress(Exception):
                    handle = _version_ref(row, version_search(version))
                    if handle:
                        image = self._image(owner, "lightaudio", handle, native)
            with self.lock:
                self.cache[key] = time.monotonic() + (600 if image else 25), image
                self.cache.move_to_end(key)
                if len(self.cache) > 192:
                    self.cache.popitem(last=False)
            return image
        finally:
            self.slots.release()
