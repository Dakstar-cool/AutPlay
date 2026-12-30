"""Short-lived CPU probe snapshots in the Linux control agent's private directory.

The installer owns the choice of path and provisions a dedicated 0700 directory.
The agent runs under its own uid. All producers and consumers lock the directory.
No directory, filename or glob comes from a request, including during removal.
"""

import ctypes
import errno
import hashlib
import os
import re
import stat
import sys
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass, replace
from pathlib import Path
from time import time_ns
from typing import Any, Literal, cast
from uuid import uuid4

_DAY = 86_400 * 10**9
_ID = r"[a-f0-9]{12}4[a-f0-9]{3}[89ab][a-f0-9]{15}"
# A crash after the atomic claim leaves another recognizable, previewable file.
_NAME = re.compile(rf"(?:\.removing-{_ID}-)?probe-({_ID})\.json\.tmp")
_BODY = re.compile(
    rb'\{"probe_v1":"([0-9a-f]{32})","utc_ns":([1-9][0-9]{0,18}),'
    rb'"ready":(?:true|false),"active_jobs":(?:0|[1-9][0-9]{0,9})\}\n'
)
_LIMIT = 160
_linux = cast(Any, os)  # Win32 stubs omit POSIX-only flags.


class CleanupError(RuntimeError):
    def __init__(self, code: Literal["changed", "unavailable", "empty", "unsafe"]) -> None:
        self.code = code
        super().__init__(code)


@dataclass(frozen=True)
class CleanupPlan:
    count: int
    bytes: int
    oldest_days: int
    revision: str


@dataclass(frozen=True)
class CleanupResult:
    removed: int
    freed_bytes: int
    skipped: int


@dataclass(frozen=True)
class _Probe:
    name: str
    inode: int
    changed: int
    modified: int
    allocated: int
    body: bytes


def _snapshot(identifier: str, ready: bool, active_jobs: int) -> bytes:
    if type(ready) is not bool or type(active_jobs) is not int or not 0 <= active_jobs < 10**10:
        raise CleanupError("unsafe")
    return (
        f'{{"probe_v1":"{identifier}","utc_ns":{time_ns()},'
        f'"ready":{str(ready).lower()},"active_jobs":{active_jobs}}}\n'
    ).encode("ascii")


@contextmanager
def _directory(root: Path) -> Iterator[int]:
    if root.anchor != "/" or ".." in root.parts or root.name != "diagnostics-tmp":
        raise CleanupError("unsafe")
    flags = os.O_RDONLY | _linux.O_NOFOLLOW | _linux.O_DIRECTORY
    uid = _linux.geteuid()
    fd = os.open("/", flags)
    try:
        for component in root.parts[1:]:
            child = os.open(component, flags, dir_fd=fd)
            os.close(fd)
            fd = child
            info = os.fstat(fd)
            # A root-owned sticky /tmp is safe for a private tree under it.
            if info.st_uid not in (0, uid) or (
                info.st_mode & 0o022 and not (info.st_uid == 0 and info.st_mode & stat.S_ISVTX)
            ):
                raise CleanupError("unsafe")
        info = os.fstat(fd)
        if info.st_uid != uid or stat.S_IMODE(info.st_mode) != 0o700:
            raise CleanupError("unsafe")
        yield fd
    finally:
        os.close(fd)


@contextmanager
def _locked(root: Path) -> Iterator[int]:
    if sys.platform != "linux":
        raise CleanupError("unavailable")
    import fcntl

    try:
        with _directory(root) as directory:
            fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
            yield directory
    except OSError as exc:
        if exc.errno in (errno.ELOOP, errno.ENOTDIR):
            raise CleanupError("unsafe") from None
        raise CleanupError("unavailable") from None


def _probe(directory: int, name: str, now: int) -> _Probe | None:
    match = _NAME.fullmatch(name)
    if not match:
        return None
    info = os.stat(name, dir_fd=directory, follow_symlinks=False)
    if (
        not stat.S_ISREG(info.st_mode)
        or stat.S_IMODE(info.st_mode) != 0o600
        or info.st_nlink != 1
        or info.st_uid != _linux.geteuid()
        or info.st_dev != os.fstat(directory).st_dev
        or info.st_size > _LIMIT
        or now - info.st_mtime_ns < _DAY
    ):
        return None
    fd = os.open(name, os.O_RDONLY | _linux.O_NOFOLLOW | _linux.O_NONBLOCK, dir_fd=directory)
    try:
        if not os.path.samestat(info, os.fstat(fd)):
            raise CleanupError("changed")
        body = os.read(fd, _LIMIT + 1)
        if len(body) != info.st_size or os.fstat(fd).st_ctime_ns != info.st_ctime_ns:
            raise CleanupError("changed")
    finally:
        os.close(fd)
    payload = _BODY.fullmatch(body)
    if not payload or payload[1] != match[1].encode("ascii") or now - int(payload[2]) < _DAY:
        return None
    allocated = int(cast(Any, info).st_blocks) * 512
    return _Probe(name, info.st_ino, info.st_ctime_ns, info.st_mtime_ns, allocated, body)


def _scan(directory: int, now: int) -> tuple[CleanupPlan, list[_Probe]]:
    info = os.fstat(directory)
    digest = hashlib.sha256(f"probe_v1:{info.st_dev}:{info.st_ino}\n".encode("ascii"))
    probes = []
    oldest = 0
    size = 0
    for name in sorted(os.listdir(directory)):
        probe = _probe(directory, name, now)
        if probe:
            digest.update(f"{probe}\n".encode("ascii"))
            probes.append(probe)
            size += probe.allocated
            oldest = max(oldest, (now - probe.modified) // _DAY)
    return CleanupPlan(len(probes), size, oldest, digest.hexdigest()), probes


def _move(directory: int, source: str, target: str) -> None:
    # Neither a claim nor its rollback may replace an existing directory entry.
    rename = getattr(ctypes.CDLL(None, use_errno=True), "renameat2", None)
    if rename is None:
        raise CleanupError("unavailable")
    rename.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint]
    rename.restype = ctypes.c_int
    if rename(directory, source.encode("ascii"), directory, target.encode("ascii"), 1) != 0:
        raise OSError(ctypes.get_errno(), "renameat2 RENAME_NOREPLACE")


def _remove(root: Path, directory: int, probe: _Probe, now: int) -> bool:
    # Pin the directory. Reopen through all ancestors to catch a detached tree.
    with _directory(root) as current:
        if not os.path.samestat(os.fstat(directory), os.fstat(current)):
            raise CleanupError("changed")
    if _probe(directory, probe.name, now) != probe:
        return False
    claimed = f".removing-{uuid4().hex}-probe-{probe.name.rsplit('probe-', 1)[1]}"
    _move(directory, probe.name, claimed)
    removed = False
    try:
        # rename changes ctime. Verify the moved inode and its entire payload.
        actual = _probe(directory, claimed, now)
        if not actual or actual != replace(probe, name=claimed, changed=actual.changed):
            return False
        os.unlink(claimed, dir_fd=directory)
        removed = True
        return True
    finally:
        if not removed:
            _move(directory, claimed, probe.name)


def _available(directory: int) -> int:
    stats = _linux.fstatvfs(directory)
    return int(stats.f_bavail * stats.f_frsize)


class Cleanup:
    def __init__(self, root: Path) -> None:
        self._root = root

    def record(self, *, ready: bool, active_jobs: int) -> None:
        identifier = uuid4().hex
        body = _snapshot(identifier, ready, active_jobs)
        with _locked(self._root) as directory:
            # Publish only a complete snapshot. A failed write or a killed
            # producer cannot leave a named partial file for a later cleanup.
            fd = os.open(".", _linux.O_TMPFILE | os.O_WRONLY, 0o600, dir_fd=directory)
            try:
                if os.write(fd, body) != len(body):
                    raise CleanupError("unavailable")
                os.link(
                    f"/proc/self/fd/{fd}",
                    f"probe-{identifier}.json.tmp",
                    dst_dir_fd=directory,
                    follow_symlinks=True,
                )
            finally:
                os.close(fd)

    def preview(self) -> CleanupPlan:
        with _locked(self._root) as directory:
            return _scan(directory, time_ns())[0]

    def apply(self, revision: str) -> CleanupResult:
        with _locked(self._root) as directory:
            now = time_ns()
            plan, probes = _scan(directory, now)
            if plan.revision != revision:
                raise CleanupError("changed")
            if not probes:
                raise CleanupError("empty")
            before = _available(directory)
            removed = allocated = 0
            for probe in probes:
                try:
                    if _remove(self._root, directory, probe, now):
                        removed += 1
                        allocated += probe.allocated
                except OSError:
                    continue
            # Another writer can consume or release blocks concurrently. Never
            # claim more space than both the measured gain and our allocation.
            gain = max(0, _available(directory) - before)
            return CleanupResult(removed, min(gain, allocated), plan.count - removed)
