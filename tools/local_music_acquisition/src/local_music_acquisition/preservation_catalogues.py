"""First-page catalogue evidence for Watcher. No track resolution or media requests."""

from __future__ import annotations

import os
import re
import time
from datetime import datetime
from pathlib import Path
from typing import TYPE_CHECKING, Any

from local_music_acquisition.providers import jamendo

if TYPE_CHECKING:
    from local_music_acquisition.search_catalogues import SoundCloudSearchClient

_LIMIT = 10
type Row = dict[str, Any]


def _text(value: object) -> str:
    if (
        isinstance(value, str)
        and 1 <= len(value) <= 500
        and value.isprintable()
        and not re.search(r"://|www\.|\S+@\S+|client_id=", value, re.I)
    ):
        return value.strip()
    return ""


def catalogue_date(value: object) -> str | None:
    """Keep the supplied calendar day or offset-aware instant at its own precision."""
    if not isinstance(value, str) or not re.fullmatch(
        r"[0-9]{4}-[0-9]{2}-[0-9]{2}(?:T\d\d:\d\d:\d\d(?:\.\d{1,9})?(?:Z|[+-]\d\d:\d\d))?",
        value,
    ):
        return None
    try:
        datetime.fromisoformat(value)
    except ValueError:
        return None
    return value


def _row(provider: str, raw: Row) -> Row | None:
    if provider == "jamendo":
        object_id = str(raw.get("id"))
        if not re.fullmatch(r"[1-9][0-9]{0,18}", object_id):
            return None
        artist, title = _text(raw.get("artist_name")), _text(raw.get("name"))
        isrc = raw.get("isrc")
        dates = {"release_date": raw.get("releasedate")}
        scale = 1000
    else:
        from local_music_acquisition.source_catalog import track_url

        url = track_url(raw.get("permalink_url"), "soundcloud")
        if (
            not url
            or raw.get("kind", "track") != "track"
            or raw.get("sharing", "public") != "public"
            or raw.get("secret_token")
        ):
            return None
        object_id = url.removeprefix("https://soundcloud.com/")
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,100}/[A-Za-z0-9_-]{1,150}", object_id):
            return None
        publisher, user = raw.get("publisher_metadata"), raw.get("user")
        if not isinstance(publisher, dict):
            publisher = {}
        artist, title = _text(publisher.get("artist")), _text(raw.get("title"))
        if " - " in title:
            prefix, rest = title.split(" - ", 1)
            if not artist or artist.casefold() == prefix.casefold():
                artist, title = prefix.strip(), rest.strip()
        if not artist and isinstance(user, dict):
            artist = _text(user.get("username"))
        isrc = publisher.get("isrc")
        dates = {key: raw.get(key) for key in ("created_at", "published_at", "release_date")}
        dates["displayed_at"] = raw.get("display_date")
        scale = 1
    if not artist or not title:
        return None
    row: Row = {"object_id": object_id, "artist": artist, "title": title}
    if provider == "soundcloud":
        # Keep the mutable public path for navigation and the same track's ID for lookup.
        publication = raw.get("id")
        if type(publication) in (str, int) and re.fullmatch(r"[1-9][0-9]{0,18}", str(publication)):
            row["publication_id"] = str(publication)
    duration = raw.get("duration")
    if isinstance(duration, str) and re.fullmatch(r"[0-9]{1,8}", duration):
        duration = int(duration)
    if type(duration) is int and 0 < duration * scale <= 86_400_000:
        row["duration_ms"] = duration * scale
    if isinstance(isrc, str):
        normalized = isrc.replace("-", "").upper()
        if re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", normalized):
            row["isrc"] = normalized
    for key, value in dates.items():
        if stamp := catalogue_date(value):
            row[key] = stamp
    return row


class Catalogues:
    """Keep the request pacing and public client bootstrap for one sequential probe."""

    def __init__(self) -> None:
        self._jamendo: jamendo.CurlTransport | None = None
        self._client: SoundCloudSearchClient | None = None

    def _soundcloud(self, query: str) -> object:
        from yt_dlp import YoutubeDL
        from yt_dlp.globals import plugin_dirs

        from local_music_acquisition.providers._music_sites_worker import _SoundCloudBootstrapIE
        from local_music_acquisition.providers._yt_dlp_worker import _options
        from local_music_acquisition.search_catalogues import SoundCloudSearchClient
        from local_music_acquisition.source_client import read_client_id

        if self._client is None:
            self._client = SoundCloudSearchClient()
        proxy = None
        if "soundcloud" in os.getenv("ACQUISITION_PROXY_PROVIDERS", "").split(","):
            proxy = os.getenv("ACQUISITION_XRAY_PROXY_URL", "socks5h://127.0.0.1:10808")
        path = os.getenv("ACQUISITION_SOUNDCLOUD_CLIENT_ID")
        seed = self._client.current(read_client_id(Path(path)) if path else None)
        plugin_dirs.value = []
        options = _options(proxy) | dict(
            extract_flat=True,
            skip_download=True,
            socket_timeout=5,
            retries=0,
            extractor_retries=0,
            enable_file_urls=False,
        )
        with YoutubeDL(options, auto_init=False) as ydl:
            # The bounded SoundCloud search extractor only bootstraps public JS assets.
            search = _SoundCloudBootstrapIE(time.monotonic() + 8)
            ydl.add_info_extractor(search)
            if seed:
                search._CLIENT_ID = seed
            else:
                search.initialize()
            # Read the flat search page before yt-dlp collapses dates into timestamps.
            # Never follow next_href, dispatch a track extractor or inspect formats.
            response = search._call_api(
                search._API_V2_BASE + "search/tracks",
                None,
                query={"q": query, "linked_partitioning": 1, "offset": 0, "limit": _LIMIT},
            )
            if not isinstance(response, dict) or response.get("errors"):
                raise ValueError
            self._client.remember(search._CLIENT_ID)
            return response["collection"]

    def search(self, provider: str, query: str) -> list[Row]:
        if provider not in ("jamendo", "soundcloud") or not _text(query):
            raise ValueError("invalid_catalogue_request")
        try:
            items: object
            if provider == "jamendo":
                if self._jamendo is None:
                    self._jamendo = jamendo.CurlTransport(
                        Path(os.environ["ACQUISITION_JAMENDO_ID"]), timeout_seconds=8
                    )
                page = self._jamendo.fetch_search_response(query, limit=_LIMIT)
                items = jamendo._response_results(page, limit=_LIMIT)
            else:
                items = self._soundcloud(query)
            if not isinstance(items, list) or len(items) > _LIMIT:
                raise ValueError
            rows = []
            for item in items:
                if not isinstance(item, dict):
                    raise ValueError
                if row := _row(provider, item):
                    rows.append(row)
            return rows
        except Exception:
            # Provider errors may contain the query, URL or a credential.
            raise RuntimeError("catalogue_search_failed") from None
