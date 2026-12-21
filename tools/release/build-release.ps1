# Builds a signed release APK LOCALLY, for testing on your own phones (ADR-052, ADR-056).
#   .\tools\release\build-release.ps1                     # <major>.0.0-local
#   .\tools\release\build-release.ps1 -Version 0.1.3      # a specific version name
#
# SECURITY
# * Local builds are signed with a LOCAL key (%USERPROFILE%\.nook-signing\local, created on first run), never the
#   official release key. Official releases are built, verified and signed only by CI (release-pipeline.yml), so a
#   local working tree can never produce an APK that installed official copies would accept as an update.
# * Local builds never turn the in-app updater on (no -PnookOfficialBuild).
# * The key's password reaches Gradle only through environment variables. Gradle runs without a daemon and without
#   the configuration cache, so the values do not outlive this build in a background process or on disk.
param(
    # MAJOR.MINOR.PATCH; defaults to "<major>.0.0-local" from version.properties.
    [string]$Version = ""
)
. (Join-Path $PSScriptRoot "signing-common.ps1")
$root = Resolve-Path (Join-Path $PSScriptRoot "..\..")
Initialize-NookJdk
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$buildTools = Get-ChildItem (Join-Path $sdk "build-tools") -Directory |
    Sort-Object { [version]($_.Name -replace '-.*$', '') } | Select-Object -Last 1
$apksigner = Join-Path $buildTools.FullName "apksigner.bat"

$key = New-NookKey (Get-NookKeyDir "local") "nook-local" "Nook Local Build"
$plainPass = Get-NookKeyPassword $key.PassFile
try {
    $env:NOOK_RELEASE_KEYSTORE = $key.Keystore
    $env:NOOK_RELEASE_KEYSTORE_PASSWORD = $plainPass
    $env:NOOK_RELEASE_KEY_PASSWORD = $plainPass
    $env:NOOK_RELEASE_KEY_ALIAS = $key.Alias
    Push-Location $root
    $gradleArgs = @(":app:assembleRelease", "--no-configuration-cache", "--no-daemon", "--console=plain")
    if ($Version) { $gradleArgs += "-PnookVersionName=$Version" }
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
$suffix = if ($name.EndsWith("-local")) { "" } else { "-local" }
$out = Join-Path $dist "Nook-$name$suffix.apk"
Copy-Item $apk $out -Force
& $apksigner verify --verbose --print-certs $out | Select-String "Verified using|Signer #1 certificate (DN|SHA-256)"
if ($LASTEXITCODE -ne 0) { throw "Signature verification failed" }
$sha = (Get-FileHash $out -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Host "Local release APK (local key, updater off): $out ($([math]::Round((Get-Item $out).Length / 1MB, 1)) MB, SHA-256 $sha)"
