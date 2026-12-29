from __future__ import annotations

import json
import sqlite3
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import datetime
from types import SimpleNamespace

import pytest

from local_music_acquisition import network_budget as budget
from local_music_acquisition import network_control


class Clock:
    ns = 0

    def __init__(self):
        self.at("22:59:59")

    def at(self, utc):
        self.wall = datetime.fromisoformat(f"2026-12-29T{utc}+00:00").timestamp()

    def time(self):
        return self.wall

    def monotonic_ns(self):
        return self.ns

    def sleep(self, seconds):
        self.ns += round(seconds * 1_000_000_000)


@pytest.fixture
def clock(monkeypatch):
    stamp = Clock()
    monkeypatch.setattr(budget, "time", stamp)
    return stamp


@pytest.fixture
def state(tmp_path, monkeypatch):
    folder = tmp_path.resolve() / "limits"
    monkeypatch.setenv(budget.ENV, str(folder))
    return folder


def test_switches_in_active_transfer_without_timer_or_status(state, clock):
    budget.initialize_home(state)
    with budget.session():
        # Simulate one transfer, including UTC and Moscow midnight.
        for utc, ns in (
            ("20:59:59", 62_500_000),
            ("21:00:00", 62_500_000),
            ("22:59:59", 62_500_000),
            ("23:00:00", 31_250_000),
            ("00:00:00", 31_250_000),
            ("04:59:59", 31_250_000),
            ("05:00:00", 62_500_000),
        ):
            clock.at(utc)
            start = clock.ns
            budget.charge(budget.QUANTUM)
            assert clock.ns - start == ns
    assert budget.configure(state)["charged_bytes"] == 7 * budget.QUANTUM


def test_home_cli_manual_game_survives_both_edges(state, clock, capsys):
    def control(*args):
        assert network_control.main([str(state), *args]) == 0
        return json.loads(capsys.readouterr().out)

    status = control("init-home")
    assert status["profile"] == "home" and status["period"] == "day"
    assert (status["day_kib_s"], status["night_kib_s"], status["quiet_kib_s"]) == (1024, 2048, 512)
    assert status["effective_kib_s"] == 1024
    assert control("game", "--seconds", "60")["mode"] == "game"
    clock.at("23:00:00")
    clock.sleep(1)
    with budget.session():
        budget.charge(budget.QUANTUM)
    assert clock.ns == 1_125_000_000
    status = control("home")
    assert status["period"] == "night" and status["kib_s"] == 2048
    assert status["effective_kib_s"] == 512 and status["protect_ms"] == 58_875
    assert control("protect", "--seconds", "5")["protect_ms"] == 58_875
    assert control("resume")["effective_kib_s"] == 2048
    clock.at("04:59:59")
    control("game", "--seconds", "2")
    clock.at("05:00:00")
    clock.sleep(1)
    assert control("status")["effective_kib_s"] == 512
    clock.sleep(1)
    status = control("status")
    assert status["mode"] == "auto" and status["effective_kib_s"] == 1024
    assert status["charged_bytes"] == budget.QUANTUM
    assert network_control.main([str(state), "init-home"]) == 2
    assert budget.configure(state)["charged_bytes"] == budget.QUANTUM


def test_legacy_reader_fails_and_switch_preserves_live_accounting(state, clock):
    budget.initialize(state, 4096, 256)
    with closing(sqlite3.connect(state / "budget.sqlite3", isolation_level=None)) as old:
        old_query = "SELECT normal,quiet,until_ns,next_ns,charged FROM budget WHERE id=1"
        assert old.execute(old_query).fetchone()[:2] == (4096, 256)
        with budget.session():
            budget.configure(state, protect=30)
            assert budget._reserve(state, budget.QUANTUM) == 250_000_000
            status = budget.configure(state, home=True)
            assert status["pending_ms"] == 250 and status["protect_ms"] == 30000
            assert status["effective_kib_s"] == 512
            with pytest.raises(sqlite3.OperationalError, match="no such table"):
                old.execute(old_query)
            budget.configure(state, protect=0)
            clock.at("23:00:00")
            assert budget._reserve(state, budget.QUANTUM) == 281_250_000
            status = budget.configure(state, rates=(3072, 128))
            assert "day_kib_s" not in status and status["effective_kib_s"] == 3072
            assert old.execute(old_query).fetchone() == (3072, 128, 0, 281_250_000, 131072)


def test_multiple_readers_and_reboot(state, clock, monkeypatch):
    budget.initialize_home(state)
    with ThreadPoolExecutor(4) as pool:
        list(pool.map(lambda _: budget._reserve(state, budget.QUANTUM), range(8)))
        clock.at("23:00:00")
        list(pool.map(lambda _: budget._reserve(state, budget.QUANTUM), range(8)))
    status = budget.configure(state, protect=300)
    assert status["pending_ms"] == 750
    assert status["charged_bytes"] == 1_048_576
    monkeypatch.setattr(budget, "_boot", lambda: "after-reboot")
    with budget.session():
        status = budget.configure(state)
        assert status["pending_ms"] == status["protect_ms"] == 0
        assert status["effective_kib_s"] == 2048
        assert status["charged_bytes"] == 1_048_576


def test_no_automatic_game_even_if_observer_was_started_in_fixed_mode(state, clock, monkeypatch):
    budget.initialize(state, 1024, 512)
    samples = iter([0, 2048])
    monkeypatch.setattr(network_control, "_tx_bytes", lambda _: next(samples))
    stamps = iter([0, 1])
    monkeypatch.setattr(
        network_control,
        "time",
        SimpleNamespace(
            monotonic=lambda: next(stamps), sleep=lambda _: budget.configure(state, home=True)
        ),
    )
    with pytest.raises(ValueError, match="manual"):
        network_control.watch(state, "lo", 1, 1)
    with pytest.raises(ValueError, match="manual"):
        network_control.watch(state, "lo", 1, 1)
    assert budget.configure(state)["protect_ms"] == 0


@pytest.mark.parametrize(
    "change",
    [
        "UPDATE home_budget SET normal=2048",
        "CREATE TABLE budget AS SELECT * FROM home_budget",
        "DROP TABLE home_budget",
    ],
)
def test_invalid_profile_is_not_reset_to_fixed(state, clock, change):
    budget.initialize_home(state)
    with closing(sqlite3.connect(state / "budget.sqlite3", isolation_level=None)) as db:
        db.execute(change)
    with pytest.raises(budget.BudgetUnavailable):
        budget.configure(state)
    with pytest.raises(budget.BudgetUnavailable):
        budget.charge(42)
