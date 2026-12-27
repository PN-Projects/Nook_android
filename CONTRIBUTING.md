# Contributing to Nook

Thank you for helping. Nook is a private app for two people, so the bar for privacy, security and robustness is
high. Please read this page before you open a pull request.

## Before you start

1. Read [CLAUDE.md](CLAUDE.md). Its non-negotiable rules apply to every change. The full specification is in
   [docs/](docs), and the docs are the source of truth.
2. For anything larger than a small fix, open an issue first so we can agree on the approach.
3. Security problems go through a private advisory, never a public issue ([SECURITY.md](SECURITY.md)).

## Development

You need JDK 17 or newer (the Android Studio JBR works) and the Android SDK (`ANDROID_HOME` or `local.properties`).

```bash
./gradlew verify      # the full gate: builds, unit tests, lint, Detekt, manifest, egress and licence checks
./gradlew unitTest    # JVM unit, property and fuzz tests only
./gradlew :app:installDebug
```

Instrumented tests need a device or emulator: `./gradlew connectedDebugAndroidTest`. The two-phone end-to-end
harness is in [tools/e2e](tools/e2e).

| Command | What it does |
|---|---|
| `./gradlew verify` | The full gate: debug and release (R8) builds, unit tests, lint with warnings as errors, Detekt, manifest and security-XML hardening, release dependency allowlist, forbidden API scan, module boundaries, hard-coded endpoint scan, asset licence check |
| `./gradlew detekt -Pnook.detektAutoCorrect` | Apply formatting fixes |
| `./gradlew :app:generateBaselineProfile` | Regenerate the baseline profile on a connected device (ADR-111); commit the file it writes under app/src/main/generated |
| `./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest` | Measure cold start and the journey's frames with and without the profile (device only) |
| `./gradlew compileDebugKotlin -Pnook.composeReports` | Write the Compose compiler's stability report for each module to build/reports/compose |
| `./gradlew --write-verification-metadata sha256 verify` | Record checksums after a reviewed dependency change. Run it from an empty Gradle home (`GRADLE_USER_HOME`), because some metadata is downloaded only on a cold cache, and check new hashes against the repository's published checksums. |

Signing keys are never committed. A local release build is signed only when all four `NOOK_RELEASE_*` variables are
set (ADR-052). On Windows, [tools/release/build-release.ps1](tools/release/build-release.ps1) builds one with a
separate local key. Keeping the project in a OneDrive folder can lock build files mid-build
(`AccessDeniedException`); if that happens, pause syncing or move the project.

### Project layout

```
app/                 Application, navigation, DI wiring, update card
core/                Shared engines: common, crypto, storage, protocol, signaling, rtc, update, ...
feature/             Screens: onboarding, lock, pairing, settings, chat, call, vault, watch, ...
build-logic/         Convention plugins and the security gates (verify)
config/              Egress allowlist, forbidden APIs, manifest and dependency policies, Detekt, lint
docs/                The specification: PRD, architecture, threat model, protocol, ADRs, roadmap, releasing
tools/               End-to-end harness, version policy, release tooling
.github/             CI, release pipeline, Dependabot, code owners, templates
.claude/             Claude Code skills, review agents and commands used to build Nook
```

Nook is built with [Claude Code](https://claude.com/claude-code). Changes to crypto, signaling, storage, the
manifest or logging also get an automated AI security review (the agents in [.claude/agents](.claude/agents)).
That is not a substitute for an independent audit, which Nook hasn't had yet.

## Rules that CI enforces

- **PR title**: [Conventional Commits](https://www.conventionalcommits.org/), for example
  `feat(chat): reply to a message`, `fix: pairing timeout` or `docs: explain the updater`. The title becomes the
  squash commit and the release-note line.
- **Version guard**: never write a version number into a build file. Versions come from release tags (see
  [docs/RELEASING.md](docs/RELEASING.md)).
- **Verify** must pass. It builds both variants and runs every module's unit tests, lint, Detekt and the policy gates.
- CI doesn't run emulator tests. If you change storage, crypto, the manifest or pairing, run
  `./gradlew connectedDebugAndroidTest` (and ideally the two-emulator harness in [tools/e2e](tools/e2e)) yourself, and
  say in the pull request what you ran.
- One approving review from a code owner. New commits dismiss earlier approvals, and every review thread must be
  resolved. Maintainers can bypass the review and the checks (see
  [docs/RELEASING.md](docs/RELEASING.md#branch-protection)).

## Code standards

- Follow [docs/ENGINEERING_STANDARDS.md](docs/ENGINEERING_STANDARDS.md): typed errors, timeouts, everything
  bounded, total parsers, stated complexity.
- Stay in the module layout. Features never import other features, and core modules never import features.
- No analytics, crash reporters, Firebase, Play Services or ads. No network host outside the egress allowlist.
- No secrets, private content or IP addresses in code, logs, tests, issues or pull requests.
- New dependencies need a justification in [docs/DECISIONS.md](docs/DECISIONS.md) and reviewed checksums in
  `gradle/verification-metadata.xml`.
- Write tests with the code. Protocol and crypto code needs property, fuzz and known-answer tests.

## Licence

By contributing, you agree that your contributions are licensed under the
[GNU AGPL-3.0-or-later](LICENSE), the project's licence.
