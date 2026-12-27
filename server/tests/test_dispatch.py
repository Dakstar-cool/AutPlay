"""Shadow decisions never authorize execution or infer extra capacity from API CPU."""

import json
from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock

import pytest
from autplay.domain.dispatch import (
    INTERVAL_SECONDS,
    STALE_SECONDS,
    Capacity,
    Pressure,
    ingest_priority,
    observe,
)
from autplay.domain.dispatch_control import Control
from autplay.runtime import dispatch_monitor
from autplay.runtime.dispatch_monitor import DispatchMonitor, audio_window, stall
from autplay.runtime.worker_health import CgroupWorkerSampler, catalog_bulk_slots
from prometheus_client import CollectorRegistry
from sqlalchemy import Engine

PROFILE = Capacity(5, (1, 2, 3, 2, 2), (1, 2, 2, 1, 1), (1, 1, 1, 0, 0), (0, 0, 1, 2, 3))
LIGHT = Pressure(0, 20, 50, 0, 10, 5, 400, 200, 0)


def test_overload_drains_background_then_bulk_without_interrupting_work() -> None:
    high = replace(LIGHT, underruns=1)
    first = observe(PROFILE, high, 0)
    assert first.limits == (1, 2, 2, 1, 0)
    assert observe(PROFILE, replace(high, sampled_at=30), 30, first).limits == first.limits
    later = observe(PROFILE, replace(high, sampled_at=30), 30, first)
    second = observe(PROFILE, replace(high, sampled_at=60), 60, later)
    assert second.limits == (1, 2, 2, 0, 0)
    waiting = observe(PROFILE, replace(high, sampled_at=90), 90, second)
    third = observe(PROFILE, replace(high, sampled_at=120), 120, waiting)
    assert third.limits == (1, 2, 1, 0, 0)
    assert PROFILE.busy == (1, 1, 1, 0, 0)
    for tick in (150, 180, 210):
        third = observe(PROFILE, replace(LIGHT, sampled_at=tick), tick, third)
        assert third.limits[2] == (2 if tick == 210 else 1)
        assert third.limits[3:] == (0, 0)


def test_stale_replayed_or_missing_metrics_never_grant_growth() -> None:
    initial = observe(PROFILE, LIGHT, 0)
    assert observe(PROFILE, LIGHT, 30, initial) == initial
    assert observe(PROFILE, LIGHT, 60, initial).reason == "expired"
    assert observe(PROFILE, replace(LIGHT, seek_ms=None), 0).reason == "missing"
    assert observe(PROFILE, replace(LIGHT, cpu_percent=float("nan")), 0).reason == "missing"
    assert observe(PROFILE, LIGHT, 0, static_only=True).reason == "operator_static"
    assert observe(PROFILE, replace(LIGHT, sampled_at=1), 0).reason == "expired"
    assert observe(PROFILE, LIGHT, 0, replace(initial, policy="old")).stable_intervals == 1
    with pytest.raises(ValueError):
        replace(PROFILE, ceiling=1)


def test_zero_is_distinguishable_from_missing_and_aggregate_windows_expire(tmp_path: Path) -> None:
    sample = tmp_path / "metrics.json"
    assert audio_window(sample, 100) is None
    doc = {"sampled_at": 100, "seek_ms": 0, "first_audio_ms": 300, "underruns": 0}
    sample.write_text(json.dumps(doc))
    assert audio_window(sample, 100) == (100, 300, 0, 0, False)
    assert audio_window(sample, 160) is None
    for extra in ({"underruns": True}, {"user_id": 42}, {"seek_ms": -1}):
        sample.write_text(json.dumps({**doc, **extra}))
        assert audio_window(sample, 100) is None
    assert stall(tmp_path, "io") is None
    (tmp_path / "io.pressure").write_text("some avg10=0.00 avg60=2.50 avg300=0.00 total=40")
    assert stall(tmp_path, "io") == 0


@pytest.mark.parametrize(
    "fields",
    [
        "avg10=97.00 avg10=0.00",
        "avg10=0.00 avg10=97.00",
        "avg10=0.00 avg10=0.00",
        "avg10=0.00 avg60=2.50 avg60=3.00",
        "avg10=0.00\nsome avg10=97.00",
        "avg10=0.00" + " " * 512 + "avg10=97.00",
    ],
    ids=["high-low", "low-high", "same-value", "other-key", "second-some", "past-read-limit"],
)
def test_ambiguous_psi_breaks_recovery(tmp_path: Path, fields: str) -> None:
    (tmp_path / "io.pressure").write_text(f"some {fields} total=40\n", encoding="ascii")
    sample = replace(LIGHT, sampled_at=160, io_stall_percent=stall(tmp_path, "io"))
    assert sample.io_stall_percent is None
    assert observe(PROFILE, sample, 160).reason == "missing"
    state = Control(applied="B", checked=160, sample=130, evaluated=130, deadline=190, stable=2)
    decision = state.evaluate(sample, 160, reconciled=True)
    assert (decision.requested, decision.reason, decision.stable) == ("B", "missing", 0)


def test_psi_full_line_is_separate_from_some(tmp_path: Path) -> None:
    (tmp_path / "io.pressure").write_text(
        "some avg10=97.00 avg60=2.50 avg300=0.00 total=40\n"
        "full avg10=0.00 avg60=0.00 avg300=0.00 total=0\n",
        encoding="ascii",
    )
    assert stall(tmp_path, "io") == 97


def test_only_explicit_cold_windows_change_the_overload_boundary(tmp_path: Path) -> None:
    sample = tmp_path / "audio.json"
    doc = dict(sampled_at=100, seek_ms=200, first_audio_ms=1756, underruns=0)
    for cold in (True, False):
        sample.write_text(json.dumps({**doc, "cold_start": cold}))
        assert audio_window(sample, 100) == (100, 1756, 200, 0, cold)
        assert audio_window(sample, 99) is None
        assert audio_window(sample, 160) is None
    invalid: object
    for invalid in (None, 0, 1, "true", [], {}):
        sample.write_text(json.dumps({**doc, "cold_start": invalid}))
        assert audio_window(sample, 100) is None
    sample.write_text(json.dumps(doc)[:-1] + ', "cold_start": false, "cold_start": true}')
    assert audio_window(sample, 100) is None


@pytest.mark.parametrize(
    ("ms", "cold", "warm"),
    [
        (799, "headroom", "headroom"),
        (800, "headroom", "headroom"),
        (801, "hold", "hold"),
        (1499, "hold", "hold"),
        (1500, "hold", "overload"),
        (1999.9, "hold", "overload"),
        (2000, "overload", "overload"),
    ],
)
def test_first_audio_pressure(ms: float, cold: str, warm: str) -> None:
    sample = replace(LIGHT, first_audio_ms=ms)
    assert sample.band(0) == warm
    start = replace(sample, cold_start=True)
    assert start.band(0) == cold
    assert replace(start, seek_ms=800).band(0) == "overload"
    assert replace(start, underruns=1).band(0) == "overload"
    assert replace(start, connections_free=1).band(0) == "overload"


def test_counter_reset_missing_data_and_local_traffic(tmp_path: Path) -> None:
    from autplay.runtime.dispatch_monitor import ByteRates

    rates = ByteRates()
    path = tmp_path / "net"
    assert rates.read("network", path, 0) == (None, None)
    path.write_text("eth0: 100 0 0 0 0 0 0 0 700")
    assert rates.read("network", path, 30) == (None, None)
    path.write_text("lo: 600 0 0 0 0 0 0 0 900\neth0: 160 0 0 0 0 0 0 0 820")
    assert rates.read("network", path, 60) == (2, 4)
    path.write_text("eth0: 0 0 0 0 0 0 0 0 0")
    assert rates.read("network", path, 90) == (None, None)
    path.write_text("8:0 rbytes=100 wbytes=200")
    assert rates.read("block", path, 90) == (None, None)
    assert rates.read("block", path, 120) == (0, 0)
    assert rates.read("block", path, 220) == (None, None)


@pytest.mark.parametrize("kind", ["network", "block"])
def test_byte_rate_window_expires_at_the_same_boundary_as_audio(tmp_path: Path, kind: str) -> None:
    from autplay.runtime.dispatch_monitor import ByteRates

    rates = ByteRates()
    path = tmp_path / kind
    for elapsed in (0, STALE_SECONDS, STALE_SECONDS + INTERVAL_SECONDS):
        fields = (
            f"eth0: {elapsed} 0 0 0 0 0 0 0 {2 * elapsed}"
            if kind == "network"
            else f"8:0 rbytes={elapsed} wbytes={2 * elapsed}"
        )
        path.write_text(fields, encoding="ascii")
        expected = (None, None) if elapsed <= STALE_SECONDS else (1, 2)
        assert rates.read(kind, path, elapsed) == expected


def _counter_row(kind: str, device: int, read: int, write: int) -> str:
    if kind == "network":
        return f"  vlan.{device}: {read} 0 0 0 0 0 0 0 {write}"
    return f"8:{device} wbytes={write} rios=0 rbytes={read}"


@pytest.mark.parametrize("kind", ["network", "block"])
@pytest.mark.parametrize("direction", ["read", "write"])
def test_byte_rate_detects_reset_hidden_by_another_device(
    tmp_path: Path, kind: str, direction: str
) -> None:
    rates = dispatch_monitor.ByteRates()
    path = tmp_path / kind
    initial = [_counter_row(kind, n, 100, 100) for n in (0, 1)]
    path.write_text("\n".join(initial), encoding="ascii")
    assert rates.read(kind, path, 0) == (None, None)
    remaining = (0, 100) if direction == "read" else (100, 0)
    # Totals stay constant despite the loss of continuity on device 0.
    reset = [
        _counter_row(kind, 0, *remaining),
        _counter_row(kind, 1, 200 - remaining[0], 200 - remaining[1]),
    ]
    path.write_text("\n".join(reset), encoding="ascii")
    assert rates.read(kind, path, 30) == (None, None)
    assert rates.read(kind, path, 60) == (0, 0)


@pytest.mark.parametrize("kind", ["network", "block"])
def test_byte_rate_requires_same_devices_but_not_row_order(tmp_path: Path, kind: str) -> None:
    rates = dispatch_monitor.ByteRates()
    path = tmp_path / kind

    def sample(at: int, *rows: tuple[int, int, int]) -> tuple[float | None, float | None]:
        path.write_text("\n".join(_counter_row(kind, *r) for r in rows), encoding="ascii")
        return rates.read(kind, path, at)

    assert sample(0, (0, 800, 900), (1, 0, 0)) == (None, None)
    assert sample(30, (1, 60, 30), (0, 830, 900)) == (3, 1)
    assert sample(60, (2, 60, 30), (0, 830, 900)) == (None, None)
    assert sample(90, (2, 60, 30), (0, 890, 900)) == (2, 0)
    assert sample(120, (2, 60, 30), (0, 890, 900), (3, 0, 0)) == (None, None)
    assert sample(150, (2, 60, 30), (0, 890, 900)) == (None, None)
    assert sample(180, (2, 60, 30), (0, 890, 930)) == (0, 1)


@pytest.mark.parametrize(
    ("kind", "invalid"),
    [
        ("network", _counter_row("network", 0, 100, 100)),
        ("network", ": 10 0 0 0 0 0 0 0 100"),
        ("network", "bad name: 10 0 0 0 0 0 0 0 100"),
        ("network", "eth0 10 0 0 0 0 0 0 0 100"),
        ("network", "eth0: 10"),
        ("network", "eth0: 10 0 0 0 0 0 0 0 1_000"),
        ("network", _counter_row("network", 1, 2**64, 0)),
        ("block", _counter_row("block", 0, 100, 100)),
        ("block", "bad rbytes=1 wbytes=2"),
        ("block", "8:1 rbytes=0 rbytes=1 wbytes=2"),
        ("block", "8:1 wbytes=1"),
        ("block", "8:1 rbytes=1 wbytes=-1"),
        ("block", "8:1 rbytes=+1 wbytes=2"),
        ("block", _counter_row("block", 1, 0, 2**64)),
    ],
)
def test_invalid_byte_counter_breaks_both_rates_until_two_valid_samples(
    tmp_path: Path, kind: str, invalid: str
) -> None:
    rates = dispatch_monitor.ByteRates()
    path = tmp_path / kind
    valid = _counter_row(kind, 0, 100, 100)
    path.write_text(valid, encoding="ascii")
    assert rates.read(kind, path, 0) == (None, None)
    path.write_text(valid + "\n" + invalid, encoding="ascii")
    assert rates.read(kind, path, 30) == (None, None)
    path.write_text(valid, encoding="ascii")
    assert rates.read(kind, path, 60) == (None, None)
    assert rates.read(kind, path, 90) == (0, 0)


def test_byte_rates_ignore_network_headers_and_keep_independent_baselines(tmp_path: Path) -> None:
    rates = dispatch_monitor.ByteRates()
    block, net = tmp_path / "io.stat", tmp_path / "dev"
    top = 2**64 - 1
    block.write_text(_counter_row("block", 0, top, top), encoding="ascii")
    headers = "Inter-|   Receive |  Transmit\n face |bytes packets |bytes packets\n"
    normal = "lo: 0 0 0 0 0 0 0 0 0\n" + _counter_row("network", 0, top, top)
    net.write_text(headers + normal, encoding="ascii")
    assert rates.read("network", net, 0) == (None, None)
    assert rates.read("block", block, 0) == (None, None)
    net.write_text(normal.splitlines()[1], encoding="ascii")
    assert rates.read("network", net, 30) == (0, 0)
    net.write_text(headers, encoding="ascii")
    assert rates.read("network", net, 31) == (None, None)
    assert rates.read("block", block, 31) == (0, 0)


def test_catalogue_capacity_is_not_cpu_affinity(monkeypatch: pytest.MonkeyPatch) -> None:
    for quota in (None, 1.0, 6.0, 32.0):
        monkeypatch.setattr(CgroupWorkerSampler, "cpu_limit", lambda self, value=quota: value)
        assert catalog_bulk_slots() == 1
    assert [ingest_priority(i) for i in (0, 1, 2, 3, 4, None)] == [3, 3, 1, 2, 3, 3]


def test_health_streak_uses_spaced_checks_and_distinct_audio_windows() -> None:
    first = observe(PROFILE, LIGHT, 0)
    # A reported underrun during the first interval cancels the tentative recovery.
    high = observe(PROFILE, replace(LIGHT, underruns=1, sampled_at=1), 1, first)
    assert high.limits[4] == 0 and high.stable_intervals == 0
    assert observe(PROFILE, replace(LIGHT, sampled_at=1), 31, high) == high
    assert observe(PROFILE, LIGHT, 31, high).reason == "out_of_order"
    assert observe(PROFILE, replace(LIGHT, sampled_at=2), 2, high) == high
    current = high
    for tick in (31, 61, 91):
        current = observe(PROFILE, replace(LIGHT, sampled_at=tick - tick / 1000), tick, current)
        assert current.limits[2] == (3 if tick == 91 else 2)
    assert current.stable_intervals == 0


def test_repeated_out_of_order_windows_cannot_start_recovery() -> None:
    previous = observe(PROFILE, replace(LIGHT, sampled_at=100, underruns=1), 100)
    for now, stamp in ((101, 90), (102, 90), (103, 99), (104, 100)):
        previous = observe(PROFILE, replace(LIGHT, sampled_at=stamp), now, previous)
        assert previous.reason == "out_of_order"
        assert previous.valid_until <= now and previous.stable_intervals == 0
        assert previous.limits == PROFILE.static
    # A new sample can predate the last poll but must follow the accepted window.
    for now, stamp in ((105, 101), (135, 131), (165, 161)):
        previous = observe(PROFILE, replace(LIGHT, sampled_at=stamp), now, previous)
        assert previous.limits[2] == (3 if now == 165 else PROFILE.static[2])


@pytest.mark.parametrize(
    "gap", [replace(LIGHT, db_ms=None, sampled_at=102), LIGHT, replace(LIGHT, sampled_at=110)]
)
def test_invalid_readings_do_not_erase_the_last_accepted_window(gap: Pressure) -> None:
    initial = observe(PROFILE, gap, 102)
    assert initial.reason in {"missing", "expired"}
    first = observe(PROFILE, replace(LIGHT, sampled_at=101), 103, initial)
    assert first.stable_intervals == 1

    previous = observe(PROFILE, replace(LIGHT, sampled_at=100, underruns=1), 100)
    for now in (102, 103):
        previous = observe(PROFILE, gap, now, previous)
        assert previous.limits == PROFILE.static and previous.valid_until == now
        assert previous.stable_intervals == 0
    for stamp in (90, 100):
        rejected = observe(PROFILE, replace(LIGHT, sampled_at=stamp), 104, previous)
        assert rejected.reason == "out_of_order" and rejected.stable_intervals == 0
    for now in (104, 134, 164):
        previous = observe(PROFILE, replace(LIGHT, sampled_at=now - 3), now, previous)
        assert previous.limits[2] == (3 if now == 164 else 2)


def test_over_budget_pressure_and_policy_loss_do_not_grant_extra_capacity() -> None:
    busy = replace(PROFILE, busy=(2, 2, 2, 0, 0))
    current = observe(busy, LIGHT, 0)
    for tick in range(30, 301, 30):
        current = observe(busy, replace(LIGHT, sampled_at=tick), tick, current)
        assert current.limits == busy.static
    changed = observe(PROFILE, replace(LIGHT, sampled_at=330), 330, current)
    assert changed.limits[2] == 3
    lower = replace(PROFILE, maximum=PROFILE.static)
    assert observe(lower, replace(LIGHT, sampled_at=331), 331, changed).reason == "ceiling_changed"
    for broken in (
        replace(changed, policy="old"),
        replace(changed, valid_until=float("nan")),
        replace(changed, valid_until=500),
        replace(changed, evaluated_at=500),
    ):
        assert (
            observe(PROFILE, replace(LIGHT, sampled_at=360), 360, broken).limits == PROFILE.static
        )
    assert observe(PROFILE, replace(LIGHT, sampled_at=390), 390, changed).limits == PROFILE.static
    assert observe(PROFILE, LIGHT, 390, changed, static_only=True).limits == PROFILE.static


def test_no_growth_across_rapid_pressure_changes_and_interrupted_recovery() -> None:
    decision = observe(PROFILE, replace(LIGHT, db_ms=151), 0)
    for tick in range(30, 3_601, 30):
        reading = replace(LIGHT, sampled_at=tick, db_ms=151 if tick % 90 == 0 else 10)
        before = decision
        decision = observe(PROFILE, reading, tick, before)
        assert decision.limits[:2] == PROFILE.static[:2]
        assert all(x <= y for x, y in zip(decision.limits, before.limits, strict=True))
    assert decision.limits[2:] == (0, 0, 0)
    for tick in (3630, 3660, 3690):
        decision = observe(PROFILE, replace(LIGHT, sampled_at=tick), tick, decision)
    assert decision.limits == (1, 2, 1, 0, 0)


@pytest.mark.parametrize("gap", ["unavailable", "unconfigured", "stopped"])
@pytest.mark.parametrize("lag", [2, 0])
def test_reconnecting_monitor_rejects_replayed_headroom(
    monkeypatch: pytest.MonkeyPatch, gap: str, lag: int
) -> None:
    monitor = DispatchMonitor(Mock(spec=Engine), CollectorRegistry(), shadow=True)
    wall = 100.0
    monkeypatch.setattr(dispatch_monitor, "time", lambda: wall)
    monitor._publish(({}, PROFILE, replace(LIGHT, sampled_at=wall, underruns=1)))
    assert monitor.last_reason == "reduce_p4"
    if gap == "unconfigured":
        monitor._publish(({}, None, LIGHT))
    else:
        monitor._invalidate(gap)
    assert monitor.previous is None
    wall = 105
    monitor._publish(({}, PROFILE, replace(LIGHT, sampled_at=100 - lag)))
    assert monitor.last_reason == "out_of_order"
    for stamp in (98, 100):
        monitor._publish(({}, PROFILE, replace(LIGHT, sampled_at=stamp)))
        assert monitor.last_reason == "out_of_order"
    monitor._publish(({}, PROFILE, replace(LIGHT, sampled_at=101)))
    assert monitor.last_reason == "headroom"


def test_reduced_ceiling_does_not_make_old_windows_fresh() -> None:
    previous = observe(PROFILE, replace(LIGHT, sampled_at=100), 100)
    previous = observe(PROFILE, replace(LIGHT, sampled_at=130), 130, previous)
    previous = observe(PROFILE, replace(LIGHT, sampled_at=160), 160, previous)
    lower = replace(PROFILE, maximum=PROFILE.static)
    previous = observe(lower, replace(LIGHT, sampled_at=161), 161, previous)
    assert previous.reason == "ceiling_changed"
    for stamp in (158, 160):
        previous = observe(lower, replace(LIGHT, sampled_at=stamp), 162, previous)
        assert previous.reason == "out_of_order" and previous.valid_until == 162
    assert observe(lower, replace(LIGHT, sampled_at=163), 163, previous).stable_intervals == 1


@pytest.mark.parametrize("gap", ["normal", "unavailable", "stopped", "unconfigured", "expired"])
def test_wall_clock_rollback_cannot_replay_a_recovery_streak(
    monkeypatch: pytest.MonkeyPatch, gap: str
) -> None:
    monitor = DispatchMonitor(Mock(spec=Engine), CollectorRegistry(), shadow=True)
    wall = 200.0
    monkeypatch.setattr(dispatch_monitor, "time", lambda: wall)
    monitor._publish(({}, PROFILE, replace(LIGHT, sampled_at=wall)))
    if gap == "unconfigured":
        monitor._publish(({}, None, LIGHT))
    elif gap == "expired":
        wall = 270.0
        monitor._publish(({}, PROFILE, replace(LIGHT, sampled_at=200)))
    elif gap != "normal":
        monitor._invalidate(gap)

    for wall in (110.0, 140.0, 170.0, 200.0):
        monitor._publish(({}, PROFILE, replace(LIGHT, sampled_at=wall)))
        assert monitor.last_reason == "out_of_order"
        assert monitor.previous is None or monitor.previous.valid_until <= wall
    for wall in (230.0, 260.0, 290.0):
        monitor._publish(({}, PROFILE, replace(LIGHT, sampled_at=wall)))
        assert monitor.previous is not None
        assert monitor.previous.limits[2] == (3 if wall == 290 else PROFILE.static[2])
