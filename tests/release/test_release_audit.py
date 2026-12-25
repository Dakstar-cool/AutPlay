import hashlib
import importlib
import json
import subprocess
import sys
from pathlib import Path
from types import ModuleType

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
    (evidence_directory / "P14_RELEASE_BUILD.json").write_text(
        json.dumps(
            {
                "status": "PASS",
                "android": {"dev_signed_rc_sha256": expected_hash},
                "device": {"physical_samsung_a55": True},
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

    expected.write_bytes(b"replaced-after-build")
    with pytest.raises(RuntimeError, match="does not match P14 release-build evidence"):
        p14_release_audit._android_smoke_apk(evidence_directory, apksigner)


def test_release_status_passes_only_for_a_physical_samsung_a55() -> None:
    assert p14_release_audit._release_status({"physical_samsung_a55": True}) == "PASS"
    assert p14_release_audit._release_status({"physical_samsung_a55": False}) == (
        "PASS_WITH_PHYSICAL_DEVICE_GATE_REPORTED_SEPARATELY"
    )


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
