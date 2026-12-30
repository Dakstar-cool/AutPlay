"""Read-only identity check for the operator's local PostgreSQL 18 data volume."""

import os
import re
import stat
import sys
from contextlib import ExitStack
from pathlib import Path
from typing import Any, cast

# PostgreSQL REL_18_STABLE, src/include/catalog/pg_control.h: the first two
# fields of ControlFileData are native uint64 and uint32. No CRC or recovery.
_CONTROL_SIZE = 8192
_CONTROL_VERSION = 1800
_linux = cast(Any, os)  # POSIX-only flags are absent from Windows stubs.


def _unchanged(before: os.stat_result, current: os.stat_result) -> bool:
    return os.path.samestat(before, current) and (
        stat.S_ISDIR(before.st_mode)
        or (
            current.st_nlink == 1
            and current.st_size == before.st_size
            and current.st_ctime_ns == before.st_ctime_ns
        )
    )


def verify_cluster(mount: Path, system_id: str) -> bool:
    """Confirm both markers without following links or initializing a missing cluster."""
    if (
        sys.platform != "linux"
        or mount.anchor != "/"
        or not mount.name
        or ".." in mount.parts
        or not isinstance(system_id, str)
        or not re.fullmatch(r"[1-9][0-9]{0,19}", system_id)
        or int(system_id) >= 1 << 64
    ):
        return False
    header = int(system_id).to_bytes(8, sys.byteorder) + _CONTROL_VERSION.to_bytes(4, sys.byteorder)
    flags = _linux.O_CLOEXEC | _linux.O_NOFOLLOW
    entries: list[tuple[int, str, os.stat_result]] = []
    try:
        with ExitStack() as opened:

            def directory(parent: int | None, name: str) -> int:
                fd = os.open(name, flags | _linux.O_PATH | _linux.O_DIRECTORY, dir_fd=parent)
                opened.callback(os.close, fd)
                if parent is not None:
                    entries.append((parent, name, os.fstat(fd)))
                return fd

            volume = directory(None, "/")
            for component in mount.parts[1:]:
                volume = directory(volume, component)
            device = os.fstat(volume).st_dev
            first = len(entries)
            data = directory(directory(volume, "18"), "docker")
            shared = directory(data, "global")
            if any(info.st_dev != device for _, _, info in entries[first:]):
                return False

            def matches(parent: int, name: str, size: int, prefix: bytes) -> bool:
                info = os.stat(name, dir_fd=parent, follow_symlinks=False)
                if (
                    not stat.S_ISREG(info.st_mode)
                    or info.st_dev != device
                    or info.st_nlink != 1
                    or info.st_size != size
                ):
                    return False
                fd = os.open(
                    name,
                    flags | os.O_RDONLY | _linux.O_NOATIME | _linux.O_NONBLOCK | _linux.O_NOCTTY,
                    dir_fd=parent,
                )
                opened.callback(os.close, fd)
                entries.append((parent, name, info))
                return _unchanged(info, os.fstat(fd)) and os.read(fd, len(prefix)) == prefix

            if not matches(data, "PG_VERSION", 3, b"18\n"):
                return False
            if not matches(shared, "pg_control", _CONTROL_SIZE, header):
                return False
            # Detect a renamed tree or replaced marker while both files are still pinned.
            return all(
                _unchanged(info, os.stat(name, dir_fd=parent, follow_symlinks=False))
                for parent, name, info in reversed(entries)
            )
    except OSError, ValueError:
        return False
