#Requires -Version 7
# Creates (once) the OFFICIAL Nook release signing key and uploads it to the `release` GitHub Environment's encrypted
# secrets, which only workflows running on `main` can read (ADR-056). Run by a repository admin, once. It refuses to
# replace secrets that already exist: a new key cannot update installed copies without an APK Signature Scheme v3
# lineage (ADR-057), so rotation is a deliberate, documented procedure and not a re-run of this script.
#
#   .\tools\release\upload-signing-secrets.ps1 [-Repo PN-Projects/Nook_android]   # create if missing, upload
#   .\tools\release\upload-signing-secrets.ps1 -ShowPassword                       # show the password once, after you
#                                                                                  #   confirm, for your password manager
#   .\tools\release\upload-signing-secrets.ps1 -RemoveLocal                        # delete the workstation copy
#
# AFTER THE FIRST UPLOAD: copy %USERPROFILE%\.nook-signing\release\nook.p12 to offline storage (for example an
# encrypted USB drive), store its password in your password manager (-ShowPassword), then run -RemoveLocal. GitHub
# secrets cannot be read back: losing every copy of the key means installed apps can never be updated again.
#
# SECURITY: values are written to `gh secret set` on standard input with no trailing newline; they never appear on a
# command line, in shell history or in output. GitHub stores them encrypted and exposes them only to jobs that run in
# the `release` environment, whose deployment-branch policy admits `main` only (workflows from forks and pull requests
# never receive them). Organisations that keep release keys in AWS Secrets Manager can fetch them there through
# GitHub OIDC instead, with the IAM trust bound to this repository's `release` environment; Gradle is unaffected.
param(
    [string]$Repo = "PN-Projects/Nook_android",
    [string]$Environment = "release",
    [switch]$ShowPassword,
    [switch]$RemoveLocal
)
. (Join-Path $PSScriptRoot "signing-common.ps1")
$dir = Get-NookKeyDir "release"

if ($RemoveLocal) {
    if (-not (Test-Path $dir)) { Write-Host "No local release key at $dir."; return }
    if ((Read-Host "Type DELETE once the offline backup and its password are safe") -cne "DELETE") { return }
    Remove-Item -Recurse -Force $dir
    Write-Host "Removed $dir. Keep the offline backup safe: it is the only remaining copy outside GitHub."
    return
}
if ($ShowPassword) {
    # Shown once on the console, never copied to the clipboard (clipboard history and cloud sync would keep it).
    $passFile = Join-Path $dir "password.dpapi"
    if (-not (Test-Path $passFile)) { throw "No local release key at $dir." }
    Write-Host "Make sure no transcript is running (Start-Transcript or a transcription policy would record it)."
    if ((Read-Host "Type SHOW to display the release key password on this screen") -cne "SHOW") { return }
    Write-Host (Get-NookKeyPassword $passFile)
    Write-Host "Store it in your password manager, then clear this window (Clear-Host) and its scrollback."
    return
}

Initialize-NookJdk
gh auth status 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Log in first: gh auth login" }

# gh by absolute path: a bare name would let Windows run a gh.exe planted in the current directory first.
$gh = (Get-Command gh -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source

# Writes one secret through gh's standard input, without a trailing newline (PowerShell's pipeline would add one).
function Set-EnvironmentSecret([string]$Name, [string]$Value) {
    $psi = [System.Diagnostics.ProcessStartInfo]::new($gh)
    foreach ($a in @("secret", "set", $Name, "--env", $Environment, "-R", $Repo)) { $psi.ArgumentList.Add($a) }
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.UseShellExecute = $false
    $p = [System.Diagnostics.Process]::Start($psi)
    $p.StandardInput.Write($Value)
    $p.StandardInput.Close()
    $null = $p.StandardOutput.ReadToEnd()
    $err = $p.StandardError.ReadToEnd()
    $p.WaitForExit()
    if ($p.ExitCode -ne 0) { throw "gh secret set $Name failed: $err" }
}

# Never overwrite existing signing secrets: they cannot be read back, and a replaced key breaks updates for everyone.
$existing = & $gh secret list --env $Environment -R $Repo --json name --jq '.[].name'
if ($LASTEXITCODE -ne 0) { throw "Could not list the secrets of environment '$Environment' on $Repo." }
if ($existing -contains "NOOK_KEYSTORE_BASE64") {
    throw "Environment '$Environment' already has signing secrets. Key rotation needs an ADR and a v3 lineage (ADR-057)."
}

# The alias "nook" is fixed in release-pipeline.yml; it is not a secret.
$key = New-NookKey $dir "nook" "Nook Release"
$pass = Get-NookKeyPassword $key.PassFile
try {
    Set-EnvironmentSecret "NOOK_KEYSTORE_BASE64" ([Convert]::ToBase64String([IO.File]::ReadAllBytes($key.Keystore)))
    Set-EnvironmentSecret "NOOK_KEYSTORE_PASSWORD" $pass
    Set-EnvironmentSecret "NOOK_KEY_PASSWORD" $pass
} finally {
    $pass = $null
}
& $gh secret list --env $Environment -R $Repo
$cert = Get-NookCertSha256 $key
Write-Host "Signing secrets set on $Repo (environment '$Environment')."
Write-Host "Release signing certificate SHA-256 (public): $cert"
Write-Host "Next: put $cert in config/release/signing-cert-sha256.txt and SECURITY.md (a reviewed pull request)."
Write-Host "Then back up $($key.Keystore) offline, run -ShowPassword for your password manager, and -RemoveLocal."
