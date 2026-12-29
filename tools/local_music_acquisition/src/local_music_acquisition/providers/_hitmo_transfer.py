"""Transfer a matching Hitmo attachment to a private staging file."""

from __future__ import annotations

import hashlib
import re
import time
from pathlib import Path

import requests

from ..recording import check_id3_prefix
from ._hitmo_search import Download, allowed_download
from ._transfer_deadline import TransferDeadline


class TransferError(RuntimeError):
    """Only stable codes may reach provider diagnostics."""


def remove_incomplete_lyrics_header(path: Path, size: int, header: bytes) -> bool:
    """Only remove a partial Lyrics3 header *outside* a counted MPEG stream.

    The ID3v2 size locates frame zero. The Info/Xing byte count must point
    exactly to the orphan header immediately preceding a full ID3v1 tag.
    Leave unknown trailers and uncounted streams to the normal strict decoder.
    """
    marker = b"LYRICSBEGININD0"
    end = size - 128 - len(marker)
    if end <= 0 or len(header) != 10 or header[:3] != b"ID3":
        return False
    if header[3] not in (3, 4) or header[5] & 0x10 or any(v & 0x80 for v in header[6:]):
        return False
    start = 10
    for i, value in enumerate(header[6:]):
        start += value << (7 * (3 - i))
    if start + 52 >= end:
        return False
    with path.open("r+b") as handle:
        handle.seek(end)
        tail = handle.read(128 + len(marker))
        if len(tail) != 128 + len(marker) or not tail.startswith(marker + b"TAG"):
            return False
        handle.seek(start)
        # MPEG-1 Layer III, no CRC. Other header layouts are intentionally untouched.
        first = handle.read(52)
        if len(first) != 52 or first[:2] != b"\xff\xfb":
            return False
        offset = 21 if first[3] >> 6 == 3 else 36
        info = first[offset : offset + 16]
        if (
            info[:4] not in (b"Info", b"Xing")
            or int.from_bytes(info[4:8], "big") & 3 != 3
            or int.from_bytes(info[8:12], "big") == 0
            or start + int.from_bytes(info[12:16], "big") != end
        ):
            return False
        handle.seek(end)
        handle.write(tail[-128:])
        handle.truncate()
    return True


def _reject_redirect(response: requests.Response, **kwargs: object) -> requests.Response:
    # requests can read the entire redirect body when preparing Response.next.
    if 300 <= response.status_code < 400:
        response.close()
        raise TransferError("download_redirect_rejected")
    return response


def fetch(
    session: requests.Session,
    origin: str,
    target: Download,
    output: Path,
    max_bytes: int,
    timeout: float,
    credits: tuple[str, str] | None = None,
) -> str:
    if not allowed_download(origin, target.url):
        raise TransferError("download_url_invalid")
    if target.size is not None and not 0 < target.size <= max_bytes:
        raise TransferError("download_size_invalid")
    transfer = TransferDeadline(time.monotonic() + timeout)
    session.cookies.clear()
    try:
        with session.get(
            target.url,
            stream=True,
            allow_redirects=False,
            timeout=timeout,
            headers={"Accept": "audio/mpeg", "Accept-Encoding": "identity"},
            hooks={"response": _reject_redirect},
        ) as response:
            if response.status_code in {401, 403, 429}:
                raise TransferError("download_access_restricted")
            if response.status_code != 200:
                raise TransferError("download_failed")
            headers = response.headers
            media = headers.get("Content-Type", "").partition(";")[0].strip().lower()
            disposition = headers.get("Content-Disposition", "").partition(";")[0].strip().lower()
            if (
                media != "audio/mpeg"
                or disposition != "attachment"
                or headers.get("Content-Encoding", "identity").lower() != "identity"
                or "Content-Range" in headers
                or "Transfer-Encoding" in headers
            ):
                raise TransferError("downloaded_content_invalid")
            length = headers.get("Content-Length", "")
            if not re.fullmatch(r"[1-9][0-9]{0,9}", length):
                raise TransferError("download_size_invalid")
            expected = int(length)
            if expected > max_bytes or (target.size is not None and expected != target.size):
                raise TransferError("download_size_invalid")
            received = 0
            digest = hashlib.sha256()
            # Inspect the first 64 KiB before spending bandwidth on the rest.
            # Batch writes separately to reduce round trips to mounted storage.
            with output.open("xb", buffering=4 * 1024 * 1024) as handle:
                for block in response.iter_content(64 * 1024):
                    transfer.charge(len(block))
                    if time.monotonic() > transfer.deadline:
                        raise TransferError("download_timeout")
                    if received + len(block) > expected:
                        raise TransferError("download_size_invalid")
                    if not received and credits is not None:
                        check_id3_prefix(block, *credits)
                    received += len(block)
                    handle.write(block)
                    digest.update(block)
            if received != expected:
                raise TransferError("download_size_invalid")
            return digest.hexdigest()
    except requests.Timeout:
        raise TransferError("download_timeout") from None
    except requests.RequestException:
        raise TransferError("download_failed") from None
    finally:
        session.cookies.clear()
