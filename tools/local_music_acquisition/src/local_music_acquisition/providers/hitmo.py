"""Fail-closed Hitmo matching CLI for sequential authorized downloads."""

from __future__ import annotations

import argparse as _argparse
import asyncio as _asyncio
import contextlib as _contextlib
import errno as _errno
import hashlib as _hashlib
import itertools as _itertools
import json as _json
import math as _math
import os as _os
import re as _re
import shutil as _shutil
import stat as _stat
import subprocess as _subprocess
import tempfile as _tempfile
import threading as _threading
import time as _time
import unicodedata as _unicodedata
import uuid as _uuid
from collections.abc import AsyncIterator as _AsyncIterator
from collections.abc import Awaitable as _Awaitable
from collections.abc import Callable as _Callable
from pathlib import Path as _Path
from typing import Any as _Any
from typing import cast as _cast
from urllib.parse import urlsplit as _urlsplit

from playwright.async_api import Error as _PlaywrightError
from playwright.async_api import TimeoutError as _PlaywrightTimeoutError
from playwright.async_api import async_playwright as _async_playwright

from .. import network_budget as _network_budget
from ..acoustic_gate import EXCHANGE as _EXCHANGE
from ..acoustic_gate import check_candidate as _check_candidate
from ..acoustic_gate import current_check as _current_check
from ..audio_validation import audio_duration as _audio_duration
from ..matching import SEARCH_LIMIT as _SEARCH_LIMIT
from ..orchestrator import PlaylistDownloadError as _PlaylistDownloadError
from ..queue_store import audio_receipt as _audio_receipt
from ..queue_store import sync_directory as _sync_directory
from ..recording import RecordingMismatch as _RecordingMismatch
from ..recording import check_recording as _check_recording
from ..recording import check_tags as _check_tags
from ..recording import confirm_full_title as _confirm_full_title
from . import _hitmo_search as _http
from . import _hitmo_transfer as _transfer
from ._hitmo_search import SearchSite as _SearchSite

globals().pop("annotations", None)

_START_URL = "https://ru.hitmoz.org/"
_SITE_RECOVERY_SECONDS = 600
_TIMEOUT_RECOVERY_SECONDS = 15
_SITE_SEARCH_TIMEOUT_MS = 8_000
_DOWNLOAD_EVENT_TIMEOUT_MS = 10_000
_retry_site_at: dict[str, float] = {}
_site_delay: dict[str, int] = {}
_site_lock = _threading.Lock()
_UNAVAILABLE_SEARCH = frozenset({"results_timeout", "result_structure_unsupported"})
_UNAVAILABLE_TRANSFER = frozenset({"download_event_timeout", "download_timeout", "download_failed"})
_MAX_TRACKS = 500
_MAX_CANDIDATE_ATTEMPTS = 5
_MAX_DOWNLOAD_BYTES = 200 * 1024 * 1024
_INVALID_FILENAME = _re.compile(r'[<>:"/\\|?*\x00-\x1f]')
_RESERVED_FILENAMES = {
    "aux",
    "com1",
    "com2",
    "com3",
    "com4",
    "com5",
    "com6",
    "com7",
    "com8",
    "com9",
    "con",
    "lpt1",
    "lpt2",
    "lpt3",
    "lpt4",
    "lpt5",
    "lpt6",
    "lpt7",
    "lpt8",
    "lpt9",
    "nul",
    "prn",
}


class _HitmoError(RuntimeError):
    """Stable, credential-free failure raised by the standalone tool."""


_MODERN_SITES = (
    _SearchSite(
        "https://rus.hitmos.fm",
        ".track-list .track-item",
        ".track-item__title",
        ".track-item__artist",
        ".track-item__duration",
        "button.download-button",
        ".search-page__header",
    ),
    _SearchSite(
        "https://music.hitmo.net",
        ".__adv_list_track",
        ".__adv_name",
        ".__adv_artist",
        ".__adv_duration",
        "button.__adv_download",
        "",
        query_in_path=True,
        download_popup_domain="hitmo.net",
    ),
)


class _CorruptAudio(_transfer.TransferError):
    """An attachment passed the HTTP checks but contains unusable audio."""


def _distinct_sizes(rows: list[_http.Row], downloads: dict[int, _http.Download]) -> list[_http.Row]:
    """Prefer variety within a tier. Equal size is not proof of duplicate bytes."""
    result: list[_http.Row] = []
    for _, group in _itertools.groupby(
        rows,
        lambda row: (
            row.get("bitrate_kbps"),
            bool(row.get("verify_duration")),
            bool(row.get("verify_title")),
            bool(row.get("verify_artist")),
        ),
    ):
        seen: set[int] = set()
        later: list[_http.Row] = []
        for row in group:
            size = downloads[_cast(int, row["position"])].size
            if size is not None and size in seen:
                later.append(row)
            else:
                result.append(row)
                if size is not None:
                    seen.add(size)
        result.extend(later)
    return result


class _CandidateRetries:
    """One budget per requested recording, across search variants and sites."""

    def __init__(self) -> None:
        self.nearby: list[tuple[_SearchSite, _http.Row, _http.Download]] = []
        self.conflicts = 0
        self.corrupt = 0
        self.attempts = 0
        self.seen: set[tuple[object, ...]] = set()

    def tried(
        self, site: _SearchSite | None, row: _http.Row, target: _http.Download | None
    ) -> bool:
        origin = site.origin if site else _START_URL
        keys: set[tuple[object, ...]]
        if target is not None:
            # The same attachment can move between an origin's two download hosts.
            keys = {(origin, "path", _urlsplit(target.url).path)}
            if target.track_id is not None:
                keys.add((origin, "id", target.track_id))
        else:
            keys = {
                (
                    origin,
                    "row",
                    row["position"],
                    row["artist"],
                    row["title"],
                    row.get("duration_seconds"),
                )
            }
        duplicate = not self.seen.isdisjoint(keys)
        self.seen.update(keys)
        return duplicate


class _RunState:
    def __init__(self, run_dir: _Path, *, capture_screenshots: bool) -> None:
        self.run_dir = run_dir
        self.screenshots = run_dir / "screenshots"
        self.capture_screenshots = capture_screenshots
        self.candidate_sink: list[dict[str, object]] | None = None
        if capture_screenshots:
            self.screenshots.mkdir(parents=True, exist_ok=True)
        self.client: _http.SearchClient | None = None
        self.expected_seconds: float | None = None
        self.candidates = _CandidateRetries()
        self.open_page: _Callable[[], _Awaitable[_Any]] | None = None
        self.log_path = run_dir / "final_script_log.txt"
        self.log_path.write_text("", encoding="utf-8")
        self.step = 0

    def params(self, values: dict[str, object]) -> None:
        rendered = " ".join(f"{name}={value}" for name, value in values.items())
        self._write(f"step 0 params: {rendered}")

    def action(self, message: str) -> int:
        self.step += 1
        self._write(f"step {self.step} action: {message}")
        return self.step

    def final(self, summary: dict[str, object]) -> None:
        self._write(f"FINAL_RESPONSE: {_json.dumps(summary, ensure_ascii=True, sort_keys=True)}")

    def _write(self, line: str) -> None:
        with self.log_path.open("a", encoding="utf-8", newline="\n") as handle:
            handle.write(f"{line}\n")
        print(line)


def download_hitmo_tracks(
    title: str = "Хочу перемен",
    artist: str = "Кино",
    tracks_file: _Path | None = None,
    download_dir: _Path = _Path("downloads"),
    result_limit: int = 5,
    timeout_seconds: float = 120.0,
    max_bytes: int = _MAX_DOWNLOAD_BYTES,
    download: bool = False,
    rights_confirmed: bool = False,
    headless: bool = True,
    browser: str = "http",
    cdp_endpoint: str = "http://127.0.0.1:9222",
    evidence_screenshots: bool = False,
    candidate_sink: list[dict[str, object]] | None = None,
    expected_seconds: float | None = None,
    search_client: _http.SearchClient | None = None,
) -> dict[str, object]:
    """Find exact Hitmo matches and gate sequential authorized downloads.

    Args:
        title: Track title used when ``tracks_file`` is absent; non-empty text.
            Default: ``"Хочу перемен"``.
        artist: Track artist used when ``tracks_file`` is absent; non-empty text.
            Default: ``"Кино"``.
        tracks_file: Optional UTF-8 TSV file containing ``artist<TAB>title`` rows.
            Default: ``None``.
        download_dir: Local destination directory for completed downloads.
            Default: ``Path("downloads")``.
        result_limit: Leading rows for discovery and CDP (1 to 20). HTTP downloads scan the page.
            Default: ``5``.
        expected_seconds: Known duration for one recording, with a two-second tolerance.
        search_client: Optional reusable HTTP client owned by the sequential provider.
        timeout_seconds: Positive navigation/download timeout, at most 600 seconds.
            Default: ``120.0``.
        max_bytes: Maximum bytes accepted while publishing one download.
        download: Download an exact authorized match and wait until the validated
            audio file is published. Default: ``False``.
        rights_confirmed: Caller assertion that every requested download is authorized.
            Default: ``False``; required when ``download`` is true.
        headless: Whether to run without a visible browser window.
            Default: ``True``.
        browser: Use ``"http"`` for browser-free search and downloads (default).
            Explicit ``"firefox"``, ``"edge"`` or ``"cdp"`` keeps the legacy transfer.
        cdp_endpoint: Loopback HTTP endpoint for an already running Chromium browser;
            used only with ``browser="cdp"``. Default: ``"http://127.0.0.1:9222"``.
        evidence_screenshots: Store query-bearing screenshots for local diagnostics.
            Default: ``False``; generated artifacts remain Git-ignored.

    Returns:
        A dictionary containing the run-relative evidence directory, ordered per-track
        statuses, and aggregate counts. It never includes raw absolute paths.
    """

    requests = _load_requests(title, artist, tracks_file)
    if expected_seconds is not None and (
        len(requests) != 1
        or type(expected_seconds) not in (int, float)
        or not _math.isfinite(expected_seconds)
        or expected_seconds <= 0
    ):
        raise _HitmoError("expected_duration_invalid")
    if browser == "http" and evidence_screenshots:
        raise _HitmoError("screenshots_require_browser")
    _validate_arguments(
        requests=requests,
        result_limit=result_limit,
        timeout_seconds=timeout_seconds,
        max_bytes=max_bytes,
        download=download,
        rights_confirmed=rights_confirmed,
        browser=browser,
        cdp_endpoint=cdp_endpoint,
    )
    return _asyncio.run(
        _run(
            requests=requests,
            download_dir=_Path(download_dir),
            result_limit=result_limit,
            timeout_seconds=timeout_seconds,
            max_bytes=max_bytes,
            download=download,
            rights_confirmed=rights_confirmed,
            headless=headless,
            browser=browser,
            cdp_endpoint=cdp_endpoint,
            evidence_screenshots=evidence_screenshots,
            candidate_sink=candidate_sink,
            expected_seconds=expected_seconds,
            search_client=search_client,
        )
    )


def _load_requests(
    title: str,
    artist: str,
    tracks_file: _Path | None,
) -> list[tuple[str, str]]:
    if tracks_file is None:
        requests = [(artist.strip(), title.strip())]
    else:
        try:
            lines = _Path(tracks_file).read_text(encoding="utf-8-sig").splitlines()
        except (OSError, UnicodeError) as error:
            raise _HitmoError("tracks_file_unavailable") from error
        requests = []
        for line in lines:
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            fields = [field.strip() for field in line.split("\t")]
            if len(fields) != 2 or not all(fields):
                raise _HitmoError("tracks_file_invalid")
            requests.append((fields[0], fields[1]))
    if not requests or len(requests) > _MAX_TRACKS:
        raise _HitmoError("track_count_invalid")
    if any(not artist_value or not title_value for artist_value, title_value in requests):
        raise _HitmoError("track_query_invalid")
    if any(len(value) > 300 for pair in requests for value in pair):
        raise _HitmoError("track_query_invalid")
    return requests


def _validate_arguments(
    *,
    requests: list[tuple[str, str]],
    result_limit: int,
    timeout_seconds: float,
    max_bytes: int,
    download: bool,
    rights_confirmed: bool,
    browser: str,
    cdp_endpoint: str,
) -> None:
    if not requests:
        raise _HitmoError("track_count_invalid")
    if not 1 <= result_limit <= _SEARCH_LIMIT:
        raise _HitmoError("result_limit_invalid")
    if not 0 < timeout_seconds <= 600:
        raise _HitmoError("timeout_invalid")
    if not 1024 <= max_bytes <= 1024 * 1024 * 1024:
        raise _HitmoError("max_bytes_invalid")
    if download and not rights_confirmed:
        raise _HitmoError("rights_confirmation_required")
    if browser not in {"http", "firefox", "edge", "cdp"}:
        raise _HitmoError("browser_invalid")
    _validate_cdp_endpoint(cdp_endpoint)
    if download and browser != "http" and _network_budget.enabled():
        # A browser saves the entire attachment before returning any bytes to us.
        raise _network_budget.BudgetUnavailable()


def _validate_cdp_endpoint(value: str) -> None:
    try:
        parsed = _urlsplit(value)
        port = parsed.port
    except ValueError as error:
        raise _HitmoError("cdp_endpoint_invalid") from error
    if (
        parsed.scheme != "http"
        or parsed.hostname not in {"127.0.0.1", "localhost", "::1"}
        or port is None
        or not 1 <= port <= 65_535
        or parsed.username is not None
        or parsed.password is not None
        or parsed.path not in {"", "/"}
        or parsed.query
        or parsed.fragment
    ):
        raise _HitmoError("cdp_endpoint_invalid")


async def _run(
    *,
    requests: list[tuple[str, str]],
    download_dir: _Path,
    result_limit: int,
    timeout_seconds: float,
    max_bytes: int,
    download: bool,
    rights_confirmed: bool,
    headless: bool,
    browser: str,
    cdp_endpoint: str,
    evidence_screenshots: bool,
    candidate_sink: list[dict[str, object]] | None = None,
    expected_seconds: float | None = None,
    search_client: _http.SearchClient | None = None,
) -> dict[str, object]:
    run_dir = _prepare_run_dir()
    state = _RunState(run_dir, capture_screenshots=evidence_screenshots)
    state.candidate_sink = candidate_sink
    state.expected_seconds = expected_seconds
    state.client = search_client
    state.params(
        {
            "title": _private_value(requests[0][1]),
            "artist": _private_value(requests[0][0]),
            "tracks_file": "set" if len(requests) > 1 else "none",
            "download_dir": _private_path(download_dir),
            "result_limit": result_limit,
            "timeout_seconds": timeout_seconds,
            "max_bytes": max_bytes,
            "download": download,
            "rights_confirmed": rights_confirmed,
            "headless": headless,
            "browser": browser,
            "cdp_endpoint": _private_value(cdp_endpoint),
            "evidence_screenshots": evidence_screenshots,
        }
    )
    timeout_ms = timeout_seconds * 1_000
    if download:
        try:
            download_dir.mkdir(parents=True, exist_ok=True)
        except OSError as error:
            state.final({"error": "download_directory_unavailable"})
            raise _HitmoError("download_directory_unavailable") from error

    try:
        results = await _drive_browser(
            requests=requests,
            state=state,
            download_dir=download_dir,
            result_limit=result_limit,
            timeout_ms=timeout_ms,
            max_bytes=max_bytes,
            should_download=download,
            headless=headless,
            browser=browser,
            cdp_endpoint=cdp_endpoint,
        )
    except _PlaywrightError as error:
        state.final({"error": "browser_operation_failed"})
        raise _HitmoError("browser_operation_failed") from error

    summary: dict[str, object] = {
        "run": run_dir.name,
        "requested": len(results),
        "matched": sum(result["status"] in {"matched", "downloaded"} for result in results),
        "downloaded": sum(result["status"] == "downloaded" for result in results),
        "failed": sum(result["status"] not in {"matched", "downloaded"} for result in results),
        "results": results,
    }
    state.final(
        {
            "run": summary["run"],
            "requested": summary["requested"],
            "matched": summary["matched"],
            "downloaded": summary["downloaded"],
            "failed": summary["failed"],
        }
    )
    return summary


async def _drive_browser(
    *,
    requests: list[tuple[str, str]],
    state: _RunState,
    download_dir: _Path,
    result_limit: int,
    timeout_ms: float,
    max_bytes: int,
    should_download: bool,
    headless: bool,
    browser: str,
    cdp_endpoint: str,
) -> list[dict[str, object]]:
    async with _contextlib.AsyncExitStack() as stack:
        page = None
        reused = False
        if state.client is None:
            state.client = stack.enter_context(_contextlib.closing(_http.SearchClient()))

        async def open_page() -> _Any:
            nonlocal page, reused
            if page is None:
                page, reused = await stack.enter_async_context(
                    _browser_page(state, browser, cdp_endpoint, timeout_ms, headless)
                )
            return page

        if browser != "http":
            state.open_page = open_page
        if not _MODERN_SITES and state.open_page is not None:
            await open_page()
        return await _process_queue(
            page=page,
            requests=requests,
            state=state,
            download_dir=download_dir,
            result_limit=result_limit,
            timeout_ms=timeout_ms,
            max_bytes=max_bytes,
            should_download=should_download,
            reuse_current_page=reused,
        )


@_contextlib.asynccontextmanager
async def _browser_page(
    state: _RunState, browser: str, cdp_endpoint: str, timeout_ms: float, headless: bool
) -> _AsyncIterator[tuple[_Any, bool]]:
    async with _async_playwright() as playwright:
        if browser == "cdp":
            try:
                browser_instance = await playwright.chromium.connect_over_cdp(
                    cdp_endpoint,
                    is_local=True,
                    no_defaults=False,
                    timeout=timeout_ms,
                )
            except _PlaywrightError as error:
                state.final({"error": "cdp_connection_failed"})
                raise _HitmoError("cdp_connection_failed") from error
            if not browser_instance.contexts:
                state.final({"error": "cdp_context_missing"})
                raise _HitmoError("cdp_context_missing")
            context = browser_instance.contexts[0]
            if _MODERN_SITES:
                page, reused_hitmo_page, owned_page = await context.new_page(), False, True
            else:
                page, reused_hitmo_page, owned_page = await _select_cdp_page(context, timeout_ms)
            await page.set_viewport_size({"width": 1280, "height": 1800})
            try:
                yield page, reused_hitmo_page
            finally:
                if owned_page:
                    await page.close()
            return

        if browser == "firefox":
            browser_instance = await playwright.firefox.launch(headless=headless)
        else:
            browser_instance = await playwright.chromium.launch(channel="msedge", headless=headless)
        context = await browser_instance.new_context(
            accept_downloads=True,
            viewport={"width": 1280, "height": 1800},
        )
        try:
            yield await context.new_page(), False
        finally:
            await context.close()
            await browser_instance.close()


async def _select_cdp_page(context: _Any, timeout_ms: float) -> tuple[_Any, bool, bool]:
    provider_host = _urlsplit(_START_URL).hostname
    for page in reversed(context.pages):
        if _urlsplit(page.url).hostname != provider_host:
            continue
        with _contextlib.suppress(_PlaywrightTimeoutError):
            await page.wait_for_load_state("domcontentloaded", timeout=min(timeout_ms, 10_000))
        try:
            clean = await page.evaluate(
                """() => {
                    const input = [...document.querySelectorAll('input')].find((element) =>
                        /^(поиск|search)$/i.test(
                            (element.getAttribute('placeholder') || '').trim()
                        )
                    ) || document.querySelector(
                        'input[type="search"], form input[type="text"]'
                    );
                    return Boolean(input) && input.value === '' &&
                        document.querySelectorAll('[data-autplay-stale-result]').length === 0;
                }"""
            )
        except _PlaywrightError:
            continue
        if clean:
            return page, True, False
    return await context.new_page(), False, True


async def _process_queue(
    *,
    page: _Any,
    requests: list[tuple[str, str]],
    state: _RunState,
    download_dir: _Path,
    result_limit: int,
    timeout_ms: float,
    max_bytes: int,
    should_download: bool,
    reuse_current_page: bool,
) -> list[dict[str, object]]:
    results: list[dict[str, object]] = []
    for queue_position, (request_artist, request_title) in enumerate(requests, 1):
        state.candidates = _CandidateRetries()
        query_ref = _query_ref(request_artist, request_title)
        process_track = _process_with_failover if _MODERN_SITES else _process_one
        result = await process_track(
            page=page,
            state=state,
            query_ref=query_ref,
            queue_position=queue_position,
            artist=request_artist,
            title=request_title,
            download_dir=download_dir,
            result_limit=result_limit,
            timeout_ms=timeout_ms,
            max_bytes=max_bytes,
            should_download=should_download,
            reuse_current_page=reuse_current_page,
        )
        if state.candidates.conflicts:
            result["tag_conflicts"] = state.candidates.conflicts
        if state.candidates.corrupt:
            result["corrupt_files"] = state.candidates.corrupt
        results.append(result)
        reuse_current_page = True
    return results


def _reserve_site(origin: str) -> bool | None:
    """Return False for a normal request, True for the sole probe, None to skip."""
    with _site_lock:
        deadline = _retry_site_at.get(origin)
        if deadline is None:
            return False
        if deadline > _time.monotonic():
            return None
        _retry_site_at[origin] = _math.inf
        return True


def _finish_site(origin: str, probe: bool, status: str) -> None:
    with _site_lock:
        # A concurrent request already opened the circuit. Its recovery probe
        # owns the next transition, even if an earlier download finishes late.
        if not probe and origin in _retry_site_at:
            return
        # A failed transfer can be transient even after a successful search.
        # Keep structural failures on the long cooldown and never probe a denial.
        if status == "results_timeout" or status in _UNAVAILABLE_TRANSFER:
            delay = _TIMEOUT_RECOVERY_SECONDS
            if probe:
                delay = min(_SITE_RECOVERY_SECONDS, 2 * _site_delay.get(origin, delay))
        elif (
            status in _UNAVAILABLE_SEARCH
            or status in _UNAVAILABLE_TRANSFER
            or status.startswith("site_")
            or (
                status.startswith("search_")
                and status not in {"search_access_restricted", "search_result_changed"}
            )
        ):
            delay = _SITE_RECOVERY_SECONDS
        else:
            if probe:
                _retry_site_at.pop(origin, None)
                _site_delay.pop(origin, None)
            return
        _site_delay[origin] = delay
        _retry_site_at[origin] = _time.monotonic() + delay


async def _process_with_failover(
    *,
    page: _Any,
    state: _RunState,
    query_ref: str,
    queue_position: int,
    artist: str,
    title: str,
    download_dir: _Path,
    result_limit: int,
    timeout_ms: float,
    max_bytes: int,
    should_download: bool,
    reuse_current_page: bool,
) -> dict[str, object]:
    miss: dict[str, object] | None = None
    failed: dict[str, object] | None = None
    for site in (*_MODERN_SITES, None):
        # The retired site is only useful as a recovery path when the modern
        # search pages could not answer. A valid miss does not bring it back.
        if site is None and (miss is not None or not should_download or state.open_page is None):
            break
        origin = site.origin if site is not None else _START_URL
        probe = _reserve_site(origin)
        if probe is None:
            continue
        attempt_timeout = timeout_ms if site else min(timeout_ms, _SITE_SEARCH_TIMEOUT_MS)
        result: dict[str, object] = {}
        try:
            state.action(f"queue={queue_position} query_ref={query_ref} origin={origin}")
            result = await _process_one(
                page=page,
                state=state,
                query_ref=query_ref,
                queue_position=queue_position,
                artist=artist,
                title=title,
                download_dir=download_dir,
                result_limit=result_limit,
                timeout_ms=attempt_timeout,
                max_bytes=max_bytes,
                should_download=should_download,
                reuse_current_page=False,
                site=site,
            )
        except _HitmoError as error:
            code = str(error)
            if not should_download and code in {"cdp_connection_failed", "cdp_context_missing"}:
                # Missing optional DOM fallback must not stop other HTTP searches.
                code = "search_browser_unavailable"
            if code not in _UNAVAILABLE_TRANSFER and not code.startswith(("site_", "search_")):
                raise
            result = {"query_ref": query_ref, "status": code}
        finally:
            _finish_site(origin, probe, str(result.get("status", "")))

        status = result["status"]
        state.action(f"queue={queue_position} query_ref={query_ref} origin_status={status}")
        if status in {"matched", "downloaded"}:
            return result
        if state.candidates.attempts >= _MAX_CANDIDATE_ATTEMPTS:
            return result
        if status in ("recording_tags_conflict", "acoustic_conflict"):
            miss = result
            continue
        if status in ("exact_match_not_found", "reference_duration_mismatch"):
            if miss is None or (
                status == "reference_duration_mismatch" and not state.candidates.conflicts
            ):
                miss = result
            continue
        if status == "repeated_recording":
            return result
        if status in {
            "search_access_restricted",
            "search_result_changed",
            "download_access_restricted",
        }:
            return result
        failed = failed or result
    if not failed and miss and state.candidates.nearby:
        # Never prefer a looser card to an exact hit on the other origin.
        assert state.client and state.expected_seconds
        expected = state.expected_seconds
        retries = state.candidates
        attempts = 0
        for site, row, attachment in sorted(
            retries.nearby,
            key=lambda t: (
                abs(_cast(int, t[1]["duration_seconds"]) - expected),
                -_cast(int, t[1].get("bitrate_kbps", 0)),
            ),
        ):
            if attempts >= 2 or retries.attempts >= _MAX_CANDIDATE_ATTEMPTS:
                break
            if retries.tried(site, row, attachment):
                continue
            probe = _reserve_site(site.origin)
            if probe is None:
                continue
            attempts += 1
            retries.attempts += 1
            status = "downloaded"
            state.action(
                f"queue={queue_position} query_ref={query_ref} duration_probe={row['position']}"
            )
            try:
                saved = await _asyncio.to_thread(
                    _save_http,
                    state.client,
                    site,
                    attachment,
                    dict(row, requested_artist=artist, requested_title=title, verify_duration=True),
                    download_dir,
                    max_bytes,
                    timeout_ms / 1000,
                    state.expected_seconds,
                )
            except _CorruptAudio:
                continue
            except _transfer.TransferError as failure:
                status = str(failure)
                if status in {
                    "reference_duration_mismatch",
                    "acoustic_conflict",
                    "recording_tags_conflict",
                }:
                    continue
                return {"query_ref": query_ref, "status": status}
            else:
                return _download_receipt(saved, state, query_ref, queue_position, row)
            finally:
                _finish_site(site.origin, probe, status)
    return failed or miss or {"query_ref": query_ref, "status": "origins_unavailable"}


async def _process_one(
    *,
    page: _Any,
    state: _RunState,
    query_ref: str,
    queue_position: int,
    artist: str,
    title: str,
    download_dir: _Path,
    result_limit: int,
    timeout_ms: float,
    max_bytes: int,
    should_download: bool,
    reuse_current_page: bool,
    site: _SearchSite | None = None,
) -> dict[str, object]:
    variants = _http.queries(artist, title) if site else (f"{title} {artist}",)
    http_transfer = should_download and state.open_page is None and site is not None
    if http_transfer and state.expected_seconds is not None:
        variants = _http.reference_queries(artist, title)
    retries = state.candidates
    miss_code = "exact_match_not_found"
    for attempt, query in enumerate(variants, 1):
        candidates: list[dict[str, object]] = []
        status = "result_structure_unsupported"
        if site is not None:
            assert state.client is not None
            status, candidates = await _asyncio.to_thread(
                state.client.search,
                site,
                query,
                None if http_transfer else result_limit,
                min(timeout_ms, _SITE_SEARCH_TIMEOUT_MS) / 1000,
            )
            state.action(
                f"queue={queue_position} query_ref={query_ref} "
                f"http_search={attempt} status={status}"
            )
            if status == "exact_match_not_found":
                continue
            if status not in {"ok", "result_structure_unsupported"}:
                return {"query_ref": query_ref, "status": status}

        if status != "ok":
            if page is None:
                if state.open_page is None:
                    return {"query_ref": query_ref, "status": status}
                page = await state.open_page()
            if site is None:
                error = await _search_legacy(
                    page,
                    state,
                    query_ref,
                    queue_position,
                    artist,
                    title,
                    timeout_ms,
                    reuse_current_page,
                )
            else:
                error = await _open_search(page, site, query, timeout_ms)
            if error == "exact_match_not_found":
                continue
            if error is not None:
                return {"query_ref": query_ref, "status": error}
            await _screenshot(page, state, "search_results")
            candidates = await _extract_candidates(page, result_limit, site=site)
            if not candidates:
                return {"query_ref": query_ref, "status": "result_structure_unsupported"}

        if state.candidate_sink is not None:
            state.candidate_sink.extend(candidates)
        matches = _http.ranked(candidates, artist, title, state.expected_seconds)
        if http_transfer and state.expected_seconds is not None:
            matches.extend(
                _http.reference_candidates(candidates, artist, title, state.expected_seconds)
            )
        check = _current_check.get()
        if (
            http_transfer
            and site is not None
            and state.client
            and state.expected_seconds
            and check
            and check.allow_alternate
            and _os.environ.get(_EXCHANGE)
        ):
            for row in _http.nearby(candidates, artist, title, state.expected_seconds):
                position = row["position"]
                if type(position) is int and (attachment := state.client.downloads.get(position)):
                    retries.nearby.append((site, row, attachment))
        if not matches:
            if (
                not retries.attempts
                and state.expected_seconds is not None
                and _http.select(candidates, artist, title, None)
            ):
                miss_code = "reference_duration_mismatch"
            continue
        if not http_transfer and status == "ok" and (should_download or state.capture_screenshots):
            assert state.open_page is not None and site is not None
            page = await state.open_page()
            error = await _open_search(page, site, query, timeout_ms)
            if error is not None:
                return {
                    "query_ref": query_ref,
                    "status": (
                        "search_result_changed" if error == "exact_match_not_found" else error
                    ),
                }
        if http_transfer and state.client is not None:
            # A row without a verified attachment cannot mask a later valid one.
            usable = [
                candidate
                for candidate in matches
                if type(position := candidate["position"]) is int
                and position in state.client.downloads
            ]
            if usable:
                matches = _distinct_sizes(usable, state.client.downloads)
        for chosen in matches:
            result: dict[str, object]
            pos = chosen["position"]
            target = (
                state.client.downloads.get(pos)
                if status == "ok" and state.client and type(pos) is int
                else None
            )
            if http_transfer and target is None:
                if retries.attempts:
                    continue
                return {"query_ref": query_ref, "status": "download_control_missing"}
            if should_download and retries.tried(site, chosen, target):
                continue
            if http_transfer:
                assert state.client is not None and site is not None and target is not None
                retries.attempts += 1
                try:
                    saved = await _asyncio.to_thread(
                        _save_http,
                        state.client,
                        site,
                        target,
                        dict(chosen, requested_artist=artist, requested_title=title),
                        download_dir,
                        max_bytes,
                        timeout_ms / 1000,
                        state.expected_seconds,
                    )
                except _CorruptAudio as failure:
                    retries.corrupt += 1
                    state.action(
                        f"queue={queue_position} query_ref={query_ref} "
                        f"corrupt_rejected={pos} count={retries.corrupt}"
                    )
                    miss_code = str(failure)
                    if retries.attempts >= _MAX_CANDIDATE_ATTEMPTS:
                        return {"query_ref": query_ref, "status": miss_code}
                    continue
                except _transfer.TransferError as failure:
                    result = {"query_ref": query_ref, "status": str(failure)}
                else:
                    return _download_receipt(saved, state, query_ref, queue_position, chosen)
            else:
                if (
                    status == "ok" and (should_download or state.capture_screenshots)
                ) or retries.conflicts:
                    # Check the live row again after each rejected download.
                    visible = await _extract_candidates(page, result_limit, site=site)
                    verified = _confirmed_row(chosen, visible)
                    if verified is None:
                        return {"query_ref": query_ref, "status": "search_result_changed"}
                    chosen = verified
                    if retries.conflicts and not chosen.get("download_available"):
                        continue
                if should_download:
                    retries.attempts += 1
                result = await _complete_match(
                    page=page,
                    state=state,
                    query_ref=query_ref,
                    queue_position=queue_position,
                    match=chosen,
                    download_dir=download_dir,
                    timeout_ms=timeout_ms,
                    max_bytes=max_bytes,
                    should_download=should_download,
                    site=site,
                )
            if http_transfer and result["status"] == "reference_duration_mismatch":
                # The rounded card was in range, but the verified file was not.
                state.action(
                    f"queue={queue_position} query_ref={query_ref} duration_rejected={pos}"
                )
                if not retries.corrupt and not retries.conflicts:
                    miss_code = "reference_duration_mismatch"
                if retries.attempts >= _MAX_CANDIDATE_ATTEMPTS:
                    return {"query_ref": query_ref, "status": miss_code}
                continue
            if result["status"] not in ("recording_tags_conflict", "acoustic_conflict"):
                return result
            retries.conflicts += 1
            reason = "acoustic" if result["status"] == "acoustic_conflict" else "tag"
            state.action(
                f"queue={queue_position} query_ref={query_ref} "
                f"{reason}_rejected={pos} count={retries.conflicts}"
            )
            if not retries.corrupt:
                miss_code = str(result["status"])
            if retries.attempts >= _MAX_CANDIDATE_ATTEMPTS:
                return {"query_ref": query_ref, "status": miss_code}
    return {"query_ref": query_ref, "status": miss_code}


def _confirmed_row(chosen: _http.Row, visible: list[_http.Row]) -> _http.Row | None:
    for row in visible:
        if all(
            row.get(key) == chosen.get(key)
            for key in ("position", "artist", "title", "duration_seconds")
        ):
            return row
    return None


async def _open_search(page: _Any, site: _SearchSite, query: str, timeout_ms: float) -> str | None:
    url = site.search_url(query)
    try:
        response = await page.goto(
            url, wait_until="domcontentloaded", timeout=min(timeout_ms, _SITE_SEARCH_TIMEOUT_MS)
        )
        if response is None or page.url != url:
            return "result_structure_unsupported"
        if response.status in {401, 403, 429}:
            return "search_access_restricted"
        if site.query_in_path and response.status == 404:
            return "exact_match_not_found"
        if response.status >= 400:
            return "results_timeout"
        if (
            site.empty_page
            and await page.locator(site.empty_page).count()
            and not await page.locator(".track-list").count()
        ):
            return "exact_match_not_found"
    except _PlaywrightError:
        return "results_timeout"
    return None


async def _search_legacy(
    page: _Any,
    state: _RunState,
    query_ref: str,
    queue_position: int,
    artist: str,
    title: str,
    timeout_ms: float,
    reuse_current_page: bool,
) -> str | None:
    provider = _urlsplit(_START_URL)
    if reuse_current_page:
        current = _urlsplit(page.url)
        if (current.scheme, current.netloc) != (provider.scheme, provider.netloc):
            state.final({"error": "cdp_provider_page_missing", "query_ref": query_ref})
            raise _HitmoError("cdp_provider_page_missing")
        state.action(f"queue={queue_position} query_ref={query_ref} reuse provider page")
    else:
        state.action(f"queue={queue_position} query_ref={query_ref} open provider start page")
        try:
            response = await page.goto(
                _START_URL,
                wait_until="domcontentloaded",
                timeout=timeout_ms,
            )
        except _PlaywrightError as error:
            state.final({"error": "site_navigation_failed", "query_ref": query_ref})
            raise _HitmoError("site_navigation_failed") from error
        if response is None:
            state.final({"error": "site_response_missing", "query_ref": query_ref})
            raise _HitmoError("site_response_missing")
        if response.status >= 400:
            await _screenshot(page, state, f"provider_http_{response.status}")
            state.final({"error": f"site_http_{response.status}", "query_ref": query_ref})
            raise _HitmoError(f"site_http_{response.status}")
        current = _urlsplit(page.url)
        if (current.scheme, current.netloc) != (provider.scheme, provider.netloc):
            raise _HitmoError("site_redirected")

    search = page.get_by_placeholder(_re.compile(r"^(поиск|search)$", _re.IGNORECASE))
    if await search.count() == 0:
        search = page.locator('input[type="search"], form input[type="text"]').first
    else:
        search = search.first
    if await search.count() == 0:
        await _screenshot(page, state, "search_control_missing")
        state.final({"error": "search_control_missing", "query_ref": query_ref})
        raise _HitmoError("search_control_missing")

    # Clear first so repeated identical queue entries still emit a fresh input
    # transition for the provider's controlled search field.
    await search.fill("")
    await search.fill(f"{title} {artist}")
    search_form = search.locator("xpath=ancestor::form[1]")
    submit = search_form.locator('button[type="submit"], input[type="submit"], button').first
    if await submit.count() == 0:
        await _screenshot(page, state, "search_submit_missing")
        state.final({"error": "search_submit_missing", "query_ref": query_ref})
        raise _HitmoError("search_submit_missing")
    stale_marker = _uuid.uuid4().hex
    await page.evaluate(
        """marker => {
            for (const row of document.querySelectorAll('.tracks__item')) {
                row.removeAttribute('data-autplay-stale-result');
                row.setAttribute('data-autplay-stale-result', marker);
            }
        }""",
        stale_marker,
    )
    click_point = await _actionable_click_point(submit)
    if click_point is None:
        state.final({"error": "search_submit_not_actionable", "query_ref": query_ref})
        raise _HitmoError("search_submit_not_actionable")

    try:
        # Use low-level pointer events so Hitmo receives its normal button-click
        # sequence without Playwright coupling the action to navigation waiting.
        await page.mouse.click(click_point["x"], click_point["y"])
        if not await _wait_for_fresh_results(page, search, stale_marker, timeout_ms):
            raise _PlaywrightTimeoutError("results_state_timeout")
    except _PlaywrightTimeoutError:
        with _contextlib.suppress(_PlaywrightError):
            await page.evaluate(
                """marker => {
                    for (const row of document.querySelectorAll(
                        `[data-autplay-stale-result="${marker}"]`
                    )) row.removeAttribute('data-autplay-stale-result');
                }""",
                stale_marker,
            )
        state.action(f"queue={queue_position} query_ref={query_ref} results_timeout")
        await _screenshot(page, state, "results_timeout")
        return "results_timeout"
    except _PlaywrightError as error:
        state.final({"error": "search_submit_failed", "query_ref": query_ref})
        raise _HitmoError("search_submit_failed") from error
    current = _urlsplit(page.url)
    if (current.scheme, current.netloc) != (provider.scheme, provider.netloc):
        raise _HitmoError("site_redirected")
    tracks_heading = page.get_by_role(
        "heading", name=_re.compile(r"^(треки|tracks)$", _re.IGNORECASE)
    ).first
    empty_heading = page.get_by_role(
        "heading",
        name=_re.compile(r"^По вашему запросу ничего не найдено[.!]?$", _re.IGNORECASE),
    ).first
    try:
        await tracks_heading.or_(empty_heading).first.wait_for(state="visible", timeout=timeout_ms)
    except _PlaywrightTimeoutError:
        state.action(f"queue={queue_position} query_ref={query_ref} results_timeout")
        await _screenshot(page, state, "results_timeout")
        return "results_timeout"
    if await empty_heading.is_visible():
        state.action(f"queue={queue_position} query_ref={query_ref} explicit_empty_results")
        return "exact_match_not_found"
    await page.wait_for_timeout(250)
    return None


async def _complete_match(
    *,
    page: _Any,
    state: _RunState,
    query_ref: str,
    queue_position: int,
    match: _http.Row,
    download_dir: _Path,
    timeout_ms: float,
    max_bytes: int,
    should_download: bool,
    site: _SearchSite | None,
) -> dict[str, object]:
    raw_position = match["position"]
    if not isinstance(raw_position, int):
        return {"query_ref": query_ref, "status": "result_structure_unsupported"}
    position = raw_position
    state.action(f"queue={queue_position} query_ref={query_ref} exact_match_position={position}")
    if page is not None:
        await _screenshot(page, state, "exact_match")
    if not should_download:
        state.action(f"queue={queue_position} query_ref={query_ref} dry_run_no_download")
        return {"query_ref": query_ref, "status": "matched", "position": position}
    if not bool(match["download_available"]):
        return {"query_ref": query_ref, "status": "download_control_missing"}

    control = page.locator(f'[data-autplay-hitmo-download="{position}"]').first
    if site is not None:
        try:
            await control.scroll_into_view_if_needed(timeout=min(timeout_ms, 2_000))
        except _PlaywrightError:
            return {"query_ref": query_ref, "status": "download_control_not_actionable"}
    download_click_point = await _actionable_click_point(control)
    if download_click_point is None:
        return {"query_ref": query_ref, "status": "download_control_not_actionable"}
    transfer = None
    popups: list[_Any] = []
    try:
        async with _asyncio.timeout(timeout_ms / 1_000):
            event_timeout = min(timeout_ms, _DOWNLOAD_EVENT_TIMEOUT_MS) if site else timeout_ms
            transfer = await _click_for_download(
                page,
                download_click_point,
                event_timeout,
                popups=popups,
                popup_domain=site.download_popup_domain if site else None,
            )
            failure = await transfer.failure()
            if failure is not None:
                state.final({"error": "download_failed", "query_ref": query_ref})
                raise _HitmoError("download_failed")
            saved_path = await _save_download(
                transfer,
                download_dir,
                max_bytes=max_bytes,
                reference=state.expected_seconds,
                match=match,
            )
    except _RecordingMismatch as error:
        return {"query_ref": query_ref, "status": str(error)}
    except _PlaywrightTimeoutError as error:
        await _cancel_transfer(transfer)
        state.final({"error": "download_event_timeout", "query_ref": query_ref})
        raise _HitmoError("download_event_timeout") from error
    except TimeoutError as error:
        await _cancel_transfer(transfer)
        state.final({"error": "download_timeout", "query_ref": query_ref})
        raise _HitmoError("download_timeout") from error
    except _HitmoError as error:
        await _cancel_transfer(transfer)
        state.final({"error": str(error), "query_ref": query_ref})
        raise
    finally:
        for popup in popups:
            with _contextlib.suppress(_PlaywrightError):
                await popup.close()
    return _download_receipt(saved_path, state, query_ref, queue_position, match)


def _save_http(
    client: _http.SearchClient,
    site: _SearchSite,
    target: _http.Download,
    match: _http.Row,
    directory: _Path,
    max_bytes: int,
    timeout: float,
    expected: float | None,
) -> _Path:
    duration = match.get("duration_seconds")
    if type(duration) is not int or duration <= 0:
        raise _transfer.TransferError("download_duration_invalid")
    try:
        with _tempfile.TemporaryDirectory(prefix=".hitmo-", dir=directory) as tmp:
            staged = _Path(tmp) / "track.mp3"
            full_title = match.get("verify_title")
            credits = None
            if match.get("artist") and match.get("title"):
                credits = (
                    str(match.get("verify_artist", match["artist"])),
                    str(full_title or match["title"]),
                )
            digest = _transfer.fetch(
                client.session, site.origin, target, staged, max_bytes, timeout, credits
            )
            details = staged.lstat()
            if not _stat.S_ISREG(details.st_mode) or not 1 <= details.st_size <= max_bytes:
                raise _transfer.TransferError("downloaded_content_invalid")
            with staged.open("rb") as source:
                header = source.read(10)
            if not (header.startswith(b"ID3") or _looks_like_mpeg_audio_frame(header)):
                raise _CorruptAudio("downloaded_content_invalid")
            if _transfer.remove_incomplete_lyrics_header(staged, details.st_size, header):
                digest = _content_sha256(staged)
            # The verifier checks the streaming digest against its private copy.
            # Keep the independent published-file and queue receipt checks.
            actual = _audio_duration(staged, expected_seconds=duration)
            alternate = (
                expected
                if match.get("verify_duration") and expected and abs(actual - expected) > 2
                else None
            )
            if alternate is not None and abs(actual - alternate) > 4:
                raise _RecordingMismatch("reference_duration_mismatch")
            _check_recording(staged, actual, None if alternate else expected, full_decode=True)
            if credits is None:
                raise _RecordingMismatch("recording_tags_conflict")
            if isinstance(full_title, str):
                _confirm_full_title(staged, str(match["artist"]), full_title)
            _check_tags(staged, *credits)
            proof = _check_candidate(
                staged,
                str(match.get("requested_artist", match["artist"])),
                str(match.get("requested_title", match["title"])),
                actual,
                "hitmo",
                digest=digest,
                duration_reference=alternate,
            )
            check = _current_check.get()
            if alternate and (not proof or not check or not check.allow_alternate):
                raise _RecordingMismatch("reference_duration_mismatch")
            if check and _os.environ.get(_EXCHANGE):
                # Full decode passed and the independent verifier confirmed the
                # streaming SHA-256. The queue hashes published bytes again.
                check.decoded = digest
                check.evidence = proof
            with staged.open("r+b") as handle:
                _os.fsync(handle.fileno())
            _sync_directory(staged.parent)
            name = _safe_filename(f"{match['artist']} - {match['title']}")[:220]
            return _publish_exclusive(staged, directory, f"{name}.mp3")
    except _RecordingMismatch as error:
        raise _transfer.TransferError(str(error)) from None
    except ValueError as error:
        # A decoder rejecting bytes is candidate-specific. Broken tools, timeouts,
        # HTTP errors and access restrictions must not trigger more transfers.
        if (
            isinstance(error.__cause__, _subprocess.CalledProcessError)
            or str(error) == "recording_probe_invalid"
            or (str(error) == "audio_duration_invalid" and isinstance(error.__cause__, ValueError))
        ):
            raise _CorruptAudio("downloaded_content_invalid") from None
        raise _transfer.TransferError("downloaded_content_invalid") from None
    except OSError:
        raise _HitmoError("download_publish_failed") from None


def _download_receipt(
    saved_path: _Path, state: _RunState, query_ref: str, queue_position: int, match: _http.Row
) -> dict[str, object]:
    try:
        digest = _content_sha256(saved_path)
    except OSError as error:
        state.final({"error": "downloaded_content_hash_failed", "query_ref": query_ref})
        raise _HitmoError("downloaded_content_hash_failed") from error
    file_ref = f"sha256:{digest[:12]}"
    state.action(
        f"queue={queue_position} query_ref={query_ref} completed_download file_ref={file_ref}"
    )
    return {
        "query_ref": query_ref,
        "status": "downloaded",
        "position": match["position"],
        "file_ref": file_ref,
        "expected_duration_seconds": match.get("duration_seconds"),
        "content_sha256": digest,
        "matched_title": match.get("verify_title", match.get("title")),
        "matched_artist": match.get("artist"),
    }


async def _click_for_download(
    page: _Any,
    point: dict[str, float],
    timeout_ms: float,
    *,
    popups: list[_Any],
    popup_domain: str | None,
) -> _Any:
    if popup_domain is None:
        async with page.expect_download(timeout=timeout_ms) as download_info:
            await page.mouse.click(point["x"], point["y"])
        return await download_info.value

    finished: _asyncio.Future[_Any] = _asyncio.get_running_loop().create_future()

    def receive(download: _Any) -> None:
        url = _urlsplit(download.url)
        host = url.hostname or ""
        if (
            not finished.done()
            and url.scheme == "https"
            and (host == popup_domain or host.endswith(f".{popup_domain}"))
        ):
            finished.set_result(download)

    def watch(popup: _Any) -> None:
        popups.append(popup)
        popup.on("download", receive)

    page.on("popup", watch)
    page.on("download", receive)
    try:
        await page.mouse.click(point["x"], point["y"])
        return await _asyncio.wait_for(finished, timeout_ms / 1_000)
    except TimeoutError as error:
        raise _PlaywrightTimeoutError("download_event_timeout") from error
    finally:
        page.remove_listener("popup", watch)
        page.remove_listener("download", receive)
        for popup in popups:
            popup.remove_listener("download", receive)


async def _actionable_click_point(locator: _Any) -> dict[str, float] | None:
    value = await locator.evaluate(
        """element => {
            const style = window.getComputedStyle(element);
            const rect = element.getBoundingClientRect();
            const disabled = Boolean(element.disabled) ||
                element.getAttribute('aria-disabled') === 'true';
            if (disabled || style.display === 'none' || style.visibility === 'hidden' ||
                rect.width <= 0 || rect.height <= 0) return null;
            const x = rect.left + rect.width / 2;
            const y = rect.top + rect.height / 2;
            const top = document.elementFromPoint(x, y);
            if (!top || (top !== element && !element.contains(top))) return null;
            return { x, y };
        }"""
    )
    return _cast(dict[str, float] | None, value)


async def _wait_for_fresh_results(
    page: _Any,
    search: _Any,
    stale_marker: str,
    timeout_ms: float,
) -> bool:
    deadline = _asyncio.get_running_loop().time() + timeout_ms / 1000
    while True:
        try:
            stale = page.locator(f'[data-autplay-stale-result="{stale_marker}"]')
            input_cleared = await search.count() and await search.input_value() == ""
            if input_cleared and await stale.count() == 0:
                return True
        except _PlaywrightError:
            # A full navigation destroys the old execution context briefly;
            # locators re-resolve against the replacement document next poll.
            pass
        remaining = deadline - _asyncio.get_running_loop().time()
        if remaining <= 0:
            return False
        await _asyncio.sleep(min(0.1, remaining))


async def _extract_candidates(
    page: _Any, result_limit: int, *, site: _SearchSite | None = None
) -> list[dict[str, object]]:
    script = r"""
    ({ limit, rowsSelector, titleSelector, artistSelector, durationSelector,
       controlSelector }) => {
      const visible = (element) => {
        const style = window.getComputedStyle(element);
        const rect = element.getBoundingClientRect();
        return style.display !== 'none' && style.visibility !== 'hidden' &&
               rect.width > 0 && rect.height > 0;
      };
      const signature = (element) => [
        element.tagName,
        element.getAttribute('href') || '',
        element.getAttribute('download') || '',
        element.getAttribute('aria-label') || '',
        element.getAttribute('title') || '',
        element.getAttribute('class') || '',
        element.innerText || ''
      ].join(' ').toLowerCase();
      const trackHeadings = [...document.querySelectorAll('h1,h2,h3,h4,h5,h6')]
        .filter((element) =>
          visible(element) && /^(треки|tracks)$/i.test((element.innerText || '').trim())
        );
      if (trackHeadings.length !== 1) return [];
      const heading = trackHeadings[0];
      const headingLevel = Number(heading.tagName.slice(1));
      const laterHeadings = [...document.querySelectorAll('h1,h2,h3,h4,h5,h6')]
        .filter((element) => {
          const level = Number(element.tagName.slice(1));
          return level <= headingLevel &&
                 Boolean(
                   heading.compareDocumentPosition(element) & Node.DOCUMENT_POSITION_FOLLOWING
                 );
        });
      const boundary = laterHeadings[0] || null;
      const insideTrackSection = (element) => {
        const followsHeading = Boolean(
          heading.compareDocumentPosition(element) & Node.DOCUMENT_POSITION_FOLLOWING
        );
        const precedesBoundary = !boundary || Boolean(
          element.compareDocumentPosition(boundary) & Node.DOCUMENT_POSITION_FOLLOWING
        );
        return followsHeading && precedesBoundary;
      };
      const providerRows = [...document.querySelectorAll(rowsSelector)]
        .filter((element) => insideTrackSection(element) && visible(element));
      const candidateRows = providerRows.slice(0, limit);
      if (candidateRows.length === 0) return [];
      const rows = [];
      for (let index = 0; index < candidateRows.length; index += 1) {
        const row = candidateRows[index];
        const title = (row.querySelector(titleSelector)?.innerText || '').trim();
        const artist = (row.querySelector(artistSelector)?.innerText || '').trim();
        if (!title || !artist) continue;
        const control = [...row.querySelectorAll(controlSelector)]
          .find((element) =>
            visible(element) && /(скач|загруз|download|\bdl\b)/i.test(signature(element))
          ) || null;
        const position = index + 1;
        if (control) control.setAttribute('data-autplay-hitmo-download', String(position));
        const timeNode = row.querySelector(durationSelector);
        const timeText = (timeNode?.textContent || '').trim();
        const timeParts = /^\d{1,2}:\d{2}(?::\d{2})?$/.test(timeText)
          ? timeText.split(':').map(Number) : [];
        const duration_seconds = timeParts.length
          ? timeParts.reduce((total, part) => total * 60 + part, 0) : null;
        rows.push({ position, title, artist, duration_seconds,
                    download_available: Boolean(control) });
      }
      return rows;
    }
    """
    selectors = {
        "rowsSelector": site.rows if site else ".tracks__item",
        "titleSelector": site.title if site else ".track__title",
        "artistSelector": site.artist if site else ".track__desc",
        "durationSelector": site.duration if site else ".track__fulltime,.track__time",
        "controlSelector": site.download if site else 'a,button,[role="button"]',
    }
    value = await page.evaluate(script, {"limit": result_limit, **selectors})
    return list(value)


async def _cancel_transfer(transfer: _Any | None) -> None:
    if transfer is None:
        return
    with _contextlib.suppress(Exception):
        await _asyncio.wait_for(transfer.cancel(), timeout=2.0)


async def _save_download(
    transfer: _Any,
    download_dir: _Path,
    *,
    max_bytes: int,
    reference: float | None = None,
    match: _http.Row | None = None,
) -> _Path:
    suggested = _safe_filename(transfer.suggested_filename)
    temporary = download_dir / f".{_uuid.uuid4().hex}.part"
    save_task = _asyncio.create_task(transfer.save_as(temporary))
    try:
        while not save_task.done():
            if temporary.exists() and temporary.stat().st_size > max_bytes:
                await _cancel_transfer(transfer)
                save_task.cancel()
                with _contextlib.suppress(BaseException):
                    await save_task
                raise _HitmoError("download_size_invalid")
            await _asyncio.sleep(0.05)
        await save_task
        size = temporary.stat().st_size
        if size <= 0 or size > max_bytes or not _looks_like_audio(temporary):
            raise _HitmoError("downloaded_content_invalid")
        with _tempfile.TemporaryDirectory(prefix=".hitmo-", dir=download_dir) as tmp:
            staged = _Path(tmp) / "track.mp3"
            temporary.rename(staged)
            try:
                receipt = await _asyncio.to_thread(_audio_receipt, _Path(tmp), max_bytes=max_bytes)
                await _asyncio.to_thread(
                    _check_recording, staged, _cast(float, receipt["duration_seconds"]), reference
                )
                if match is not None:
                    await _asyncio.to_thread(
                        _check_tags, staged, str(match["artist"]), str(match["title"])
                    )
                    await _asyncio.to_thread(
                        _check_candidate,
                        staged,
                        str(match["artist"]),
                        str(match["title"]),
                        _cast(float, receipt["duration_seconds"]),
                        "hitmo",
                    )
            except _RecordingMismatch:
                raise
            except (_PlaylistDownloadError, ValueError) as error:
                raise _HitmoError("downloaded_content_invalid") from error
            destination = _publish_exclusive(staged, download_dir, suggested)
    except (OSError, _PlaywrightError) as error:
        raise _HitmoError("download_publish_failed") from error
    finally:
        with _contextlib.suppress(OSError):
            temporary.unlink(missing_ok=True)
    return destination


def _safe_filename(value: str) -> str:
    name = _INVALID_FILENAME.sub("_", _Path(value).name).strip(" .")
    if not name:
        name = "download.mp3"
    if _Path(name).stem.casefold() in _RESERVED_FILENAMES:
        name = f"_{name}"
    return name[:240]


def _publish_exclusive(source: _Path, directory: _Path, name: str) -> _Path:
    fallback_errnos = {
        _errno.EACCES,
        _errno.EPERM,
        _errno.EXDEV,
        getattr(_errno, "ENOTSUP", -1),
        getattr(_errno, "EOPNOTSUPP", -1),
    }
    for index in range(1, 10_000):
        candidate = directory / _candidate_name(name, index)
        try:
            _os.link(source, candidate)
        except FileExistsError:
            continue
        except OSError as error:
            if error.errno not in fallback_errnos:
                raise
            try:
                _copy_exclusive(source, candidate)
            except FileExistsError:
                continue
        else:
            return candidate
        return candidate
    raise _HitmoError("download_name_exhausted")


def _candidate_name(name: str, index: int) -> str:
    if index == 1:
        return name
    return f"{_Path(name).stem} ({index - 1}){_Path(name).suffix}"


def _copy_exclusive(source: _Path, destination: _Path) -> None:
    created = False
    try:
        with destination.open("xb") as target:
            created = True
            with source.open("rb") as origin:
                _shutil.copyfileobj(origin, target, length=1024 * 1024)
            target.flush()
            _os.fsync(target.fileno())
    except BaseException:
        if created:
            with _contextlib.suppress(OSError):
                destination.unlink()
        raise


def _looks_like_audio(path: _Path) -> bool:
    try:
        with path.open("rb") as handle:
            header = handle.read(64)
    except OSError:
        return False
    if len(header) >= 10 and header[:3] == b"ID3" and header[3] in {2, 3, 4}:
        return True
    if header.startswith(b"fLaC"):
        return True
    if len(header) >= 12 and header[:4] == b"RIFF" and header[8:12] == b"WAVE":
        return True
    if header.startswith(b"OggS") and any(
        codec in header for codec in (b"OpusHead", b"\x01vorbis", b"Speex   ")
    ):
        return True
    if len(header) >= 12 and header[4:12] in {b"ftypM4A ", b"ftypM4B "}:
        return True
    return _looks_like_mpeg_audio_frame(header)


def _looks_like_mpeg_audio_frame(header: bytes) -> bool:
    if len(header) < 4 or header[0] != 0xFF or header[1] & 0xE0 != 0xE0:
        return False
    version = (header[1] >> 3) & 0b11
    layer = (header[1] >> 1) & 0b11
    bitrate = (header[2] >> 4) & 0b1111
    sample_rate = (header[2] >> 2) & 0b11
    return version != 0b01 and layer != 0 and bitrate not in {0, 0b1111} and sample_rate != 0b11


async def _screenshot(page: _Any, state: _RunState, action: str) -> None:
    if not state.capture_screenshots:
        return
    step = state.step or 1
    path = state.screenshots / f"final_execution_{step}_{action}.png"
    await page.screenshot(path=str(path))


def _normalize(value: str) -> str:
    normalized = _unicodedata.normalize("NFKC", value).casefold().replace("ё", "\u0435")
    normalized = _re.sub(r"[^\w]+", " ", normalized, flags=_re.UNICODE)
    return " ".join(normalized.split())


def _query_ref(artist: str, title: str) -> str:
    payload = f"{_normalize(artist)}\0{_normalize(title)}".encode()
    return _hashlib.sha256(payload).hexdigest()[:12]


def _content_sha256(path: _Path) -> str:
    """Compute the content identity without retaining a provider download URL."""

    digest = _hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def _private_value(value: str) -> str:
    digest = _hashlib.sha256(value.encode("utf-8")).hexdigest()[:12]
    return f"sha256:{digest}"


def _private_path(path: _Path) -> str:
    name = _Path(path).name or "directory"
    return f"private:{_private_value(name)}"


def _prepare_run_dir() -> _Path:
    source_dir = _Path(__file__).resolve().parent
    if source_dir.name.startswith("run_") and source_dir.parent.name == "final_runs":
        return source_dir
    configured_root = _os.environ.get("AUTPLAY_HITMO_EVIDENCE_ROOT")
    final_runs = (
        _Path(configured_root)
        if configured_root
        else _Path(_tempfile.gettempdir()) / "autplay-hitmo" / "final_runs"
    )
    try:
        final_runs.mkdir(parents=True, exist_ok=True)
    except OSError as error:
        raise _HitmoError("run_directory_unavailable") from error
    for index in range(1, 100_000):
        candidate = final_runs / f"run_{index}"
        try:
            candidate.mkdir()
        except FileExistsError:
            continue
        except OSError as error:
            raise _HitmoError("run_directory_unavailable") from error
        try:
            _shutil.copy2(__file__, candidate / "hitmo.py")
        except OSError as error:
            raise _HitmoError("run_directory_unavailable") from error
        return candidate
    raise _HitmoError("run_directory_exhausted")


def _build_parser() -> _argparse.ArgumentParser:
    description = (download_hitmo_tracks.__doc__ or "Hitmo downloader").splitlines()[0]
    parser = _argparse.ArgumentParser(description=description)
    parser.add_argument("--title", default="Хочу перемен", help="Track title for a single query.")
    parser.add_argument("--artist", default="Кино", help="Artist for a single query.")
    parser.add_argument(
        "--tracks-file",
        type=_Path,
        default=None,
        help="UTF-8 TSV queue with one artist<TAB>title row per line.",
    )
    parser.add_argument(
        "--download-dir",
        type=_Path,
        default=_Path("downloads"),
        help="Destination directory; default: ./downloads.",
    )
    parser.add_argument(
        "--result-limit",
        type=int,
        choices=range(1, _SEARCH_LIMIT + 1),
        default=5,
        help="Limit search previews and CDP to 1-20 rows. HTTP downloads scan the full page.",
    )
    parser.add_argument(
        "--timeout-seconds",
        type=float,
        default=120.0,
        help="Per-navigation/download timeout in seconds (0-600].",
    )
    parser.add_argument(
        "--max-mib",
        type=int,
        choices=range(1, 1025),
        default=200,
        help="Maximum accepted size of one download in MiB.",
    )
    parser.add_argument(
        "--download",
        action="store_true",
        help="Download an exact match and wait for validated completion.",
    )
    parser.add_argument(
        "--rights-confirmed",
        action="store_true",
        help="Assert authorization for every requested download.",
    )
    parser.add_argument(
        "--headed",
        dest="headless",
        action="store_false",
        default=True,
        help="Show the browser window for troubleshooting.",
    )
    parser.add_argument(
        "--browser",
        choices=("http", "firefox", "edge", "cdp"),
        default="http",
        help="Default http requires no browser. Other modes opt into a browser transfer.",
    )
    parser.add_argument(
        "--cdp-endpoint",
        default="http://127.0.0.1:9222",
        help="Loopback CDP endpoint used only with --browser cdp.",
    )
    parser.add_argument(
        "--evidence-screenshots",
        action="store_true",
        help="Store query-bearing screenshots locally for diagnostics.",
    )
    return parser


def _main() -> int:
    try:
        args = _build_parser().parse_args()
        values = vars(args)
        values["max_bytes"] = values.pop("max_mib") * 1024 * 1024
        result = download_hitmo_tracks(**values)
    except _HitmoError as error:
        print(_json.dumps({"error": str(error)}, sort_keys=True))
        return 2
    public_summary = {
        "run": result["run"],
        "requested": result["requested"],
        "matched": result["matched"],
        "downloaded": result["downloaded"],
        "failed": result["failed"],
        "results": result["results"],
    }
    print(_json.dumps(public_summary, ensure_ascii=False, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(_main())
