# Builds a signed release APK LOCALLY (ADR-052, ADR-056, ADR-058).
#   .\tools\release\build-release.ps1                            # <major>.0.0-local, local test key
#   .\tools\release\build-release.ps1 -Version 0.1.3             # a specific version name, local test key
#   .\tools\release\build-release.ps1 -Version 0.1.0 -Official   # official key: the same APK a CI release publishes
#
# SECURITY
# * By default the APK is signed with a LOCAL test key (%USERPROFILE%\.nook-signing\local, created on first run) and
#   the in-app updater stays off, so it can never replace or update an official install.
# * -Official signs with the official release key (%USERPROFILE%\.nook-signing\release; never created here) and turns
#   the updater on, like a CI release. That APK can update every official install: treat it like a published release
#   and do not share it. The script fails unless the signer matches config/release/signing-cert-sha256.txt.
# * The key's password reaches Gradle only through environment variables. Gradle runs without a daemon and without
#   the configuration cache, so the values do not outlive this build in a background process or on disk.
param(
    # MAJOR.MINOR.PATCH; defaults to "<major>.0.0-local" from version.properties.
    [string]$Version = "",
    # Sign with the official release key and build as an official release (requires -Version).
    [switch]$Official
)
. (Join-Path $PSScriptRoot "signing-common.ps1")
$root = Resolve-Path (Join-Path $PSScriptRoot "..\..")
Initialize-NookJdk
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$buildTools = Get-ChildItem (Join-Path $sdk "build-tools") -Directory |
    Sort-Object { [version]($_.Name -replace '-.*$', '') } | Select-Object -Last 1
$apksigner = Join-Path $buildTools.FullName "apksigner.bat"

if ($Official) {
    if ($Version -notmatch '^\d+\.\d+\.\d+$') { throw "-Official needs -Version MAJOR.MINOR.PATCH" }
    $dir = Get-NookKeyDir "release"
    if (-not (Test-Path (Join-Path $dir "nook.p12"))) { throw "No official key in $dir" }
    $key = @{ Keystore = (Join-Path $dir "nook.p12"); PassFile = (Join-Path $dir "password.dpapi"); Alias = "nook" }
} else {
    $key = New-NookKey (Get-NookKeyDir "local") "nook-local" "Nook Local Build"
}
$plainPass = Get-NookKeyPassword $key.PassFile
try {
    $env:NOOK_RELEASE_KEYSTORE = $key.Keystore
    $env:NOOK_RELEASE_KEYSTORE_PASSWORD = $plainPass
    $env:NOOK_RELEASE_KEY_PASSWORD = $plainPass
    $env:NOOK_RELEASE_KEY_ALIAS = $key.Alias
    Push-Location $root
    $gradleArgs = @(":app:assembleRelease", "--no-configuration-cache", "--no-daemon", "--console=plain")
    if ($Version) { $gradleArgs += "-PnookVersionName=$Version" }
    if ($Official) { $gradleArgs += "-PnookOfficialBuild=true" }
    & .\gradlew.bat @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw "Gradle release build failed" }
} finally {
    Pop-Location
    Remove-Item Env:\NOOK_RELEASE_KEYSTORE, Env:\NOOK_RELEASE_KEYSTORE_PASSWORD, Env:\NOOK_RELEASE_KEY_PASSWORD, `
        Env:\NOOK_RELEASE_KEY_ALIAS -ErrorAction SilentlyContinue
    $plainPass = $null
}

$major = (Select-String -Path (Join-Path $root "version.properties") -Pattern '^major=(\d+)').Matches[0].Groups[1].Value
$name = if ($Version) { $Version } else { "$major.0.0-local" }
$apk = Join-Path $root "app\build\outputs\apk\release\app-release.apk"
$dist = Join-Path $root "dist"
New-Item -ItemType Directory -Force $dist | Out-Null
$out = if ($Official) { Join-Path $dist "Nook-$name-universal.apk" }
       elseif ($name.EndsWith("-local")) { Join-Path $dist "Nook-$name.apk" }
       else { Join-Path $dist "Nook-$name-local.apk" }
Copy-Item $apk $out -Force
$sig = & $apksigner verify --verbose --print-certs $out
if ($LASTEXITCODE -ne 0) { throw "Signature verification failed" }
$sig | Select-String "Verified using v[23]|Number of signers|Signer #1 certificate (DN|SHA-256)" | ForEach-Object Line
if ($Official) {
    $pin = Get-Content (Join-Path $root "config\release\signing-cert-sha256.txt") |
        Where-Object { $_ -match '^[0-9a-f]{64}$' } | Select-Object -First 1
    $line = $sig | Where-Object { $_ -match '^Signer #1 certificate SHA-256 digest: [0-9a-f]{64}$' } |
        Select-Object -First 1
    $cert = if ($line) { $line.Substring($line.Length - 64) } else { "" }
    if (-not $pin -or $cert -ne $pin) { Remove-Item $out; throw "Signed by '$cert', expected the pinned '$pin'" }
}
$sha = (Get-FileHash $out -Algorithm SHA256).Hash.ToLowerInvariant()
$kind = if ($Official) { "OFFICIAL key, updater on" } else { "local key, updater off" }
Write-Host "Release APK ($kind): $out ($([math]::Round((Get-Item $out).Length / 1MB, 1)) MB, SHA-256 $sha)"
