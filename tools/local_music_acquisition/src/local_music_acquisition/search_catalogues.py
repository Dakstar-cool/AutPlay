"""Metadata only for interactive Internet searches. Never return locators or tokens."""

from __future__ import annotations

import json
import re
import tempfile
import time
from collections.abc import Iterator, Mapping
from contextlib import closing, suppress
from html.parser import HTMLParser
from pathlib import Path

import requests

from .providers.base import HTTP_SOURCES
from .search_artwork import register
from .source_catalog import track_url

LIMIT = 25
type Row = dict[str, str | int]
type Raw = tuple[object, object, object, object]


def _hitmo(query: str, deadline: float) -> Iterator[Raw]:
    from .providers._hitmo_search import SearchClient
    from .providers.hitmo import _MODERN_SITES

    with closing(SearchClient()) as client:
        for site in _MODERN_SITES:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return
            status, rows = client.search(site, query, LIMIT, remaining)
            if status == "search_access_restricted":
                return
            if status == "ok":
                for row in rows:
                    if not row.get("version"):
                        yield (
                            row.get("artist"),
                            row.get("title"),
                            row.get("duration_seconds"),
                            row.get("search_image"),
                        )
                return


class _TrackPage(HTMLParser):
    """Bandcamp autocomplete may lack a duration. Match the same public track ID."""

    def __init__(self, track: str) -> None:
        super().__init__()
        self.track = track
        self.seconds: object = None

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        value = dict(attrs).get("data-tralbum")
        if not value:
            return
        document = json.loads(value)
        if isinstance(document, dict) and isinstance(document.get("trackinfo"), list):
            for row in document["trackinfo"]:
                if isinstance(row, dict) and str(row.get("track_id")) == self.track:
                    self.seconds = row.get("duration")


def _bandcamp(query: str, deadline: float, proxy: str | None) -> Iterator[Raw]:
    from .providers._music_sites_worker import _bandcamp_search

    with requests.Session() as client:
        client.trust_env = False
        if proxy:
            client.proxies.update({"http": proxy, "https": proxy})
        inspected = 0
        for row in _bandcamp_search("", query, proxy, timeout=3):
            seconds = row.get("duration")
            url = track_url(row.get("webpage_url"), "bandcamp")
            if not url or not re.fullmatch(r"[0-9]{1,24}", str(row.get("id"))):
                continue
            if not seconds:
                remaining = deadline - time.monotonic()
                if remaining <= 0 or inspected >= 3:
                    continue
                inspected += 1
                with client.get(url, timeout=remaining, stream=True, allow_redirects=False) as page:
                    if page.status_code in {401, 403, 429}:
                        return
                    if page.status_code != 200 or not page.headers.get(
                        "Content-Type", ""
                    ).startswith("text/html"):
                        continue
                    parser = _TrackPage(str(row["id"]))
                    body = bytearray()
                    for part in page.iter_content(64 * 1024):
                        body.extend(part)
                        if len(body) > 1024**2 or time.monotonic() > deadline:
                            return
                    parser.feed(body.decode("utf-8"))
                    seconds = parser.seconds
            yield row.get("artist"), row.get("track"), seconds, row.get("search_image")


def _soundcloud(
    query: str, proxy: str | None, client_id: str | None, deadline: float
) -> Iterator[Raw]:
    from yt_dlp import YoutubeDL
    from yt_dlp.globals import plugin_dirs

    from .providers._music_sites_worker import _SoundCloudSearchIE
    from .providers._yt_dlp_worker import _options
    from .source_client import read_client_id

    plugin_dirs.value = []
    with tempfile.TemporaryDirectory(prefix="search-client-") as directory:
        remaining = deadline - time.monotonic() - 0.1
        if remaining <= 0:
            return
        options = _options(proxy) | dict(
            extract_flat=True,
            playlistend=LIMIT,
            cachedir=directory,
            socket_timeout=min(3, remaining),
            retries=0,
            extractor_retries=0,
            enable_file_urls=False,
        )
        with YoutubeDL(options, auto_init=False) as ydl:
            if client_id:
                ydl.cache.store("soundcloud", "client_id", read_client_id(Path(client_id)))
            ydl.add_info_extractor(_SoundCloudSearchIE())
            entries = ydl.extract_info(f"scsearch{LIMIT}:{query}", download=False)["entries"]
            for row in entries[:LIMIT]:
                if (
                    not isinstance(row, dict)
                    or row.get("soundcloud_drm_only")
                    or row.get("soundcloud_preview")
                ):
                    continue
                artist = row.get("artist") or row.get("uploader")
                title = row.get("track") or row.get("title")
                if isinstance(title, str) and not row.get("track") and " - " in title:
                    artist, title = title.split(" - ", 1)
                yield artist, title, row.get("duration"), row.get("search_image")


def _records(name: str, query: str, env: Mapping[str, str], deadline: float) -> Iterator[Raw]:
    if name == "hitmo":
        yield from _hitmo(query, deadline)
    elif name in HTTP_SOURCES:
        from .providers.direct_http import DirectHttpProvider

        provider = DirectHttpProvider(name, rights_confirmed=True)
        with requests.Session() as client:
            client.trust_env = False
            client.headers.update({"User-Agent": "AutPlay/1.1.8", "Accept-Encoding": "identity"})
            page = provider.search_page(client, query, deadline)
            for result in page.rows[:LIMIT]:
                yield result.artist, result.title, result.seconds, result.image
    elif name == "jamendo":
        from .providers.jamendo import SEARCH_PAGE_SIZE, CurlTransport, search_tracks

        transport = CurlTransport(
            Path(env["ACQUISITION_JAMENDO_ID"]), timeout_seconds=5, search_deadline=deadline
        )
        for track in search_tracks(query, transport=transport, limit=SEARCH_PAGE_SIZE):
            evidence = getattr(track, "source_metadata", None) or {}
            images = evidence.get("artwork") or []
            yield (
                track.artist,
                track.title,
                track.duration_seconds,
                images[0].get("url") if images else None,
            )
    elif name == "yandex":
        from .providers.yandex_provider import YandexProvider, _artist_names

        client_api = YandexProvider(Path(env["ACQUISITION_YANDEX_TOKEN"]), timeout_seconds=5)
        for track in client_api.search_tracks(query):
            title = track.title
            if title and track.version and track.version.casefold() not in title.casefold():
                title = f"{title} ({track.version})"
            if type(track.duration_ms) is int:
                yield _artist_names(track.artists), title, track.duration_ms / 1000, None
    elif name in {"soundcloud", "bandcamp"}:
        proxy = None
        if name in env.get("ACQUISITION_PROXY_PROVIDERS", "").split(","):
            from .xray import proxy_address

            proxy = env.get("ACQUISITION_XRAY_PROXY_URL", "socks5h://127.0.0.1:10808")
            proxy_address(proxy)
        if name == "soundcloud":
            yield from _soundcloud(
                query, proxy, env.get("ACQUISITION_SOUNDCLOUD_CLIENT_ID"), deadline
            )
        else:
            yield from _bandcamp(query, deadline, proxy)


def lookup(name: str, query: str, env: Mapping[str, str], deadline: float) -> list[Row]:
    """The inbox checks the current operator grant before dispatching each source."""
    rows: list[Row] = []
    if time.monotonic() >= deadline:
        return rows
    # Keep a partial reply if a later record fails. Provider exceptions can contain URLs.
    with suppress(Exception):
        for artist, title, seconds, image in _records(name, query, env, deadline):
            if time.monotonic() >= deadline or len(rows) >= LIMIT:
                break
            if (
                not isinstance(artist, str)
                or not isinstance(title, str)
                or not isinstance(seconds, int | float)
                or isinstance(seconds, bool)
                or not 1 <= seconds <= 7200
            ):
                continue
            artist, title = artist.strip(), title.strip()
            if not all(
                1 <= len(field) <= 500 and field.isprintable() and "://" not in field
                for field in (artist, title)
            ):
                continue
            rows.append({"artist": artist, "title": title, "duration_ms": round(seconds * 1000)})
            if ref := register(name, image):
                rows[-1]["cover_ref"] = ref
    return rows
