"""Synthetic Linux pressure, sysfs and cgroup v2 samples. No Docker or host mutations."""

import stat
import subprocess
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest.mock import Mock

import pytest

from scripts import qa167_io as io

CALM = "some avg10=0.1 avg60=2.3 avg300=4 total=123\nfull avg60=1 avg10=0 total=1\n"


@pytest.fixture
def pressure(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    path = tmp_path / "pressure"
    monkeypatch.setattr(io, "PRESSURE", path)
    return path


def test_missing_pressure_requires_explicit_override(pressure: Path) -> None:
    assert not pressure.exists()
    assert io.check_io({}) == io.check_io({"io_guard": False}) == {}
    with pytest.raises(io.IoPause, match="io_psi_unavailable"):
        io.check_io({"io_guard": {}})
    assert io.check_io({"io_guard": {"allow_missing_psi": True}}) == {"psi_unavailable": True}


@pytest.mark.parametrize("bad", ["", "full avg60=0 avg10=1", "nan", "-1", "inf", "101"])
def test_corrupt_pressure_waits(pressure: Path, bad: str) -> None:
    pressure.write_text(CALM.replace("0.1", bad))
    with pytest.raises(io.IoPause, match="io_psi_unavailable"):
        io.check_io({"io_guard": {}})


@pytest.mark.parametrize(
    "guard",
    [True, None, {"some_pct": 0}, {"full_pct": True}, {"device": ""}, {"ful_pct": 1}],
)
def test_invalid_config_cannot_silently_disable_guard(guard: Any) -> None:
    with pytest.raises(io.IoPause, match="io_config_invalid"):
        io.check_io({"io_guard": guard})


@pytest.mark.parametrize(
    ("field", "high"),
    [("avg10=0.1", "avg10=20"), ("avg60=2.3", "avg60=60.05"), ("avg60=1", "avg60=49.53")],
)
def test_pressure_thresholds(pressure: Path, field: str, high: str) -> None:
    pressure.write_text(CALM.replace(field, high))
    with pytest.raises(io.IoPause, match="io_busy"):
        io.check_io({"io_guard": {}})
    assert io.check_io({"io_guard": {"some_pct": 85, "full_pct": 80}})["full10"] == 0


@pytest.fixture
def budget(tmp_path: Path, monkeypatch: pytest.MonkeyPatch, pressure: Path) -> dict[str, Any]:
    pressure.write_text(CALM)
    monkeypatch.setattr(io, "MEMBERSHIP", tmp_path / "membership")
    io.MEMBERSHIP.write_text("0::/autplayqa167.slice/qa.service\n")
    monkeypatch.setattr(io, "LIMITS", tmp_path / "limits")
    io.LIMITS.write_text("8:0 rbps=33554432 wbps=8388608 riops=max wiops=max\n")
    # Model /sys/dev/block links, including partitions, even without symlink privileges.
    disk = tmp_path / "sys" / "devices" / "block" / "sda"
    partition = disk / "sda2"
    partition.mkdir(parents=True)
    (partition / "partition").write_text("2")
    selected = Mock(st_mode=stat.S_IFBLK, st_rdev=80)
    original_stat = Path.stat
    original_resolve = Path.resolve

    def resolve(path: Path, **kwargs: Any) -> Path:
        if path == Path("/dev/sda"):
            return path
        # Windows parses a single digit followed by ':' as a drive prefix.
        devices = {"8:0": disk, "8:2": partition, "8:16": tmp_path / "sdb"}
        if path.parent == io.BLOCK:
            return devices[path.name]
        if str(path) in devices:
            return devices[str(path)]
        return original_resolve(path, **kwargs)

    def fake_stat(path: Path, **kwargs: Any) -> Any:
        if path == Path("/dev/sda"):
            return selected
        if path == tmp_path / "runtime":
            return SimpleNamespace(st_dev=82)
        if path == tmp_path / "external":
            return SimpleNamespace(st_dev=816)
        return original_stat(path, **kwargs)

    monkeypatch.setattr(Path, "stat", fake_stat)
    monkeypatch.setattr(Path, "resolve", resolve)
    monkeypatch.setattr(io, "_number", {80: "8:0", 82: "8:2", 816: "8:16"}.__getitem__)
    config: dict[str, Any] = dict.fromkeys(
        ("state", "objects", "inference", "packages"), str(tmp_path / "runtime")
    )
    config["io_guard"] = {"device": "/dev/sda"}
    return config


def test_budget_uses_selected_disk_for_service_and_container(
    budget: dict[str, Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    info = Mock(return_value=b"systemd 2\n")
    monkeypatch.setattr(subprocess, "check_output", info)
    assert io.check_io(budget) == {
        "some10": 0.1,
        "some60": 2.3,
        "full10": 0,
        "full60": 1,
        "device": "8:0",
        "rbps": 33554432,
        "wbps": 8388608,
    }
    assert io.container_limits(budget) == ["--cgroup-parent=autplayqa167.slice"]
    info.return_value = b"cgroupfs 2"
    with pytest.raises(io.IoPause, match="io_budget_unavailable"):
        io.container_limits(budget)
    info.side_effect = subprocess.TimeoutExpired("docker", 10)
    with pytest.raises(io.IoPause, match="io_budget_unavailable"):
        io.container_limits(budget)


@pytest.mark.parametrize("fault", ["wrong_disk", "outside", "missing", "unlimited", "partition"])
def test_wrong_or_incomplete_limits_block_even_with_psi_override(
    budget: dict[str, Any], tmp_path: Path, fault: str
) -> None:
    budget["io_guard"]["allow_missing_psi"] = True
    if fault == "wrong_disk":
        budget["objects"] = str(tmp_path / "external")
    elif fault == "outside":
        io.MEMBERSHIP.write_text("0::/autplayqa167.slice2/qa.service\n")
    elif fault == "missing":
        io.LIMITS.write_text("8:2 rbps=10 wbps=10\n")
    elif fault == "unlimited":
        io.LIMITS.write_text("8:0 rbps=10 wbps=max\n")
    else:
        (tmp_path / "sys/devices/block/sda/partition").touch()
    with pytest.raises(io.IoPause, match="io_budget_unavailable"):
        io.container_limits(budget)
