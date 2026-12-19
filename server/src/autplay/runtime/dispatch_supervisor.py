"""Linux-only process supervision for the delegated Sona quota writer."""

import logging
import os
import select
import signal
import socket
import sys
import threading
import time
from collections.abc import Iterator
from contextlib import contextmanager, suppress
from types import FrameType

from sqlalchemy.orm import sessionmaker

from autplay.adapters.postgresql.runtime_database import create_resource_control_engine
from autplay.runtime.dispatch_host import DelegatedGroups, Watchdog
from autplay.runtime.settings import load_worker_settings

_LOG = logging.getLogger(__name__)
# A normal tick runs every two seconds and has a five-second independent DB fuse.
HEARTBEAT_TIMEOUT = 8.0
STABLE_SECONDS = 60.0
MAX_BACKOFF = 30.0


def service_groups() -> DelegatedGroups:
    """Consume only the named directory descriptors of this host service."""
    names = os.environ.get("LISTEN_FDNAMES", "").split(":")
    if (
        sys.platform != "linux"
        or os.environ.get("LISTEN_PID") != str(os.getpid())
        or os.environ.get("LISTEN_FDS") != str(len(names))
        or len(set(names)) != len(names)
    ):
        raise ValueError("invalid service activation")
    groups = DelegatedGroups({name: fd for fd, name in enumerate(names, 3)})
    parent = None
    for name, fd in groups.groups.items():
        path = os.readlink(f"/proc/self/fd/{fd}")
        directory, leaf = os.path.split(path)
        if (
            leaf != name
            or not directory.startswith("/sys/fs/cgroup/")
            or (parent is not None and parent != directory)
            or os.fstat(fd).st_uid != 0
            or not os.path.samestat(os.stat(path, follow_symlinks=False), os.fstat(fd))
        ):
            raise ValueError("unverified service group")
        parent = directory
        os.set_inheritable(fd, False)
    for key in ("LISTEN_FDS", "LISTEN_FDNAMES", "LISTEN_PID", "LISTEN_PIDFDID"):
        os.environ.pop(key, None)
    return groups


def restart_delay(failures: int) -> float:
    """Replace the first failed writer immediately. Limit subsequent retries."""
    if failures <= 1:
        return 0.0
    return min(MAX_BACKOFF, float(2 ** min(failures - 2, 5)))


@contextmanager
def exclusive_writer(groups: DelegatedGroups) -> Iterator[None]:
    """Lock a fresh file description even when two launchers inherited the same fd."""
    if sys.platform != "linux":
        raise RuntimeError("delegated quota control requires Linux")
    import fcntl

    fd = os.open(".", os.O_DIRECTORY | os.O_RDONLY, dir_fd=groups.groups["stream"])
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise RuntimeError("Stream quota writer already active") from exc
        try:
            yield
        finally:
            groups.close()
    finally:
        # Last close releases the lock, including when a child outlives its parent.
        os.close(fd)


def run_watch(
    groups: DelegatedGroups, channel: socket.socket | None = None, reason: str = "host_restart"
) -> None:
    """The DB pool, timer threads and policy state belong to this process alone."""
    engine = create_resource_control_engine(load_worker_settings())
    watchdog = Watchdog(sessionmaker(engine, expire_on_commit=False), groups)
    try:
        watchdog.reset_reason = reason
        while True:
            watchdog.tick()
            if channel is None:
                time.sleep(2)
                continue
            try:
                channel.sendall(b".")
                if not select.select([channel], [], [], 2)[0]:
                    continue
                # A stop request or EOF means the parent is no longer supervising.
                requested = channel.recv(1) == b"S"
            except ConnectionError:
                requested = False
            groups.apply("B")
            watchdog.reset_reason = "supervisor_stopped" if requested else "supervisor_lost"
            watchdog.tick()
            return
    finally:
        groups.apply("B")
        watchdog.close()
        engine.dispose()


def _start(
    groups: DelegatedGroups, reason: str, parent: socket.socket, child: socket.socket
) -> int:
    if sys.platform != "linux" or threading.active_count() != 1:
        raise RuntimeError("supervision requires a single-threaded Linux launcher")
    pid = os.fork()
    if pid:
        return pid
    # Never unwind the supervisor loop or run its cleanup in the forked child.
    try:
        parent.close()
        for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            signal.signal(sig, signal.SIG_DFL)
        run_watch(groups, child, reason)
    except BaseException:
        os._exit(1)
    os._exit(0)


class Supervisor:
    """Exactly one child. Never waits for a database operation to restore cpu.max."""

    def __init__(self, groups: DelegatedGroups) -> None:
        self.groups = groups
        self.stopping = False

    def stop(self, signum: int, frame: FrameType | None) -> None:
        self.stopping = True

    def restore(self) -> None:
        results = self.groups.apply("B")
        if any(value != "ok" for value in results.values()):
            _LOG.error("static quota readback incomplete")

    def _monitor(self, channel: socket.socket) -> str:
        deadline = time.monotonic() + HEARTBEAT_TIMEOUT
        while not self.stopping:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return "watch_timeout"
            if not select.select([channel], [], [], min(0.25, remaining))[0]:
                continue
            try:
                if not channel.recv(64):
                    return "watch_exit"
            except ConnectionError:
                return "watch_exit"
            deadline = time.monotonic() + HEARTBEAT_TIMEOUT
        return "supervisor_stopped"

    def _reap(self, pid: int, channel: socket.socket) -> None:
        if sys.platform != "linux":
            raise RuntimeError("supervision requires Linux")
        if self.stopping:
            with suppress(ConnectionError):
                channel.sendall(b"S")
            until = time.monotonic() + 3
            while time.monotonic() < until:
                if os.waitpid(pid, os.WNOHANG)[0]:
                    return
                time.sleep(0.05)
        # Only an unreaped direct child is signalled. Never start a second writer.
        if not os.waitpid(pid, os.WNOHANG)[0]:
            with suppress(ProcessLookupError):
                os.kill(pid, signal.SIGKILL)
            self.restore()
            os.waitpid(pid, 0)

    def _cycle(self, reason: str) -> str:
        parent, child = socket.socketpair()
        with parent, child:
            pid = _start(self.groups, reason, parent, child)
            child.close()
            try:
                return self._monitor(parent)
            finally:
                self._reap(pid, parent)

    def run(self) -> None:
        if sys.platform != "linux" or os.geteuid() == 0:
            raise RuntimeError("run the Linux supervisor without root privileges")
        # No SIGCHLD auto-reaping: ownership of the child's PID lasts through waitpid.
        signal.signal(signal.SIGCHLD, signal.SIG_DFL)
        for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            signal.signal(sig, self.stop)
        reason = "host_restart"
        failures = 0
        self.restore()
        while not self.stopping:
            started = time.monotonic()
            try:
                reason = self._cycle(reason)
            except OSError:
                reason = "watch_unavailable"
            finally:
                self.restore()
            if self.stopping:
                break
            failures = 1 if time.monotonic() - started >= STABLE_SECONDS else failures + 1
            delay = restart_delay(failures)
            _LOG.warning("%s: B requested, next watch in %.1fs", reason, delay)
            until = time.monotonic() + delay
            while not self.stopping and (remaining := until - time.monotonic()) > 0:
                time.sleep(min(remaining, 0.25))
