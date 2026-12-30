"""Host-only single-flight operator. Never schedule a delayed retry after a lost reply."""

from __future__ import annotations

import hashlib
import sqlite3
import threading
import time
from contextlib import closing, nullcontext, suppress
from pathlib import Path
from typing import cast
from uuid import UUID

from autplay.adapters.postgresql.service_control import HostChecks, Worker
from autplay.application.service_control import (
    NORMAL,
    RESCUE,
    SERVICES,
    START,
    Action,
    Command,
    ControlError,
    Overview,
    Plan,
    Reason,
    Result,
    Service,
    Status,
)
from autplay.runtime.service_broker import Broker, Targets
from autplay.runtime.service_cleanup import Cleanup, CleanupError
from autplay.runtime.service_docker import ServiceError
from autplay.runtime.service_gate import GateError


class Operator:
    """The normal agent and the temporary rescue listener share a durable ledger."""

    def __init__(
        self, root: Path, targets: Targets, checks: HostChecks, *, rescue: bool = False
    ) -> None:
        self.directory = root
        if checks.instance != targets.instance:
            raise ValueError("instance mismatch")
        self.docker = Broker(targets)
        self.checks = checks
        self.rescue = rescue
        self.targets = targets.fingerprint().decode()
        self.cleanup = Cleanup(root / "diagnostics-tmp")
        self.allowed = RESCUE if rescue else NORMAL
        with closing(self._ledger()) as db:
            db.execute("""CREATE TABLE IF NOT EXISTS operations (
                operation TEXT PRIMARY KEY, digest BLOB NOT NULL, action TEXT NOT NULL,
                created INTEGER NOT NULL, result TEXT NOT NULL)""")
            db.execute("CREATE INDEX IF NOT EXISTS recent ON operations(created DESC)")

    def _ledger(self) -> sqlite3.Connection:
        return sqlite3.connect(
            self.directory / "operations.sqlite3", timeout=1, isolation_level=None
        )

    def _plans(self) -> Overview:
        try:
            raw, gate_ok = (
                (self.docker.snapshot(), False) if self.rescue else self.docker.snapshot_with_gate()
            )
        except ServiceError:
            raw, gate_ok = dict.fromkeys(SERVICES, "unavailable"), False
        services = cast(dict[Service, Status], raw)
        observation = None
        if not self.rescue or services["postgres"] == "healthy":
            with suppress(ControlError):
                observation = self.checks.worker()
        plans: dict[Action, Plan] = {}
        for action in self.allowed:
            if action == "cleanup":
                try:
                    files = self.cleanup.preview()
                    plans[action] = Plan(
                        revision=files.revision,
                        count=files.count,
                        size=files.bytes,
                        oldest=files.oldest_days,
                        reason="empty" if not files.count else None,
                    )
                except CleanupError as error:
                    plans[action] = Plan(revision="0" * 64, reason=error.code)
                continue
            target = START.get(action, "worker")
            state = services[target]
            reason: Reason | None = None
            if state == "blocked":
                reason = "cluster"
            elif state in ("unknown", "unavailable"):
                reason = "unavailable"
            elif action != "start_postgres" and services["postgres"] != "healthy":
                reason = "dependency"
            elif action == "restart_worker":
                if state not in ("running", "healthy", "unhealthy"):
                    reason = "changed"
                elif not gate_ok:
                    reason = "gate"
                elif not observation:
                    reason = "database"
                elif observation.busy or observation.jobs or observation.pending:
                    reason = "busy"
                elif not observation.fresh:
                    reason = "stale"
            elif state != "stopped":
                reason = "changed"
            elif action != "start_postgres" and not observation:
                reason = "database"
            elif action == "start_worker" and observation and observation.fresh:
                reason = "busy"
            worker = observation.process if target == "worker" and observation else None
            revision = hashlib.sha256(
                f"{self.targets}|{action}|{state}|{worker}".encode()
            ).hexdigest()
            plans[action] = Plan(revision=revision, reason=reason)
        return Overview(
            services=services,
            plans=plans,
            jobs=observation.jobs if observation else None,
            heartbeat="unknown"
            if not observation
            else "stale"
            if not observation.fresh
            else "busy"
            if observation.busy or observation.jobs or observation.pending
            else "idle",
        )

    @staticmethod
    def _read(raw: str) -> Result:
        result = Result.model_validate_json(raw)
        if result.state == "running" and time.time() - result.created > 180:
            return result.model_copy(update={"state": "unconfirmed", "reason": "interrupted"})
        return result

    def overview(self, operation: UUID | None = None) -> Overview:
        with closing(self._ledger()) as db:
            recent = tuple(
                self._read(row[0])
                for row in db.execute(
                    "SELECT result FROM operations ORDER BY created DESC, rowid DESC LIMIT 8"
                )
            )
            row = (
                db.execute(
                    "SELECT result FROM operations WHERE operation=?", (str(operation),)
                ).fetchone()
                if operation
                else None
            )
        return self._plans().model_copy(
            update={"recent": recent, "selected": self._read(row[0]) if row else None}
        )

    def _previous(self, command: Command) -> Result | None:
        with closing(self._ledger()) as db:
            row = db.execute(
                "SELECT digest,result FROM operations WHERE operation=?", (str(command.operation),)
            ).fetchone()
            if row:
                old = self._read(row[1])
                if row[0] != command.digest() or old.rescue != self.rescue:
                    raise ControlError("changed")
                return old
        return None

    def submit(self, command: Command) -> Result:
        if command.action not in self.allowed:
            raise ControlError("forbidden")
        if old := self._previous(command):
            return old
        if not self.rescue:
            self.checks.check(command)
        # A separate SQLite lock spans admission and execution, even across processes.
        # It is automatically released on crash. The operation tombstone survives.
        lock = sqlite3.connect(
            self.directory / "exclusive.sqlite3", timeout=0, check_same_thread=False
        )
        handed_off = False
        try:
            try:
                lock.execute("BEGIN EXCLUSIVE")
            except sqlite3.OperationalError:
                if old := self._previous(command):
                    return old
                raise ControlError("busy") from None
            if old := self._previous(command):
                return old
            now = int(time.time())
            result = Result(
                operation=command.operation,
                action=command.action,
                created=now,
                state="running",
                rescue=self.rescue,
            )
            with closing(self._ledger()) as db:
                # A socket-activated helper can outlive a crashed agent. Keep both
                # consoles fenced until the interrupted operation's deadline.
                last = db.execute(
                    "SELECT result FROM operations ORDER BY rowid DESC LIMIT 1"
                ).fetchone()
                if last and self._read(last[0]).state == "running":
                    raise ControlError("busy")
                if db.execute(
                    """SELECT 1 FROM operations WHERE
                    (action=? AND created>?) OR created>? LIMIT 1""",
                    (command.action, now - 90, now - 3),
                ).fetchone():
                    raise ControlError("cooldown")
                db.execute(
                    "INSERT INTO operations VALUES (?,?,?,?,?)",
                    (
                        str(command.operation),
                        command.digest(),
                        command.action,
                        now,
                        result.model_dump_json(),
                    ),
                )
            try:
                threading.Thread(
                    target=self._run,
                    args=(command, result, lock),
                    daemon=False,
                    name="autplay-service-action",
                ).start()
                handed_off = True
            except RuntimeError:
                self._save(result.model_copy(update={"state": "failed", "reason": "unavailable"}))
                raise ControlError("unavailable") from None
            return result
        finally:
            if not handed_off:
                lock.close()

    def _save(self, result: Result) -> None:
        with closing(self._ledger()) as db:
            db.execute(
                "UPDATE operations SET result=? WHERE operation=?",
                (result.model_dump_json(), str(result.operation)),
            )

    def _run(self, command: Command, result: Result, lock: sqlite3.Connection) -> None:
        with closing(lock):
            try:
                finished = self._execute(command, result)
            except (ControlError, GateError, ServiceError, CleanupError) as failure:
                state = (
                    "unconfirmed"
                    if failure.code in ("timeout", "heartbeat", "unconfirmed", "unavailable")
                    else "failed"
                )
                finished = result.model_copy(update={"state": state, "reason": failure.code})
            except Exception:
                finished = result.model_copy(
                    update={"state": "unconfirmed", "reason": "interrupted"}
                )
            self._save(finished)

    def _record(self, obs: Worker) -> None:
        with suppress(CleanupError, OSError):
            self.cleanup.record(ready=obs.fresh, active_jobs=obs.jobs)

    def _execute(self, command: Command, result: Result) -> Result:
        action = command.action
        worker = action in ("start_worker", "restart_worker")
        with self.docker.reserve() if action == "restart_worker" else nullcontext() as restart:
            plan = self._plans().plans[action]
            if plan.reason:
                raise ControlError(plan.reason)
            if plan.revision != command.revision:
                raise ControlError("changed")
            if action == "cleanup":
                self.checks.check(command)
                counts = self.cleanup.apply(command.revision)
                return result.model_copy(
                    update={
                        "state": "done",
                        "removed": counts.removed,
                        "freed": counts.freed_bytes,
                        "skipped": counts.skipped,
                    }
                )
            before = self.checks.worker() if worker else None
            if before:
                self._record(before)
                if action == "restart_worker" and (
                    not before.fresh or before.busy or before.jobs or before.pending
                ):
                    raise ControlError("busy")
                if action == "start_worker" and before.fresh:
                    raise ControlError("busy")
                state = self.docker.snapshot()["worker"]
                revision = hashlib.sha256(
                    f"{self.targets}|{action}|{state}|{before.process}".encode()
                ).hexdigest()
                if revision != command.revision:
                    raise ControlError("changed")
            if not self.rescue:
                self.checks.check(command)
            if action == "restart_worker":
                if restart is None:
                    raise ControlError("gate")
                restart()
            else:
                self.docker.start(START[action])
        if before:
            self._await_heartbeat(before)
        elif self.docker.snapshot()[START[action]] != "healthy":
            raise ControlError("unconfirmed")
        return result.model_copy(update={"state": "done"})

    def _await_heartbeat(self, previous: Worker) -> None:
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            with suppress(ControlError):
                new = self.checks.worker()
                if new.fresh and new.process and new.process != previous.process:
                    self._record(new)
                    return
            time.sleep(1)
        raise ControlError("heartbeat")
