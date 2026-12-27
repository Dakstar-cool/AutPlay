param(
    [Parameter(Mandatory = $true)]
    [string]$JavaHome,
    [Parameter(Mandatory = $true)]
    [string]$AndroidHome,
    [string]$DebugKeystore = (Join-Path $env:USERPROFILE ".android\debug.keystore"),
    [string]$DeviceSerial,
    [switch]$AllowDisposableEmulatorReinstall
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
$zipalign = Join-Path $AndroidHome "build-tools\36.1.0\zipalign.exe"
$apksigner = Join-Path $AndroidHome "build-tools\36.1.0\apksigner.bat"
$adb = Join-Path $AndroidHome "platform-tools\adb.exe"
$unsignedApk = Join-Path $repoRoot "apps\android\build\outputs\apk\release\android-release-unsigned.apk"
$artifactDirectory = Join-Path $repoRoot "docs\release\artifacts"
$alignedApk = Join-Path $artifactDirectory "autplay-rc1-dev-aligned.apk"
$signedApk = Join-Path $artifactDirectory "autplay-rc1-dev-signed.apk"
$evidencePath = Join-Path $repoRoot "docs\implementation\evidence\P14_RELEASE_BUILD.json"
$smokeRunner = (Get-Command -Name uv -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source

foreach ($requiredPath in @($JavaHome, $AndroidHome, $zipalign, $apksigner, $adb, $DebugKeystore)) {
    if (-not (Test-Path -LiteralPath $requiredPath)) {
        throw "Required local RC build input is missing: $requiredPath"
    }
}

New-Item -ItemType Directory -Force -Path $artifactDirectory | Out-Null
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $evidencePath) | Out-Null

Push-Location $repoRoot
try {
    $env:JAVA_HOME = $JavaHome
    $gradleArguments = @(
        "--no-daemon",
        "--console=plain",
        ":apps:android:lintDebug",
        ":apps:android:testDebugUnitTest",
        ":apps:android:assembleDebug",
        ":apps:android:assembleRelease"
    )
    & .\gradlew.bat @gradleArguments
    if ($LASTEXITCODE -ne 0) { throw "Android RC build gate failed" }

    & docker build --file server/Dockerfile --tag autplay-server:rc1-local .
    if ($LASTEXITCODE -ne 0) { throw "CPU server RC image build failed" }

    if (-not (Test-Path -LiteralPath $unsignedApk)) {
        throw "Unsigned minified release APK is missing after a successful Gradle build"
    }
    & $zipalign -f -p 4 $unsignedApk $alignedApk
    if ($LASTEXITCODE -ne 0) { throw "RC APK zipalign failed" }

    $env:AUTPLAY_P14_DEBUG_KEY_PASSWORD = "android"
    try {
        & $apksigner sign `
            --ks $DebugKeystore `
            --ks-key-alias androiddebugkey `
            --ks-pass env:AUTPLAY_P14_DEBUG_KEY_PASSWORD `
            --key-pass env:AUTPLAY_P14_DEBUG_KEY_PASSWORD `
            --out $signedApk `
            $alignedApk
        if ($LASTEXITCODE -ne 0) { throw "RC APK debug signing failed" }
    }
    finally {
        Remove-Item Env:AUTPLAY_P14_DEBUG_KEY_PASSWORD -ErrorAction SilentlyContinue
    }
    & $apksigner verify --verbose --print-certs $signedApk
    if ($LASTEXITCODE -ne 0) { throw "RC APK signature verification failed" }

    # Use the same device selection and smoke checks as the audit. Only a verified
    # installation, background transition, process death and restart can yield PASS.
    $signedHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $signedApk).Hash.ToLowerInvariant()
    $smokeArguments = @(
        "run", "--frozen", "--offline", "--no-sync", "python", "-B", "-m", "scripts.p14_android_smoke",
        "--adb", $adb, "--apk-sha256", $signedHash
    )
    if ($DeviceSerial) { $smokeArguments += "--device-serial=$DeviceSerial" }
    if ($AllowDisposableEmulatorReinstall) { $smokeArguments += "--allow-disposable-emulator-reinstall" }
    $smokeOutput = & $smokeRunner @smokeArguments
    if ($LASTEXITCODE -ne 0) { throw "Android RC device verification failed" }
    $deviceEvidence = $smokeOutput | ConvertFrom-Json
    if ($deviceEvidence.status -cnotin @("PASS", "NON_A55_DEVICE_PASS", "UNAVAILABLE")) {
        throw "Unexpected Android RC device evidence"
    }
    $physicalA55 = $deviceEvidence.status -ceq "PASS"
    if ($deviceEvidence.status -cne "UNAVAILABLE") {
        if ($deviceEvidence.physical_samsung_a55 -isnot [bool] -or $physicalA55 -ne $deviceEvidence.physical_samsung_a55) {
            throw "Inconsistent physical Samsung A55 evidence"
        }
    }
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $signedApk).Hash -ne $signedHash) {
        throw "Development RC changed during Android device verification"
    }

    $imageId = (& docker image inspect autplay-server:rc1-local --format "{{.Id}}" | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or $imageId -notmatch "^sha256:[a-f0-9]{64}$") {
        throw "Local CPU RC image digest is unavailable"
    }
    $report = [ordered]@{
        schema_version = 1
        generated_at = [DateTimeOffset]::UtcNow.ToString("o")
        status = $(if ($physicalA55) { "PASS" } else { "PASS_WITH_A55_PENDING" })
        android = [ordered]@{
            unsigned_release_sha256 = (Get-FileHash -Algorithm SHA256 -LiteralPath $unsignedApk).Hash.ToLowerInvariant()
            dev_signed_rc_sha256 = $signedHash
            signature = "Android debug development key; not a production key"
            lint_unit_r8_release = "PASS"
        }
        cpu_container = [ordered]@{
            tag = "autplay-server:rc1-local"
            image_id = $imageId
            pushed = $false
        }
        device = $deviceEvidence
        external_actions = [ordered]@{
            push = $false
            publication = $false
            deployment = $false
            production_signing = $false
        }
    }
    $report | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $evidencePath -Encoding utf8
    Write-Output "P14 local RC build PASS: image=$imageId device=$($deviceEvidence.status)"
}
finally {
    Pop-Location
}
