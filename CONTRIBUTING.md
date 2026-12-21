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

## Rules that CI enforces

- **PR title**: [Conventional Commits](https://www.conventionalcommits.org/), for example
  `feat(chat): reply to a message`, `fix: pairing timeout` or `docs: explain the updater`. The title becomes the
  squash commit and the release-note line.
- **Version guard**: never write a version number into a build file. Versions come from release tags (see the
  README, "Versioning and releases").
- **Unit tests**, **Verify** and **Integration tests (emulator)** must pass.
- One approving review from a code owner. New commits dismiss earlier approvals, and every review thread must be
  resolved.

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
