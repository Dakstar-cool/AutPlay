"""Fixed, credential-free CAS verification and no-replace recovery child."""

import os
import re
import sys
from contextlib import suppress
from pathlib import Path
from typing import BinaryIO
from uuid import UUID, uuid4

from autplay.domain.vault import VaultError, VaultLimits

from .vault_child import (
    ChildProtocolError,
    decode_document,
    encode_document,
    read_frame,
    write_frame,
)
from .vault_integrity import FilesystemVaultIntegrity


def _root(value: object) -> Path:
    if not isinstance(value, str) or not Path(value).is_absolute() or ".." in Path(value).parts:
        raise ChildProtocolError()
    return Path(value)


def _number(value: object, minimum: int, maximum: int) -> int:
    if type(value) is not int or not minimum <= value <= maximum:
        raise ChildProtocolError()
    return value


def _read(source: BinaryIO, expected: bytes) -> dict[str, object]:
    tag, payload = read_frame(source, maximum=8192)
    if tag != expected:
        raise ChildProtocolError()
    return decode_document(payload)


def execute_command(command: dict[str, object], source: BinaryIO, destination: BinaryIO) -> None:
    if (
        set(command)
        != {
            "version",
            "action",
            "claim_id",
            "root",
            "replica",
            "reserve",
            "max_bytes",
            "block",
            "chunk",
        }
        or type(command["version"]) is not int
        or command["version"] != 1
        or command["action"] != "INTEGRITY"
    ):
        raise ChildProtocolError()
    job = UUID(str(command["claim_id"]))
    if str(job) != command["claim_id"]:
        raise ChildProtocolError()
    limits = VaultLimits(
        max_object_bytes=_number(command["max_bytes"], 1, 2**31),
        io_block_bytes=_number(command["block"], 4096, 2**20),
        max_chunk_bytes=_number(command["chunk"], 1, 2**20),
    )
    identity: dict[str, object] = {"action": "INTEGRITY", "claim_id": str(job)}
    sequence = 0

    def authorize_publication() -> None:
        # A long copy does not authorize publication under an expired job lease.
        challenge = {**identity, "sequence": sequence}
        write_frame(destination, b"P", encode_document(challenge))
        grant = _read(source, b"N")
        if (
            type(grant.get("sequence")) is not int
            or grant != {**challenge, "publish": True}
            or grant.get("publish") is not True
        ):
            raise ChildProtocolError()

    storage = FilesystemVaultIntegrity(
        _root(command["root"]),
        replica_root=_root(command["replica"]) if command["replica"] is not None else None,
        reserve_bytes=_number(command["reserve"], 0, 2**40),
        limits=limits,
        before_publish=authorize_publication,
    )
    write_frame(destination, b"R", encode_document(identity))
    while True:
        request = _read(source, b"N")
        sequence += 1
        if type(request.get("sequence")) is not int or request["sequence"] != sequence:
            raise ChildProtocolError()
        if request == {"sequence": sequence, "operation": "FINISH"}:
            write_frame(
                destination,
                b"R",
                encode_document({**identity, "sequence": sequence, "outcome": "FINISHED"}),
            )
            return
        digest = request.get("sha256")
        if (
            set(request) != {"sequence", "operation", "sha256", "size"}
            or not isinstance(digest, str)
            or not re.fullmatch("[0-9a-f]{64}", digest)
        ):
            raise ChildProtocolError()
        amount = _number(request["size"], 1, limits.max_object_bytes)
        if request["operation"] == "VERIFY":
            outcome = storage.verify(bytes.fromhex(digest), amount)
        elif request["operation"] == "RESTORE" and command["replica"] is not None:
            outcome = storage.restore(bytes.fromhex(digest), amount, job)
        else:
            raise ChildProtocolError()
        write_frame(
            destination,
            b"R",
            encode_document({**identity, "sequence": sequence, "outcome": outcome}),
        )


def main() -> int:
    source, destination = sys.stdin.buffer, sys.stdout.buffer
    try:
        write_frame(destination, b"H", encode_document({"pid": os.getpid(), "nonce": uuid4().hex}))
        execute_command(_read(source, b"G"), source, destination)
        return 0
    except VaultError, ValueError, TypeError, KeyError, OverflowError, OSError:
        with suppress(ValueError, OSError):
            write_frame(destination, b"E", encode_document({"code": "maintenance_storage_failed"}))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
