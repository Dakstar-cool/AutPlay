"""Short-lived search requests are independent of durable downloads and cancellation."""

from __future__ import annotations

import threading
import time
from collections.abc import Callable, Mapping
from concurrent.futures import Future, ThreadPoolExecutor, wait
from contextlib import suppress
from pathlib import Path
from uuid import UUID

from .orchestrator import PlaylistDownloadError
from .providers.base import HTTP_PRIORITY
from .queue_store import read_json
from .search_catalogues import Row, lookup


class SearchInbox:
    def __init__(
        self,
        root: Path,
        authorized: list[str],
        env: Mapping[str, str],
        publish: Callable[[Path, object], None],
    ) -> None:
        self.root = root / "search"
        # YouTube Music has its own server-side catalogue and transport policy.
        self.sources = sorted(
            (s for s in authorized if s != "yt_dlp"), key=lambda s: s not in HTTP_PRIORITY
        )
        self.env = env
        self.publish = publish
        self.busy: dict[str, Future[list[Row]]] = {}

    def run(self, stop: threading.Event) -> None:
        # A slow first group must not use the whole deadline before other sites start.
        # One outstanding lookup per granted site, at most nine here. YouTube runs on Sona.
        with ThreadPoolExecutor(
            max_workers=max(1, len(self.sources)), thread_name_prefix="search"
        ) as pool:
            while not stop.wait(0.1):
                with suppress(OSError):
                    self.poll(pool)

    def poll(self, pool: ThreadPoolExecutor) -> None:
        if self.root.is_symlink() or self.root.is_junction() or not self.root.is_dir():
            return
        for path in self.root.iterdir():
            if path.suffix not in {".query", ".reply"}:
                continue
            with suppress(ValueError, OSError, PlaylistDownloadError, OverflowError):
                if str(UUID(path.stem)) != path.stem or path.is_symlink():
                    continue
                if time.time() - path.stat().st_mtime > 15:
                    path.unlink(missing_ok=True)
                    continue
                if path.suffix == ".query" and not path.with_suffix(".reply").exists():
                    self._answer(path, pool)
                    return

    def _answer(self, path: Path, pool: ThreadPoolExecutor) -> None:
        request = read_json(path, max_bytes=4096)
        query = request.get("query")
        allowed = request.get("sources")
        expires = request.get("expires")
        if (
            request.get("version") != 1
            or not isinstance(query, str)
            or not query.isprintable()
            or not 1 <= len(query.strip()) <= 200
            or not isinstance(allowed, list)
            or not 1 <= len(allowed) <= 10
            or not isinstance(expires, int | float)
            or not 0 < (remaining := expires - time.time()) <= 6
        ):
            path.unlink(missing_ok=True)
            return
        deadline = time.monotonic() + min(4.0, remaining - 0.3)
        pending: dict[str, Future[list[Row]]] = {}
        for name in self.sources:
            if name not in allowed or (name in self.busy and not self.busy[name].done()):
                continue
            future = pool.submit(lookup, name, query, self.env, deadline)
            pending[name] = self.busy[name] = future
        done, unfinished = wait(pending.values(), timeout=max(0, deadline - time.monotonic()))
        for task in unfinished:
            task.cancel()
        results = {
            name: task.result()
            for name, task in pending.items()
            if task in done and not task.cancelled() and task.exception() is None
        }
        if path.is_file() and time.time() < expires:
            self.publish(path.with_suffix(".reply"), {"version": 1, "results": results})
