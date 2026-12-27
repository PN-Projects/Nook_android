# Release report: Nook v<version> (template)

Copy this file to `docs/release-reports/v<version>.md` for each release candidate and fill it in (ROADMAP M11,
PRD section 13, ADR-112). A release is accepted only when every row in sections 2 and 3 says **Pass** with
evidence from **two physical phones**. Emulator and JVM results are listed in the "Already covered" column so the
real-phone run can focus on what they cannot show; they never replace a real-phone result.

Result values: **Pass**, **Fail**, **Not run**. Evidence: a file under `docs/release-reports/evidence/v<version>/`
(screen recording, log excerpt with addresses redacted, measurement CSV) or a commit, CI run or test name. Never
attach anything that shows message content, safety words, invitations, keys or network addresses.

## 1. Run details

| | |
|---|---|
| Release candidate | v<version>, commit `<sha>`, CI run `<link>` |
| APKs | `Nook-<version>-<abi>.apk` used on each phone, and their SHA-256 from `SHA256SUMS.txt` |
| Signer | `apksigner verify --print-certs` on each APK shows `c5616f5d3a5c439e240c8272617f5f591fe64e010c58cc18db4127e074d8313d` (Pass / Fail) |
| SBOM | `Nook-<version>-sbom.cdx.json` attached and checked by `tools/release/sbom_check.py` in the release run (Pass / Fail) |
| Phone A | model, Android version, network (Wi-Fi provider / carrier) |
| Phone B | model, Android version, network; **at least one phone on a mobile carrier network**, the two on different networks |
| Tester(s) and date | |
| TURN relay configured | yes / no |

## 2. PRD section 13: two-phone acceptance

| # | Criterion (PRD section 13) | Already covered (JVM / emulator) | Real phones: result | Evidence | Notes |
|---|---|---|---|---|---|
| A1 | Pair and verify remotely, on different networks (one mobile) | E2E `pair`, `negatives`, `offline`, `unreachable`, `block` on two emulators over the real public brokers (last recorded run: 118/118 checks); pairing KATs and property tests | Not run | | Needs two real phones on different networks |
| A2 | 30-minute video call that survives a Wi-Fi to mobile switch | E2E `call` (short call, post-quantum frame keys, hang-up both ways); ICE restart and session tests in JVM | Not run | | Needs two real phones; record call duration, the switch time and the recovery time |
| A3 | 100 mixed messages and 20 media items with correct states after one phone is killed and relaunched | E2E `chat`, `attach`, `sticker`, `restore`; outbox, ratchet and delivery-state tests in JVM | Not run | | Needs two real phones; kill with `adb shell am kill` or from recents, then compare states on both phones |
| A4 | 2-hour 1080p film in Stream mode with a forced 20-second drop and automatic recovery | Stream mode JVM tests over an in-memory pipe (exact bytes, seek storms, pacing, link loss, timeouts; ADR-076) | Not run | | Needs two real phones across two networks; also record memory over the two hours and call audio while streaming (ROADMAP M8) |
| A5 | The same film in Sync mode with p95 drift under 400 ms | Deterministic two-phone Sync simulation (skewed clocks, delays, drops, drifting player; ADR-075) | Not run | | Needs two real phones; attach the drift log and the computed median and p95 |
| A6 | Security checklist (section 3 below) passes, including the automated egress allowlist test | See section 3 | Not run | | |

## 3. Security checklist (SECURITY_AND_THREAT_MODEL.md sections 10 and 15)

| # | Item | Already covered (JVM / emulator / CI) | Real phones: result | Evidence | Notes |
|---|---|---|---|---|---|
| 1 | Manifest: no unexpected permission or exported component, backups and cleartext disabled | CI `verify`: `checkReleaseManifestHardening` (permission and exported allow-lists, backup rules, network security config, debuggable), release build-type check (R8, resource shrinking, not debuggable; ADR-112) | Not run | | Confirm on the installed APK with `aapt2 dump xmltree` or `apkanalyzer manifest print` |
| 2 | Egress allowlist test | Egress gate in every E2E run on two emulators (ADR-054) | Not run | | Run the gate against two real phones if possible, or record why not |
| 3 | Protocol codec fuzz run of at least one hour, no crash, no unbounded allocation | Fuzz suites in CI (short runs) | Not run | | One-hour run on a workstation; attach the summary |
| 4 | Crypto known-answer tests; nonce counters never repeat across reconnects | KAT and nonce tests in CI | n/a (JVM) | | Link the CI run |
| 5 | MITM test: a broker rewriting the SDP is detected and the session rejected | Signaling and session tests in JVM | Not run | | |
| 6 | Replay test: a replayed offer is rejected | Signaling tests in JVM | Not run | | |
| 7 | Secure flag on every protected screen, and on all screens with screenshots off | Instrumented and JVM tests of the secure-window rules (ADR-059, ADR-097) | Not run | | Try a screenshot on each protected screen on both phones |
| 8 | Database at rest on a rooted test device: no plaintext message or file-name fragments | Instrumented storage tests on emulators | Not run | | Needs a rooted test phone |
| 9 | Wipe leaves no database, attachment, key alias or preference residue | Instrumented storage tests on emulators | Not run | | |
| 10 | Dependency list matches the allow-list; no analytics or tracking library in the APK | CI `checkForbiddenDependencies`; release SBOM checked against the allow-list (ADR-112) | n/a (build) | | Link the SBOM and the CI run |
| 11 | INTIMATE_MEDIA_PROTECTION.md section 7 acceptance tests | JVM and emulator tests per item | Not run | | List each test and its result |
| 12 | Metadata stripping on sample images and videos with location and device tags | JVM tests on sample files | Not run | | Repeat with photos taken on each real phone |
| 13 | No decrypted media bytes in any cache, temporary, thumbnail or media-index location after a session | E2E `attach` and `sticker` scans on emulators | Not run | | |
| 14 | Crypto-shredding: after delete the per-file key is gone and the ciphertext cannot be decrypted | JVM and instrumented vault tests | Not run | | |
| 15 | Capture never invokes the system camera and never writes to shared storage | Code search (`checkForbiddenApis`), E2E `attach` media-index check | Not run | | |
| 16 | The vault refuses to open without a secure lock screen | Instrumented tests | Not run | | |
| 17 | Ratchet: no key reuse, forward secrecy and recovery after compromise | JVM ratchet tests | n/a (JVM) | | |
| 18 | Mailbox ratchet skip window and replay | JVM tests | n/a (JVM) | | |
| 19 | Intimacy key tier inaccessible when locked | Not built yet (M9G) | Not run | | Mark n/a with the reason if Intimacy Mode is not in this release |
| 20 | Partner-assisted restore threat tests (HISTORY_AND_RESTORE.md) | JVM tests; E2E `restore` on emulators | Not run | | |
| 21 | Location payloads never leak exact coordinates; broker data cleared at share end | JVM tests where the feature is in the release | Not run | | Mark n/a if live location is not in this release |
| 22 | Mandatory frame encryption verified on the real library | Instrumented `FrameEncryptionLoopbackTest`; E2E shows authenticated partner frames | Not run | | Still open: an RTP capture proving frame layout and IV uniqueness on the wire |

## 4. Release checks (ADR-112)

| Check | Result | Evidence |
|---|---|---|
| Universal and ABI split APKs present and each signed by the pinned certificate (release pipeline) | | CI run |
| Each APK holds only the shipped ABIs (arm64-v8a, armeabi-v7a, x86_64) | | CI run |
| `SHA256SUMS.txt` lists every APK, the SBOM and `nook-update.txt`, and each matches | | |
| `nook-update.txt` lists every APK; an installed copy updates to the APK for its ABI | | Phone A and B screenshots of Settings → App updates |
| Settings → About this copy shows the pinned fingerprint and "Signed with the official Nook release key." on both phones | | Screenshots |
| The plain app icon switch moves the launcher entry and back on both phones' launchers | | Launcher names and Android versions |

## 5. Verdict

- Accepted: yes / no
- Open items, each with an owner and a date:
- Known limits stated honestly (SECURITY_AND_THREAT_MODEL.md section 13; never "unhackable"):
