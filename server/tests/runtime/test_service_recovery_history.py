"""Replay timed observations and command outcomes in an isolated recovery ledger."""

import sqlite3
from collections.abc import Iterator
from contextlib import closing
from dataclasses import dataclass
from pathlib import Path
from typing import Literal
from uuid import UUID, uuid4

import pytest
from autplay.application.service_control import (
    POLICY,
    RECOVER,
    SERVICES,
    Action,
    Command,
    ControlError,
    Overview,
    Plan,
    Reason,
    RecoveryRow,
    Result,
    Service,
    Status,
)
from autplay.runtime import service_recovery
from autplay.runtime.service_recovery import Recovery

_DAY = 86400
_SCOPE = "1" * 64
_GEN = "f" * 32
_OWNER = UUID(int=175)
_CONTAINERS: dict[str, str] = {name: str(i) * 64 for i, name in enumerate(SERVICES)}


def _view(
    *,
    jobs: int | None = 0,
    heartbeat: Literal["idle", "busy", "stale", "unknown"] = "idle",
    worker_reason: Reason | None = None,
    **states: Status,
) -> Overview:
    return Overview(
        services={name: states.get(name, "healthy") for name in SERVICES},
        plans={"restart_worker": Plan(revision="0" * 64, reason=worker_reason)},
        jobs=jobs,
        heartbeat=heartbeat,
    )


_FAIL = _view(api="unhealthy")
_OK = _view()


@dataclass
class _History:
    db: sqlite3.Connection
    monitor: Recovery
    permits: set[str]

    def observe(self, view: Overview, *times: int, generation: str | None = _GEN) -> None:
        failures: dict[str, str] = {
            name: generation
            for name in RECOVER
            if view.services[name] == "unhealthy" and generation
        }
        for now in times:
            self.monitor.observe(self.db, now, view, failures)

    def sustain(self, start: int, view: Overview) -> None:
        self.observe(view, start, start + 30, start + 60)

    def describe(self, now: int, view: Overview = _FAIL) -> Overview:
        return self.monitor.describe(self.db, view, now)

    def row(self, now: int, view: Overview = _FAIL, name: Service = "api") -> RecoveryRow:
        report = self.describe(now, view).recovery
        assert report is not None
        return report.rows[name]

    def command(self, now: int, action: Action, view: Overview) -> Command:
        plans = self.describe(now, view)
        cmd = Command(operation=uuid4(), action=action, revision=plans.plans[action].revision)
        self.monitor.validate(plans, cmd)
        return cmd

    def attempt(
        self,
        now: int,
        state: Literal["running", "done", "failed", "unconfirmed"] = "done",
        *,
        automatic: bool = False,
    ) -> UUID:
        command = self.command(now, "recover_api", _FAIL)
        self.monitor.admit(self.db, command, now, automatic)
        if automatic:
            owner = self.monitor.automatic_owner(self.db, "api", now, exclude=command.operation)
            assert owner == _OWNER
        if state != "running":
            self.monitor.finish(
                self.db,
                Result(
                    operation=command.operation,
                    action=command.action,
                    created=now,
                    state=state,
                    automatic=automatic,
                ),
                now,
            )
        return command.operation

    def enable(self) -> None:
        self.sustain(0, _FAIL)
        self.attempt(60)
        self.sustain(90, _OK)
        cmd = self.command(150, "enable_api", _OK)
        self.monitor.configure(self.db, cmd, _OWNER, 150, _OK)
        assert self.row(150, _OK).enabled


@pytest.fixture
def history(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Iterator[_History]:
    permits = {"api", "worker"}
    monkeypatch.setattr(service_recovery, "permitted_services", lambda _: frozenset(permits))
    with closing(sqlite3.connect(tmp_path / "history.sqlite3", isolation_level=None)) as db:
        yield _History(db, Recovery(_SCOPE, _CONTAINERS, db), permits)


def test_isolated_failures_fast_ticks_and_read_traffic_do_not_create_incidents(
    history: _History,
) -> None:
    h = history
    h.observe(_FAIL, 0)
    h.sustain(30, _OK)
    h.observe(_FAIL, 120, 121, 125, 145, 150)
    changes = h.db.total_changes
    for now in range(150, 226):
        assert h.describe(now).plans["recover_api"].reason == "monitor"
    assert h.db.total_changes == changes and h.row(225).incidents == 0
    h.observe(_FAIL, 226, 301)  # 76 seconds resets the run. A 75-second gap still counts.
    assert h.row(301).active_since is None
    h.observe(_FAIL, 331)
    assert h.row(331).active_since == 226 and h.row(331).incidents == 1
    assert h.describe(406).plans["recover_api"].reason is None
    for now in (407, 330):
        view = h.describe(now)
        assert view.recovery and view.recovery.stale
        assert view.plans["recover_api"].reason == "monitor"


def test_generation_requires_fresh_evidence_and_invalidates_the_prior_plan(
    history: _History,
) -> None:
    h = history
    h.observe(_FAIL, 0, 30, 60, generation=None)
    assert h.describe(60).plans["recover_api"].reason == "monitor"
    h.sustain(90, _FAIL)
    old = h.command(150, "recover_api", _FAIL)
    h.observe(_FAIL, 180, 210, generation="e" * 32)
    assert h.describe(210).plans["recover_api"].reason == "monitor"
    h.observe(_FAIL, 240, generation="e" * 32)
    assert h.row(240).incidents == 1
    assert h.describe(240).plans["recover_api"].reason is None
    with pytest.raises(ControlError, match="changed"):
        h.monitor.validate(h.describe(240), old)


def test_frequency_recurrence_duration_and_exact_rolling_window(history: _History) -> None:
    h = history
    h.sustain(0, _FAIL)
    h.attempt(60, "failed")
    h.sustain(90, _OK)  # 150 seconds
    second = 150 + _DAY
    h.sustain(second, _view(api="stopped"))
    h.sustain(second + 150, _OK)  # 210 seconds
    third = second + 210 + _DAY + 1
    h.sustain(third, _FAIL)
    h.attempt(third + 60)
    pending = h.row(third + 60)
    assert pending.active_since == third and pending.average_seconds == 180
    assert not pending.verified
    h.sustain(third + 120, _OK)  # 180 seconds
    window = 30 * _DAY
    row = h.row(window, _OK)
    assert (row.incidents, row.frequent, row.frequency, row.repeats) == (3, "unhealthy", 2, 1)
    assert row.average_seconds == 180 and row.active_since is None
    assert (row.manual, row.manual_ok, row.verified) == (2, 1, True)
    later = h.row(window + 1, _OK)
    assert (later.incidents, later.repeats, later.average_seconds) == (2, 0, 195)
    assert h.row(window + 61, _OK).manual == 1
    old = h.row(window + third + 181, _OK)
    assert not old.incidents and not old.manual and not old.verified
    assert old.frequent is None and old.average_seconds is None


def test_change_of_active_cause_preserves_the_original_incident(history: _History) -> None:
    history.sustain(0, _view(api="stopped"))
    history.sustain(90, _FAIL)
    row = history.row(150)
    assert (row.incidents, row.active_since, row.frequent, row.cause) == (
        1,
        0,
        "stopped",
        "unhealthy",
    )


@pytest.mark.parametrize("status", ["starting", "stopped", "blocked", "unavailable", "unknown"])
def test_other_failures_and_postgres_are_never_recovery_targets(
    history: _History, status: Status
) -> None:
    h = history
    h.enable()
    view = _view(api=status, postgres="unhealthy")
    h.sustain(180, view)
    assert h.row(240, view).cause == status
    assert h.row(240, view, "postgres").cause == "unhealthy"
    assert "postgres" not in POLICY.values()
    with pytest.raises(ControlError, match="changed"):
        h.command(240, "recover_api", view)
    assert not h.row(240, view).automatic


def test_missing_database_stale_heartbeat_and_worker_gate_have_distinct_reasons(
    history: _History,
) -> None:
    h = history
    missing = _view(jobs=None, heartbeat="stale")
    h.sustain(0, missing)
    assert h.row(60, missing, "postgres").cause == "database"
    assert h.row(60, missing, "worker").cause == "stale"
    h.sustain(90, _FAIL)
    assert (
        h.describe(150, _view(api="unhealthy", jobs=None)).plans["recover_api"].reason == "database"
    )
    for busy in (_view(api="unhealthy", jobs=1), _view(api="unhealthy", heartbeat="busy")):
        assert h.describe(150, busy).plans["recover_api"].reason == "busy"
    peer = _view(api="unhealthy", stream="starting")
    assert h.describe(150, peer).plans["recover_api"].reason == "dependency"
    gated = _view(worker="unhealthy", worker_reason="gate")
    h.sustain(180, gated)
    assert h.describe(240, gated).plans["recover_worker"].reason == "gate"


@pytest.mark.parametrize(("delay", "valid"), [(300, True), (301, False)])
def test_trial_requires_verified_recovery_within_five_minutes(
    history: _History, delay: int, valid: bool
) -> None:
    h = history
    h.sustain(0, _FAIL)
    h.attempt(60)
    h.sustain(delay, _OK)
    assert h.row(60 + delay, _OK).verified is valid
    assert h.describe(60 + delay, _OK).plans["enable_api"].reason == (None if valid else "trial")


def test_running_without_healthcheck_does_not_confirm_a_trial(history: _History) -> None:
    h = history
    h.sustain(0, _FAIL)
    h.attempt(60)
    h.observe(_view(api="running"), 90, 120)
    h.observe(_OK, 150)
    assert not h.row(150, _OK).verified
    h.observe(_OK, 180, 210)
    assert h.row(210, _OK).verified


@pytest.mark.parametrize("heartbeat", ["unknown", "stale"])
def test_heartbeat_blocks_recovery_only_for_a_registered_worker(
    history: _History, heartbeat: Literal["unknown", "stale"]
) -> None:
    view = _view(api="unhealthy", heartbeat=heartbeat)
    history.sustain(0, view)
    assert history.describe(60, view).plans["recover_api"].reason == "stale"
    subset = {name: _CONTAINERS[name] for name in ("postgres", "api")}
    reduced = _History(history.db, Recovery("2" * 64, subset, history.db), history.permits)
    reduced.sustain(0, view)
    report = reduced.describe(60, view)
    assert report.recovery and set(report.recovery.rows) == set(subset)
    assert report.plans["recover_api"].reason is None
    assert "recover_worker" not in report.plans


@pytest.mark.parametrize("stale", [False, True])
def test_owner_can_disable_even_without_new_samples_or_local_permission(
    history: _History, stale: bool
) -> None:
    h = history
    h.enable()
    disable = h.command(150, "disable_api", _OK)
    if stale:
        h.permits.clear()
    now = 300 if stale else 150
    h.monitor.configure(h.db, disable, _OWNER, now, _OK)
    with pytest.raises(ControlError, match="changed"):
        h.monitor.validate(h.describe(now, _OK), disable)
    h.permits.add("api")
    h.sustain(now + 30, _FAIL)
    row = h.row(now + 90)
    assert not row.enabled and not row.paused and not row.automatic
    with pytest.raises(ControlError, match="permit"):
        h.monitor.automatic_owner(h.db, "api", now + 90)


def test_clock_rollback_never_credits_an_attempt_or_confirmation_from_the_future(
    history: _History,
) -> None:
    h = history
    h.sustain(500, _FAIL)
    h.attempt(560)
    h.sustain(590, _OK)
    assert h.row(650, _OK).verified
    assert not h.row(620, _OK).verified
    h.sustain(100, _OK)
    row = h.row(160, _OK)
    assert not row.incidents and not row.manual and not row.verified
    assert h.describe(160, _OK).plans["enable_api"].reason == "trial"


def test_one_attempt_per_incident_half_hour_gap_and_two_per_rolling_day(history: _History) -> None:
    h = history
    h.enable()
    h.sustain(180, _FAIL)
    h.attempt(240, automatic=True)
    with pytest.raises(ControlError, match="limit"):
        h.monitor.automatic_owner(h.db, "api", 240 + 1800)
    h.sustain(270, _OK)
    row = h.row(330, _OK)
    assert row.reason == "limit" and row.waiting_until == 2040
    with pytest.raises(ControlError, match="limit"):
        h.monitor.automatic_owner(h.db, "api", 2039)
    h.sustain(1980, _FAIL)
    h.attempt(2040, automatic=True)
    h.sustain(2070, _OK)
    second = h.row(2130, _OK)
    assert (second.automatic, second.automatic_ok, second.waiting_until) == (2, 2, 240 + _DAY)
    with pytest.raises(ControlError, match="limit"):
        h.monitor.automatic_owner(h.db, "api", 239 + _DAY)
    assert h.monitor.automatic_owner(h.db, "api", 240 + _DAY) == _OWNER


@pytest.mark.parametrize("reason", ["failed", "unconfirmed", "unstable", "permit"])
def test_pause_revokes_prior_trial_and_requires_a_new_manual_success(
    history: _History, reason: str, caplog: pytest.LogCaptureFixture
) -> None:
    h = history
    h.enable()
    h.sustain(180, _FAIL)
    if reason == "permit":
        h.permits.clear()
        assert h.row(240).reason == "permit"
        h.observe(_FAIL, 270)
        h.permits.add("api")
    elif reason == "unstable":
        h.attempt(240, automatic=True)
        h.sustain(480, _FAIL)
        h.observe(_FAIL, 570)
    else:
        h.attempt(240, "failed" if reason == "failed" else "unconfirmed", automatic=True)
    row = h.row(570)
    assert row.paused and not row.enabled and not row.verified
    assert "event=paused service=api" in caplog.text
    assert str(_OWNER) not in caplog.text and _SCOPE not in caplog.text and _GEN not in caplog.text
    with pytest.raises(ControlError, match="permit"):
        h.monitor.automatic_owner(h.db, "api", 570)
    h.sustain(600, _OK)
    assert h.describe(660, _OK).plans["enable_api"].reason == "trial"
    h.sustain(690, _FAIL)
    h.attempt(750)
    h.sustain(780, _OK)
    assert h.describe(840, _OK).plans["enable_api"].reason is None


def test_reopen_keeps_history_and_budget_but_not_samples_or_authority_for_another_host(
    history: _History, tmp_path: Path
) -> None:
    history.enable()
    history.sustain(180, _FAIL)
    history.attempt(240, "running", automatic=True)
    history.db.close()
    with closing(sqlite3.connect(tmp_path / "history.sqlite3", isolation_level=None)) as db:
        h = _History(db, Recovery(_SCOPE, _CONTAINERS, db), history.permits)
        row = h.row(250)
        assert row.enabled and row.active_since == 180 and row.automatic == 1
        assert row.waiting_until == 2040 and row.reason == "monitor"
        assert h.describe(250).plans["recover_api"].reason == "monitor"
        h.observe(_FAIL, 421)
        row = h.row(421)
        assert row.paused and not row.enabled and not row.automatic_ok
        assert db.execute("SELECT outcome FROM recovery_attempts WHERE automatic=1").fetchall() == [
            ("unconfirmed",)
        ]
        other = _History(db, Recovery("2" * 64, _CONTAINERS, db), h.permits)
        isolated = other.row(421)
        assert not isolated.incidents and not isolated.automatic and not isolated.verified
        assert not isolated.enabled and not isolated.paused


def test_late_health_after_agent_outage_does_not_restore_enrollment(history: _History) -> None:
    history.enable()
    history.sustain(180, _FAIL)
    history.attempt(240, automatic=True)
    history.sustain(600, _OK)
    row = history.row(660, _OK)
    assert row.paused and not row.enabled and row.active_since is None
    assert row.paused_at == 600 and row.pause_reason == "unstable"


def test_failed_new_trial_supersedes_an_older_success(history: _History) -> None:
    history.enable()
    disable = history.command(155, "disable_api", _OK)
    history.monitor.configure(history.db, disable, _OWNER, 155, _OK)
    history.sustain(180, _FAIL)
    history.attempt(240, "failed")
    history.sustain(270, _OK)
    assert not history.row(330, _OK).verified
    assert history.describe(330, _OK).plans["enable_api"].reason == "trial"
