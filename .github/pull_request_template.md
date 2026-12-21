<!-- Title: Conventional Commits, e.g. "feat(chat): reply to a message" or "fix: pairing timeout" (CI checks it). -->

## What and why

## How it was verified
<!-- ./gradlew verify, unit tests, instrumented or E2E runs, and anything NOT verified (e.g. no physical phones). -->

## Checklist
- [ ] Follows CLAUDE.md's non-negotiable rules and docs/ENGINEERING_STANDARDS.md (typed errors, bounded, total parsers).
- [ ] Docs updated in the same change; an ADR in docs/DECISIONS.md for any security-relevant decision.
- [ ] No secrets, private content or addresses in code, logs, tests or this description.
- [ ] New dependencies are allow-listed in docs/DECISIONS.md and their checksums reviewed.
- [ ] Label `semver:minor` for a new feature, `skip-release` for a change that should not publish a release.
