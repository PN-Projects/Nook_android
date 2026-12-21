<div align="center">

# Nook

### A private space for two people. No servers, no accounts, nobody in between.

**Pairing with safety words · Encrypted storage · App lock · Peer-to-peer by design** <br/>
<sub>Calls, chat, a private vault and watching films together are being built next, milestone by milestone.</sub>

[![CI](https://github.com/PN-Projects/Nook_android/actions/workflows/ci.yml/badge.svg)](https://github.com/PN-Projects/Nook_android/actions/workflows/ci.yml)
[![Release](https://github.com/PN-Projects/Nook_android/actions/workflows/release.yml/badge.svg)](https://github.com/PN-Projects/Nook_android/actions/workflows/release.yml)
[![Latest release](https://img.shields.io/github/v/release/PN-Projects/Nook_android?label=latest&color=c2185b)](https://github.com/PN-Projects/Nook_android/releases/latest)
[![License: AGPL-3.0-or-later](https://img.shields.io/badge/license-AGPL--3.0--or--later-blue)](LICENSE)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84)
![No backend](https://img.shields.io/badge/backend-none-success)
![Status: pre-1.0](https://img.shields.io/badge/status-pre--1.0%20(M3)-orange)

[**Download**](#-download) · [**Principles**](#-principles) · [**Status**](#-status) · [**Architecture**](#-architecture) · [**Security**](#-security) · [**Releases**](#-versioning-and-releases) · [**Build**](#-build-from-source) · [**Contributing**](#-contributing)

*Made with ♥ at **PN-projects***

</div>

---

Nook is a free, open-source Android app for a couple: two phones that know only each other. Once it is
finished it will have calls, chat, an encrypted vault for private photos and videos, and synchronized
movie nights from your own files. **There is no application backend.** The phones find each other through
public helpers (MQTT brokers, STUN and, if you choose, your own TURN relay), and those helpers only ever
see encrypted bytes and network addresses. Nothing is stored anywhere except your two phones.

> [!IMPORTANT]
> **Nook is pre-1.0 and has not had an independent security audit.** Today's releases contain the
> foundation: app lock, encrypted storage, identity keys, signaling and verified pairing (milestones M0
> to M3). Calls, chat and the vault are not in the app yet. See [Status](#-status). Please do not rely on
> Nook for sensitive content yet.

## 📥 Download

1. Open the [latest release](https://github.com/PN-Projects/Nook_android/releases/latest) and download
   `Nook-<version>-universal.apk`.
2. Check who signed it. `apksigner verify --print-certs Nook-*.apk` (from the Android SDK build-tools) must show
   this certificate SHA-256:

   `c5616f5d3a5c439e240c8272617f5f591fe64e010c58cc18db4127e074d8313d`

   `SHA256SUMS.txt` from the same page proves only that the download is intact, not who made it.
3. Install it. Android will ask you to allow installs from your browser or file manager.

After that, Nook can keep itself up to date. It first asks whether it may check once a day, and it asks again
before installing anything (see [In-app updates](#in-app-updates)). Both partners need Android 8.0 or newer.

## 🧭 Principles

| | |
|---|---|
| 🔒 **Private by construction** | No analytics, crash reporters, ads, Firebase or Play Services. Backups are off. Private screens block screenshots and screen recording. |
| 🛰️ **No backend** | Phones talk directly, peer to peer. Helpers on the network are interchangeable and see only ciphertext and IP addresses. |
| 🤝 **Verified, not trusted** | Pairing ends with four safety words that both of you compare in person or on a call. Nothing private is shared until you both confirm. |
| 🚫 **Allowlisted network** | The app may contact only the hosts in [config/egress/allowlist.txt](config/egress/allowlist.txt). Build gates and a two-emulator egress test enforce it. |
| 🧱 **Fail closed** | Any signature, fingerprint, replay or authentication failure stops the operation. Every parser is total, and every queue and buffer is bounded. |
| 📖 **Honest claims** | Nook never claims to be "unhackable". The exact claims, and what it cannot protect against, are in the [threat model](docs/SECURITY_AND_THREAT_MODEL.md). |

## 🚦 Status

The full plan is in [docs/ROADMAP.md](docs/ROADMAP.md). Each milestone has its own acceptance criteria and
a verification gate.

| Milestone | What it delivers | State |
|---|---|---|
| M0 | Foundation: modules, build gates, design system, assets pipeline | ✅ Done |
| M1 | Identity keys, crypto, encrypted database, app lock | ✅ Done |
| M2 | Wire protocol, signed and sealed signaling over public MQTT brokers | ✅ Done |
| M3 | Pairing by invitation, safety-word verification, partner trust and blocking | ✅ Done |
| — | Open source, CI/CD, automatic releases, verified in-app updates | ✅ Done |
| M4 / M4A | Peer session and calls; call-quality engineering | ⏭️ Next |
| M5 – M6B | Chat and presence, shared collections, mailbox ratchet, vault, stickers, history mirror | Planned |
| M7 – M8 | Watch together (sync mode, stream mode) | Planned |
| M9 – M9G | Couple features, location safety, activities, Intimacy Mode | Planned |
| M10 – M11 | Hardening, external review, 1.0 | Planned |

The latest test campaign is in [TEST_REPORT.md](TEST_REPORT.md). It covers 231+ unit tests, instrumented
tests, and two-emulator end-to-end runs of the debug and minified release builds, with the egress gate.
Open findings are listed there.

## 🧱 Architecture

```mermaid
flowchart TB
    subgraph PhoneA["Phone A"]
        direction TB
        UI_A["feature:* (Compose screens)"] --> CORE_A["core:* (crypto · storage · protocol · signaling · rtc · update)"]
    end
    subgraph PhoneB["Phone B"]
        direction TB
        UI_B["feature:*"] --> CORE_B["core:*"]
    end
    CORE_A <-. "signed + sealed signaling<br/>(opaque topics)" .-> MQTT[("Public MQTT brokers")]
    CORE_B <-. " " .-> MQTT
    CORE_A <== "peer-to-peer (WebRTC, from M4)" ==> CORE_B
    CORE_A -. "NAT discovery (M4)" .-> STUN[("STUN")]
    CORE_A -. "optional relay you run (M4)" .-> TURN[("TURN")]
    CORE_A -. "official builds: update check" .-> GH[("GitHub Releases")]
```

- **Modules.** `app` wires everything. Each `feature:*` is a screen area, and features never import each
  other. `core:*` holds shared engines: `common` (error taxonomy, bounded collections), `crypto`, `storage`
  (SQLCipher), `protocol`, `signaling`, `rtc`, `update` and more. The build fails if a boundary is crossed.
  See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
- **Errors.** One closed taxonomy (`NookError` with numeric codes) is used everywhere. There are no
  exceptions across module boundaries, and messages are free of secrets.
- **Built with** Kotlin, Jetpack Compose, Hilt and coroutines; SQLCipher for storage; Tink and Bouncy
  Castle for cryptography; the HiveMQ MQTT client for signaling; WebRTC for media, from M4.

## 🔐 Security

A short version of [docs/SECURITY_AND_THREAT_MODEL.md](docs/SECURITY_AND_THREAT_MODEL.md):

- **Pairing.** A single-use invitation that expires after 30 minutes starts an authenticated key exchange.
  It uses ephemeral and static X25519 and Ed25519 signatures, and the invitee commits before it reveals.
  Both people then compare four safety words, and a partner stays *Unverified*, with text only, until both
  confirm.
- **Signaling.** Every message is signed and sealed and has replay protection. Brokers see opaque topics,
  timing and IP addresses, but they cannot read, forge or replay anything.
- **At rest.** The database is encrypted with SQLCipher under a key wrapped by the Android Keystore. Media
  will be encrypted per file and deleted by crypto-shredding. Nothing private goes to shared storage, the
  gallery, logs, notifications or backups.
- **Build gates** on every change: manifest hardening, forbidden APIs, a hard-coded endpoint scan against
  the egress allowlist, a release dependency allowlist, verified dependency checksums, lint and Detekt.

**What Nook cannot do:** protect a phone that is already compromised; stop your partner from filming the
screen with another device; hide from the network that two IP addresses are talking. It also depends on
public helpers for connectivity, so it is less reliable than mainstream messengers. The comparison with
mainstream messengers is in section 13 of the threat model.

Found a vulnerability? Please report it privately. See [SECURITY.md](SECURITY.md).

### In-app updates

Official releases check this repository's GitHub Releases for a newer version and install it only after
you approve. The design is in [ADR-057](docs/DECISIONS.md).

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Checking: daily auto-check or "Check now"
    Checking --> UpToDate
    Checking --> Available: newer release
    Available --> NeedsInstallPermission: Update (installs not allowed yet)
    NeedsInstallPermission --> Downloading: you allow installs, app resumes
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
| **Transport** | HTTPS only, to exactly `github.com`, `release-assets.githubusercontent.com` and `objects.githubusercontent.com`. Other user-content hosts are refused. Every redirect hop (at most 5) is checked by the host rule and authorised by the runtime egress policy, and cleartext is forbidden app-wide. It is the only HTTP client allowed in the codebase (`checkForbiddenApis`). |
| **Privacy** | No GitHub API, cookies, cache or tokens. The User-Agent names only the app and version. A one-time notice explains the daily check before the first one, and you can switch it off there or in **Settings → Updates**. GitHub sees the IP address, the time and the app version of a phone that checks, but nothing you share in Nook. An IP address can still identify a household. |
| **Limits** | The manifest is at most 16 KiB. The APK must be exactly the published size, at most 256 MiB, and must fit in free space. Downloads resume from the partial file. Timeouts are 15 s to connect and 30 s per read, with an overall deadline for every request. |
| **Integrity** | The SHA-256 must equal the value in `nook-update.txt`, published by the release pipeline. |
| **Authenticity** | The package name, the version code and the signing key must match the installed app. Key rotation (APK Signature Scheme v3) is accepted. A copy signed with another key is refused as a security event: the card warns against installing it by hand and does not link to it. |
| **Install** | A `PackageInstaller` session whose result goes to a non-exported receiver. **You always confirm** on Android's own screen. The update card sits inside Nook's secure window, after unlock, and never appears as a notification. |

## 🚀 Versioning and releases

Releases are fully automated, and **nobody edits version numbers by hand.** The policy is in
[ADR-056](docs/DECISIONS.md).

```mermaid
flowchart LR
    PR["Pull request"] --> CHK{"5 required checks<br/>+ code-owner review"}
    CHK -->|pass| MERGE["Squash-merge to main"]
    MERGE --> PLAN{"Plan version"}
    PLAN -->|Dependabot PR or skip-release label| NONE["No release:<br/>ships with the next one"]
    PLAN -->|major bump pending| WAIT["Wait for the manual<br/>Major release workflow"]
    PLAN -->|otherwise| NEXT["Next version from tags<br/>patch +1 or semver:minor"]
    NEXT --> BUILD["Clean-room verify + build<br/>(no secrets, no caches)"]
    BUILD --> SIGN["Sign in the release environment<br/>(main only, no repo code runs)"]
    SIGN --> PUB["Tag vX.Y.Z + GitHub Release<br/>APK, nook-update.txt, SHA256SUMS"]
    PUB --> APP["Installed apps offer<br/>the update"]
```

| Event | Result |
|---|---|
| A pull request is merged | Next **patch** (`0.4.6 → 0.4.7`) |
| The merged PR has the `semver:minor` label | Next **minor** (`0.4.6 → 0.5.0`) |
| Patch reaches 99 | Rolls over (`0.4.99 → 0.5.0`). Minor and patch are each limited to 0–99. |
| Version reaches `x.99.99` | Automatic releases stop, and a **major release** is required |
| A Dependabot PR is merged, or the PR has `skip-release` | **No release**. The change ships with the next real release. |

Nook is on major line **0** until 1.0. The first merge publishes `0.1.0`. Android's version code always
increases:

$$
\text{versionCode} = 10000 \cdot \text{major} + 100 \cdot \text{minor} + \text{patch}
$$

**The versioning file.** [`version.properties`](version.properties) holds only the major line. The
**Version guard** check fails a pull request when:

- the file is missing or malformed;
- `major` skips a line or goes down;
- a major bump is mixed with other changes;
- a version is hard-coded in a build file.

Gradle also refuses to build a version outside the file's major line.

**Major release** (maintainers only):

1. Open a PR titled `release: major X.0.0` that changes **only** `version.properties` to `major=X`. Once it
   merges, automatic releases pause.
2. Go to *Actions → Major release → Run workflow* on `main` and type `X.0.0` to confirm.
3. The workflow checks your permission (admin or maintain), re-validates the file, builds, signs and
   publishes `vX.0.0`.

**Branch protection.** `main` accepts changes only through pull requests. Each one needs:

- the five checks: PR title, Version guard, Unit tests, Verify, and Integration tests (emulator);
- an up-to-date branch;
- an approving code-owner review, made after the last push;
- resolved review threads.

Merges are squash only, with linear history, and no force-push or deletion. Administrators can bypass the review
through a pull request, which a lone maintainer needs. The release pipeline re-runs every gate, as defined on
`main`, before it signs.
Release tags `v*` cannot be moved or deleted while their ruleset is active, because it has no bypass list.

**Signing.** The release key lives only in the `release` environment's encrypted secrets and in an offline backup.
Only workflows on `main` can use that environment. The signing job checks out no code and runs only `zipalign`
and `apksigner`. It also refuses any certificate other than the one pinned in
`config/release/signing-cert-sha256.txt`. The design and its residual risks are in [ADR-056](docs/DECISIONS.md).

| Label | Effect |
|---|---|
| `semver:minor` | Next release bumps the minor version |
| `skip-release` | Merge without publishing a release (docs, CI-only changes) |
| `release` | Major-release PRs |

## 🔧 Build from source

You need JDK 17 or newer (21 recommended; Android Studio's bundled JBR works), the Android SDK with
platform 37.1, and `sdk.dir` in a git-ignored `local.properties` (or `ANDROID_HOME`). The wrapper fetches
Gradle and checks it against the SHA-256 pinned in `gradle/wrapper/gradle-wrapper.properties`.

| Command | What it does |
|---|---|
| `./gradlew verify` | The full gate: debug and release (R8) builds, all unit tests, lint with warnings as errors, Detekt, manifest and security-XML hardening, release dependency allowlist, forbidden API scan, module boundaries, hard-coded endpoint scan, asset licence check |
| `./gradlew unitTest` | JVM unit, property and fuzz tests of every module |
| `./gradlew :app:installDebug` | Debug build (application id suffix `.debug`, updater off) |
| `./gradlew connectedDebugAndroidTest` | Instrumented tests on a device or emulator |
| `./gradlew detekt -Pnook.detektAutoCorrect` | Apply formatting fixes |
| `./gradlew --write-verification-metadata sha256 verify` | Regenerate dependency checksums after a reviewed dependency change |

Every resolved dependency is checked against `gradle/verification-metadata.xml`, so an unknown artifact or
a changed checksum fails the build.

**Signing.** Signing keys are never committed. A release build is signed only when all four of
`NOOK_RELEASE_KEYSTORE`, `NOOK_RELEASE_KEYSTORE_PASSWORD`, `NOOK_RELEASE_KEY_ALIAS` and
`NOOK_RELEASE_KEY_PASSWORD` are set in the environment. Otherwise it is left unsigned (ADR-052). Locally on
Windows, [tools/release/build-release.ps1](tools/release/build-release.ps1) creates a separate local key
outside the repository, protects its password with DPAPI, and builds `dist/Nook-<version>-local.apk`. Local
builds and forks are signed with their own keys, so they cannot update an official install, and they never
check for updates.

On Windows, keeping the project in a OneDrive folder can lock build files mid-build
(`AccessDeniedException`). If that happens, pause syncing or move the project.

## 📂 Project structure

```
app/                 Application, navigation, DI wiring, update card
core/                Shared engines: common, crypto, storage, protocol, signaling, rtc, update, ...
feature/             Screens: onboarding, lock, pairing, settings, chat, call, vault, watch, ...
build-logic/         Convention plugins and the security gates (verify)
config/              Egress allowlist, forbidden APIs, manifest and dependency policies, Detekt, lint
docs/                The specification: PRD, architecture, threat model, protocol, ADRs, roadmap
tools/e2e/           Two-emulator end-to-end harness and egress gate
tools/versioning/    Version policy (CI's Version guard)
tools/release/       Update manifest builder, local release build, signing-secret upload
.github/             CI, release pipeline, Dependabot, code owners, templates
.claude/             Claude Code skills, review agents and commands used to build Nook
```

The specification in [docs/](docs) is the source of truth. [CLAUDE.md](CLAUDE.md) lists the
non-negotiable rules and the reading order. Nook is built milestone by milestone with
[Claude Code](https://claude.com/claude-code), with independent security reviews after every change to
crypto, signaling, storage, the manifest or logging. Every change, generated or not, is reviewed by a
person and must pass the gates above before it merges; security-relevant changes also get an independent review.

## 🤝 Contributing

Contributions are welcome. Please read [CONTRIBUTING.md](CONTRIBUTING.md) first. In short:

- Open an issue for anything larger than a small fix.
- Use a Conventional Commits PR title, for example `feat(chat): reply to a message`.
- `./gradlew verify` must pass.
- No analytics, trackers or third-party services, ever.
- Never paste private content (messages, invitation text, safety words, IP addresses) into issues or PRs.

## 📄 License

Nook is free software under the [GNU Affero General Public License v3.0 or later](LICENSE). The bundled
fonts are under the SIL Open Font License 1.1, and their licence texts ship in the app. Every asset has a
licence entry in [assets/LICENSES.tsv](assets/LICENSES.tsv).
