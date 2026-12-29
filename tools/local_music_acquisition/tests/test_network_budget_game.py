from __future__ import annotations

import os
import sqlite3
from contextlib import closing
from datetime import datetime
from types import SimpleNamespace
from uuid import uuid4

import pytest

from local_music_acquisition import network_budget as budget
from local_music_acquisition.admin_agent import AcquisitionAgent
from local_music_acquisition.queue_store import read_json, write_json


@pytest.fixture
def spool(tmp_path, monkeypatch):
    for key in list(os.environ):
        if key.startswith("ACQUISITION_"):
            monkeypatch.delenv(key)
    state = tmp_path.resolve() / "limits"
    control = tmp_path.resolve() / "control"
    for folder in ("requests", "playlists", "status"):
        (control / folder).mkdir(parents=True)
    path = control / "requests" / "network-game.request"
    launcher = tmp_path / "launcher"
    launcher.touch()
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    monkeypatch.setenv(budget.ENV, str(state))
    args = control, tmp_path / "queues", tmp_path / "music", launcher
    worker = AcquisitionAgent(*args)
    stamp = datetime.fromisoformat("2026-12-29T04:59:58+00:00").timestamp()
    clock = SimpleNamespace(seconds=0.0)
    monkeypatch.setattr(
        budget,
        "time",
        SimpleNamespace(
            monotonic_ns=lambda: int(clock.seconds * 1_000_000_000),
            time=lambda: stamp + clock.seconds,
        ),
    )
    monkeypatch.setattr(
        "local_music_acquisition.admin_agent.time.time", lambda: stamp + clock.seconds
    )

    def send(**changes):
        request = dict(
            version=1, operation_id=str(uuid4()), issued_at=int(stamp + clock.seconds), minutes=60
        )
        request.update(changes)
        write_json(path, request)
        return request

    def tick(agent=worker):
        agent.tick()
        return read_json(control / "agent.json").get("network_game")

    return SimpleNamespace(
        state=state,
        worker=worker,
        path=path,
        send=send,
        tick=tick,
        restart=lambda: AcquisitionAgent(*args),
        clock=clock,
        stamp=int(stamp),
    )


def test_game_time_includes_delivery_delay_and_preserves_across_day_boundary(spool):
    budget.initialize_home(spool.state)
    assert spool.tick() == {
        "version": 1,
        "base_kib_s": 2048,
        "remaining_ms": 0,
        "operation_id": None,
        "result": None,
    }
    request = spool.send(minutes=1440)
    spool.clock.seconds = 1.5
    status = spool.tick()
    assert status["operation_id"] == request["operation_id"] and status["result"] == "applied"
    assert status["remaining_ms"] == 86_398_500
    assert not spool.path.exists()
    assert budget.configure(spool.state)["effective_kib_s"] == 512
    spool.clock.seconds = 10
    status = spool.tick(spool.restart())
    assert status["base_kib_s"] == 1024 and status["remaining_ms"] == 86_390_000
    assert status["operation_id"] == request["operation_id"]
    stop = spool.send(minutes=0)
    status = spool.tick()
    assert status["remaining_ms"] == 0 and status["result"] == "applied"
    assert status["operation_id"] == stop["operation_id"]
    assert budget.configure(spool.state)["effective_kib_s"] == 1024


def test_replayed_start_and_stop_do_not_undo_a_later_manual_change(spool):
    budget.initialize_home(spool.state)
    old = spool.send(minutes=1)
    spool.clock.seconds = 5
    assert spool.tick()["remaining_ms"] == 55_000
    spool.clock.seconds = 7
    spool.send(minutes=200)
    status = spool.tick()
    assert status["result"] == "rejected" and status["remaining_ms"] == 53_000
    stop = spool.send(minutes=0)
    assert spool.tick()["remaining_ms"] == 0
    write_json(spool.path, old)
    assert spool.tick(spool.restart())["remaining_ms"] == 0
    budget.configure(spool.state, protect=123)
    write_json(spool.path, stop)
    assert spool.tick(spool.restart())["remaining_ms"] == 123_000
    spool.clock.seconds = 130
    assert spool.tick()["remaining_ms"] == 0


def test_failed_publication_recovers_without_reapplying(spool, monkeypatch):
    budget.initialize_home(spool.state)
    started = spool.send(minutes=1)

    def failure(*args):
        raise OSError("no space for heartbeat")

    monkeypatch.setattr(spool.worker, "_write_control_json", failure)
    with pytest.raises(OSError):
        spool.tick()
    assert spool.path.exists()
    assert budget.configure(spool.state)["protect_ms"] == 60_000
    spool.clock.seconds = 11
    status = spool.tick(spool.restart())
    assert status["remaining_ms"] == 49_000 and status["result"] == "applied"
    assert status["operation_id"] == started["operation_id"]
    assert not spool.path.exists()


def test_acknowledgement_does_not_unlink_a_replacement(spool, monkeypatch):
    budget.initialize_home(spool.state)
    first = spool.send()
    publish = spool.worker._write_control_json

    def replace_before_ack(path, value):
        assert read_json(spool.path) == first
        publish(path, value)
        spool.send(minutes=0)

    monkeypatch.setattr(spool.worker, "_write_control_json", replace_before_ack)
    assert spool.tick()["remaining_ms"] == 3_600_000
    assert read_json(spool.path)["minutes"] == 0
    assert spool.tick(spool.restart())["remaining_ms"] == 0


@pytest.mark.parametrize(
    "change",
    [
        {"version": True},
        {"version": 2},
        {"minutes": True},
        {"minutes": 1.5},
        {"minutes": -1},
        {"minutes": 1441},
        {"issued_at": False},
        {"issued_at": 1 << 64},
        {"issued_at": "yesterday"},
        {"unexpected": True},
    ],
)
def test_invalid_command_cannot_override_a_manual_hold(spool, change):
    budget.initialize_home(spool.state)
    budget.configure(spool.state, protect=90)
    command = spool.send(**{"minutes": 0, **change})
    status = spool.tick()
    assert status["remaining_ms"] == 90_000
    assert status["operation_id"] == command["operation_id"] and status["result"] == "rejected"
    assert not spool.path.exists()


@pytest.mark.parametrize("delta", [-86400, -30, 1])
def test_command_expires_after_thirty_seconds_and_rejects_future(spool, delta):
    budget.initialize_home(spool.state)
    spool.send(issued_at=spool.stamp + delta)
    status = spool.tick(spool.restart())
    assert status["result"] == "rejected" and status["remaining_ms"] == 0


def test_rejected_receipt_and_timer_are_atomic(spool):
    budget.initialize_home(spool.state)
    spool.tick()
    with closing(sqlite3.connect(spool.state / "budget.sqlite3", isolation_level=None)) as db:
        db.execute(
            "CREATE TRIGGER reject_receipt BEFORE INSERT ON game_receipts "
            "BEGIN SELECT RAISE(FAIL, 'test'); END"
        )
    spool.send()
    assert spool.tick() is None
    assert budget.configure(spool.state)["protect_ms"] == 0


def test_unsupported_budget_is_not_changed_or_advertised(spool, monkeypatch):
    monkeypatch.delenv(budget.ENV)
    spool.send()
    assert spool.tick(spool.restart()) is None
    spool.send()
    assert spool.tick() is None
    assert not spool.state.exists() and not spool.path.exists()
    budget.initialize(spool.state, 2048, 1024)
    budget.configure(spool.state, protect=90)
    spool.send(minutes=0)
    assert spool.tick() is None
    assert budget.configure(spool.state)["protect_ms"] == 90_000
    (spool.state / "budget.sqlite3").write_bytes(b"corrupt")
    spool.send()
    assert spool.tick() is None


def test_malformed_commands_do_not_prevent_publication(spool):
    budget.initialize_home(spool.state)
    spool.send(operation_id=str(uuid4()).upper())
    assert spool.tick()["remaining_ms"] == 0
    spool.send()
    spool.path.write_bytes(spool.path.read_bytes() + b" " * 4096)
    assert spool.tick()["remaining_ms"] == 0
    spool.path.write_bytes(b"[" * 1500)
    assert spool.tick()["remaining_ms"] == 0
    command = spool.send()
    other = spool.path.with_suffix(".other")
    spool.path.rename(other)
    spool.path.hardlink_to(other)
    os.utime(other, times=(spool.stamp - 40, spool.stamp - 40))
    assert spool.tick()["remaining_ms"] == 0 and read_json(other) == command
    if os.name == "posix":
        spool.path.symlink_to(other)
        assert spool.tick()["remaining_ms"] == 0 and read_json(other) == command


def test_poll_during_exclusive_publication_keeps_the_request(spool):
    budget.initialize_home(spool.state)
    command = spool.send()
    publishing = spool.path.with_suffix(".tmp")
    publishing.hardlink_to(spool.path)
    os.utime(publishing, times=(spool.stamp, spool.stamp))
    assert spool.tick()["remaining_ms"] == 0
    assert spool.path.exists()
    publishing.unlink()
    spool.clock.seconds = 10
    status = spool.tick()
    assert status["operation_id"] == command["operation_id"]
    assert status["remaining_ms"] == 3_590_000 and not spool.path.exists()
