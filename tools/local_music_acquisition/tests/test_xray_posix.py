from __future__ import annotations

import hashlib
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import time
from contextlib import suppress
from pathlib import Path

import pytest

pytestmark = pytest.mark.skipif(sys.platform == "win32", reason="POSIX server signals/launcher")


@pytest.mark.parametrize("signum", [signal.SIGINT, signal.SIGTERM])
def test_real_cli_signal_waits_for_download_and_reaps_xray(tmp_path, signum, audio):
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    binary, config = tmp_path / "xray", tmp_path / "config.json"
    child_pid, active = tmp_path / "child.pid", tmp_path / "download.active"
    binary.write_text(
        f"#!{sys.executable}\n"
        "import os,socket,sys,time\nfrom pathlib import Path\n"
        f"Path({str(child_pid)!r}).write_text(str(os.getpid()))\n"
        "print('secret-UUID', flush=True)\n"
        "print('secret-key', file=sys.stderr, flush=True)\n"
        f"s=socket.socket(); s.bind(('127.0.0.1',{port})); s.listen()\n"
        "time.sleep(30)\n"
    )
    binary.chmod(0o700)
    config.write_text("{}")
    playlist = tmp_path / "playlist.txt"
    playlist.write_text("Artist - One\nArtist - Two\n")
    sample = tmp_path / "sample.wav"
    sample.write_bytes(audio)
    ref = "sha256:" + hashlib.sha256(audio).hexdigest()[:12]
    script = (
        "import sys,time\nfrom pathlib import Path\n"
        "from local_music_acquisition import cli\n"
        "from local_music_acquisition.models import AcquiredArtifact\n"
        "from local_music_acquisition.providers.music_sites import SoundCloudProvider\n"
        "def acquire(self,item,output,*,proxy_url):\n"
        f" Path({str(active)!r}).write_text('active')\n"
        " time.sleep(0.5)\n"
        f" (output / (item.title + '.wav')).write_bytes(Path({str(sample)!r}).read_bytes())\n"
        f" return AcquiredArtifact(self.name,{ref!r})\n"
        "SoundCloudProvider._acquire=acquire\n"
        "sys.exit(cli.main(sys.argv[1:]))\n"
    )
    process = subprocess.Popen(
        [
            sys.executable,
            "-c",
            script,
            str(playlist),
            "--output-dir",
            str(tmp_path / "music"),
            "--disable-jamendo",
            "--disable-hitmo",
            "--disable-yt-dlp",
            "--enable-soundcloud",
            "--soundcloud-rights-confirmed",
            "--soundcloud-requires-proxy",
            "--xray-binary",
            str(binary),
            "--xray-config",
            str(config),
            "--xray-proxy-url",
            f"socks5h://127.0.0.1:{port}",
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        start_new_session=True,
    )
    try:
        deadline = time.monotonic() + 5
        while not active.exists() and process.poll() is None and time.monotonic() < deadline:
            time.sleep(0.01)
        assert active.exists()
        process.send_signal(signum)
        stdout, stderr = process.communicate(timeout=5)
        assert process.returncode == 1, stderr
        report = json.loads(stdout)
        assert report["downloaded"] == 1
        assert report["outcomes"][1]["error_code"] == "download_interrupted"
        assert "secret" not in stdout + stderr
        with pytest.raises(ProcessLookupError):
            os.kill(int(child_pid.read_text()), 0)
    finally:
        with suppress(ProcessLookupError):
            os.killpg(process.pid, signal.SIGKILL)
        process.wait(timeout=5)


@pytest.mark.parametrize("cpus,workers", [("6", "2"), ("4", "4"), ("0", "2"), ("6", "9")])
def test_docker_launcher_mounts_existing_xray_without_host_network(tmp_path, cpus, workers):
    script = Path(__file__).parents[1] / "docker" / "run-queue.sh"
    arguments = tmp_path / "docker-args.json"
    binary = tmp_path / "docker"
    binary.write_text(
        f"#!{sys.executable}\nimport json,sys\nfrom pathlib import Path\n"
        f"Path({str(arguments)!r}).write_text(json.dumps(sys.argv[1:]))\n"
    )
    binary.chmod(0o700)
    for name in ("playlist.txt", "seccomp.json", "xray-config.json"):
        (tmp_path / name).write_text("{}")
    env = os.environ | {
        "PATH": f"{tmp_path}:{os.environ['PATH']}",
        "ACQUISITION_IMAGE": "fixture-image",
        "ACQUISITION_SECCOMP": str(tmp_path / "seccomp.json"),
        "ACQUISITION_PROXY_PROVIDERS": "yt_dlp,soundcloud,bandcamp",
        "ACQUISITION_XRAY_BINARY": sys.executable,
        "ACQUISITION_XRAY_CONFIG": str(tmp_path / "xray-config.json"),
        "ACQUISITION_CONTAINER_NAME": "fixture-queue",
        "ACQUISITION_UID": "1000",
        "ACQUISITION_GID": "1001",
        "ACQUISITION_CPUS": cpus,
        "ACQUISITION_WORKERS": workers,
    }
    result = subprocess.run(
        [
            "bash",
            str(script),
            str(tmp_path / "playlist.txt"),
            str(tmp_path / "queue"),
            str(tmp_path / "music"),
        ],
        env=env,
        capture_output=True,
        text=True,
        timeout=5,
    )
    if cpus == "0" or workers == "9":
        assert result.returncode == 2
        assert not arguments.exists()
        return
    assert result.returncode == 0, result.stderr
    args = json.loads(arguments.read_text())
    assert args[args.index("--cpus") + 1] == cpus
    assert args[args.index("--workers") + 1] == workers
    assert args[args.index("--user") + 1] == "1000:1001"
    assert args[args.index("--name") + 1] == "fixture-queue"
    assert args[args.index("--xray-proxy-url") + 1] == "socks5h://127.0.0.1:10808"
    assert args[args.index("--xray-idle-timeout") + 1] == "60"
    assert args[args.index("--xray-config") + 1] == "/run/secrets/xray-config.json"
    assert any("dst=/run/secrets/xray-config.json,readonly" in arg for arg in args)
    assert all(f"--{site}-requires-proxy" in args for site in ("yt-dlp", "soundcloud", "bandcamp"))
    assert "--network" not in args and "--privileged" not in args
    assert "--cap-add" not in args and "--cap-drop" in args
    assert f"seccomp={tmp_path / 'seccomp.json'}" in args


def test_queue_launcher_keeps_four_proxy_routes_and_soundcloud_client(tmp_path):
    script = Path(__file__).parents[1] / "docker" / "run-queue.sh"
    # Restrict PATH to the capture stub and the file utilities used by the launcher.
    for tool in ("realpath", "mkdir"):
        (tmp_path / tool).symlink_to(shutil.which(tool))
    docker = tmp_path / "docker"
    docker.write_text('#!/bin/sh\nprintf "%s\\n" "$@"\n')
    docker.chmod(0o700)
    for name in ("tracks", "config", "soundcloud", "jamendo"):
        (tmp_path / name).write_text("fixture")
    env = {
        "PATH": str(tmp_path),
        "ACQUISITION_IMAGE": "test-image",
        "ACQUISITION_UID": "1000",
        "ACQUISITION_GID": "1000",
        "ACQUISITION_XRAY_BINARY": sys.executable,
        "ACQUISITION_XRAY_CONFIG": str(tmp_path / "config"),
        "ACQUISITION_ENABLE_YOUTUBE": "1",
        "ACQUISITION_ENABLE_SOUNDCLOUD": "1",
        "ACQUISITION_ENABLE_BANDCAMP": "1",
        "ACQUISITION_PROXY_PROVIDERS": "yt_dlp,soundcloud,bandcamp,jamendo",
        "ACQUISITION_SOUNDCLOUD_CLIENT_ID": str(tmp_path / "soundcloud"),
        "ACQUISITION_JAMENDO_ID": str(tmp_path / "jamendo"),
    }
    args = subprocess.check_output(
        ["/bin/bash", script, tmp_path / "tracks", tmp_path / "queue", tmp_path / "music"],
        text=True,
        env=env,
        timeout=5,
    ).splitlines()
    providers = ("yt-dlp", "soundcloud", "bandcamp", "jamendo")
    assert [a for a in args if a.endswith("-requires-proxy")] == [
        f"--{name}-requires-proxy" for name in providers
    ]
    assert "--enable-soundcloud" in args and "--enable-bandcamp" in args
    assert "--disable-yt-dlp" not in args and "--disable-jamendo" not in args
    for name in ("soundcloud", "jamendo"):
        client = f"/run/secrets/{name}-client-id"
        option = f"--{name}-client-id-file"
        assert args.count(option) == 1 and args[args.index(option) + 1] == client
        assert f"type=bind,src={(tmp_path / name).resolve()},dst={client},readonly" in args
    assert "fixture" not in args


def test_http_queue_without_browser_profile(tmp_path):
    script = Path(__file__).parents[1] / "docker" / "run-queue.sh"
    docker = tmp_path / "docker"
    docker.write_text('#!/bin/sh\nprintf "%s\\n" "$@"\n')
    docker.chmod(0o700)
    playlist = tmp_path / "tracks.txt"
    playlist.write_text("Artist - Song")
    env = {
        "PATH": f"{tmp_path}:{os.environ['PATH']}",
        "ACQUISITION_IMAGE": "test-image",
        "ACQUISITION_ENABLE_HITMO": "1",
        "ACQUISITION_ENABLE_SOUNDCLOUD": "1",
        "ACQUISITION_ENABLE_BANDCAMP": "0",
    }
    args = subprocess.check_output(
        ["bash", script, playlist, tmp_path / "queue", tmp_path / "music"],
        text=True,
        env=env,
        timeout=5,
    ).splitlines()
    assert "--hitmo-rights-confirmed" in args and "--soundcloud-rights-confirmed" in args
    assert "--enable-soundcloud" in args and "--disable-yt-dlp" in args
    assert "--enable-bandcamp" not in args
    assert "--cap-add" not in args and "--hitmo-cdp-endpoint" not in args
    assert not any(arg.startswith("seccomp=") for arg in args)
