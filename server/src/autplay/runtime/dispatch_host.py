"""Outside the API. Only Stream's pinned cpu.max is writable, never memory or pids."""

import os
import threading
from collections.abc import Mapping
from typing import Protocol

from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.dispatch_control import confirm, plan
from autplay.adapters.postgresql.dispatch_witness import WriterPulse
from autplay.domain.dispatch_control import PROFILE as PROFILE
from autplay.domain.dispatch_control import REQUIRED
from autplay.domain.resource_admission import ResourceAdmissionError


class Groups(Protocol):
    def apply(self, mode: str) -> dict[str, str]: ...


def _nofollow() -> int:
    flags = vars(os).get("O_NOFOLLOW")
    if type(flags) is not int or not flags:
        raise OSError("requires Linux cgroup v2")
    return flags


class DelegatedGroups:
    """Descriptors supplied by a trusted launcher, pinned for the whole run.

    The launcher checks ownership, service membership and delegation. Only the
    Stream leaf permits writes. No paths or Docker commands are supplied by Sona.
    """

    def __init__(self, descriptors: Mapping[str, int]) -> None:
        if not REQUIRED <= descriptors.keys() <= PROFILE.keys():
            raise ValueError("incomplete profile")
        # Reject aliases (in particular the same group under two role names).
        self.groups = dict(descriptors)
        self._reserve: int | None = None
        if len({(os.fstat(fd).st_dev, os.fstat(fd).st_ino) for fd in descriptors.values()}) != len(
            descriptors
        ):
            raise ValueError("duplicate group")

    @staticmethod
    def _read(fd: int, name: str) -> str:
        handle = os.open(name, os.O_RDONLY | _nofollow(), dir_fd=fd)
        with os.fdopen(handle, encoding="ascii") as file:
            return file.read(4096).strip()

    def close(self) -> None:
        if self._reserve is not None:
            fd, self._reserve = self._reserve, None
            os.close(fd)

    @staticmethod
    def _write_cpu(handle: int, value: str) -> None:
        if not hasattr(os, "pwrite"):
            raise OSError("requires positional cgroup writes")
        data = value.encode("ascii")
        if os.pwrite(handle, data, 0) != len(data):
            raise OSError("incomplete cpu.max write")

    def _restore_stream(self, directory: int) -> None:
        # A retained descriptor is only for the static limit. Never use it to
        # expand, or write to a detached object after the leaf was replaced.
        if self._reserve is None or not os.path.samestat(
            os.fstat(self._reserve),
            os.stat("cpu.max", dir_fd=directory, follow_symlinks=False),
        ):
            raise OSError("unverified Stream reserve")
        baseline = f"{PROFILE['stream'].quota} 100000"
        self._write_cpu(self._reserve, baseline)
        if self._read(directory, "cpu.max") != baseline:
            raise OSError("static Stream readback failed")

    def _stream_cpu(self, directory: int, current: str, target: str) -> None:
        flags = os.O_WRONLY | _nofollow()
        try:
            # The supervisor primes this on its initial B pass, before fork.
            # Recheck normal write access even if C is already in effect.
            if self._reserve is None:
                self._reserve = os.open("cpu.max", flags, dir_fd=directory)
            handle = os.open("cpu.max", flags, dir_fd=directory)
            try:
                if not os.path.samestat(os.fstat(handle), os.fstat(self._reserve)):
                    raise OSError("Stream quota changed")
                if current != target:
                    if target == "max 100000":
                        # Prove a physical rollback on this very leaf before lifting B.
                        self._restore_stream(directory)
                    self._write_cpu(handle, target)
            finally:
                os.close(handle)
        except OSError:
            # Roll back before contacting PostgreSQL. Do not mask loss of
            # delegation with a successful fallback or acknowledge C again.
            if current == "max 100000":
                self._restore_stream(directory)
            raise

    def apply(self, mode: str) -> dict[str, str]:
        result = {}
        for name, fd in self.groups.items():
            group = PROFILE[name]
            try:
                cpu = group.quota if name != "stream" or mode != "C" else "max"
                target = f"{cpu} 100000"
                # The trusted launcher pins the service root. A worker can move
                # into its delegation, leaving no direct PID at that root.
                events = self._read(fd, "cgroup.events").splitlines()
                if [line for line in events if line.startswith("populated ")] != ["populated 1"]:
                    raise ValueError("empty or unverified group")
                current = self._read(fd, "cpu.max")
                if name == "stream" and current not in ("max 100000", "100000 100000"):
                    raise ValueError("unexpected baseline")
                if name == "stream":
                    self._stream_cpu(fd, current, target)
                if self._read(fd, "cpu.max") != target:
                    result[name] = "cpu"
                elif self._read(fd, "memory.max") != str(group.memory_mib * 1024 * 1024):
                    result[name] = "memory"
                elif self._read(fd, "pids.max") != str(group.pids):
                    result[name] = "pids"
                else:
                    result[name] = "ok"
            except OSError, ValueError:
                result[name] = "unavailable"
        return result


class Watchdog:
    def __init__(self, sessions: sessionmaker[Session], groups: Groups):
        self.sessions = sessions
        self.groups = groups
        self.reset_reason: str | None = "host_restart"
        self._pulse: WriterPulse | None = None

    def close(self) -> None:
        if self._pulse is not None and self._pulse.close():
            self._pulse = None

    def _attempt(self, expired: threading.Event, lock: threading.Lock) -> str:
        # A simultaneous heartbeat or selection can fence a successful write.
        # Re-read and verify once. Never acknowledge a different serial.
        for _ in range(2):
            # Keep B and reset recovery while an old writer is stuck in a DB call.
            # Do not consume a new pool connection on every recovery attempt.
            if self._pulse is not None and self._pulse.stale:
                self.reset_reason = self.reset_reason or "writer_missing"
            with self.sessions.begin() as session:
                proposal = plan(session, reset_reason=self.reset_reason)
            writer = (0, 0)
            if proposal.mode == "C":
                if self._pulse is None:
                    self._pulse = WriterPulse(self.sessions)
                writer = self._pulse.renew()
            else:
                self.close()
            with lock:
                if expired.is_set():
                    break
                results = self.groups.apply(proposal.mode)
            success = REQUIRED <= results.keys() <= PROFILE.keys() and all(
                status == "ok" for status in results.values()
            )
            with self.sessions.begin() as session:
                if expired.is_set():
                    break
                accepted = confirm(session, proposal, results, success=success, writer=writer)
            if accepted and success:
                return proposal.mode
            if not success:
                self.reset_reason = "quota_failed"
                break
            self.reset_reason = "decision_changed"
            if expired.is_set():
                break
        return "partial"

    def tick(self) -> str:
        # A blocked database connection need not observe statement_timeout. The
        # physical fallback must remain independent even when a query never returns.
        expired = threading.Event()
        lock = threading.Lock()

        def restore() -> None:
            expired.set()
            with lock:
                self.groups.apply("B")

        deadline = threading.Timer(5, restore)
        deadline.daemon = True
        deadline.start()
        try:
            result = self._attempt(expired, lock)
        except SQLAlchemyError:
            self.reset_reason = "database_unavailable"
            result = "partial"
        except ResourceAdmissionError, OSError, ValueError:
            self.reset_reason = "host_unconfirmed"
            result = "partial"
        finally:
            deadline.cancel()
            deadline.join()
        if expired.is_set() or result == "partial":
            if expired.is_set():
                self.reset_reason = "watchdog_timeout"
            else:
                self.groups.apply("B")
            self.close()
            return "partial"
        self.reset_reason = None
        return result
