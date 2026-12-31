"""Private, bounded SoundCloud/Bandcamp search and file acquisition worker."""

from __future__ import annotations

import json
import math
import re
import shutil
import subprocess
import sys
import tempfile
import time
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

import requests
from yt_dlp import YoutubeDL
from yt_dlp.extractor.bandcamp import BandcampIE
from yt_dlp.extractor.soundcloud import SoundcloudIE, SoundcloudSearchIE
from yt_dlp.globals import plugin_dirs
from yt_dlp.utils import DownloadError

from .. import network_budget
from ..acoustic_gate import check_candidate
from ..acquisition_policy import album_edit_conflict, has_non_track_label, track_duration_allowed
from ..audio_validation import audio_duration
from ..http_identity import USER_AGENT
from ..matching import SEARCH_LIMIT, candidate_matches, normalize
from ..recording import TOLERANCE, RecordingMismatch, check_recording, check_tags, duration_support
from ..source_catalog import track_url as _track_url
from ..source_client import valid_client_id
from ..source_metadata import confirmed_publication, yt_dlp_metadata
from . import _soundcloud_hls
from ._yt_dlp_worker import _content_ref, _download_transport, _options, _probe_audio, _size_hook
from .hitmo import _looks_like_audio, _publish_exclusive, _safe_filename

_EXTRACTORS = {"soundcloud": "Soundcloud", "bandcamp": "Bandcamp"}
_AUDIO_EXTENSIONS = frozenset({"mp3", "flac", "wav", "m4a", "ogg", "opus"})
_ORIGINAL_FORMATS = {
    "mp3-320": 100,
    "mp3-v0": 90,
    "flac": 80,
    "wav": 70,
    "aac-hi": 60,
    "vorbis": 50,
    "falac": 40,
}
_METADATA_LIMIT = 3
_SEARCH_BYTES = 2 * 1024 * 1024


def _stream_hint(versions: object) -> int:
    """Public format hints order metadata lookups, never authorize a download."""
    best = 0
    if not isinstance(versions, list):
        return best
    for item in versions:
        if not isinstance(item, dict) or item.get("snipped") or item.get("has_drm"):
            continue
        fmt = item.get("format")
        if not isinstance(fmt, dict) or fmt.get("protocol") not in ("hls", "progressive"):
            continue
        preset = item.get("preset")
        if not isinstance(preset, str):
            continue
        match = re.fullmatch(r"(?:aac|mp3|opus)_([1-9][0-9]{1,2})k", preset)
        if match:
            best = max(best, int(match[1]))
        elif preset == "mp3_0_0":
            best = max(best, 128)
    return best


class _SoundCloudTrackIE(SoundcloudIE):  # type: ignore[misc]
    """Keep the supplied cover without a HEAD probe for an alternate image."""

    @classmethod
    def ie_key(cls) -> str:
        return "Soundcloud"

    def _extract_thumbnails(self, info: dict[str, Any]) -> list[dict[str, str]]:
        cover = info.get("artwork_url")
        if isinstance(cover, str) and re.fullmatch(
            r"https://[a-z0-9.-]+\.sndcdn\.com/[a-zA-Z0-9_./-]{1,512}", cover
        ):
            return [{"url": cover}]
        return []


class _SoundCloudSearchIE(SoundcloudSearchIE):  # type: ignore[misc]
    """Flat results need no artwork."""

    def _extract_thumbnails(self, info: object) -> None:
        # The pinned extractor otherwise sends a HEAD request per search result.
        return None

    def _extract_info_dict(self, info: dict[str, Any], *args: Any, **kwargs: Any) -> dict[str, Any]:
        row = dict(super()._extract_info_dict(info, *args, **kwargs))
        if isinstance(info.get("artwork_url"), str):
            row["search_image"] = info["artwork_url"]
        publisher = info.get("publisher_metadata")
        if isinstance(publisher, dict):
            isrc = publisher.get("isrc")
            if isinstance(isrc, str) and re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", isrc):
                row["soundcloud_isrc"] = True
        media = info.get("media")
        versions = media.get("transcodings") if isinstance(media, dict) else None
        row["soundcloud_rate_hint"] = _stream_hint(versions)
        row["soundcloud_original_hint"] = (
            info.get("downloadable") is True and info.get("has_downloads_left") is not False
        )
        if (
            not info.get("downloadable")
            and isinstance(versions, list)
            and versions
            and all(
                isinstance(v, dict)
                and isinstance(v.get("format"), dict)
                and str(v["format"].get("protocol")).startswith(("ctr-", "cbc-"))
                for v in versions
            )
        ):
            row["soundcloud_drm_only"] = True
        # A short duration alone is not evidence that a recording is a preview.
        if info.get("policy") == "SNIP" or (
            isinstance(versions, list)
            and versions
            and all(isinstance(v, dict) and v.get("snipped") is True for v in versions)
        ):
            row["soundcloud_preview"] = True
        return row


class _SoundCloudBootstrapIE(_SoundCloudSearchIE):
    """Only initialize the public web client, with a small startup request budget."""

    def __init__(self, deadline: float) -> None:
        super().__init__()
        self.deadline = deadline
        self.remaining = 5

    def _download_webpage(self, url: str, *args: Any, **kwargs: Any) -> object:
        if self.remaining <= 0 or time.monotonic() >= self.deadline:
            raise TimeoutError
        if url != "https://soundcloud.com/" and not re.fullmatch(
            r"https://a-v2\.sndcdn\.com/assets/[\w./-]{1,256}\.js", url
        ):
            raise ValueError("unexpected bootstrap resource")
        self.remaining -= 1
        return super()._download_webpage(url, *args, **kwargs)


@contextmanager
def _web_client(
    ydl: Any, request: dict[str, Any], session: dict[str, str] | None
) -> Iterator[None]:
    try:
        yield
    finally:
        if (
            session is not None
            and request.get("provider") == "soundcloud"
            and request.get("share_web_client") is True
        ):
            value = ydl.cache.load("soundcloud", "client_id")
            if valid_client_id(value) and value != request.get("soundcloud_client_id"):
                session["web_client_id"] = value


class _NativeBandcampIE(BandcampIE):  # type: ignore[misc]
    """Keep native membership IDs from the same page the pinned extractor verifies."""

    _native_membership: dict[str, object]
    _page_client: requests.Session
    _free_page: str | None = None

    @classmethod
    def ie_key(cls) -> str:
        return "Bandcamp"

    def _download_webpage(self, url: str, *args: Any, **kwargs: Any) -> str:
        """Use the same bounded public HTML transport as catalogue search."""
        if not isinstance(url, str) or not (
            _track_url(url, "bandcamp") == url or url == self._free_page
        ):
            raise _SourceError("source_url_invalid")
        try:
            with self._page_client.get(
                url, timeout=(9, 15), stream=True, allow_redirects=False
            ) as response:
                if response.status_code in {401, 403, 429, 451}:
                    raise _SourceError("source_access_restricted")
                if response.status_code != 200 or not response.headers.get(
                    "Content-Type", ""
                ).startswith("text/html"):
                    raise _SourceError("metadata_failed")
                body = bytearray()
                for block in response.iter_content(64 * 1024):
                    body.extend(block)
                    if len(body) > _SEARCH_BYTES:
                        raise _SourceError("metadata_failed")
                page = body.decode("utf-8")
                if re.search(r"<title>\s*Client Challenge\s*</title>", page, re.I):
                    raise _SourceError("source_access_restricted")
                return page
        except requests.Timeout as error:
            raise _SourceError("metadata_timeout") from error
        except (requests.RequestException, UnicodeError) as error:
            raise _SourceError("metadata_failed") from error

    def _extract_data_attr(
        self, webpage: str, video_id: str, attr: str = "tralbum", fatal: bool = True
    ) -> Any:
        result = super()._extract_data_attr(webpage, video_id, attr, fatal)
        if attr == "tralbum" and isinstance(result, dict):
            current = result.get("current")
            if isinstance(current, dict) and current.get("type") == "track":
                self._native_membership = {
                    "native_album_id": current.get("album_id"),
                    "native_artist_id": current.get("band_id"),
                    "native_art_id": current.get("art_id") or result.get("art_id"),
                    "track_id": current.get("id"),
                }
            if result.get("freeDownloadPage"):
                page = result["freeDownloadPage"]
                if (
                    not isinstance(current, dict)
                    or not self._native_membership.get("track_id")
                    or current.get("require_email")
                    or current.get("minimum_price") not in (0, None)
                    or str(result.get("id")) != str(current["id"])
                    or not isinstance(page, str)
                    or not page.startswith("https://bandcamp.com/download?")
                    or _media_url(page, "bandcamp") != page
                ):
                    raise _SourceError("original_download_unavailable", miss=True)
                self._free_page = page
        if attr == "blob" and isinstance(result, dict):
            items = result.get("digital_items") or result.get("download_items")
            if not isinstance(items, list) or not items or not isinstance(items[0], dict):
                raise _SourceError("original_download_unavailable", miss=True)
            item = items[0]
            if (
                item.get("type") != "track"
                or not self._free_page
                or str(item.get("item_id")) != str(self._native_membership.get("track_id"))
            ):
                raise _SourceError("exact_match_not_found", miss=True)
            downloads = item.get("downloads")
            if not isinstance(downloads, dict):
                raise _SourceError("original_download_unavailable", miss=True)
            # Ask the native extractor for one artist-offered original only.
            for name in sorted(_ORIGINAL_FORMATS, key=_ORIGINAL_FORMATS.__getitem__, reverse=True):
                fmt = downloads.get(name)
                if not isinstance(fmt, dict):
                    continue
                link = _media_url(fmt.get("url"), "bandcamp")
                if link and urlsplit(link).path == "/download/track":
                    item["downloads"] = {name: dict(fmt, url=link)}
                    break
            else:
                raise _SourceError("original_download_unavailable", miss=True)
        return result

    def _real_extract(self, url: str) -> dict[str, Any]:
        self._native_membership = {}
        self._free_page = None
        with requests.Session() as client:
            client.trust_env = False
            client.headers.update({"User-Agent": USER_AGENT})
            proxy = self.get_param("proxy") if self._downloader else None
            if proxy:
                client.proxies.update({"http": proxy, "https": proxy})
            self._page_client = client
            result: dict[str, Any] = super()._real_extract(url)
        if str(result.get("id")) == str(self._native_membership.get("track_id")):
            result.update(
                {key: value for key, value in self._native_membership.items() if key != "track_id"}
            )
        return result


class _SourceError(RuntimeError):
    def __init__(self, code: str, *, miss: bool = False) -> None:
        super().__init__(code)
        self.code = code
        self.status = "miss" if miss else "failed"


def _candidate(info: object, provider: str) -> tuple[dict[str, Any], str] | None:
    if not isinstance(info, dict):
        return None
    extractor = info.get("ie_key") or info.get("extractor_key")
    if extractor != _EXTRACTORS[provider] or not re.fullmatch(r"[0-9]{1,24}", str(info.get("id"))):
        return None
    if has_non_track_label(info.get("title"), info.get("track"), info.get("album")):
        return None
    url = _track_url(info.get("webpage_url"), provider)
    return (info, url) if url else None


def _matches(info: dict[str, Any], artist: str, title: str) -> bool:
    # Publisher recording tags take precedence over uploader/channel display names.
    tags = dict(info)
    if not tags.get("artist") and tags.get("artists"):
        tags["artist"] = tags["artists"]
    return candidate_matches(tags, artist=artist, title=title)


_EXTRA_VERSION = re.compile(
    r"\b(?:mash\s*up|bootleg|nightcore|8d|reverb|loop(?:ed)?|on repeat|"
    r"clean|explicit|sped up|pitch(?:ed)? (?:up|down)|rework)\b"
)


def _soundcloud_version(info: dict[str, Any], artist: str, title: str) -> bool:
    """Publisher tags may omit the edit advertised on the publication or album."""
    wanted = normalize(f"{artist} {title}")
    for label in (info.get("title"), info.get("album")):
        if not isinstance(label, str):
            continue
        if album_edit_conflict(label, title, artist):
            return False
        if set(_EXTRA_VERSION.findall(normalize(label))) - set(_EXTRA_VERSION.findall(wanted)):
            return False
    return True


def _bandcamp_search(
    artist: str, title: str, proxy_url: str | None = None, *, timeout: float = 15
) -> list[dict[str, Any]]:
    # This public search endpoint avoids interpreting the HTML search interstitial as a miss.
    with requests.Session() as session:
        session.trust_env = False
        if proxy_url:
            session.proxies.update({"http": proxy_url, "https": proxy_url})
        try:
            with session.post(
                "https://bandcamp.com/api/bcsearch_public_api/1/autocomplete_elastic",
                json={
                    "search_text": f"{artist} {title}".strip(),
                    "search_filter": "t",
                    "full_page": True,
                },
                timeout=(min(10, timeout), timeout),
                stream=True,
                allow_redirects=False,
            ) as response:
                if response.status_code in {401, 403, 429}:
                    raise _SourceError("search_access_restricted")
                if response.status_code != 200:
                    raise _SourceError("search_failed")
                if "application/json" not in response.headers.get("Content-Type", ""):
                    raise _SourceError("search_response_invalid")
                payload = bytearray()
                for chunk in response.iter_content(64 * 1024):
                    payload.extend(chunk)
                    if len(payload) > _SEARCH_BYTES:
                        raise _SourceError("search_response_too_large")
                document = json.loads(payload)
        except (requests.RequestException, ValueError) as error:
            raise _SourceError("search_failed") from error
    auto = document.get("auto") if isinstance(document, dict) else None
    results = auto.get("results") if isinstance(auto, dict) else None
    if not isinstance(results, list):
        raise _SourceError("search_response_invalid")
    entries = []
    for row in results[:SEARCH_LIMIT]:
        if not isinstance(row, dict) or row.get("type") != "t":
            continue
        entries.append(
            {
                "id": str(row.get("id")),
                "ie_key": "Bandcamp",
                "artist": row.get("band_name"),
                "search_image": row.get("img"),
                "track": row.get("name"),
                "duration": row.get("duration"),
                "webpage_url": row.get("item_url_path"),
            }
        )
    return entries


def _translate_error(error: DownloadError) -> _SourceError:
    # Inspect locally; raw extractor messages can contain signed URLs and never cross the worker.
    message = str(error).casefold()
    if "timed out" in message or "timeout" in message:
        return _SourceError("metadata_timeout")
    if "certificate" in message or "sslerror" in message:
        return _SourceError("metadata_tls_failed")
    if "drm" in message:
        return _SourceError("drm_protected", miss=True)
    if any(
        marker in message
        for marker in (
            "not available in your country",
            "geo restricted",
            "track is not available",
            "track not found",
        )
    ):
        return _SourceError("source_unavailable", miss=True)
    if any(
        marker in message
        for marker in (
            "client challenge",
            "captcha",
            "http error 403",
            "http error 429",
            "sign in",
            "log in",
        )
    ):
        return _SourceError("source_access_restricted")
    return _SourceError("metadata_failed")


def _search_error(error: DownloadError) -> _SourceError:
    message = str(error).casefold()
    for markers, code in (
        (("timed out", "timeout"), "search_timeout"),
        (("http error 503", "http error 502"), "search_service_unavailable"),
        (("http error 403", "http error 429", "captcha"), "search_access_restricted"),
        (("certificate", "sslerror"), "search_tls_failed"),
        (("client id", "client_id"), "search_client_id_unavailable"),
        (("unsupported url", "no suitable extractor"), "search_extractor_unavailable"),
        (("requested format",), "search_format_unavailable"),
    ):
        if any(marker in message for marker in markers):
            return _SourceError(code)
    return _SourceError("search_failed")


def _formats(info: dict[str, Any], provider: str) -> list[dict[str, Any]]:
    raw_formats = info.get("formats")
    if not isinstance(raw_formats, list):
        raise _SourceError("source_unavailable", miss=True)
    available = []
    preview = unsupported = False
    for fmt in raw_formats:
        if not isinstance(fmt, dict):
            continue
        identity = str(fmt.get("format_id", ""))
        if (
            "preview" in identity.casefold()
            or "preview" in str(fmt.get("format_note", "")).casefold()
        ):
            preview = True
            continue
        if (
            fmt.get("has_drm")
            or info.get("has_drm")
            or fmt.get("vcodec") != "none"
            or fmt.get("ext") not in _AUDIO_EXTENSIONS
            or fmt.get("protocol") not in {"http", "https", "m3u8_native"}
        ):
            unsupported = True
            continue
        if provider == "bandcamp" and identity not in _ORIGINAL_FORMATS:
            continue
        url = _media_url(fmt.get("url"), provider)
        if url is None or (
            _soundcloud_hls.supported_url(url)
            and (
                fmt.get("protocol") != "m3u8_native"
                or fmt.get("ext") != "m4a"
                or not identity.startswith("hls_aac_")
            )
        ):
            unsupported = True
            continue
        fmt = dict(fmt, url=url)
        available.append(fmt)
    if not available:
        if info.get("has_drm") or any(
            isinstance(f, dict) and f.get("has_drm") for f in raw_formats
        ):
            raise _SourceError("drm_protected", miss=True)
        code = "original_download_unavailable"
        if provider == "soundcloud":
            code = "preview_only" if preview and not unsupported else "source_format_unsupported"
        raise _SourceError(code, miss=True)
    if provider == "bandcamp":
        return sorted(available, key=lambda f: _ORIGINAL_FORMATS[str(f["format_id"])], reverse=True)

    return sorted(available, key=_format_score, reverse=True)


def _rate(value: object) -> float:
    if isinstance(value, (int, float)) and not isinstance(value, bool) and 0 < value <= 4096:
        return float(value)
    return 0.0


def _format_score(fmt: dict[str, Any]) -> tuple[bool, float, bool]:
    # Artist-enabled original, then bitrate, then a direct MP3 within a publication.
    return (
        fmt.get("format_id") == "download",
        _rate(fmt.get("abr")),
        fmt.get("ext") == "mp3" and fmt.get("protocol") in {"http", "https"},
    )


def _media_url(value: object, provider: str) -> str | None:
    if not isinstance(value, str) or re.search(r"[\x00-\x20\x7f\\#]", value):
        return None
    if provider == "soundcloud" and _soundcloud_hls.supported_url(value):
        return value
    try:
        parsed = urlsplit(value)
        roots = (
            ("sndcdn.com", "soundcloud.com")
            if provider == "soundcloud"
            else ("bcbits.com", "bandcamp.com")
        )
        host = parsed.hostname or ""
        if (
            parsed.scheme not in {"https", "http"}
            or parsed.username is not None
            or parsed.password is not None
            or parsed.port is not None
            or parsed.fragment
            or not any(host == root or host.endswith("." + root) for root in roots)
        ):
            return None
        return parsed._replace(scheme="https").geturl()
    except ValueError:
        return None


def _duration_gap(info: dict[str, Any], expected: float) -> float:
    value = info.get("duration")
    if (
        not isinstance(value, (int, float))
        or isinstance(value, bool)
        or not math.isfinite(value)
        or value <= 0
    ):
        return math.inf
    return abs(float(value) - expected)


def _soundcloud_order(
    entries: list[Any], artist: str, title: str, expected: float | None
) -> list[dict[str, Any]]:
    # Rank flat search data before the bounded, more expensive detail requests.
    matched: list[dict[str, Any]] = []
    seen: set[tuple[str, str]] = set()
    for raw in entries[:SEARCH_LIMIT]:
        candidate = _candidate(raw, "soundcloud")
        if candidate is None or not _matches(candidate[0], artist, title):
            continue
        info, url = candidate
        if not _soundcloud_version(info, artist, title):
            continue
        seconds = _duration_gap(info, 0)
        if math.isfinite(seconds) and (
            seconds < 10 or not track_duration_allowed(seconds, expected)
        ):
            continue
        gap = _duration_gap(info, expected) if expected is not None else 0.0
        if math.isfinite(gap) and gap > TOLERANCE:
            continue
        key = (str(info["id"]), url)
        if key not in seen:
            seen.add(key)
            matched.append(info)
    hint = (
        duration_support(
            [
                v
                for info in matched
                if not info.get("soundcloud_preview") and math.isfinite(v := _duration_gap(info, 0))
            ]
        )
        if expected is None
        else None
    )

    def rank(row: dict[str, Any]) -> tuple[bool, bool, bool, bool, float, float, bool, bool]:
        supported = hint is not None and _duration_gap(row, hint) <= TOLERANCE
        uploader = row.get("uploader")
        gap = _duration_gap(row, expected) if expected is not None else 0.0
        return (
            row.get("soundcloud_preview") is True,
            not math.isfinite(gap),
            hint is not None and not supported,
            row.get("soundcloud_original_hint") is not True,
            -_rate(row.get("soundcloud_rate_hint")),
            gap,
            row.get("soundcloud_isrc") is not True,
            not isinstance(uploader, str) or normalize(uploader) != normalize(artist),
        )

    return sorted(matched, key=rank)


def _select(
    ydl: Any,
    provider: str,
    artist: str,
    title: str,
    proxy_url: str | None = None,
    expected: float | None = None,
    rejected: frozenset[str] = frozenset(),
) -> dict[str, Any]:
    entries: Any
    if provider == "bandcamp":
        entries = (
            _bandcamp_search(artist, title, proxy_url)
            if proxy_url
            else _bandcamp_search(artist, title)
        )
    else:
        try:
            search = ydl.extract_info(f"scsearch{SEARCH_LIMIT}:{artist} {title}", download=False)
        except DownloadError as error:
            raise _search_error(error) from error
        entries = search.get("entries") if isinstance(search, dict) else None
        if not isinstance(entries, list):
            raise _SourceError("search_response_invalid")
        entries = _soundcloud_order(entries, artist, title, expected)
    inspected = 0
    best: dict[str, Any] | None = None
    best_rate = -1.0
    last_miss = _SourceError("exact_match_not_found", miss=True)
    for raw in entries[:SEARCH_LIMIT]:
        candidate = _candidate(raw, provider)
        if candidate is None or not _matches(candidate[0], artist, title):
            continue
        if str(candidate[0]["id"]) in rejected:
            continue
        if provider == "soundcloud" and candidate[0].get("soundcloud_drm_only") is True:
            last_miss = _SourceError("drm_protected", miss=True)
            continue
        if best is not None:
            row = candidate[0]
            hint = _rate(row.get("soundcloud_rate_hint"))
            # Avoid extra detail requests when a lower stream is advertised.
            # For an unknown low-rate alternative, check within the existing budget.
            if row.get("soundcloud_preview") or (
                not row.get("soundcloud_original_hint")
                and (hint <= best_rate if hint else best_rate >= 160)
            ):
                continue
        inspected += 1
        try:
            detail = ydl.extract_info(candidate[1], download=False)
        except DownloadError as error:
            translated = _translate_error(error)
            if translated.status != "miss":
                raise translated from error
            last_miss = translated
        else:
            verified = _candidate(detail, provider)
            if (
                verified is not None
                and str(detail["id"]) == str(candidate[0]["id"])
                and verified[1] == candidate[1]
                and _matches(detail, artist, title)
                and (
                    provider != "soundcloud"
                    or (
                        _soundcloud_version(detail, artist, title)
                        and _duration_gap(detail, 0) >= 10
                        and track_duration_allowed(_duration_gap(detail, 0), expected)
                        and (expected is None or _duration_gap(detail, expected) <= TOLERANCE)
                    )
                )
            ):
                try:
                    fmt = _formats(detail, provider)[0]
                    selected = dict(detail, formats=[fmt])
                    original, rate, _ = _format_score(fmt)
                    if provider != "soundcloud" or original or expected is None:
                        return selected
                    # Only compare validated, full-length publications within tolerance.
                    # Preserve the earlier candidate on ties. Do not fetch multiple files.
                    if rate > best_rate:
                        best, best_rate = selected, rate
                except _SourceError as error:
                    last_miss = error
            else:
                last_miss = _SourceError("source_unavailable", miss=True)
        if inspected >= _METADATA_LIMIT:
            break
    if best is not None:
        return best
    raise last_miss


def _select_url(ydl: Any, provider: str, artist: str, title: str, url: str) -> dict[str, Any]:
    if _track_url(url, provider) != url:
        raise _SourceError("source_url_invalid")
    try:
        detail = ydl.extract_info(url, download=False)
    except DownloadError as error:
        raise _translate_error(error) from error
    verified = _candidate(detail, provider)
    if verified is None or verified[1] != url or not _matches(verified[0], artist, title):
        raise _SourceError("exact_match_not_found", miss=True)
    return dict(verified[0], formats=[_formats(verified[0], provider)[0]])


def _download(request: dict[str, Any], session: dict[str, str] | None = None) -> dict[str, Any]:
    try:
        with _download_transport(request.get("proxy_url")):
            return _download_track(request, session)
    except network_budget.BudgetUnavailable:
        return {"status": "failed", "code": "network_budget_unavailable"}


def _download_track(
    request: dict[str, Any], session: dict[str, str] | None = None
) -> dict[str, Any]:
    rejected: set[str] = set()
    while True:
        try:
            return _attempt(request, session, frozenset(rejected))
        except _Rejected as error:
            if error.identifier in rejected:
                raise _SourceError(error.code, miss=True) from error
            rejected.add(error.identifier)
            if request.get("source_url") is not None or len(rejected) >= 3:
                raise _SourceError(error.code, miss=True) from error


class _Rejected(_SourceError):
    def __init__(self, identifier: str, code: str) -> None:
        super().__init__(code, miss=True)
        self.identifier = identifier


def _attempt(
    request: dict[str, Any], session: dict[str, str] | None, rejected: frozenset[str]
) -> dict[str, Any]:
    provider, artist, title = request.get("provider"), request.get("artist"), request.get("title")
    max_bytes, output_value = request.get("max_bytes"), request.get("output_directory")
    if (
        not isinstance(provider, str)
        or provider not in _EXTRACTORS
        or not isinstance(artist, str)
        or not artist.strip()
        or len(artist) > 2048
        or not isinstance(title, str)
        or not title.strip()
        or len(title) > 2048
        or not isinstance(output_value, str)
        or not output_value
        or type(max_bytes) is not int
        or not 1024 <= max_bytes <= 1024 * 1024 * 1024
    ):
        raise _SourceError("request_invalid")
    source_url = request.get("source_url")
    requested_duration = request.get("expected_duration_seconds")
    if requested_duration is not None and (
        type(requested_duration) not in (float, int)
        or not math.isfinite(requested_duration)
        or requested_duration <= 0
    ):
        raise _SourceError("request_invalid")
    if "source_url" in request and _track_url(source_url, provider) != source_url:
        raise _SourceError("source_url_invalid")
    if "source_url" in request and not isinstance(source_url, str):
        raise _SourceError("source_url_invalid")
    client_id = request.get("soundcloud_client_id")
    if client_id is not None and (provider != "soundcloud" or not valid_client_id(client_id)):
        raise _SourceError("client_id_invalid")
    if not shutil.which("ffmpeg") or not shutil.which("ffprobe"):
        raise _SourceError("ffmpeg_unavailable")
    options = _options(request.get("proxy_url")) | {
        "extract_flat": "in_playlist",
        "playlistend": SEARCH_LIMIT,
        "retries": 0,
        "fragment_retries": 0,
        "extractor_retries": 0,
        "enable_file_urls": False,
    }
    with tempfile.TemporaryDirectory(prefix=f"local-music-{provider}-") as temporary_value:
        temporary = Path(temporary_value)
        if provider == "soundcloud":
            options["cachedir"] = str(temporary / "client-cache")
        options.update(
            {
                "outtmpl": str(temporary / "%(id)s.%(ext)s"),
                "format": "bestaudio",
                "max_filesize": max_bytes,
                "overwrites": False,
                "continuedl": False,
                "progress_hooks": [_size_hook(max_bytes)],
            }
        )
        # Register only the source's built-in extractors; no Generic or third-party dispatch.
        with YoutubeDL(options, auto_init=False) as ydl, _web_client(ydl, request, session):
            if client_id is not None:
                ydl.cache.store("soundcloud", "client_id", client_id)
            for extractor in (
                (_SoundCloudTrackIE, _SoundCloudSearchIE)
                if provider == "soundcloud"
                else (_NativeBandcampIE,)
            ):
                ydl.add_info_extractor(extractor())
            selected = (
                _select_url(ydl, provider, artist, title, source_url)
                if source_url is not None
                else _select(
                    ydl,
                    provider,
                    artist,
                    title,
                    request.get("proxy_url"),
                    requested_duration,
                    rejected,
                )
            )
            if provider == "soundcloud" and (
                not _soundcloud_version(selected, artist, title)
                or _duration_gap(selected, 0) < 10
                or not track_duration_allowed(_duration_gap(selected, 0), requested_duration)
                or (
                    requested_duration is not None
                    and _duration_gap(selected, requested_duration) > TOLERANCE
                )
            ):
                raise _SourceError("exact_match_not_found", miss=True)
            expected = request.get("expected_duration_seconds") or selected.get("duration")
            if (
                isinstance(expected, bool)
                or not isinstance(expected, (int, float))
                or not math.isfinite(expected)
                or expected <= 0
            ):
                raise _SourceError("duration_unknown")
            selected_id = selected.get("id")
            try:
                # Only consume the format already verified above.
                media = selected["formats"][0]["url"]
                if provider == "soundcloud" and _soundcloud_hls.supported_url(media):
                    # The verified format is consumed directly, without a second extractor.
                    final = selected
                    _soundcloud_hls.download(
                        media, temporary, expected, max_bytes, request.get("proxy_url")
                    )
                else:
                    final = ydl.process_ie_result(selected, download=True)
            except _soundcloud_hls.MediaError as error:
                raise _SourceError(str(error), miss=str(error) == "drm_protected") from None
            except DownloadError as error:
                raise _SourceError("download_failed") from error
            if provider == "soundcloud" and (
                not confirmed_publication(provider, selected_id, final)
                or not confirmed_publication(provider, selected_id, selected)
            ):
                raise _SourceError("download_result_invalid")
        candidates = [
            p
            for p in temporary.iterdir()
            if p.is_file() and p.suffix.removeprefix(".") in _AUDIO_EXTENSIONS
        ]
        if len(candidates) != 1:
            raise _SourceError("download_result_invalid")
        source = candidates[0]
        if (
            not 0 < source.stat().st_size <= max_bytes
            or not _looks_like_audio(source)
            or not _probe_audio(source)
        ):
            raise _SourceError("downloaded_content_invalid")
        try:
            actual = audio_duration(
                source,
                expected_seconds=selected.get("duration") if provider == "soundcloud" else expected,
            )
            if provider == "soundcloud":
                check_recording(source, actual, requested_duration)
                check_tags(source, artist, title)
            decoded = subprocess.run(
                [
                    "ffmpeg",
                    "-nostdin",
                    "-v",
                    "error",
                    "-xerror",
                    "-i",
                    str(source),
                    "-map",
                    "0:a:0",
                    "-f",
                    "null",
                    "-",
                ],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=60,
                check=False,
            )
        except RecordingMismatch as error:
            if provider == "soundcloud":
                raise _Rejected(str(selected["id"]), str(error)) from error
            raise _SourceError(str(error), miss=True) from error
        except (ValueError, subprocess.SubprocessError) as error:
            raise _SourceError("downloaded_content_invalid") from error
        if decoded.returncode:
            raise _SourceError("downloaded_content_invalid")
        if provider == "soundcloud":
            try:
                check_candidate(source, artist, title, actual, provider)
            except RecordingMismatch as error:
                raise _Rejected(str(selected["id"]), str(error)) from error
            except RuntimeError as error:
                raise _SourceError("acoustic_verifier_unavailable") from error
        output = Path(output_value)
        output.mkdir(parents=True, exist_ok=True)
        published = _publish_exclusive(
            source, output, _safe_filename(f"{artist} - {title}{source.suffix}")
        )
        return {
            "status": "downloaded",
            "artifact_ref": _content_ref(published),
            "expected_duration_seconds": expected,
            "source_metadata": yt_dlp_metadata(selected, provider=provider),
        }


def _refresh_client_id() -> dict[str, str]:
    with tempfile.TemporaryDirectory(prefix="soundcloud-client-") as temporary:
        options = _options() | {"cachedir": temporary, "retries": 0, "extractor_retries": 0}
        with YoutubeDL(options, auto_init=False) as ydl:
            extractor = SoundcloudIE()
            ydl.add_info_extractor(extractor)
            try:
                extractor.initialize()
            except DownloadError as error:
                raise _translate_error(error) from error
            value = ydl.cache.load("soundcloud", "client_id")
            if not valid_client_id(value):
                raise _SourceError("client_id_unavailable")
            return {"status": "configured", "client_id": str(value)}


def main() -> int:
    plugin_dirs.value = []
    session: dict[str, str] = {}
    try:
        raw = sys.stdin.read(32 * 1024 + 1)
        if len(raw) > 32 * 1024:
            raise _SourceError("request_invalid")
        request = json.loads(raw)
        if not isinstance(request, dict):
            raise _SourceError("request_invalid")
        response = (
            _refresh_client_id()
            if request.get("action") == "refresh_client_id"
            else _download(request, session)
        )
    except _SourceError as error:
        response = {"status": error.status, "code": error.code}
    except (ValueError, TypeError):
        response = {"status": "failed", "code": "request_invalid"}
    except OSError:
        response = {"status": "failed", "code": "operational_failure"}
    if response["status"] in {"downloaded", "miss"}:
        response.update(session)
    sys.stdout.write(json.dumps(response, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
