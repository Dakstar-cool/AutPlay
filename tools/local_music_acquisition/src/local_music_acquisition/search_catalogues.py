"""Metadata only for interactive Internet searches. Never return locators or tokens."""

from __future__ import annotations

import json
import re
import tempfile
import time
from collections.abc import Iterator, Mapping
from concurrent.futures import Future, ThreadPoolExecutor, wait
from contextlib import closing, suppress
from dataclasses import dataclass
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


@dataclass(frozen=True)
class _BandcampArt:
    url: object
    album: str | None


class _TrackPage(HTMLParser):
    """Only trust a release on the page containing this exact Bandcamp track."""

    def __init__(self, track: str) -> None:
        super().__init__()
        self.track = track
        self.seconds: object = None
        self.album: str | None = None
        self.image: str | None = None
        self.art_id: str | None = None
        self.embed_id: str | None = None

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        fields = dict(attrs)
        if tag == "meta" and fields.get("property") == "og:image":
            self.image = fields.get("content")
        if embed := fields.get("data-embed"):
            with suppress(ValueError, RecursionError):
                data = json.loads(embed)
                if isinstance(data, dict):
                    album = data.get("album_title")
                    if (
                        isinstance(album, str)
                        and 1 <= len(album.strip()) <= 300
                        and album.isprintable()
                        and "://" not in album
                    ):
                        self.album = album.strip()
                        self.embed_id = str(data.get("art_id"))
        value = fields.get("data-tralbum")
        if not value:
            return
        document = json.loads(value)
        if isinstance(document, dict) and isinstance(document.get("trackinfo"), list):
            for row in document["trackinfo"]:
                if isinstance(row, dict) and str(row.get("track_id")) == self.track:
                    self.seconds = row.get("duration")
                    current = document.get("current")
                    if isinstance(current, dict) and str(current.get("id")) == self.track:
                        self.art_id = str(document.get("art_id"))
                    break

    def artwork(self, original: object) -> _BandcampArt:
        image = re.fullmatch(r"https://f4\.bcbits\.com/img/a([0-9]{1,16})_5\.jpg", self.image or "")
        if image and str(int(image[1])) == self.art_id and self.art_id != "0":
            return _BandcampArt(self.image, self.album if self.embed_id == self.art_id else None)
        return _BandcampArt(original, None)


def _track_page(track: str, url: str, proxy: str | None, deadline: float) -> _TrackPage | None:
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        return None
    with requests.Session() as client:
        client.trust_env = False
        if proxy:
            client.proxies["https"] = proxy
        with client.get(url, timeout=remaining, stream=True, allow_redirects=False) as page:
            if page.status_code != 200 or not page.headers.get("Content-Type", "").startswith(
                "text/html"
            ):
                return None
            body = bytearray()
            for part in page.iter_content(64 * 1024):
                body.extend(part)
                if len(body) > 1024**2 or time.monotonic() > deadline:
                    return None
            parser = _TrackPage(track)
            parser.feed(body.decode("utf-8"))
            return parser


def _bandcamp(query: str, deadline: float, proxy: str | None) -> Iterator[Raw]:
    from .providers._music_sites_worker import _bandcamp_search

    remaining = deadline - time.monotonic()
    if remaining <= 0:
        return
    rows = _bandcamp_search("", query, proxy, timeout=min(3, remaining))
    # Fetch the same three detail pages concurrently. Keep autocomplete order even
    # when one page is slow. A failed page must not hide an unrelated track.
    details: dict[str, Future[_TrackPage | None]] = {}
    valid = []
    with ThreadPoolExecutor(max_workers=3, thread_name_prefix="bandcamp-page") as pool:
        for row in rows:
            key = str(row.get("id"))
            url = track_url(row.get("webpage_url"), "bandcamp")
            if not url or not re.fullmatch(r"[0-9]{1,24}", key):
                continue
            if not row.get("duration") and key not in details:
                if len(details) >= 3:
                    continue
                details[key] = pool.submit(_track_page, key, url, proxy, deadline - 0.18)
            valid.append(row)
        wait(details.values(), timeout=max(0, deadline - time.monotonic() - 0.12))
        for row in valid:
            seconds = row.get("duration")
            image: object = row.get("search_image")
            if not seconds:
                task = details[str(row["id"])]
                if not task.done() or task.exception() is not None or not (page := task.result()):
                    continue
                seconds = page.seconds
                image = page.artwork(image)
            yield row.get("artist"), row.get("track"), seconds, image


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
            if name == "bandcamp" and isinstance(image, _BandcampArt):
                if image.album:
                    rows[-1]["cover_album"] = image.album
                image = image.url
            if ref := register(name, image):
                rows[-1]["cover_ref"] = ref
    return rows
