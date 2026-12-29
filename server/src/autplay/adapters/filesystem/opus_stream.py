"""Transient playback only. No path, network input or temporary audio file."""

from __future__ import annotations

import asyncio
import os
import shutil
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager, suppress
from subprocess import DEVNULL, PIPE

from anyio import CancelScope
from anyio.to_thread import run_sync

from autplay.application.vault_streaming import AuthorizedStream
from autplay.domain.vault import ByteRange
from autplay.ports.vault import VaultStorage


class OpusUnavailableError(Exception):
    """The source or local decoder cannot supply an Opus stream."""


async def _blocks(
    output: asyncio.StreamReader, process: asyncio.subprocess.Process
) -> AsyncIterator[bytes]:
    while data := await asyncio.wait_for(output.read(16 * 1024), timeout=15):
        yield data
    if await asyncio.wait_for(process.wait(), timeout=5) != 0:
        # Fail the HTTP transfer instead of signalling a successful early EOF.
        raise OpusUnavailableError()


@asynccontextmanager
async def open_opus(
    storage: VaultStorage, source: AuthorizedStream, start_ms: int
) -> AsyncIterator[AsyncIterator[bytes]]:
    """Pass the original verified descriptor directly to a bounded, seekable encoder."""
    executable = shutil.which("ffmpeg")
    if not executable:
        raise OpusUnavailableError()
    reader = await run_sync(
        lambda: storage.open_range(
            source.storage_key,
            ByteRange(0, source.byte_size - 1),
            expected_size=source.byte_size,
            verified_at=source.verified_at,
        )
    )
    try:
        fileno = getattr(reader, "fileno", None)
        if fileno is None:
            raise OpusUnavailableError()
        # Disable playlists, external references and network protocols. fd: uses stdin
        # and supports input seeking on regular files, unlike pipe:0.
        args = (
            "-nostdin",
            "-loglevel",
            "error",
            "-protocol_whitelist",
            "fd,pipe",
            "-format_whitelist",
            "mp3,flac,ogg,wav,mov,matroska,webm,aac",
            "-threads",
            "1",
            "-ss",
            f"{start_ms // 1000}.{start_ms % 1000:03d}",
            "-i",
            "fd:",
            "-map",
            "0:a:0",
            "-vn",
            "-sn",
            "-dn",
            "-map_metadata",
            "-1",
            "-c:a",
            "libopus",
            "-ar",
            "48000",
            "-ac",
            "2",
            "-b:a",
            "128k",
            "-threads",
            "1",
            "-vbr",
            "off",
            "-fflags",
            "+bitexact",
            "-f",
            "ogg",
            "-page_duration",
            "200000",
            "-flush_packets",
            "1",
            "pipe:1",
        )
        with CancelScope(shield=True):
            process = await asyncio.create_subprocess_exec(
                executable,
                *args,
                stdin=fileno(),
                stdout=PIPE,
                stderr=DEVNULL,
                env={key: os.environ[key] for key in ("SYSTEMROOT", "WINDIR") if key in os.environ},
            )
    finally:
        reader.close()
    try:
        output = process.stdout
        if output is None:
            raise OpusUnavailableError()
        # A pipe read may split the Ogg capture pattern. Keep a single startup
        # deadline and preserve all bytes read before committing HTTP headers.
        first = b""
        async with asyncio.timeout(15):
            while len(first) < 4:
                fragment = await output.read(16 * 1024)
                if not fragment:
                    raise OpusUnavailableError()
                first += fragment
        if not first.startswith(b"OggS"):
            raise OpusUnavailableError()

        async def body() -> AsyncIterator[bytes]:
            yield first
            async for chunk in _blocks(output, process):
                yield chunk

        yield body()
    finally:
        with CancelScope(shield=True):
            if process.returncode is None:
                with suppress(ProcessLookupError):
                    process.kill()
                # A full stdout pipe can prevent wait() alone from completing.
                await process.communicate()
