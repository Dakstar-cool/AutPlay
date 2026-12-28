param(
    [Parameter(Mandatory = $true)]
    [string]$BindHost,
    [string]$StateDirectory = (Join-Path $env:LOCALAPPDATA "AutPlayServer"),
    [string]$ProjectName = "autplay-personal",
    [string]$UpgradeFromImage,
    [switch]$NoStart,
    [ValidateSet("default", "sona-static-v1")]
    [string]$DispatchProfile
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function Test-PrivateIpv4([string]$Value) {
    $address = $null
    if (-not [Net.IPAddress]::TryParse($Value, [ref]$address) -or $address.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork) {
        return $false
    }
    $bytes = $address.GetAddressBytes()
    return $bytes[0] -eq 10 -or
        ($bytes[0] -eq 172 -and $bytes[1] -ge 16 -and $bytes[1] -le 31) -or
        ($bytes[0] -eq 192 -and $bytes[1] -eq 168)
}

function New-SecretFile([string]$Path) {
    if (Test-Path -LiteralPath $Path) {
        return
    }
    $bytes = New-Object byte[] 48
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
        $value = [Convert]::ToBase64String($bytes)
        [IO.File]::WriteAllText($Path, "$value`n", [Text.UTF8Encoding]::new($false))
    }
    finally {
        $rng.Dispose()
        [Array]::Clear($bytes, 0, $bytes.Length)
    }
}

if (-not (Test-PrivateIpv4 $BindHost)) {
    throw "BindHost must be a concrete RFC1918 IPv4 address (10/8, 172.16/12, or 192.168/16); never use 0.0.0.0"
}
if ($StateDirectory -match "[`r`n]") {
    throw "STATE_PATH_INVALID"
}
if ($ProjectName -notmatch "^[a-z0-9][a-z0-9_-]{2,62}$") {
    throw "ProjectName must contain 3-63 lowercase letters, digits, underscores, or hyphens"
}

$bundleRoot = [IO.Path]::GetFullPath($PSScriptRoot)
$localAppDataRoot = [IO.Path]::GetFullPath($env:LOCALAPPDATA).TrimEnd("\") + "\"
$stateRoot = [IO.Path]::GetFullPath($StateDirectory)
if (
    -not $stateRoot.StartsWith($localAppDataRoot, [StringComparison]::OrdinalIgnoreCase) -or
    [IO.Path]::GetFileName($stateRoot.TrimEnd("\")) -ne "AutPlayServer" -or
    $stateRoot.StartsWith($bundleRoot.TrimEnd("\") + "\", [StringComparison]::OrdinalIgnoreCase) -or
    $stateRoot -eq $bundleRoot
) {
    throw "STATE_PATH_UNSAFE"
}

function Set-PrivateDirectoryAcl([string]$Path) {
    $acl = [Security.AccessControl.DirectorySecurity]::new()
    $acl.SetAccessRuleProtection($true, $false)
    $inheritance = [Security.AccessControl.InheritanceFlags]::ContainerInherit -bor
        [Security.AccessControl.InheritanceFlags]::ObjectInherit
    $rule = [Security.AccessControl.FileSystemAccessRule]::new(
        [Security.Principal.WindowsIdentity]::GetCurrent().User,
        [Security.AccessControl.FileSystemRights]::FullControl,
        $inheritance,
        [Security.AccessControl.PropagationFlags]::None,
        [Security.AccessControl.AccessControlType]::Allow
    )
    [void]$acl.AddAccessRule($rule)
    [IO.Directory]::SetAccessControl($Path, $acl)
}

function Test-PrivateDirectoryAcl([string]$Path) {
    $currentSid = [Security.Principal.WindowsIdentity]::GetCurrent().User
    $acl = [IO.Directory]::GetAccessControl($Path)
    if (-not $acl.AreAccessRulesProtected) { return $false }
    $rules = @($acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier]))
    if ($rules.Count -eq 0) { return $false }
    foreach ($rule in $rules) {
        if (
            $rule.IdentityReference -ne $currentSid -or
            $rule.AccessControlType -ne [Security.AccessControl.AccessControlType]::Allow
        ) {
            return $false
        }
    }
    return $true
}

$manifestPath = Join-Path $bundleRoot "server-installer-manifest.json"
if (-not (Test-Path -LiteralPath $manifestPath)) {
    throw "INSTALLER_MANIFEST_MISSING"
}
$manifest = Get-Content -Raw -LiteralPath $manifestPath | ConvertFrom-Json
$archiveName = [string]$manifest.server_archive.filename
$imageTag = [string]$manifest.image_tag
if (
    [IO.Path]::GetFileName($archiveName) -ne $archiveName -or
    $archiveName -notmatch '^autplay-server-v[0-9]+\.[0-9]+\.[0-9]+(-rc\.[0-9]+)?\.docker\.tar\.gz$' -or
    $imageTag -notmatch '^autplay-server:v[0-9]+\.[0-9]+\.[0-9]+(-rc\.[0-9]+)?$'
) {
    throw "INSTALLER_MANIFEST_INVALID"
}
$archivePath = Join-Path $bundleRoot $archiveName
if (-not (Test-Path -LiteralPath $archivePath)) {
    throw "SERVER_ARCHIVE_MISSING"
}
$actualArchiveHash = (Get-FileHash -LiteralPath $archivePath -Algorithm SHA256).Hash.ToLowerInvariant()
if ($actualArchiveHash -ne [string]$manifest.server_archive.sha256) {
    throw "ARCHIVE_HASH_MISMATCH"
}

& docker version --format "{{.Server.Version}}" | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw "DOCKER_ENGINE_UNAVAILABLE"
}
$composeVersionText = (& docker compose version --short | Out-String).Trim().TrimStart("v")
if ($LASTEXITCODE -ne 0 -or -not $composeVersionText) {
    throw "COMPOSE_TOO_OLD"
}
$composeVersion = $null
if (-not [Version]::TryParse($composeVersionText, [ref]$composeVersion) -or $composeVersion -lt [Version]"2.24.4") {
    throw "COMPOSE_TOO_OLD"
}

$stateMarker = Join-Path $stateRoot "autplay-state-v1.txt"
if (Test-Path -LiteralPath $stateRoot) {
    if (
        -not (Test-Path -LiteralPath $stateMarker) -or
        (Get-Content -Raw -LiteralPath $stateMarker).Trim() -ne "AUTPLAY_SERVER_STATE_V1" -or
        -not (Test-PrivateDirectoryAcl $stateRoot)
    ) {
        throw "STATE_DIRECTORY_NOT_PRIVATE"
    }
}
else {
    New-Item -ItemType Directory -Path $stateRoot | Out-Null
    Set-PrivateDirectoryAcl $stateRoot
    [IO.File]::WriteAllText($stateMarker, "AUTPLAY_SERVER_STATE_V1`n", [Text.UTF8Encoding]::new($false))
}
$existingProjectFile = Join-Path $stateRoot "project-name.txt"
if (Test-Path -LiteralPath $existingProjectFile) {
    $existingProjectName = (Get-Content -Raw -LiteralPath $existingProjectFile).Trim()
    if ($existingProjectName -ne $ProjectName) {
        throw "STATE_PROJECT_MISMATCH"
    }
}
$existingEnvironmentFile = Join-Path $stateRoot "server.env"
if ($UpgradeFromImage -and (
    -not $NoStart -or
    $UpgradeFromImage -notmatch '^autplay-server:v[0-9]+\.[0-9]+\.[0-9]+(-rc\.[0-9]+)?$' -or
    -not (Test-Path -LiteralPath $existingProjectFile) -or
    -not (Test-Path -LiteralPath $existingEnvironmentFile)
)) { throw "UPGRADE_REQUIRES_EXISTING_STATE_AND_NO_START" }
if (Test-Path -LiteralPath $existingEnvironmentFile) {
    $existingBindLine = Get-Content -LiteralPath $existingEnvironmentFile | Where-Object { $_ -like "AUTPLAY_MOBILE_BIND_HOST=*" } | Select-Object -First 1
    if ($existingBindLine -and $existingBindLine.Substring("AUTPLAY_MOBILE_BIND_HOST=".Length) -ne $BindHost) {
        throw "STATE_ORIGIN_MISMATCH"
    }
    $existingImageLine = Get-Content -LiteralPath $existingEnvironmentFile | Where-Object { $_ -like "AUTPLAY_SERVER_IMAGE=*" } | Select-Object -First 1
    $expectedImage = if ($UpgradeFromImage) { $UpgradeFromImage } else { $imageTag }
    if (($UpgradeFromImage -and -not $existingImageLine) -or
        ($existingImageLine -and $existingImageLine.Substring("AUTPLAY_SERVER_IMAGE=".Length) -ne $expectedImage)) {
        throw "STATE_VERSION_MISMATCH"
    }
}
if ($DispatchProfile -and -not $NoStart) { throw "DISPATCH_PROFILE_REQUIRES_NO_START" }
$savedProfile = "default"
if (Test-Path -LiteralPath $existingEnvironmentFile) {
    $values = @(Get-Content -LiteralPath $existingEnvironmentFile | Where-Object { $_ -clike "AUTPLAY_INSTALLER_DISPATCH_PROFILE=*" })
    if ($values.Count -gt 1) { throw "STATE_DISPATCH_PROFILE_INVALID" }
    if ($values.Count -eq 1) {
        $savedProfile = $values[0].Substring("AUTPLAY_INSTALLER_DISPATCH_PROFILE=".Length)
        if ($savedProfile -cnotin @("default", "sona-static-v1")) { throw "STATE_DISPATCH_PROFILE_INVALID" }
    }
}
if (-not $DispatchProfile) { $DispatchProfile = $savedProfile }
$DispatchProfile = $DispatchProfile.ToLowerInvariant()
if ($DispatchProfile -eq "sona-static-v1" -and -not (Test-Path -LiteralPath (Join-Path $bundleRoot "compose.dispatch-b.yaml") -PathType Leaf)) {
    throw "COMPOSE_INPUT_MISSING"
}
$secretRoot = Join-Path $stateRoot "secrets"
if (Test-Path -LiteralPath $secretRoot) {
    if (-not (Test-PrivateDirectoryAcl $secretRoot)) { throw "STATE_DIRECTORY_NOT_PRIVATE" }
}
else {
    New-Item -ItemType Directory -Path $secretRoot | Out-Null
    Set-PrivateDirectoryAcl $secretRoot
}

$authSecret = Join-Path $secretRoot "auth-signing.txt"
$publicAccessSourceSecret = Join-Path $secretRoot "public-access-source-hmac.txt"
$adminSourceSecret = Join-Path $secretRoot "admin-source-hmac.txt"
$adminCsrfSecret = Join-Path $secretRoot "admin-csrf-hmac.txt"
$identityKey = Join-Path $secretRoot "profile-identity-p256.pem"
$privacyLedgerKey = Join-Path $secretRoot "privacy-ledger-key.txt"
New-SecretFile $privacyLedgerKey
New-SecretFile $authSecret
New-SecretFile $publicAccessSourceSecret
New-SecretFile $adminSourceSecret
New-SecretFile $adminCsrfSecret

& docker load --input $archivePath | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw "IMAGE_LOAD_FAILED"
}
$loadedImageJson = (& docker image inspect $imageTag | Out-String)
if ($LASTEXITCODE -ne 0 -or -not $loadedImageJson) {
    throw "IMAGE_IDENTITY_MISMATCH"
}
$loadedImage = $loadedImageJson | ConvertFrom-Json
if (
    $loadedImage.Os -ne "linux" -or
    $loadedImage.Architecture -ne "amd64" -or
    $loadedImage.Config.User -ne "autplay:autplay" -or
    $loadedImage.Config.Labels.'org.opencontainers.image.revision' -ne [string]$manifest.source_commit
) {
    throw "IMAGE_IDENTITY_MISMATCH"
}

$databaseDirectory = Join-Path $stateRoot "database"
if (-not (Test-Path -LiteralPath $databaseDirectory)) {
    New-Item -ItemType Directory -Path $databaseDirectory | Out-Null
    Set-PrivateDirectoryAcl $databaseDirectory
}
if (-not (Test-PrivateDirectoryAcl $databaseDirectory)) { throw "STATE_DIRECTORY_NOT_PRIVATE" }
Get-Content -Raw -LiteralPath (Join-Path $bundleRoot "prepare-database-credentials.py") |
    & docker run --rm --network none --mount "type=bind,src=$databaseDirectory,dst=/db-state" --entrypoint python -i $imageTag - /db-state
if ($LASTEXITCODE -ne 0) { throw "DATABASE_SECRET_PREPARATION_FAILED" }

if (-not (Test-Path -LiteralPath $identityKey)) {
    $identityPem = & docker run --rm --network none --entrypoint python $imageTag -c "from cryptography.hazmat.primitives import serialization; from cryptography.hazmat.primitives.asymmetric import ec; print(ec.generate_private_key(ec.SECP256R1()).private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()).decode('ascii'), end='')"
    if ($LASTEXITCODE -ne 0 -or -not $identityPem) {
        throw "IDENTITY_GENERATION_FAILED"
    }
    [IO.File]::WriteAllText($identityKey, (($identityPem -join "`n") + "`n"), [Text.UTF8Encoding]::new($false))
}
$secretValues = @($authSecret, $publicAccessSourceSecret, $adminSourceSecret, $adminCsrfSecret) | ForEach-Object {
    (Get-Content -Raw -LiteralPath $_).Trim()
}
if (@($secretValues | Where-Object { $_.Length -lt 32 }).Count -gt 0 -or @($secretValues | Sort-Object -Unique).Count -ne 4) {
    throw "SECRET_STATE_INVALID"
}
$identityFingerprint = (& docker run --rm --network none --mount "type=bind,src=$identityKey,dst=/identity.pem,readonly" --entrypoint python $imageTag -c "from cryptography.hazmat.primitives import serialization; from cryptography.hazmat.primitives.asymmetric import ec; import hashlib; key=serialization.load_pem_private_key(open('/identity.pem','rb').read(),password=None); assert isinstance(key,ec.EllipticCurvePrivateKey) and isinstance(key.curve,ec.SECP256R1); print(hashlib.sha256(key.public_key().public_bytes(serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo)).hexdigest())" | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $identityFingerprint -notmatch '^[0-9a-f]{64}$') {
    throw "IDENTITY_STATE_INVALID"
}

function To-ComposePath([string]$Path) {
    return [IO.Path]::GetFullPath($Path).Replace("\", "/")
}

$envFile = Join-Path $stateRoot "server.env"
$environmentLines = @(
    "AUTPLAY_SERVER_IMAGE=$imageTag",
    "AUTPLAY_INSTALLER_DISPATCH_PROFILE=$DispatchProfile",
    "AUTPLAY_RELEASE_TAG=$([string]$manifest.release_tag)",
    "AUTPLAY_SOURCE_COMMIT=$([string]$manifest.source_commit)",
    "AUTPLAY_INSTALLER_POSTGRES_PASSWORD_FILE=$(To-ComposePath (Join-Path $databaseDirectory 'postgres-password.txt'))",
    "AUTPLAY_INSTALLER_PRIVACY_LEDGER_KEY_FILE=$(To-ComposePath $privacyLedgerKey)",
    "AUTPLAY_INSTALLER_DATABASE_URL_FILE=$(To-ComposePath (Join-Path $databaseDirectory 'database-url.txt'))",
    "AUTPLAY_RUNTIME_AUTH_SECRET_FILE=$(To-ComposePath $authSecret)",
    "AUTPLAY_RUNTIME_PUBLIC_ACCESS_SOURCE_SECRET_FILE=$(To-ComposePath $publicAccessSourceSecret)",
    "AUTPLAY_RUNTIME_ADMIN_SOURCE_SECRET_FILE=$(To-ComposePath $adminSourceSecret)",
    "AUTPLAY_RUNTIME_ADMIN_CSRF_SECRET_FILE=$(To-ComposePath $adminCsrfSecret)",
    "AUTPLAY_RUNTIME_PROFILE_IDENTITY_KEY_FILE=$(To-ComposePath $identityKey)",
    "AUTPLAY_RUNTIME_BIND_HOST=127.0.0.1",
    "AUTPLAY_MOBILE_BIND_HOST=$BindHost",
    "AUTPLAY_API_PORT=8787",
    "AUTPLAY_MOBILE_API_PORT=18787",
    "AUTPLAY_MOBILE_STREAM_PORT=18788",
    "AUTPLAY_PROFILE_LABEL_HINT=AutPlay local server"
)
[IO.File]::WriteAllLines($envFile, $environmentLines, [Text.UTF8Encoding]::new($false))
[IO.File]::WriteAllText((Join-Path $stateRoot "project-name.txt"), "$ProjectName`n", [Text.UTF8Encoding]::new($false))

$composeFiles = @(
    "compose.yaml",
    "compose.runtime.yaml",
    "compose.admin-local.yaml",
    "compose.installer-database.yaml"
)
if ($DispatchProfile -eq "sona-static-v1") { $composeFiles += "compose.dispatch-b.yaml" }
$composeFiles += "compose.release.yaml"
$composeArguments = @("compose", "--project-name", $ProjectName, "--env-file", $envFile)
foreach ($file in $composeFiles) {
    $path = Join-Path $bundleRoot $file
    if (-not (Test-Path -LiteralPath $path)) {
        throw "COMPOSE_INPUT_MISSING"
    }
    $composeArguments += @("--file", $path)
}
$composeArguments += @("--profile", "runtime")
$coreServices = @(
    "postgres",
    "vault-init",
    "migrate",
    "api",
    "stream",
    "mobile-api",
    "admin-init",
    "music-po-token"
)

& docker @composeArguments config --quiet
if ($LASTEXITCODE -ne 0) {
    throw "COMPOSE_CONFIG_INVALID"
}
if (-not $NoStart) {
    & docker @composeArguments up --no-build --wait @coreServices
    if ($LASTEXITCODE -ne 0) {
        throw "SERVER_HEALTH_FAILED"
    }
}

Write-Output "AutPlay server installer PASS"
Write-Output "Admin Web is available only on loopback port 8787. Mobile ports: 18787/18788."
Write-Output "CPU worker remains stopped until reviewed resource and internal-I/O budgets are applied."
Write-Output "Next: run server-control fingerprint and follow INSTALL_AND_PAIR.md."
