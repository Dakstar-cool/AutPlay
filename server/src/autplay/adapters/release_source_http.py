"""Bounded metadata transport with no redirects, secret logging or audio requests."""

from __future__ import annotations

import json
import logging
import time
from collections.abc import Callable, Mapping
from datetime import UTC, datetime
from email.utils import parsedate_to_datetime
from typing import Any, Protocol
from urllib.parse import urlsplit

import httpx2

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
    ) -> None:
        # Last.fm supplies its key in the query, and request URLs can contain private labels.
        logging.getLogger("httpx2").setLevel(logging.WARNING)
        logging.getLogger("httpcore2").setLevel(logging.WARNING)
        self.client = client or httpx2.Client(
            timeout=httpx2.Timeout(10),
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
        self.blocked: dict[str, ReleaseSourceError] = {}
        self.cache: dict[str, dict[str, Any]] = {}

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
        if (
            parsed.scheme != "https"
            or host not in SOURCE_HOSTS
            or parsed.username
            or parsed.password
            or parsed.port not in (None, 443)
            or parsed.fragment
        ):
            raise ReleaseSourceError("url_rejected")
        if host in self.blocked:
            raise self.blocked[host]
        if body is None and url in self.cache:
            return self.cache[url]
        if self.remaining <= 0:
            raise ReleaseSourceError("request_budget_exhausted")
        self.remaining -= 1
        self.sleep(max(0, self.next_at.get(host, 0) - self.clock()))
        request_headers = dict(headers or {})
        if body is not None:
            request_headers["Content-Type"] = content_type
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
                    self.blocked[host] = error
                    raise error
                if response.status_code != 200:
                    raise ReleaseSourceError("endpoint_unavailable")
                result = bytearray()
                deadline = self.clock() + 15
                for chunk in response.iter_bytes(65536):
                    if self.stop():
                        raise ReleaseSourceError("stopping")
                    result.extend(chunk)
                    if len(result) > 4 * 1024 * 1024:
                        raise ReleaseSourceError("response_too_large")
                    if self.clock() > deadline:
                        raise ReleaseSourceError("response_timeout")
                value = json.loads(result)
                if not isinstance(value, dict):
                    raise ReleaseSourceError("schema_invalid")
                if body is None:
                    self.cache[url] = value
                return value
        except httpx2.HTTPError, OSError:
            raise ReleaseSourceError("network_unavailable") from None
        except ValueError, UnicodeError:
            raise ReleaseSourceError("schema_invalid") from None
        finally:
            self.next_at[host] = self.clock() + (1.1 if host == "musicbrainz.org" else 0.25)
