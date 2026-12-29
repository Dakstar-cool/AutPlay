"""Bounded transport for SoundCloud's clear AAC fMP4 VOD playlists."""

from __future__ import annotations

import math
import re
import subprocess
import threading
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from itertools import batched
from pathlib import Path
from urllib.parse import urljoin, urlsplit

import requests

from .. import network_budget

# https://developers.soundcloud.com/blog/api-streaming-urls/
PLAYBACK_HOST = "playback.media-streaming.soundcloud.cloud"
_MANIFEST_BYTES = 2 * 1024 * 1024
_MAX_SEGMENTS = 9000
_CONNECTIONS = 4
_FRAGMENT_BYTES = 2 * 1024 * 1024


class MediaError(RuntimeError):
    """Stable reason only. Signed URLs must not reach logs."""


def supported_url(value: str, suffix: str = ".m3u8") -> bool:
    if len(value) > 16384 or re.search(r"[\x00-\x20\x7f\\#]", value):
        return False
    try:
        parts = urlsplit(value)
        return (
            parts.scheme == "https"
            and parts.netloc.lower() == PLAYBACK_HOST
            and parts.path.endswith(suffix)
            and not any(part in {".", ".."} for part in parts.path.split("/"))
        )
    except ValueError:
        return False


def _playlist(raw: bytes, url: str, expected: float) -> list[str]:
    """Accept only a single initialization segment followed by complete media segments."""
    try:
        lines = [line.strip() for line in raw.decode("utf-8-sig").splitlines() if line.strip()]
    except UnicodeError:
        raise MediaError("playlist_invalid") from None
    if not lines or lines[0] != "#EXTM3U" or lines[-1] != "#EXT-X-ENDLIST":
        raise MediaError("playlist_invalid")
    urls: list[str] = []
    pending = False
    total = 0.0
    for line in lines[1:-1]:
        if line.startswith(("#EXT-X-KEY:", "#EXT-X-SESSION-KEY:")):
            raise MediaError("drm_protected")
        if line.startswith(("#EXT-X-VERSION:", "#EXT-X-TARGETDURATION:", "#EXT-X-MEDIA-SEQUENCE:")):
            continue
        if line == "#EXT-X-PLAYLIST-TYPE:VOD":
            continue
        if line.startswith("#EXTINF:"):
            match = re.fullmatch(r"#EXTINF:(\d{1,5}(?:\.\d+)?),.*", line)
            if pending or not urls or not match or float(match[1]) <= 0:
                raise MediaError("playlist_invalid")
            total += float(match[1])
            pending = True
            continue
        init = re.fullmatch(r'#EXT-X-MAP:URI="([^"]+)"', line)
        if init and not urls:
            link, suffix = init[1], ".mp4"
        elif not line.startswith("#") and pending and len(urls) <= _MAX_SEGMENTS:
            link, suffix = line, ".m4s"
            pending = False
        else:
            raise MediaError("playlist_invalid")
        try:
            target = urljoin(url, link)
        except ValueError:
            raise MediaError("playlist_origin_invalid") from None
        if not supported_url(target, suffix):
            raise MediaError("playlist_origin_invalid")
        urls.append(target)
    if pending or len(urls) < 2:
        raise MediaError("playlist_invalid")
    if not math.isfinite(expected) or abs(total - expected) > max(3.0, expected * 0.02):
        raise MediaError("playlist_duration_mismatch")
    return urls


def _check_response(response: requests.Response, **kwargs: object) -> requests.Response:
    # Reject redirects before requests attempts to prepare Response.next.
    if response.status_code != 200:
        response.close()
        if response.status_code in {401, 403, 429}:
            raise MediaError("source_access_restricted")
        raise MediaError("download_failed")
    return response


def _blocks(session: requests.Session, url: str, budget: int) -> Iterator[bytes]:
    session.cookies.clear()
    with session.get(
        url,
        stream=True,
        timeout=(10, 20),
        allow_redirects=False,
        hooks={"response": _check_response},
    ) as response:
        length = response.headers.get("Content-Length")
        if length and (not re.fullmatch(r"[0-9]{1,10}", length) or int(length) > budget):
            raise MediaError("download_too_large")
        received = 0
        for block in response.iter_content(64 * 1024):
            # Covers the manifest and fragments, before the shared size lock.
            if block:
                network_budget.charge(len(block))
            received += len(block)
            if received > budget:
                raise MediaError("download_too_large")
            yield block
        if not received:
            raise MediaError("download_failed")


def download(
    url: str, directory: Path, expected: float, max_bytes: int, proxy_url: str | None
) -> None:
    if not supported_url(url):
        raise MediaError("playlist_origin_invalid")
    partial = directory / "stream.part"
    output = directory / "audio.m4a"
    remaining = max_bytes
    lock = threading.Lock()

    def fragment(session: requests.Session, link: str) -> bytes:
        nonlocal remaining
        data = bytearray()
        for block in _blocks(session, link, min(max_bytes, _FRAGMENT_BYTES)):
            with lock:
                if len(block) > remaining:
                    raise MediaError("download_too_large")
                remaining -= len(block)
            data.extend(block)
        return bytes(data)

    try:
        with ExitStack() as stack:
            sessions = [stack.enter_context(requests.Session()) for _ in range(_CONNECTIONS)]
            for session in sessions:
                session.trust_env = False
                if proxy_url:
                    session.proxies.update({"http": proxy_url, "https": proxy_url})
            raw = b"".join(_blocks(sessions[0], url, _MANIFEST_BYTES))
            fragments = _playlist(raw, url, expected)
            # One request per session. Ordered batches bound both memory and fan-out.
            with partial.open("xb") as target, ThreadPoolExecutor(_CONNECTIONS) as pool:
                for batch in batched(fragments, _CONNECTIONS):
                    for part in pool.map(fragment, sessions, batch):
                        target.write(part)
    except requests.RequestException:
        raise MediaError("download_failed") from None
    # Flatten the verified fMP4 sequence for players that expect a conventional M4A.
    # No network access and no re-encoding.
    try:
        subprocess.run(
            [
                "ffmpeg",
                "-nostdin",
                "-v",
                "error",
                "-xerror",
                "-protocol_whitelist",
                "file",
                "-f",
                "mov",
                "-i",
                str(partial),
                "-map",
                "0:a:0",
                "-c:a",
                "copy",
                "-movflags",
                "+faststart",
                "-n",
                str(output),
            ],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=30,
        )
    except (OSError, subprocess.SubprocessError):
        raise MediaError("downloaded_content_invalid") from None
