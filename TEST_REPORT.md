# Nook — Test Report (M3: end-to-end campaign and hardening round)

| | |
|---|---|
| **Date** | 2026-12-21 |
| **Build under test** | `e09f895` (M3) with the campaign fixes (`09d32ea`), then the hardening round committed with this update |
| **Version** | 0.1.0-m0, versionCode 1 |
| **Scope** | Everything implemented through M3: identity, crypto, encrypted storage, app lock, protocol and signaling, pairing and verification, and the pairing UI |
| **Verdict** | **PASS on emulators.** The campaign found and fixed three defects (D1 to D3). The hardening round fixed F1 to F6, F8 and F9 and part of F7, and its new end-to-end harness found and fixed three more bugs (D4 to D6). **One Medium finding is open (F10)**, plus the items in section 6. |

> This report covers automated and emulator testing only. No physical phone was used. The code and configuration were generated and need human review. **Nothing here is production-ready.** That needs, at least:
> - the release plan in SECURITY_AND_THREAT_MODEL.md;
> - the Release Test Plan on two physical phones (TESTING_STRATEGY section 7);
> - real release keys held in a secret store;
> - an independent security audit;
> - closing F10.

---

## 0. Latest results: hardening round (findings F1 to F9)

This round fixed the open findings of the campaign below and added a repeatable two-emulator harness, `tools/e2e/run.py`. Every number comes from the final code, except the debug E2E run. That run used an APK built just before the last review fixes (the breaker's trial token and the handler timeout), and the release run below covers both.

| Gate | Result |
|---|---|
| `./gradlew verify` (lint, detekt, module boundaries, endpoint, forbidden-API and license checks, manifest hardening, dependency verification, debug and release builds) | **PASS** |
| JVM unit, property, known-answer and integration tests | **PASS**: 231 tests in 31 classes, 0 failed, 2 opt-in live tests skipped |
| Instrumented tests, both emulators | **PASS**, per device: app 5/5, core:crypto 6/6, core:designsystem 1/1, core:storage 17/17 (+1 benchmark skipped by design) |
| **E2E, debug build**, all seven scenarios (install, pair, logs, negatives, offline, unreachable, block) | **PASS: 50/50** |
| **E2E, release build (R8)**, all seven scenarios | **PASS: 50/50**. Comparison in 7.1 s and 10.1 s; recovery after the outage 14.3 s; helpers notice after 24.1 s; 0 autofill sessions; clean logs |
| Egress gate (every E2E run, from installation to the end) | **PASS**: only the three brokers' TLS ports and DNS to the device's own resolver; 0 violations; gate healthy |
| Independent security reviews | Three rounds. Round 1 failed (one High, three Medium), and all were fixed. Round 2 found no Critical or High. Round 3, on D4 to D6, found one Medium (fixed) and three Lows (two fixed, one accepted; ADR-051) |

**Scenario results (debug run; the same checks run on release)**

| Check | Result |
|---|---|
| Exact permission set (INTERNET, ACCESS_NETWORK_STATE, USE_BIOMETRIC, USE_FINGERPRINT, the AndroidX receiver permission) | PASS on both phones |
| Other apps cannot capture playback (F4) | PASS (`ALLOW_CAPTURE_BY_SYSTEM`) |
| No autofill session for the invitation field (F1) | PASS: 0 sessions |
| Comparison reached | 7.1 s (joiner) and 10.1 s (inviter); "You are paired" 4.1 s after both confirmed |
| App logs free of addresses, invitation text, safety words and transport lines (D3, F9) | PASS on both phones |
| Reused, truncated, non-invitation and own invitation refused | PASS |
| "It does not match" ends both phones with the right message, nothing saved | PASS (it failed before D4 was fixed) |
| Offline notice (F2) | shown 5.1 s after the joiner went offline |
| Recovery after a 20 s outage (F3, target under 20 s) | 12.3 s (it was 29 to 32 s) |
| "Can't reach Nook's connection helpers" notice (F2), with DNS broken | shown after 24.0 s (20 s grace); clears and pairing continues once DNS works |
| Remove and block, then the blocked phone's new invitation | refused |
| Accessibility: every control labelled and at least 48 dp | PASS on 6 screens (pairing home, invite, join, compare, room, settings) |

**Coverage (JaCoCo 0.8.16, line coverage of the JVM unit tests, `./gradlew coverageReport -Pnook.coverage`)**

| Module | Lines | Branches |
|---|---|---|
| :core:common | 80.7 % (464/575) | 67.3 % (239/355) |
| :core:crypto | 60.3 % (371/615) | 49.0 % (141/288) |
| :core:designsystem | 27.5 % (141/512) | 9.0 % (15/166) |
| :core:protocol | 94.9 % (577/608) | 77.3 % (347/449) |
| :core:signaling | 87.6 % (839/958) | 66.6 % (299/449) |
| :core:storage | 8.6 % (252/2921) | 10.4 % (79/760) |
| :feature:lock | 40.3 % (96/238) | 41.3 % (43/104) |
| :feature:pairing | 55.6 % (809/1456) | 49.2 % (449/913) |

No JVM unit tests: `:app`, `:feature:onboarding`, `:feature:room` and `:feature:settings`, whose M0 to M3 code is exercised only by the instrumented and E2E runs; and the modules of later milestones, which have no source code yet.

Device-tested code (storage, Keystore, Compose UI) shows low JVM coverage by design: its tests are instrumented, and JaCoCo does not count them here. TESTING_STRATEGY section 6 targets 85 % for core and 70 % for features; core:crypto, core:designsystem, core:storage and both features are below it on this measure. Mutation testing has not been run.

### Defects found by the new harness (all fixed, with regression tests)

| ID | Severity | Defect | Fix and guard |
|---|---|---|---|
| D4 | **High** (correctness) | **"It does not match" never reached the inviter.** The abort handler ran inside the pairing run's coroutine and stopped that run, which cancelled itself. Its next storage call then threw before the failure screen was published. The inviter stayed on the comparison, with its broker connections closed, until the 30-minute deadline. The JVM suites missed it because their in-memory store never suspends, while Room always does. | Frame and tick handlers finish under the coordinator's lock as non-cancellable, bounded by a 30 s timeout that fails closed. The in-memory store now suspends like Room; 8 JVM tests failed with that change before the fix and pass after it. Device check: the E2E mismatch scenario. |
| D5 | Medium (robustness) | **A broker could stay refused for every subscription.** When a subscription closed while holding the circuit breaker's single half-open trial, the trial was never returned. | `CircuitBreaker.abandonTrial(permit)`, with a permit that names the trial so that a stale one releases nothing (security review round 3, M1). `BrokerFanoutTest` reproduces the case; it failed with the release disabled. |
| D6 | Medium (robustness) | **A network change could be ignored.** After a burst of network callbacks, the reconnect limiter dropped requests instead of deferring them. | Requests are deferred to the next refill, still at most 3 at once and then one per 20 s (ADR-051). Covered by `ReconnectLimiterTest`. |

### Test-tooling fixes found on the way (no app change)

- The egress gate first flagged UDP to `10.0.2.3:53`. Android charges the DNS resolver's sockets to the app's UID. The gate now allows DNS only to the resolvers the device reports, and anything else on port 53 or 853 fails the run (ADR-054).
- The release run's test-signing failed because the JDK on PATH (17) could not read the debug keystore written by Android Studio's JDK 21. `run.py` now signs with `JAVA_HOME`'s JDK and reports apksigner's error.

---

## 1. Summary of the original campaign (before the hardening round)

| Area | Result |
|---|---|
| Static analysis (lint, detekt, module boundaries, endpoint, forbidden API and license checks, manifest hardening, dependency verification) | **PASS**: 0 lint issues in 33 modules, 0 detekt findings |
| JVM unit, property and known-answer tests | **PASS**: 214 tests, 0 failed, 2 opt-in live tests skipped in the gate (run separately below) |
| Fuzzing (60 s per target, 8 targets) | **PASS**: about 833 million executions, 0 crashes |
| Independent test vectors (Python, `cryptography` and `hashlib`, not Tink) | **PASS**: M2 and M3 |
| Integration over the in-memory hub (two and three simulated phones) | **PASS** (part of the unit suites) |
| Live public brokers (JVM) | **PASS** for pairing. The per-broker test **FAILED** on `test.mosquitto.org:8886`, which was degraded at the time of the test (external, section 5.4) |
| Instrumented tests on 2 emulators | **PASS**: 28 per device (1 benchmark skipped by design, then run separately) |
| **Two-emulator end-to-end pairing over the real public brokers** (the M3 acceptance test) | **PASS**: debug and release builds, normal network, EDGE profile and a 20 s outage |
| E2E negative and attack scenarios (reused, malformed or own invitation; mismatch; block) | **PASS** |
| Security checks on device (FLAG_SECURE, recents, logs, storage, backup, egress) | **PASS**, with one open privacy finding (autofill, F1) |
| Monkey stress test (2 × 5,000 events, release build) | **PASS**: 0 crashes, 0 ANRs |
| Accessibility spot check (10 pairing screens) | **PASS**: all controls labeled and at least 48 dp |
| Performance (vault throughput on the emulator) | Measured (section 5.9); emulator numbers only |

**Defects found and fixed by this campaign**

| ID | Severity | Defect | Fixed by |
|---|---|---|---|
| D1 | **Critical** | The app had **no INTERNET permission**, so pairing could never reach a broker on a real device | ADR-048, manifest and allowlist, new instrumented test |
| D2 | **Critical** | The **release (R8) build crashed** on its first broker connection: Netty reflection broke | ADR-049, keep rules in `core/signaling/consumer-rules.pro` |
| D3 | Medium | **Netty still logged in release builds**: renamed loggers escaped the `io.netty` switch | Root java.util.logging logger switched off, new unit test |

The existing JVM, hub and instrumented suites could not catch any of the three. D1 and D2 only appear on a real Android device, and D2 only in a minified build. The new two-device end-to-end run caught all three.

---

## 2. Environment

| Item | Value |
|---|---|
| Host | Windows 11 Home 10.0.26300, 16 logical CPUs, 16 GB RAM, NVIDIA RTX 3050 Ti Laptop GPU |
| Emulator | Android Emulator 36.4.9.0 (QEMU-based), hardware acceleration |
| Phone A | `emulator-5554`, AVD `Medium_Phone_API_36.1`, 2 GB RAM, SwiftShader GPU |
| Phone B | `emulator-5556`, AVD `Nook_Phone_B` (a clone made for this campaign, same system image), 3 GB RAM, host GPU |
| System image | Android 16 (API 36.1), `google/sdk_gphone64_x86_64/emu64xa:16/BE4B.251210.005`, Google Play, x86_64 |
| Device lock | PIN set on both emulators; Nook requires a device screen lock |
| Build | Gradle 9.9.4, AGP 9.5.3, Kotlin 2.4.21, JDK 17 (Android Studio JBR), detekt 1.23.8 |
| Key libraries | Tink 1.24.0, SQLCipher 4.22.0, HiveMQ MQTT client 1.4.2 (Netty 4.1.140), ZXing 3.6.0, Compose BOM 2026.12.00 |
| Brokers (real, public) | `broker.hivemq.com:8883`, `broker.emqx.io:8883`, `test.mosquitto.org:8886` (TLS) |
| E2E tooling | adb and uiautomator, driven from Python 3.12. The QR is captured on the host and decoded with `zxing-cpp`, which is independent of the app's ZXing |
| Release signing | The release APK was signed with the local **debug** keystore for installation only (test use) |

A first attempt to boot phone B with 2 GB RAM and software rendering thrashed (load average 33, 77 % I/O wait). Phone B was rebooted with 3 GB and the host GPU; this was an environment issue, not an app issue.

---

## 3. Defects found and fixed

### D1 — Critical — No INTERNET permission (pairing impossible on a device)

- **Symptom.** In the two-emulator run, phone B stayed on "Reaching your partner" for 60 s and more, and phone A never saw it. No error appeared on either phone.
- **Evidence.**
  - `aapt2 dump badging` listed only USE_BIOMETRIC, USE_FINGERPRINT and the AndroidX receiver permission.
  - Phone B's log showed `E libc: socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC) failed ...: Operation not permitted`.
  - `dumpsys package` showed INTERNET not granted.
- **Why the tests missed it.** The JVM `LivePairingTest` and `LiveBrokerTest` run outside Android's permission model. The M0 smoke test "no traffic at startup" passed only because sockets were impossible.
- **Fix.** Added `android.permission.INTERNET` (normal protection level) to `app/src/main/AndroidManifest.xml` and `config/manifest/permission-allowlist.txt`, each with its reason (ADR-048). Egress stays limited by EgressPolicy and `network_security_config`.
- **Regression guard.** A new instrumented test, `FoundationSmokeTest.requestsExactlyTheAllowListedPermissionsAndHoldsInternet`, asserts the exact requested-permission set and that INTERNET is granted. It passes on both emulators.
- **Retest.** The fresh two-emulator pairing passes (section 5.6).

### D2 — Critical — The release build died on the first broker connection

- **Symptom.** With the minified release build, tapping "Invite my partner" brought back the system unlock prompt: the process had died.
- **Evidence.**
  - Phone A's log: `ExceptionInInitializerError … Caused by: java.lang.IllegalArgumentException: Can't find '[toLeakAwareBuffer]' in h`, then `Process app.nook.together (pid 22264) has died`.
  - Netty's `ResourceLeakDetector` looks up `AbstractByteBufAllocator.toLeakAwareBuffer` by name, and R8 had renamed it.
- **Why the tests missed it.** Debug builds, JVM tests and instrumented tests are not shrunk.
- **Fix.** Added HiveMQ's documented Android rules to `core/signaling/consumer-rules.pro` (ADR-049):
  - `-keepclassmembernames class io.netty.** { *; }`
  - `-keepclassmembers class org.jctools.** { *; }`

  Both keep names only; they add no entry points.
- **Retest.** The fresh release pairing passes on both emulators (12/12 and 10/10), with no process deaths.
- **Recommendation.** Make "pair two devices on the minified release build" a required release-gate step (it is now in ADR-049).

### D3 — Medium — Netty logged to logcat in release builds

- **Symptom.** Release logs contained lines tagged `k72` and `la1`: Netty's PlatformDependent notice and "Failed to find a usable hardware address … using random bytes: …".
- **Cause.** `HiveMqRuntime` switched off only the java.util.logging logger named `io.netty`. R8 renames Netty's classes, so their loggers no longer sit under that name. The lines seen carried no secret or address, but the same path can carry addresses (CLAUDE.md rule 2).
- **Fix.** The root java.util.logging logger is switched off; nothing in Nook logs through java.util.logging.
- **Regression guard.** A new unit test, `HiveMqRuntimeTest`, checks that renamed logger names are silenced.
- **Retest.** The final release run shows 0 library log lines and no IP addresses in either phone's log.

---

## 4. Findings and their status

**Status after the hardening round**

| ID | Status | Evidence |
|---|---|---|
| F1 | **Fixed** (ADR-050) | NookSecretTextField: autofill opt-out per node, text menu limited to Paste, masked at once, no keyboard learning. A forbidden-API rule bans other text inputs and autofill opt-ins. Checked by an instrumented semantics test and by the E2E autofill check (0 sessions). **Not verified:** the Paste-only menu filter. The menu with an Autofill item never appeared on the emulator, before or after the fix. |
| F2 | **Fixed** (ADR-051) | The invite, joining and comparison screens show "Offline" at once and "Can't reach Nook's connection helpers yet" after 20 s online without a broker. The E2E run measured 5.1 s and 24.0 s. UX_SPEC section 3.2 updated. |
| F3 | **Fixed** (ADR-051) | A default-network monitor (ACCESS_NETWORK_STATE, normal protection level) triggers a paced reconnect that clears outage back-off. Recovery measured at 12.3 s. |
| F4 | **Fixed** (ADR-055) | `allowAudioPlaybackCapture="false"`, plus the runtime capture policy. Enforced by the manifest hardening task and checked by an instrumented test and the E2E run. |
| F5 | **Fixed** (ADR-050) | Secret fields mask every character at once. |
| F6 | **Fixed** (ADR-054) | Automated egress gate in `tools/e2e`, instead of the recording proxy, which would need a user CA that the network security config refuses. |
| F7 | **Partly fixed** (ADR-053) | Coverage is measured (section 0) and is below target in several modules. Mutation testing is still not done. |
| F8 | **Fixed for the emulator gate** (ADR-054) | Every E2E run samples the app's sockets about 5 times a second, from installation to the end. It fails on any other endpoint, any listening socket, other UDP, DNS to another server, or a gate that could not watch. Limits: a connection shorter than one sampling interval can be missed, and it sees addresses, not names. |
| F9 | **Fixed** (ADR-055) | Logging is silenced in `attachBaseContext`, before content providers; Netty leak detection is disabled. The E2E log check passes on the release build. |
| **F10** | **Open, Medium** (privacy) | **Accessibility services can read the invitation field's text.** uiautomator, like any accessibility service, reads the real text through the accessibility tree, although the field is marked as a password. A malicious accessibility service could read a pasted invitation. Options: keep the text out of the node, or warn when an untrusted accessibility service is enabled. Needs a decision and its own security review (ADR-050). |

The original findings, as recorded by the campaign:

| ID | Severity | Finding | Recommendation |
|---|---|---|---|
| F1 | **Medium** (privacy) | **System autofill sees the invitation field.** `SecureWindow` sets `IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS` on the window's root view, but Compose's semantics-based autofill (Android 16) still opened autofill sessions with the Play Services autofill service, three fill requests on phone B. No save prompt appeared in any run, and the field was empty when each request was made. The invitation is a secret; a password manager must never be offered it. | Opt the field out of autofill at the Compose level (content type or semantics) and add an instrumented test asserting no autofill session for the join field. Needs its own security review. |
| F2 | **Medium** (robustness, spec gap) | **No message when no broker is reachable.** With networking impossible (D1) or during an outage, the joiner shows "Reaching your partner" until the invitation expires (up to 30 min). No doc specifies what pairing should show when every broker fails. | Add to UX_SPEC.md and ADR: surface broker health on the joining and invite screens (for example "Can't reach the helper servers. Check your connection.") after a bounded time. |
| F3 | Low | **About 30 s to recover after an outage.** After the network returned, both phones reached the comparison 29–32 s later (reconnect back-off). | Check the back-off cap against CALL_QUALITY and the connectivity-ladder targets in M4; consider reconnecting immediately on a network-available callback (that would need ACCESS_NETWORK_STATE, with an ADR). |
| F4 | Info (M4) | `ALLOW_AUDIO_PLAYBACK_CAPTURE` is set (the platform default for targetSdk 29+). It is harmless now, with no audio. | Set `android:allowAudioPlaybackCapture="false"` when M4 adds calls. |
| F5 | Info | Compose `BasicSecureTextField` logs "Failed to fetch show password setting, using value: true", so the last typed character is shown briefly (platform behaviour on this emulator). No content is logged. | Decide whether the join field should mask immediately; UX decision. |
| F6 | Gap | The recording-proxy egress test promised from M2 (`FoundationSmokeTest` KDoc) does not exist. This campaign checked egress manually instead (section 5.7). | Implement the automated egress test before M4. |
| F7 | Gap | **Coverage and mutation testing are not measured.** No JaCoCo or Kover is configured, and adding it needs a new pinned and allow-listed dependency. TESTING_STRATEGY section 6 targets 85 % for core and 70 % for features. | Add coverage with verified checksums (DECISIONS.md entry); run mutation tests before release. |
| F8 | **Medium** (release blocker before M4, security review M-1) | With INTERNET granted, the only control on destinations is EgressPolicy inside the MQTT transport. Any other library in the process could open sockets, and only the 5 s idle check would notice; that check is skipped on emulators without per-UID traffic accounting. | Make the recording-proxy egress test (F6) a release gate before M4. |
| F9 | Low (security review L-1, L-2) | java.util.logging is silenced only once the first MQTT transport is created, and it fails open if a library resets LogManager or a logger sets its own level. Netty leak detection still samples while its reports are silenced. | Call the silencing from `NookApplication.onCreate`; set `io.netty.leakDetection.level=disabled`; add a release-build logcat check after a connect. |

---

### Security review of the fixes

An independent security-reviewer agent reviewed D1–D3 by reading the code. **Verdict: PASS**, on two conditions:
- F8 stays a tracked release blocker before M4.
- The stale wording it flagged is corrected. That is done: `config/forbidden-apis.txt`, ADR-041's logging line in `docs/DECISIONS.md` and the idle-traffic messages in `FoundationSmokeTest`.

It found no Critical or High issues. It confirmed:
- the keep rules add no entry point and leave TLS unchanged (platform SSLEngine, system CAs only);
- cleartext and backups stay off.

Its remaining Lows are F4 (audio capture, M4) and F9, plus two test-design notes:
- `HiveMqRuntimeTest` changes the root logger for the whole shared test JVM;
- the permission test hard-codes the expected set, which is acceptable because ManifestHardeningTask checks the release manifest against the allowlist.

---

## 5. Detailed results

### 5.1 Static analysis and build (`./gradlew clean verify --rerun-tasks`)

- Clean build from scratch: **BUILD SUCCESSFUL in 2 m 57 s**, 2,760 tasks; debug and release APKs assembled.
- **Policy checks passed:**
  - `checkModuleBoundaries` and `checkHardcodedEndpoints`;
  - `checkForbiddenApis` and `verifyAssetLicenses`;
  - `checkDebugManifestHardening`, `checkReleaseManifestHardening` and `checkForbiddenDependencies`.
- **Lint (9.5.3):** 0 issues in 33 modules. **detekt:** 0 findings.
- **Dependency verification** (Gradle verification metadata) passed during resolution.
- **Manifest merger warnings (2, harmless):** `tools:node="remove"` for the EmojiCompat initializer and ProfileInstallReceiver, which this dependency set does not merge in. They are kept on purpose as guards.
- **After the fixes**, `./gradlew verify` passed again: BUILD SUCCESSFUL, 214 unit tests, 0 failures.

**APK inspection after the fixes**

| | Debug | Release |
|---|---|---|
| Package | `app.nook.together.debug` | `app.nook.together` |
| Permissions | INTERNET, USE_BIOMETRIC, USE_FINGERPRINT, `<pkg>`.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION | same |
| Exported | launcher only | launcher only |
| Size | 30.5 MB | 10.7 MB (R8) |
| targetSdk / compileSdk | 36 / 37 | 36 / 37 |

### 5.2 JVM unit, property, known-answer and integration tests

| Module | Classes | Tests | Passed | Failed | Skipped | Time |
|---|---|---|---|---|---|---|
| core/common | 4 | 27 | 27 | 0 | 0 | 1.9 s |
| core/crypto | 3 | 29 | 29 | 0 | 0 | 4.7 s |
| core/designsystem | 1 | 6 | 6 | 0 | 0 | 0.2 s |
| core/protocol | 4 | 26 | 26 | 0 | 0 | 22.2 s |
| core/signaling | 11 | 66 | 65 | 0 | 1 (live, opt-in) | 30.7 s |
| core/storage | 1 | 13 | 13 | 0 | 0 | 0.7 s |
| feature/lock | 1 | 10 | 10 | 0 | 0 | 1.3 s |
| feature/pairing | 3 | 37 | 36 | 0 | 1 (live, opt-in) | 3.4 s |
| **Total** | **28** | **214** | **212** | **0** | **2** | |

What these suites include, in strategy terms:

- **Property tests:** codec round trips, collections and LRU invariants, crypto properties.
- **Known-answer tests:** primitives, derivations and the pairing transcript, abort-proof and SAS vectors.
- **Golden corpus:** compatibility of recorded frames.
- **Integration:** two- and three-phone pairing through the in-memory hub, covering:
  - mismatch, cancel and linger rollback;
  - lock and resume;
  - a third phone holding the invitation;
  - forged counters, a flooded replay guard and the poison threshold;
  - a real Poly1305 same-tag forgery.

### 5.3 Fuzzing (`-Pnook.fuzzSeconds=60`)

| Target | Executions | Seed | Result |
|---|---|---|---|
| invitation bytes | 148,078,208 | 45376565438100 | no crash, typed errors only |
| invitation text | 84,396,225 | 45376565438100 | no crash |
| unpadding | 117,052,064 | 45496624840800 | no crash |
| signaling body plaintexts | 87,284,021 | 45556633236900 | no crash |
| pairing envelope | 184,335,473 | 45616722200100 | no crash |
| pairing bodies | 147,262,975 | 45616722200100 | no crash |
| signaling envelope | 64,727,788 | 45736735362400 | no crash |
| signaling opener (mutated, re-signed, validly sealed corrupt frames) | 287,292 (15,157 accepted, 143,617 post-signature failures, 57,182 replays) | 45395414064200 | no crash |

The seeds are printed so any run can be reproduced.

### 5.4 Live public brokers (JVM, `-Pnook.liveBrokers=true`)

| Test | Result |
|---|---|
| `LivePairingTest` — two phones pair over the real brokers | **PASS** (4.5 s) |
| `LiveBrokerTest` — each broker carries a frame | broker-1 (HiveMQ) **ok**, broker-2 (EMQX) **ok**, broker-3 (`test.mosquitto.org:8886`) **NETWORK_TIMEOUT** (failed twice) |

Diagnosis of broker 3: Python's own TLS client took 10.8 s for one handshake and then timed out at 30 s, so the service was degraded at the time of the test. The transport's 10 s connect timeout reported it correctly, and multi-broker fan-out tolerates one broker down (ADR-039), as the passing pairing tests show. This is an external failure, not a Nook defect.

### 5.5 Instrumented tests (both emulators)

| Module | emulator-5554 | emulator-5556 |
|---|---|---|
| app (`FoundationSmokeTest`: launch, FLAG_SECURE, no traffic at idle, **new** permission test) | 4/4 | 4/4 |
| core:crypto (Keystore wrapping, etc.) | 6/6 | 6/6 |
| core:storage (SQLCipher, vault, migration 1→2, etc.) | 17/17 (+1 benchmark skipped) | 17/17 (+1 skipped) |

The "no network traffic at startup and idle" test now runs with INTERNET granted, so it has teeth for the first time.

### 5.6 Two-emulator end-to-end tests over the real public brokers

How each run moves the invitation: phone A shows the QR, a host-side capture of A's display (the "camera pointed at the screen" case) is decoded with zxing-cpp, and the text is typed into phone B's join field. Safety words are compared in memory and never logged.

| Run | Build | Network | Steps | Result |
|---|---|---|---|---|
| R1 | debug, without INTERNET (as built at `e09f895`) | normal | onboard both, invite, join | **FAIL**: phones never meet (D1) |
| R2 | debug + D1 fix | normal | fresh install, onboarding, invite, QR decode, join, compare, match on both, room, settings | **12/12 PASS**. Comparison reached in 7.0 s (B) and 10.0 s (A); "You are paired" 4.1 s after both confirmed |
| R3 | debug | normal | reused invitation, truncated invitation, non-invitation text, own invitation, mismatch | **9/9 PASS** |
| R4 | debug | normal | egress, lock mid-pairing and resume, re-pair after remove, remove and block, blocked partner refused | **10/10 PASS** (one test-script false negative corrected, see note) |
| R5 | debug | **EDGE**: 80–400 ms latency, 473.6 kbps | fresh install and full pairing | **12/12 PASS**. Comparison in 22.1 s and 25.1 s |
| R6 | debug | **20 s outage** on B (`svc wifi/data disable`) right after joining | wait, recover, compare, pair | **6/6 PASS**. Joiner waited without a false failure; comparison 29.4 s and 32.4 s after recovery |
| R7 | **release** (R8), without the D2 fix | normal | fresh install and pairing | **FAIL**: process died at "Invite my partner" (D2) |
| R8 | release + D2 fix | normal | fresh install and full pairing | **12/12 PASS** (7.0 s and 10.0 s to comparison) |
| R9 | release + D2 and D3 fixes | normal | fresh install, full pairing, accessibility check on 10 screens | **10/10 PASS**; 0 library log lines |

Scenario detail and messages checked:

| Scenario | Expected (spec) | Observed |
|---|---|---|
| Safety words | Identical four words on both phones | identical, 4 words, in every run (R2, R4, R5, R6, R8, R9) |
| Reused invitation | "already used on this phone" | shown |
| Truncated `NOOK1:ABCDEFGH` | "does not look like a whole invitation" | shown |
| Plain text "hello partner" | same | shown |
| Own invitation | "This is your own invitation" | shown |
| "It does not match" on B | A: "Your partner said the words did not match…"; B: "You said the words did not match…"; nothing saved | both shown; both phones back on pairing home |
| Inviter leaves the app (Nook locks) | listener stops; continues after unlock | 0 app sockets while locked; pairing continued after unlock |
| Remove, then pair again | allowed | paired again |
| Remove **and block** on B, then A's new invitation | "You blocked this phone earlier" | shown |
| Room and settings after pairing | Verified, no Unverified banner | "Paired and verified with your safety words." on both phones |

**Note on R4.** One check reported FAIL because of a bug in the test script: `bool()` of an XML element is False for a leaf node. That `wait()` raises if the text never appears, and the next step requires "Our room" on both phones and passed, so the pairing succeeded. The script was corrected.

### 5.7 Security checks on device

| Check | Method | Result |
|---|---|---|
| FLAG_SECURE on the invitation screen | `adb exec-out screencap` | **PASS**: app area entirely black; only system bars visible |
| Recents thumbnail | screencap of the recents view | **PASS**: Nook's card is black |
| Host-side display capture | emulator console screenshot | **Visible**, as expected: the documented "camera at the screen" limit (onboarding tells the user) |
| Clipboard | "Copy" on A | The code did not reach the host clipboard (headless emulator or sensitive clip); the in-app "cleared after a minute" message shown |
| Logs (debug and release, both phones, all runs) | scan for every invitation code used, code fragments, `NOOK1:` and IPv4 addresses in the app's log lines | **PASS**: 0 hits. The only app E-line is a framework deprecation notice |
| Release logs | tags from the app process | **PASS** after D3: platform and framework lines only |
| Encrypted database at rest | `run-as` pull of `nook.db`, WAL, SHM and key files | **PASS**: DB and WAL have 8.00 bits/byte entropy, no `SQLite format 3` magic; key files are 61-byte wrapped blobs; no invitation material in any file |
| Backups | `dumpsys package` flags | **PASS**: no `ALLOW_BACKUP` |
| Egress while inviting | `/proc/net/tcp{,6}` for the app UID, endpoints matched to DNS of the allowlist | **PASS**: only `broker.hivemq.com:8883`, `broker.emqx.io:8883`, `test.mosquitto.org:8886`; 0 unknown endpoints |
| Egress while locked | same | **PASS**: 0 app sockets |
| Autofill | system log | **Open (F1)**: fill sessions created for the invitation field; no save prompt observed |
| Release signing | `apksigner verify` | Unsigned by design (release keys are out of scope); test-signed with the debug key for installation |

### 5.8 Monkey stress test (release build, both phones)

`monkey -p app.nook.together -s 4242 --throttle 60 --pct-syskeys 0 --pct-appswitch 0 -v 5000`

| Phone | Events | Crashes | ANRs | Process deaths |
|---|---|---|---|---|
| emulator-5554 (started on the lock screen) | 5,000 | 0 | 0 | 0 |
| emulator-5556 (started on Room) | 5,000 | 0 | 0 | 0 |

The monkey reached Settings, Remove, the invitation screens, the share sheet and the photo picker (launches into other packages were blocked by monkey). It also left system UI state behind (quick settings open, Do Not Disturb on), which was reset before R9.

### 5.9 Performance (emulator only)

`VaultBenchmark.streamingThroughput`, 256 MiB, three runs on emulator-5554:

| Run | Vault write | Vault read | Seek per random read | Baseline write / read (unencrypted) |
|---|---|---|---|---|
| 1 | 255.2 MiB/s | 301.3 MiB/s | 1.37 ms | 553.2 / 600.0 MiB/s |
| 2 | 286.7 MiB/s | 276.3 MiB/s | 1.17 ms | 540.0 / 2195.8 MiB/s |
| 3 | 28.1 MiB/s | 274.3 MiB/s | 1.08 ms | 33.9 / 2239.1 MiB/s |

In run 3 the unencrypted baseline write collapsed too (33.9 MiB/s), so the dip is host disk contention, not the vault. These numbers say nothing about real phones; save phone results under `docs/perf` with the device model.

### 5.10 Accessibility spot check (release, R9)

On each screen, every clickable node was checked for a label (its own text or content description, or its children's) and for a size of at least 48 dp (126 px at 420 dpi).

| Screen | Clickables | Unlabeled | Under 48 dp |
|---|---|---|---|
| Pairing home | 2 | 0 | 0 |
| Invite | 3 | 0 | 0 |
| Join | 4 | 0 | 0 |
| Compare (inviter / invitee) | 2 / 2 | 0 | 0 |
| Compare after "It matches" | 1 | 0 | 0 |
| Verified | 1 | 0 | 0 |
| Room | 1 | 0 | 0 |
| Settings | 2 | 0 | 0 |
| Remove dialog | 3 | 0 | 0 |

The safety words expose one spoken description ("Safety words: …"), as specified. This is a spot check, not a full WCAG audit; TalkBack, font scaling and contrast on device were not tested (contrast is covered by `ContrastTest` on the JVM).

### 5.11 Copy check (CLAUDE.md rule 20)

No string or doc claims "unhackable", "more secure than", "military-grade" or similar. **PASS.**

---

## 6. Not tested, and why

| Item | Reason |
|---|---|
| Two **physical** phones; real NAT, carrier networks, Wi-Fi to mobile handover | No device available. Release Test Plan (TESTING_STRATEGY §7) still to do |
| Live camera QR scanning | Not implemented (ADR-046); image import exists but the photo picker was not driven in E2E |
| Calls, chat, transfer, vault UI, watch together, stickers, couple features, location, history and restore, ratchets, games, Intimacy Mode | Not built yet (M4 onward). Their TESTING_STRATEGY suites do not apply |
| Chaos matrix rows for TURN, symmetric NAT, ICE restart, bitrate caps | Need the M4 peer session |
| Mutation testing | Not run (F7); coverage is now measured |
| Paste-only text menu of the secret field | The Autofill menu item could not be made to appear on the emulator (F1) |
| Accessibility-service exposure of secret fields | Open (F10) |
| Hash-pinned Python dependencies for `tools/e2e` | Versions are pinned in `requirements.txt`, hashes are not. The harness is test tooling and never ships |
| Soak, battery and macrobenchmarks (cold start, 500,000-message fixture) | Need later milestones and physical devices |
| Release signing with real keys | Keys are out of scope; release runs are test-signed with the local debug key |

---

## 7. Changes made during this campaign

| File | Change |
|---|---|
| `app/src/main/AndroidManifest.xml` | INTERNET permission, with a security comment (D1) |
| `config/manifest/permission-allowlist.txt` | INTERNET with its reason (D1) |
| `app/src/androidTest/kotlin/nook/app/FoundationSmokeTest.kt` | Exact permission-set test; egress KDoc corrected (D1) |
| `core/signaling/consumer-rules.pro` | Netty and JCTools keep rules (D2) |
| `core/signaling/src/main/kotlin/nook/core/signaling/mqtt/HiveMqRuntime.kt` | Root java.util.logging logger off (D3) |
| `core/signaling/src/test/kotlin/nook/core/signaling/mqtt/HiveMqRuntimeTest.kt` | New regression test (D3) |
| `docs/DECISIONS.md` | ADR-048 (INTERNET) and ADR-049 (R8 keep rules) |
| `CHANGELOG.md` | M3 "Fixed by the end-to-end test campaign" |

Test-only setup outside the repo: the AVD `Nook_Phone_B` (`%USERPROFILE%\.android\avd\Nook_Phone_B.avd`) and the Python virtual environment. The E2E driver is now in the repository (`tools/e2e`).

The hardening round's changes are listed in CHANGELOG.md (M3, "Hardening after the test campaign") and ADR-050 to ADR-055.

---

## 8. How to reproduce

```text
# Static, unit, property, known-answer, integration
./gradlew clean verify --rerun-tasks --continue

# Extended fuzzing and live brokers (needs internet)
./gradlew :core:protocol:test --tests "*Fuzz*" :core:signaling:testDebugUnitTest --tests "*Fuzz*" \
  --tests "*LiveBroker*" :feature:pairing:testDebugUnitTest --tests "*LivePairing*" \
  -Pnook.fuzzSeconds=60 -Pnook.liveBrokers=true

# Instrumented, on every connected emulator
./gradlew :core:storage:connectedDebugAndroidTest :core:crypto:connectedDebugAndroidTest :app:connectedDebugAndroidTest

# Vault benchmark
adb shell am instrument -w -r -e nook.benchmark true -e class nook.core.storage.VaultBenchmark \
  nook.core.storage.test/androidx.test.runner.AndroidJUnitRunner

# Network profiles (emulator console)
adb -s <serial> emu network delay edge ; adb -s <serial> emu network speed edge
```

```text
# Coverage (JaCoCo, opt-in)
./gradlew coverageReport -Pnook.coverage          # writes build/reports/nook/coverage.md

# Two-emulator end-to-end run with the egress gate (see tools/e2e/README.md)
NOOK_E2E_PIN=<pin> python tools/e2e/run.py --build debug
NOOK_E2E_PIN=<pin> NOOK_TEST_KS_PASS=<debug keystore password> python tools/e2e/run.py --build release
```

The instrumented command above also needs `:core:designsystem:connectedDebugAndroidTest` (SecretTextFieldTest).
