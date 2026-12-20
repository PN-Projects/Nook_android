# Changelog

All notable changes, one section per milestone (docs/ROADMAP.md). Generated code requires human review; nothing here is production-ready until the release plan in SECURITY_AND_THREAT_MODEL.md is complete.

## M0 — Foundation and Decisions (2026-12-21)

### Added
- Gradle 9.9.4 multi-module build (36 modules: app, 16 core, 18 feature, plus build-logic) per ARCHITECTURE.md, with convention plugins and a version catalog.
- One-command milestone gate `./gradlew verify`: debug and release (R8) builds, unit tests, Android lint (warnings as errors), Detekt with ktlint formatting rules, manifest hardening for debug and release, forbidden-dependency scan, module-boundary check, hard-coded endpoint scan and asset licence check.
- Dependency verification: every resolved artifact pinned by SHA-256 in gradle/verification-metadata.xml; Gradle distribution checksum pinned in the wrapper.
- core:common: typed error taxonomy with stable codes and a redaction-safe context, the `Outcome` result type, a typed redacting logger (no free-form strings), dispatcher, clock and secure-random interfaces, time-sortable identifiers, bounded LRU cache, ring buffer, recent set, interval set, retry with capped full jitter, token bucket, poison counter and the runtime egress policy.
- core:testing fakes: controllable clock, scheduler clock, seeded random source, test dispatchers.
- core:designsystem: UX_SPEC tokens (colors, type, shape, spacing, motion), five themes, twelve partner accents with Oklab "us" blending and WCAG contrast enforcement, the Us motif and the secure window policy.
- core:assets: subset OFL fonts (Source Sans 3, Fraunces, Caveat) with licence texts; original launcher icon; assets/LICENSES.tsv.
- App shell: Hilt application, single secure activity showing an empty themed room screen; release builds log nothing.
- Hardened manifest: no backup or device transfer, no cleartext, system CAs only, only the launcher exported, no permissions; the profile-installer receiver is removed.
- Instrumented smoke test: launch, FLAG_SECURE on the launcher window, and an egress harness asserting zero bytes sent or received while the app starts and idles.
- ADR-011 (versions), ADR-012 (default STUN servers and brokers), ADR-029 (Tink and BouncyCastle instead of a libsodium binding), ADR-030 (target 36, compile 37.1), ADR-031 (JVM modules for pure logic); ADR-013 kept open for the owner.

### Verified
- `./gradlew verify` passes; 28 JVM unit tests pass.
- `:app:connectedDebugAndroidTest` passes (3 tests) on an API 36.1 emulator. Not verified on a physical phone.
