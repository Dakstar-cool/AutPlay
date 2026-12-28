"""Adversarial clocks and windows for enforcement, separate from advisory decisions."""

from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import call, patch

import pytest
from autplay.domain.dispatch import Pressure
from autplay.domain.dispatch_control import Control


def good(now: float) -> Pressure:
    return Pressure(now, 20, 20, 0, 10, 5, 200, 100, 0)


def test_hysteresis_replay_and_deadline() -> None:
    state = Control(budget="epoch", applied="B")
    for now in (100, 130, 160):
        state = replace(state, checked=now).evaluate(good(now), now, reconciled=True)
        assert state.requested == ("C" if now == 160 else "B")
    assert state.envelope("C", 160, "epoch").mode == "partial"
    state = replace(state, applied="C")
    assert state.envelope("C", 160, "epoch").transfer == 2
    assert state.envelope("C", 160, "changed").transfer == 1
    assert state.envelope("B", 160, "epoch").transfer == 1
    assert state.envelope("C", 175, "epoch").mode == "partial"
    assert replace(state, checked=210).envelope("C", 210, "epoch").transfer == 1
    assert state.evaluate(good(160), 161, reconciled=True).requested == "B"
    assert state.evaluate(good(159), 159, reconciled=True).requested == "B"
    assert state.evaluate(good(161), 161, reconciled=False).requested == "B"
    assert replace(state, version="old").envelope("C", 160, "epoch").mode == "partial"


@pytest.mark.parametrize("cause", ["missing", "overload", "hold", "late", "replay", "short"])
def test_flapping_does_not_restore(cause: str) -> None:
    state = Control(applied="B", checked=100).evaluate(good(100), 100, reconciled=True)
    mid = {
        "missing": replace(good(130), cpu_percent=None),
        "overload": replace(good(130), underruns=1),
        "hold": replace(good(130), cpu_percent=78),
        "late": good(75),
        "replay": good(100),
        "short": good(101),
    }[cause]
    now = 101 if cause == "short" else 130
    state = replace(state, checked=now).evaluate(mid, now, reconciled=True)
    state = replace(state, checked=160).evaluate(good(160), 160, reconciled=True)
    assert state.requested == "B"


def test_cold_audio_hold_resets_recovery_and_overload_reduces_one_level() -> None:
    state = Control(budget="epoch", applied="B")
    for now, ms in [(100, 800), (130, 800), (160, 801), (190, 800), (220, 800), (250, 800)]:
        sample = replace(good(now), cold_start=True, first_audio_ms=ms)
        state = replace(state, checked=now).evaluate(sample, now, reconciled=True)
        assert state.requested == ("B" if now < 250 else "C")
    state = replace(state, applied="C")
    for now, ms in [(280, 1500), (310, 1999), (340, 2000)]:
        sample = replace(good(now), cold_start=True, first_audio_ms=ms)
        state = replace(state, checked=now).evaluate(sample, now, reconciled=True)
        assert state.level == (4 if ms < 2000 else 3)
        assert state.reason == ("hold" if ms < 2000 else "pressure")


def test_pressure_yields_in_order() -> None:
    state = Control(budget="epoch", applied="C", requested="C", level=4)
    for now, remaining in [(100, 3), (130, 3), (160, 2), (220, 1), (280, 0)]:
        state = replace(state, checked=now).evaluate(
            replace(good(now), underruns=1), now, reconciled=True
        )
        caps = state.envelope("C", now, "epoch")
        assert state.level == remaining
        assert caps.jobs == (1, int(remaining >= 2), int(remaining >= 3), int(remaining >= 4))
        assert caps.transfer == 1 + int(remaining >= 1)


def _tick(state: Control, sample: Pressure, now: float) -> Control:
    # publish() refreshes the host and calls target() first. A 60-second gap
    # between evaluations has already consumed the 10-second return margin.
    state = replace(state, checked=now).target("C", now, "epoch")
    return state.evaluate(sample, now, reconciled=True)


def _confirmed_c() -> Control:
    state = Control(budget="epoch", applied="B")
    for now in (100, 130, 160):
        state = _tick(state, good(now), now)
        assert state.requested == ("C" if now == 160 else "B")
    assert state.envelope("C", 160, "epoch").mode == "partial"
    return replace(state, applied="C")


def test_drain_keeps_reducing_but_cannot_earn_recovery_or_override_a_stop() -> None:
    state = _confirmed_c()
    for now in (190, 220):
        state = _tick(state, replace(good(now), underruns=1), now)
    assert state.level == 3
    for now in (250, 280, 310):
        state = replace(state, checked=now).evaluate(good(now), now, reconciled=True, draining=True)
        assert state.level == 3 and state.reason == "draining" and state.stable == 0
    state = replace(state, checked=340).evaluate(
        replace(good(340), underruns=1), 340, reconciled=True, draining=True
    )
    assert state.level == 2 and state.reason == "pressure"
    fresh = replace(state, checked=370)
    assert fresh.evaluate(good(370), 370, reconciled=False, draining=True).requested == "B"
    missing = replace(good(370), db_ms=None)
    assert fresh.evaluate(missing, 370, reconciled=True, draining=True).requested == "B"
    for now, expected in ((370, 2), (400, 2), (430, 3)):
        state = _tick(state, good(now), now)
        assert state.level == expected


def test_confirmed_host_sheds_and_restores_all_classes_on_fresh_windows() -> None:
    state = _confirmed_c()
    limits = {
        4: (2, 2, (1, 1, 1, 1)),
        3: (2, 1, (1, 1, 1, 0)),
        2: (2, 1, (1, 1, 0, 0)),
        1: (2, 1, (1, 0, 0, 0)),
        0: (1, 1, (1, 0, 0, 0)),
    }
    now = 160
    for level in (4, 3, 3, 2, 2, 1, 1, 0):
        now += 30
        state = _tick(state, replace(good(now), underruns=1), now)
        caps = state.envelope("C", now, "epoch")
        assert state.level == level and state.stable == 0 and caps.mode == "C"
        assert (caps.transfer, caps.internal, caps.jobs) == limits[level]
    for target in (1, 2, 3, 4):
        for streak in (1, 2, 3):
            now += 30
            state = _tick(state, good(now), now)
            level = target if streak == 3 else target - 1
            assert state.stable == streak % 3 and state.level == level
            caps = state.envelope("C", now, "epoch")
            assert caps.mode == "C"
            assert (caps.transfer, caps.internal, caps.jobs) == limits[level]


@pytest.mark.parametrize(
    ("low", "middle", "high", "absent"),
    [
        tuple(replace(good(220), cpu_percent=x) for x in (65, 66, 85, None)),
        tuple(replace(good(220), memory_percent=x) for x in (70, 71, 85, None)),
        tuple(replace(good(220), io_stall_percent=x) for x in (3, 4, 10, None)),
        tuple(replace(good(220), db_ms=x) for x in (60, 61, 150, None)),
        tuple(replace(good(220), seek_ms=x) for x in (400, 401, 800, None)),
        tuple(replace(good(220), connections_free=x) for x in (4, 3, 1, None)),
        tuple(replace(good(220), first_audio_ms=x) for x in (800, 801, 1500, None)),
        tuple(
            replace(good(220), first_audio_ms=x, cold_start=True) for x in (800, 801, 2000, None)
        ),
    ],
    ids=("cpu", "memory", "io", "database", "seek", "connections", "warm", "cold"),
)
def test_enforcement_at_pressure_boundaries(
    low: Pressure, middle: Pressure, high: Pressure, absent: Pressure
) -> None:
    state = _tick(_confirmed_c(), good(190), 190)
    assert state.stable == 1
    headroom = _tick(state, low, 220)
    assert headroom.stable == 2 and headroom.level == 4 and headroom.reason == "headroom"
    hold = _tick(state, middle, 220)
    assert hold.stable == 0 and hold.level == 4 and hold.reason == "hold"
    overload = _tick(state, high, 220)
    assert overload.stable == 0 and overload.level == 3 and overload.reason == "pressure"
    missing = _tick(state, absent, 220)
    assert missing.requested == "B" and missing.reason == "missing" and not missing.stable
    caps = missing.envelope("C", 220, "epoch")
    assert caps.mode == "partial" and caps.jobs == (1, 0, 0, 0)
    assert (caps.transfer, caps.internal) == (1, 1)


def test_expired_decision_cannot_be_renewed_before_return_to_static() -> None:
    state = _confirmed_c()
    assert _tick(state, replace(good(190), connections_free=2), 190).reason == "hold"
    assert _tick(state, replace(good(190), underruns=None), 190).requested == "B"
    assert replace(state, checked=209).target("C", 209, "epoch").requested == "C"
    expired = replace(state, checked=210).target("C", 210, "epoch")
    assert expired.requested == "B" and expired.reason == "expired"
    current = expired.evaluate(good(210), 210, reconciled=True)
    assert current.requested == "B" and current.reason == "unreconciled"
    state = replace(current, applied="B")
    for now in (240, 270, 300):
        state = _tick(state, good(now), now)
        assert state.requested == ("C" if now == 300 else "B")


def test_controlled_profile_fails_closed_on_missing_or_duplicate_descriptor(tmp_path: Path) -> None:
    from autplay.runtime.dispatch_host import PROFILE, DelegatedGroups

    with pytest.raises(ValueError, match="incomplete"):
        DelegatedGroups({})
    with (tmp_path / "leaf").open("wb") as file, pytest.raises(ValueError, match="duplicate"):
        DelegatedGroups(dict.fromkeys(PROFILE, file.fileno()))


@pytest.mark.parametrize("events", ["", "populated 0", "populated 10", "populated 1\npopulated 0"])
def test_empty_or_unverified_service_cannot_expand(events: str) -> None:
    from autplay.runtime import dispatch_host as host

    directories = {name: index for index, name in enumerate(host.PROFILE, 3)}
    with (
        patch.object(host, "os") as system,
        patch.object(host.DelegatedGroups, "_read", return_value=events) as read,
    ):
        system.fstat.side_effect = lambda fd: SimpleNamespace(st_dev=1, st_ino=fd)
        groups = host.DelegatedGroups(directories)
        assert set(groups.apply("C").values()) == {"unavailable"}
        assert read.call_args_list == [call(fd, "cgroup.events") for fd in directories.values()]
        system.open.assert_not_called()
        system.pwrite.assert_not_called()


@pytest.mark.parametrize("requested", ["B", "C"])
def test_lost_cpu_delegation_restores_only_b_and_stays_partial(requested: str) -> None:
    from autplay.runtime import dispatch_host as host

    static, lifted = b"100000 100000", b"max 100000"
    cpu = static
    writes: list[tuple[int, bytes]] = []
    directories = {name: index for index, name in enumerate(host.PROFILE, 3)}
    stream = directories["stream"]

    def read(fd: int, name: str) -> str:
        service = next(k for k, v in directories.items() if v == fd)
        group = host.PROFILE[service]
        return {
            "cpu.max": cpu.decode() if fd == stream else f"{group.quota} 100000",
            "memory.max": str(group.memory_mib * 1024 * 1024),
            "pids.max": str(group.pids),
            "cgroup.events": "populated 1\nfrozen 0",
        }[name]

    def write(fd: int, data: bytes, offset: int) -> int:
        nonlocal cpu
        assert offset == 0
        writes.append((fd, data))
        cpu = data
        return len(data)

    with (
        patch.object(host, "os") as system,
        patch.object(host.DelegatedGroups, "_read", staticmethod(read)),
    ):
        system.O_NOFOLLOW = 2
        system.O_WRONLY = 1
        system.fstat.side_effect = lambda fd: SimpleNamespace(st_dev=1, st_ino=fd)
        system.path.samestat.return_value = True
        system.open.side_effect = [20, 21, 22, PermissionError(), PermissionError(), 23, 24]
        system.pwrite.side_effect = write
        groups = host.DelegatedGroups(directories)
        assert set(groups.apply("B").values()) == {"ok"}
        assert set(groups.apply("C").values()) == {"ok"}
        assert writes == [(20, static), (22, lifted)]
        result = groups.apply(requested)
        assert result.pop("stream") == "unavailable"
        assert set(result.values()) == {"ok"}
        assert writes[-1] == (20, static)
        assert groups.apply("C")["stream"] == "unavailable"
        assert cpu == static
        assert groups.apply("B")["stream"] == "ok"
        assert groups.apply("C")["stream"] == "ok"
        assert writes[-1] == (24, lifted)
        assert all(data == static for fd, data in writes if fd == 20)
        assert system.open.call_args_list == [call("cpu.max", 3, dir_fd=stream)] * 7
        groups.close()
        groups.close()
        assert system.close.call_args_list == [call(fd) for fd in (21, 22, 23, 24, 20)]


@pytest.mark.parametrize("fault", ["open", "replaced", "short", "readback"])
def test_no_expansion_without_proven_static_write(fault: str) -> None:
    from autplay.runtime import dispatch_host as host

    with patch.object(host, "os") as system, patch.object(host.DelegatedGroups, "_read") as read:
        system.O_NOFOLLOW = 2
        system.O_WRONLY = 1
        system.fstat.side_effect = lambda fd: SimpleNamespace(st_dev=1, st_ino=fd)
        system.path.samestat.return_value = fault != "replaced"
        system.open.side_effect = [PermissionError()] if fault == "open" else [20, 21]
        system.pwrite.return_value = 1 if fault == "short" else len(b"100000 100000")
        read.side_effect = ["populated 1", "100000 100000", "max 100000"] + [""] * len(host.PROFILE)
        groups = host.DelegatedGroups({key: i for i, key in enumerate(host.PROFILE)})
        assert groups.apply("C")["stream"] == "unavailable"
        assert system.pwrite.call_args_list == (
            [] if fault in ("open", "replaced") else [call(20, b"100000 100000", 0)]
        )
        groups.close()
