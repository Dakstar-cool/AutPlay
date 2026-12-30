"""Host control and local wire protocol with real SQLite, no service endpoints."""

import threading
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass, replace
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest.mock import Mock, call
from uuid import uuid4

import httpx2
import pytest
from autplay.adapters.postgresql.service_control import HostChecks, Worker
from autplay.application.service_control import (
    NORMAL,
    RESCUE,
    SERVICES,
    Action,
    Command,
    ControlError,
    LocalControl,
    Reply,
    Result,
)
from autplay.runtime import service_operator as runtime
from autplay.runtime.service_broker import Targets
from autplay.runtime.service_cleanup import Cleanup, CleanupError, CleanupPlan, CleanupResult
from autplay.runtime.service_docker import ServiceError
from autplay.runtime.service_gate import GATE_FILE, GateError
from autplay.runtime.service_operator import Operator
from pydantic import ValidationError

_IDS = {str(service): f"{i:064x}" for i, service in enumerate(SERVICES, 1)}
_GATE = (1, 2)
_TARGETS = Targets(instance=uuid4(), containers=_IDS)


class _Clock:
    now = 1_800_000_000.0

    def time(self) -> float:
        return self.now

    monotonic = time

    def sleep(self, seconds: float) -> None:
        self.now += seconds


@dataclass
class _Lab:
    normal: Operator
    rescue: Operator
    docker: Mock
    gate: Mock
    checks: Mock
    cleanup: Mock
    clock: _Clock
    threads: list[threading.Thread]

    def finish(self, operator: Operator, command: Command) -> Result:
        self.threads[-1].join(timeout=5)
        assert not self.threads[-1].is_alive()
        # A retry obtains the persisted result without launching another thread.
        count = len(self.threads)
        result = operator.submit(command)
        assert len(self.threads) == count and result.state != "running"
        return result

    def run(self, command: Command, *, rescue: bool = False) -> Result:
        operator = self.rescue if rescue else self.normal
        assert operator.submit(command).state == "running"
        return self.finish(operator, command)


@pytest.fixture
def lab(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> _Lab:
    checks = Mock(spec_set=HostChecks(_TARGETS.instance))
    checks.instance = _TARGETS.instance
    checks.check.return_value = uuid4()
    checks.active_owner.return_value = True
    checks.worker.return_value = Worker(uuid4(), True, False, 0, False)
    cleanup = Mock(spec_set=Cleanup)
    cleanup.preview.return_value = CleanupPlan(3, 12288, 7, "a" * 64)
    cleanup.apply.return_value = CleanupResult(2, 4096, 1)
    docker = Mock(
        spec_set=[
            "snapshot",
            "snapshot_with_gate",
            "start",
            "restart_worker",
            "reserve",
            "failures",
            "recovery",
        ]
    )
    docker.failures.return_value = {}
    docker.snapshot.return_value = dict.fromkeys(SERVICES, "healthy")
    docker.snapshot_with_gate.side_effect = lambda: (docker.snapshot(), True)
    gate = Mock()
    clock = _Clock()
    threads: list[threading.Thread] = []

    @contextmanager
    def barrier() -> Iterator[Callable[[], None]]:
        gate.acquire(GATE_FILE)
        try:
            yield lambda: docker.restart_worker(expected_gate=_GATE)
        finally:
            gate.release()

    def launch(**kwargs: Any) -> threading.Thread:
        thread = threading.Thread(**kwargs)
        threads.append(thread)
        return thread

    monkeypatch.setattr(runtime, "time", clock)
    monkeypatch.setattr(runtime, "threading", SimpleNamespace(Thread=launch))
    docker.reserve.side_effect = barrier
    monkeypatch.setattr(runtime, "Broker", Mock(return_value=docker))
    monkeypatch.setattr(runtime, "Cleanup", Mock(return_value=cleanup))
    normal = Operator(tmp_path, _TARGETS, checks)
    rescue = Operator(tmp_path, _TARGETS, checks, rescue=True)
    return _Lab(normal, rescue, docker, gate, checks, cleanup, clock, threads)


def _command(operator: Operator, action: Action = "restart_worker") -> Command:
    return Command(
        operation=uuid4(), action=action, revision=operator.overview().plans[action].revision
    )


def test_restart_requires_fresh_new_process_and_replays_across_reopen(
    lab: _Lab, tmp_path: Path
) -> None:
    command = _command(lab.normal)
    old: Worker = lab.checks.worker.return_value
    new = replace(old, process=uuid4())
    # Check under gate, check just before stop, then await the new process.
    lab.checks.worker.side_effect = [
        old,
        old,
        old,
        replace(new, fresh=False),
        ControlError("database"),
        new,
    ]
    lab.docker.restart_worker.side_effect = lab.gate.restart
    started = lab.clock.now
    result = lab.run(command)
    assert result.state == "done" and result.reason is None and not result.rescue
    assert lab.clock.now > started
    assert lab.gate.mock_calls == [
        call.acquire(GATE_FILE),
        call.restart(expected_gate=_GATE),
        call.release(),
    ]
    assert lab.checks.check.call_args_list == [call(command), call(command)]
    assert lab.cleanup.record.call_args_list == [call(ready=True, active_jobs=0)] * 2
    lab.checks.worker.side_effect = None
    reopened = Operator(tmp_path, _TARGETS, lab.checks)
    assert reopened.submit(command) == result
    assert reopened.overview(command.operation).selected == result
    with pytest.raises(ControlError, match="changed"):
        reopened.submit(command.model_copy(update={"revision": "b" * 64}))
    lab.docker.restart_worker.assert_called_once_with(expected_gate=_GATE)
    lab.docker.start.assert_not_called()


@pytest.mark.parametrize(
    ("change", "reason"),
    [
        ({"busy": True}, "busy"),
        ({"jobs": 1}, "busy"),
        ({"pending": True}, "busy"),
        ({"fresh": False}, "stale"),
        ({"process": uuid4()}, "changed"),
    ],
)
def test_restart_revalidates_approved_plan_under_gate(
    lab: _Lab, change: dict[str, object], reason: str
) -> None:
    command = _command(lab.normal)
    lab.checks.worker.return_value = replace(lab.checks.worker.return_value, **change)
    result = lab.run(command)
    assert (result.state, result.reason) == ("failed", reason)
    lab.docker.restart_worker.assert_not_called()
    lab.gate.release.assert_called_once_with()


@pytest.mark.parametrize("failure", ["gate", "owner", "worker", "changed", "busy"])
def test_late_failure_before_restart_leaves_worker_untouched(lab: _Lab, failure: str) -> None:
    command = _command(lab.normal)
    old: Worker = lab.checks.worker.return_value
    if failure == "gate":
        lab.gate.acquire.side_effect = GateError("busy")
    elif failure == "owner":
        lab.checks.check.side_effect = [None, ControlError("forbidden")]
    elif failure == "worker":
        lab.checks.worker.side_effect = [old, ControlError("database")]
    elif failure == "changed":
        lab.checks.worker.side_effect = [old, replace(old, process=uuid4())]
    else:
        lab.checks.worker.side_effect = [old, replace(old, pending=True)]
    result = lab.run(command)
    assert result.state == "failed"
    assert result.reason == {"gate": "busy", "owner": "forbidden", "worker": "database"}.get(
        failure, failure
    )
    lab.docker.restart_worker.assert_not_called()
    lab.docker.start.assert_not_called()


@pytest.mark.parametrize("reason", ["heartbeat", "timeout", "unavailable", "interrupted"])
def test_restart_without_proof_is_never_retried(lab: _Lab, reason: str) -> None:
    command = _command(lab.normal)
    lab.cleanup.record.side_effect = CleanupError("unavailable")
    if reason == "interrupted":
        lab.docker.restart_worker.side_effect = ConnectionError("private message")
    elif reason == "timeout":
        lab.docker.restart_worker.side_effect = ServiceError("timeout")
    elif reason == "unavailable":
        lab.docker.restart_worker.side_effect = ServiceError("unavailable")
    result = lab.run(command)
    assert (result.state, result.reason) == ("unconfirmed", reason)
    assert "private message" not in result.model_dump_json()
    lab.clock.sleep(300)
    assert lab.normal.submit(command) == result
    lab.docker.restart_worker.assert_called_once_with(expected_gate=_GATE)
    lab.docker.start.assert_not_called()


def test_missing_worker_barrier_blocks_both_preview_and_restart(lab: _Lab) -> None:
    command = _command(lab.normal)
    lab.docker.snapshot_with_gate.side_effect = lambda: (lab.docker.snapshot(), False)
    assert lab.normal.overview().plans["restart_worker"].reason == "gate"
    result = lab.run(command)
    assert (result.state, result.reason) == ("failed", "gate")
    lab.docker.restart_worker.assert_not_called()


def test_interrupted_handoff_keeps_tombstone_after_reopen(
    lab: _Lab, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    command = _command(lab.normal)
    thread = Mock()
    with monkeypatch.context() as patch:
        patch.setattr(runtime, "threading", SimpleNamespace(Thread=thread))
        assert lab.normal.submit(command).state == "running"
        # Simulate the exit of a process between committing admission and running
        # the worker. SQLite releases the connection lock, while the row survives.
        thread.call_args.kwargs["args"][-1].close()
    lab.clock.sleep(100)
    lab.docker.snapshot.return_value["api"] = "stopped"
    with pytest.raises(ControlError, match="busy"):
        lab.rescue.submit(_command(lab.rescue, "start_api"))
    lab.docker.start.assert_not_called()
    lab.clock.sleep(200)
    reopened = Operator(tmp_path, _TARGETS, lab.checks)
    previous = reopened.submit(command)
    assert (previous.state, previous.reason) == ("unconfirmed", "interrupted")
    assert reopened.overview(command.operation).selected == previous
    lab.docker.restart_worker.assert_not_called()
    assert not lab.threads


def test_denied_authorization_creates_no_ledger_entry(lab: _Lab) -> None:
    command = _command(lab.normal)
    lab.checks.check.side_effect = ControlError("forbidden")
    with pytest.raises(ControlError, match="forbidden"):
        lab.normal.submit(command)
    assert lab.normal.overview(command.operation).selected is None
    assert not lab.threads
    lab.docker.restart_worker.assert_not_called()


def test_only_one_operator_runs_even_with_independent_normal_and_rescue_connections(
    lab: _Lab,
) -> None:
    lab.docker.snapshot.return_value["api"] = "stopped"
    command = _command(lab.normal)
    rescue = _command(lab.rescue, "start_api")
    entered, leave = threading.Event(), threading.Event()

    def pause(*, expected_gate: tuple[int, int]) -> None:
        assert expected_gate == _GATE
        entered.set()
        assert leave.wait(timeout=5)
        lab.checks.worker.return_value = Worker(uuid4(), True, False, 0, False)

    lab.docker.restart_worker.side_effect = pause
    running = lab.normal.submit(command)
    try:
        assert entered.wait(timeout=5)
        assert lab.normal.submit(command) == running
        assert lab.rescue.overview(command.operation).selected == running
        with pytest.raises(ControlError, match="busy"):
            lab.rescue.submit(rescue)
        assert lab.rescue.overview(rescue.operation).selected is None
    finally:
        leave.set()
    assert lab.finish(lab.normal, command).state == "done"
    lab.docker.start.assert_not_called()
    assert len(lab.threads) == 1


def test_shared_rate_limit_and_different_operation_identity(lab: _Lab) -> None:
    lab.docker.snapshot.return_value["api"] = "stopped"
    lab.docker.start.side_effect = lambda name: lab.docker.snapshot.return_value.update(
        {name: "healthy"}
    )
    first = _command(lab.normal, "start_api")
    assert lab.run(first).state == "done"
    with pytest.raises(ControlError, match="changed"):
        lab.rescue.submit(first)
    with pytest.raises(ControlError, match="cooldown"):
        lab.normal.submit(_command(lab.normal, "cleanup"))
    lab.clock.sleep(60)
    lab.docker.snapshot.return_value["api"] = "stopped"
    repeat = _command(lab.rescue, "start_api")
    with pytest.raises(ControlError, match="cooldown"):
        lab.rescue.submit(repeat)
    lab.clock.sleep(60)
    result = lab.run(repeat, rescue=True)
    assert result.state == "done" and result.rescue
    assert lab.docker.start.call_args_list == [call("api"), call("api")]
    assert lab.rescue.overview().recent[0] == result


def test_rescue_can_start_stopped_database_without_database_or_owner_authorization(
    lab: _Lab,
) -> None:
    lab.docker.snapshot.return_value.update(postgres="stopped", worker="stopped")
    lab.checks.worker.side_effect = ControlError("database")
    assert set(lab.normal.overview().plans) == set(NORMAL)
    lab.checks.worker.reset_mock()
    preview = lab.rescue.overview()
    assert set(preview.plans) == set(RESCUE)
    assert preview.plans["start_worker"].reason == "dependency"
    assert preview.plans["start_postgres"].reason is None
    start = _command(lab.rescue, "start_postgres")
    with pytest.raises(ControlError, match="forbidden"):
        lab.normal.submit(start)
    lab.docker.start.side_effect = lambda name: lab.docker.snapshot.return_value.update(
        {name: "healthy"}
    )
    result = lab.run(start, rescue=True)
    assert result.rescue and result.state == "done"
    lab.docker.start.assert_called_once_with("postgres")
    lab.checks.check.assert_not_called()
    lab.checks.worker.assert_not_called()


def test_confirmed_cleanup_only_and_measured_result(lab: _Lab) -> None:
    plan = lab.normal.overview().plans["cleanup"]
    assert (plan.count, plan.size, plan.oldest) == (3, 12288, 7)
    command = _command(lab.normal, "cleanup")
    with pytest.raises(ControlError, match="forbidden"):
        lab.rescue.submit(command)
    result = lab.run(command)
    assert result.state == "done"
    assert (result.removed, result.freed, result.skipped) == (2, 4096, 1)
    lab.cleanup.apply.assert_called_once_with(plan.revision)
    lab.docker.start.assert_not_called()
    lab.docker.restart_worker.assert_not_called()


@pytest.mark.parametrize("reason", ["empty", "unsafe", "changed", "forbidden"])
def test_cleanup_rechecks_owner_and_snapshot(lab: _Lab, reason: str) -> None:
    command = _command(lab.normal, "cleanup")
    if reason == "forbidden":
        lab.checks.check.side_effect = [None, ControlError("forbidden")]
    elif reason == "unsafe":
        lab.cleanup.preview.side_effect = CleanupError("unsafe")
    elif reason == "empty":
        lab.cleanup.preview.return_value = CleanupPlan(0, 0, 0, "0" * 64)
    else:
        lab.cleanup.preview.return_value = CleanupPlan(3, 12288, 7, "b" * 64)
    result = lab.run(command)
    assert (result.state, result.reason) == ("failed", reason)
    lab.cleanup.apply.assert_not_called()


def test_lost_reply_is_resolved_by_read_only_lookup(
    lab: _Lab, monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    command = _command(lab.normal, "cleanup")
    instance, socket = uuid4(), tmp_path / "local.sock"
    methods = []

    def handle(request: httpx2.Request) -> httpx2.Response:
        methods.append(request.method)
        assert request.url.path == f"/v1/{instance}"
        if request.method == "POST":
            assert Command.model_validate_json(request.content) == command
            lab.run(command)
            raise httpx2.ReadError("reply lost", request=request)
        assert request.url.params["operation"] == str(command.operation)
        state = lab.normal.overview(command.operation)
        return httpx2.Response(200, content=state.model_dump_json())

    transport = Mock(side_effect=lambda **kw: httpx2.MockTransport(handle))
    monkeypatch.setattr(httpx2, "HTTPTransport", transport)
    client = LocalControl(socket, instance)
    with pytest.raises(ControlError, match="unavailable"):
        client.submit(command)
    result = client.overview(command.operation).selected
    assert result and result.state == "done"
    assert methods == ["POST", "GET"]
    assert transport.call_args_list == [call(uds=str(socket), trust_env=False, retries=0)] * 2
    lab.cleanup.apply.assert_called_once()


def test_local_control_rejects_mismatched_results_and_command_extensions(
    lab: _Lab, monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    command = _command(lab.normal, "cleanup")
    with pytest.raises(ValidationError):
        Command.model_validate({**command.model_dump(), "path": str(tmp_path)})
    wrong = Result(operation=uuid4(), action="cleanup", created=0, state="done")
    overview = lab.normal.overview().model_copy(update={"selected": wrong})

    def handle(request: httpx2.Request) -> httpx2.Response:
        reply = overview if request.method == "GET" else Reply(result=wrong)
        return httpx2.Response(200, content=reply.model_dump_json())

    monkeypatch.setattr(httpx2, "HTTPTransport", lambda **kw: httpx2.MockTransport(handle))
    client = LocalControl(tmp_path / "local.sock", uuid4())
    with pytest.raises(ControlError, match="unavailable"):
        client.submit(command)
    with pytest.raises(ControlError, match="unavailable"):
        client.overview(command.operation)


def test_verified_cluster_and_instance_are_required_in_rescue(lab: _Lab) -> None:
    lab.docker.snapshot.return_value.update(postgres="blocked", api="stopped", admin="stopped")
    assert lab.rescue.overview().plans["start_postgres"].reason == "cluster"
    result = lab.run(_command(lab.rescue, "start_postgres"), rescue=True)
    assert result.reason == "cluster" and result.state == "failed"
    lab.docker.snapshot.return_value["postgres"] = "healthy"
    lab.checks.worker.side_effect = ControlError("database")
    assert lab.rescue.overview().plans["start_admin"].reason == "database"
    assert lab.rescue.overview().plans["start_api"].reason == "database"
    lab.docker.start.assert_not_called()


def test_broker_outage_keeps_history_available(lab: _Lab) -> None:
    result = lab.run(_command(lab.normal, "cleanup"))
    lab.docker.snapshot.side_effect = ServiceError("unavailable")
    overview = lab.rescue.overview(result.operation)
    assert overview.selected == result
    assert set(overview.services.values()) == {"unavailable"}
    assert all(plan.reason for plan in overview.plans.values())
