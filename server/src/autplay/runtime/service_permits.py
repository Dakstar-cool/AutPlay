"""Local, operator-controlled upper bound on automatic service recovery."""

import json
import os
import re
import stat
import sys
from collections.abc import Iterator
from contextlib import contextmanager
from typing import Any, cast

_SERVICES = frozenset({"api", "admin", "stream", "worker"})
_ID = re.compile("[0-9a-f]{64}")
_LIMIT = 4096
_ROOT_UID = 0
_ETC = "/etc"
_DIRECTORY = "autplay-control"
_FILE = "recovery.json"
_DISABLED = "recovery.disabled"


def _control_gid() -> int:
    if sys.platform != "linux":
        raise OSError
    import grp

    return grp.getgrnam(_DIRECTORY).gr_gid


def _object(pairs: list[tuple[str, object]]) -> dict[str, str]:
    # json.loads normally keeps only the last occurrence of a repeated key.
    result: dict[str, str] = {}
    for service, identifier in pairs:
        if (
            service not in _SERVICES
            or service in result
            or not isinstance(identifier, str)
            or not _ID.fullmatch(identifier)
            or identifier in result.values()
        ):
            raise ValueError
        result[service] = identifier
    return result


def _parse(payload: bytes, containers: dict[str, str]) -> frozenset[str]:
    entries = json.loads(payload.decode("utf-8"), object_pairs_hook=_object)
    if (
        not isinstance(entries, dict)
        or not entries
        or not containers.keys() <= _SERVICES | {"postgres"}
        or any(
            not isinstance(value, str) or not _ID.fullmatch(value) for value in containers.values()
        )
        or len(set(containers.values())) != len(containers)
        or any(containers.get(name) != value for name, value in entries.items())
    ):
        return frozenset()
    return frozenset(entries)


@contextmanager
def _open(name: str, *, directory: bool, parent: int | None = None) -> Iterator[int]:
    linux = cast(Any, os)  # Win32 stubs omit POSIX-only flags.
    flags = os.O_RDONLY | linux.O_NOFOLLOW | (linux.O_DIRECTORY if directory else linux.O_NONBLOCK)
    fd = os.open(name, flags, dir_fd=parent)
    try:
        yield fd
    finally:
        os.close(fd)


def _disabled(directory: int) -> bool:
    try:
        os.stat(_DISABLED, dir_fd=directory, follow_symlinks=False)
    except FileNotFoundError:
        return False
    return True  # Includes dangling links, directories and special files.


def _identity(info: os.stat_result) -> tuple[int, ...]:
    # Exclude atime, which this very read may change.
    return (
        info.st_dev,
        info.st_ino,
        info.st_uid,
        info.st_gid,
        info.st_mode,
        info.st_nlink,
        info.st_size,
        info.st_mtime_ns,
        info.st_ctime_ns,
    )


def _read(containers: dict[str, str]) -> frozenset[str]:
    gid = _control_gid()
    with _open(_ETC, directory=True) as etc:
        base = os.fstat(etc)
        if base.st_uid != _ROOT_UID or base.st_mode & 0o022:
            return frozenset()
        with _open(_DIRECTORY, directory=True, parent=etc) as directory:
            owner = os.fstat(directory)
            if (
                owner.st_uid != _ROOT_UID
                or owner.st_gid != gid
                or stat.S_IMODE(owner.st_mode) != 0o750
                or _disabled(directory)
            ):
                return frozenset()
            info = os.stat(_FILE, dir_fd=directory, follow_symlinks=False)
            if (
                not stat.S_ISREG(info.st_mode)
                or info.st_uid != _ROOT_UID
                or info.st_gid != gid
                or stat.S_IMODE(info.st_mode) != 0o640
                or info.st_nlink != 1
                or not 0 < info.st_size <= _LIMIT
            ):
                return frozenset()
            with _open(_FILE, directory=False, parent=directory) as fd:
                original = _identity(info)
                if _identity(os.fstat(fd)) != original:
                    return frozenset()
                data = os.read(fd, _LIMIT + 1)
                if len(data) != info.st_size:
                    return frozenset()
                allowed = _parse(data, containers)
                # Reject both in-place edits and a detached file or directory.
                if (
                    _identity(os.fstat(fd)) != original
                    or _identity(os.stat(_FILE, dir_fd=directory, follow_symlinks=False))
                    != original
                    or _identity(os.stat(_DIRECTORY, dir_fd=etc, follow_symlinks=False))
                    != _identity(owner)
                    or _identity(os.stat(_ETC, follow_symlinks=False)) != _identity(base)
                    or _disabled(directory)
                ):
                    return frozenset()
                return allowed


def permitted_services(containers: dict[str, str]) -> frozenset[str]:
    """Recheck the local switch and pinned IDs on every call, without a cache."""
    if sys.platform != "linux":
        return frozenset()
    try:
        return _read(containers)
    except OSError, ImportError, KeyError, ValueError, TypeError, RecursionError:
        return frozenset()
