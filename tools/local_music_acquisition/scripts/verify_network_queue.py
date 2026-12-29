"""Verify the installed CLI, queue, HTTP pacing and publication using silence on loopback."""

from __future__ import annotations

import hashlib
import io
import json
import os
import tempfile
import threading
import time
import wave
from contextlib import redirect_stdout
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

import requests

from local_music_acquisition import cli
from local_music_acquisition import network_budget as budget
from local_music_acquisition.models import AcquiredArtifact
from local_music_acquisition.providers._hitmo_search import Download
from local_music_acquisition.providers._hitmo_transfer import fetch


def silence():
    out = io.BytesIO()
    with wave.open(out, "wb") as track:
        track.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
        track.writeframes(bytes(16 * 16000 * 2))
    return out.getvalue()


class Source(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def do_GET(self):
        self.send_response(200)
        # Match the attachment transport contract. The queue checks the actual WAV.
        self.send_header("Content-Type", "audio/mpeg")
        self.send_header("Content-Disposition", "attachment")
        self.send_header("Content-Length", str(len(self.server.payload)))
        self.end_headers()
        self.wfile.write(self.server.payload)


def verify(root, server):
    state = root / "state"
    budget.initialize(state, 1024, 512)
    playlist = root / "fixture.txt"
    playlist.write_text("Test - First\nTest - Second\n", encoding="utf-8")
    payload = server.payload
    expected = hashlib.sha256(payload).hexdigest()
    calls = []

    def fixture(_provider, item, output):
        # Only the search result and destination URL are fixtures. The real transfer
        # validates the response, checks the size and charges the shared budget.
        calls.append(item.row_number)
        with requests.Session() as session:
            session.trust_env = False
            local = f"http://127.0.0.1:{server.server_port}/silence"
            get = session.get
            with patch.object(session, "get", lambda _url, **kw: get(local, **kw)):
                digest = fetch(
                    session,
                    "https://music.hitmo.net",
                    Download("https://d1.hitmo.net/test.mp3", len(payload)),
                    output / "silence.wav",
                    len(payload),
                    timeout=10,
                )
        if digest != expected:
            raise ValueError("unexpected content")
        return AcquiredArtifact("hitmo", "sha256:" + digest[:12])

    def run(name):
        output = root / name
        args = [
            str(playlist),
            "--output-dir",
            str(output),
            "--queue-dir",
            str(root / (name + "-queue")),
            "--disable-yt-dlp",
            "--disable-jamendo",
            "--hitmo-rights-confirmed",
            "--hitmo-concurrency",
            "2",
            "--workers",
            "2",
            "--max-mib",
            "2",
            "--require-network-budget-v1",
        ]
        before = budget.configure(state)
        start = time.monotonic()
        summary = io.StringIO()
        with redirect_stdout(summary):
            rc = cli.main(args)
        seconds = time.monotonic() - start
        after = budget.configure(state)
        charged = after["charged_bytes"] - before["charged_bytes"]
        if rc or json.loads(summary.getvalue())["downloaded"] != 2:
            raise RuntimeError("queue publication failed")
        tracks = list(output.glob("tracks/*/*/*.wav"))
        if len(tracks) != 2 or any(p.read_bytes() != payload for p in tracks):
            raise ValueError("published byte mismatch")
        # A real transfer can cross 02:00 or 08:00 Moscow time.
        limit = max(before["effective_kib_s"], after["effective_kib_s"])
        if charged > (limit * 1024 * seconds * 1.01):
            raise ValueError("aggregate speed exceeded")
        result = {"bytes": charged, "elapsed_s": round(seconds, 3)}
        if name == "home":
            result["start_kib_s"] = before["effective_kib_s"]
            result["end_kib_s"] = after["effective_kib_s"]
        return result

    with (
        patch.dict(os.environ, {budget.ENV: str(state)}),
        patch.object(cli.HitmoProvider, "acquire", fixture),
    ):
        standard = run("standard")
        cached = run("standard")
        budget.configure(state, protect=30)
        quiet = run("quiet")
        budget.configure(state, home=True)
        resumed = budget.configure(state, protect=0)
        if resumed["quiet_kib_s"] != 512 or resumed["charged_bytes"] != 4 * len(payload):
            raise ValueError("invalid home profile or accounting reset")
        home = run("home")
        if {home["start_kib_s"], home["end_kib_s"]} - {1024, 2048}:
            raise ValueError("unexpected home rate after manual resume")
    if (
        len(calls) != 6
        or standard["bytes"] != 2 * len(payload)
        or quiet["bytes"] != standard["bytes"]
        or home["bytes"] != standard["bytes"]
        or cached["bytes"]
    ):
        raise ValueError("wrong number of downloads or incorrect accounting")
    print(json.dumps({"standard": standard, "replay": cached, "quiet": quiet, "home": home}))


def main():
    if any(key.startswith("ACQUISITION_") for key in os.environ):
        raise ValueError("run in a clean environment outside the production queue")
    with (
        tempfile.TemporaryDirectory() as tmp,
        ThreadingHTTPServer(("127.0.0.1", 0), Source) as server,
    ):
        server.payload = silence()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            verify(Path(tmp).resolve(), server)
        finally:
            server.shutdown()


if __name__ == "__main__":
    main()
