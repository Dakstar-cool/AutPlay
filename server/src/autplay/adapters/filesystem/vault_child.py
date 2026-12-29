"""One isolated Vault command, entered only after the parent durably permits GO.

The private binary pipe carries no database connection or application credentials.
This child never starts another process. The parent owns authorization, process
identity, deadlines, exit verification and the upload database transaction.
"""

from __future__ import annotations

import json
import os
import struct
import sys
from contextlib import suppress

from . import TYPE_CHECKING

if TYPE_CHECKING:
    from typing import BinaryIO

MAX_COMMAND_BYTES = 8192
MAX_PAYLOAD_BYTES = 1024 * 1024
MAX_FRAME_BYTES = MAX_PAYLOAD_BYTES
_FRAME_HEADER = struct.Struct("!cI")


class ChildProtocolError(ValueError):
    """A bounded private protocol failure with no command or path in its message."""

    def __init__(self) -> None:
        super().__init__("vault_child_protocol_invalid")


def _read_exact(stream: BinaryIO, length: int) -> bytes:
    payload = bytearray()
    while len(payload) < length:
        part = stream.read(length - len(payload))
        if not part:
            raise ChildProtocolError()
        payload.extend(part)
    return bytes(payload)


def read_frame(stream: BinaryIO, *, maximum: int = MAX_FRAME_BYTES) -> tuple[bytes, bytes]:
    tag, size = _FRAME_HEADER.unpack(_read_exact(stream, _FRAME_HEADER.size))
    if size > maximum:
        raise ChildProtocolError()
    return tag, _read_exact(stream, size)


def write_frame(stream: BinaryIO, tag: bytes, payload: bytes) -> None:
    if len(tag) != 1 or len(payload) > MAX_FRAME_BYTES:
        raise ChildProtocolError()
    data = _FRAME_HEADER.pack(tag, len(payload)) + payload
    sent = 0
    while sent < len(data):
        count = stream.write(data[sent:])
        if count is None or count < 1:
            raise ChildProtocolError()
        sent += count
    stream.flush()


def encode_document(document: dict[str, object], *, maximum: int = MAX_COMMAND_BYTES) -> bytes:
    result = json.dumps(document, ensure_ascii=True, separators=(",", ":"), allow_nan=False).encode(
        "ascii"
    )
    if not 1 <= maximum <= MAX_FRAME_BYTES or len(result) > maximum:
        raise ChildProtocolError()
    return result


def _unique(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ChildProtocolError()
        result[key] = value
    return result


def decode_document(payload: bytes, *, maximum: int = MAX_COMMAND_BYTES) -> dict[str, object]:
    if not 1 <= maximum <= MAX_FRAME_BYTES or len(payload) > maximum:
        raise ChildProtocolError()
    try:
        value: object = json.loads(payload, object_pairs_hook=_unique)
    except (ValueError, UnicodeError, RecursionError) as error:
        raise ChildProtocolError() from error
    if not isinstance(value, dict):
        raise ChildProtocolError()
    return value


def _integer(document: dict[str, object], key: str, *, maximum: int) -> int:
    value = document[key]
    if type(value) is not int or not 0 <= value <= maximum:
        raise ChildProtocolError()
    return value


def _string(document: dict[str, object], key: str) -> str:
    value = document[key]
    if not isinstance(value, str):
        raise ChildProtocolError()
    return value


def execute_command(
    command: dict[str, object] | None, source: BinaryIO, destination: BinaryIO
) -> None:
    """Initialize storage only after a complete, bounded GO command was received."""
    # Load trusted definitions after HELLO, while the parent registers this child.
    # The Vault path and command remain unavailable until the parent sends GO.
    from datetime import datetime
    from pathlib import Path

    from autplay.domain.vault_rules import (
        BRIDGE_BATCH_CHUNKS,
        check_limits,
        check_range,
        check_storage_key,
    )

    from .vault_files import VaultFiles

    if command is None:
        tag, payload = read_frame(source, maximum=MAX_COMMAND_BYTES)
        if tag != b"G":
            raise ChildProtocolError()
        command = decode_document(payload)

    common = {
        "version",
        "kind",
        "root",
        "key",
        "max_object_bytes",
        "max_chunk_bytes",
        "max_chunks",
        "io_block_bytes",
    }
    kind = _string(command, "kind")
    extra = (
        {"committed_size", "expected_size", "minimum_free_bytes", "offset", "payload_sha256"}
        if kind in {"UPLOAD", "BRIDGE_UPLOAD"}
        else {"start", "end", "expected_size", "verified_at"}
    )
    if kind == "BRIDGE_UPLOAD":
        extra.add("batch_bytes")
    if (
        set(command) != common | extra
        or type(command["version"]) is not int
        or command["version"] != 1
    ):
        raise ChildProtocolError()
    root = Path(_string(command, "root"))
    if not root.is_absolute():
        raise ChildProtocolError()
    raw_key = _string(command, "key")
    max_object = _integer(command, "max_object_bytes", maximum=4 * 1024**3)
    block_bytes = _integer(command, "io_block_bytes", maximum=MAX_PAYLOAD_BYTES)
    max_chunk = _integer(command, "max_chunk_bytes", maximum=MAX_PAYLOAD_BYTES)
    max_chunks = _integer(command, "max_chunks", maximum=2**53 - 1)
    if kind in {"UPLOAD", "BRIDGE_UPLOAD"}:
        import hashlib

        from autplay.domain.vault import (
            ChunkIntegrityError,
            OpaqueStorageKey,
            Sha256Digest,
            VaultCapacityError,
            VaultLimits,
        )

        from .vault import FilesystemVaultStorage

        key = OpaqueStorageKey(raw_key)
        check_limits(max_object, max_chunk, max_chunks, block_bytes)
        offset = _integer(command, "offset", maximum=max_object)
        committed_size = _integer(command, "committed_size", maximum=max_object)
        expected_size = _integer(command, "expected_size", maximum=max_object)
        minimum_free = _integer(command, "minimum_free_bytes", maximum=1024**4)
        if offset != committed_size or not 0 <= committed_size < expected_size:
            raise ChildProtocolError()
        declared = Sha256Digest(bytes.fromhex(_string(command, "payload_sha256")))
        if kind == "BRIDGE_UPLOAD":
            size = _integer(command, "batch_bytes", maximum=max_chunk * BRIDGE_BATCH_CHUNKS)
            if (
                size <= max_chunk
                or offset % max_chunk
                or offset + size > expected_size
                or (size % max_chunk and offset + size != expected_size)
            ):
                raise ChildProtocolError()
            parts = []
            for start in range(0, size, max_chunk):
                length = min(size - start, max_chunk)
                tag, part = read_frame(source, maximum=length)
                if tag != b"D" or len(part) != length:
                    raise ChildProtocolError()
                parts.append(part)
            payload = b"".join(parts)
            del parts
        else:
            tag, payload = read_frame(source, maximum=max_chunk)
            if tag != b"D" or not payload or offset + len(payload) > expected_size:
                raise ChildProtocolError()
        # Local to this one child and one verified write. Protocol frames and
        # the parent's individual database receipts retain the original limit.
        limits = VaultLimits(
            max_object_bytes=max_object,
            max_chunk_bytes=max(max_chunk, len(payload)),
            max_chunks=max_chunks,
            io_block_bytes=block_bytes,
        )
        if hashlib.sha256(payload).digest() != declared.value:
            raise ChunkIntegrityError()
        storage = FilesystemVaultStorage(root, limits=limits)
        if storage.available_bytes() - (expected_size - committed_size) < minimum_free:
            raise VaultCapacityError()
        # These operations are inseparable under the parent's upload row lock.
        storage.prepare_upload_staging(key, committed_size)
        result = storage.write_chunk(key, offset=offset, payload=payload, payload_sha256=declared)
        write_frame(destination, b"R", encode_document({"next_offset": result.next_offset}))
    elif kind == "STREAM":
        # Reuse the public value objects' checks without loading upload and media models.
        check_storage_key(raw_key)
        check_limits(max_object, max_chunk, max_chunks, block_bytes)
        start = _integer(command, "start", maximum=max_object)
        end = _integer(command, "end", maximum=max_object)
        check_range(start, end)
        expected = _integer(command, "expected_size", maximum=max_object)
        verified_at = datetime.fromisoformat(_string(command, "verified_at"))
        if verified_at.tzinfo is None:
            raise ChildProtocolError()
        # Streaming must not provision directories or sync their ancestors.
        reader = VaultFiles(root)._open_verified_range(
            raw_key,
            start,
            end,
            block_bytes=block_bytes,
            expected_size=expected,
            verified_at=verified_at,
        )
        try:
            write_frame(destination, b"O", b"")
            iterator = iter(reader)
            while True:
                tag, payload = read_frame(source, maximum=0)
                if tag != b"N" or payload:
                    raise ChildProtocolError()
                block = next(iterator, None)
                if block is None:
                    write_frame(destination, b"R", b"")
                    break
                write_frame(destination, b"D", block)
        finally:
            reader.close()
    else:
        raise ChildProtocolError()


def _hello(destination: BinaryIO) -> None:
    hello = {"pid": os.getpid(), "nonce": os.urandom(16).hex()}
    write_frame(destination, b"H", encode_document(hello))


def main(*, defer_rules: bool = False) -> int:
    """Only the isolated comparison harness changes the import order."""
    source, destination = sys.stdin.buffer, sys.stdout.buffer
    try:
        if defer_rules:
            _hello(destination)
        from autplay.domain.vault_rules import VaultError

        if not defer_rules:
            _hello(destination)
        try:
            execute_command(None, source, destination)
            return 0
        except VaultError as error:
            code = error.code
    except ValueError, TypeError, KeyError, OverflowError, OSError:
        code = "vault_storage_unavailable"
    with suppress(ValueError, OSError):
        write_frame(destination, b"E", encode_document({"code": code}))
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
