"""Linux I/O admission and shared systemd slice for the optional QA167 guard."""

import os
import stat
import subprocess
from pathlib import Path
from typing import Any

SLICE = "autplayqa167.slice"
PRESSURE = Path("/proc/pressure/io")
MEMBERSHIP = Path("/proc/self/cgroup")
LIMITS = Path("/sys/fs/cgroup") / SLICE / "io.max"
BLOCK = Path("/sys/dev/block")


class IoPause(Exception):
    """Wait for a healthy host without marking the current recording as failed."""

    def __init__(self, status: str, **details: Any) -> None:
        super().__init__(status)
        self.details = {"status": status, **details}


def _settings(config: dict[str, Any]) -> dict[str, Any] | None:
    guard = config.get("io_guard", False)
    if guard is False:
        return None
    fields = {"device", "some_pct", "full_pct", "allow_missing_psi"}
    if not isinstance(guard, dict) or guard.keys() - fields:
        raise IoPause("io_config_invalid")
    for key in ("some_pct", "full_pct"):
        value = guard.get(key, 1)
        if type(value) not in (int, float) or not 0 < value <= 100:
            raise IoPause("io_config_invalid")
    if type(guard.get("allow_missing_psi", False)) is not bool:
        raise IoPause("io_config_invalid")
    if "device" in guard and (
        not isinstance(guard["device"], str) or not guard["device"].startswith("/dev/")
    ):
        raise IoPause("io_config_invalid")
    return guard


def _pressure() -> dict[str, float]:
    result: dict[str, float] = {}
    for line in PRESSURE.read_text(encoding="ascii").splitlines():
        name, *fields = line.split()
        if name not in ("some", "full"):
            continue
        values = dict(field.split("=", 1) for field in fields)
        if len(values) != len(fields):
            raise ValueError("Duplicate PSI field")
        for seconds in (10, 60):
            number = float(values[f"avg{seconds}"])
            key = f"{name}{seconds}"
            if not 0 <= number <= 100 or key in result:
                raise ValueError("Invalid PSI sample")
            result[key] = number
    if len(result) != 4:
        raise ValueError("Incomplete PSI sample")
    return result


def _number(device: int) -> str:
    return f"{os.major(device)}:{os.minor(device)}"


def _budget(config: dict[str, Any], device: str) -> dict[str, int | str]:
    # Never change cgroup settings. An operator must provision the dedicated slice.
    group = MEMBERSHIP.read_text(encoding="ascii").splitlines()
    if not any(line.startswith(f"0::/{SLICE}/") for line in group):
        raise ValueError("Watcher outside QA167 slice")
    disk = Path(device).resolve(strict=True)
    info = disk.stat()
    if not disk.is_relative_to("/dev") or not stat.S_ISBLK(info.st_mode):
        raise ValueError("Expected a block device")
    number = _number(info.st_rdev)
    parent = (BLOCK / number).resolve(strict=True)
    if (parent / "partition").exists():
        raise ValueError("Expected a whole disk")
    for name in ("state", "objects", "inference", "packages"):
        fs = (BLOCK / _number(Path(config[name]).stat().st_dev)).resolve(strict=True)
        if fs != parent and not (fs.parent == parent and (fs / "partition").is_file()):
            raise ValueError("Unexpected QA167 filesystem")
    for row in LIMITS.read_text(encoding="ascii").splitlines():
        key, *fields = row.split()
        if key == number:
            values = dict(field.split("=", 1) for field in fields)
            read, write = int(values["rbps"]), int(values["wbps"])
            if read > 0 and write > 0:
                return {"device": key, "rbps": read, "wbps": write}
    raise ValueError("No QA167 disk limits")


def check_io(config: dict[str, Any]) -> dict[str, Any]:
    guard = _settings(config)
    if guard is None:
        return {}
    sample: dict[str, Any] = {}
    if "device" in guard:
        try:
            sample.update(_budget(config, guard["device"]))
        except (OSError, ValueError, KeyError) as error:
            raise IoPause("io_budget_unavailable") from error
    try:
        sample.update(_pressure())
    except (OSError, KeyError, ValueError) as error:
        if not guard.get("allow_missing_psi"):
            raise IoPause("io_psi_unavailable", io=sample) from error
        sample["psi_unavailable"] = True
        return sample
    for name, default in (("some", 20), ("full", 10)):
        if max(sample[name + "10"], sample[name + "60"]) >= guard.get(name + "_pct", default):
            raise IoPause("io_busy", io=sample)
    return sample


def container_limits(config: dict[str, Any]) -> list[str]:
    if "device" not in check_io(config):
        return []
    try:
        driver = subprocess.check_output(
            ["docker", "info", "--format", "{{.CgroupDriver}} {{.CgroupVersion}}"],
            timeout=10,
            stderr=subprocess.DEVNULL,
        )
    except (OSError, subprocess.SubprocessError) as error:
        raise IoPause("io_budget_unavailable") from error
    if driver.strip() != b"systemd 2":
        raise IoPause("io_budget_unavailable")
    return [f"--cgroup-parent={SLICE}"]
