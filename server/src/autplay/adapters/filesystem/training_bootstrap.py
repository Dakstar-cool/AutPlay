"""Identify the retained child before loading the optional trainer after GO."""

import os
import sys
from contextlib import suppress
from importlib import import_module
from uuid import uuid4

from .inventory_protocol import MAX_INVENTORY_REPLY_BYTES
from .vault_child import (
    ChildProtocolError,
    decode_document,
    encode_document,
    read_frame,
    write_frame,
)


def main() -> int:
    source, destination = sys.stdin.buffer, sys.stdout.buffer
    try:
        write_frame(destination, b"H", encode_document({"pid": os.getpid(), "nonce": uuid4().hex}))
        tag, payload = read_frame(source, maximum=MAX_INVENTORY_REPLY_BYTES)
        if tag != b"G":
            raise ChildProtocolError()
        document = decode_document(payload, maximum=MAX_INVENTORY_REPLY_BYTES)
        # The parent has registered the process, bound its checkpoint, and enabled renewal.
        protocol = import_module("autplay_sona_training.execution_protocol")
        command = protocol.SonaControlledTrainingCommand.parse(document)
        worker = import_module("autplay_sona_training.controlled_child")
        result = worker.execute(command, source, destination)
        write_frame(
            destination,
            b"R",
            encode_document(result.document(), maximum=MAX_INVENTORY_REPLY_BYTES),
        )
        return 0
    except BaseException:
        with suppress(ValueError, OSError):
            write_frame(
                destination,
                b"E",
                encode_document({"version": 1, "code": "controlled_training_failed"}),
            )
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
