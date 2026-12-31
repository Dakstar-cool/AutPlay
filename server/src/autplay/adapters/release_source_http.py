"""Bounded metadata transport with no redirects, secret logging or audio requests."""

from __future__ import annotations

import json
import logging
import math
import re
import time
from collections.abc import Callable, Mapping
from datetime import UTC, datetime
from email.utils import parsedate_to_datetime
from typing import Any, Protocol
from urllib.parse import urlsplit

import httpx2

from autplay.domain.web_artwork import release_lookup_url
from autplay.runtime.settings import load_api_settings

CHART_PAGES = {
    "zvyki": "https://zvyki.com/",
    "zvukofon": "https://muz.zvukofon.com/",
    # The canonical landing page currently linked by lightaudio.ru.
    "lightaudio": "https://web.ligaudio.ru/",
    "morsmusic": "https://ruo.morsmusic.org/",
}

SOURCE_HOSTS = frozenset(
    {
        "rss.marketingtools.apple.com",
        "api.listenbrainz.org",
        "musicbrainz.org",
        "api.deezer.com",
        "ws.audioscrobbler.com",
        "accounts.spotify.com",
        "api.spotify.com",
        "api.chartmetric.com",
    }
)


class ReleaseSourceError(RuntimeError):
    """Only stable codes leave this boundary; URLs may contain API credentials."""

    def __init__(self, code: str, *, retry_after: int = 60) -> None:
        self.code = code
        self.retry_after = max(1, min(retry_after, 86400))
        super().__init__(code)


class ReleaseHttp(Protocol):
    def json(
        self,
        url: str,
        *,
        headers: Mapping[str, str] | None = None,
        body: bytes | None = None,
        content_type: str = "application/json",
    ) -> dict[str, Any]: ...


def retry_after(value: str | None) -> int:
    try:
        if value and value.isdigit():
            return max(1, min(int(value), 86400))
        if value:
            return max(
                1,
                min(86400, int((parsedate_to_datetime(value) - datetime.now(UTC)).total_seconds())),
            )
    except ValueError, TypeError, OverflowError:
        pass
    return 60


class PublicReleaseHttp:
    def __init__(
        self,
        *,
        client: httpx2.Client | None = None,
        clock: Callable[[], float] = time.monotonic,
        sleep: Callable[[float], None] = time.sleep,
        max_requests: int = 500,
        stop: Callable[[], bool] = lambda: False,
        artist_lookup: bool = False,
        use_metadata_proxy: bool = False,
    ) -> None:
        # Last.fm supplies its key in the query, and request URLs can contain private labels.
        logging.getLogger("httpx2").setLevel(logging.WARNING)
        logging.getLogger("httpcore2").setLevel(logging.WARNING)
        self.artist_lookup = artist_lookup
        # Only the owner's long-running metadata scan opts into the API
        # configuration. Charts, provider grants and injected clients stay isolated.
        route = (
            load_api_settings().metadata_proxy if use_metadata_proxy and client is None else None
        )
        self.client = client or httpx2.Client(
            timeout=httpx2.Timeout(4 if artist_lookup else 10),
            proxy=route.get_secret_value() if route else None,
            trust_env=route is None,
            follow_redirects=False,
            headers={
                "User-Agent": "AutPlay/1.0 (https://github.com/Dakstar-cool/AutPlay)",
                "Accept": "application/json",
            },
        )
        self.clock, self.sleep = clock, sleep
        self.remaining = max_requests
        self.stop = stop
        self.next_at: dict[str, float] = {}
        self.blocked: dict[str, tuple[float, str]] = {}
        self.cache: dict[str, dict[str, Any]] = {}

    def chart(self, source: str) -> str:
        # Fixed root pages only. Never accept a URL, query, credentials or a media path.
        if source not in CHART_PAGES:
            raise ReleaseSourceError("url_rejected")
        url = CHART_PAGES[source]
        return self._request(url, {"Accept": "text/html"}, None, chart=True).decode(
            "utf-8", "replace"
        )

    def close(self) -> None:
        self.client.close()

    def json(
        self,
        url: str,
        *,
        headers: Mapping[str, str] | None = None,
        body: bytes | None = None,
        content_type: str = "application/json",
    ) -> dict[str, Any]:
        if self.stop():
            raise ReleaseSourceError("stopping")
        parsed = urlsplit(url)
        host = parsed.hostname or ""
        # Discography requests never accept streaming, download or arbitrary catalogue
        # endpoints, even from the wider chart reader's trusted hosts.
        allowed = host in SOURCE_HOSTS
        if self.artist_lookup:
            allowed = (
                body is None
                and not headers
                and (
                    (parsed.netloc, parsed.path)
                    in {
                        ("itunes.apple.com", "/lookup"),
                        ("api.listenbrainz.org", "/1/explore/fresh-releases/"),
                        ("api.jamendo.com", "/v3.0/albums/"),
                    }
                    or (
                        parsed.netloc == "api.music.yandex.net"
                        and bool(re.fullmatch(r"/artists/[1-9][0-9]{0,16}/tracks", parsed.path))
                        and release_lookup_url(url)
                    )
                )
            )
        if (
            parsed.scheme != "https"
            or not allowed
            or parsed.username
            or parsed.password
            or parsed.port not in (None, 443)
            or parsed.fragment
        ):
            raise ReleaseSourceError("url_rejected")
        # A discography is consumed exactly once per scan. Do not retain hundreds
        # of raw tracks or query strings carrying a catalogue client ID here.
        cacheable = body is None and not self.artist_lookup
        if cacheable and url in self.cache:
            return self.cache[url]
        request_headers = dict(headers or {})
        if body is not None:
            request_headers["Content-Type"] = content_type
        payload = self._request(url, request_headers, body)
        try:
            value = json.loads(payload)
        except ValueError, UnicodeError, RecursionError:
            raise ReleaseSourceError("schema_invalid") from None
        if not isinstance(value, dict):
            raise ReleaseSourceError("schema_invalid")
        if cacheable:
            self.cache[url] = value
        return value

    def _request(
        self, url: str, request_headers: dict[str, str], body: bytes | None, *, chart: bool = False
    ) -> bytearray:
        host = urlsplit(url).hostname or ""
        if self.stop():
            raise ReleaseSourceError("stopping")
        if host in self.blocked:
            until, code = self.blocked[host]
            remaining = until - self.clock()
            if remaining > 0:
                raise ReleaseSourceError(code, retry_after=math.ceil(remaining))
            del self.blocked[host]
        if self.remaining <= 0:
            raise ReleaseSourceError("request_budget_exhausted")
        self.remaining -= 1
        self.sleep(max(0, self.next_at.get(host, 0) - self.clock()))
        try:
            with self.client.stream(
                "POST" if body is not None else "GET",
                url,
                headers=request_headers,
                content=body,
            ) as response:
                if response.status_code in (401, 403):
                    raise ReleaseSourceError("access_denied")
                if response.status_code in (429, 503):
                    error = ReleaseSourceError(
                        "rate_limited"
                        if response.status_code == 429
                        else "temporarily_unavailable",
                        retry_after=retry_after(response.headers.get("Retry-After")),
                    )
                    self.blocked[host] = (self.clock() + error.retry_after, error.code)
                    raise error
                if response.status_code != 200:
                    raise ReleaseSourceError("endpoint_unavailable")
                if (
                    chart
                    and response.headers.get("content-type", "").split(";")[0].strip().lower()
                    != "text/html"
                ):
                    raise ReleaseSourceError("schema_invalid")
                result = bytearray()
                deadline = self.clock() + (5 if self.artist_lookup else 15)
                for chunk in response.iter_bytes(65536):
                    if self.stop():
                        raise ReleaseSourceError("stopping")
                    result.extend(chunk)
                    if len(result) > 4 * 1024 * 1024:
                        raise ReleaseSourceError("response_too_large")
                    if self.clock() > deadline:
                        raise ReleaseSourceError("response_timeout")
                return result
        except httpx2.HTTPError, OSError:
            raise ReleaseSourceError("network_unavailable") from None
        except ValueError, UnicodeError:
            raise ReleaseSourceError("schema_invalid") from None
        finally:
            self.next_at[host] = self.clock() + (1.1 if host == "musicbrainz.org" else 0.25)
