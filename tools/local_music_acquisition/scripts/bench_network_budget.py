"""Bounded synthetic HTTP test. Only 127.0.0.1, no provider, proxy or library."""

from __future__ import annotations

import hashlib
import http.client
import json
import math
import multiprocessing as mp
import os
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import requests

from local_music_acquisition import network_budget as budget
from local_music_acquisition.providers._hitmo_search import Download
from local_music_acquisition.providers._hitmo_transfer import fetch

HOST = "127.0.0.1"
MIB = 1024**2
BLOCK = bytes(64 * 1024)


class Source(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def do_HEAD(self):
        self.send_response(204)
        self.end_headers()

    def do_GET(self):
        size = {"/full": 2 * MIB, "/part": MIB // 2, "/small": MIB // 4}.get(self.path)
        if not size:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "audio/mpeg")
        self.send_header("Content-Disposition", "attachment")
        self.send_header("Content-Length", str(size))
        self.end_headers()
        for _ in range(size // len(BLOCK)):
            self.wfile.write(BLOCK)


class Fixture(requests.Session):
    def __init__(self, port, size):
        super().__init__()
        self.trust_env = False
        path = {2 * MIB: "full", MIB // 2: "part", MIB // 4: "small"}[size]
        self.local_url = f"http://{HOST}:{port}/{path}"

    def get(self, url, **kwargs):
        # The allowlist example never reaches the transport or DNS.
        return super().get(self.local_url, **kwargs)


def receive(port, size, target, ready, start, completed):
    with budget.session(), Fixture(port, size) as session:
        candidate = Download("https://d1.hitmo.net/dummy.mp3", size)
        ready.wait(timeout=12)
        if not start.wait(8):
            raise TimeoutError
        ref = fetch(session, "https://music.hitmo.net", candidate, target, size, 10)
        finished = time.perf_counter()
        if ref != hashlib.sha256(bytes(size)).hexdigest() or target.stat().st_size != size:
            raise ValueError("fixture mismatch")
        completed.put(finished)


def sample(root, port, readers, size, mode):
    context = mp.get_context("spawn")
    ready = context.Barrier(readers + 1)
    start, completed = context.Event(), context.Queue()
    workers = [
        context.Process(
            target=receive,
            args=(port, size, root / f"{mode}-{i}", ready, start, completed),
        )
        for i in range(readers)
    ]
    state = root / "state"
    before = budget.configure(state)
    rate = before["effective_kib_s"]
    times, errors = [], 0
    try:
        for worker in workers:
            worker.start()
        ready.wait(timeout=12)
        begin = time.perf_counter()
        start.set()
        while any(worker.is_alive() for worker in workers):
            t0 = time.perf_counter()
            if t0 - begin > 12:
                raise TimeoutError
            # One independent, low-rate, interactive HTTP request.
            conn = http.client.HTTPConnection(HOST, port, timeout=0.5)
            try:
                conn.request("HEAD", "/ping")
                if conn.getresponse().status != 204:
                    raise ValueError("unexpected status")
                times.append(1000 * (time.perf_counter() - t0))
            except (OSError, http.client.HTTPException):
                errors += 1
            finally:
                conn.close()
            time.sleep(0.025)
        if any(worker.exitcode for worker in workers):
            raise ValueError("download process failed")
        elapsed = max(completed.get(timeout=2) for _ in workers) - begin
    finally:
        for worker in workers:
            if worker.is_alive():
                worker.terminate()
            if worker.pid is not None:
                worker.join(timeout=2)
        completed.close()
    charged = budget.configure(state)["charged_bytes"] - before["charged_bytes"]
    speed = size * readers / elapsed / 1024
    if charged != readers * size or speed > 1.01 * rate or not times:
        raise ValueError("shared budget or HTTP probe failed")
    return {
        "mode": mode,
        "readers": readers,
        "kib_s": rate,
        "measured_kib_s": round(speed, 2),
        "seconds": round(elapsed, 4),
        "charged_bytes": charged,
        "http_samples": len(times),
        "http_errors": errors,
        "http_ms": {
            str(p): round(sorted(times)[math.ceil(len(times) * p / 100) - 1], 3)
            for p in (50, 95, 99)
        },
    }


def main():
    if budget.enabled():
        raise ValueError("run outside any configured acquisition queue")
    with tempfile.TemporaryDirectory() as tmp, ThreadingHTTPServer((HOST, 0), Source) as server:
        root = Path(tmp).resolve()
        state = root / "state"
        budget.initialize(state, 1024, 512)
        os.environ[budget.ENV] = str(state)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            port = server.server_port
            results = [
                sample(root, port, 1, 2 * MIB, "one"),
                sample(root, port, 4, MIB // 2, "four"),
            ]
            budget.configure(state, protect=30)
            results.append(sample(root, port, 4, MIB // 4, "quiet"))
            budget.configure(state, protect=0)
            results.append(sample(root, port, 4, MIB // 4, "resume"))
            print(json.dumps(results, sort_keys=True))
        finally:
            del os.environ[budget.ENV]
            server.shutdown()


if __name__ == "__main__":
    main()
