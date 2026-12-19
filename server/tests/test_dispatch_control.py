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
