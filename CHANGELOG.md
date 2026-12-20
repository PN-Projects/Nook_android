# Changelog

All notable changes, one section per milestone (docs/ROADMAP.md). Generated code requires human review; nothing here is production-ready until the release plan in SECURITY_AND_THREAT_MODEL.md is complete.

## M1 — Identity, Crypto, Storage, Lock (2026-12-21)

### Added
- **core:crypto** (ADR-029): Ed25519 and X25519 (low-order points rejected), HKDF-SHA256, XChaCha20-Poly1305 with random nonces, AES-256-GCM-HKDF streaming encryption for vault files (64 KiB segments), SHA-256, and Argon2id with bounded parameters.
  - Every operation returns a typed `Outcome`. Closed, wrong-size or all-zero keys are refused.
  - `SecretBytes` zeroes on close under a read-write lock.
  - Domain-separated, length-prefixed associated data.
- **Android Keystore key wrapping** (ADR-036): AES-256-GCM, StrongBox first, the policy encoded in the alias, the version byte bound into the AD, creation serialized per alias, and the security level reported.
- **Identity keys** wrapped by the Keystore, with a redacted fingerprint type.
- **core:storage**: a SQLCipher database (raw 256-bit key, WAL) with every DATA_MODEL.md M1 entity and DAO, plus an exported schema and a migration harness that runs on encrypted files.
  - Every connection is hardened (foreign keys, secure delete, SQLCipher memory wiping, in-memory temp store, SQLCipher logging off). Each setting is read back, and the connection fails closed if a value does not match.
  - A per-session connection guard refuses any connection opened after lock.
- **Attachment vault**: random file names validated on every access, streaming encryption with atomic writes, per-file keys sealed to the attachment id, and seekable playback.
  - Open streams and channels are revoked at lock.
  - Crypto-shredding delete truncates the WAL (ADR-038).
  - A startup sweeper removes temporary and orphaned files (FR-MEDIA-18).
- **StorageSession**: unlock and lock are serialized and non-cancellable, with leases for in-flight work and a grace period. The database closes before its key is zeroed.
  - Keys are never silently regenerated next to existing data.
- **Wipe** (FR-SEC-7): lock, then destroy all Keystore keys, then delete or shred the database, vault, temp files, key blobs, preferences, caches, `app_*` directories and external app directories, then report residue.
  - The session stays wiped for the rest of the process.
- **feature:lock** (FR-SEC-1, FR-MEDIA-10, ADR-037): starts locked, uses the system prompt with the device-credential fallback, and locks on background after a configurable delay (default Immediately).
  - Background time is measured on the boot-elapsed clock, and content is hidden synchronously on return.
  - A phone without a screen lock is refused.
  - The lock screen is neutral and shows nothing private.
- **Vault streaming benchmark** (docs/perf/vault-streaming.md).
- **Frozen test vectors**: RFC 5869 case 3; label, AD and fingerprint bytes; and a streaming-format vector produced by an independent encoder (tools/vectors/streaming_aes_gcm_hkdf.py).
- **ADRs**: ADR-035 (ordinary indexes), ADR-036 (Keystore policy), ADR-037 (app lock), ADR-038 (crypto-shredding with WAL). DATA_MODEL.md now refers to ADR-035.
- **Release allowlist additions**, each traced to its direct dependency. The new jars were scanned for network APIs: BouncyCastle's network-capable JCA provider is banned by a new checkForbiddenApis rule, and the R8 release dex has no java.net or javax.net.ssl type references.
- **Forbidden-dependency prefixes** moved from build code to config/dependencies/denylist.txt. An empty list fails the build.
- **Permissions**: USE_BIOMETRIC and USE_FINGERPRINT (normal protection level, from androidx.biometric).

### Security review
- The M1 crypto review found two High issues: a SecretBytes race, and a Keystore policy that was ignored for existing keys. Both are fixed, along with all Medium and Low issues.
- The M1 storage review found one High issue: lock and unlock could be cancelled half-way, leaving keys in memory. That is fixed, along with all Medium issues:
  - WAL residue after crypto-shredding;
  - open streams surviving lock;
  - the database reopening with a zeroed key after lock;
  - wipe racing unlock;
  - silent key regeneration;
  - the Argon2 heap limit.
- The Low issues are fixed or documented in ADR-036.
- **Re-review: PASS** for M1 crypto and storage. It raised seven Low findings; four are fixed:
  - L1: new connections are refused before the database closes at lock.
  - L2: the WAL checkpoint runs even when a file shred fails.
  - L4: a missing database next to an existing key or vault is STORAGE_CORRUPT. Before, it opened an empty database and the sweeper then shredded the whole vault.
  - L6: an open that races with lock reports STORAGE_LOCKED.
- The other three are Open items below (L3, L5, L7).

### Verified
- `./gradlew verify` passes. JVM tests: core:crypto 25, core:storage 13, feature:lock 10, plus the existing suites.
- Instrumented tests on an API 36.1 emulator: app 3/3, core:crypto 6/6 (real Keystore), core:storage 17/17 (15 session and vault tests, 2 migration tests). These cover persistence across sessions, stolen-file inspection (no plaintext, no SQLite header), a wrong key failing closed, hardening read-backs, lock waiting for in-flight work, cancelled lock and unlock, reopen after lock refused, WAL truncation after a shred, stream revocation, wipe with no residue and no recreation, a missing database refusing to open (vault kept), and migration validation.
- Manual check on the emulator with a temporary PIN:
  - no screen lock: the app is refused;
  - with a PIN: the prompt opens automatically and the PIN unlocks the app;
  - back from Home: the app is locked again;
  - cancelling the prompt leaves the neutral lock screen.
- **Not verified:**
  - Physical phones, StrongBox hardware, and biometric hardware.
  - API 26 to 29 behaviour, which differs: authenticator classes, and no `unlockedDeviceRequired` before API 28.
  - Vault throughput on ARM phones (the benchmark ran only on the x86_64 emulator).
  - The emulator does not exercise deep-sleep timing.

### Open items
- Lock delay setting UI and the optional "require biometrics to unwrap keys" (settings milestone).
- Wrapping-key rotation after 30 days (M10).
- A database-only unlock for the Companion Link (M5B).
- Compose secure dialog wrapper: no app dialog exists yet; it lands with the first one.
- Re-confirm licences and enable signature verification before release (ADR-011, ADR-032).
- Before M5 message deletion: route every message and attachment delete through one shred-and-checkpoint API, and make the DAO deletes `internal` (re-review L3, ADR-038).
- A vault write still running past the lock grace period can rename its ciphertext into the vault after the wipe report. Its sealing key is already destroyed. Fix: check a revoked flag before the rename and re-check residue (re-review L5).
- A process-wide "wiped" flag in core:crypto, so wrappers outside StorageSession (identity) cannot create new aliases after a wipe (re-review L7).
- **Owner decision on ADR-013:** minimum API 26. Raising it to 30 would remove the weaker API 26 to 29 lock paths.

## M0 security review fixes (2026-12-21)

The independent security review of M0 returned FAIL; all High and Medium findings are fixed:
- Removed the EmojiCompat initializer, which could fetch an emoji font through Play Services (outside the egress allowlist).
- Manifest gate now verifies the contents of the network security config and backup rules, closes the permission and exported-value bypasses, checks URI grants, task affinity and declared permissions, and runs on every assemble and bundle.
- Endpoint scan rewritten (IANA TLD list, IP literals, templates, all shipped source sets and text resources).
- New checkForbiddenApis gate, because Detekt type resolution is inactive on Kotlin 2.4; narrowed Detekt exclusions.
- Release dependency allowlist (config/dependencies/allowlist.txt) plus a wider denylist.
- Release builds end the process on a crash without the platform crash report (dialog and DropBox); R8 strips library log calls. The runtime still logs "FATAL EXCEPTION" with the message before any handler runs (ADR-034).
- Logger identifiers are validated, and addresses can only be logged as an address kind.
- EgressPolicy is total, rejects non-ASCII hosts and returns an AuthorizedEndpoint token.
- Bounded Reconnect retry policy; LRU cache reports replaced values; empty task affinity; secure window applied to every activity through lifecycle callbacks.
- ADR-032 (dependency signatures before release), ADR-033 (security gates beyond Detekt), ADR-034 (residual crash logging).
- After a re-review: the forbidden-API scan now inspects code inside string templates; properties files are parsed with java.util.Properties; punycode TLDs, build-logic sources and more banned APIs (java.util.logging, System.out, DownloadManager, downloadable fonts, Class.forName) are covered; package tasks run the manifest gate; log events are limited to two segments.

Open from the review (Low): NookError.cause stays available to code (never printed); SafeContext integer values rely on review; Compose dialogs need a secure wrapper, which lands with the first dialog in M1.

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
