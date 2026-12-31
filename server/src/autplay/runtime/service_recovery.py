"""One observation stream per agent. Request traffic never advances the recovery clock."""

from __future__ import annotations

import hashlib
import logging
import sqlite3
from collections import Counter
from dataclasses import dataclass
from itertools import pairwise
from uuid import UUID

from autplay.application.service_control import (
    DISABLE,
    ENABLE,
    POLICY,
    RECOVER,
    SERVICES,
    Cause,
    Command,
    ControlError,
    Overview,
    Plan,
    Reason,
    RecoveryReport,
    RecoveryRow,
    Result,
    Service,
)
from autplay.runtime.service_permits import permitted_services

_LOG = logging.getLogger(__name__)
_DAY = 86400
_WINDOW = 30 * _DAY
INTERVAL = 30
_MAX_GAP = 75


@dataclass(frozen=True)
class Sample:
    cause: Cause | None
    generation: str | None
    first: int
    count: int
    at: int
    status: str

    @property
    def sustained(self) -> bool:
        return self.count >= 3 and self.at - self.first >= 2 * INTERVAL


def _cause(view: Overview, name: Service) -> Cause | None:
    state = view.services[name]
    if state != "healthy" and state != "running":
        return state
    if name == "postgres" and view.jobs is None:
        return "database"
    if name == "worker" and view.heartbeat == "stale":
        return "stale"
    return None


def _safe(view: Overview, name: Service, containers: dict[str, str]) -> Reason | None:
    if view.services[name] != "unhealthy":
        return "changed"
    if view.services["postgres"] != "healthy" or view.jobs is None:
        return "database"
    if view.heartbeat == "busy" or view.jobs:
        return "busy"
    if "worker" in containers and view.heartbeat in ("unknown", "stale"):
        return "stale"
    if any(
        view.services[s] not in ("running", "healthy")
        for s in SERVICES
        if s != name and s in containers
    ):
        return "dependency"
    if name == "worker":
        return view.plans["restart_worker"].reason
    return None


def _revision(*parts: object) -> str:
    return hashlib.sha256("|".join(map(str, parts)).encode()).hexdigest()


def _alert(event: str, name: Service, detail: str = "") -> None:
    # Only bounded local codes. In particular no account, container or path.
    _LOG.warning("sona_recovery event=%s service=%s detail=%s", event, name, detail)


@dataclass(frozen=True)
class Rule:
    version: str = ""
    owner: str | None = None
    blocked: int = 0
    reason: Reason | None = None


class Recovery:
    """Durable incidents, host-scoped owner opt-ins and admission budgets."""

    def __init__(self, scope: str, containers: dict[str, str], db: sqlite3.Connection) -> None:
        self.scope = scope
        self.containers = dict(containers)
        self.samples: dict[Service, Sample] = {}
        db.executescript("""
            CREATE TABLE IF NOT EXISTS recovery_rules(
                scope TEXT, service TEXT, version TEXT, owner TEXT, blocked INTEGER, reason TEXT,
                PRIMARY KEY(scope,service));
            CREATE TABLE IF NOT EXISTS incidents(
                id INTEGER PRIMARY KEY, scope TEXT, service TEXT, cause TEXT,
                opened INTEGER NOT NULL, closed INTEGER);
            CREATE UNIQUE INDEX IF NOT EXISTS active_incident ON incidents(scope,service)
                WHERE closed IS NULL;
            CREATE INDEX IF NOT EXISTS incident_window ON incidents(scope,service,opened);
            CREATE TABLE IF NOT EXISTS recovery_attempts(
                operation TEXT PRIMARY KEY, incident INTEGER NOT NULL,
                automatic INTEGER NOT NULL, started INTEGER NOT NULL, outcome TEXT NOT NULL);
            CREATE INDEX IF NOT EXISTS attempts_incident ON recovery_attempts(incident);
            CREATE INDEX IF NOT EXISTS attempts_time ON recovery_attempts(started);
        """)

    def _rule(self, db: sqlite3.Connection, name: Service) -> Rule:
        row = db.execute(
            "SELECT version,owner,blocked,reason FROM recovery_rules WHERE scope=? AND service=?",
            (self.scope, name),
        ).fetchone()
        return Rule(*row) if row else Rule()

    def _set(self, db: sqlite3.Connection, name: Service, rule: Rule) -> None:
        db.execute(
            "INSERT OR REPLACE INTO recovery_rules VALUES(?,?,?,?,?,?)",
            (self.scope, name, rule.version, rule.owner, rule.blocked, rule.reason),
        )

    def pause(self, db: sqlite3.Connection, name: Service, now: int, reason: Reason) -> None:
        rule = self._rule(db, name)
        if rule.owner:
            self._set(db, name, Rule(_revision(rule.version, now), None, now, reason))
            _alert("paused", name, reason)

    def observe(
        self, db: sqlite3.Connection, now: int, view: Overview, generations: dict[str, str]
    ) -> None:
        samples: dict[Service, Sample] = {}
        permits = permitted_services(self.containers)
        db.execute("BEGIN IMMEDIATE")
        for name in SERVICES:
            if name not in self.containers:
                continue
            cause = _cause(view, name)
            # A common outage or active work breaks the confirmation window.
            # Continue recording the incident even when no restart is safe.
            generation = (
                generations.get(name)
                if name in RECOVER and _safe(view, name, self.containers) is None
                else None
            )
            previous = self.samples.get(name)
            sample = Sample(cause, generation, now, 1, now, view.services[name])
            if (
                previous
                and previous.status == sample.status
                and previous.cause == cause
                and previous.generation == generation
                and 0 <= now - previous.at <= _MAX_GAP
            ):
                sample = (
                    Sample(
                        cause, generation, previous.first, previous.count + 1, now, sample.status
                    )
                    if now - previous.at >= INTERVAL - 1
                    else previous
                )
            samples[name] = sample
            if name in RECOVER:
                if name not in permits:
                    self.pause(db, name, now, "permit")
                # A crash can strand an admitted command. Never dispatch it again.
                orphan = db.execute(
                    """
                  SELECT a.operation FROM recovery_attempts a JOIN incidents i ON i.id=a.incident
                  WHERE i.scope=? AND i.service=? AND a.automatic=1
                    AND a.outcome='running' AND a.started<?""",
                    (self.scope, name, now - 180),
                ).fetchall()
                for (operation,) in orphan:
                    db.execute(
                        "UPDATE recovery_attempts SET outcome='unconfirmed' WHERE operation=?",
                        (operation,),
                    )
                    self.pause(db, name, now, "interrupted")
            active = db.execute(
                "SELECT id FROM incidents WHERE scope=? AND service=? AND closed IS NULL",
                (self.scope, name),
            ).fetchone()
            # Even alternating symptoms or an extended monitoring gap cannot
            # silently turn an unverified restart into a successful recovery.
            if (
                active
                and db.execute(
                    """SELECT 1 FROM recovery_attempts WHERE incident=? AND automatic=1
                       AND outcome='done' AND started<?""",
                    (active[0], now - 300),
                ).fetchone()
            ):
                self.pause(db, name, now, "unstable")
            if not sample.sustained:
                continue
            if cause is None:
                if active and view.services[name] == "healthy":
                    db.execute("UPDATE incidents SET closed=? WHERE id=?", (now, active[0]))
                    _alert("stable", name)
            elif not active:
                db.execute(
                    "INSERT INTO incidents(scope,service,cause,opened) VALUES(?,?,?,?)",
                    (self.scope, name, cause, sample.first),
                )
                _alert("incident", name, cause)
        db.commit()
        self.samples = samples

    def _statistics(
        self, db: sqlite3.Connection, name: Service, now: int, rule: Rule
    ) -> RecoveryRow:
        rows = db.execute(
            """SELECT cause, opened, closed FROM incidents
                    WHERE scope=? AND service=? AND opened<=?
                    AND (opened>=? OR closed IS NULL) ORDER BY opened""",
            (self.scope, name, now, now - _WINDOW),
        ).fetchall()
        causes = Counter(row[0] for row in rows)
        frequent, frequency = causes.most_common(1)[0] if causes else (None, 0)
        finished = [max(0, end - start) for _, start, end in rows if end is not None and end <= now]
        repeats = sum(
            1
            for earlier, later in pairwise(rows)
            if earlier[2] is not None and 0 <= later[1] - earlier[2] <= _DAY
        )
        attempts = db.execute(
            """SELECT a.automatic,a.outcome,a.started,i.closed FROM recovery_attempts a
            JOIN incidents i ON i.id=a.incident WHERE i.scope=? AND i.service=?
            AND a.started BETWEEN ? AND ? ORDER BY a.started DESC""",
            (self.scope, name, now - _WINDOW, now),
        ).fetchall()
        # Credit a trial only after stable independent readings, within five minutes.
        verified = False
        for auto, status, t, end in attempts:
            if not auto:
                verified = (
                    status == "done"
                    and end is not None
                    and end <= now
                    and 0 <= end - t <= 300
                    and t > rule.blocked
                )
                break
        auto_times = sorted(t for auto, _, t, _ in attempts if auto and t > now - _DAY)
        wait = max(
            auto_times[-1] + 1800 if auto_times else 0,
            auto_times[-2] + _DAY if len(auto_times) >= 2 else 0,
        )
        return RecoveryRow(
            enabled=bool(rule.owner),
            paused=bool(rule.blocked and not rule.owner),
            pause_reason=rule.reason,
            paused_at=rule.blocked or None,
            verified=verified,
            active_since=rows[-1][1] if rows and rows[-1][2] is None else None,
            cause=rows[-1][0] if rows and rows[-1][2] is None else None,
            frequent=frequent,
            frequency=frequency,
            incidents=len(rows),
            repeats=repeats,
            average_seconds=sum(finished) // len(finished) if finished else None,
            manual=sum(1 for a, _, _, _ in attempts if not a),
            manual_ok=sum(1 for a, s, _, _ in attempts if not a and s == "done"),
            automatic=sum(a for a, _, _, _ in attempts),
            automatic_ok=sum(1 for a, s, _, _ in attempts if a and s == "done"),
            waiting_until=wait if wait > now else None,
        )

    def describe(self, db: sqlite3.Connection, view: Overview, now: int) -> Overview:
        samples = self.samples
        observed = max((s.at for s in samples.values()), default=None)
        stale = observed is None or not 0 <= now - observed <= _MAX_GAP
        permits = permitted_services(self.containers)
        rows: dict[Service, RecoveryRow] = {}
        plans = view.plans.copy()
        for name in SERVICES:
            if name not in self.containers:
                continue
            rule = self._rule(db, name)
            row = self._statistics(db, name, now, rule)
            if name not in RECOVER:
                rows[name] = row
                continue
            sample = samples.get(name)
            stable = bool(sample and sample.sustained and 0 <= now - sample.at <= _MAX_GAP)
            generation = sample.generation if sample and stable else None
            if stable and sample and sample.cause and row.active_since is not None:
                row = row.model_copy(update={"cause": sample.cause})
            reason = _safe(view, name, self.containers)
            if not reason and (not generation or row.active_since is None):
                reason = "monitor"
            common = (self.scope, name, rule.version)
            plans[RECOVER[name]] = Plan(
                revision=_revision(*common, row.active_since, generation), reason=reason
            )
            enable_reason: Reason | None = None
            if row.enabled:
                enable_reason = "changed"
            elif not row.verified:
                enable_reason = "trial"
            elif name not in permits:
                enable_reason = "permit"
            elif (
                not stable
                or not sample
                or sample.status != "healthy"
                or sample.cause is not None
                or row.active_since is not None
                or view.services[name] != "healthy"
                or view.jobs is None
            ):
                enable_reason = "monitor"
            plans[ENABLE[name]] = Plan(revision=_revision(*common, "enable"), reason=enable_reason)
            plans[DISABLE[name]] = Plan(
                revision=_revision(*common, "disable"), reason=None if row.enabled else "changed"
            )
            hold: Reason | None = None
            if row.enabled and name not in permits:
                hold = "permit"
            elif stale:
                hold = "monitor"
            elif row.enabled and row.waiting_until:
                hold = "limit"
            elif row.active_since is not None:
                hold = reason if reason != "changed" else "unstable"
            elif not row.enabled:
                hold = enable_reason
            rows[name] = row.model_copy(update={"permitted": name in permits, "reason": hold})
        report = RecoveryReport(observed=observed, stale=stale, rows=rows)
        return view.model_copy(update={"plans": plans, "recovery": report})

    def configure(
        self, db: sqlite3.Connection, cmd: Command, owner: UUID, now: int, view: Overview
    ) -> None:
        name = POLICY[cmd.action]
        db.execute("BEGIN IMMEDIATE")
        self.validate(self.describe(db, view, now), cmd)
        enabling = cmd.action == ENABLE[name]
        self._set(db, name, Rule(str(cmd.operation), str(owner) if enabling else None))
        db.commit()
        _alert("enabled" if enabling else "disabled", name)

    @staticmethod
    def validate(view: Overview, cmd: Command) -> None:
        plan = view.plans.get(cmd.action)
        if not plan or plan.revision != cmd.revision:
            raise ControlError("changed")
        if plan.reason:
            raise ControlError(plan.reason)

    def owner(self, db: sqlite3.Connection, name: Service) -> UUID:
        rule = self._rule(db, name)
        if not rule.owner or name not in permitted_services(self.containers):
            raise ControlError("permit")
        return UUID(rule.owner)

    def automatic_owner(
        self, db: sqlite3.Connection, name: Service, now: int, *, exclude: UUID | None = None
    ) -> UUID:
        owner = self.owner(db, name)
        previous = db.execute(
            """SELECT a.started,i.closed FROM recovery_attempts a
             JOIN incidents i ON i.id=a.incident
             WHERE i.scope=? AND i.service=? AND a.operation<>? AND
                    (i.closed IS NULL OR (a.automatic=1 AND a.started>?))""",
            (self.scope, name, str(exclude), now - _DAY),
        ).fetchall()
        if len(previous) >= 2 or any(closed is None or now - t < 1800 for t, closed in previous):
            raise ControlError("limit")
        return owner

    def admit(self, db: sqlite3.Connection, cmd: Command, now: int, automatic: bool) -> None:
        name = POLICY[cmd.action]
        if automatic:
            self.automatic_owner(db, name, now)
        incident = db.execute(
            "SELECT id FROM incidents WHERE scope=? AND service=? AND closed IS NULL",
            (self.scope, name),
        ).fetchone()
        if not incident:
            raise ControlError("changed")
        db.execute(
            "INSERT INTO recovery_attempts VALUES(?,?,?,?,?)",
            (str(cmd.operation), incident[0], int(automatic), now, "running"),
        )

    def finish(self, db: sqlite3.Connection, result: Result, now: int) -> None:
        name = POLICY[result.action]
        db.execute(
            "UPDATE recovery_attempts SET outcome=? WHERE operation=?",
            (result.state, str(result.operation)),
        )
        if result.automatic and result.state != "done":
            self.pause(db, name, now, result.reason or "interrupted")
        _alert("automatic" if result.automatic else "trial", name, result.reason or result.state)
