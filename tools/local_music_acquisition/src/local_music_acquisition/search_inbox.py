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
from concurrent.futures import FIRST_COMPLETED, Future, ThreadPoolExecutor, wait
from contextlib import contextmanager, nullcontext, suppress
from copy import copy
from pathlib import Path
from uuid import UUID

from requests.adapters import HTTPAdapter

from .orchestrator import PlaylistDownloadError
from .providers.base import HTTP_PRIORITY
from .queue_store import read_json
from .search_artwork import fetch_cover
from .search_catalogues import BandcampDetails, Row, SoundCloudSearchClient, lookup, warm_soundcloud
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
        # One outstanding lookup per site, with a second origin for Hitmo.
        self._https = {
            site: HTTPAdapter(pool_connections=2, pool_maxsize=1)
            for site in self.sources
            if site in HTTP_PRIORITY
        }
        self.soundcloud = SoundCloudSearchClient()
        self.bandcamp = BandcampDetails()
        self._soundcloud_started = False
        self.cover_client = SoundCloudSearchClient()
        self.cover_lookup = threading.Lock()
        self.lightaudio_lookup = threading.Lock()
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

    def _warm_soundcloud(self, stop: threading.Event) -> None:
        proxy = self.env.get("ACQUISITION_XRAY_PROXY_URL")
        if (
            stop.is_set()
            or "soundcloud" not in self.sources
            or "soundcloud" not in self.env.get("ACQUISITION_PROXY_PROVIDERS", "").split(",")
            or not proxy
        ):
            return
        deadline = time.monotonic() + 5
        with suppress(Exception), self._transport("soundcloud"):
            client = warm_soundcloud(
                proxy, self.env.get("ACQUISITION_SOUNDCLOUD_CLIENT_ID"), deadline
            )
            # Never replace a live worker's bootstrap, even if its query finished first.
            with self.cache_lock:
                if client and not self._soundcloud_started and not stop.is_set():
                    self.soundcloud = client

    def _lookup(self, site: str, query: str, deadline: float) -> list[Row]:
        # The inbox belongs to one operator profile. _answer intersects the current
        # grants before dispatch. Failed lookups must not poison subsequent searches.
        key = site, query
        with self.cache_lock:
            if site == "soundcloud":
                self._soundcloud_started = True
            old = self.pages.get(key)
            if old and time.monotonic() < old[0]:
                return [dict(row) for row in old[1]]
        # Jamendo catalogue requests carry a client ID and always go direct.
        # Artwork has its own proxy policy in _cover.
        with nullcontext() if site == "jamendo" else self._transport(site):
            if site == "soundcloud":
                rows = lookup(site, query, self.env, deadline, self.soundcloud)
                # Seed the standby worker without waiting for it. Only copy
                # the public bootstrap, never a connection or a user session.
                if rows and self.cover_lookup.acquire(blocking=False):
                    try:
                        self.cover_client = copy(self.soundcloud)
                    finally:
                        self.cover_lookup.release()
            elif site == "bandcamp":
                rows = lookup(site, query, self.env, deadline, bandcamp=self.bandcamp)
            elif site in self._https:
                rows = lookup(site, query, self.env, deadline, None, None, self._https[site])
            else:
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
        bootstrap = threading.Thread(
            target=self._warm_soundcloud, args=(stop,), name="soundcloud-bootstrap", daemon=True
        )
        covers.start()
        bootstrap.start()
        try:
            self._queries(stop)
        finally:
            stop.set()
            # The query executor has joined. Cover workers have their own sessions.
            for adapter in self._https.values():
                adapter.close()
            covers.join()
            bootstrap.join(timeout=0.25)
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
        doc = read_json(path, max_bytes=4096)
        if doc.get("artwork_only") is True:
            self._cover_candidates(path, doc)
            return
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

    def _cover_candidates(self, path: Path, doc: Mapping[str, object]) -> None:
        """One metadata-only lookup alongside the normal cover workers."""
        query = doc.get("query")
        expires = doc.get("expires")
        requested = doc.get("sources")
        site = "lightaudio" if requested == ["lightaudio"] else "soundcloud"
        if not (
            doc.get("version") == 1
            and requested == [site]
            and site in self.sources
            and isinstance(query, str)
            and query.isprintable()
            and 1 <= len(query.strip()) <= 200
            and isinstance(expires, int | float)
            and 0 < (remaining := expires - time.time()) <= 4
        ):
            path.unlink(missing_ok=True)
            return
        rows: list[Row] = []
        deadline = time.monotonic() + remaining - 0.1
        lock = self.lightaudio_lookup if site == "lightaudio" else self.cover_lookup
        if lock.acquire(timeout=min(remaining, 0.85)):
            try:
                if path.is_file() and time.monotonic() < deadline:
                    with suppress(Exception), self._transport(site):
                        client = self.cover_client if site == "soundcloud" else None
                        rows = lookup(site, query, self.env, deadline, client)
            finally:
                lock.release()
        if path.is_file() and time.time() < expires:
            self.publish(
                path.with_suffix(".thumb"),
                {
                    "version": 1,
                    "results": {site: [row for row in rows if row.get("cover_ref")]},
                },
            )

    def _queries(self, stop: threading.Event) -> None:
        # A slow first group must not use the whole deadline before other sites start.
        # One outstanding lookup per granted site, at most nine here. YouTube runs on Sona.
        with ThreadPoolExecutor(
            max_workers=max(1, len(self.sources)), thread_name_prefix="search"
        ) as pool:
            while not stop.wait(0.025):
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
        # Replace one bounded, cumulative reply atomically. A slow reader may skip a
        # revision, but never loses a source. Older API processes request only the final reply.
        progressive = request.get("progressive") is True
        remaining_tasks = set(pending.values())
        # Coalesce the first fast replies briefly so a close Hitmo match can rank
        # first. Never block the first page on an unavailable preferred site.
        prefer_until = time.monotonic() + 0.16
        added = False
        results: dict[str, list[Row]] = {}
        while remaining_tasks and time.monotonic() < deadline and path.is_file():
            wake = min(deadline, prefer_until) if added else deadline
            done, remaining_tasks = wait(
                remaining_tasks,
                timeout=max(0, wake - time.monotonic()),
                return_when=FIRST_COMPLETED,
            )
            for name, task in pending.items():
                if task in done and not task.cancelled() and task.exception() is None:
                    results[name] = task.result()
                    if progressive and results[name] and not added:
                        added = True
                        prefer_until = min(prefer_until, time.monotonic() + 0.035)
            if pending.get("hitmo") in remaining_tasks and time.monotonic() < prefer_until:
                continue
            if (
                progressive
                and added
                and remaining_tasks
                and path.is_file()
                and time.monotonic() < deadline
            ):
                added = False
                self.publish(
                    path.with_suffix(".reply"),
                    {"version": 1, "pending": True, "results": dict(results)},
                )
        for task in remaining_tasks:
            task.cancel()
        if path.is_file() and time.time() < expires:
            self.publish(path.with_suffix(".reply"), {"version": 1, "results": results})
