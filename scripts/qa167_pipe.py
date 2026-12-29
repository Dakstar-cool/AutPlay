"""Private, sequential JSON lines over one attached QA167 API process on Linux."""

import json
import os
import select
import subprocess
import time
from contextlib import suppress
from typing import Any

MAX_REQUEST = 4 * 1024 * 1024
MAX_REPLY = 256 * 1024


def _reject_constant(value: str) -> None:
    raise ValueError("Non-finite number")


def _exchange(reader: int, writer: int, frame: bytes, deadline: float) -> dict[str, Any]:
    # A skip list can exceed the kernel pipe capacity. Partial writes and reads
    # share one deadline, even when the other end makes intermittent progress.
    pending = memoryview(frame)
    data = bytearray()
    while True:
        left = deadline - time.monotonic()
        if left <= 0:
            raise TimeoutError
        readable, writable, _ = select.select([reader], [writer] if pending else [], [], left)
        if not readable and not writable:
            raise TimeoutError
        try:
            if readable:
                block = os.read(reader, 8192)
                if not block:
                    raise BrokenPipeError
                if pending or len(data) + len(block) > MAX_REPLY:
                    raise ValueError("Early or oversized reply")
                data.extend(block)
                if b"\n" in block:
                    if block.index(b"\n") != len(block) - 1:
                        raise ValueError("Unexpected framing")
                    reply = json.loads(data.decode("utf-8"), parse_constant=_reject_constant)
                    if not isinstance(reply, dict):
                        raise ValueError("Expected object")
                    return reply
            else:
                written = os.write(writer, pending)
                if not written:
                    raise BrokenPipeError
                pending = pending[written:]
        except BlockingIOError:
            continue


class ControlPipe:
    """One lazy bridge per watcher. Never replay a possibly committed publication."""

    def __init__(self, api: str, source: str) -> None:
        self._command = ["docker", "exec", "-i", api, "python", "-B", "-u", "-c", source, "--serve"]
        self._process: subprocess.Popen[bytes] | None = None
        self.starts = 0

    @property
    def ready(self) -> bool:
        return self._process is not None and self._process.poll() is None

    def request(self, payload: dict[str, Any]) -> dict[str, Any]:
        try:
            deadline = time.monotonic() + (40 if payload.get("action") == "wait" else 35)
            body = json.dumps(payload, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
            frame = body.encode("utf-8") + b"\n"
            if len(frame) > MAX_REQUEST:
                raise ValueError("Oversized request")
            if not self.ready:
                self.close()
                self._process = subprocess.Popen(
                    self._command,
                    stdin=subprocess.PIPE,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL,
                    bufsize=0,
                )
                self.starts += 1
                if self._process.stdin is None or self._process.stdout is None:
                    raise BrokenPipeError
                os.set_blocking(self._process.stdin.fileno(), False)
                os.set_blocking(self._process.stdout.fileno(), False)
            process = self._process
            assert process is not None and process.stdin is not None and process.stdout is not None
            return _exchange(process.stdout.fileno(), process.stdin.fileno(), frame, deadline)
        except BaseException as error:
            # The watcher's SIGTERM handler raises SystemExit. Clean up then propagate it.
            self.close()
            if isinstance(error, TimeoutError):
                raise TimeoutError("QA167 control timeout") from None
            if isinstance(error, (OSError, subprocess.SubprocessError)):
                raise OSError("QA167 control unavailable") from None
            if isinstance(error, (TypeError, ValueError, RecursionError)):
                raise ValueError("Invalid QA167 control message") from None
            raise

    def close(self) -> None:
        process, self._process = self._process, None
        if process is None:
            return
        for stream in (process.stdin, process.stdout):
            if stream is not None:
                with suppress(OSError):
                    stream.close()
        # EOF normally releases the API session. Only kill our local exec client
        # if it is still attached (e.g. the API is waiting for a notification).
        try:
            process.wait(timeout=1)
        except subprocess.TimeoutExpired:
            with suppress(OSError):
                process.kill()
            with suppress(OSError, subprocess.TimeoutExpired):
                process.wait(timeout=2)
