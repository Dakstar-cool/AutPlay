"""Metadata only for interactive Internet searches. Never return locators or tokens."""

from __future__ import annotations

import codecs
import hashlib
import json
import re
import tempfile
import threading
import time
from collections import OrderedDict
from collections.abc import Iterator, Mapping
from concurrent.futures import Future, ThreadPoolExecutor, wait
from contextlib import closing, contextmanager, suppress
from dataclasses import dataclass
from html.parser import HTMLParser
from pathlib import Path

import requests
from requests.adapters import HTTPAdapter

from .http_identity import USER_AGENT
from .providers.base import HTTP_SOURCES
from .search_artwork import register
from .source_catalog import track_url

LIMIT = 25
type Row = dict[str, str | int]
type Raw = tuple[object, object, object, object]


@contextmanager
def _borrow_https(session: requests.Session, adapter: HTTPAdapter | None) -> Iterator[None]:
    """Keep cookies and request state local. The inbox owns only the connection pool."""
    if adapter is None:
        yield
        return
    original = session.adapters["https://"]
    session.mount("https://", adapter)
    try:
        yield
    finally:
        # Session.close() must release its own adapters, never the borrowed one.
        session.mount("https://", original)


def _hitmo(query: str, deadline: float, adapter: HTTPAdapter | None) -> Iterator[Raw]:
    from .providers._hitmo_search import SearchClient
    from .providers.hitmo import _MODERN_SITES

    with closing(SearchClient()) as client, _borrow_https(client.session, adapter):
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

    def complete(self) -> bool:
        # A duration alone is insufficient. A later tag can still confirm the
        # album credit and artwork of this exact track.
        return (
            isinstance(self.seconds, int | float)
            and not isinstance(self.seconds, bool)
            and 1 <= self.seconds <= 7200
            and self.artwork(None).album is not None
        )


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
            parser = _TrackPage(track)
            decoder = codecs.getincrementaldecoder("utf-8")()
            size = 0
            for part in page.iter_content(16 * 1024):
                size += len(part)
                if size > 1024**2 or time.monotonic() > deadline:
                    return None
                parser.feed(decoder.decode(part))
                if parser.complete():
                    return parser
            parser.feed(decoder.decode(b"", final=True))
            # HTMLParser can defer a short final chunk after a split tag.
            parser.close()
            return parser


@dataclass(frozen=True)
class _TrackDetail:
    seconds: int | float
    art: _BandcampArt


class BandcampDetails:
    """Short-lived verified detail fields for one inbox, independent of query pages."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._items: OrderedDict[bytes, tuple[float, _TrackDetail]] = OrderedDict()

    def get(self, key: bytes) -> _TrackDetail | None:
        with self._lock:
            entry = self._items.get(key)
            if entry is not None:
                if time.monotonic() < entry[0]:
                    self._items.move_to_end(key)
                    return entry[1]
                del self._items[key]
        return None

    def put(self, key: bytes, detail: _TrackDetail) -> None:
        with self._lock:
            self._items[key] = time.monotonic() + 300, detail
            self._items.move_to_end(key)
            if len(self._items) > 64:
                self._items.popitem(last=False)


def _bandcamp(
    query: str, deadline: float, proxy: str | None, cache: BandcampDetails | None = None
) -> Iterator[Raw]:
    from .providers._music_sites_worker import _bandcamp_search

    remaining = deadline - time.monotonic()
    if remaining <= 0:
        return
    rows = _bandcamp_search("", query, proxy, timeout=min(3, remaining))
    # Fetch the same three detail pages concurrently. Keep autocomplete order even
    # when one page is slow. A failed page must not hide an unrelated track.
    details: dict[bytes, _TrackDetail | None] = {}
    jobs: dict[bytes, Future[_TrackPage | None]] = {}
    valid = []
    with ThreadPoolExecutor(max_workers=3, thread_name_prefix="bandcamp-page") as pool:
        for row in rows:
            key = str(row.get("id"))
            url = track_url(row.get("webpage_url"), "bandcamp")
            if not url or not re.fullmatch(r"[0-9]{1,24}", key):
                continue
            fingerprint = hashlib.sha256(
                json.dumps([key, url, row.get("search_image")]).encode()
            ).digest()
            if not row.get("duration") and fingerprint not in details:
                if len(details) >= 3:
                    continue
                details[fingerprint] = cache.get(fingerprint) if cache else None
                if details[fingerprint] is None:
                    jobs[fingerprint] = pool.submit(_track_page, key, url, proxy, deadline - 0.18)
            valid.append((row, fingerprint))
        done, _ = wait(jobs.values(), timeout=max(0, deadline - time.monotonic() - 0.12))
        for fingerprint, task in jobs.items():
            if task not in done or task.exception() is not None or not (page := task.result()):
                continue
            duration = page.seconds
            if (
                isinstance(duration, int | float)
                and not isinstance(duration, bool)
                and 1 <= duration <= 7200
                and time.monotonic() < deadline
            ):
                detail = _TrackDetail(duration, page.artwork(None))
                details[fingerprint] = detail
                if cache:
                    cache.put(fingerprint, detail)
        for row, fingerprint in valid:
            seconds = row.get("duration")
            image: object = row.get("search_image")
            if not seconds:
                found = details[fingerprint]
                if found is None:
                    continue
                seconds = found.seconds
                image = found.art if found.art.url else _BandcampArt(image, None)
            yield row.get("artist"), row.get("track"), seconds, image


class SoundCloudSearchClient:
    """Public bootstrap for the inbox's single SoundCloud worker, never account data."""

    def __init__(self) -> None:
        self._configured: str | None = None
        self._refreshed: str | None = None
        self._expires = 0.0

    def current(self, configured: str | None) -> str | None:
        if configured != self._configured or time.monotonic() >= self._expires:
            self._configured = configured
            self._refreshed = None
        return self._refreshed or configured

    def remember(self, value: object) -> None:
        from .source_client import valid_client_id

        if isinstance(value, str) and valid_client_id(value) and value != self._refreshed:
            self._refreshed = value
            self._expires = time.monotonic() + 1800


def warm_soundcloud(
    proxy: str, client_id: str | None, deadline: float
) -> SoundCloudSearchClient | None:
    """One anonymous initialization. No catalogue query, account or persistent cache."""
    from yt_dlp import YoutubeDL
    from yt_dlp.globals import plugin_dirs

    from .providers._music_sites_worker import _SoundCloudBootstrapIE
    from .providers._yt_dlp_worker import _options
    from .source_client import read_client_id, valid_client_id

    configured = read_client_id(Path(client_id)) if client_id else None
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        return None
    plugin_dirs.value = []
    options = _options(proxy) | dict(
        socket_timeout=min(1.5, remaining),
        retries=0,
        extractor_retries=0,
        enable_file_urls=False,
    )
    with YoutubeDL(options, auto_init=False) as ydl:
        extractor = _SoundCloudBootstrapIE(deadline)
        ydl.add_info_extractor(extractor)
        extractor.initialize()
        if not valid_client_id(extractor._CLIENT_ID) or time.monotonic() >= deadline:
            return None
        client = SoundCloudSearchClient()
        client.current(configured)
        client.remember(extractor._CLIENT_ID)
        return client


def _soundcloud(
    query: str,
    proxy: str | None,
    client_id: str | None,
    deadline: float,
    client: SoundCloudSearchClient | None,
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
            configured = read_client_id(Path(client_id)) if client_id else None
            seed = client.current(configured) if client else configured
            if seed:
                ydl.cache.store("soundcloud", "client_id", seed)
            ydl.add_info_extractor(_SoundCloudSearchIE())
            entries = ydl.extract_info(f"scsearch{LIMIT}:{query}", download=False)["entries"]
            # The extractor can replace a stale public ID during this lookup.
            # Retain only that field, not the extractor, cookies or temporary files.
            if client and entries:
                with suppress(Exception):
                    client.remember(ydl.cache.load("soundcloud", "client_id"))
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


def _records(
    name: str,
    query: str,
    env: Mapping[str, str],
    deadline: float,
    soundcloud: SoundCloudSearchClient | None = None,
    bandcamp: BandcampDetails | None = None,
    adapter: HTTPAdapter | None = None,
) -> Iterator[Raw]:
    if name == "hitmo":
        yield from _hitmo(query, deadline, adapter)
    elif name in HTTP_SOURCES:
        from .providers.direct_http import DirectHttpProvider

        provider = DirectHttpProvider(name, rights_confirmed=True)
        with requests.Session() as client, _borrow_https(client, adapter):
            client.trust_env = False
            client.headers.update({"User-Agent": USER_AGENT, "Accept-Encoding": "identity"})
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
                query, proxy, env.get("ACQUISITION_SOUNDCLOUD_CLIENT_ID"), deadline, soundcloud
            )
        else:
            yield from _bandcamp(query, deadline, proxy, bandcamp)


def lookup(
    name: str,
    query: str,
    env: Mapping[str, str],
    deadline: float,
    soundcloud: SoundCloudSearchClient | None = None,
    bandcamp: BandcampDetails | None = None,
    adapter: HTTPAdapter | None = None,
) -> list[Row]:
    """The inbox checks the current operator grant before dispatching each source."""
    rows: list[Row] = []
    if time.monotonic() >= deadline:
        return rows
    # Keep a partial reply if a later record fails. Provider exceptions can contain URLs.
    with suppress(Exception):
        for artist, title, seconds, image in _records(
            name, query, env, deadline, soundcloud, bandcamp, adapter
        ):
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
