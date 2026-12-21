from __future__ import annotations

import json
import os
import subprocess
import sys
import time
from pathlib import Path

import pytest


@pytest.mark.skipif(sys.platform == "win32", reason="POSIX container entrypoint")
def test_http_entrypoint_execs_worker_without_starting_browser(tmp_path: Path) -> None:
    script = Path(__file__).resolve().parents[1] / "docker" / "entrypoint.sh"
    if not script.exists():
        script = Path("/usr/local/bin/acquisition-entrypoint")
    browser = tmp_path / "chromium"
    browser.write_text('#!/bin/sh\ntouch "$MARKER"\nexit 1\n')
    browser.chmod(0o755)
    worker = tmp_path / "local-music-acquire"
    worker.write_text(
        f"#!{sys.executable}\n"
        "import json, os, signal, sys\n"
        "signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))\n"
        "print(json.dumps([os.getpid(), os.umask(0o077), sys.argv[1:]]), flush=True)\n"
        "signal.pause()\n"
    )
    worker.chmod(0o755)
    marker = tmp_path / "browser-started"
    output = tmp_path / "result"
    args = ["a playlist.txt", "--queue-dir", "/queue", "--hitmo-with-soundcloud"]
    env = os.environ | {"PATH": f"{tmp_path}:{os.environ['PATH']}", "MARKER": str(marker)}
    with output.open("wb") as stream:
        process = subprocess.Popen(["sh", str(script), *args], env=env, stdout=stream)
        try:
            deadline = time.monotonic() + 5
            while not output.stat().st_size and time.monotonic() < deadline:
                if process.poll() is not None:
                    break
                time.sleep(0.01)
            assert not marker.exists()
            assert json.loads(output.read_text()) == [process.pid, 0o077, args]
            process.terminate()
            assert process.wait(timeout=3) == 0
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=3)
