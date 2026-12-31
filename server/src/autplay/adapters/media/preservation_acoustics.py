"""Offline evidence from a bounded decode of an already authorized file descriptor."""

import hashlib
import os
import shutil
import subprocess
import time
import wave
from pathlib import Path
from typing import BinaryIO

import numpy as np

_SECONDS = 120
_RATE = 8000
_LIMIT = _SECONDS * _RATE * 2


def _archive_fingerprint(command: list[str], stream: BinaryIO) -> bytes:
    env = {key: os.environ[key] for key in ("PATH", "SystemRoot") if key in os.environ}
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    fpcalc = shutil.which("fpcalc")
    if not fpcalc:
        # Standalone installs can provide Chromaprint directly in FFmpeg.
        result = subprocess.run(
            [*command, "-f", "chromaprint", "-algorithm", "1", "-fp_format", "base64", "pipe:1"],
            stdin=stream,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            env=env,
            creationflags=flags,
            timeout=120,
            check=False,
        )
        return result.stdout.strip() if not result.returncode else b""

    # Sona's static FFmpeg has no Chromaprint muxer. Only decoded PCM goes to
    # fpcalc, never the source path. A zero length reads past its 120s default.
    deadline = time.monotonic() + 120
    with subprocess.Popen(
        [*command, "-f", "s16le", "pipe:1"],
        stdin=stream,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        env=env,
        creationflags=flags,
    ) as decoder:
        try:
            assert decoder.stdout is not None
            with decoder.stdout:
                result = subprocess.run(
                    [
                        fpcalc,
                        "-format",
                        "s16le",
                        "-rate",
                        "11025",
                        "-channels",
                        "1",
                        "-length",
                        "0",
                        "-plain",
                        "-",
                    ],
                    stdin=decoder.stdout,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL,
                    env=env,
                    creationflags=flags,
                    timeout=max(0, deadline - time.monotonic()),
                    check=False,
                )
            if result.returncode or decoder.wait(timeout=max(0, deadline - time.monotonic())):
                return b""
            return result.stdout.strip()
        finally:
            if decoder.poll() is None:
                decoder.kill()


def full_chromaprint(path: Path, digest: str) -> bytes | None:
    """Decode a verified regular file from start to EOF, never a URL or playlist."""
    executable = shutil.which("ffmpeg")
    if not executable or path.is_symlink() or not path.is_file():
        return None
    try:
        with path.open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
                return None
            # A seekable descriptor lets FFmpeg handle MP4/M4A with a trailing
            # index while keeping filesystem paths and network protocols out.
            stream.seek(0)
            payload = _archive_fingerprint(
                [
                    executable,
                    "-nostdin",
                    "-v",
                    "error",
                    "-xerror",
                    "-threads",
                    "1",
                    "-protocol_whitelist",
                    "fd",
                    "-format_whitelist",
                    "mp3,mov,flac,ogg,wav,aac,matroska,webm",
                    "-i",
                    "fd:",
                    "-map",
                    "0:a:0",
                    "-ac",
                    "1",
                    "-ar",
                    "11025",
                ],
                stream,
            )
            if not 20 <= len(payload) <= 262144:
                return None
            stream.seek(0)
            if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
                return None
            return payload
    except OSError, subprocess.SubprocessError:
        return None


def _decode(stream: BinaryIO, *, chromaprint: bool) -> bytes:
    executable = shutil.which("ffmpeg")
    if not executable:
        return b""
    # Flush any read-ahead before sharing the OS descriptor with FFmpeg. A
    # buffered seek to zero alone may move only Python's cursor.
    stream.seek(0, os.SEEK_END)
    stream.seek(0)
    output = (
        ("-f", "chromaprint", "-algorithm", "1", "-fp_format", "raw")
        if chromaprint
        else ("-f", "s16le")
    )
    # No URLs, filenames, playlists, network protocols or shell expansion. Limit
    # decoding even if container duration or sample-rate metadata is misleading.
    result = subprocess.run(
        [
            executable,
            "-nostdin",
            "-v",
            "error",
            "-xerror",
            "-threads",
            "1",
            "-protocol_whitelist",
            "pipe",
            "-format_whitelist",
            "mp3,mov,flac,ogg,wav,aac",
            "-i",
            "pipe:0",
            "-map",
            "0:a:0",
            "-ac",
            "1",
            "-ar",
            "11025" if chromaprint else str(_RATE),
            "-t",
            str(_SECONDS),
            "-fs",
            str(_LIMIT),
            *output,
            "pipe:1",
        ],
        stdin=stream,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        env={key: os.environ[key] for key in ("PATH", "SystemRoot") if key in os.environ},
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        timeout=20,
        check=False,
    )
    return result.stdout if not result.returncode and len(result.stdout) <= _LIMIT else b""


def _spectrum(pcm: bytes) -> str | None:
    # Compare relative energy in 64 frequency bands per 64 ms window. Ignore
    # constant DC offsets, silence, and the final incomplete frame.
    count = len(pcm) // 1024
    if count < 2:
        return None
    frames = np.frombuffer(pcm, dtype="<i2", count=count * 512).reshape(count, 512)
    centered = frames - frames.mean(axis=1, keepdims=True)
    spectrum = np.fft.rfft(centered * np.hanning(512), axis=1)
    bands = (np.abs(spectrum[:, 1:]) ** 2).reshape(count, 64, 4).sum(axis=2)
    peak = float(bands.max())
    if peak == 0:
        return None
    levels = np.rint(16 * np.log10(1 + 10000 * bands / peak)).astype(np.uint8)
    return hashlib.sha256(levels.tobytes()).hexdigest()


def acoustic_evidence(stream: BinaryIO, duration_ms: int) -> tuple[str, str] | None:
    """Return algorithm and digest, or no evidence on a decoder failure."""
    try:
        if duration_ms >= 5000:
            raw = _decode(stream, chromaprint=True)
            if raw and not len(raw) % 4 and len(set(np.frombuffer(raw, dtype="<u4"))) > 2:
                return "chromaprint-1-120s", hashlib.sha256(raw).hexdigest()
        # Native mono PCM also works on hosts without FFmpeg.
        stream.seek(0)
        pcm = b""
        try:
            with wave.open(stream, "rb") as wav:
                if (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) == (_RATE, 1, 2):
                    pcm = wav.readframes(_RATE * _SECONDS)
        except wave.Error, EOFError:
            pass
        digest = _spectrum(pcm or _decode(stream, chromaprint=False))
        return ("spectrum-v1", digest) if digest else None
    except OSError, ValueError, subprocess.SubprocessError, ArithmeticError:
        return None
