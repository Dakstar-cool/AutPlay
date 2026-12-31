"""Cooperative Linux restart barrier for the CPU worker and the host agent."""

import os
import stat
import sys
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from threading import Event
from typing import Literal

GATE_FILE = Path("/run/autplay-control/worker.lock")
_OWNER = (0, 0)


class GateError(RuntimeError):
    def __init__(self, code: Literal["busy", "unavailable"]) -> None:
        self.code = code
        super().__init__(code)


def _entry(path: Path) -> os.stat_result:
    directory = path.parent.lstat()
    entry = path.lstat()
    if (
        not stat.S_ISDIR(directory.st_mode)
        or (directory.st_uid, directory.st_gid) != _OWNER
        or stat.S_IMODE(directory.st_mode) != 0o755
        or not stat.S_ISREG(entry.st_mode)
        or (entry.st_uid, entry.st_gid) != _OWNER
        or stat.S_IMODE(entry.st_mode) != 0o644
        or entry.st_nlink != 1
        or path.resolve(strict=True) != path
    ):
        raise GateError("unavailable")
    return entry


def _acquire(path: Path, *, exclusive: bool) -> int:
    if sys.platform != "linux" or path != GATE_FILE:
        raise GateError("unavailable")
    import fcntl

    try:
        # Provisioned by the host. Never create, truncate, follow or repair it.
        before = _entry(path)
        fd = os.open(path, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW | os.O_CLOEXEC)
        try:
            if not os.path.samestat(before, os.fstat(fd)):
                raise GateError("unavailable")
            mode = fcntl.LOCK_EX if exclusive else fcntl.LOCK_SH
            try:
                fcntl.flock(fd, mode | fcntl.LOCK_NB)
            except BlockingIOError:
                raise GateError("busy") from None
            if not os.path.samestat(os.fstat(fd), _entry(path)):
                raise GateError("unavailable")
            return fd
        except BaseException:
            os.close(fd)
            raise
    except OSError:
        raise GateError("unavailable") from None


@contextmanager
def restart_gate(path: Path) -> Iterator[tuple[int, int]]:
    """Keep new cycles out and identify the locked inode for worker mount checks."""
    fd = _acquire(path, exclusive=True)
    try:
        try:
            locked = os.fstat(fd)
        except OSError:
            raise GateError("unavailable") from None
        yield locked.st_dev, locked.st_ino
    finally:
        os.close(fd)


@contextmanager
def worker_gate(path: Path | None, stop: Event) -> Iterator[bool]:
    """Wait cooperatively for one shared cycle, without holding a lock during idle sleep."""
    if path is None:
        yield not stop.is_set()
        return
    while not stop.is_set():
        try:
            fd = _acquire(path, exclusive=False)
        except GateError as error:
            if error.code != "busy":
                raise
            stop.wait(0.25)
            continue
        try:
            yield not stop.is_set()
        finally:
            os.close(fd)
        return
    yield False
