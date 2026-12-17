[CmdletBinding()]
param(
    [string]$KeystoreDir = 'D:\Android\keystores',
    [string]$KeystoreName = 'evenau25-qingjian-release.p12',
    [string]$SigningConfigName = 'evenau25-qingjian-signing.json',
    [string]$KeyAlias = 'qingjian-release',
    [string]$JavaHome = 'D:\Android\jdk-21',
    [int]$ValidityDays = 10950,
    [string]$DName = 'CN=QingJian Release, OU=evenau25, O=evenau25, L=Local, ST=Local, C=CN'
)

$ErrorActionPreference = 'Stop'

$RepoRoot = [System.IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot)).TrimEnd('\')
$ResolvedKeystoreDir = [System.IO.Path]::GetFullPath($KeystoreDir).TrimEnd('\')

if ($ResolvedKeystoreDir -ieq $RepoRoot -or $ResolvedKeystoreDir.StartsWith("$RepoRoot\", [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "REFUSED: Release keystore directory MUST stay strictly outside the Git repository ($RepoRoot)."
}

$Keytool = Join-Path $JavaHome 'bin\keytool.exe'
if (-not (Test-Path -LiteralPath $Keytool)) {
    throw "JDK 21 keytool.exe not found at: $Keytool"
}

$KeystorePath = Join-Path $ResolvedKeystoreDir $KeystoreName
$SigningConfigPath = Join-Path $ResolvedKeystoreDir $SigningConfigName

$HasKeystore = Test-Path -LiteralPath $KeystorePath
$HasConfig = Test-Path -LiteralPath $SigningConfigPath

if ($HasKeystore -and $HasConfig) {
    Write-Host "Release keystore and signing config already exist (preserving existing identity):" -ForegroundColor Green
    Write-Host "  Keystore : $KeystorePath"
    Write-Host "  Config   : $SigningConfigPath"
    return
}

if ($HasKeystore -xor $HasConfig) {
    throw "Partial signing state detected (Keystore exists=$HasKeystore, Config exists=$HasConfig). Refusing to overwrite; inspect $ResolvedKeystoreDir manually."
}

if (-not (Test-Path -LiteralPath $ResolvedKeystoreDir)) {
    New-Item -ItemType Directory -Path $ResolvedKeystoreDir -Force | Out-Null
}

function New-SecurePassword {
    param([int]$Length = 32)
    $alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'
    $bytes = New-Object byte[] $Length
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
    } finally {
        $rng.Dispose()
    }
    $chars = New-Object char[] $Length
    for ($i = 0; $i -lt $Length; $i++) {
        $chars[$i] = $alphabet[$bytes[$i] % $alphabet.Length]
    }
    return -join $chars
}

$GeneratedPassword = New-SecurePassword -Length 32

Write-Host "==> Generating PKCS12 release keystore outside repo: $KeystorePath" -ForegroundColor Cyan
$KeytoolArgs = @(
    '-genkeypair',
    '-v',
    '-keystore', $KeystorePath,
    '-storetype', 'PKCS12',
    '-alias', $KeyAlias,
    '-keyalg', 'RSA',
    '-keysize', '4096',
    '-sigalg', 'SHA256withRSA',
    '-validity', "$ValidityDays",
    '-dname', $DName,
    '-storepass', $GeneratedPassword,
    '-keypass', $GeneratedPassword
)
& $Keytool @KeytoolArgs
if ($LASTEXITCODE -ne 0) {
    throw "keytool -genkeypair failed with exit code $LASTEXITCODE"
}

$ConfigObject = [ordered]@{
    keystorePath  = $KeystorePath
    storeType     = 'PKCS12'
    keyAlias      = $KeyAlias
    storePassword = $GeneratedPassword
    keyPassword   = $GeneratedPassword
}
$ConfigJson = ($ConfigObject | ConvertTo-Json -Depth 2) + "`n"
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($SigningConfigPath, $ConfigJson, $Utf8NoBom)

Write-Host ''
Write-Host 'Release signing identity initialized successfully (credentials not printed):' -ForegroundColor Green
Write-Host "  Keystore : $KeystorePath"
Write-Host "  Config   : $SigningConfigPath"
Write-Host "  Alias    : $KeyAlias"
Write-Host '  Back up this keystore securely; losing it prevents in-place upgrades of QingJian.' -ForegroundColor Yellow
