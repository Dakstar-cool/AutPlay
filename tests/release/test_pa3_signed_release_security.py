import json
import os
import re
import shutil
import subprocess
from pathlib import Path

import pytest

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
SCRIPT_PATH = REPOSITORY_ROOT / "scripts" / "build-pa3-signed-release.ps1"
ANDROID_BUILD_PATH = REPOSITORY_ROOT / "apps" / "android" / "build.gradle.kts"
EVIDENCE_INDEX_PATH = REPOSITORY_ROOT / "docs" / "release" / "PA3_ANDROID_SIGNING_EVIDENCE.json"


def _script() -> str:
    return SCRIPT_PATH.read_text(encoding="utf-8")


def test_plaintext_keystore_directory_is_owner_only_before_decryption() -> None:
    script = _script()

    protect_directory = script.index("Set-OwnerOnlyDirectoryAcl -LiteralPath $temporaryDirectory")
    decrypt = script.index("$decrypt = Invoke-NativeCapture $agePath")
    protect_plaintext = script.index("Set-OwnerOnlyFileAcl -LiteralPath $temporaryKeystore")
    inspect_plaintext = script.index("$keyListing = Invoke-NativeCapture $keytool")

    assert "SetAccessRuleProtection($true, $false)" in script
    assert protect_directory < decrypt < protect_plaintext < inspect_plaintext
    assert "SIGNING_TEMP_ACL_NOT_OWNER_ONLY" in script


def test_native_recovery_prompt_keeps_protected_decryption_and_abort_order() -> None:
    script = _script()
    protect_directory = script.index("Set-OwnerOnlyDirectoryAcl -LiteralPath $temporaryDirectory")
    native_decrypt = script.index("            Invoke-NativeRecoveryDecryption `")
    protect_plaintext = script.index("Set-OwnerOnlyFileAcl -LiteralPath $temporaryKeystore")
    inspect_plaintext = script.index("$keyListing = Invoke-NativeCapture $keytool")
    assert protect_directory < native_decrypt < protect_plaintext < inspect_plaintext
    assert "[switch]$NativeRecoveryPrompt" in script
    assert "if (-not $NativeRecoveryPrompt)" in script
    helper = script.split("function Invoke-NativeRecoveryDecryption {", 1)[1].split(
        "\nfunction ", 1
    )[0]
    assert "& $AgePath --decrypt --output $OutputPath $CiphertextPath" in helper
    assert "if (-not $? -or $LASTEXITCODE -ne 0)" in helper
    assert 'throw "SIGNER_DECRYPTION_FAILED"' in helper
    assert "$ErrorActionPreference = $previousPreference" in helper
    assert "Read-Host" not in helper.split("$previousPreference", 1)[1]
    assert "$env:" not in helper
    assert "2>&1" not in helper


@pytest.mark.skipif(os.name != "nt", reason="Windows PowerShell signing procedure")
def test_native_recovery_invocation_reports_failure_and_restores_error_mode(tmp_path: Path) -> None:
    powershell = shutil.which("powershell.exe")
    if powershell is None:
        pytest.skip("Windows PowerShell is unavailable")
    source = str(SCRIPT_PATH).replace("'", "''")
    harness = tmp_path / "native-recovery-test.ps1"
    harness.write_text(
        r"""
$ErrorActionPreference = 'Stop'
$tokens = $null
$parseErrors = $null
$ast = [System.Management.Automation.Language.Parser]::ParseFile(
    '__SOURCE__', [ref]$tokens, [ref]$parseErrors)
if ($parseErrors.Count) { throw 'SIGNER_PARSE_FAILED' }
$function = $ast.Find({ param($node)
    $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and
    $node.Name -ceq 'Invoke-NativeRecoveryDecryption'
}, $true)
. ([ScriptBlock]::Create($function.Extent.Text))
function Invoke-FakeAge {
    $script:received = @($args)
    $global:LASTEXITCODE = $script:fakeExit
}
foreach ($fakeExit in @(0, 7)) {
    $threw = $false
    try {
        Invoke-NativeRecoveryDecryption -AgePath Invoke-FakeAge `
            -CiphertextPath 'test encrypted.age' -OutputPath 'test output.p12'
    }
    catch {
        if ($_.Exception.Message -cne 'SIGNER_DECRYPTION_FAILED') { throw }
        $threw = $true
    }
    if ($threw -ne ($fakeExit -ne 0)) { throw 'EXIT_STATUS_IGNORED' }
    if ($ErrorActionPreference -ne 'Stop') { throw 'ERROR_MODE_NOT_RESTORED' }
    if (($received -join '|') -cne '--decrypt|--output|test output.p12|test encrypted.age') {
        throw 'NATIVE_ARGUMENTS_CHANGED'
    }
}
# A failed command launch must not reuse a previous successful native exit code.
$global:LASTEXITCODE = 0
$threw = $false
try {
    Invoke-NativeRecoveryDecryption -AgePath 'Nonexistent-Synthetic-Age-Command' `
        -CiphertextPath 'test encrypted.age' -OutputPath 'test output.p12'
}
catch { $threw = $true }
if (-not $threw) { throw 'COMMAND_LAUNCH_FAILURE_IGNORED' }
if ($ErrorActionPreference -ne 'Stop') { throw 'ERROR_MODE_NOT_RESTORED' }
Write-Output 'NATIVE_RECOVERY_CONTROL_FLOW_PASS'
""".replace("__SOURCE__", source),
        encoding="utf-8",
    )
    # PS7 -> Python -> PS5 otherwise inherits incompatible PS7 system modules.
    env = {key: value for key, value in os.environ.items() if key.upper() != "PSMODULEPATH"}
    result = subprocess.run(
        [
            powershell,
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "RemoteSigned",
            "-File",
            str(harness),
        ],
        env=env,
        capture_output=True,
        text=True,
        timeout=30,
    )
    assert result.returncode == 0, result.stderr
    assert "NATIVE_RECOVERY_CONTROL_FLOW_PASS" in result.stdout


def test_pass_receipt_is_atomic_and_follows_verified_cleanup() -> None:
    script = _script()

    cleanup = script.index("$cleanupVerified = $true")
    manifest = script.index(
        '$manifestPath = Join-Path $evidenceStagingDirectory "android-production-manifest.json"'
    )
    receipt = script.index("$receiptPath = Join-Path $evidenceStagingDirectory")
    atomic_write = script.index("Write-Utf8FileAtomically `\n        -LiteralPath $receiptPath")
    publish = script.index("[IO.Directory]::Move($evidenceStagingDirectory, $evidenceDirectory)")
    success = script.index('Write-Output "SIGNED_RELEASE_BUILD_PASS"')

    assert cleanup < manifest < receipt < atomic_write < publish < success
    assert 'plaintext_keystore_cleanup = "PASS"' in script
    assert "[IO.File]::Move($temporaryPath, $fullPath)" in script
    assert "EVIDENCE_STAGING_CLEANUP_PATH_INVALID" in script


def test_production_source_must_be_clean_stable_and_tagged_at_exact_head() -> None:
    script = _script()

    pre_build = script.index("$sourceProvenance = Assert-ProductionSourceIdentity `")
    build = script.index("Invoke-GradleRelease $gradle")
    post_build = script.index("$postBuildSourceProvenance = Assert-ProductionSourceIdentity `")

    assert '"ls-files", "--others", "--exclude-standard", "-z"' in script
    assert "sha256 = Get-Sha256Hex $fullPath" in script
    assert pre_build < build < post_build
    assert "PRODUCTION_SOURCE_WORKTREE_DIRTY" in script
    assert '"rev-parse", "--verify", "$tagRef^{commit}"' in script
    assert "PRODUCTION_RELEASE_TAG_HEAD_MISMATCH" in script
    assert "SOURCE_PROVENANCE_DRIFT_DETECTED" in script
    assert "source_untracked_manifest = $sourceProvenance.UntrackedManifest" in script
    assert 'source_stability = "PRE_AND_POST_BUILD_MATCH"' in script


def test_production_build_requires_explicit_identity_and_emits_one_verified_apk() -> None:
    script = _script()

    for declaration in (
        "[int]$VersionCode",
        "[string]$VersionName",
        "[string]$ReleaseTag",
        "[string]$SourceCommit",
    ):
        assert declaration in script

    assert "PRODUCTION_RELEASE_IDENTITY_REQUIRED" in script
    assert '"-Pautplay.productionRelease=true"' in script
    assert '":apps:android:clean"' in script
    assert '":apps:android:assembleRelease"' in script
    assert "$releaseApks.Count -ne 1" in script
    assert "APK_SIGNER_SET_INVALID" in script
    assert "APK_SIGNER_FINGERPRINT_MISMATCH" in script
    assert "APK_PACKAGE_IDENTITY_MISMATCH" in script
    assert "0.3.0-pa3.1" not in script
    assert "0.3.0-pa3.2" not in script


def test_manifest_binds_apk_source_certificate_and_latest_tracked_room_schema() -> None:
    script = _script()

    assert 'release_kind = "ANDROID_PRODUCTION_APK"' in script
    assert "release_tag = $ReleaseTag" in script
    assert "source_commit = $sourceProvenance.Commit" in script
    assert "signer_certificate_sha256 = $expectedFingerprint" in script
    assert "apk = $artifactRecord" in script
    assert '"ls-files", "--error-unmatch", "--", $relativePath' in script
    assert "identity_hash = $roomSchema.IdentityHash" in script
    assert "sha256 = $roomSchema.Sha256" in script
    assert "ROOM_SCHEMA_DRIFT_DETECTED" in script
    assert 'secrets = "NOT_RECORDED"' in script


def test_android_gradle_production_flag_fails_closed() -> None:
    build = ANDROID_BUILD_PATH.read_text(encoding="utf-8")

    assert re.search(r"^\s*versionCode = [1-9][0-9]*\s*$", build, re.MULTILINE)
    assert re.search(r'^\s*versionName = "[0-9]+\.[0-9]+\.[0-9]+"\s*$', build, re.MULTILINE)
    assert 'gradleProperty("autplay.productionRelease")' in build
    assert "productionRelease && qaSideBySide" in build
    assert "Production release requires explicit versionCode and versionName" in build
    assert "productionRelease && !releaseSigningEnabled" in build


def test_signing_evidence_index_scopes_update_proof_to_exact_apk_hashes() -> None:
    evidence = json.loads(EVIDENCE_INDEX_PATH.read_text(encoding="utf-8"))

    update_proof = evidence["update_proof_generation"]
    latest_build = evidence["latest_interactive_build_generation"]
    claims = evidence["claims"]
    expected_update_artifacts = [
        {
            "filename": "autplay-0.3.0-pa3.1-signed.apk",
            "version_code": 3,
            "sha256": ("f69cca1e3ba77e89265939cd7c42455f95dd036de3220fcac4178c7c9e7407f5"),
        },
        {
            "filename": "autplay-0.3.0-pa3.2-signed.apk",
            "version_code": 4,
            "sha256": ("0c174e8bfd3618c0d4550913f2ad992bb8b8cafd686c1dcc3988e8898ea0e4d2"),
        },
    ]
    expected_latest_artifacts = [
        {
            "filename": "autplay-0.3.0-pa3.1-signed.apk",
            "version_code": 3,
            "sha256": ("52ba5492b73502d94f36ec95548a95429876eebe71bedb83dd8d6c3a8171b1a7"),
        },
        {
            "filename": "autplay-0.3.0-pa3.2-signed.apk",
            "version_code": 4,
            "sha256": ("45d8a185fe51ef0b79770953b9864e83574d4a4fa169fe1e45ad662d4b89661e"),
        },
    ]

    assert update_proof["evidence_run"] == "20260902T065415Z"
    assert update_proof["status"] == "PASS"
    assert update_proof["update_receipt_sha256"] == (
        "cc2075943db025d1d421b5fea1b3416687961bd29906028d1c2e8477b5131c8b"
    )
    assert update_proof["artifacts"] == expected_update_artifacts
    assert latest_build["evidence_run"] == "20260902T084853Z"
    assert latest_build["artifacts"] == expected_latest_artifacts
    assert latest_build["update_install"] == "NOT_REPEATED"
    assert claims["exact_update_proof_artifact_set"] == update_proof["evidence_run"]
    assert claims["latest_interactive_build_artifact_set"] == latest_build["evidence_run"]
    assert claims["update_proof_transferred_to_different_apk_hashes"] is False
    assert {artifact["sha256"] for artifact in update_proof["artifacts"]}.isdisjoint(
        {artifact["sha256"] for artifact in latest_build["artifacts"]}
    )
    assert evidence["current_signing_workflow"]["interactive_build_status"] == (
        "NOT_RUN_AFTER_FINAL_HARDENING"
    )
