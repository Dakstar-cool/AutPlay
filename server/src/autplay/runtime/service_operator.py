"""Host-only single-flight operator. Never schedule a delayed retry after a lost reply."""

from __future__ import annotations

import hashlib
import logging
import sqlite3
import threading
import time
from contextlib import closing, nullcontext, suppress
from pathlib import Path
from typing import cast
from uuid import UUID, uuid4

from autplay.adapters.postgresql.service_control import HostChecks, Worker
from autplay.application.service_control import (
    NORMAL,
    POLICY,
    RECOVER,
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
from autplay.runtime.service_recovery import INTERVAL, Recovery

_LOG = logging.getLogger(__name__)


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
        self._shutdown: threading.Event | None = None
        self.targets = targets.fingerprint().decode()
        self.cleanup = Cleanup(root / "diagnostics-tmp")
        self.allowed = RESCUE if rescue else NORMAL
        with closing(self._ledger()) as db:
            db.execute("""CREATE TABLE IF NOT EXISTS operations (
                operation TEXT PRIMARY KEY, digest BLOB NOT NULL, action TEXT NOT NULL,
                created INTEGER NOT NULL, result TEXT NOT NULL)""")
            db.execute("CREATE INDEX IF NOT EXISTS recent ON operations(created DESC)")
            self.recovery = Recovery(self.targets, targets.containers, db)

    def _ledger(self) -> sqlite3.Connection:
        return sqlite3.connect(
            self.directory / "operations.sqlite3", timeout=1, isolation_level=None
        )

    def _plans(self, *, probes_only: bool = False) -> Overview:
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
            if action in POLICY or (probes_only and action == "cleanup"):
                continue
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
        current = self._plans()
        if not self.rescue:
            with closing(self._ledger()) as ledger:
                current = self.recovery.describe(ledger, current, int(time.time()))
        return current.model_copy(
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
        return self._accept(command, automatic=False)

    def _accept(self, command: Command, *, automatic: bool) -> Result:
        if automatic and (
            self.rescue
            or command.action not in RECOVER.values()
            or (self._shutdown and self._shutdown.is_set())
        ):
            raise ControlError("forbidden")
        if command.action not in self.allowed:
            raise ControlError("forbidden")
        if old := self._previous(command):
            return old
        if not self.rescue and not automatic:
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
                automatic=automatic,
            )
            with closing(self._ledger()) as db:
                db.execute("BEGIN IMMEDIATE")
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
                if command.action in RECOVER.values():
                    self.recovery.admit(db, command, now, automatic)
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
                db.commit()
            if automatic:
                _LOG.warning("sona_recovery event=admitted service=%s", POLICY[command.action])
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
            db.execute("BEGIN IMMEDIATE")
            if result.action in RECOVER.values():
                self.recovery.finish(db, result, int(time.time()))
            db.execute(
                "UPDATE operations SET result=? WHERE operation=?",
                (result.model_dump_json(), str(result.operation)),
            )
            db.commit()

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
        if action in POLICY:
            if action in RECOVER.values():
                self._recover(command, result.automatic)
            else:
                view = self._plans(probes_only=True)
                owner = self.checks.check(command)
                with closing(self._ledger()) as ledger:
                    self.recovery.configure(ledger, command, owner, int(time.time()), view)
            return result.model_copy(update={"state": "done"})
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

    def _recover(self, command: Command, automatic: bool) -> None:
        name = POLICY[command.action]
        sample = self.recovery.samples.get(name)
        if not sample or not sample.generation:
            raise ControlError("monitor")
        with self.docker.recovery(name, sample.generation, automatic=automatic) as restart:
            current = self._plans(probes_only=True)
            now = int(time.time())
            with closing(self._ledger()) as db:
                self.recovery.validate(self.recovery.describe(db, current, now), command)
                if self.recovery.samples.get(name) != sample:
                    raise ControlError("changed")
                previous = self.checks.worker() if name == "worker" else None
                if previous and (
                    not previous.fresh or previous.jobs or previous.pending or previous.busy
                ):
                    raise ControlError("busy")
                if automatic:
                    owner = self.recovery.automatic_owner(db, name, now, exclude=command.operation)
                    if not self.checks.active_owner(owner):
                        raise ControlError("forbidden")
                    if self._shutdown and self._shutdown.is_set():
                        raise ControlError("interrupted")
                else:
                    self.checks.check(command)
            restart()
        if previous:
            self._await_heartbeat(previous)
        for delay in (0, 1):
            if delay:
                time.sleep(delay)
            after = self.docker.snapshot()
            if after[name] != "healthy" or after["postgres"] != "healthy":
                raise ControlError("unconfirmed")

    def scan(self) -> Result | None:
        """Only the agent timer may initiate automatic admission. No pending queue."""
        if self.rescue:
            raise ControlError("forbidden")
        view = self._plans(probes_only=True)
        generations: dict[str, str] = {}
        if "unhealthy" in view.services.values():
            with suppress(ServiceError):
                generations = self.docker.failures()
        now = int(time.time())
        with closing(self._ledger()) as db:
            self.recovery.observe(db, now, view, generations)
            report = self.recovery.describe(db, view, now)
            assert report.recovery
            owners: dict[UUID, bool] = {}
            for name, action in RECOVER.items():
                row = report.recovery.rows.get(name)
                if not row or not row.enabled:
                    continue
                try:
                    owner = self.recovery.owner(db, name)
                    if owner not in owners:
                        owners[owner] = self.checks.active_owner(owner)
                    if not owners[owner]:
                        self.recovery.pause(db, name, now, "forbidden")
                        continue
                    plan = report.plans[action]
                    if not plan.reason and not row.reason:
                        return self._accept(
                            Command(operation=uuid4(), action=action, revision=plan.revision),
                            automatic=True,
                        )
                except ControlError:
                    # Busy, unverified, denied and rate-limited states never enqueue a retry.
                    continue
        return None

    def monitor(self, stop: threading.Event) -> None:
        self._shutdown = stop
        failed = False
        while not stop.is_set():
            try:
                self.scan()
                if failed:
                    _LOG.warning("sona_recovery event=monitor_resumed")
                    failed = False
            except Exception:
                self.recovery.samples = {}
                if not failed:
                    _LOG.error("sona_recovery event=scan_failed")
                    failed = True
            stop.wait(INTERVAL)
