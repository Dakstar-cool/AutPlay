"""Test the PowerShell build adapter with a synthetic file and no device commands."""

import hashlib
import importlib
import json
import sys
from pathlib import Path
from typing import Any
from unittest.mock import Mock

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
try:
    smoke = importlib.import_module("scripts.p14_android_smoke")
finally:
    sys.path.pop(0)


@pytest.fixture
def device(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> tuple[Path, Mock, list[str]]:
    apk = tmp_path / "docs/release/artifacts/autplay-rc1-dev-signed.apk"
    apk.parent.mkdir(parents=True)
    apk.write_bytes(b"synthetic build binding for an offline test")
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    observer = Mock(
        return_value={
            "status": "PASS",
            "tested_apk_sha256": digest,
            "serial_hash": "a" * 64,
            "manufacturer": "samsung",
            "model": "SM-A556E",
            "sdk": "35",
            "is_emulator": False,
            "install": "PASS",
            "install_result": "Success",
            "launch_restart_smoke": "PASS",
            "background_transition": "PASS",
            "battery_optimization_bypass_requested": False,
            "process_death_observed": "PASS",
            "physical_samsung_a55": True,
            "disposable_emulator_package_reinstalled": False,
        }
    )
    monkeypatch.setattr(smoke.audit, "REPOSITORY_ROOT", tmp_path)
    monkeypatch.setattr(smoke.audit, "_android_device_evidence", observer)
    return apk, observer, ["--adb", "unused-adb", "--apk-sha256", digest]


def test_build_keeps_device_schema_and_binds_the_requested_serial(
    device: tuple[Path, Mock, list[str]], capsys: pytest.CaptureFixture[str]
) -> None:
    apk, observer, args = device
    assert smoke.main([*args, "--device-serial=synthetic-serial"]) == 0
    observer.assert_called_once_with(
        Path("unused-adb"),
        apk,
        device_serial="synthetic-serial",
        allow_disposable_emulator_reinstall=False,
    )
    output = capsys.readouterr().out
    assert "synthetic-serial" not in output
    assert json.loads(output) == {
        "status": "PASS",
        "serial_sha256": "a" * 64,
        "manufacturer": "samsung",
        "model": "SM-A556E",
        "sdk": "35",
        "emulator": False,
        "install": "PASS",
        "process_restart": "PASS",
        "background_transition": "PASS",
        "battery_optimization_bypass_requested": False,
        "process_death_observed": "PASS",
        "physical_samsung_a55": True,
        "disposable_emulator_package_reinstalled": False,
    }


@pytest.mark.parametrize(
    ("field", "bad"),
    [
        ("is_emulator", True),
        ("install", "FAILED"),
        ("disposable_emulator_package_reinstalled", True),
        ("tested_apk_sha256", "0" * 64),
        ("launch_restart_smoke", "UNAVAILABLE"),
        ("background_transition", "FAILED"),
        ("process_death_observed", "UNKNOWN"),
        ("battery_optimization_bypass_requested", True),
        ("physical_samsung_a55", 1),
    ],
)
def test_incomplete_observations_never_pass_the_build(
    device: tuple[Path, Mock, list[str]], field: str, bad: Any
) -> None:
    _, observer, args = device
    observer.return_value[field] = bad
    with pytest.raises(RuntimeError, match="Incomplete"):
        smoke.main(args)


def test_wrong_artifact_is_rejected_before_device_access(
    device: tuple[Path, Mock, list[str]],
) -> None:
    apk, observer, args = device
    apk.write_bytes(b"changed")
    with pytest.raises(RuntimeError, match="before device checks"):
        smoke.main(args)
    observer.assert_not_called()


def test_changed_artifact_after_observation_cannot_be_reported(
    device: tuple[Path, Mock, list[str]],
) -> None:
    apk, observer, args = device

    def replace_apk(*_args: object, **_kwargs: object) -> object:
        apk.write_bytes(b"changed while checking")
        return observer.return_value

    observer.side_effect = replace_apk
    with pytest.raises(RuntimeError, match="changed development APK"):
        smoke.main(args)


def test_no_device_is_pending_unless_one_was_explicitly_required(
    device: tuple[Path, Mock, list[str]], capsys: pytest.CaptureFixture[str]
) -> None:
    _, observer, args = device
    observer.return_value = {"status": "UNAVAILABLE", "reason": "no_connected_device"}
    assert smoke.main(args) == 0
    assert json.loads(capsys.readouterr().out) == {"status": "UNAVAILABLE"}
    with pytest.raises(RuntimeError, match="unavailable"):
        smoke.main([*args, "--device-serial=wanted"])
    observer.return_value["reason"] = "multiple_devices_require_serial"
    with pytest.raises(RuntimeError, match="unavailable"):
        smoke.main(args)


def test_emulator_never_gives_a_physical_pass(
    device: tuple[Path, Mock, list[str]], capsys: pytest.CaptureFixture[str]
) -> None:
    _, observer, args = device
    observer.return_value.update(
        status="EMULATOR_OR_NON_A55_PASS",
        physical_samsung_a55=False,
        is_emulator=True,
        disposable_emulator_package_reinstalled=True,
    )
    assert smoke.main([*args, "--allow-disposable-emulator-reinstall"]) == 0
    output = json.loads(capsys.readouterr().out)
    assert output["status"] == "NON_A55_DEVICE_PASS"
    assert output["physical_samsung_a55"] is False
    assert observer.call_args.kwargs["allow_disposable_emulator_reinstall"] is True
