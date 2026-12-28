import hashlib
import importlib
import json
import subprocess
import sys
from pathlib import Path
from types import ModuleType, SimpleNamespace

import pytest


def _load_release_audit() -> ModuleType:
    repository_root = Path(__file__).resolve().parents[2]
    sys.path.insert(0, str(repository_root))
    try:
        return importlib.import_module("scripts.p14_release_audit")
    finally:
        sys.path.remove(str(repository_root))


p14_release_audit = _load_release_audit()


def test_cuda_metapackage_license_evidence_retains_gpu_publication_review() -> None:
    row: dict[str, object] = {
        "license_expression": None,
        "license": None,
        "classifiers": [],
    }
    evidence = p14_release_audit._python_license_evidence(
        row,
        name="cuda-toolkit",
        version="13.0.3.0",
    )

    assert evidence == [
        "Proprietary NVIDIA CUDA Toolkit terms (dependency-only meta-package; "
        "source-verified at https://docs.nvidia.com/cuda/archive/13.0.3/eula/index.html; "
        "wheel SHA256 d693caaa261214ddd7dbb60d68e71cbed884e68c2be7509778f3051da0b91c3f)"
    ]
    assert p14_release_audit._license_review(evidence) == (
        "PROPRIETARY_GPU_DISTRIBUTION_REVIEW_REQUIRED"
    )
    for name, version in (("cuda-toolkit", "13.0.4.0"), ("unreviewed-toolkit", "13.0.3.0")):
        with pytest.raises(RuntimeError, match="license metadata is missing"):
            p14_release_audit._python_license_evidence(row, name=name, version=version)


def test_python_license_override_is_pinned_to_the_reviewed_source_version() -> None:
    row: dict[str, object] = {
        "license_expression": None,
        "license": None,
        "classifiers": [],
    }

    assert p14_release_audit._python_license_evidence(
        row,
        name="yandex-music-downloader",
        version="3.5.5",
    ) == [
        "MIT (source-verified at "
        "https://github.com/llistochek/yandex-music-downloader/blob/"
        "9d33d6aaefae3cb882d02822e59cf0796c33a651/LICENSE)"
    ]
    with pytest.raises(RuntimeError, match="license metadata is missing"):
        p14_release_audit._python_license_evidence(
            row,
            name="yandex-music-downloader",
            version="3.5.6",
        )


def test_tokenizers_license_fallback_only_covers_the_verified_python_release() -> None:
    evidence = p14_release_audit._python_license_evidence
    assert evidence({}, name="tokenizers", version="1.0.0") == [
        "Apache-2.0 (source-verified at https://github.com/huggingface/tokenizers/blob/"
        "e052d36970e84c51e8e7763688c0ef089f849b52/LICENSE; "
        "sdist SHA256 dfac5a1cc74865e04dce81441ee8fefa74c9dc3bc83756575e6508efa31022b7)"
    ]
    assert evidence({"license_expression": "MIT"}, name="tokenizers", version="1.0.0") == ["MIT"]
    for name, version in (("tokenizers", "1.0.1"), ("other-tokenizers", "1.0.0")):
        with pytest.raises(RuntimeError, match="license metadata is missing"):
            evidence({}, name=name, version=version)


def test_android_smoke_requires_the_dev_signed_rc_artifact(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(p14_release_audit, "REPOSITORY_ROOT", tmp_path)

    debug_apk = tmp_path / "apps" / "android" / "build" / "outputs" / "apk" / "debug"
    debug_apk.mkdir(parents=True)
    (debug_apk / "android-debug.apk").write_bytes(b"different-debug-signing-key")

    with pytest.raises(RuntimeError, match="dev-signed RC APK is missing"):
        p14_release_audit._android_smoke_apk(tmp_path, tmp_path / "apksigner.bat")


def test_android_smoke_selects_the_dev_signed_rc_artifact(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(p14_release_audit, "REPOSITORY_ROOT", tmp_path)
    expected = tmp_path / "docs" / "release" / "artifacts" / "autplay-rc1-dev-signed.apk"
    expected.parent.mkdir(parents=True)
    expected.write_bytes(b"dev-signed-rc")
    expected_hash = hashlib.sha256(expected.read_bytes()).hexdigest()
    evidence_directory = tmp_path / "evidence"
    evidence_directory.mkdir()
    build_path = evidence_directory / "P14_RELEASE_BUILD.json"
    device = {
        "physical_samsung_a55": True,
        "manufacturer": "Samsung",
        "model": "SM-A556E",
        "emulator": False,
        "disposable_emulator_package_reinstalled": False,
        "status": "PASS",
        "install": "PASS",
        "process_restart": "PASS",
        "background_transition": "PASS",
        "process_death_observed": "PASS",
        "battery_optimization_bypass_requested": False,
    }
    build_path.write_text(
        json.dumps(
            {
                "status": "PASS",
                "android": {"dev_signed_rc_sha256": expected_hash},
                "device": device,
            }
        ),
        encoding="utf-8",
    )
    apksigner = tmp_path / "apksigner.bat"
    apksigner.write_text("test", encoding="utf-8")
    monkeypatch.setattr(
        p14_release_audit,
        "_run",
        lambda _arguments: (
            "Verified using v2 scheme (APK Signature Scheme v2): true\n"
            "Verified using v3 scheme (APK Signature Scheme v3): true\n"
        ),
    )

    assert p14_release_audit._android_smoke_apk(evidence_directory, apksigner) == expected

    original = build_path.read_text(encoding="utf-8")
    for field in device:
        partial = json.loads(original)
        del partial["device"][field]
        build_path.write_text(json.dumps(partial), encoding="utf-8")
        with pytest.raises(RuntimeError, match="physical A55 PASS"):
            p14_release_audit._android_smoke_apk(evidence_directory, apksigner)
    for field, value in {
        "emulator": True,
        "disposable_emulator_package_reinstalled": True,
        "manufacturer": "unrelated",
        "model": "not an A55",
    }.items():
        invalid = json.loads(original)
        invalid["device"][field] = value
        build_path.write_text(json.dumps(invalid), encoding="utf-8")
        with pytest.raises(RuntimeError, match="physical A55 PASS"):
            p14_release_audit._android_smoke_apk(evidence_directory, apksigner)
    build_path.write_text(original, encoding="utf-8")
    expected.write_bytes(b"replaced-after-build")
    with pytest.raises(RuntimeError, match="does not match P14 release-build evidence"):
        p14_release_audit._android_smoke_apk(evidence_directory, apksigner)


_APP = "mResumedActivity: ActivityRecord{a01 u0 app.autplay/.MainActivity t12}"
_HOME = "mResumedActivity: ActivityRecord{b02 u0 com.android.launcher/.Home t3}"
_MODERN = "  topResumedActivity=ActivityRecord{c03 u0 app.autplay/.MainActivity t12}"
_PACKAGE = (
    "  Package [app.autplay] (d04):\n"
    "    requested permissions:\n"
    "      android.permission.ACCESS_NETWORK_STATE\n"
    "    install permissions:\n"
)


def _mock_device(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    observed: list[str] | None = None,
    /,
    **values: str,
) -> dict[str, object]:
    adb = tmp_path / "fake-adb"
    apk = tmp_path / "fixture"
    adb.write_bytes(b"fixture")
    if "missing" not in values:
        apk.write_bytes(b"fixture")
    phase = "installed"

    def run(argv: list[str], *, check: bool, **_kwargs: object) -> subprocess.CompletedProcess[str]:
        nonlocal phase
        assert argv[0] == str(adb)
        if argv[1:] == ["devices"]:
            return subprocess.CompletedProcess(argv, 0, "List of devices attached\nmock\tdevice\n")
        assert argv[1:3] == ["-s", "mock"]
        err = ""
        rc = 0
        match argv[3:]:
            case ["shell", "getprop", name]:
                output = {
                    "ro.product.manufacturer": values.get("manufacturer", "samsung"),
                    "ro.product.model": values.get("model", "SM-A556E"),
                    "ro.product.device": "a55x",
                    "ro.build.version.sdk": "36",
                    "ro.product.cpu.abi": "arm64-v8a",
                    "ro.hardware": "s5e8845",
                    "ro.kernel.qemu": values.get("qemu", "0"),
                }[name]
            case ["install", "-r", "-t", path] if path == str(apk):
                err = values.get("install_error", "")
                output = values.get("install", "Performing Streamed Install\nSuccess\n")
            case ["shell", "am", "start", "-W", "-n", "app.autplay/.MainActivity"]:
                phase = "restart" if phase == "stopped" else "first"
                output = values.get(phase + "_start", "Status: ok\nComplete\n")
            case [
                "shell",
                "am",
                "start",
                "-W",
                "-a",
                "android.intent.action.MAIN",
                "-c",
                "android.intent.category.HOME",
            ]:
                phase = "background"
                output = values.get("home_start", "Status: ok\nComplete\n")
            case ["shell", "pidof", "app.autplay"] if phase == "stopped":
                rc = int(values.get("exit", "1"))
                err = values.get("error", "")
                output = values.get("survivor", "")
            case ["shell", "pidof", "app.autplay"]:
                output = values.get(phase + "_pid", "456" if phase == "restart" else "123")
            case ["shell", "dumpsys", "activity", "activities"]:
                if observed is not None:
                    observed.append(phase)
                output = values.get(phase, _HOME if phase == "background" else _APP)
            case ["shell", "dumpsys", "package", "app.autplay"]:
                output = values.get("package", _PACKAGE)
            case ["shell", "am", "force-stop", "app.autplay"]:
                phase = "stopped"
                output = ""
            case _:
                raise AssertionError(argv)
        result = subprocess.CompletedProcess(argv, rc, output, err)
        if check:
            result.check_returncode()
        return result

    monkeypatch.setattr(p14_release_audit, "REPOSITORY_ROOT", tmp_path)
    monkeypatch.setattr(
        p14_release_audit,
        "subprocess",
        SimpleNamespace(run=run, CalledProcessError=subprocess.CalledProcessError),
    )
    evidence: dict[str, object] = p14_release_audit._android_device_evidence(
        adb, apk, device_serial="mock", allow_disposable_emulator_reinstall=False
    )
    return evidence


def test_release_status_passes_only_for_a_physical_samsung_a55(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    observed: list[str] = []
    evidence = _mock_device(tmp_path, monkeypatch, observed)
    assert p14_release_audit._release_status(evidence) == "PASS"
    assert observed == ["first", "background", "restart"]
    pending = "PASS_WITH_PHYSICAL_DEVICE_GATE_REPORTED_SEPARATELY"
    assert p14_release_audit._release_status({"physical_samsung_a55": True}) == pending
    assert p14_release_audit._release_status(evidence | {"background_transition": ""}) == pending
    for field in ("is_emulator", "disposable_emulator_package_reinstalled"):
        assert p14_release_audit._release_status(evidence | {field: True}) == pending
    assert (
        p14_release_audit._release_status(_mock_device(tmp_path, monkeypatch, qemu="1")) == pending
    )


def test_android_smoke_accepts_multiple_displays_and_distinct_packages(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    other = _APP.replace("app.autplay/", "app.autplay.qa/")
    evidence = _mock_device(
        tmp_path,
        monkeypatch,
        first=_HOME + "\n" + _MODERN,
        background="mResumedActivity: null\n" + other + "\n" + _HOME,
        restart="  ResumedActivity: ActivityRecord{d04 u0 app.autplay/.MainActivity t14}",
    )
    assert p14_release_audit._release_status(evidence) == "PASS"


@pytest.mark.parametrize(
    ("model", "expected"),
    [
        ("SM-A556B/DS", True),
        ("SM-A5560", True),
        ("Galaxy A55", True),
        ("Samsung Galaxy A55 5G", True),
        ("not an A55", False),
        ("SM-A550E", False),
        ("SM-A556E-not-original", False),
        ("Galaxy A550", False),
    ],
)
def test_android_smoke_matches_full_model_name(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, model: str, expected: bool
) -> None:
    evidence = _mock_device(tmp_path, monkeypatch, model=model)
    assert evidence["physical_samsung_a55"] is expected
    assert (p14_release_audit._release_status(evidence) == "PASS") is expected
    if not expected:
        fake = evidence | {"physical_samsung_a55": True, "status": "PASS"}
        assert p14_release_audit._release_status(fake) != "PASS"


@pytest.mark.parametrize(
    ("field", "response"),
    [
        ("install", ""),
        ("install", "Failure [INSTALL_FAILED_VERSION_DOWNGRADE]"),
        ("install", "Success\nFailure [INSTALL_FAILED_VERSION_DOWNGRADE]"),
        ("install_error", "adb: failed to install"),
        ("first_start", "Error: Activity not started"),
        ("first", _HOME),
        ("first", _APP.replace("app.autplay/", "app.autplay.qa/")),
        ("first_pid", "adb: device offline"),
        ("home_start", "Status: timeout"),
        ("background", ""),
        ("background", "mResumedActivity: null"),
        ("background", "mLastResumedActivity: " + _HOME.split(": ")[1]),
        ("background", _HOME + "\n" + _MODERN),
        ("background", _MODERN + "\n" + _HOME),
        ("background", _HOME + "\n  mTopResumedActivity=ActivityRecord{...}"),
        ("background", _HOME + "\n  mTopResumedActivity=" + _APP.split(": ")[1]),
        ("background_pid", "777"),
        ("package", ""),
        ("package", _PACKAGE.split("    install permissions:")[0]),
        ("package", _PACKAGE.replace("[app.autplay]", "[app.autplay.qa]")),
        ("package", _PACKAGE + " android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"),
        ("exit", "0"),
        ("exit", "2"),
        ("error", "adb: device offline"),
        ("survivor", "123"),
        ("restart_start", ""),
        ("restart_pid", "123"),
        ("restart", _HOME),
    ],
    ids=[
        "empty-install",
        "failed-install",
        "contradictory-install",
        "install-stderr",
        "failed-launch",
        "first-other",
        "first-near-package",
        "invalid-pid",
        "failed-home",
        "empty-activities",
        "null-activities",
        "history-only",
        "second-display",
        "first-display",
        "malformed-other-display",
        "top-resumed",
        "lost-before-stop",
        "empty-package",
        "truncated-package",
        "wrong-package",
        "battery-bypass",
        "empty-pid-success",
        "pid-command-failed",
        "pid-transport-failed",
        "process-survived",
        "empty-restart",
        "reused-pid",
        "restart-other",
    ],
)
def test_android_smoke_rejects_unconfirmed_observations(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, field: str, response: str
) -> None:
    with pytest.raises(RuntimeError, match="Android RC"):
        _mock_device(tmp_path, monkeypatch, **{field: response})


@pytest.mark.parametrize("field", ["missing", "manufacturer", "model"])
def test_android_smoke_missing_input_never_qualifies_by_model(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, field: str
) -> None:
    evidence = _mock_device(tmp_path, monkeypatch, **{field: ""})
    assert evidence["status"] == "UNAVAILABLE"
    assert p14_release_audit._release_status(evidence) != "PASS"


def test_physical_install_failure_never_uninstalls_or_clears_data(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(p14_release_audit, "REPOSITORY_ROOT", tmp_path)
    adb = tmp_path / "adb.exe"
    apk = tmp_path / "rc.apk"
    adb.write_bytes(b"adb")
    apk.write_bytes(b"apk")
    calls: list[list[str]] = []

    def fake_run(arguments: list[str], *, env: dict[str, str] | None = None) -> str:
        del env
        calls.append(arguments)
        if arguments[-1] == "devices":
            return "List of devices attached\nphysical-serial\tdevice\n"
        if "getprop" in arguments:
            property_name = arguments[-1]
            return {
                "ro.product.manufacturer": "samsung",
                "ro.product.model": "SM-A556E",
                "ro.product.device": "a55x",
                "ro.build.version.sdk": "36",
                "ro.product.cpu.abi": "arm64-v8a",
                "ro.hardware": "s5e8845",
                "ro.kernel.qemu": "0",
            }[property_name]
        if "install" in arguments:
            raise subprocess.CalledProcessError(
                1,
                arguments,
                stderr="INSTALL_FAILED_UPDATE_INCOMPATIBLE",
            )
        raise AssertionError(f"unexpected command: {arguments}")

    monkeypatch.setattr(p14_release_audit, "_run", fake_run)
    with pytest.raises(subprocess.CalledProcessError):
        p14_release_audit._android_device_evidence(
            adb,
            apk,
            device_serial="physical-serial",
            allow_disposable_emulator_reinstall=True,
        )

    flattened = " ".join(part for arguments in calls for part in arguments)
    assert "uninstall" not in flattened
    assert "pm clear" not in flattened


def test_main_returns_nonzero_when_physical_gate_is_incomplete(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(
        p14_release_audit,
        "run",
        lambda *_args, **_kwargs: {
            "status": "PASS_WITH_PHYSICAL_DEVICE_GATE_REPORTED_SEPARATELY",
            "artifacts": [],
            "android_device": {"status": "UNAVAILABLE"},
        },
    )
    monkeypatch.setattr(
        sys,
        "argv",
        [
            "p14_release_audit.py",
            "--output-directory",
            str(tmp_path),
            "--java-home",
            str(tmp_path),
            "--android-home",
            str(tmp_path),
        ],
    )

    assert p14_release_audit.main() == 1
