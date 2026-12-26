[CmdletBinding()]
param(
    [string]$SigningConfigPath = '',
    [string]$MappingArchiveDir = '',
    [string]$JavaHome = '',
    [string]$AndroidHome = '',
    [string]$GradleUserHome = '',
    [string]$PythonExe = '',
    [string]$Abi = 'arm64-v8a',
    [int]$PbtIterations = 1500,
    [string]$PbtSeed = 'random',
    [int]$MaxApkSizeMb = 28,
    [int]$VersionCode = 0,
    [string]$VersionName = '',
    [switch]$SkipTests,
    [switch]$CheckOnly
)

$ErrorActionPreference = 'Stop'

$RepoRoot = Split-Path -Parent $PSScriptRoot

function Assert-PathExists {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string]$Label
    )
    if (-not (Test-Path -LiteralPath $Path)) {
        throw "Required $Label not found: $Path"
    }
}

function Invoke-NativeChecked {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [Parameter(Mandatory = $true)][string]$StepName
    )
    Write-Host "==> $StepName" -ForegroundColor Cyan
    & $FilePath @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$StepName failed with exit code $LASTEXITCODE"
    }
}

function Resolve-SdkFromLocalProperties {
    param([Parameter(Mandatory = $true)][string]$RootDir)
    $localProps = Join-Path $RootDir 'local.properties'
    if (-not (Test-Path -LiteralPath $localProps)) {
        return ''
    }
    foreach ($line in (Get-Content -LiteralPath $localProps -Encoding UTF8)) {
        $trimmed = $line.Trim()
        if ($trimmed -match '^sdk\.dir\s*=\s*(.+)$') {
            $raw = $Matches[1].Trim()
            return ($raw -replace '\\\\', '\' -replace '\\:', ':')
        }
    }
    return ''
}

function Resolve-CommandExecutable {
    param([Parameter(Mandatory = $true)][string[]]$Names)
    foreach ($name in $Names) {
        $all = @(Get-Command -Name $name -CommandType Application -All -ErrorAction SilentlyContinue)
        $preferred = $all | Where-Object { $_.Source -notmatch '\\WindowsApps\\' } | Select-Object -First 1
        if ($preferred) {
            return $preferred.Source
        }
        $fallback = $all | Select-Object -First 1
        if ($fallback) {
            return $fallback.Source
        }
    }
    return ''
}

function Resolve-LatestBuildToolsDir {
    param([Parameter(Mandatory = $true)][string]$SdkRoot)
    $buildToolsRoot = Join-Path $SdkRoot 'build-tools'
    Assert-PathExists -Path $buildToolsRoot -Label 'Android SDK build-tools directory'

    $candidates = @()
    foreach ($dir in (Get-ChildItem -LiteralPath $buildToolsRoot -Directory)) {
        $zipAlignCandidate = Join-Path $dir.FullName 'zipalign.exe'
        $apkSignerCandidate = Join-Path $dir.FullName 'apksigner.bat'
        if (-not ((Test-Path -LiteralPath $zipAlignCandidate) -and (Test-Path -LiteralPath $apkSignerCandidate))) {
            continue
        }
        if ($dir.Name -match '^(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:[-.]rc(\d+))?$') {
            $major = [int]$Matches[1]
            $minor = if ($Matches[2]) { [int]$Matches[2] } else { 0 }
            $patch = if ($Matches[3]) { [int]$Matches[3] } else { 0 }
            $isStable = if ($Matches[4]) { 0 } else { 1 }
            $rc = if ($Matches[4]) { [int]$Matches[4] } else { 0 }
        } else {
            $major = 0; $minor = 0; $patch = 0; $isStable = 0; $rc = 0
        }
        $candidates += [PSCustomObject]@{
            Name     = $dir.Name
            FullName = $dir.FullName
            Major    = $major
            Minor    = $minor
            Patch    = $patch
            IsStable = $isStable
            Rc       = $rc
        }
    }

    if ($candidates.Count -eq 0) {
        throw "No Android build-tools containing zipalign.exe and apksigner.bat found under: $buildToolsRoot"
    }

    return ($candidates | Sort-Object -Property Major, Minor, Patch, IsStable, Rc, Name -Descending | Select-Object -First 1)
}

function Prepend-PathIfMissing {
    param(
        [Parameter(Mandatory = $true)][string]$Directory,
        [switch]$ForceFront
    )
    if ([string]::IsNullOrWhiteSpace($Directory)) {
        return
    }
    $normalized = $Directory.TrimEnd('\')
    $entries = @($env:PATH -split ';' | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    $first = if ($entries.Count -gt 0) { $entries[0].TrimEnd('\') } else { '' }
    if ($ForceFront) {
        if ($first -ine $normalized) {
            $env:PATH = "$Directory;$env:PATH"
        }
        return
    }
    foreach ($entry in $entries) {
        if ($entry.TrimEnd('\') -ieq $normalized) {
            return
        }
    }
    $env:PATH = "$Directory;$env:PATH"
}

function Restore-EnvVar {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        [AllowNull()][string]$Value
    )
    if ($null -eq $Value) {
        Remove-Item -Path "Env:$Name" -ErrorAction SilentlyContinue
    } else {
        Set-Item -Path "Env:$Name" -Value $Value
    }
}

function Read-DefaultAppVersion {
    param([Parameter(Mandatory = $true)][string]$AppBuildGradlePath)
    $content = Get-Content -LiteralPath $AppBuildGradlePath -Raw -Encoding UTF8
    $code = 1
    $name = '1.0.0'
    if ($content -match 'qingjianVersionCode"\)\.map\(String::toInt\)\.getOrElse\((\d+)\)') {
        $code = [int]$Matches[1]
    }
    if ($content -match 'qingjianVersionName"\)\.getOrElse\("([^"]+)"\)') {
        $name = $Matches[1]
    }
    return [PSCustomObject]@{ Code = $code; Name = $name }
}

# Resolve signing config path: explicit param -> env (must stay outside repository).
$ResolvedSigningConfigPath = if (-not [string]::IsNullOrWhiteSpace($SigningConfigPath)) {
    $SigningConfigPath
} elseif (-not [string]::IsNullOrWhiteSpace($env:QINGJIAN_SIGNING_CONFIG)) {
    $env:QINGJIAN_SIGNING_CONFIG
} else {
    ''
}
if ([string]::IsNullOrWhiteSpace($ResolvedSigningConfigPath)) {
    throw 'Release signing config not specified. Pass -SigningConfigPath <path> or set $env:QINGJIAN_SIGNING_CONFIG (run scripts/init-release-keystore.ps1 first).'
}

# Resolve mapping archive dir: explicit param -> env -> sibling directory outside repository.
$ResolvedMappingArchiveDir = if (-not [string]::IsNullOrWhiteSpace($MappingArchiveDir)) {
    $MappingArchiveDir
} elseif (-not [string]::IsNullOrWhiteSpace($env:QINGJIAN_MAPPING_DIR)) {
    $env:QINGJIAN_MAPPING_DIR
} else {
    Join-Path (Split-Path -Parent $RepoRoot) 'qingjian-release-mappings'
}

# Resolve JDK home.
$ResolvedJavaHome = if (-not [string]::IsNullOrWhiteSpace($JavaHome)) {
    $JavaHome
} elseif (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
    $env:JAVA_HOME
} else {
    $javaOnPath = Resolve-CommandExecutable -Names @('java')
    if (-not [string]::IsNullOrWhiteSpace($javaOnPath)) {
        Split-Path -Parent (Split-Path -Parent $javaOnPath)
    } else {
        ''
    }
}
if ([string]::IsNullOrWhiteSpace($ResolvedJavaHome)) {
    throw 'JDK 21 home not specified. Pass -JavaHome <path> or set $env:JAVA_HOME.'
}

# Resolve Android SDK root.
$ResolvedAndroidHome = if (-not [string]::IsNullOrWhiteSpace($AndroidHome)) {
    $AndroidHome
} elseif (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
    $env:ANDROID_HOME
} elseif (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) {
    $env:ANDROID_SDK_ROOT
} else {
    $fromProps = Resolve-SdkFromLocalProperties -RootDir $RepoRoot
    if (-not [string]::IsNullOrWhiteSpace($fromProps)) {
        $fromProps
    } else {
        ''
    }
}
if ([string]::IsNullOrWhiteSpace($ResolvedAndroidHome)) {
    throw 'Android SDK root not specified. Pass -AndroidHome <path>, set $env:ANDROID_HOME, or configure sdk.dir in local.properties.'
}

# Resolve Gradle user home (optional; uses Gradle default when omitted).
$ResolvedGradleUserHome = if (-not [string]::IsNullOrWhiteSpace($GradleUserHome)) {
    $GradleUserHome
} elseif (-not [string]::IsNullOrWhiteSpace($env:GRADLE_USER_HOME)) {
    $env:GRADLE_USER_HOME
} else {
    ''
}

# Resolve Python executable (NO Node.js required!).
if (-not [string]::IsNullOrWhiteSpace($PythonExe)) {
    Assert-PathExists -Path $PythonExe -Label 'Python executable'
    $ResolvedPythonExe = (Resolve-Path -LiteralPath $PythonExe).ProviderPath
} else {
    $ResolvedPythonExe = Resolve-CommandExecutable -Names @('python', 'python3')
    if ([string]::IsNullOrWhiteSpace($ResolvedPythonExe)) {
        throw 'Python executable not found. Install Python or pass -PythonExe <path>.'
    }
}

$BuildTools = Resolve-LatestBuildToolsDir -SdkRoot $ResolvedAndroidHome
$ZipAlign = Join-Path $BuildTools.FullName 'zipalign.exe'
$ApkSigner = Join-Path $BuildTools.FullName 'apksigner.bat'

Assert-PathExists -Path (Join-Path $ResolvedJavaHome 'bin\java.exe') -Label 'JDK java.exe'
Assert-PathExists -Path (Join-Path $ResolvedAndroidHome 'platforms\android-36\android.jar') -Label 'Android SDK Platform 36'
Assert-PathExists -Path $ZipAlign -Label "zipalign.exe (build-tools $($BuildTools.Name))"
Assert-PathExists -Path $ApkSigner -Label "apksigner.bat (build-tools $($BuildTools.Name))"
Assert-PathExists -Path $ResolvedSigningConfigPath -Label 'Release signing config JSON (run scripts/init-release-keystore.ps1 first)'

$SigningConfig = Get-Content -LiteralPath $ResolvedSigningConfigPath -Raw -Encoding UTF8 | ConvertFrom-Json
$KeystorePath = [string]$SigningConfig.keystorePath
if (-not [string]::IsNullOrWhiteSpace($KeystorePath) -and -not [System.IO.Path]::IsPathRooted($KeystorePath)) {
    $SigningConfigDir = Split-Path -Parent (Resolve-Path -LiteralPath $ResolvedSigningConfigPath).ProviderPath
    $KeystorePath = Join-Path $SigningConfigDir $KeystorePath
}
$StoreType = if ($SigningConfig.storeType) { [string]$SigningConfig.storeType } else { 'PKCS12' }
$KeyAlias = [string]$SigningConfig.keyAlias
$StorePassword = [string]$SigningConfig.storePassword
$KeyPassword = if ($SigningConfig.keyPassword) { [string]$SigningConfig.keyPassword } else { $StorePassword }

Assert-PathExists -Path $KeystorePath -Label 'Release PKCS12 keystore'
if ([string]::IsNullOrWhiteSpace($KeyAlias) -or [string]::IsNullOrWhiteSpace($StorePassword)) {
    throw "Signing config $ResolvedSigningConfigPath is missing keyAlias or storePassword."
}

$DefaultVer = Read-DefaultAppVersion -AppBuildGradlePath (Join-Path $RepoRoot 'app\build.gradle.kts')
$EffectiveVersionCode = if ($VersionCode -gt 0) { $VersionCode } else { $DefaultVer.Code }
$EffectiveVersionName = if (-not [string]::IsNullOrWhiteSpace($VersionName)) { $VersionName } else { $DefaultVer.Name }

$OriginalEnv = @{
    JAVA_HOME        = $env:JAVA_HOME
    ANDROID_HOME     = $env:ANDROID_HOME
    ANDROID_SDK_ROOT = $env:ANDROID_SDK_ROOT
    GRADLE_USER_HOME = $env:GRADLE_USER_HOME
    PATH             = $env:PATH
}

Push-Location $RepoRoot
try {
    $env:JAVA_HOME = $ResolvedJavaHome
    $env:ANDROID_HOME = $ResolvedAndroidHome
    $env:ANDROID_SDK_ROOT = $ResolvedAndroidHome
    if (-not [string]::IsNullOrWhiteSpace($ResolvedGradleUserHome)) {
        $env:GRADLE_USER_HOME = $ResolvedGradleUserHome
    }

    Prepend-PathIfMissing -Directory (Join-Path $ResolvedJavaHome 'bin') -ForceFront
    Prepend-PathIfMissing -Directory (Split-Path -Parent $ResolvedPythonExe) -ForceFront

    Write-Host "Toolchain: JDK=$ResolvedJavaHome | SDK=$ResolvedAndroidHome | build-tools=$($BuildTools.Name) | Python=$ResolvedPythonExe | ABI=$Abi | Version=v$EffectiveVersionName-code$EffectiveVersionCode" -ForegroundColor DarkCyan

    if ($CheckOnly) {
        Write-Host 'CheckOnly passed: toolchain, SDK Platform 36, build-tools, and release signing config verified.' -ForegroundColor Green
        return
    }

    # 1. Public-source, GPL-3.0, secret, LOC, and source manifest redline audit.
    Invoke-NativeChecked -FilePath $ResolvedPythonExe -Arguments @('scripts/check-public-source.py') -StepName 'Public source and redline compliance audit'

    # 2. Offline PP-OCRv6 SDK & reduced native AAR verification.
    $OcrCacheDir = Join-Path $RepoRoot '.tools\ocr-ab'
    $PrepareArgs = @('scripts/prepare-ledger-build.py', '--abi', $Abi)
    if (Test-Path -LiteralPath $OcrCacheDir) {
        $PrepareArgs += '--offline'
        Invoke-NativeChecked -FilePath $ResolvedPythonExe -Arguments $PrepareArgs -StepName 'Verify offline PP-OCRv6 SDK and native AARs'
    } else {
        Invoke-NativeChecked -FilePath $ResolvedPythonExe -Arguments $PrepareArgs -StepName 'Prepare PP-OCRv6 SDK and native AARs'
    }

    # 3. Gradle unit/PBT tests, merged manifest redline check, lintDebug, and release assembly.
    $GradleArgs = @(
        "-PledgerAbi=$Abi",
        "-PledgerPython=$ResolvedPythonExe",
        "-PqingjianVersionCode=$EffectiveVersionCode",
        "-PqingjianVersionName=$EffectiveVersionName"
    )
    if (-not $SkipTests) {
        $GradleArgs += @(
            "-Dpbt.iterations=$PbtIterations",
            "-Dpbt.seed=$PbtSeed",
            "-Ppbt.iterations=$PbtIterations",
            "-Ppbt.seed=$PbtSeed",
            ':core:test',
            ':domain:test',
            ':app:testDebugUnitTest'
        )
    }
    $GradleArgs += @(
        ':app:verifyMergedManifest',
        ':app:lintDebug',
        ':app:assembleRelease',
        '--warning-mode=all',
        '--stacktrace'
    )
    Invoke-NativeChecked -FilePath (Join-Path $RepoRoot 'gradlew.bat') -Arguments $GradleArgs -StepName "Gradle PBT ($PbtIterations iter, seed=$PbtSeed), manifest audit, lint, and release assembly"

    # Re-run check-public-source.py now that merged manifests exist in app/build/intermediates.
    Invoke-NativeChecked -FilePath $ResolvedPythonExe -Arguments @('scripts/check-public-source.py') -StepName 'Post-build compliance and merged manifest audit'

    $ReleaseDir = Join-Path $RepoRoot 'app\build\outputs\apk\release'
    $UnsignedApk = Join-Path $ReleaseDir 'app-release-unsigned.apk'
    if (-not (Test-Path -LiteralPath $UnsignedApk)) {
        $FallbackApk = Join-Path $ReleaseDir 'app-release.apk'
        if (Test-Path -LiteralPath $FallbackApk) {
            $UnsignedApk = $FallbackApk
        } else {
            throw "Release APK not found in $ReleaseDir"
        }
    }

    $DistDir = Join-Path $RepoRoot 'dist'
    if (-not (Test-Path -LiteralPath $DistDir)) {
        New-Item -ItemType Directory -Path $DistDir -Force | Out-Null
    }

    $AlignedApk = Join-Path $ReleaseDir 'app-release-aligned-16k.apk'
    $FinalApkName = "QingJian-$Abi.apk"
    $FinalApk = Join-Path $DistDir $FinalApkName
    $Sha256File = "$FinalApk.sha256"

    # 4. 16KB page-align APK.
    Invoke-NativeChecked -FilePath $ZipAlign -Arguments @('-P', '16', '-f', '4', $UnsignedApk, $AlignedApk) -StepName '16KB page-align APK (zipalign -P 16 -f 4)'

    # 5. Sign release APK with outside-repo keystore.
    $env:QINGJIAN_KS_PASS = $StorePassword
    $env:QINGJIAN_KEY_PASS = $KeyPassword
    try {
        $SignArgs = @(
            'sign',
            '--ks', $KeystorePath,
            '--ks-type', $StoreType,
            '--ks-key-alias', $KeyAlias,
            '--ks-pass', 'env:QINGJIAN_KS_PASS',
            '--key-pass', 'env:QINGJIAN_KEY_PASS',
            '--out', $FinalApk,
            $AlignedApk
        )
        Invoke-NativeChecked -FilePath $ApkSigner -Arguments $SignArgs -StepName 'Sign release APK (apksigner)'
    } finally {
        Remove-Item Env:QINGJIAN_KS_PASS -ErrorAction SilentlyContinue
        Remove-Item Env:QINGJIAN_KEY_PASS -ErrorAction SilentlyContinue
        if (Test-Path -LiteralPath $AlignedApk) {
            Remove-Item -LiteralPath $AlignedApk -Force -ErrorAction SilentlyContinue
        }
    }

    # 6. Verify signature and 16KB page alignment.
    Invoke-NativeChecked -FilePath $ApkSigner -Arguments @('verify', '--verbose', '--print-certs', $FinalApk) -StepName 'Verify APK signature (apksigner verify)'
    Invoke-NativeChecked -FilePath $ZipAlign -Arguments @('-c', '-P', '16', '4', $FinalApk) -StepName 'Verify 16KB page alignment (zipalign -c -P 16 4)'

    # 7. Enforce APK size ceiling (<= 28 MiB by default).
    $ApkInfo = Get-Item -LiteralPath $FinalApk
    $MaxApkBytes = [int64]$MaxApkSizeMb * 1024L * 1024L
    $ApkSizeMb = [math]::Round($ApkInfo.Length / 1MB, 2)
    if ($ApkInfo.Length -gt $MaxApkBytes) {
        throw "Release APK size $ApkSizeMb MiB ($($ApkInfo.Length) bytes) exceeds ceiling of $MaxApkSizeMb MiB ($MaxApkBytes bytes)!"
    }
    Write-Host "PASS [ApkSize]: $ApkSizeMb MiB ($($ApkInfo.Length) bytes) <= $MaxApkSizeMb MiB ceiling." -ForegroundColor Green

    # 8. Write SHA-256 digest file.
    $Sha256Hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $FinalApk).Hash.ToLowerInvariant()
    $Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Sha256File, "$Sha256Hash  $FinalApkName`n", $Utf8NoBom)

    # 9. Archive R8 mapping.txt outside repository for offline crash.log deobfuscation.
    $MappingSource = Join-Path $RepoRoot 'app\build\outputs\mapping\release\mapping.txt'
    $ArchiveTargetDir = Join-Path $ResolvedMappingArchiveDir "v$EffectiveVersionName-code$EffectiveVersionCode"
    if (-not (Test-Path -LiteralPath $ArchiveTargetDir)) {
        New-Item -ItemType Directory -Path $ArchiveTargetDir -Force | Out-Null
    }
    $ArchivedMapping = Join-Path $ArchiveTargetDir 'mapping.txt'
    if (Test-Path -LiteralPath $MappingSource) {
        Copy-Item -LiteralPath $MappingSource -Destination $ArchivedMapping -Force
    } else {
        throw "Expected R8 mapping.txt not found at: $MappingSource"
    }

    $GitCommit = ''
    $gitCmd = Get-Command git -ErrorAction SilentlyContinue
    if ($gitCmd) {
        $prevErrPref = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $revOut = & git rev-parse --short HEAD 2>$null
            if ($LASTEXITCODE -eq 0 -and $revOut) {
                $GitCommit = ($revOut | Select-Object -First 1).Trim()
            }
        } finally {
            $ErrorActionPreference = $prevErrPref
        }
    }
    $MetaObject = [ordered]@{
        versionName = $EffectiveVersionName
        versionCode = $EffectiveVersionCode
        abi         = $Abi
        apkName     = $FinalApkName
        apkBytes    = $ApkInfo.Length
        apkSha256   = $Sha256Hash
        gitCommit   = $GitCommit
        builtAtUtc  = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
    }
    [System.IO.File]::WriteAllText(
        (Join-Path $ArchiveTargetDir 'release-meta.json'),
        (($MetaObject | ConvertTo-Json -Depth 2) + "`n"),
        $Utf8NoBom
    )

    Write-Host ''
    Write-Host 'Release build complete:' -ForegroundColor Green
    Write-Host "  APK     : $($ApkInfo.FullName) ($ApkSizeMb MiB / $($ApkInfo.Length) bytes)"
    Write-Host "  SHA256  : $Sha256Hash"
    Write-Host "  Digest  : $Sha256File"
    Write-Host "  Mapping : $ArchivedMapping"
} finally {
    Pop-Location
    foreach ($key in $OriginalEnv.Keys) {
        Restore-EnvVar -Name $key -Value $OriginalEnv[$key]
    }
}
