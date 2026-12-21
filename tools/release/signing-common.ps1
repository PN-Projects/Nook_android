# Shared helpers for tools\release\*.ps1 (ADR-052, ADR-056). Dot-source it; it defines functions only.
#
# SECURITY
# * Keys live OUTSIDE the repository and outside OneDrive, under %USERPROFILE%\.nook-signing\<purpose>, in a folder
#   whose ACL grants only the current Windows user (by SID), with inheritance removed. A failed ACL change aborts.
# * Each key's password is random (256 bits) and stored only encrypted with Windows DPAPI (CurrentUser): it protects
#   against a copied disk, not against malware running as this user. That is why the OFFICIAL release key should not
#   stay on a workstation: upload it, back it up offline, then remove the local copy (upload-signing-secrets.ps1).
# * Passwords reach keytool and Gradle through process environment variables only, never a command line (visible in
#   process listings) and never output.

$ErrorActionPreference = "Stop"

function Get-JavaMajor([string]$JavaHome) {
    $rel = Join-Path $JavaHome "release"
    if (-not (Test-Path $rel)) { return 0 }
    $v = (Select-String -Path $rel -Pattern 'JAVA_VERSION="(\d+)(\.(\d+))?').Matches[0].Groups
    if ($v[1].Value -eq "1") { return [int]$v[3].Value } else { return [int]$v[1].Value }
}

# AGP 9 needs JDK 17+; prefer Android Studio's JBR so the same JDK writes and reads the PKCS#12 store.
function Initialize-NookJdk {
    if ($env:JAVA_HOME -and (Get-JavaMajor $env:JAVA_HOME) -ge 17) { return }
    $candidates = @("C:\Program Files\Android\Android Studio\jbr") +
        (Get-ChildItem "C:\Program Files\Eclipse Adoptium", "C:\Program Files\Microsoft", "C:\Program Files\Java" `
            -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | ForEach-Object FullName)
    $jdk = $candidates | Where-Object { (Get-JavaMajor $_) -ge 17 } | Select-Object -First 1
    if (-not $jdk) { throw "JDK 17+ not found; set JAVA_HOME to a JDK 17 or newer." }
    $env:JAVA_HOME = $jdk
}

function Get-NookKeyDir([ValidateSet("local", "release")][string]$Purpose) {
    Join-Path (Join-Path $env:USERPROFILE ".nook-signing") $Purpose
}

function Protect-OwnerOnly([string]$Dir) {
    $sid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    icacls $Dir /inheritance:r /grant:r "*${sid}:(OI)(CI)F" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Could not restrict $Dir to the current user (icacls exit $LASTEXITCODE)." }
}

# Creates an RSA-4096 PKCS#12 key (store and key share one random password) unless it exists. Returns its paths.
function New-NookKey([string]$Dir, [string]$Alias, [string]$Name) {
    $keystore = Join-Path $Dir "nook.p12"
    $passFile = Join-Path $Dir "password.dpapi"
    if (Test-Path $keystore) { return @{ Keystore = $keystore; PassFile = $passFile; Alias = $Alias } }
    New-Item -ItemType Directory -Force $Dir | Out-Null
    Protect-OwnerOnly $Dir
    $bytes = New-Object byte[] 32
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    $plain = [Convert]::ToBase64String($bytes)
    ConvertTo-SecureString $plain -AsPlainText -Force | ConvertFrom-SecureString | Set-Content $passFile
    $env:NOOK_KEYGEN_PASS = $plain
    try {
        $keytool = Join-Path $env:JAVA_HOME "bin\keytool.exe"
        # ~27 years of validity, beyond any update horizon; RSA-4096 is accepted by every supported Android version.
        & $keytool -genkeypair -keystore $keystore -storetype PKCS12 -alias $Alias -keyalg RSA -keysize 4096 `
            -validity 10000 -dname "CN=$Name" -storepass:env NOOK_KEYGEN_PASS -keypass:env NOOK_KEYGEN_PASS | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "keytool failed (exit $LASTEXITCODE)" }
    } finally {
        Remove-Item Env:\NOOK_KEYGEN_PASS -ErrorAction SilentlyContinue
        $plain = $null
    }
    return @{ Keystore = $keystore; PassFile = $passFile; Alias = $Alias }
}

function Get-NookKeyPassword([string]$PassFile) {
    [System.Net.NetworkCredential]::new("", (Get-Content $PassFile | ConvertTo-SecureString)).Password
}

# SHA-256 of the key's certificate: public, the value apksigner prints and SECURITY.md publishes.
function Get-NookCertSha256($Key) {
    $env:NOOK_KEY_PASS_READ = Get-NookKeyPassword $Key.PassFile
    try {
        $keytool = Join-Path $env:JAVA_HOME "bin\keytool.exe"
        $out = & $keytool -list -v -keystore $Key.Keystore -storetype PKCS12 -alias $Key.Alias `
            -storepass:env NOOK_KEY_PASS_READ
        if ($LASTEXITCODE -ne 0) { throw "keytool -list failed (exit $LASTEXITCODE)" }
    } finally {
        Remove-Item Env:\NOOK_KEY_PASS_READ -ErrorAction SilentlyContinue
    }
    $pattern = '^\s*SHA256:\s*([0-9A-F:]+)\s*$'
    $line = $out | Where-Object { $_ -match $pattern } | Select-Object -First 1
    if (-not $line -or $line -notmatch $pattern) { throw "No SHA-256 fingerprint in keytool output" }
    return ($Matches[1] -replace ':', '').ToLowerInvariant()
}
