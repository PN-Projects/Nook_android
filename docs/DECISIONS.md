# DECISIONS — Architecture Decision Records

Format for new records: identifier, title, status (Proposed, Accepted, Superseded), context, decision, consequences. Claude Code must add a record before deviating from any document in /docs.

## ADR-001 — No owned backend; public rendezvous only
Status: Accepted. Context: the owner wants zero hosting and maximal privacy. Decision: peers connect directly using WebRTC; signaling uses public MQTT brokers over TLS, in parallel, behind an interface; all signaling is signed and sealed end to end. Consequences: brokers can deny service and see IPs and opaque topics, but never content; reliability depends on redundancy; offline delivery is limited to sender-side queues.

## ADR-002 — WebRTC as the transport
Status: Accepted. Context: need NAT traversal, encrypted real-time media, and reliable data channels without a server. Decision: use the native WebRTC library for call media and for all data channels. Consequences: large native dependency; excellent NAT traversal and echo cancellation; data channel throughput is bounded by SCTP behavior and must be flow-controlled.

## ADR-003 — Application-layer encryption on top of WebRTC
Status: Accepted. Context: relay and signaling operators are untrusted; DTLS alone depends on correct fingerprint verification. Decision: bind DTLS fingerprints to pinned identity keys via signed signaling and add a Noise-style session on the control channel that seals all application payloads. Consequences: slightly more code and CPU; strong guarantees and forward secrecy.

## ADR-004 — Remote pairing with Short Authentication String
Status: Accepted. Context: partners are physically apart, so in-person QR exchange is impossible. Decision: invitation travels through any outside channel; first connection is protected by a one-time secret; identities are confirmed by comparing a SAS aloud over a live channel; sensitive features stay locked until confirmed. Consequences: slight friction at setup; eliminates silent man-in-the-middle by the invitation channel.

## ADR-005 — Stream mode via byte ranges over the data channel (not RTP, not screen capture)
Status: Accepted. Context: arbitrary local files must play with original audio tracks, subtitles, and seek. Decision: the guest's ExoPlayer reads the host's file through a custom data source backed by range requests; no transcoding. Alternatives rejected: screen capture (poor quality, no track choice), real-time transcode to RTP (battery, heat, codec limits). Consequences: requires uplink above the file bitrate; Sync mode is the fallback; host phone's storage permissions are limited to the picker URI.

## ADR-006 — No real-time transcoding in v1
Status: Accepted. Context: hardware transcoding in real time on mid-range phones is unreliable and power hungry. Decision: defer; offer clear "too heavy" guidance and Sync mode. Revisit in a later release with an optional lower-bitrate remux or hardware transcode path.

## ADR-007 — Optional user-configured TURN
Status: Accepted. Context: carrier NAT makes direct paths fail for a meaningful share of connections. Decision: ship with a Settings screen for a TURN server and a relay-only mode; document provider options and verify current terms at configuration time; never hard-code credentials in the APK. Consequences: reliability improves with a small setup step; relayed movie streaming may consume provider quotas, so Sync mode is recommended in that case.

## ADR-008 — Encrypted database and per-file encryption
Status: Accepted. Decision: SQLCipher-backed Room with a Keystore-wrapped key; per-file streaming AEAD for attachments with keys in the database. Consequences: small performance cost; protects at rest even if the file system is copied.

## ADR-009 — No Google Play Services and no push through third-party clouds
Status: Accepted. Context: minimize third-party exposure and work on any Android. Decision: QR scanning via ZXing, no Firebase; optional UnifiedPush-compatible wake-up in v1.1 carrying no content. Consequences: no instant background ringing in v1; users keep the app available or agree on times.

## ADR-010 — Kotlin, Compose, Hilt, Gradle multi-module
Status: Accepted. Decision as in ARCHITECTURE.md. Consequences: strict boundaries and fast incremental builds.

## ADR-011 — Library versions
Status: Accepted (M0, 2026-12-21). Context: every dependency must be maintained, compatibly licensed, pinned and checksum-verified. Decision: versions are pinned in gradle/libs.versions.toml and every resolved artifact is pinned by SHA-256 in gradle/verification-metadata.xml (Gradle dependency verification, regenerated only deliberately with `--write-verification-metadata sha256`). Toolchain: Gradle 9.9.4 (wrapper distribution checksum pinned), Android Gradle Plugin 9.5.3 with built-in Kotlin, Kotlin 2.4.21, KSP 2.3.16, Detekt 1.23.8. Kotlin stays on 2.4.x because Hilt 2.61 cannot read Kotlin 2.5 metadata; revisit when Hilt supports it. Libraries: coroutines 1.11.0, Compose BOM 2026.12.00, activity 1.13.1, lifecycle 2.11.1, navigation 2.10.2, core-ktx 1.20.0, Hilt 2.61 with androidx.hilt 1.4.0, Room 2.8.5 with androidx.sqlite 2.7.1, SQLCipher for Android 4.22.0, Tink 1.24.0, BouncyCastle bcprov-jdk18on 1.87 (Argon2id only, see ADR-029), biometric 1.4.0 with fragment 1.9.2 (pinned above biometric's transitive 1.5.4), Media3 1.11.1, HiveMQ MQTT client 1.4.2, Stream WebRTC Android 1.3.10, ZXing core 3.6.0, CameraX 1.7.0, Coil 3.7.0. Test: JUnit 4.13.2, Kotest property 6.3.0, Turbine 1.2.1, Robolectric 4.18.1, AndroidX test runner 1.7.0 and ext-junit 1.3.0. Licenses as understood at selection time (Apache-2.0 for the AndroidX, Google, HiveMQ, Stream WebRTC, ZXing and Coil artifacts; MIT-style Bouncy Castle licence; BSD-style SQLCipher community edition) must be re-confirmed by a human against each artifact's published licence before release. The libsodium binding is not used (ADR-029). Consequences: a dependency change fails the build until verification metadata is regenerated and reviewed; checkForbiddenDependencies rejects tracking, Play Services and crash-reporting groups.

## ADR-012 — Default public endpoints
Status: Accepted (M0, 2026-12-21). Context: STUN servers and MQTT brokers are untrusted helpers that only see encrypted bytes and addresses. Decision: default STUN servers stun.cloudflare.com:3478, stun.l.google.com:19302 and stun.nextcloud.com:443; default MQTT brokers over TLS with system CAs only: broker.hivemq.com:8883, broker.emqx.io:8883 and test.mosquitto.org:8886 (port 8886 presents a publicly trusted certificate; its 8883 port uses a private CA and is rejected). All three brokers verified to complete a TLS handshake against public CAs on 2026-12-20. These are public test brokers with no availability promise and terms that discourage production use; this is acceptable only because every message is signed, sealed, replay-protected and multi-published, and it is listed in RISKS_AND_LIMITATIONS.md. Hosts live in config/egress/allowlist.txt; checkHardcodedEndpoints fails the build for any host literal not on it, and EgressPolicy rejects unlisted hosts at runtime. Settings offers an override (M2). Consequences: an outage of any one broker is tolerated; the owner may substitute self-chosen brokers through Settings.

## ADR-013 — Consider raising minimum API to 28
Status: Proposed (owner decision pending). Context: native animated WebP and GIF decoding, StrongBox support and simpler foreground service behavior start at or near API 28; Android 8 usage is negligible. M0 ships with minimum API 26 so nothing is excluded before the owner confirms both phones run Android 9 or newer. Decision if accepted: minimum API 28 (a one-line change in build-logic NookSdk.MIN). Otherwise ship a software decoder for older devices in M6A.

## ADR-014 — Animated sticker encoder
Status: Pending (resolve in M0 or M6A). Task: evaluate a maintained animated WebP encoder (a small native build of the reference library wrapped in core:stickers, or a vetted library) for correctness, size, speed and license; fall back to optimized GIF output if none is acceptable. Record benchmarks on the target phones.

## ADR-015 — Shared collections use a small operation-based replication design
Status: Accepted. Context: two participants, offline-first, no server. Decision: operation logs with Lamport clocks, registers, add-wins sets and fractional-ordered lists as in PROTOCOL.md section 12; no general-purpose CRDT library dependency. Consequences: small, auditable code; exact bounded sync cost.

## ADR-016 — On-device background removal only
Status: Proposed. Decision: if included, bundle a small segmentation model run locally through a standalone inference runtime that does not use Play Services and does not contact any host; verify license and size; manual cut-out tools remain complete without it.

## ADR-017 — No third-party GIF, sticker, weather, map or music services
Status: Accepted. Amendment: maps are allowed only as bundled and user-imported offline data (ADR-022); online services remain forbidden. Context: every such service leaks what the couple searches for and breaks the egress allowlist. Decision: all content is imported from local files or bundled with the app.

## ADR-018 — No call recording
Status: Accepted. Decision: the app never records calls; only consented snapshots outside Private call mode. Rationale: consent and the leak surface of private calls.

## ADR-019 — Sealed deliveries are tamper-evident, not tamper-proof
Status: Accepted. Decision: items are delivered early and sealed by app logic with clock-consistency checks; documented as a playful lock.

## ADR-020 — Chat encryption uses a Double Ratchet
Status: Proposed (owner decision needed). Context: chat messages are produced offline and delivered later; the owner wants stronger than mainstream. Decision: use the audited Signal protocol library for the ratchet. Its license is strong copyleft; distributing the APK to the partner obliges offering the source to the partner (and publishing it if distributed more widely). If the owner rejects that, implement a double ratchet over the chosen crypto primitives and commission an external review before release. Consequences: forward secrecy and post-compromise recovery for async messages.

## ADR-021 — Mailbox symmetric ratchet
Status: Accepted. Decision as in SECURITY_AND_THREAT_MODEL.md section 12.

## ADR-022 — Offline maps
Status: Proposed. Decision: bundle a coarse world map and use a maintained open-source map renderer that works with local files; allow user-imported detailed regions; optional user-initiated region download is the single documented egress exception. Verify the renderer and data licenses and sizes in M0 or M9E.

## ADR-023 — Companion Link
Status: Accepted. Decision: an optional, recommended foreground service keeping low-power mailbox subscriptions to enable ringing and safety alerts without any push provider. Consequences: battery cost, vendor kill risk, documented.

## ADR-024 — Partner-assisted restore semantics
Status: Accepted. Decision: both phones mirror full history; restore is initiated from the source phone with biometric gating and mandatory verification; the requester's old identity is revoked; view-once, expired disappearing and deleted-for-both items are excluded; phone-only data requires buddy backup or export.

## ADR-025 — Intimacy Mode separation and content policy
Status: Accepted. Decision: separate navigation, separate key tier and store, mutual enablement, consent tooling; built-in content stays non-graphic; couples author their own; third-party device control is P2 and gated by safety requirements.

## ADR-026 — Platform location APIs without Play Services
Status: Accepted. Decision: use the platform location manager and system providers directly; adaptive sampling; foreground service type location.

## ADR-027 — Optional media frame encryption and hybrid post-quantum agreement
Status: Proposed. Decision: implement frame encryption as an optional P1 layer if CPU cost is acceptable on the device matrix; adopt a hybrid post-quantum key agreement (P2) when a vetted library is available for the target platform.

## ADR-028 — Codec and audio device policy
Status: Accepted. Decision: choose codecs by runtime capability and hardware acceleration as in CALL_QUALITY.md; prefer library software audio processing with a lab-proven allow-list for hardware processing.

## ADR-029 — Tink and BouncyCastle instead of a libsodium binding
Status: Accepted (M0, 2026-12-21). Context: ARCHITECTURE.md named libsodium bindings for Ed25519, X25519, HKDF and XChaCha20-Poly1305. The Android libsodium bindings depend on JNA or bundled native libraries, are fragile under R8, cannot run in plain JVM unit tests without per-host natives, and add native attack surface. Decision: use Google Tink (pure Java, maintained, Apache-2.0) for Ed25519 signatures, X25519 agreement, HKDF-SHA256, XChaCha20-Poly1305 AEAD, streaming AEAD for attachments and Android Keystore-wrapped keysets; use BouncyCastle only for Argon2id passphrase derivation; use the JDK for SHA-256 and HMAC-SHA256. All crypto stays behind core:crypto interfaces so the provider can be replaced. Consequences: crypto code is JVM-testable with known-answer vectors (RFC 8032 Ed25519, RFC 7748 X25519, RFC 5869 HKDF, draft-irtf-cfrg-xchacha XChaCha20-Poly1305, RFC 9106 Argon2id); no native crypto libraries ship. ARCHITECTURE.md updated in the same change.

## ADR-030 — Target SDK 36, compile SDK 37.1
Status: Accepted (M0, 2026-12-21). Context: current AndroidX artifacts require compileSdk 37 minor 1; raising targetSdk opts into new platform behaviors (foreground service, background start, media and location permission changes) that must be verified on a device first. Decision: compileSdk 37 (minor 1), targetSdk 36 until the app is verified on an API 37 device, then raise in its own change with a behavior-change review. Consequences: lint's OldTargetApi check is suppressed in config/lint/lint.xml with this ADR as the reason.

## ADR-031 — JVM modules for pure logic
Status: Accepted (M0, 2026-12-21). Context: ARCHITECTURE.md lists every core module without saying which need Android. Decision: core:common and core:protocol are plain Kotlin JVM modules (no Android dependency, fastest tests, fuzzable on the JVM); every other core and feature module is an Android library. A pure-logic module may later be converted to JVM if it has no Android dependency. Consequences: protocol parsers and shared utilities cannot accidentally use Android APIs; checkModuleBoundaries still enforces the layering.

## ADR-032 — Dependency signature verification deferred to the release milestone
Status: Accepted with a deadline (M0 security review, 2026-12-21). Context: gradle/verification-metadata.xml pins a SHA-256 for every artifact, but the checksums were recorded from the first download ("trust on first use") and PGP signatures are not verified (verify-signatures false). Many Google Maven artifacts are not PGP-signed, so turning signatures on globally would fail. This is a weaker supply-chain control than the threat model's checklist item 10 intends. Decision: keep checksum verification now; before the first APK is shared (M11 release plan), enable signature verification for groups that publish signatures (Kotlin, Kotlin coroutines, BouncyCastle, Tink, JUnit and the other Maven Central artifacts) with a reviewed trusted-key list, cross-check the Google Maven checksums against a second download path, and generate an SBOM. Consequences: until then a compromised artifact present at first download would be pinned; the dependency allowlist (config/dependencies/allowlist.txt) limits which modules can appear at all.

## ADR-033 — Build-time security gates beyond Detekt
Status: Accepted (M0 security review, 2026-12-21). Context: Detekt 1.23.8 cannot type-resolve Kotlin 2.4 code, so type-resolution rules (ForbiddenMethodCall) are silently inactive; the first endpoint scan missed common forms; the manifest gate checked references but not the security XML they point to. Decision: (1) root checkForbiddenApis scans shipped Kotlin and Java with comments and strings blanked, using reviewed rules in config/forbidden-apis.txt (logging, blocking, printStackTrace, HTTP clients, WebView, raw sockets outside core:signaling and core:rtc, clipboard); (2) checkHardcodedEndpoints matches any dotted name whose last label is in the IANA root zone list (config/egress/iana-tlds.txt, refreshed deliberately) plus IP literals, in all shipped source sets, Gradle files and text resources, with identifiers listed in config/egress/non-host-literals.txt; (3) the manifest gate parses the network security config, data extraction rules and full backup content, rejects non-literal exported values, URI grants, task affinities, non-signature permissions and network-capable library initializers, and runs on every assemble and bundle; (4) the release dependency set is an allowlist. Each gate was mutation-tested. Residual risks: hosts or calls assembled at runtime from non-literal parts are not visible statically (covered at runtime by EgressPolicy, and by the instrumented zero-egress test in app/src/androidTest, which today only observes start-up and idle; the recording-proxy run in section 7 replaces it when networking lands in M2); unbracketed IPv6, integer IPs, concatenated literals and unicode escapes are not detected; the identifier list matches exact literals only; Detekt type-resolution rules return when Detekt supports Kotlin 2.4.

## ADR-034 — Residual crash logging in release builds
Status: Accepted (M0 security re-review, 2026-12-21). Context: release builds must not log content (CLAUDE.md rule 2). Since Android 8.0 the runtime's own pre-handler logs "FATAL EXCEPTION" with the exception class and message to logcat before any application handler runs; no public API disables it. This weakens the "release logs nothing" control for crashes. Decision: (1) the release uncaught-exception handler ends the process without delegating, so no crash dialog or DropBox report is produced; (2) exception messages never contain content, keys, file names or addresses (review checklist item; NookError keeps context in typed SafeContext, not in messages); (3) failures are converted to typed NookErrors at coroutine scope and component boundaries so they rarely reach the thread; (4) a redacted local CrashRecord (error family and stack signature) replaces any need for logcat. Consequences: logcat on the device may still show the class and message of an unexpected crash, readable only with adb or by apps holding READ_LOGS (system or rooted); this is listed for the external review.


## ADR-035 — Ordinary indexes where DATA_MODEL.md named partial indexes
Status: Accepted (M1, 2026-12-21).

Context: DATA_MODEL.md section 2 asks for partial indexes on the message state (outbox scan) and the disappear deadline (expiry sweep). Room's `@Index` cannot declare a `WHERE` clause. A partial index created by hand in a callback or migration also breaks Room's schema validation, which compares the indexes it finds against the declared ones.

Decision: use ordinary B-tree indexes on `state` and on `disappear_deadline`.

- The outbox query `state IN ('Queued','Sending')` and the expiry query `disappear_deadline <= now` are index range scans, O(log n + k), where k is the queue length or the number of expired items.
- That meets the complexity targets in DATA_MODEL.md section 6.
- The cost is index size: O(n) entries instead of O(k). That is a few bytes per message, inside the encrypted database.

Consequences:
- DATA_MODEL.md now says "index" instead of "partial index", with a reference to this ADR.
- Later tables listed with partial indexes (for example active location shares) follow the same rule.
- If a profile of the 500,000-message fixture (M5) shows the index size matters, revisit with a Room-compatible approach, such as a separate outbox table.

## ADR-036 — Keystore wrapping-key policy
Status: Accepted (M1 crypto security review, 2026-12-21).

Context: the M1 review found four problems in key wrapping:
- A wrapping key created under one policy was silently reused when a stricter policy was later requested.
- The hardware security level was not visible.
- Two instances could race to create the same key.
- An authentication-bound key with a 0-second validity window could never be used, because it would need a CryptoObject per use.

Decision:

1. **The policy is part of the Keystore alias**: `nook.<purpose>.v1.<auth<seconds>|noauth>[.unlocked]`, for example `nook.vault.v1.noauth.unlocked`.
   - Changing a policy always creates a new key.
   - Moving existing data to it is an explicit re-wrap: unwrap with the old wrapper, wrap with the new one, then destroy the old.
   - A key can never keep a weaker policy than the caller asked for.
2. **The blob version byte is bound into the AES-GCM associated data**, so a blob cannot be reinterpreted under a future format.
3. **Key creation is serialized per alias** across all instances in the process.
4. **Authentication-bound keys need a validity window of at least 1 second.**
   - On API 30 and later they accept a strong biometric or the device credential.
   - A new biometric enrollment invalidates them.
5. **`unlockedDeviceRequired` (API 28 and later) is a policy flag.**
   - The vault key uses it.
   - The database key does not, so the M5B Companion Link can persist incoming items while the phone is locked.
   - The app lock (FR-SEC-1) still closes the database and zeroes both keys in memory.
6. **StrongBox is tried first, then the TEE.** `securityLevel()` reports StrongBox, TrustedEnvironment or Software, so that FR-MEDIA-13 (environment integrity warnings, M10) can tell the user when keys are not in hardware. On API 26 to 30, "in secure hardware" is reported as TrustedEnvironment.

Consequences:
- The optional "require biometrics to unwrap keys" setting (SECURITY_AND_THREAT_MODEL.md section 4.5) is a re-wrap to an auth-bound alias. It is built with the settings screen.
- Wrapping-key rotation after 30 days (section 6) is a re-wrap to a new alias generation. It lands with the settings work in M10 and is tracked in CHANGELOG open items.
- Residual risk: on devices without StrongBox or a TEE, Keystore keys are software-backed, and someone with root can extract them. The environment warning is the mitigation; there is no technical fix on such devices.
- **Weaker on API 26 and 27:** `unlockedDeviceRequired` does not exist there, so the vault key is usable while the phone is locked. The alias keeps the requested `.unlocked` tag on purpose: an alias that changed after an OS upgrade would orphan the key and the vault. A key created on API 26 or 27 keeps the weaker policy after an upgrade, until the 30-day wrapping-key rotation re-wraps it under a fresh alias created on the newer version.
- **Residual in-memory copies:** Tink copies each per-file key into its cipher object, and that copy cannot be zeroed from outside. Lock revokes every open vault stream and channel and drops the reference, so the copy becomes unreachable, but it is not overwritten until garbage collection reuses the memory (M1 security re-review, M-2).
- **Database-only unlock (M5B):** today unlock opens the database and the vault together, so the database cannot open while the phone is locked. The Companion Link must add a database-only session step. The vault key's `unlockedDeviceRequired` policy must not be relaxed to make background work possible (M1 security re-review, L7).

## ADR-037 — App lock policy
Status: Accepted (M1, 2026-12-21).

Context: FR-SEC-1 asks for an app lock with biometrics and the device credential, and for locking on background after a configurable delay. FR-MEDIA-10 asks the app to refuse to unlock the vault on a phone without a secure lock screen. UX_SPEC.md 3.9 asks for a neutral lock screen.

Decision:

1. **The process starts locked.**
   - Content is composed only while unlocked.
   - Locking switches the UI state first, then closes the database and zeroes the database and vault keys (StorageSession).
2. **Lock delay.** The choices are Immediately, 30 seconds, 1 minute and 5 minutes.
   - The default is Immediately, the most private choice.
   - An unknown stored value falls back to the default.
   - Background time is measured on the boot-elapsed clock and checked synchronously on return, so a timer delayed by deep sleep can never leave content on screen.
3. **No secure lock screen means no app**, not just no vault. This is stricter than FR-MEDIA-10: chat history is as private as the vault. The screen explains why and links to the system security settings.
4. **Authenticators.**
   - API 30 and later: a strong biometric or the device credential.
   - API 28 and 29: the platform cannot combine a strong biometric with the credential, so the prompt accepts the platform's biometric class plus the credential. **This is a weaker control on those versions:** a class 2 (weak) biometric, such as some face unlock implementations, can open the app.
     - The storage keys are not bound to that authentication (ADR-036), so this gates the UI, not the keys.
     - The optional "require biometrics to unwrap keys" setting moves the gate onto the keys.
   - Below API 28, androidx.biometric shows its own fingerprint dialog (an app window that shows no private content) and falls back to keyguard confirmation.
5. **Background transitions are ignored while the system prompt is showing**, because device credential screens are separate activities.
6. **Panic lock (FR-SEC-6, M10) and wipe use `lockNow()`.**

Consequences:
- The lock delay setting UI lands with the settings screen.
- The authentication flow itself (prompt, credential entry) is verified manually on the emulator. Its policy is covered by JVM tests of AppLockController.
- Background work that needs the database while the UI is locked (M5B Companion Link) must reopen it through StorageSession under the database key's no-user-presence policy (ADR-036), never by keeping the UI session open.

## ADR-038 — Crypto-shredding with a write-ahead-logged database
Status: Accepted (M1 security re-review, 2026-12-21).

Context: deleting an attachment row (which holds the wrapped per-file key and the thumbnail) is what crypto-shreds a vault file (INTIMATE_MEDIA_PROTECTION.md leak path 16, checklist item 14). The database runs in WAL mode. Older page images that still contain the deleted row can remain:
- in the `-wal` file until it is overwritten or truncated;
- in the main file until the next checkpoint.

`secure_delete` zeroes only the new version of a page. Those images are encrypted with the database key, so the exposure is to someone who later obtains both the database file and that key.

Decision:
1. Attachments are deleted only through `UnlockedStorage.shredAttachment`. It deletes the row, shreds the vault file, then runs `PRAGMA wal_checkpoint(TRUNCATE)`, with up to four attempts and linear backoff if a reader keeps it busy.
2. It reports success only after all three steps. A busy checkpoint returns STORAGE_IO (retryable). The checkpoint runs even when the file shred fails. The first failure is the one reported, and the startup sweeper removes a leftover file.
3. Closing the last connection at lock also checkpoints and removes the WAL.
4. WAL mode stays, because it gives concurrent reads during writes, which the chat and vault paging need.

Consequences:
- An instrumented test asserts that the `-wal` file is empty after a shred.
- Item 1 is not yet enforced in code. `MessageDao.delete` and `AttachmentDao.delete` are still public, and deleting a message cascades to its attachment rows with no checkpoint. Nothing calls them yet. Before message deletion lands (M5: disappearing messages, FR-MEDIA-8), both deletes become `internal` and every message and attachment delete goes through one UnlockedStorage API that shreds, deletes and checkpoints. Until the next lock the exposure is WAL residue, as in the context above (security re-review L3).
- Flash wear levelling means truncated or overwritten blocks may survive physically. That is why key destruction, not overwriting, is the guarantee. The 30-day database wrapping-key rotation (SECURITY_AND_THREAT_MODEL.md section 6) only re-wraps the key: it does not re-encrypt the database. Re-encrypting with `PRAGMA rekey` after bulk deletes is an M10 option to evaluate.
