"""Search the public songs catalogue and acquire one verified audio track."""

from __future__ import annotations

import json
import re
import subprocess
import threading
import time
from collections import OrderedDict
from concurrent.futures import Future
from contextlib import suppress
from pathlib import Path
from typing import Any

from autplay.adapters.child_process import provider_child_launch
from autplay.adapters.filesystem.provider_child import ProviderChildError, download_youtube
from autplay.adapters.filesystem.provider_media import ProviderMediaError, po_token_url


class InternetMusicProviderError(RuntimeError):
    def __init__(self, code: str) -> None:
        self.code = code
        self.retryable = code not in {
            "provider_format_unsupported",
            "provider_runtime_unsupported",
            "provider_source_unavailable",
            "provider_track_policy_rejected",
            "provider_token_configuration_invalid",
            "provider_download_too_large",
        }
        super().__init__(code)


class _InteractivePool:
    """Bounded, single-request-at-a-time pipes to isolated public catalogue readers."""

    def __init__(self, *, artwork: bool, details: bool) -> None:
        self._options = [
            "--interactive-session",
            "--json-lines",
            *(["--thumbnail-match"] if artwork else []),
            *(["--release-details"] if details else []),
        ]
        self._slots = threading.BoundedSemaphore(2)
        self._lock = threading.Lock()
        self._idle: dict[subprocess.Popen[bytes], threading.Timer] = {}
        self._started = False

    def _take(self, *, warm: bool) -> subprocess.Popen[bytes] | None:
        with self._lock:
            # A real lookup may already have won the race with API startup.
            if warm and self._started:
                return None
            self._started = True
            while self._idle:
                proc, timer = self._idle.popitem()
                timer.cancel()
                if proc.poll() is None:
                    return proc
                self._close(proc)
        command, env = provider_child_launch()
        return subprocess.Popen(
            [command[0], "-I", "-m", "autplay.adapters.youtube_music_catalog", *self._options],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            env=env,
        )

    @staticmethod
    def _close(proc: subprocess.Popen[bytes]) -> None:
        with suppress(OSError):
            proc.kill()
        proc.wait()
        if proc.stdin:
            with suppress(OSError):
                proc.stdin.close()
        if proc.stdout:
            proc.stdout.close()

    def _release(self, proc: subprocess.Popen[bytes]) -> None:
        def expire() -> None:
            with self._lock:
                if self._idle.get(proc) is not timer:
                    return
                del self._idle[proc]
            self._close(proc)

        timer = threading.Timer(90, expire)
        timer.daemon = True
        with self._lock:
            self._idle[proc] = timer
            timer.start()

    def close_idle(self) -> None:
        with self._lock:
            readers = list(self._idle.items())
            self._idle.clear()
            self._started = False
        for proc, timer in readers:
            timer.cancel()
            self._close(proc)

    def search(self, query: str | None, timeout: float) -> list[dict[str, Any]]:
        deadline = time.monotonic() + timeout
        if not self._slots.acquire(timeout=timeout if query is not None else 0):
            if query is None:
                return []
            raise TimeoutError("catalogue_busy")
        try:
            proc = self._take(warm=query is None)
            if proc is None:
                return []
            # A stalled reader is discarded, never reused for the following query.
            timer = threading.Timer(max(0.0, deadline - time.monotonic()), proc.kill)
            timer.daemon = True
            try:
                assert proc.stdin and proc.stdout
                timer.start()
                proc.stdin.write(json.dumps(query, ensure_ascii=True).encode() + b"\n")
                proc.stdin.flush()
                line = proc.stdout.readline(1024 * 1024 + 1)
                if not line.endswith(b"\n") or len(line) > 1024 * 1024:
                    raise ValueError("invalid_catalogue_frame")
                rows: list[dict[str, Any]] = json.loads(line)
                if not isinstance(rows, list) or not all(isinstance(row, dict) for row in rows):
                    raise ValueError("invalid_catalogue_frame")
            except BaseException:
                self._close(proc)
                raise
            finally:
                timer.cancel()
                timer.join()
            self._release(proc)
            return rows
        finally:
            self._slots.release()


class InternetMusicProvider:
    def __init__(self, *, release_details: bool = False) -> None:
        self.release_details = release_details
        self._interactive_lock = threading.Lock()
        self._readers = {
            art: _InteractivePool(artwork=art, details=release_details) for art in (False, True)
        }
        self._pending: dict[tuple[str, bool], Future[list[dict[str, Any]]]] = {}
        self._interactive_pages: OrderedDict[
            tuple[str, bool], tuple[float, list[dict[str, Any]]]
        ] = OrderedDict()

    def search(self, query: str) -> list[dict[str, Any]]:
        return self._search(query, released_performance=False)

    def warm_interactive(self) -> None:
        """Prepare one public reader without any search, cache entry or user identity."""
        self._readers[False].search(None, 4.0)

    def close_interactive(self) -> None:
        for pool in self._readers.values():
            pool.close_idle()

    def search_interactive(self, query: str, *, artwork_only: bool = False) -> list[dict[str, Any]]:
        # Cache only the public catalogue rows. Every operation still checks the
        # owner and allowed sources and receives its own selection receipt.
        key = query, artwork_only
        with self._interactive_lock:
            old = self._interactive_pages.get(key)
            if old and time.monotonic() < old[0]:
                return [dict(row) for row in old[1]]
            future = self._pending.get(key)
            leader = future is None
            if future is None:
                future = self._pending[key] = Future()
        if not leader:
            return [dict(row) for row in future.result(timeout=5)]
        try:
            rows = self._search(
                query,
                released_performance=False,
                timeout=5,
                interactive=True,
                artwork_only=artwork_only,
            )
            result = [dict(row) for row in rows]
            if result:
                with self._interactive_lock:
                    self._interactive_pages[key] = time.monotonic() + 90, result
                    self._interactive_pages.move_to_end(key)
                    if len(self._interactive_pages) > 64:
                        self._interactive_pages.popitem(last=False)
            future.set_result(result)
            return rows
        except BaseException as exc:
            future.set_exception(exc)
            raise
        finally:
            with self._interactive_lock:
                self._pending.pop(key, None)

    def recent_search(self, query: str, *, wait: bool = True) -> list[dict[str, Any]]:
        """Only reuse the catalogue for this search. Never delay it behind a thumbnail."""
        key = query, False
        with self._interactive_lock:
            old = self._interactive_pages.get(key)
            if old and time.monotonic() < old[0]:
                return [dict(row) for row in old[1]]
            pending = self._pending.get(key)
        if wait and pending is not None:
            with suppress(Exception):
                return [dict(row) for row in pending.result(timeout=0.45)]
        return []

    def search_favorites(self, query: str) -> list[dict[str, Any]]:
        return self._search(query, released_performance=False, favorites=True)

    def search_released_performance(self, query: str) -> list[dict[str, Any]]:
        return self._search(query, released_performance=True)

    def search_for_popular_release(self, query: str) -> list[dict[str, Any]]:
        return self._search(query, released_performance=False, include_explicit=True)

    def _search(
        self,
        query: str,
        *,
        released_performance: bool,
        include_explicit: bool = False,
        favorites: bool = False,
        timeout: float = 35,
        interactive: bool = False,
        artwork_only: bool = False,
    ) -> list[dict[str, Any]]:
        if interactive:
            return self._readers[artwork_only].search(query, timeout)
        launcher, environment = provider_child_launch()
        result = subprocess.run(
            [
                launcher[0],
                "-I",
                "-m",
                "autplay.adapters.youtube_music_catalog",
                query,
                *(["--released-performance"] if released_performance else []),
                *(["--include-explicit"] if include_explicit else []),
                *(["--release-details"] if self.release_details else []),
                *(["--favorites-expansion"] if favorites else []),
            ],
            capture_output=True,
            timeout=timeout,
            check=True,
            env=environment,
        )
        if len(result.stdout) > 1024 * 1024:
            raise ValueError("music_search_response_too_large")
        candidates: list[dict[str, Any]] = json.loads(result.stdout)
        return candidates

    def download(self, candidate_id: str, directory: Path) -> Path:
        return self._download(candidate_id, directory, released_performance=False)

    def download_favorite(self, candidate_id: str, directory: Path) -> Path:
        return self._download(
            candidate_id, directory, released_performance=False, exclude_covers=True
        )

    def download_released_performance(self, candidate_id: str, directory: Path) -> Path:
        return self._download(candidate_id, directory, released_performance=True)

    def _download(
        self,
        candidate_id: str,
        directory: Path,
        *,
        released_performance: bool,
        exclude_covers: bool = False,
    ) -> Path:
        if not re.fullmatch(r"[A-Za-z0-9_-]{11}", candidate_id):
            raise ValueError("music_candidate_invalid")
        try:
            po_token_url(required=True)
            directory.mkdir(mode=0o700, parents=True, exist_ok=True)
            if exclude_covers:
                return download_youtube(candidate_id, directory, 2 * 1024**3, exclude_covers=True)
            if released_performance:
                return download_youtube(
                    candidate_id, directory, 2 * 1024**3, released_performance=True
                )
            return download_youtube(candidate_id, directory, 2 * 1024**3)
        except (ProviderChildError, ProviderMediaError) as error:
            raise InternetMusicProviderError(error.code) from error
