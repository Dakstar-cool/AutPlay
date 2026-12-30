"""Drive the real SQLite-backed operator through observations, owner actions and recovery."""

import threading
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass, replace
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, call
from uuid import uuid4

import pytest
from autplay.application.service_control import (
    Action,
    ControlError,
    RecoveryRow,
    Result,
    Service,
    Status,
)
from autplay.runtime import service_operator, service_recovery
from autplay.runtime.service_docker import ServiceError
from autplay.runtime.service_operator import Operator

from .test_service_operator import _TARGETS, _command, _Lab
from .test_service_operator import lab as lab

_FIRST = "a" * 32
_SECOND = "b" * 32


@dataclass
class _Monitor:
    host: _Lab
    permits: set[str]
    dispatch: Mock

    @property
    def now(self) -> int:
        return int(self.host.clock.time())

    def row(self, service: Service = "stream") -> RecoveryRow:
        report = self.host.normal.overview().recovery
        assert report is not None
        return report.rows[service]

    def set_state(
        self,
        status: Status,
        generation: str | None = None,
        *,
        service: Service = "stream",
    ) -> None:
        self.host.docker.snapshot.return_value[service] = status
        failures = self.host.docker.failures.return_value
        if generation:
            failures[service] = generation
        else:
            failures.pop(service, None)

    def scan(self, delay: int = 30) -> Result | None:
        self.host.clock.sleep(delay)
        count = len(self.host.threads)
        admitted = self.host.normal.scan()
        if admitted is None:
            assert len(self.host.threads) == count
            return None
        assert admitted.automatic and admitted.state == "running"
        assert len(self.host.threads) == count + 1
        thread = self.host.threads[-1]
        thread.join(timeout=5)
        assert not thread.is_alive()
        finished = self.host.normal.overview(admitted.operation).selected
        assert finished and finished.state != "running" and finished.automatic
        return finished

    def observe(self, *delays: int) -> None:
        for delay in delays:
            assert self.scan(delay) is None

    def owner(self, action: Action) -> Result:
        return self.host.run(_command(self.host.normal, action))

    def trial(self) -> None:
        self.set_state("unhealthy", _FIRST)
        self.observe(0, 30, 30)
        assert self.owner("recover_stream").state == "done"
        self.observe(30, 30, 30)
        assert self.row().verified

    def enable(self) -> None:
        self.trial()
        self.permits.add("stream")
        assert self.owner("enable_stream").state == "done"
        assert self.row().enabled

    def automatic(self) -> Result:
        self.set_state("unhealthy", _SECOND)
        self.observe(30, 30)
        result = self.scan()
        assert result is not None and result.action == "recover_stream"
        return result


@pytest.fixture
def monitor(lab: _Lab, monkeypatch: pytest.MonkeyPatch) -> _Monitor:
    runtime = _Monitor(lab, set(), Mock())

    def permitted(containers: dict[str, str]) -> frozenset[str]:
        assert containers == _TARGETS.containers
        return frozenset(runtime.permits)

    @contextmanager
    def recovery(
        service: Service, generation: str, *, automatic: bool
    ) -> Iterator[Callable[[], None]]:
        def execute() -> None:
            if lab.docker.failures.return_value.get(service) != generation:
                raise ServiceError("changed")
            runtime.dispatch(service, generation, automatic=automatic)
            runtime.set_state("healthy", service=service)

        yield execute

    lab.docker.recovery.side_effect = recovery
    monkeypatch.setattr(service_recovery, "permitted_services", permitted)
    return runtime


def test_only_scans_of_one_generation_create_a_recommendation(monitor: _Monitor) -> None:
    agent = monitor.host.normal
    monitor.set_state("unhealthy", _FIRST)
    for _ in range(4):
        assert agent.overview().plans["recover_stream"].reason == "monitor"
        monitor.host.clock.sleep(30)
    assert monitor.row().incidents == 0
    monitor.observe(0, 0, 0, 29)
    monitor.set_state("unhealthy", _SECOND)
    monitor.observe(30, 30)
    assert monitor.row().active_since is None
    # A missing scan beyond the grace period starts the sample window over.
    monitor.observe(76, 30)
    assert agent.overview().plans["recover_stream"].reason == "monitor"
    monitor.observe(30)
    row = monitor.row()
    assert row.incidents == row.frequency == 1 and row.frequent == row.cause == "unhealthy"
    assert row.active_since == monitor.now - 60
    assert agent.overview().plans["recover_stream"].reason is None
    assert agent.overview().plans["enable_stream"].reason == "trial"
    monitor.host.clock.sleep(76)
    assert agent.overview().plans["recover_stream"].reason == "monitor"
    assert monitor.row().incidents == 1
    assert not monitor.host.threads
    monitor.dispatch.assert_not_called()


def test_manual_trial_has_to_stabilize_and_get_a_local_permit(monitor: _Monitor) -> None:
    agent = monitor.host.normal
    opened = monitor.now
    monitor.set_state("unhealthy", _FIRST)
    monitor.observe(0, 30, 30)
    result = monitor.owner("recover_stream")
    assert result.state == "done" and not result.automatic
    monitor.dispatch.assert_called_once_with("stream", _FIRST, automatic=False)
    assert monitor.row().manual == monitor.row().manual_ok == 1
    monitor.observe(30, 30)
    assert not monitor.row().verified and agent.overview().plans["enable_stream"].reason == "trial"
    monitor.observe(30)
    row = monitor.row()
    assert row.verified and row.average_seconds == monitor.now - opened and row.active_since is None
    assert not row.permitted and agent.overview().plans["enable_stream"].reason == "permit"
    monitor.permits.add("stream")
    assert agent.overview().plans["enable_stream"].reason is None
    assert not monitor.row().enabled
    assert monitor.owner("enable_stream").state == "done"
    assert monitor.row().enabled and not monitor.row("api").enabled
    assert monitor.host.rescue.overview().recovery is None
    with pytest.raises(ControlError, match="forbidden"):
        monitor.host.rescue.submit(_command(agent, "recover_stream"))
    with pytest.raises(ControlError, match="forbidden"):
        monitor.host.rescue.scan()


def test_three_fast_readings_and_late_stability_cannot_enable_automatic_recovery(
    monitor: _Monitor,
) -> None:
    monitor.permits.add("stream")
    monitor.set_state("unhealthy", _FIRST)
    monitor.observe(0, 29, 30)
    assert monitor.row().active_since is None
    monitor.observe(30)
    result = monitor.owner("recover_stream")
    assert result.state == "done"
    monitor.observe(241, 30, 30)
    assert monitor.now > result.created + 300
    assert monitor.row().active_since is None and not monitor.row().verified
    assert monitor.host.normal.overview().plans["enable_stream"].reason == "trial"


def test_manual_retry_is_rate_limited_even_after_a_confirmed_failure(monitor: _Monitor) -> None:
    monitor.set_state("unhealthy", _FIRST)
    monitor.observe(0, 30, 30)
    monitor.dispatch.side_effect = ServiceError("unhealthy")
    failed = monitor.owner("recover_stream")
    assert failed.state == "failed"
    monitor.observe(30, 30, 29)
    command = _command(monitor.host.normal, "recover_stream")
    with pytest.raises(ControlError, match="cooldown"):
        monitor.host.normal.submit(command)
    assert monitor.host.normal.overview(command.operation).selected is None
    assert monitor.row().manual == 1
    monitor.dispatch.side_effect = None
    monitor.host.clock.sleep(1)
    assert monitor.host.run(command).state == "done"
    assert monitor.row().manual == 2 and monitor.row().manual_ok == 1


def test_changed_process_invalidates_a_signed_preview_even_during_one_incident(
    monitor: _Monitor,
) -> None:
    monitor.set_state("unhealthy", _FIRST)
    monitor.observe(0, 30, 30)
    old = _command(monitor.host.normal, "recover_stream")
    monitor.set_state("unhealthy", _SECOND)
    monitor.observe(30, 30, 30)
    assert monitor.row().incidents == 1
    assert monitor.host.normal.overview().plans["recover_stream"].revision != old.revision
    result = monitor.host.run(old)
    assert (result.state, result.reason) == ("failed", "changed")
    monitor.dispatch.assert_not_called()


def test_agent_restart_retains_opt_in_but_requires_new_observations(
    monitor: _Monitor,
    tmp_path: Path,
) -> None:
    monitor.enable()
    host = monitor.host
    monitor.set_state("unhealthy", _SECOND)
    monitor.observe(30, 30)
    host.normal = Operator(tmp_path, _TARGETS, host.checks)
    assert monitor.row().enabled
    monitor.observe(30, 30)
    result = monitor.scan()
    assert result and result.state == "done" and result.reason is None
    host.checks.active_owner.assert_called_with(host.checks.check.return_value)
    assert monitor.dispatch.call_args_list == [
        call("stream", _FIRST, automatic=False),
        call("stream", _SECOND, automatic=True),
    ]
    monitor.observe(30, 30, 30)
    row = monitor.row()
    assert row.incidents == 2 and row.repeats == 1 and row.automatic == row.automatic_ok == 1
    assert row.active_since is None and row.enabled
    assert host.normal.overview(result.operation).selected == result


@pytest.mark.parametrize("reason", ["timeout", "unhealthy"])
def test_automatic_failure_pauses_and_requires_another_successful_trial(
    monitor: _Monitor,
    reason: str,
) -> None:
    monitor.enable()
    monitor.dispatch.side_effect = ServiceError("timeout" if reason == "timeout" else "unhealthy")
    result = monitor.automatic()
    assert result.state == ("unconfirmed" if reason == "timeout" else "failed")
    assert result.reason == reason
    row = monitor.row()
    assert row.automatic == 1 and row.automatic_ok == 0
    assert row.paused and not row.enabled and not row.verified
    assert monitor.host.normal.overview().plans["enable_stream"].reason == "trial"
    monitor.observe(30, 30, 30)
    assert monitor.dispatch.call_count == 2
    monitor.dispatch.side_effect = None
    assert monitor.owner("recover_stream").state == "done"
    monitor.observe(30, 30, 30)
    assert monitor.row().verified and not monitor.row().enabled
    assert monitor.owner("enable_stream").state == "done"
    assert monitor.row().enabled and not monitor.row().paused


def test_no_second_attempt_for_an_incident_without_stable_recovery(monitor: _Monitor) -> None:
    monitor.enable()
    assert monitor.automatic().state == "done"
    # The immediate health check passed, but the service fails before the
    # independent monitor confirms three healthy readings.
    monitor.set_state("unhealthy", "c" * 32)
    monitor.observe(30, 30, 30, 60, 60, 60, 60)
    assert monitor.row().paused and monitor.row().automatic == 1
    monitor.observe(1800, 30, 30)
    assert monitor.dispatch.call_count == 2


def test_owner_is_checked_again_inside_the_reserved_recovery(monitor: _Monitor) -> None:
    monitor.enable()
    # Revocation occurs between automatic admission and the final preflight.
    host = monitor.host
    host.docker.recovery.reset_mock()
    host.checks.active_owner.side_effect = lambda owner: not host.docker.recovery.called
    result = monitor.automatic()
    assert (result.state, result.reason) == ("failed", "forbidden")
    assert monitor.row().paused
    monitor.dispatch.assert_called_once_with("stream", _FIRST, automatic=False)


def test_health_must_still_hold_on_the_second_post_restart_check(monitor: _Monitor) -> None:
    monitor.enable()
    snapshot = monitor.host.docker.snapshot
    readings: list[int] = []

    def report() -> dict[str, str]:
        readings.append(monitor.now)
        return {**snapshot.return_value, "stream": "healthy" if len(readings) == 1 else "unhealthy"}

    def after_restart(service: str, generation: str, *, automatic: bool) -> None:
        assert (service, generation, automatic) == ("stream", _SECOND, True)
        snapshot.side_effect = report

    monitor.dispatch.side_effect = after_restart
    result = monitor.automatic()
    assert result.state == "unconfirmed" and result.reason == "unconfirmed"
    assert readings[1] - readings[0] >= 1
    assert monitor.row().paused and monitor.row().automatic_ok == 0


def test_automatic_limits_are_per_service_and_persist_for_a_rolling_day(
    monitor: _Monitor,
) -> None:
    monitor.enable()
    first = monitor.automatic()
    assert first.state == "done"
    for marker, allowed_at in (("c", first.created + 1800), ("d", first.created + 86400)):
        monitor.observe(30, 30, 30)
        assert monitor.row().waiting_until == allowed_at
        monitor.set_state("unhealthy", marker * 32)
        monitor.observe(allowed_at - monitor.now - 61, 30, 30)
        assert monitor.now == allowed_at - 1
        assert monitor.row().reason == "limit"
        admitted = monitor.scan(1)
        assert admitted and admitted.state == "done" and admitted.created == allowed_at
    assert monitor.row().automatic == monitor.row().automatic_ok == 3
    assert monitor.row("api").waiting_until is None


@pytest.mark.parametrize("interlock", ["owner", "permit", "disable"])
def test_switches_prevent_automatic_actions_without_silent_reenrollment(
    monitor: _Monitor,
    interlock: str,
) -> None:
    monitor.enable()
    monitor.observe(30)
    if interlock == "disable":
        assert monitor.owner("disable_stream").state == "done"
    elif interlock == "owner":
        monitor.host.checks.active_owner.return_value = False
    else:
        monitor.permits.clear()
    monitor.set_state("unhealthy", _SECOND)
    monitor.observe(30, 30, 30)
    assert not monitor.row().enabled
    assert monitor.row().paused == (interlock != "disable")
    monitor.host.checks.active_owner.return_value = True
    monitor.permits.add("stream")
    monitor.observe(30, 30, 30)
    assert not monitor.row().enabled
    monitor.dispatch.assert_called_once_with("stream", _FIRST, automatic=False)


def test_admission_survives_agent_crash_and_is_not_replayed(
    monitor: _Monitor,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monitor.enable()
    host = monitor.host
    monitor.set_state("unhealthy", _SECOND)
    monitor.observe(30, 30)
    host.clock.sleep(30)
    thread = Mock()
    with monkeypatch.context() as patch:
        patch.setattr(service_operator, "threading", SimpleNamespace(Thread=thread))
        admitted = host.normal.scan()
        assert admitted and admitted.automatic and admitted.state == "running"
        # Simulate the OS releasing the SQLite lock when the process exits.
        thread.call_args.kwargs["args"][-1].close()
    host.normal = Operator(tmp_path, _TARGETS, host.checks)
    monitor.observe(181, 30, 30)
    result = host.normal.overview(admitted.operation).selected
    assert result and result.state == "unconfirmed" and result.reason == "interrupted"
    assert monitor.row().paused and not monitor.row().enabled
    assert monitor.row().automatic == 1 and monitor.row().automatic_ok == 0
    monitor.dispatch.assert_called_once_with("stream", _FIRST, automatic=False)


@pytest.mark.parametrize(
    "cause", ["missing", "offline", "stale", "jobs", "dependency", "database", "stopped"]
)
def test_recovery_requires_an_isolated_unhealthy_process_and_idle_node(
    monitor: _Monitor,
    cause: str,
) -> None:
    monitor.enable()
    monitor.set_state("unhealthy", _SECOND)
    if cause == "missing":
        monitor.set_state("unhealthy")
    elif cause == "offline":
        monitor.host.docker.failures.side_effect = ServiceError("unavailable")
    elif cause == "stale":
        checks = monitor.host.checks
        checks.worker.return_value = replace(checks.worker.return_value, fresh=False)
    elif cause == "jobs":
        checks = monitor.host.checks
        checks.worker.return_value = replace(checks.worker.return_value, jobs=1)
    elif cause == "dependency":
        monitor.set_state("unhealthy", "c" * 32, service="api")
    elif cause == "database":
        monitor.set_state("unhealthy", service="postgres")
    else:
        monitor.set_state("stopped")
    monitor.observe(30, 30, 30, 30)
    assert monitor.host.normal.overview().plans["recover_stream"].reason is not None
    monitor.dispatch.assert_called_once_with("stream", _FIRST, automatic=False)
    monitor.host.docker.start.assert_not_called()


def test_worker_recovery_requires_a_new_heartbeat(monitor: _Monitor) -> None:
    host = monitor.host
    monitor.set_state("unhealthy", _FIRST, service="worker")
    monitor.observe(0, 30, 30)
    result = monitor.owner("recover_worker")
    assert result.state == "unconfirmed" and result.reason == "heartbeat"
    assert not monitor.row("worker").verified
    host.clock.sleep(90)
    monitor.set_state("unhealthy", _SECOND, service="worker")
    monitor.observe(0, 30, 30)
    monitor.dispatch.side_effect = lambda *args, **kwargs: setattr(
        host.checks.worker,
        "return_value",
        replace(host.checks.worker.return_value, process=uuid4()),
    )
    assert monitor.owner("recover_worker").state == "done"
    monitor.observe(30, 30, 30)
    assert monitor.row("worker").verified


def test_owner_demotion_during_cooldown_revokes_future_admission(monitor: _Monitor) -> None:
    monitor.enable()
    assert monitor.automatic().state == "done"
    assert monitor.row().waiting_until
    monitor.host.checks.active_owner.return_value = False
    monitor.observe(30)
    assert monitor.row().paused and not monitor.row().enabled
    monitor.host.checks.active_owner.return_value = True
    monitor.observe(30, 30, 30)
    assert not monitor.row().enabled


def test_common_outage_requires_three_new_isolated_samples(monitor: _Monitor) -> None:
    monitor.enable()
    monitor.set_state("unhealthy", _SECOND)
    monitor.set_state("unhealthy", "c" * 32, service="api")
    monitor.observe(30, 30, 30)
    monitor.set_state("healthy", service="api")
    monitor.observe(30, 30)
    assert monitor.row().reason == "monitor"
    restored = monitor.scan()
    assert restored and restored.state == "done" and restored.automatic


def test_monitor_scan_failure_forgets_samples_and_recovers_without_private_log_data(
    monitor: _Monitor, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    agent = monitor.host.normal
    monitor.set_state("unhealthy", _FIRST)
    monitor.observe(0, 30)
    assert agent.recovery.samples
    stop = threading.Event()
    real = agent.scan
    turns: list[int] = []

    def observe() -> Result | None:
        turns.append(1)
        if len(turns) == 1:
            raise OSError("private failure data")
        return real()

    def advance(seconds: float) -> bool:
        assert seconds == 30
        monitor.host.clock.sleep(seconds)
        if len(turns) >= 2:
            stop.set()
        return stop.is_set()

    monkeypatch.setattr(agent, "scan", observe)
    monkeypatch.setattr(stop, "wait", advance)
    agent.monitor(stop)
    assert len(turns) == 2
    assert agent.recovery.samples["stream"].count == 1
    assert agent.overview().plans["recover_stream"].reason == "monitor"
    assert "event=scan_failed" in caplog.text and "private failure data" not in caplog.text
    monitor.dispatch.assert_not_called()


def test_shutdown_while_waiting_for_checks_cannot_admit_an_automatic_restart(
    monitor: _Monitor,
) -> None:
    monitor.enable()
    host = monitor.host
    stop = threading.Event()
    stop.set()
    host.normal.monitor(stop)
    monitor.set_state("unhealthy", _SECOND)
    monitor.observe(30, 30, 30)
    assert not monitor.row().automatic
    monitor.dispatch.assert_called_once_with("stream", _FIRST, automatic=False)
