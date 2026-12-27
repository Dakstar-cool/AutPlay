"""Write the P14 build's device evidence using the same observations as the local audit."""

import argparse
import json
from collections.abc import Sequence
from pathlib import Path
from typing import Any

from scripts import p14_release_audit as audit


def build_observations(
    adb: Path, expected_hash: str, *, serial: str | None, allow_reinstall: bool
) -> dict[str, Any]:
    apk = audit.REPOSITORY_ROOT / "docs/release/artifacts/autplay-rc1-dev-signed.apk"
    if not apk.is_file() or audit._sha256(apk) != expected_hash:
        raise RuntimeError("The signature-verified development RC changed before device checks")
    device = audit._android_device_evidence(
        adb,
        apk,
        device_serial=serial,
        allow_disposable_emulator_reinstall=allow_reinstall,
    )
    if device["status"] == "UNAVAILABLE":
        if serial is None and device["reason"] == "no_connected_device":
            return {"status": "UNAVAILABLE"}
        raise RuntimeError(f"Android device unavailable: {device['reason']}")
    physical = device["physical_samsung_a55"]
    if (
        type(physical) is not bool
        or device["status"] != ("PASS" if physical else "EMULATOR_OR_NON_A55_PASS")
        or device["tested_apk_sha256"] != expected_hash
        or audit._sha256(apk) != expected_hash
        or device["install"] != "PASS"
        or device["launch_restart_smoke"] != "PASS"
        or device["background_transition"] != "PASS"
        or device["process_death_observed"] != "PASS"
        or device["battery_optimization_bypass_requested"] is not False
        or (physical and not audit._physical_smoke_passed(device, build=False))
    ):
        raise RuntimeError("Incomplete Android RC observations or changed development APK")
    # Keep the existing P14_RELEASE_BUILD schema. Never include a raw serial or ADB output.
    return {
        "status": "PASS" if physical else "NON_A55_DEVICE_PASS",
        "serial_sha256": device["serial_hash"],
        "manufacturer": device["manufacturer"],
        "model": device["model"],
        "sdk": device["sdk"],
        "emulator": device["is_emulator"],
        "install": device["install"],
        "process_restart": device["launch_restart_smoke"],
        "background_transition": device["background_transition"],
        "battery_optimization_bypass_requested": device["battery_optimization_bypass_requested"],
        "process_death_observed": device["process_death_observed"],
        "physical_samsung_a55": physical,
        "disposable_emulator_package_reinstalled": device[
            "disposable_emulator_package_reinstalled"
        ],
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--adb", type=Path, required=True)
    parser.add_argument("--apk-sha256", required=True)
    parser.add_argument("--device-serial")
    parser.add_argument("--allow-disposable-emulator-reinstall", action="store_true")
    args = parser.parse_args(argv)
    device = build_observations(
        args.adb,
        args.apk_sha256,
        serial=args.device_serial,
        allow_reinstall=args.allow_disposable_emulator_reinstall,
    )
    print(json.dumps(device, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
