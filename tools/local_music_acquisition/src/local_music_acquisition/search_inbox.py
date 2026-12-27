"""Short-lived search requests are independent of durable downloads and cancellation."""

from __future__ import annotations

import base64
import json
import os
import re
import threading
import time
from collections import OrderedDict
from collections.abc import Callable, Iterator, Mapping
from concurrent.futures import Future, ThreadPoolExecutor, wait
from contextlib import contextmanager, nullcontext, suppress
from pathlib import Path
from uuid import UUID

from .orchestrator import PlaylistDownloadError
from .providers.base import HTTP_PRIORITY
from .queue_store import read_json
from .search_artwork import fetch_cover
from .search_catalogues import Row, lookup
from .xray import XrayConfig, XrayManager, proxy_address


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
        self.cache_lock = threading.Lock()
        self.pages: OrderedDict[tuple[str, str], tuple[float, list[Row]]] = OrderedDict()
        self.transport: XrayManager | None = None
        if env.get("ACQUISITION_MANAGED_SEARCH_PROXY") == "1":
            config = XrayConfig(
                binary=Path(env["ACQUISITION_XRAY_BINARY"]),
                config=Path(env["ACQUISITION_XRAY_CONFIG"]),
                proxy_url=env["ACQUISITION_XRAY_PROXY_URL"],
                startup_timeout=2,
                idle_timeout=3,
                stop_timeout=3,
            )
            if env.get("ACQUISITION_XRAY_ASSETS"):
                os.environ["XRAY_LOCATION_ASSET"] = env["ACQUISITION_XRAY_ASSETS"]
            self.transport = XrayManager(config)

    @contextmanager
    def _transport(self, site: str) -> Iterator[None]:
        if self.transport is None or site not in self.env.get(
            "ACQUISITION_PROXY_PROVIDERS", ""
        ).split(","):
            yield
            return
        config = self.transport.config
        host, port = proxy_address(config.proxy_url)
        (inbound,) = json.loads(config.config.read_bytes())["inbounds"]
        if (inbound.get("listen"), inbound.get("port"), inbound.get("protocol")) != (
            host,
            port,
            "socks",
        ):
            raise ValueError("search_transport_mismatch")
        with self.transport.lease():
            yield

    def _lookup(self, site: str, query: str, deadline: float) -> list[Row]:
        # The inbox belongs to one operator profile. _answer intersects the current
        # grants before dispatch. Failed lookups must not poison subsequent searches.
        key = site, query
        with self.cache_lock:
            old = self.pages.get(key)
            if old and time.monotonic() < old[0]:
                return [dict(row) for row in old[1]]
        # Jamendo catalogue requests carry a client ID and always go direct.
        # Artwork has its own proxy policy in _cover.
        with nullcontext() if site == "jamendo" else self._transport(site):
            rows = lookup(site, query, self.env, deadline)
        if rows and time.monotonic() < deadline:
            with self.cache_lock:
                self.pages[key] = time.monotonic() + 90, [dict(row) for row in rows]
                self.pages.move_to_end(key)
                if len(self.pages) > 96:
                    self.pages.popitem(last=False)
        return rows

    def run(self, stop: threading.Event) -> None:
        covers = threading.Thread(target=self._covers, args=(stop,), name="search-covers")
        covers.start()
        try:
            self._queries(stop)
        finally:
            stop.set()
            covers.join()
            if self.transport is not None:
                self.transport.close()

    def _covers(self, stop: threading.Event) -> None:
        # Cover requests never wait behind a catalogue search or consume its workers.
        pending: dict[Path, Future[None]] = {}
        with ThreadPoolExecutor(max_workers=4, thread_name_prefix="cover") as pool:
            while not stop.wait(0.06):
                pending = {p: f for p, f in pending.items() if not f.done()}
                with suppress(OSError):
                    if self.root.is_symlink() or self.root.is_junction():
                        continue
                    for path in self.root.iterdir():
                        if path.suffix not in {".cover", ".thumb"} or path.is_symlink():
                            continue
                        with suppress(ValueError, OSError):
                            if str(UUID(path.stem)) != path.stem:
                                continue
                            if time.time() - path.stat().st_mtime > 15:
                                path.unlink(missing_ok=True)
                            elif (
                                path.suffix == ".cover"
                                and path not in pending
                                and len(pending) < 4
                                and not path.with_suffix(".thumb").exists()
                            ):
                                pending[path] = pool.submit(self._cover, path)

    def _cover(self, path: Path) -> None:
        doc = read_json(path, max_bytes=1024)
        source, ref, expires = doc.get("source"), doc.get("ref"), doc.get("expires")
        if not (
            doc.get("version") == 1
            and isinstance(source, str)
            and source in self.sources
            and isinstance(ref, str)
            and re.fullmatch("[0-9a-f]{64}", ref)
            and isinstance(expires, int | float)
            and 0 < expires - time.time() <= 7
        ):
            path.unlink(missing_ok=True)
            return
        image = None
        with suppress(Exception), self._transport(source):
            image = fetch_cover(source, ref, self.env)
        if path.is_file() and time.time() < expires:
            self.publish(
                path.with_suffix(".thumb"),
                {
                    "version": 1,
                    "ref": ref,
                    "data": base64.b64encode(image or b"").decode("ascii"),
                },
            )

    def _queries(self, stop: threading.Event) -> None:
        # A slow first group must not use the whole deadline before other sites start.
        # One outstanding lookup per granted site, at most nine here. YouTube runs on Sona.
        with ThreadPoolExecutor(
            max_workers=max(1, len(self.sources)), thread_name_prefix="search"
        ) as pool:
            while not stop.wait(0.05):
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
            future = pool.submit(self._lookup, name, query, deadline)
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
