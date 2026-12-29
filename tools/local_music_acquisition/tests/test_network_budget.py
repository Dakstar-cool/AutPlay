from __future__ import annotations

import json
import os
import sqlite3
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from types import SimpleNamespace

import pytest

from local_music_acquisition import cli, network_control, queue
from local_music_acquisition import network_budget as budget
from local_music_acquisition.models import PlaylistItem, ProviderFailure
from local_music_acquisition.orchestrator import DownloadSession
from local_music_acquisition.queue_store import read_json


@pytest.fixture
def state(tmp_path, monkeypatch):
    folder = tmp_path.resolve() / "limits"
    budget.initialize(folder, 1024, 256)
    monkeypatch.setenv(budget.ENV, str(folder))
    return folder


def test_disabled_and_invalid_are_distinct(tmp_path, monkeypatch):
    monkeypatch.delenv(budget.ENV, raising=False)
    budget.charge(9999)
    with budget.session():
        assert not budget.enabled()
    assert not budget.enabled()
    for path in ["", "relative", str(tmp_path / "missing")]:
        monkeypatch.setenv(budget.ENV, path)
        assert budget.enabled()
        with pytest.raises(budget.BudgetUnavailable), budget.session():
            pytest.fail("invalid state admitted")
        with pytest.raises(budget.BudgetUnavailable):
            budget.charge(1)
    assert not list(tmp_path.iterdir())


def test_initialization_and_fail_closed(state):
    with pytest.raises(budget.BudgetUnavailable):
        budget.initialize(state, 1024, 128)
    for rates in [(100, 100), (256, 512), (1048577, 128)]:
        with pytest.raises(ValueError):
            budget.configure(state, rates=rates)
    file = state / "budget.sqlite3"
    if os.name == "posix":
        file.chmod(0o644)
        with pytest.raises(budget.BudgetUnavailable):
            budget.charge(1)
        file.chmod(0o600)
    file.write_bytes(b"not sqlite")
    with pytest.raises(budget.BudgetUnavailable):
        budget.charge(1)
    file.unlink()
    with pytest.raises(budget.BudgetUnavailable):
        budget.charge(1)
    assert not file.exists()


def test_shared_timeline_does_not_accumulate_idle_credit(state, monkeypatch):
    now = 100_000_000_000
    waits = []

    def advance(seconds):
        nonlocal now
        # The writer lock must already have been released.
        assert budget.configure(state)["pending_ms"] > 0
        waits.append(seconds)
        now += round(seconds * 1e9)

    monkeypatch.setattr(budget, "time", SimpleNamespace(monotonic_ns=lambda: now, sleep=advance))
    budget.charge(budget.QUANTUM * 2)
    now += 1_000_000_000_000
    budget.configure(state, protect=2)
    budget.configure(state, protect=1)
    assert budget.configure(state)["protect_ms"] == 2000
    budget.charge(budget.QUANTUM)
    now += 1_750_000_000
    budget.charge(budget.QUANTUM)
    assert waits == [0.0625, 0.0625, 0.25, 0.0625]
    assert budget.configure(state)["charged_bytes"] == 4 * budget.QUANTUM


def test_atomic_charges_from_competing_connections(state, monkeypatch):
    clock = SimpleNamespace(monotonic_ns=lambda: 0, sleep=lambda _delay: None)
    monkeypatch.setattr(budget, "time", clock)
    with ThreadPoolExecutor(4) as pool:
        list(pool.map(budget.charge, [budget.QUANTUM] * 16))
    status = budget.configure(state)
    assert status["pending_ms"] == 1000
    assert status["charged_bytes"] == 1024 * 1024
    with closing(sqlite3.connect(state / "budget.sqlite3", isolation_level=None)) as db:
        db.execute("UPDATE budget SET next_ns=12000000000")
    with pytest.raises(budget.BudgetUnavailable):
        budget.charge(1)
    assert budget.configure(state)["charged_bytes"] == 1024 * 1024


def test_cli_and_observer(state, monkeypatch, capsys):
    def control(*args):
        assert network_control.main([str(state), *args]) == 0
        return json.loads(capsys.readouterr().out)

    assert control("set", "--kib-s", "2048", "--quiet-kib-s", "512")["kib_s"] == 2048
    control("protect", "--seconds", "60")
    assert control("status")["effective_kib_s"] == 512
    samples = iter([100, 2148, 0, 100])
    stamps = iter([0, 1, 2, 3])
    monkeypatch.setattr(network_control, "_tx_bytes", lambda _interface: next(samples))
    monkeypatch.setattr(
        network_control,
        "time",
        SimpleNamespace(monotonic=lambda: next(stamps), sleep=lambda _: None),
    )
    status = control("watch", "--interface", "lo", "--tx-kib-s", "2", "--seconds", "3")
    assert status["high_samples"] == 1
    assert status["protect_ms"] > 50000
    assert control("resume")["effective_kib_s"] == 2048


@pytest.mark.parametrize(
    ("extra", "code"),
    [
        ([], "requires_standard_queue"),
        (["--queue-dir", "unused"], "unavailable"),
        (
            ["--queue-dir", "unused", "--disable-jamendo", "--hitmo-cdp-endpoint", "unused"],
            "unsupported_transfer",
        ),
        (["--queue-dir", "unused", "--disable-jamendo"], "unavailable"),
    ],
)
def test_queue_rejects_unmanaged_paths_before_io(extra, code, monkeypatch, capsys):
    monkeypatch.setenv(budget.ENV, "")
    assert cli.main(["unused", "--output-dir", "unused", *extra]) == 78
    assert json.loads(capsys.readouterr().err)["error"] == f"network_budget_{code}"


class Blocked:
    name = "fixture"
    requires_rights_confirmation = False

    def acquire(self, item, output):
        raise budget.BudgetUnavailable()


class Down(Blocked):
    name = "other"

    def acquire(self, item, output):
        raise ProviderFailure(self.name, "timeout")


def test_budget_blocks_fallback_without_opening_circuit(tmp_path):
    session = DownloadSession((Blocked(), Down()), frozenset(), failure_threshold=1)
    item = PlaylistItem(1, "Artist", "Track")
    outcome = session.download(item, tmp_path)
    assert outcome.deferred
    assert outcome.error_code == "network_budget_unavailable"
    metrics = session.metrics()
    assert metrics["other"]["requests"] == 0
    assert metrics["fixture"]["deferred"] == 1
    assert metrics["fixture"]["failures"] == 0
    assert not metrics["fixture"]["circuit_open"]
    prior_failure = DownloadSession((Down(), Blocked()), frozenset()).download(item, tmp_path)
    assert not prior_failure.deferred
    assert prior_failure.error_code == "other.timeout"


def test_durable_queue_refunds_local_deferral(tmp_path):
    playlist = tmp_path / "list.txt"
    playlist.write_text("Artist - Track\n", encoding="utf-8")
    root = tmp_path / "queue"
    queue.enqueue(playlist, root, tmp_path / "out")
    result = queue.run_queue(root, providers=(Blocked(),), max_attempts=1)
    assert result["retry"] == 1
    records = [read_json(p) for p in root.rglob("*.json")]
    record = next(r for r in records if r.get("error_code") == "network_budget_unavailable")
    assert record["attempts"] == record["attempt_budget_reset"] == 1
    assert record["next_retry"] > record["updated_unix"]


def test_missing_environment_with_required_protocol(monkeypatch, capsys):
    monkeypatch.delenv(budget.ENV, raising=False)
    assert cli.main(["unused", "--output-dir", "unused", "--require-network-budget-v1"]) == 78
    assert json.loads(capsys.readouterr().err)["error"] == "network_budget_unavailable"


def test_reboot_expires_pending_deadlines_and_holds(state, monkeypatch):
    budget.charge(42)
    budget.configure(state, protect=600)
    monkeypatch.setattr(budget, "_boot", lambda: "next-boot")
    monkeypatch.setattr(budget, "time", SimpleNamespace(monotonic_ns=lambda: 0))
    result = budget.configure(state)
    assert result["pending_ms"] == result["protect_ms"] == 0
    assert result["effective_kib_s"] == 1024
    assert result["charged_bytes"] == 42


def test_lost_budget_halts_new_dispatch(tmp_path):
    playlist = tmp_path / "list.txt"
    playlist.write_text("".join(f"Artist - Track {i}\n" for i in range(24)), encoding="utf-8")
    root = tmp_path / "queue"
    queue.enqueue(playlist, root, tmp_path / "out")
    summary = queue.run_queue(root, providers=(Blocked(),), max_workers=4)
    assert 1 <= summary["retry"] <= 4
    assert summary["pending"] == 24 - summary["retry"]
    assert read_json(root / "runtime.json")["providers"]["fixture"]["requests"] == 1
