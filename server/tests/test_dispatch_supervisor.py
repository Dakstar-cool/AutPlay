"""Bounds and fail-closed paths of the independent quota writer supervisor."""

import os
import socket
from pathlib import Path
from unittest.mock import Mock, patch

import pytest
from autplay.runtime import dispatch_supervisor as hub
from autplay.runtime.dispatch_host import PROFILE, DelegatedGroups


def test_repeated_crashes_have_bounded_backoff() -> None:
    assert [hub.restart_delay(n) for n in range(1, 9)] == [0, 1, 2, 4, 8, 16, 30, 30]
    assert hub.restart_delay(10**6) == 30


def test_broken_channel_and_missing_ticks_are_distinct(monkeypatch: pytest.MonkeyPatch) -> None:
    supervisor = hub.Supervisor(Mock(spec=DelegatedGroups))
    parent, child = socket.socketpair()
    with parent, child:
        monkeypatch.setattr(hub, "HEARTBEAT_TIMEOUT", 0.05)
        child.sendall(b".")
        assert supervisor._monitor(parent) == "watch_timeout"
        child.close()
        assert supervisor._monitor(parent) == "watch_exit"


@pytest.mark.parametrize("requested", [False, True])
def test_parent_loss_and_stop_restore_before_database(requested: bool) -> None:
    groups = Mock(spec=DelegatedGroups)
    events = []
    groups.apply.side_effect = lambda mode: events.append(mode)
    parent, child = socket.socketpair()
    with (
        parent,
        child,
        patch.object(hub, "load_worker_settings"),
        patch.object(hub, "create_resource_control_engine"),
        patch.object(hub, "Watchdog") as factory,
    ):
        watch = factory.return_value
        watch.tick.side_effect = lambda: events.append(watch.reset_reason)
        if requested:
            parent.sendall(b"S")
        else:
            parent.close()
        hub.run_watch(groups, child, "watch_exit")
        assert events == [
            "watch_exit",
            "B",
            "supervisor_stopped" if requested else "supervisor_lost",
            "B",
        ]


@pytest.mark.parametrize("names", ["", "stream:stream", "stream:unknown"])
def test_activation_rejects_bad_names(monkeypatch: pytest.MonkeyPatch, names: str) -> None:
    monkeypatch.setenv("LISTEN_PID", str(os.getpid()))
    monkeypatch.setenv("LISTEN_FDS", str(len(names.split(":"))))
    monkeypatch.setenv("LISTEN_FDNAMES", names)
    with pytest.raises(ValueError):
        hub.service_groups()


def test_service_passes_only_named_profile_and_no_extra_authority() -> None:
    root = Path(__file__).resolve().parents[2]
    service = (root / "deploy/operations/autplay-dispatch-supervisor.service").read_text(
        encoding="utf-8"
    )
    lines = set(service.splitlines())
    assert {line for line in lines if line.startswith("OpenFile=")} == {
        f"OpenFile=/sys/fs/cgroup/autplay/{name}:{name}:read-only"
        for name in PROFILE
        if name != "metadata-worker"
    }
    assert {
        "NoNewPrivileges=yes",
        "CapabilityBoundingSet=",
        "Restart=always",
        "KillMode=mixed",
        "User=autplay-dispatch",
    } <= lines
    assert " supervise --systemd" in service and "docker.sock" not in service
