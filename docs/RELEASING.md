# Releasing Nook

This page is for maintainers and contributors. It explains how versions are numbered, how a merge becomes a
signed release, how `main` is protected and how the in-app updater checks what it installs. The decisions and
their residual risks are in [ADR-056](DECISIONS.md) (release pipeline) and [ADR-057](DECISIONS.md) (updater).

## Versioning

Releases are fully automated, and nobody edits version numbers by hand.

| Event | Result |
|---|---|
| A pull request is merged | Next **patch** (`0.4.6 → 0.4.7`) |
| The merged PR has the `semver:minor` label | Next **minor** (`0.4.6 → 0.5.0`) |
| Patch reaches 99 | Rolls over (`0.4.99 → 0.5.0`). Minor and patch are each limited to 0–99. |
| Version reaches `x.99.99` | Automatic releases stop, and a **major release** is required |
| A Dependabot PR is merged, or the PR has `skip-release` | **No release**. The change ships with the next real release. |

Nook is on major line **0** until 1.0, and the first merge publishes `0.1.0`. Android's version code always
increases: `versionCode = 10000 · major + 100 · minor + patch`.

[`version.properties`](../version.properties) holds only the major line. The **Version guard** check fails a pull
request when:

- the file is missing or malformed;
- `major` skips a line or goes down;
- a major bump is mixed with other changes;
- a version is hard-coded in a build file.

Gradle also refuses to build a version outside the file's major line. The policy code is
[`tools/versioning/version.py`](../tools/versioning/version.py).

### Major release

1. Open a PR titled `release: major X.0.0` that changes **only** `version.properties` to `major=X`. Once it merges,
   automatic releases pause.
2. Go to *Actions → Major release → Run workflow* on `main`, and type `X.0.0` to confirm.
3. The workflow checks that you have the admin or maintain role, re-validates the file, then builds, signs and
   publishes `vX.0.0`.

### Labels

| Label | Effect |
|---|---|
| `semver:minor` | The next release bumps the minor version |
| `skip-release` | Merge without publishing a release (docs or CI-only changes) |
| `release` | Release-engineering and major-release PRs |

## From merge to release

```mermaid
flowchart LR
    PR["Pull request"] --> CHK{"3 required checks<br/>+ code-owner review"}
    CHK -->|pass| MERGE["Squash-merge to main"]
    MERGE --> PLAN{"Plan version"}
    PLAN -->|Dependabot PR or skip-release label| NONE["No release:<br/>ships with the next one"]
    PLAN -->|major bump pending| WAIT["Wait for the manual<br/>Major release workflow"]
    PLAN -->|otherwise| NEXT["Next version from tags<br/>patch +1 or semver:minor"]
    NEXT --> REL["release environment (main only):<br/>verify, build and sign, check signer"]
    REL --> PUB["tag vX.Y.Z + GitHub Release<br/>APKs (universal + per ABI), SBOM,<br/>nook-update.txt, SHA256SUMS"]
```

The pipeline is [`release-pipeline.yml`](../.github/workflows/release-pipeline.yml): one job in the `release`
environment, which only workflow runs on `main` can use (ADR-058).

1. It decodes the signing key from the environment's secrets into the runner's temp folder.
2. It re-runs the full `verify` gate on the released commit; Gradle builds the official APK and signs it with that
   key, the same way `tools/release/build-release.ps1 -Version X.Y.Z -Official` does locally. The key is then
   deleted. The PR title check and the Version guard's pull-request checks are not re-run.
   With `-PnookAbiSplits=true` it builds one APK per ABI (arm64-v8a, armeabi-v7a, x86_64) next to the universal
   APK (ADR-112); the gate also writes the SBOM (`:app:releaseSbom`).
3. It refuses to publish unless there is exactly one APK per shipped ABI plus the universal one, each signed by the
   certificate pinned in [`config/release/signing-cert-sha256.txt`](../config/release/signing-cert-sha256.txt) and
   holding native libraries for exactly its ABIs.
4. It checks the CycloneDX SBOM against the dependency allowlist (`tools/release/sbom_check.py`).
5. It writes the release notes, the update manifest `nook-update.txt` (listing every APK; the app picks the one for
   its ABI) and `SHA256SUMS.txt` (every APK, the SBOM and the manifest), then creates the tag and the GitHub Release.

Before calling a release accepted (M11), copy [`release-reports/TEMPLATE.md`](release-reports/TEMPLATE.md) and run it
on two real phones (PRD section 13). Partners install with [`INSTALL.md`](INSTALL.md).

To check signing before a release, build the same APK locally with
`.\tools\release\build-release.ps1 -Version X.Y.Z -Official`. It needs the official key in
`%USERPROFILE%\.nook-signing\release`: restore it from the offline backup for the build and remove it again
afterwards (`upload-signing-secrets.ps1 -RemoveLocal`). The APK is written to `%LOCALAPPDATA%\Nook\release`, outside
OneDrive. It can update every official install: don't share it.

## CI

CI is kept lean, because GitHub Actions is a shared free resource. Each pull request runs three jobs and one Gradle
build; superseded runs are cancelled. Emulator (instrumented) tests and the two-phone end-to-end harness don't run in
CI. Run them locally before merging changes to storage, crypto, the manifest or pairing (CONTRIBUTING.md).
Dependabot opens at most one grouped pull request per ecosystem per month; security updates come as soon as they are
published.

## Branch protection

The "Protect main" ruleset accepts changes to `main` only through pull requests. Each one needs:

- the three checks: PR title, Version guard, and Verify (builds, every module's unit tests, lint, static analysis
  and the policy gates);
- an up-to-date branch;
- an approving code-owner review, made after the last push;
- resolved review threads.

Merges are squash only, with linear history, and no force-push or deletion.

Organisation and repository administrators can **bypass the ruleset** through a pull request: that skips the
review *and* the required checks. The bypass exists because GitHub doesn't let authors approve their own pull
requests, which a lone maintainer needs. After a bypassed merge, the release pipeline still re-runs `verify` as
it is defined on `main`. It doesn't re-run the Version guard, and a bypassed change could
also alter `verify` itself. Required reviewers on the `release` environment would close this gap; they aren't
enabled yet.

The "Immutable release tags" ruleset has no bypass list: while it is active, `v*` tags can't be updated or
deleted. Releases are also immutable, so published assets can't be replaced.

## Signing

- The official key is RSA-4096. It is kept in the `release` environment's encrypted secrets and in the
  maintainer's offline backup. [`upload-signing-secrets.ps1`](../tools/release/upload-signing-secrets.ps1) creates
  it on the maintainer's workstation and uploads it. The script then tells the maintainer to back it up and delete
  the workstation copy (`-RemoveLocal`).
- The certificate's SHA-256 is pinned in `config/release/signing-cert-sha256.txt` and published in
  [SECURITY.md](../SECURITY.md#check-that-a-download-is-genuine). Both CI and the release build check that the two
  match. Changing the pin is a key rotation: it needs a reviewed pull request, an ADR and an APK Signature Scheme v3
  lineage, or installed copies will refuse the update.
- Local builds ([`build-release.ps1`](../tools/release/build-release.ps1)) use a separate local key, so they can't
  update an official install, and their updater is off.

## In-app updates

Official builds check this repository's GitHub Releases for a newer version and install it only after the user
approves. The code is in [`core/update`](../core/update).

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Checking: daily auto-check or "Check now"
    Checking --> UpToDate
    Checking --> Available: newer release
    Available --> NeedsInstallPermission: Update (installs not allowed yet)
    NeedsInstallPermission --> Downloading: user allows installs
    Available --> Downloading: Update
    Downloading --> Available: Cancel (partial file kept)
    Downloading --> Verifying
    Verifying --> ReadyToInstall: size, SHA-256, package, version and signer match
    Verifying --> Failed: anything differs (file deleted)
    ReadyToInstall --> Installing
    Installing --> ReadyToInstall: Android dialog cancelled
    Installing --> [*]: Android replaces the app
```

| Layer | Control |
|---|---|
| **Who checks** | Only official builds made by CI. Debug, local and fork builds never make an update request. |
| **Transport** | HTTPS only, to exactly `github.com`, `release-assets.githubusercontent.com` and `objects.githubusercontent.com`. Every redirect hop (at most 5) is checked by the host rule and authorised by the runtime egress policy. Cleartext is forbidden app-wide. |
| **Privacy** | No GitHub API, cookies, cache or tokens. The User-Agent names only the app and version. A one-time notice comes before the first automatic check, and the check can be turned off in **Settings → Updates**. |
| **Limits** | The manifest is at most 16 KiB. The APK must be exactly the published size, at most 256 MiB, and fit in free space. Every request has an overall deadline. |
| **Integrity** | The SHA-256 must equal the value in `nook-update.txt`. |
| **Authenticity** | The package name, the version code and the signing key must match the installed app. A copy signed with another key is refused as a security event and never offered again. |
| **Install** | A `PackageInstaller` session whose result goes to a non-exported receiver. The user always confirms on Android's own screen. |

The update manifest is protected only by TLS and by who can publish releases; the APK's signature is what
Android finally enforces. See ADR-057 for the residual risks.
