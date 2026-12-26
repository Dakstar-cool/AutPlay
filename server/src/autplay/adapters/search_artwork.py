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


def _matching_release(provider: InternetMusicProvider, row: dict[str, Any]) -> str | None:
    title = row["title"]
    # A work and movement may be split across the album and track fields.
    # Require the work number in both places rather than accepting a similar title.
    movement = re.fullmatch(
        r"(.+?\b(?:BWV|RV|K|Op)\.?\s*\d+[a-z]?)\s*:\s*(.+)", title, re.IGNORECASE
    )
    query_title = movement[2] if movement else title
    query = f"{row['artist']} {query_title}"
    if len(query) > 200:
        return None

    def key(value: str) -> tuple[str, frozenset[str]]:
        base, version = song_version(value)
        return normalized(value if version else base), version

    album = row.get("_search_album") if row.get("_search_source") == "bandcamp" else None
    ordinary = None
    for hit in provider.search_interactive(query, artwork_only=True):
        if not (
            hit.get("_linked") is True
            and isinstance(hit.get("cover_ref"), str)
            and normalized(hit["artist"]) == normalized(row["artist"])
        ):
            continue
        hit_album = normalized(hit.get("_album") or "")
        same = key(hit["title"]) == key(title)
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
        self.cache: OrderedDict[
            tuple[UUID, str, tuple[tuple[str, str], ...], bool, str], tuple[float, bytes | None]
        ] = OrderedDict()

    def _release_image(self, provider: InternetMusicProvider, row: dict[str, Any]) -> bytes | None:
        if not self.releases.acquire(timeout=7):
            return None
        try:
            ref = _matching_release(provider, row)
            return _jpeg(_video_thumb(ref)) if ref else None
        except Exception:
            return None
        finally:
            self.releases.release()

    def get(
        self,
        owner: UUID,
        row: dict[str, Any],
        allowed: tuple[str, ...],
        native: Callable[[str, str], bytes | None],
        provider: InternetMusicProvider,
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
        if not choices and not fallback:
            return None
        album = str(row.get("_search_album") or "") if source == "bandcamp" else ""
        key = owner, row["candidate_id"], choices, fallback, album
        with self.lock:
            old = self.cache.get(key)
            if old and time.monotonic() < old[0]:
                return old[1]
        if not self.slots.acquire(timeout=0.25):
            return None
        try:
            image = None
            for site, handle in choices[:2]:
                if site == "bandcamp" and album and fallback:
                    image = self._release_image(provider, row)
                    fallback = False
                    if image:
                        break
                try:
                    image = _jpeg(
                        _video_thumb(handle) if site == "yt_dlp" else native(site, handle)
                    )
                except Exception:
                    continue
                if image:
                    break
            if not image and fallback:
                image = self._release_image(provider, row)
            with self.lock:
                self.cache[key] = time.monotonic() + (600 if image else 25), image
                self.cache.move_to_end(key)
                if len(self.cache) > 192:
                    self.cache.popitem(last=False)
            return image
        finally:
            self.slots.release()
