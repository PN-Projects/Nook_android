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
Status: Accepted (M0, 2026-12-21). Context: every dependency must be maintained, compatibly licensed, pinned and checksum-verified. Decision: versions are pinned in gradle/libs.versions.toml and every resolved artifact is pinned by SHA-256 in gradle/verification-metadata.xml (Gradle dependency verification, regenerated only deliberately with `--write-verification-metadata sha256`). Toolchain: Gradle 9.9.4 (wrapper distribution checksum pinned), Android Gradle Plugin 9.5.3 with built-in Kotlin, Kotlin 2.4.21, KSP 2.3.16, Detekt 1.23.8. Kotlin stays on 2.4.x because Hilt 2.61 cannot read Kotlin 2.5 metadata; revisit when Hilt supports it. Libraries: coroutines 1.11.0, Compose BOM 2026.12.00, activity 1.13.1, lifecycle 2.11.1, navigation 2.10.2, core-ktx 1.20.0, Hilt 2.61 with androidx.hilt 1.4.0, Room 2.8.5 with androidx.sqlite 2.7.1, SQLCipher for Android 4.22.0, Tink 1.24.0, BouncyCastle bcprov-jdk18on 1.87 (Argon2id and ML-KEM-768 only, see ADR-029 and ADR-062), biometric 1.4.0 with fragment 1.9.2 (pinned above biometric's transitive 1.5.4), Media3 1.9.0 (M7, ADR-075: the version CameraX already brings, so one media3-common; earlier text named 1.11.1, which was never resolved), HiveMQ MQTT client 1.4.2, Stream WebRTC Android 1.3.10, ZXing core 3.6.0, CameraX 1.7.0, Coil 3.7.0. Test: JUnit 4.13.2, Kotest property 6.3.0, Turbine 1.2.1, Robolectric 4.18.1, AndroidX test runner 1.7.0 and ext-junit 1.3.0; coverage (test-time only, opt-in, ADR-053): JaCoCo 0.8.16 with ASM 9.11.1. Licenses as understood at selection time (Apache-2.0 for the AndroidX, Google, HiveMQ, Stream WebRTC, ZXing and Coil artifacts; MIT-style Bouncy Castle licence; BSD-style SQLCipher community edition) must be re-confirmed by a human against each artifact's published licence before release. The libsodium binding is not used (ADR-029). Consequences: a dependency change fails the build until verification metadata is regenerated and reviewed; checkForbiddenDependencies rejects tracking, Play Services and crash-reporting groups.

## ADR-012 — Default public endpoints
Status: Accepted (M0, 2026-12-21). Context: STUN servers and MQTT brokers are untrusted helpers that only see encrypted bytes and addresses. Decision: default STUN servers stun.cloudflare.com:3478, stun.l.google.com:19302 and stun.nextcloud.com:443; default MQTT brokers over TLS with system CAs only: broker.hivemq.com:8883, broker.emqx.io:8883 and test.mosquitto.org:8886 (port 8886 presents a publicly trusted certificate; its 8883 port uses a private CA and is rejected). All three brokers verified to complete a TLS handshake against public CAs on 2026-12-20. These are public test brokers with no availability promise and terms that discourage production use; this is acceptable only because every message is signed, sealed, replay-protected and multi-published, and it is listed in RISKS_AND_LIMITATIONS.md. Hosts live in config/egress/allowlist.txt; checkHardcodedEndpoints fails the build for any host literal not on it, and EgressPolicy rejects unlisted hosts at runtime. Settings offers an override (M2). Consequences: an outage of any one broker is tolerated; the owner may substitute self-chosen brokers through Settings.

## ADR-013 — Consider raising minimum API to 28
Status: Proposed (owner decision pending). Context: native animated WebP and GIF decoding, StrongBox support and simpler foreground service behavior start at or near API 28; Android 8 usage is negligible. M0 ships with minimum API 26 so nothing is excluded before the owner confirms both phones run Android 9 or newer. Decision if accepted: minimum API 28 (a one-line change in build-logic NookSdk.MIN). Otherwise ship a software decoder for older devices in M6A.

## ADR-014 — Animated sticker encoder
Status: Resolved by ADR-070 (platform per-frame WebP encoding plus a pure-Kotlin animation muxer). Original task: evaluate a maintained animated WebP encoder (a small native build of the reference library wrapped in core:stickers, or a vetted library) for correctness, size, speed and license; fall back to optimized GIF output if none is acceptable. Record benchmarks on the target phones.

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
Status: Decided (M5, 2026-12-23): the Signal protocol library, see ADR-064. The decision was taken under CLAUDE.md's rule for ambiguity (more private, then more robust, then simpler): an audited, post-quantum library over a new implementation. **The owner should confirm it**, because of the licence obligations below. Context: chat messages are produced offline and delivered later; the owner wants stronger than mainstream. Decision: use the audited Signal protocol library for the ratchet. Its license is strong copyleft; distributing the APK to the partner obliges offering the source to the partner (and publishing it if distributed more widely). If the owner rejects that, implement a double ratchet over the chosen crypto primitives and commission an external review before release. Consequences: forward secrecy and post-compromise recovery for async messages.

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
Status: Superseded for calls by ADR-062 (2026-12-23). Decision: implement frame encryption as an optional P1 layer if CPU cost is acceptable on the device matrix; adopt a hybrid post-quantum key agreement (P2) when a vetted library is available for the target platform. ADR-062 makes both mandatory for every call. Pairing keeps its classical exchange for now (see ADR-062, consequences).

## ADR-028 — Codec and audio device policy
Status: Accepted. Decision: choose codecs by runtime capability and hardware acceleration as in CALL_QUALITY.md; prefer library software audio processing with a lab-proven allow-list for hardware processing.

## ADR-029 — Tink and BouncyCastle instead of a libsodium binding
Status: Accepted (M0, 2026-12-21). Context: ARCHITECTURE.md named libsodium bindings for Ed25519, X25519, HKDF and XChaCha20-Poly1305. The Android libsodium bindings depend on JNA or bundled native libraries, are fragile under R8, cannot run in plain JVM unit tests without per-host natives, and add native attack surface. Decision: use Google Tink (pure Java, maintained, Apache-2.0) for Ed25519 signatures, X25519 agreement, HKDF-SHA256, XChaCha20-Poly1305 AEAD, streaming AEAD for attachments and Android Keystore-wrapped keysets; use BouncyCastle only for Argon2id passphrase derivation (and, since ADR-062, ML-KEM-768 through its lightweight API); use the JDK for SHA-256 and HMAC-SHA256. All crypto stays behind core:crypto interfaces so the provider can be replaced. Consequences: crypto code is JVM-testable with known-answer vectors (RFC 8032 Ed25519, RFC 7748 X25519, RFC 5869 HKDF, draft-irtf-cfrg-xchacha XChaCha20-Poly1305, RFC 9106 Argon2id); no native crypto libraries ship. ARCHITECTURE.md updated in the same change.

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

## ADR-039 — Signaling envelope details
Status: Accepted (M2, 2026-12-21; revised the same day after the M2 security review, and after its two re-reviews: findings N-M1 and L1).

Context: PROTOCOL.md section 2.3 lists the envelope fields but not their encoding. A literal "sender identity hash" in the clear would be a stable identifier visible to every broker, which defeats the daily topic rotation (SECURITY_AND_THREAT_MODEL.md section 11 item 9). The first M2 design also sent the Ed25519 signature in the clear. Anyone who learns both public identity keys (for example from an intercepted invitation and PairInit) could then test every frame on a public broker against them, linking the couple's signaling across days and holding a transferable proof of who sent what (review finding H1).

Decision: the byte layout is in PROTOCOL.md section 2.6.
1. **Sender tag.** The sender identity hash is sent as a 16-byte per-day tag, derived with HKDF from the static X25519 secret between the two pinned identities. Only the two phones can compute it. A broker can link frames within one UTC day, as it already can through the topic, but not across days.
2. **Sealing.** HKDF of the static secret, with a fresh random 16-byte frame salt (header offset 27) as salt and both identity hashes in direction order, gives a seal key for that frame alone. The session nonce is the first 16 plaintext bytes; it never appears in the clear (ADR-040, review finding N-M1). Each frame uses a random 192-bit XChaCha20-Poly1305 nonce, so no nonce state is needed. Signaling is connection setup, not application data, which is why CLAUDE.md rule 19 does not apply here. PROTOCOL.md section 2.3 already prescribes this static-static construction.
3. **Signature, masked.** An Ed25519 signature covers a domain label plus the header and sealed bytes (encrypt-then-sign). The 64 bytes on the wire are that signature XORed with a mask: HKDF of the static secret, with the frame salt as salt and info = label `nook/v1/signaling/signature-mask`, sender hash, recipient hash and SHA-256 of the signed bytes. Only the two partners can unmask and verify, so a third party holding both public keys can neither verify a frame nor link it to an identity. The receiver still verifies before decrypting.
4. **Type, session and counter sealed.** Header byte 2 is a constant frame kind (1). The plaintext starts with the session nonce, the counter and the message type, so a broker can neither follow call progress (Offer, Answer, Candidate) from the header nor group frames by session or counter sequence.
5. **Counters.** Counters are derived from time: max(previous + 1, milliseconds × 1024), so a sender needs no persisted state. The counter lives in the keyring, so every sealer for one partner shares one sequence. The receiver keeps a sliding set of the last 128 accepted counters: O(log 128) per check, bounded memory. The counter is sealed (re-review finding L1). After the sender's clock steps backwards, the counter runs ahead of the clock as prev + 1, prev + 2, …, a sequence unique to that phone that would chain frames across days and networks if it were visible. The receiver therefore checks it after decryption, which is safe because decryption happens only after the signature has verified. A replayed authentic frame costs the receiver one decryption before it is rejected, bounded by the per-broker rate limit.
6. **Padding.** Plaintext is padded to the buckets 256, 1024, 4096 and 12288 bytes, which reduces size leakage. Frame sizes therefore come from a closed set, and the parser rejects anything else.
7. **Duplicates.** The fan-out de-duplicates exact frame bytes per subscription before any checks. A digest is recorded only after delivery, so a dropped copy never suppresses another broker's copy. The counter window then rejects replays.
8. **Unauthenticated input.** Invalid frames from brokers are dropped and counted per transport. They do not close the session: a broker can already deny service, and letting junk close the session would hand it a cheaper way to do so.
9. **Authenticated but invalid.** A frame whose signature verifies but which does not decrypt, unpad or decode was made by the partner's key, so something is badly wrong. It is reported as SIGNALING_AUTHENTICATED_FRAME_INVALID and counted as a security event. The M4 session tears down and shows a security notice (ENGINEERING_STANDARDS.md rule 2.8). If its counter could be read, the counter stays consumed; if not (decryption or unpadding failed), its signed frame salt is remembered in a bounded set of 32, so a broker cannot replay one partner fault into many security events.
10. **Plausibility first.** Before any keyed work (tag derivation, HKDF, signature check) the receiver drops a frame whose timestamp is more than the window plus the largest skew (180 seconds) from local time, with its own error code SIGNALING_TIMESTAMP_IMPLAUSIBLE. This check is stateless, so it cannot be poisoned; it stops junk with far-off timestamps from churning the sender-tag cache or costing HKDF and Ed25519 work (review finding N-L2).
11. **Per-frame key derivation (deviation).** ENGINEERING_STANDARDS.md section 3 budgets one AEAD and no per-message key derivation. Signaling frames instead cost two HKDF-SHA256 calls, one SHA-256 and one Ed25519 operation each. Signaling is rate-limited to 10 frames a second outbound and 20 a second (burst 50) inbound per broker, so this is negligible, and the per-frame salt is what keeps frames unlinkable. The budget row notes this exception.
12. **Best-effort zeroing.** Plaintext buffers, padding, masks, and the encoder and decoder buffers of SDP and candidate text are zeroed after use. UTF-8 conversion uses one preallocated buffer, zeroed on every path, and unpadding checks the padding before copying the body. The decoded messages hold immutable Strings, so the zeroing cannot be complete on the JVM; it limits copies rather than guaranteeing none.

Consequences:
- **Residual replay window.** After the receiving phone restarts, its replay window is empty. A frame replayed within the timestamp window (up to 3 minutes) can then be accepted once. The M4 session state machine rejects frames whose session nonce is not current, and persisting the receiver's high-water counter in the encrypted database is an M4 task.
- **Clock skew.** Clocks more than about 3 minutes apart fail with SIGNALING_TIMESTAMP_OUT_OF_WINDOW. The diagnostics screen shows the error so the user can fix the time.
- **Accepted residual: clear timestamp.**
  - The receiver needs it before any keyed work: it selects the sender tag's day and drives the plausibility and freshness checks.
  - It shows a broker the sender's clock to the millisecond, so the offset from the broker's own clock is a weak device fingerprint that persists across days and networks. This is the only protocol-level cross-day signal left in a frame.
  - The broker already sees exact publish times, and phone clocks are normally network-synchronised, so we accept this rather than add a header-protection layer (review finding L5).
- **No forward secrecy for signaling (accepted residual, review finding N-L4).** Signaling keys derive from the static X25519 secret between the two identity keys. Someone who recorded broker traffic and later obtains either phone's identity agreement key can decrypt past signaling: SDP, ICE candidates (network addresses), DTLS fingerprints and session nonces. Call media, chat and transfers are not exposed, because they run under DTLS and the ephemeral application session (SECURITY_AND_THREAT_MODEL.md section 4.3). The identity keys never leave the Keystore-wrapped store. An ephemeral key exchange in Hello and Offer would remove this residual; it is noted for a later protocol minor version. RISKS_AND_LIMITATIONS.md R31.
- **Vectors.** tools/vectors/signaling_m2.py is an independent Python implementation. It re-derives the tag, seal key, mask and topics, decrypts the frozen frame, checks that the session nonce is inside the plaintext and nowhere in the clear, and verifies the unmasked signature; KnownAnswerTest pins the results.

## ADR-040 — Topic derivation, rotation by UTC day, and one connection per day
Status: Accepted (M2, 2026-12-21; revised the same day after the M2 security review and again after its re-review, finding N-M1).

Context: PROTOCOL.md section 2.1 requires daily rotation with a date-based label so brokers cannot link long-term traffic by topic. Partners may live in different time zones. The first M2 design changed topics on a live connection, and kept yesterday's and tomorrow's topics for hours. One MQTT connection (one client identifier) then held two days' topics at once, so a broker could chain topics from day to day (review finding M1).

Decision: epochs are UTC days, and no connection ever carries two days' topics.
- **Topic string:** 160 bits of HKDF output in lowercase base32 (32 characters). It contains no separators, wildcards, names or version.
- **Per-day connections:** each listening day is its own fan-out subscription, with its own connection (and random client identifier) to every broker.
  - A day's connection subscribes to that day's inbound topic and publishes on that day's outbound topic, nothing else.
  - A subscription's topics never change: a new day means new connections.
  - The pair topic (M3) also gets its own subscription, so it is never linked to room topics either.
- **Listening:** outside midnight a phone listens on today only. From 23:55 UTC it also opens tomorrow's connections, and until 00:05 UTC it keeps yesterday's.
  - Five minutes covers the 120-second timestamp window, 60 seconds of learned skew and some margin, so frames are not lost when the two clocks disagree near midnight.
  - The integration test sends across midnight and loses nothing.
- **Publishing:** a phone publishes to the partner's inbound topic for its own current day, through that day's connections.
- **Pair topic:** it does not rotate, because invitations expire within a day.
- **No linking bytes in frames:** a call that spans midnight must not be linkable through frame contents either. The first revision still sent the session nonce in the clear, so the frames of one call on day d's and day d + 1's connections (or before and after a network change) shared 16 visible bytes (re-review finding N-M1). The session nonce now travels sealed, and each frame carries a fresh random salt instead (ADR-039). Apart from the per-day sender tag, a frame header holds nothing constant: the counter is sealed too (ADR-039 item 5), and the timestamp follows the clock. The residual is the timestamp's offset from true time, a weak clock fingerprint (ADR-039 consequences). A test seals one session's frames on both sides of midnight and checks that no salt repeats and that the nonce never appears in any frame.

Consequences:
- Around midnight a phone briefly holds two connections per broker (three while pairing); bounded by the fan-out's limit of 4 subscriptions (raised to 8 by ADR-067).
- **Residual:** brokers see the phone's network address. A broker that sees the same address on day d's and day d + 1's connections can still link them. Rotation removes protocol-level linkage (topics, client identifiers, connections), not network-level linkage; the threat model already lists addresses as visible to helpers.

## ADR-041 — MQTT transport configuration
Status: Accepted (M2, 2026-12-21).

Context: ARCHITECTURE.md section 2 selects MQTT 5 over TLS with the HiveMQ client (version pinned in ADR-011). Public brokers are untrusted.

Decision: each broker connection uses the following settings.
- **TLS:**
  - TLS 1.3 or 1.2, each only if the platform supports it (Android 8 and 9 have no TLS 1.3, and an unsupported entry would fail every handshake);
  - forward-secret AEAD cipher suites only: the TLS 1.3 suites, and ECDHE with AES-GCM or ChaCha20-Poly1305 for TLS 1.2, as NIST SP 800-52 Rev. 2 and the Mozilla "intermediate" profile recommend. No RSA key exchange and no CBC. If nothing acceptable is supported, connecting fails closed;
  - the platform trust store;
  - HiveMQ's own hostname verification. No verifier is passed in: with none, HiveMQ 1.4.2 enables HTTPS endpoint identification on the TLS engine, and falls back to the platform's default verifier where the engine ignores it (checked in its sources). Passing a verifier would have turned off the in-handshake check.
  - Gate rules now forbid HttpURLConnection, URL.openConnection, HostnameVerifier, TrustManager and SSLSocketFactory in shipped code, with no module exemption.
- **Endpoint:** the host and port must pass `EgressPolicy.authorize(…, Broker)` when the brokers are built and again on every connect, so removing a broker from the policy stops reconnects to it.
- **Session and identity:**
  - a random 20-character client identifier per connection, so connections cannot be linked;
  - clean start, session expiry 0;
  - no credentials and no will message.
- **Delivery:**
  - QoS 1, no retain, message expiry 120 seconds;
  - subscriptions use no-local, so a phone never receives its own frames on the shared pair topic.
- **Limits:**
  - maximum inbound packet size 16 KiB, receive maximum 32;
  - keep-alive 60 seconds (the M5B Companion Link may tune this);
  - one Netty thread per client.
- **Timeouts:** connect 10 seconds, subscribe and publish 5 seconds, each mapped to the error taxonomy.
- **Reconnection:** HiveMQ's automatic reconnect is off. A supervisor per broker reconnects using RetryPolicy.Reconnect behind a circuit breaker: open after 3 consecutive failures, cool-down 15 seconds doubling to 5 minutes, then one trial attempt.
- **Fan-out:** every frame is published to every connected broker of its subscription (ADR-040). Inbound frames pass a per-broker token bucket (20 per second, burst 50), a bounded per-connection buffer of 64 frames that drops the oldest, and a per-subscription buffer of 64 in which each broker may hold at most its fair share. A flooding broker therefore cannot crowd out the others.
- **Logging:** the root java.util.logging logger is switched off (amended in the M3 test campaign: switching off only "io.netty" missed Netty loggers renamed by R8 in release builds; see CHANGELOG M3). HiveMQ logs through SLF4J, which the app does not ship. RxJava's undeliverable errors are counted, never logged.

Consequences:
- **New dependencies:** Netty 4.1, RxJava 2, reactive-streams, jctools and Dagger 2.42 (HiveMQ's internal injector) join the release classpath and are allow-listed. HiveMQ's optional Netty modules (HTTP codec, proxy, epoll) are excluded.
- **Not verified:** that every public broker honours message expiry and no-local, which is broker-dependent. De-duplication and the replay checks make the protocol safe either way.
- **Release build:** until M4 injects the fan-out, R8 removes the whole MQTT stack from the release APK. Release minification of Netty and HiveMQ (keep rules, warnings) is therefore first tested in M4.
- **Tests:**
  - Offline tests start a local TLS server with throwaway keytool certificates. The transport must refuse a self-signed certificate, and a trusted certificate for another host name, with NETWORK_TLS_FAILURE. A control with a trusted certificate for the right name passes TLS.
  - An opt-in live test (`-Pnook.liveBrokers=true`) carries a frame through each default broker over verified TLS.
  - A public private-CA host was tried as the negative case and dropped: it accepted TCP but never finished the handshake, which gave a timeout instead of a verdict (2026-12-21).

## ADR-042 — Pairing envelope and PairAbort
Status: Accepted (M2, 2026-12-21; revised the same day after the M2 security review).

Context: PROTOCOL.md section 2.4 names PairInit, PairResponse and PairConfirm. Before pairing, neither phone knows the other's identity key, so the signaling envelope's signature and sender tag cannot apply.

Decision: pairing frames use the fixed 317-byte envelope in PROTOCOL.md section 2.8.
- **Authentication:** AEAD under keys derived from the pairing secret (at least 128 bits; shorter secrets are refused). Identity signatures over the transcript are inside the bodies, and M3 defines the transcript.
- **Direction keys:** one key per direction (info = label `nook/v1/pair/seal` plus the sender's role byte: 1 inviter, 2 invitee). A broker cannot reflect a frame back to its sender.
- **Freshness:** the timestamp must be within the same window as signaling. The counter goes through a replay check recorded only after the AEAD verifies, so injected junk cannot poison it, and a byte-exact replay of a PairAbort is rejected. A holder of the invitation can still re-seal an abort they saw, which is why every handler is idempotent and checked against the stored state. M3 replaced the original window of 32 with a time-aged duplicate set, because holders of the invitation can seal frames too (ADR-047 item 5).
- **Type sealed, fixed size:** header byte 2 is the constant frame kind 16, the message type is the first plaintext byte, and every frame has the same size. A broker cannot tell the message types apart.
- **PairAbort:** a new type, so a SAS mismatch or cancellation on one phone shows the security warning on both, as the spec requires.

Consequences: M3 implements the handshake over these layouts; it amended the bodies once, before any release (ADR-043). The pairing counter is in the clear, unlike signaling's, which is acceptable only because M3 creates one PairingCipher per invitation and never reuses it, and the pair topic already links that invitation's frames; M3 must keep it that way. A layout change would need a new minor version. KnownAnswerTest opens a pairing frame built by the independent Python implementation.

## ADR-043 — Pairing handshake: commitment, transcript, key schedule, SAS and mutual verification
Status: Accepted (M3, 2026-12-21).

Context: SECURITY_AND_THREAT_MODEL.md section 4.2 asks for an authenticated key exchange in which each side proves possession of the pairing secret and signs the transcript, then a Short Authentication String compared aloud. ADR-042 fixed the envelope and left the transcript to M3. The invitation travels through a messenger the couple do not control, so an attacker who can rewrite it can sit in the middle of two separate handshakes. A 32-bit SAS protects only if neither handshake's transcript can be chosen after the other's is known; otherwise the attacker grinds keys until both SAS values match (about 2^32 work).

Decision:
1. **Commit before reveal.** The invitee (who speaks first) sends a commitment to a random 32-byte nonce in PairInit and reveals the nonce only in PairConfirm, after the inviter's random contribution is fixed. Every SAS input is fixed by one side before the other side's random value is known, so a man in the middle matches both SAS values with probability 2^-32 per invitation.
2. **Messages** (PROTOCOL.md section 2.8, amended):
   - PairInit (invitee): signing key, agreement key, ephemeral key, commitment.
   - PairResponse (inviter): ephemeral key, nonce, signature over TH1, key confirmation.
   - PairConfirm (invitee): the revealed nonce, signature over TH2, key confirmation.
   - PairVerified (either side, new type 20): a 32-byte token, sent when that person taps "It matches".
   - PairAbort (either side): reason, and while comparing a 32-byte proof (ADR-047).
3. **Transcript.** TH1 is SHA-256 over the transcript label, the protocol version, the invitation's expiry and inviter keys, every PairInit field and the inviter's ephemeral key and nonce. TH2 is SHA-256 over a second label, TH1 and the revealed nonce. All fields have fixed sizes, so the concatenation is unambiguous.
4. **Key schedule.**
   - Handshake secret hs = HKDF-SHA256(ikm = DH(ephemeral, ephemeral) ‖ DH(agreement, agreement) ‖ pairing secret, salt = TH1).
   - Every token is HKDF(hs, label, transcript), 32 bytes: the two key confirmations (over TH1 and TH2), the two verified tokens and the relationship secret (over TH2).
   - The static DH proves possession of both agreement keys. The ephemeral DH gives the relationship secret forward secrecy against a later leak of the invitation. X25519 rejects low-order points.
5. **Signatures.** Ed25519 over a role-labelled TH1 (inviter) and TH2 (invitee).
6. **SAS.** The first four bytes of SHA-256(SAS label ‖ TH2), each an index into an original, bundled list of 256 distinct, easy-to-say English words: four words, 32 bits. Both phones show the same four words in the same order.
7. **Mutual verification.** A phone becomes Verified only when its own person tapped "It matches" and the partner's verified token arrived and matched (FR-PAIR-5: "until both confirm"). "It does not match" sends PairAbort(SasMismatch); both phones then discard the pairing and show the security warning.
8. **Single use.** The inviter commits to the first PairInit that passes every check. A byte-identical duplicate is answered with the cached PairResponse; any other PairInit is ignored.
9. **Retransmission.** Brokers drop frames, so senders repeat on a capped back-off with jitter:
   - PairInit every 2, 4, 8 then 15 seconds until a valid PairResponse arrives or the invitation expires;
   - PairConfirm and PairVerified every 2, 4, 8 then 10 seconds until the partner's verified token arrives;
   - PairAbort three times, one second apart.
   A Verified phone lingers 60 seconds answering the partner's repeats with its own token. Replies to inbound frames are rate-limited to one per second (burst 3).
10. **Timeouts.** The invitation expires after 30 minutes. Verification must finish within 30 minutes of the handshake, or both phones discard the unverified pairing. A Verified pairing is never undone by a timeout, nor by a PairAbort, except a proven one from the partner during the 60-second linger (ADR-047 item 10).
11. **Persistence.** The default lock delay is Immediately (ADR-037), and the inviter must leave the app to send the invitation. Pending pairing state is therefore kept as one row in the encrypted database:
    - the row holds one blob, wrapped under the identity Keystore key with its own label, and the deadline in the clear for clean-up;
    - the blob holds the invitation, the invitee's ephemeral key and nonce, the handshake secret, the transcript, the confirmation flags and the bodies to repeat;
    - the pairing listener runs only while the app is unlocked and resumes from the row after unlock;
    - the row is deleted when pairing ends: verified (after the linger, which ADR-047 also stores), aborted, expired or cancelled. This is deletion, not crypto-shredding: the identity key that wraps the blob outlives the row. Deleted pages are overwritten by `secure_delete`, and the WAL is truncated at lock (ADR-038); any residue is ciphertext under both the database key and the identity key.

Consequences:
- The M2 pairing layouts are amended inside version 1.0: PairInit's nonce field becomes the commitment, PairConfirm gains the nonce, and type 20 is added. No build that speaks pairing has ever been released and no peer exists, so no version bump is needed. ADR-042's rule (a layout change needs a new minor version) applies from the first release on.
- **Two-generals residue.** If every repeat of a verified token is lost for longer than the linger, one phone can end Verified and the other unverified. The unverified phone discards its pairing at the deadline; the Verified phone removes the partner without blocking (ADR-045 item 4) and the couple pair again. M4's application handshake will carry the verification state so this can be healed in-session.
- **Denial of service.** Anyone holding the pairing secret (for example the messenger operator) can forge PairAbort or race the real invitee. That denies the pairing but is never silent: before the comparison an abort ends the pairing (Expired or Cancelled as "pairing stopped", the others with the security warning); during it, aborts need a proof (ADR-047); a raced invitee never sees a SAS, so the comparison fails.
- **Test vectors.** An independent Python implementation (tools/vectors/pairing_m3.py) reproduces the transcript, every token, the relationship secret and the SAS words from fixed inputs.

## ADR-044 — Invitation format and text code
Status: Accepted (M3, 2026-12-21).

Context: PROTOCOL.md section 2.5 sketches a compact, checksummed invitation with broker hints that may include custom host names. FR-PAIR-2 asks for a QR code and a copyable text link that can travel through any messenger.

Decision:
1. **Binary, 112 bytes:** version (2), expiry (8, epoch milliseconds), inviter signing key (32), inviter agreement key (32), pairing secret (32, the full 256 bits), broker hint bitmask (2), checksum (4: the first bytes of SHA-256 over a label and the preceding 108 bytes). The checksum catches typing and transcription errors; security comes from the handshake and the SAS.
2. **Text form:** `NOOK1:` followed by 180 characters of upper-case RFC 4648 base32 without padding. The QR code encodes the same text, which fits QR alphanumeric mode.
   - It is deliberately not a URL. A link would make messengers fetch previews and offer to open it in a browser, and an intent filter would add an entry point.
   - Parsing is lenient about what surrounds the code and strict about the code itself. Input over 2,048 characters is refused. The prefix is found case-insensitively; spaces, line breaks and hyphens inside the code are skipped; exactly 180 base32 characters must follow, with zero trailing bits, then the checksum, version and fields are checked.
3. **Validity:**
   - the expiry must be in the future and no more than 32 minutes away (30 plus a skew allowance), so a modified client cannot mint long-lived invitations;
   - at least one known broker bit must be set, and unknown bits are ignored (forward compatible);
   - the inviter keys must not be the invitee's own, and must not be revoked.
4. **Hints:** indices into the built-in broker list only. Custom host names are left out, because accepting host names from an invitation would let it widen the egress allowlist; they return with the broker settings screen, through EgressPolicy.
5. **Single use, invitee side:** the pair topic of each invitation the invitee committed to (a one-way derivation of the pairing secret, never the secret itself) is kept, at most 16, pruned by expiry, so a reused invitation gets a precise error. It is recorded in the same transaction that starts the pairing (ADR-047 item 1).

Consequences: PROTOCOL.md section 2.5 now gives the exact layout. A 180-character code is long to type, but pasting and image import are the intended paths. The invitation carries the pairing secret, so anyone who sees it can attempt the handshake; ADR-043 makes that attempt fail the SAS comparison.

## ADR-045 — Partner trust, gating, identity change, revoke and re-pair
Status: Accepted (M3, 2026-12-21).

Context: FR-PAIR-5 to FR-PAIR-7, and SECURITY_AND_THREAT_MODEL.md sections 4.2, 7 and 8.

Decision:
1. **One partner.** There is exactly one partner row. Inviting or joining while a partner exists is refused (PEER_ALREADY_PAIRED). Re-pairing means removing the partner (item 4), a destructive action confirmed in a danger-styled dialog, followed by a fresh pairing and a fresh SAS.
2. **Gating** is one policy in core:storage (PartnerTrust), checked by every feature before acting:
   - no partner: everything is PEER_NO_PARTNER;
   - Unverified: text chat only (shown with the amber banner); calls, media, vault, Watch Together, location and sharing are PEER_UNVERIFIED (FR-PAIR-5 names calls, media and the vault; the rest carry the same or higher sensitivity);
   - Verified: everything.
3. **Identity change (FR-PAIR-7).** Keys are pinned, so a changed key can never authenticate a frame and its traffic is blocked by construction. Two cases are visible:
   - an invitation from a different identity while paired: a loud warning (CRYPTO_IDENTITY_CHANGED) explains the two possible causes, a reinstalled phone or an impersonator. The existing pairing is untouched unless the person chooses "Replace partner", which removes the current partner (without blocking, ADR-047 item 7), then pairs and requires a new SAS. Opening an invitation never changes trust by itself, so an attacker's invitation cannot cause a denial of service;
   - an invitation or PairInit from a revoked identity: refused (PEER_REVOKED).
4. **Remove, or remove and block.** Removing deletes the partner row, its wrapped relationship secret and any pending pairing in one transaction. Settings offers two choices (ADR-047 item 7): "Remove", after which the same phone can pair again (the recovery path for a half-done verification); and "Remove and block", which also records the old identity hash among at most 16 revoked hashes (oldest dropped first; 16 replacements is far beyond any real couple's history). Replacing a partner after an identity change removes without blocking (ADR-047 item 7). Chat history and the vault stay on the phone; wiping is a separate action.
5. **Local identity** is created in onboarding, wrapped by a third Keystore key, "identity". That key needs no user presence, because M5B handles signaling while the UI is locked. It is never regenerated silently: a missing identity next to an existing partner is STORAGE_CORRUPT.

Consequences: features in later milestones call PartnerTrust.check(capability) and get a typed error. Healing a verification left half-done (ADR-043, two-generals residue) waits for M4.

## ADR-046 — Pairing UI: image import instead of live camera scanning; reviewed clipboard helper
Status: Accepted (M3, 2026-12-21).

Context: UX_SPEC.md section 3.2 lists scan from camera, import from an image, and paste. FR-PAIR-4 asks only for scanning the QR from a photo or screenshot, or pasting the link, because the partners are not together. Camera access means a dangerous permission and a live preview surface. The threat model allows the clipboard only on an explicit copy, cleared after a short time and marked sensitive.

Decision:
1. **No live camera scan in M3.** This is a deviation from UX_SPEC.md 3.2, recorded here. The QR arrives as an image in a messenger, so import from an image (the system photo picker, which needs no storage permission) and paste cover FR-PAIR-4 without a camera permission. A CameraX scanner can be added later without protocol changes.
2. **QR handling** uses ZXing core 3.6.0 (already pinned in ADR-011): encoding for display, and decoding of the picked image. Decoding is bounded: images over 16,384 pixels on a side are refused from their header, the rest are subsampled to at most 1,600 pixels on the longer side before pixels are read, only one decode runs at a time, and it runs off the main thread with a 5-second timeout (a slow decode is abandoned, not waited for).
3. **Clipboard.** "Copy" uses one reviewed helper (core:designsystem SensitiveClipboard), the only file exempt from the clipboard rule in config/forbidden-apis.txt. It:
   - marks the clip sensitive on API 33 and later;
   - clears it after 60 seconds when the clip is still ours. When Android does not let the app check (a backgrounded app cannot read the clipboard on API 29 and later), it clears the clipboard anyway, because wiping an unrelated clip does less harm than leaving a live secret;
   - clears it when pairing ends.
   Paste uses the text field's own system paste, so the app never reads the clipboard by itself.
4. **Share** uses the system share sheet with plain text only, and no URI grants.
5. **The invite screen keeps the secure window flag** (FR-SEC-2): it shows a secret, and lifting the flag would weaken a control. The QR therefore cannot be screenshotted on the inviter's phone, and sharing it as an image would need a file URI grant, which the manifest gate forbids.
   - Partners who are apart use Share or Copy for the text.
   - The QR serves a partner who can see the screen (in person, or through another device's video call) and photographs it with any camera, then imports the photo.

Consequences: UX_SPEC.md 3.2 is updated to say "import from an image and paste (camera scanning later)". The join screen explains how to save the QR from the messenger.

## ADR-047 — Pairing hardening after the M3 reviews
Status: Accepted (M3, 2026-12-21; revised four times the same day after the security and protocol re-reviews).

Context: the M3 security and protocol reviews, and their re-reviews, found ways for someone who holds the invitation (for example the messenger operator) to end, stall or split an honest comparison. They also found ordering gaps that could leave the two phones disagreeing, or keep stale state after a crash or a lock. ADR-043 to ADR-045 stand except where amended here.

Decision:
1. **Join commits once, after every check.**
   - The invitee runs every check first: parse, expiry, not its own keys, not blocked, not used, identity change confirmed.
   - One transaction (`beginJoin`) then removes a replaced partner, records the invitation as used and saves the pairing state.
   - A pairing already running on this phone is stopped only after that commit succeeds. Nothing changes if any step fails, and partner trust is refreshed on every exit.
2. **Authenticated aborts.**
   - PairAbort carries a 32-byte proof K(`nook/v1/pair/abort/<sender role>`, transcript ‖ reason byte) once the sender has the handshake secret. The body is exactly 1 or 33 bytes (PROTOCOL.md section 2.8).
   - The transcript is TH2 while comparing, and TH1 for an inviter still waiting for the PairConfirm. The invitee may already be comparing, and accepts either.
   - Binding the reason stops a captured proof from being re-sealed with another reason, for example to turn "cancelled" into the security warning or the reverse.
   - A phone that is comparing drops an abort with a missing or wrong proof and counts a security event.
   - Before the comparison no proof is possible, so an abort there is taken as is:
     - Expired or Cancelled shows "pairing stopped" (StoppedBeforeComparing);
     - SasMismatch or Failure shows the security warning, since no honest phone sends them before the words exist.
3. **Order of the final steps.**
   - A phone that completes on the partner's token sends its own token only after the completion is stored.
   - A phone that taps "It matches" first sends its token after saving that confirmation. If its later completion fails to store, the partner can be Verified alone. That is part of the two-generals residue in item 10 and R32.
   - User actions are ignored while the phone is aborting or lingering.
   - A completion that updates no row is STORAGE_CORRUPT.
   - After "It matches" the screen offers Cancel, not "It does not match".
4. **The linger is stored.** The completion transaction keeps the pairing row as the linger row: both flags set, deadline = end of the linger. After a lock the phone resumes the linger quietly and deletes the row when it ends. An expired linger row found on resume is just deleted.
5. **Replay and counters.** Anyone with the invitation can seal frames with any counter, so nothing may depend on the largest counter seen (re-review H1: 33 forged far-future counters used to lock the honest sender out).
   - A counter must agree with its own authenticated timestamp within one freshness window (|counter / 1024 − timestamp| ≤ 120 s), or the frame is a security event. A sender whose clock stepped back restarts its counter from the clock.
   - The receiver refuses exact duplicates: the same counter and the same SHA-256 of the whole 317-byte frame. A different frame that reuses a counter is not a replay; it is checked like any other frame. The counter is in the clear, so keying on it alone let someone with the invitation race a forged frame ahead of an honest one and have the honest frame dropped silently as a replay (fourth review, H-A). The AEAD tag is not a safe identity either: every holder of the invitation can derive the direction keys and so the Poly1305 key, and can make a different frame with the same tag that still decrypts (fifth review, H-1; a test builds such a forgery).
   - Accepted entries age out by the **local** clock once they can no longer be fresh (2 × 120 s + 60 s). The floor comes only from this phone's clock.
   - At most 256 live entries (counter plus frame hash, about 100 bytes each), and a full guard never evicts. While it is full, the counter is not recorded and the frame is accepted only when the handshake secret authenticates it: a verified token, or an abort carrying a proof, checked as usual. Only the true partner can make those, and they are idempotent. Every other frame then counts as a security event. A flood therefore reaches the poison threshold where people can see it, and cannot block the frames that decide verification (third review, H-1).
   - The guard resets when the pairing resumes after a lock. That is accepted: every message is idempotent and checked against the stored state.
6. **Resume.**
   - If the identity key cannot be unlocked, or the Keystore cannot unwrap the row for a passing reason (anything but failed authentication or a key that is gone), that is treated as transient: the row is kept and the phase is Idle. Once the row's clear-text deadline has passed it is discarded anyway, with any Unverified partner, so a broken Keystore cannot keep a partner pinned past the window.
   - A row that fails authentication, whose key is gone (CRYPTO_KEY_UNAVAILABLE), or that does not decode ends the pairing as a storage failure and removes any Unverified partner it may have pinned.
   - Starting an invitation stops if the discard of the pairing it replaces fails, so a later retry cannot delete the new row.
   - A failed discard (after a mismatch, a cancel or a timeout) is remembered and retried before any resume, invitation or join. A rejected comparison therefore never comes back after unlock. The memory is in-process only; a process death at the same moment is a documented residual (R34).
7. **Remove, or remove and block** (ADR-045 items 3 and 4 amended).
   - `revokePartner(block)`; Settings offers both.
   - "Replace partner" removes without blocking: the new invitation is not yet authenticated, so it must not trigger an irreversible change. The replace dialog points to "Remove and block" in Settings for a lost or stolen phone.
   - Plain removal is also the recovery for the two-generals residue (R32), which blocking would make impossible.
8. **Security events instead of aborts.** The following are dropped and counted, never acted on:
   - a frame that decrypts but does not decode, or whose counter disagrees with its timestamp;
   - a full replay guard;
   - a message type that the partner's role never sends (the invitee receiving PairInit or PairConfirm, the inviter receiving PairResponse);
   - a PairInit the inviter refuses, or a different PairInit after it committed (answered or comparing);
   - a wrong PairVerified token;
   - an abort without a valid proof while comparing or lingering.

   A PairResponse or PairConfirm that fails its checks still aborts with the security warning. Anyone with the invitation can forge one, so this is the pre-comparison denial of service ADR-043 accepts, and it is never silent.

   At PAIRING_POISON_THRESHOLD = 8 events the phone ends the pairing with the security warning. A pairing that fails after any security event says that someone else may have tried to interfere. A local failure (storage, Keystore) sends PairAbort(Cancelled), so the partner does not see a security warning for an ordinary fault.

   An unknown message type from a newer minor version is dropped without counting (PROTOCOL.md section 1.3), except while the replay guard is full, when it counts like every other frame (fourth review, L-a).
9. **Key checks.** The inviter refuses a PairInit signing key that does not decode as an Ed25519 point (RFC 8032 section 5.1.3), or that is one of the 8 small-order points (the encodings libsodium also refuses), with CRYPTO_INVALID_KEY_MATERIAL before it pins anything.
10. **Aborts are repeated, and a proven abort can roll back the linger** (ADR-043 items 9 and 10 amended).
    - Every abort goes out three times, one second apart. The first copy is sent at once. A cancel, or a lock during the repeats, seals the remaining copies before the run's secrets are dropped and publishes them in the background (at most 10 seconds) before closing the connections.
    - While a Verified phone lingers (60 seconds), a PairAbort with a valid TH2 proof from the partner of this handshake rolls the verification back. Only the partner with this handshake's identity hash is removed, never blocked, and the result is shown. A rollback that fails to store is retried before anything resumes, like a discard (item 6). The early TH1 proof is not accepted here: a lingering phone's partner was already past that point.
      - This covers a partner who cancels after "It matches" before the token arrives, a partner whose verification window ended a round trip earlier, and a partner who hits the poison threshold. Without it, the two phones would end in different states with no frame lost.
      - Only the true partner can make the proof, so this can only undo, never create, a verification.
    - After the linger a Verified pairing is final, as before.
11. **Clipboard and input.**
    - A clip placed by an earlier process is cleared the first time the app has window focus, because the 60-second timer does not survive a process death.
    - The join field is masked, which also removes Compose's Copy and Cut for the secret.

Consequences:
- No layout is released yet, so the PairAbort body change stays inside version 1.0, as in ADR-043.
- The Python vectors (tools/vectors/pairing_m3.py) reproduce the reason-bound abort proofs, including the inviter's TH1 proof.
- Someone holding the invitation can still:
  - stop a pairing before the words appear;
  - keep a comparison busy until the threshold;
  - pull the learned clock skew by up to 60 seconds with fresh forged frames, which can push a partner whose clock is badly off out of the window.

  All of these are visible and leave nothing saved (R33).
- Verification and linger deadlines use the wall clock. Changing the clock can stretch or shorten them; the partner stays gated to chat while Unverified (R34).
- The invitation text lives in immutable strings (the phase, the share text, Compose state) until garbage collection. This is accepted next to ADR-046 (R34).
- The share sheet's own Copy action is outside Nook's control (R34).
- The saved-state decoder had a bug found by the linger-resume test: it read the role byte inside a lookup, once per candidate role, so an invitee's state could never resume. It is fixed. The decoder now also zeroes every secret it built when a blob is truncated. Regression tests cover both.

## ADR-048 — INTERNET permission for signaling and pairing
Status: Accepted (M3 test campaign, 2026-12-21). Context: M2 signaling and M3 pairing connect to the rendezvous brokers over TLS (ADR-039), but the merged manifest never requested android.permission.INTERNET. The JVM tests, including the live-broker tests, run outside Android's permission model and passed. The two-emulator end-to-end run showed every socket failing with EACCES; the invitee waited on "Reaching your partner" and the phones never met. Decision: request INTERNET (normal protection level) in the app manifest and allow-list it in config/manifest/permission-allowlist.txt with its reason. Egress stays limited by EgressPolicy (config/egress/allowlist.txt) and network_security_config (TLS only, system CAs only); no other network permission is added (ACCESS_NETWORK_STATE was not used then; ADR-051 adds it). An instrumented test asserts the exact requested-permission set and that INTERNET is granted. Consequences: the M0 smoke test "no traffic at startup and idle" now constrains real behaviour instead of passing because sockets were impossible. The recording-proxy egress test promised for M2 is still open.

## ADR-049 — R8 keep rules for Netty and JCTools in the MQTT transport
Status: Accepted (M3 test campaign, 2026-12-21). Context: the release build shrinks and renames code with R8. Netty, which the HiveMQ MQTT client uses (ADR-041), finds some of its own methods by name through reflection; JCTools reads field offsets by field name. In the minified release, Netty's AbstractByteBufAllocator static initializer threw IllegalArgumentException ("Can't find '[toLeakAwareBuffer]'"), the first broker connection raised ExceptionInInitializerError, and the app died. Pairing was impossible in every release build. Debug builds, JVM tests and instrumented tests are not shrunk, so none of them could see it; the release-build end-to-end run on two emulators did. Decision: add HiveMQ's documented Android rules to core:signaling's consumer rules: `-keepclassmembernames class io.netty.** { *; }` and `-keepclassmembers class org.jctools.** { *; }`. Both keep names of members that already survive shrinking; they add no entry points and expose nothing. Consequences: slightly less renaming inside these two libraries, which is not a security control here (Nook does not rely on obfuscation). The release plan gains a required step: a two-device pairing run on the minified release build (TEST_REPORT.md).

## ADR-050 — Secret text fields are kept from autofill, masked at once, and not learned by the keyboard
Status: Accepted (M3 hardening, 2026-12-21; amended after the security review the same day). Context: TEST_REPORT F1 and F5.
- SecureWindow marks the window's root view IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS. Compose's semantics-based autofill ignores that: its AndroidAutofillManager marks the AndroidComposeView important for autofill and notifies the framework on focus for every node with a content data type.
- On Android 16, focusing the invitation field opened fill requests with the Play Services autofill service and with the system's augmented-autofill service.
- The security review found a second path. The text menu's "Autofill" item asks the autofill service directly, whatever the content data type. "Process text" items would hand text to other apps.
- Separately, the masked field showed the last typed character for a moment.

Decision: core:designsystem provides NookSecretTextField.
1. **No focus-time notification.** It marks its node `contentDataType = ContentDataType.None` and `isSensitiveData = true`. Compose then does not notify the autofill framework when the field is focused or edited.
2. **Paste only.** Its text menu is filtered to Paste only (`filterTextContextMenuComponents`), which removes the Autofill, process-text and text-classification items.
3. **Masking.** It uses `TextObfuscationMode.Hidden`.
4. **Keyboard.** It asks for a password keyboard with autocorrect off. An input interceptor adds IME_FLAG_NO_PERSONALIZED_LEARNING, which Compose does not set by itself.
5. **Bounded input.** Input is trimmed at a maximum length.
6. **Forbidden-API rule.** A rule in config/forbidden-apis.txt bans every other text input outside the design system: Compose text fields including the Secure and "2" variants, search bars, EditText and AutoCompleteTextView. It also bans the autofill opt-in APIs (`ContentType.*`, `Modifier.contentType`, LocalAutofillManager).

Verification:
- An instrumented test asserts the semantics. On emulator B, the autofill service's verbose log showed no session after the fix; a field in Settings, as a positive control, produced sessions. tools/e2e repeats this check on every run.
- The menu filter follows bytecode analysis of foundation 1.13.1 and is **not verified on a device**: the menu with the Autofill item could not be made to appear on the emulator, before or after the fix.

Consequences:
- These fields never start an autofill session. If another field ever started one, Compose would still include this node, with its text, in the view structure it reports (it is related to autofill because it has a content data type). No such field exists, and the forbidden-API rule keeps it that way.
- Keyboards are asked not to learn. A keyboard that ignores the flag is outside Nook's control.
- **Accessibility exposure (finding F10, Medium, open).** uiautomator, like any accessibility service, reads the field's real text through the accessibility tree, although the field is marked as a password. An accessibility service, a common malware vector, could read a pasted invitation. See TEST_REPORT.

## ADR-051 — Network monitor, ACCESS_NETWORK_STATE and the pairing connection notice
Status: Accepted (M3 hardening, 2026-12-21; pacing amended after the security review). Amends ADR-048, which had said ACCESS_NETWORK_STATE is not used. Context: two findings.
- **TEST_REPORT F3: slow recovery.** After an outage, pairing took 29 to 32 s to recover. Each broker's circuit breaker and back-off had escalated during the outage (3 failures, then a 15 s cooldown doubling to at most 5 min), and nothing told them the network was back. BrokerFanout.reconnectNow existed for this but had no caller.
- **TEST_REPORT F2: no notice.** A phone with no route to any broker showed the same "waiting" text as one whose partner had not joined yet, for up to 30 minutes.

Decision:
1. **Monitor.** The app module's AndroidNetworkMonitor registers one default-network callback for the process lifetime, on the main looper. It opens no connection itself.
   - NetworkChangeGate, a pure core:common class, decides that a reconnect is wanted when the default network changes, or when the same network becomes validated.
   - ReconnectLimiter, also pure and JVM-tested, paces reconnects:
     - Requests less than 2 s apart are deferred to the end of the interval, not dropped.
     - Requests that arrive while one is pending join it.
     - A token bucket (3, refilled one per 20 s) bounds the long-run rate. When it is empty, a request is deferred to the next refill instead of dropped, so the last change of a burst always gets its reconnect (an E2E run found a dropped request leaving a phone without connections).
   - So a flapping network causes at most 3 reconnects at once, then about one per 20 s.
2. **Reset on reconnect.** BrokerFanout.reconnectNow resets the breakers and wakes every waiting connection. A connection woken this way also forgets the failure count it earned during the outage. A request that arrives during a connect attempt is no longer lost.
   - The breakers are shared by every subscription on a broker. A connection cancelled while it holds the breaker's single half-open trial (its subscription closed) hands the trial back with CircuitBreaker.abandonTrial, without counting a failure. Before this, the trial stayed taken and every other subscription found that broker refused until the next network change.
   - The permit names the trial, so a stale permit (the trial already reported, or the breaker was reset since) releases nothing, and there is never more than one trial in flight. An abandoned trial is not counted as a failure. Accepted residue (security review L1): a broker that stalls every connect until its subscription closes is not cooled exponentially; the exposure is bounded by the 4-subscription cap and by subscriptions only being opened by user actions.
3. **Online flag.** The monitor publishes one coarse flag, NetworkStatus.online, meaning "a default network with internet capability exists".
   - Nothing else leaves it: no network type, name, address or handle.
   - Nothing is logged.
   - "Online" deliberately ignores validation, so a network whose captive-portal check is blocked is not called offline.
4. **Permission.** ACCESS_NETWORK_STATE is added to the manifest and the permission allowlist. Its protection level is normal. It grants no location and no Wi-Fi scan results. It does let code in the process read link properties (local addresses, DNS servers); INTERNET already exposes local addresses. ACCESS_WIFI_STATE is not added.
5. **Notice.** The invite, joining and comparison screens show one notice, computed by the pure function connectionNotices.
   - "Offline. Pairing continues when your phone is back online." appears at once when there is no network.
   - "Can't reach Nook's connection helpers yet. Nook keeps trying. …" appears when the phone is online but no broker connection has come up for 20 s.
   - Either notice clears as soon as the cause goes away. It never ends the pairing.
   - The vocabulary matches UX_SPEC.md section 4.

Consequences:
- Recovery is limited by how quickly the new network carries traffic.
  - Usually it is one TLS connect.
  - If the network needs a moment, three quick failures re-open a breaker at its base cooldown (15 s). That is the worst case after a network change, instead of up to 5 minutes. When a flapping network has spent the limiter's budget, the reconnect waits for the next refill (at most 20 s).
- The E2E run checks recovery in under 20 s, both notices, and the exact permission set.

## ADR-052 — Release signing from the environment only
Status: Accepted (M3 hardening, 2026-12-21; tightened after the security review). Context: the release APK was unsigned, and signing was planned "from an untracked keystore.properties". A properties file next to the source can be committed by accident, and organisation policy is that secrets come from environment variables or a secret store.

Decision:
1. **Variables.** app/build.gradle.kts signs the release build only when all four environment variables are set: NOOK_RELEASE_KEYSTORE, NOOK_RELEASE_KEYSTORE_PASSWORD, NOOK_RELEASE_KEY_ALIAS and NOOK_RELEASE_KEY_PASSWORD.
2. **Fail closed.** Setting only some of them fails the build. The keystore path must be absolute and outside the repository.
3. **Unset means unsigned.** With none set, the release APK stays unsigned and cannot be installed. A build never falls back to the debug key.
4. **Signature schemes.** v2 and v3 signatures are on; v1 is off (minSdk 26).
5. **No secrets in files or output.** Nothing is read from a file in the repository, and nothing is printed.
6. **CI.** In CI the variables are injected from a secret store, for example AWS Secrets Manager.
7. **Configuration cache.** The values are read at configuration time, so they enter Gradle's configuration cache. As understood (not verified for Gradle 9.9.4), Gradle encrypts that cache with a key in the Gradle user home. Signing builds should therefore run with `--no-configuration-cache` or on ephemeral CI runners.
8. **End-to-end runs.** The E2E harness test-signs a temporary copy with the local debug keystore. The password comes by environment-variable name, and the copy is never distributed.

Consequences:
- Key custody, rotation and Play App Signing remain owner decisions for M11.
- Losing the keystore means losing the ability to update installed apps. The owner must back it up offline.

## ADR-053 — Unit-test coverage with JaCoCo (test-time only)
Status: Accepted (M3 hardening, 2026-12-21). Context: TEST_REPORT F7. TESTING_STRATEGY.md section 6 sets coverage targets, but nothing measured coverage.

Decision:
1. **Opt-in.** `./gradlew coverageReport -Pnook.coverage` turns on JaCoCo 0.8.16. Pure Kotlin modules use the Gradle JaCoCo plugin; Android modules use AGP's enableUnitTestCoverage on the debug unit tests.
2. **Summary.** The task writes build/reports/nook/coverage.md with line and branch coverage per module. Modules with no unit tests are listed as such, never as 0 %.
3. **Dependencies.** JaCoCo and its ASM dependency (org.ow2.asm 9.11.1) are pinned by SHA-256 in gradle/verification-metadata.xml.
   - They are resolved only when the property is given.
   - They are never on a shipped classpath, which checkForbiddenDependencies keeps checking.
   - License: EPL-2.0 for JaCoCo and BSD-3-Clause for ASM, as understood; a human must re-confirm before release, as in ADR-011.
4. **Parser.** The summary's XML parser refuses external DTDs and entities and uses secure processing (OWASP XXE prevention).
5. **Report, not gate.** The summary reports and does not fail the build. A coverage gate comes once the instrumented tests are measured too, because much of core:storage and core:crypto is tested on device.

Consequences:
- Unit-test-only figures understate the device-tested modules. Mutation testing is still not run (TEST_REPORT).

## ADR-054 — The end-to-end harness and the egress gate
Status: Accepted (M3 hardening, 2026-12-21; amended after the security review). Context: TEST_REPORT F6 and F8.
- **F6.** The recording-proxy egress test promised since M2 does not exist.
- **F8.** With INTERNET granted, EgressPolicy inside the MQTT transport is the only runtime control on destinations; any other library in the process could open sockets.
- **Why not a proxy.** A recording proxy fits HTTP, not MQTT over TLS straight to the brokers. It would also need a user CA, which network_security_config refuses on purpose.

Decision:
1. **The harness.** tools/e2e (Python, pinned requirements, never shipped) drives two emulators through installation, pairing, the negative cases, offline and unreachable-helper behaviour, and blocking, over the real brokers.
2. **The egress gate.** The gate starts right after the APK is installed, before the app's first launch, and runs to the end. A device-side loop reads /proc/net/tcp, tcp6, udp and udp6 about five times a second and keeps every endpoint owned by the app's UID (matched exactly).
   - **Allowed:** only the default brokers' (host, port) pairs. They are read from core/signaling's Brokers.kt, and each host must also be on config/egress/allowlist.txt.
   - **Fails on:** any other TCP destination or port (an unknown address is re-resolved before it counts), any listening socket, and any UDP socket (none is expected before M4's STUN).
   - **Fails closed:** if a /proc/net file cannot be read, the reader stops early, or a run that paired never saw a broker connection.
3. **Release gate.** A release build must pass the gate before it is distributed: `run.py --build release` with at least install, pair and logs. This replaces the recording-proxy plan in SECURITY_AND_THREAT_MODEL.md section 7, which is updated to match.
4. **Other checks.** The harness also checks:
   - no autofill session for the invitation field (ADR-050);
   - the app's log lines since install, across its UID: no IPv4, IPv6 or hardware address, secret, or transport line;
   - the exact permission set and that audio playback capture is refused;
   - accessibility labels and touch-target sizes.
5. **Secrets in memory.** Invitations and safety words stay in memory and are removed from any failure text. The QR image lives in a private temporary directory deleted at once. UI dumps go to shell-private storage, not shared storage.

Consequences:
- **Sampling.** A connection shorter than about 200 ms can be missed. Long-lived broker connections are always seen; EgressPolicy, the endpoint scan and the idle-traffic test remain the other layers.
- **DNS.** Android charges the resolver's sockets to the app's UID, so the gate sees DNS queries (UDP or TCP port 53, or 853 for DNS over TLS). It allows them only to the resolvers the device reports (`dumpsys connectivity`); DNS to any other address is a violation. It cannot see which names are looked up.
- **Stronger control later.** An unsampled per-UID firewall on a rooted test image is a possible later addition.
- **Emulators only for the QR step.** The harness needs emulators to read the QR, because FLAG_SECURE blanks device screenshots. Physical-phone runs remain manual (TEST_REPORT section 6).
- **Command lines.** `adb shell input text` puts the invitation on the device and host command lines during a run, which is acceptable on test devices only.

## ADR-055 — Platform hardening follow-ups: playback capture and early log silencing
Status: Accepted (M3 hardening, 2026-12-21). Context: TEST_REPORT F4 and F9.

Decision:
1. **No playback capture.** The manifest sets android:allowAudioPlaybackCapture="false", so other apps cannot record Nook's playback (future call audio, private media).
   - NookApplication also sets the same policy at runtime (AudioManager.setAllowedCapturePolicy(ALLOW_CAPTURE_BY_SYSTEM)), so system components such as Live Caption keep working.
   - checkReleaseManifestHardening and checkDebugManifestHardening fail without the manifest flag.
   - FoundationSmokeTest asserts the runtime policy on device, and tools/e2e checks the installed package's flags.
   - Whether calls in M4 should refuse even system capture (ALLOW_CAPTURE_BY_NONE on each player, which costs Live Caption) is an M4 decision.
2. **Logging off at process start.** NookApplication.attachBaseContext calls the public SignalingRuntime.install(), which runs before any content provider and before any Netty class can load.
   - It switches off the root java.util.logging logger (ADR-041, as amended for D3) and removes its handlers, so nothing is published even if a library later raises a logger's level.
   - It sets io.netty.leakDetection.level=disabled, so Netty's leak detector neither samples buffers nor reports.
   - The transport still installs it again, idempotently.
3. **Log check.** tools/e2e checks the app's log after a connection on both builds.

Consequences:
- A library that installs its own handler on its own logger could still log. The E2E log check is the detector for that.

## ADR-056 — Open-source repository, versioning and automated releases
Status: Accepted (2026-12-21; revised the same day after the security review: environment-scoped signing, separate signing job, verify before signing, separate local key). Context: the owner asked for Nook to be published as open source under PN-Projects, with the same versioning, CI/CD and release process as the organisation's TarangFX app. Until now, PRD and RISKS R17 assumed the owner builds and hands over a signed APK by hand, with no version scheme and no CI.

Decision:
1. **Repository and licence.** The repository is public at PN-Projects/Nook_android under GNU AGPL-3.0-or-later. AGPL is the organisation's choice; it also keeps network-service forks open. The specification in docs/ is published with the code: a design that relies on secrecy would be wrong anyway (Kerckhoffs's principle).
2. **Versions come from tags.** version.properties holds only the major line (`major=0` while pre-1.0). Every merge to `main` publishes the next version, computed from the latest `v*` tag:
   - patch + 1 by default;
   - minor + 1 with the `semver:minor` label;
   - no release for Dependabot or `skip-release` pull requests.
   The version code is 10000·major + 100·minor + patch, with minor and patch 0..99 and ASCII digits only. Local builds are `<major>.0.0-local`, version code 1 on line 0. The first release is 0.1.0 (code 100). tools/versioning/version.py implements the policy and self-tests it. CI's Version guard fails any build file that writes a literal version.
3. **Major releases are manual.** A pull request changes only version.properties. Then a maintainer (role admin or maintain) runs the Major release workflow and types the version to confirm.
4. **CI (required checks).** The required checks are: PR title (Conventional Commits), Version guard and Verify (`./gradlew verify`, which includes every module's unit tests). CI is deliberately lean, out of respect for GitHub's free Actions resources: one Gradle run per pull request, superseded runs cancelled, and monthly grouped Dependabot updates. Emulator tests and the two-emulator end-to-end harness run locally, not in CI. Workflows follow GitHub's "Security hardening for GitHub Actions":
   - `pull_request`, never `pull_request_target`;
   - read-only tokens by default, both in the workflows and in the repository setting;
   - actions pinned to full commit SHAs;
   - untrusted input passed only through env;
   - `persist-credentials: false`.
   gradle/actions stays on v5, the last MIT-licensed major; Dependabot ignores v6+, so v5's own security fixes must be watched by hand. Dependency downloads are retried once, but never after a dependency-verification failure.
5. **Release pipeline: three jobs, least privilege each.** Superseded by ADR-058 (one job, Gradle signs).
   - **build** has a read-only token and no secrets. It runs the full `verify` gate on the exact commit being released (so a ruleset bypass cannot skip `verify` as it is defined on `main`; the bypass does skip the Version guard, and a change merged through it can alter `verify` itself), with `-PnookOfficialBuild=true`, and produces the APK **unsigned**. It is a clean-room build: no shared Gradle cache, and dependency checksums are verified.
   - **sign** runs in the `release` GitHub Environment. It does not check out the repository, so no repository code, Gradle plugin or dependency runs while the key is present. Only the runner's SDK `zipalign` (with 16 KiB page alignment) and `apksigner` run, with v2 and v3 signatures; passwords are passed by environment-variable name. The key is decoded with umask 077 and deleted in an always() step. The job then checks the signature, that there is exactly one signer whose certificate equals the pin in `config/release/signing-cert-sha256.txt`, the package, the version code and the version name, and outputs the certificate's SHA-256.
   - **publish** is the only job with `contents: write` and never sees the key. It publishes `Nook-<v>-universal.apk`, `nook-update.txt` (ADR-057) and `SHA256SUMS.txt` as the latest release, and states the signing certificate's SHA-256 in the notes.
6. **Signing secrets.** The three values (NOOK_KEYSTORE_BASE64, NOOK_KEYSTORE_PASSWORD, NOOK_KEY_PASSWORD; the alias `nook` is not secret and is fixed in the workflow) are **environment secrets of `release`**, not repository secrets. That environment's deployment-branch policy admits `main` only. A workflow pushed on another branch, a pull request (same-repository or fork) or a `workflow_dispatch` from another branch cannot read them. The callers (release.yml, major-release.yml) use `secrets: inherit`, because a reusable workflow receives no secrets otherwise, environment secrets included, and those cannot be passed by name. The first release run failed closed without it. Repository and organisation Actions secrets are kept empty, and only the release job names any secret.
   - The organisation's default secret store is AWS Secrets Manager. It can replace these secrets through GitHub OIDC, with the IAM trust bound to `repo:PN-Projects/Nook_android:environment:release`, without changing Gradle. The owner chose GitHub environment secrets to match TarangFX and to avoid an AWS dependency in an open-source repository.
   - Required reviewers on the environment (a manual approval per release) are supported but not enabled, so that releases stay automatic. Enabling them is a recommended hardening once there is more than one maintainer.
   - tools/release/upload-signing-secrets.ps1 creates the official key once in %USERPROFILE%\.nook-signing\release: RSA-4096, PKCS#12, with a random password kept only under Windows DPAPI and the folder ACL restricted to the owner's SID. It uploads the secrets through `gh` on stdin, then guides the owner to back the key up offline (file plus password manager) and **remove the workstation copy**.
   - Local builds (tools/release/build-release.ps1) use a separate local key and can never produce an APK that official installs accept as an update.
7. **Rulesets and settings.**
   - "Protect main":
     - no deletion and no force-push;
     - linear history;
     - pull requests with 1 approving code-owner review;
     - stale approvals dismissed;
     - last-push approval;
     - resolved threads;
     - squash only;
     - every required check, strict.
     Organisation and repository admins may bypass only through a pull request; a bypass skips the review and the required checks. The bypass exists so that a lone maintainer can merge: GitHub does not let authors approve their own pull requests.
   - "Immutable release tags": `refs/tags/v*` cannot be updated, deleted or force-pushed, with no bypass list. Immutable releases are enabled, so published assets cannot be replaced.
   - Repository settings: Actions' default token is read-only and cannot approve pull requests; secret scanning with push protection; Dependabot security updates; squash merge only; branches deleted on merge; private vulnerability reporting; only GitHub-owned actions plus `gradle/actions/*` may run, and every action must be pinned to a full commit SHA.

Consequences:
- Releases are public. The first merge to `main` publishes v0.1.0 to anyone. The README, written for end users, states plainly that Nook is early, lists what works today and says it has not been audited. Maintainer material (versioning, pipeline, branch protection, updater internals) is in docs/RELEASING.md.
- **Residual risk: maintainers.** The integrity of every installed copy rests on:
  - the GitHub account security of the maintainers (2FA);
  - who can merge to `main`;
  - custody of the offline key backup.
  An admin bypass skips the review and the three required checks. The release pipeline still re-runs `verify` as it is defined on `main`, but not the Version guard, and a change merged through the bypass can alter `verify` itself. The release certificate is pinned in `config/release/signing-cert-sha256.txt`: the signing job refuses any certificate other than the one committed there on `main`, and CI and the release build require SECURITY.md to show the same value on an exact line. A compromised admin account can still merge a malicious change and have it signed. Environment reviewers and a second maintainer reduce this; a reproducible build and an external audit (SECURITY section 14) remain planned.
- **Residual risk: tags.** Creating `v*` tags is not restricted, because the release workflow creates them with the workflow token. Anyone with write access can therefore push a bogus tag, and protected tags cannot be deleted. That would disturb version planning (a denial of service), but it cannot produce a signed APK. Write access is limited to the organisation's admins.
- A Dependabot Gradle pull request fails Verify until a maintainer regenerates and reviews gradle/verification-metadata.xml. That is intended.
- Supersedes PRD's "owner sideloads a signed APK" assumption and RISKS R17's mitigation (both updated).

## ADR-058 — Simpler release pipeline: one job, Gradle signs
Status: Accepted (2026-12-22). Supersedes ADR-056 item 5. Context: the three-job pipeline (unsigned build, a sign job that ran only zipalign and apksigner, a publish job) failed twice on its first release: the reusable workflow got no environment secrets, then the sign job used the runner's newest build-tools (37.0.0), whose output did not match the signer check. The owner asked for a simple pipeline that signs every release with the key stored in GitHub secrets, after a local signed build proved the key works.

Decision:
1. **One job** in the `release` environment: decode the key from the environment's secrets (umask 077, runner temp dir), run `verify` with `-PnookOfficialBuild=true` while Gradle signs through the existing NOOK_RELEASE_* variables (ADR-052), delete the key in an always() step, check that the signer equals the pin, then publish the APK, `nook-update.txt` and `SHA256SUMS.txt` with `contents: write`.
2. **Unchanged:** the signing secrets stay environment secrets of `release` (main only); repository and organisation secrets stay empty; the signer pin, `persist-credentials: false`, SHA-pinned actions, no shared Gradle cache and verified dependency checksums. The signer check uses build-tools 36.1.0, not the runner's newest.
3. **Local parity:** `tools/release/build-release.ps1 -Version X.Y.Z -Official` builds the same signed official APK locally and checks the pin. It needs the official key restored from the offline backup (removed again afterwards), writes the APK outside OneDrive (%LOCALAPPDATA%\Nook\release) and deletes it if the check fails. Such an APK can update official installs, so it is not shared.
4. **Gradle in the release job** runs with `--no-daemon --no-configuration-cache`, so the signing passwords are neither written to the configuration cache nor kept by a daemon that outlives the step.

Consequences (weakened controls, accepted by the owner):
- The release key is present while Gradle, its plugins and dependencies run. A compromised build dependency could read it. Mitigated by verified dependency checksums and a clean-room build, but not removed.
- The job that holds the key also holds the `contents: write` token, so the same compromise could create a release. The pin check and the devices' signer check still stop an APK signed by any other key.
- To restore the stronger design, split signing back into a job that checks out no code (ADR-056 item 5).

## ADR-057 — In-app updates from GitHub Releases
Status: Accepted (2026-12-21; revised the same day after the security review: exact hosts with runtime egress authorisation, overall deadlines, a first-run notice, signer-mismatch handling, network tests and a fuzz target). Context: sideloaded copies never learn about fixes (RISKS R17), and security fixes matter most for a private app. TarangFX checks GitHub for a newer release and installs it with the person's confirmation. Nook has an egress allowlist (SECURITY section 7), a ban on HTTP clients outside reviewed code (ADR-033) and no third-party services (CLAUDE.md rule 11), so an updater needs its own decision.

Decision:
1. **Module.** core:update has a public AppUpdates interface (a state machine) and is built by AppUpdatesFactory from the app's DI module. It has no Hilt and imports no feature. The UI is a card in the main window, so it follows the main window's screenshot policy (ADR-059); it appears only after unlock and never as a notification. Settings shows the version, the auto-check toggle, the privacy copy and "Check now".
2. **Official builds only.** The updater is on only when the release pipeline builds with `-PnookOfficialBuild=true`. Debug, local and fork builds get DisabledAppUpdates and never make a request. A fork that renames nook.releasesRepo gets its own channel.
3. **What is contacted.** The app makes one HTTPS GET to `https://github.com/PN-Projects/Nook_android/releases/latest/download/nook-update.txt`, and downloads the APK only when the person taps Update.
   - No GitHub API: no JSON, no rate-limited calls and no token.
   - The platform HttpsURLConnection is the client, so there is no new dependency. Only two files are exempt from the networking rules in config/forbidden-apis.txt: HttpsFetcher.kt (the client) and UpdateRules.kt (java.net.URI).
   - Redirects are followed by hand, at most 5. Every hop must be HTTPS on the default port with no userinfo.
   - Hosts must be **exactly** one of `github.com`, `release-assets.githubusercontent.com` or `objects.githubusercontent.com`. Suffixes are not accepted, so user-content hosts are refused.
   - Every hop is also authorised by the runtime EgressPolicy under the new purpose `Update`. Its entries exist only in official builds.
   - If GitHub moves release assets to another host, checks fail closed until a release adds it. People can still update by hand from the releases page.
   - Bounds:
     - The manifest is at most 16 KiB.
     - The APK must be exactly the manifest's size, at most 256 MiB, and must fit in the free space before the download starts.
     - Timeouts are 15 s to connect and 30 s per read.
     - The overall deadline is 60 s for the manifest. For the APK it is 120 s plus the size at 16 KiB/s, capped at a day.
     - There is no cache. Cancellation or a deadline disconnects the live connection, including a hop opened afterwards.
   - **What GitHub learns.** The request sends no cookies or identifiers beyond the User-Agent `Nook-Android/<version>`. GitHub (Microsoft) therefore learns, at most once a day while automatic checks are on: the IP address, the time of the check and the app version. An IP address can identify a household or approximate location.
   - **First-run notice.** No automatic request is made until the person has seen a one-time notice saying this. The notice offers "Keep daily checks on" or "Turn them off". Changing the switch in Settings counts as seeing it.
   - Automatic checks default to on, because security fixes matter more than this signal. "Check now" always works.
4. **Manifest.** `nook-update/1` is a line format: format, version, `apk=<abi> <file> <size> <sha256>` and up to 8 notes.
   - Parsing is total (UpdateManifestParser), mirrored by tools/release/make_manifest.py `check`. It is covered by property tests and a mutation fuzz target (UpdateManifestFuzzTest, `-Pnook.fuzzSeconds`).
   - Notes are dropped when they contain control, format (bidirectional, zero-width, BOM, tag), separator, surrogate or private-use characters, in both implementations.
5. **Verification before install.** Each step fails closed.
   - The download must have the exact size and SHA-256 from the manifest. The digest is compared in constant time.
   - The package name must match the installed one, and the version code must equal the manifest's.
   - The APK must be signed, and its signers must include every current signer of the installed app. That accepts a key rotation through the v3 lineage and refuses anything else.
   - A file verified earlier in the process is hashed again before reuse.
   - Any exception from parsing the archive fails verification.
   - PackageInstaller then enforces the signature again.
6. **A signer mismatch is a security event.** The card says the update was refused and must not be installed by hand, warns against uninstalling Nook (which would delete the pairing and history), points to private reporting, and does not offer the release page.
7. **Install.** The app uses a PackageInstaller session with REQUEST_INSTALL_PACKAGES, which joins the permission allowlist. USER_ACTION_REQUIRED is set on API 31+, so the person always confirms on the system screen.
   - The status receiver is not exported and is reached by an explicit PendingIntent.
   - The confirmation intent is accepted only with the installer's confirm action, and URI-grant flags are cleared.
   - Downloads live in noBackupFilesDir/updates, are resumed with Range and are deleted after install or when stale.
   - An update APK contains no user data, so it is not covered by INTIMATE_MEDIA_PROTECTION.
8. **Egress allowlist.** The three exact hosts join config/egress/allowlist.txt for this purpose only. SECURITY section 7 records the exception.

Consequences:
- A new network party, GitHub (Microsoft), sees the IP address, timing and version of Nook installs that check for updates. It sees nothing about the partner or content. This is stated in the first-run notice, Settings and the README.
- The update channel's security rests on ADR-056: who can merge to `main`, the `release` environment and the custody of the key.
  - A stolen key file alone cannot reach installed copies through this channel, because publishing also needs a release.
  - The manifest is authenticated only by TLS to github.com. Someone who can publish releases could also freeze updates, for example with a "latest" release that has no manifest.
  - A signed manifest with an expiry is planned future work.
- **Not yet covered by tests.**
  - The E2E egress gate runs debug and test-signed release builds, where the updater is off. An official-flag build is not yet covered. Adding it (the gate must allow the release hosts for the Update purpose) is planned work.
  - The install confirmation actions are taken from AOSP (`CONFIRM_INSTALL`, and `CONFIRM_PERMISSIONS` on older releases). They are not yet verified on every Android version from 8 to 16.
- REQUEST_INSTALL_PACKAGES is declared in every variant, including builds whose updater is off. It is a special-access permission that the person must grant in system settings, so it does nothing until granted.
- M4's STUN, TURN and region downloads are unchanged. This exception does not widen them.

## ADR-059 — Screenshots are the person's choice; protected content is always secure
Status: Accepted (2026-12-22). Supersedes the "every screen is private" reading of FR-SEC-2 (SecureWindow, M0). Context: the owner asked that Nook stop blocking screenshots everywhere: each person decides in Settings whether screenshots and screen recording are allowed, view-once media is always blocked, and the sender of any photo or video can choose to block screenshots of it.

Decision:
1. **Per-phone setting.** Settings > Privacy has "Allow screenshots and screen recording", **on by default** (owner's choice). It is stored as one boolean in an app-private SharedPreferences file (`nook_privacy`), like the updater's settings: not personal, never backed up, deleted by wipe. Until it is read at startup the policy is "blocked", so no frame is capturable before the choice is known.
2. **Always protected, whatever the setting:** view-once media; media whose sender turned on "Protect from screenshots" (FR-MEDIA-19; a capture-protected flag in Message and AttachmentOffer, PROTOCOL.md section 6, implemented with M6); Intimacy Mode (INTIMACY_MODE.md); Private call; screens that show a secret (the pairing invitation and every NookSecretTextField). These hold a `ScreenCapture.protect()` handle (`ProtectFromCapture()` in Compose) while on screen.
3. **Unchanged:** content-capture, autofill and assistant exclusion on every window; recents screenshots disabled on Android 13+; FR-MEDIA-11 screenshot and recording detection notices.
4. **Implementation:** `core:designsystem` `ScreenCapture` (O(1) policy: blocked = not allowed or any protection open) drives `SecureWindow.setCaptureBlocked`; dialogs use `SecureFlagPolicy.Inherit`.

Consequences (weakened control, accepted by the owner):
- With the default, ordinary chat, call and vault screens can be captured by the phone's owner, by screen-recording apps the owner allowed, and below Android 13 they appear in the recents thumbnail. A person who wants the old behaviour turns the setting off.
- Sender protection is enforced by the receiver's app. A modified app, a rooted phone or another camera can still capture the item; the send screen says so (honest claims, CLAUDE.md rule 20).

## ADR-060 — Peer session: signed-DH application handshake, framed channels and the session state machine

Status: accepted (M4).

Context:
- SECURITY_AND_THREAT_MODEL.md section 4.3 and PROTOCOL.md section 3 required an application handshake on the control channel, authenticated by the identity keys, without fixing its exact shape.
- DTLS alone authenticates only the certificate fingerprint that the signed signaling carried.
- M4 needs a precise, testable design.

Decision:
1. **Handshake.** A three-message signed Diffie-Hellman handshake in the SIGMA style (Krawczyk, "SIGMA: the 'SIGn-and-MAc' approach to authenticated Diffie-Hellman", CRYPTO 2003), with signatures over the full transcript. The layout is PROTOCOL.md section 3.1.
   - The transcript binds the protocol version, the signaling session nonce, both DTLS fingerprints, both identities and every ephemeral value.
   - The master secret mixes the ephemeral-ephemeral agreement (forward secrecy), both ephemeral-static agreements and the pairing relationship secret. A session therefore needs the identity keys and the pairing secret together.
   - The final transcript TH2 also covers the responder's major and minor version, so neither version byte can be changed in transit.
   - Known-answer vectors are frozen in the tests and reproduced by an independent Python implementation (tools/vectors/session_m4.py).
2. **Mutual key confirmation.** Each side's first sealed frame is Ready. A side is Connected only after opening the partner's Ready. Signatures prove identity; Ready proves that both sides derived the same keys.
   - Media is gated on confirmation. Before it, the microphone and camera tracks are disabled, the camera does not capture, and received media is not played.
   - A DTLS failure after ICE connected is treated as a certificate mismatch (CRYPTO_FINGERPRINT_MISMATCH, security notice). The native library does not report the cause, so this is a heuristic.
   - A first version confirmed only from the responder. The two-phone test showed that a responder with a different relationship secret then reached Connected. Confirmation is now mutual, and the test covers this case.
3. **Frames.** A 12-byte header (version and kind, flags, 64-bit counter, length).
   - XChaCha20-Poly1305 with a random 24-byte nonce, under per-channel, per-direction keys.
   - The channel id and the header are authenticated as associated data.
   - Replay protection is a strict next counter on ordered reliable channels and a 64-entry window elsewhere.
   - The fixed channel ids and maximum sizes are in PROTOCOL.md section 4.
4. **Session state machine (core:rtc PeerSessionManager).**
   - One serial loop reads three bounded queues in priority order: person commands (64), timers (32), then signaling and engine events (1,024).
   - Outgoing signaling has its own bounded queue (64), drained by a separate sender, so a slow broker never blocks the loop or a hang-up.
   - An overflow fails the attempt with PLATFORM_RESOURCE_EXHAUSTED instead of losing events silently.
   - Timers and rings carry generations, so a stale timeout never ends a newer attempt.
   - Every transition is logged, without addresses or content.
   - Consent: a session needs a Hello from both phones under one nonce, or an Offer signed under the nonce this phone called with (implicit join). An Offer under any other nonce is ignored.
   - Glare: the lower identity fingerprint offers. Both phones use the same timestamp rule for a partner Hello under another nonce (PROTOCOL.md section 3):
     - within 30 seconds of this phone's attempt: glare;
     - later: the partner called back, so this call ends quietly and theirs rings;
     - earlier: a Hello withheld from an abandoned call, ignored.
     The rule was symmetric after the third review: before that, an offerer and an answerer could reach different verdicts and deadlock.
   - The offerer never changes its nonce. The answerer re-points to the nonce of the first Offer it receives, among nonces it already owns. A Bye for an adopted nonce before any connection returns the answerer to its own call (third protocol review, M1).
   - When the offerer's Offer outran its Hello, the answerer drops it. The offerer re-sends the Offer and its candidates every 2 seconds after the answerer's adopting Hello, while unanswered, at most 3 times, and only before confirmation. An earlier design let the answerer adopt the nonce of an Offer that arrived first. Review found that a withheld Offer could then hijack a later call, so that design was removed.
   - The Hello counter baseline is forgotten after 5 quiet minutes, which is longer than signaling freshness plus skew.
   - Reconnect back-off uses equal jitter: a uniform draw between half the base and the full base. It differs from the full jitter in ENGINEERING_STANDARDS.md 2.5 on purpose, because a floor stops a restart from firing again at once after a failure.
   - One outage counts as one recovery cycle. A transport Failed that follows the Degraded grace, or that happens while a restart is in flight, does not count twice.
   - The loop runs on a single-threaded view of the caller's dispatcher. Ending the owning scope still releases the connection and zeroes the keys (a non-cancellable cleanup).
   - Teardown zeroes secrets first (handshake, session cipher, identity keys, relationship secret), then closes native objects. Each native step is isolated, so a throwing dispose cannot leave keys in memory.
   - The attempt's identity keys and relationship secret are zeroed as soon as the session is established. They are not needed again.
   - The ICE configuration is an Outcome. Unreadable settings, or relay-only without a usable TLS TURN server, fail the attempt before any connection is opened, so relay-only never quietly becomes direct.
   - The person's mute, camera and Cover choices outlive a call. The camera starts off: the person turns it on.
   - Extra remote tracks are disabled. Closing a connection releases the microphone and camera, and the native library's logging is switched off (it can print addresses).
   - Calls are gated by the trust policy (PartnerCapability.Calls): an unverified partner never rings this phone.
   - Stale signals: Hellos are processed in signaling-counter order, and the last 16 ended nonces are remembered.
   - A new Hello during a confirmed call is resolved with a sealed Ping/Pong probe, never by tearing the call down at once.
   - Failure is reported to the partner with Bye (Failure) or Bye (Incompatible). Version mismatches are not security events.
   - The session layer is stated in PROTOCOL.md section 3.
   - Every signaling and handshake failure fails closed with a typed code. Security failures are flagged for a visible notice and are never retried silently.
   - An unexpected exception fails only the current attempt (PLATFORM_INTERNAL); the loop keeps running. A signaling port that throws fails the attempt, not the manager.
   - **Poison inputs.** ENGINEERING_STANDARDS.md 2.9 allows a threshold of malformed messages before closing. Sealed session channels are stricter: the first frame that fails authentication, replay or decoding ends the session. Inside an authenticated channel a malformed frame means a bug or tampering, never ordinary noise. Signaling envelopes keep the threshold model of ADR-040.
5. **SDP fingerprint rule.** Every `a=fingerprint:` line must be sha-256 and identical, and equal to the signed fingerprint. A description naming two certificates is refused.
6. **WebRTC engine.** RtcEngine and RtcConnection abstract the native library (stream-webrtc-android, ADR-011), so the state machine is tested in-process against a fake.

Consequences:
- Two phones on mismatched builds, or with different pairing secrets, cannot connect. The failure is shown, not hidden.
- A broker or TURN relay that tampers with signaling or frames causes a visible failure, never a silent downgrade.
- The handshake adds one round trip after the data channels open, typically tens of milliseconds.
- **Foreground-only listening (v1.0).** Room signaling runs only while Nook is in the foreground and unlocked with a verified partner, or while a call is active. A phone whose app is closed does not ring; that needs the Companion Link in a later milestone. The alternative, a permanently subscribed background service, was rejected for M4: more broker traffic and a persistent notification, before the battery and privacy design of the Companion Link exists.
- **Known limitations** (listed in PROTOCOL.md section 3):
  - A delayed restart answer can be taken for the next generation's answer.
  - When the control buffer is full, Media, Ping and Pong are skipped (stale indicators; a probe can fail).
  - The sealed Hangup can be lost when the channel closes, and the signaling Bye covers it.
  - A hang-up waits for an in-flight engine call (at most 10 seconds).
  - A probe during an outage can end a recoverable call.
  - Flush timers are not checked against a generation. This is harmless: an early flush only sends a batch sooner.
  - Bulk priority is enforced from M5.
  - A network-caused DTLS failure after ICE connected is shown as a security notice (a false positive by design).
  - With partner clocks more than 30 seconds apart, glare is not recognised and the attempt times out.
- **Deferred:** replays on lossy channels (overlay, location) currently end the session like every other replay. Whether to drop them instead is decided when those channels carry traffic.
- **Not yet verified:** the handshake and state machine are tested with known-answer, property, tamper and two-peer in-process tests, including every finding of the M4 protocol and security reviews. Calls between two physical phones on real networks (NAT types, TURN) still need manual verification, as TESTING_STRATEGY.md section 7 describes.

## ADR-061 — Call wiring: room connection lifetime, TURN settings and the call foreground service

Status: accepted (M4).

Context:
- M4 connects the peer session (ADR-060) to the app.
- Several choices affect privacy and key lifetime: when the room listens, how long keys stay in memory, where TURN credentials live, and what the call notification shows.

Decision:
1. **Room connection (feature:call CallCoordinator).** It owns the one PeerSessionManager.
   - Room signaling listens only while storage is unlocked, the partner is verified and Nook is in the foreground, or while a call is active.
   - Each listening period has its own unlock of the identity keys and a copy of the relationship secret. Both are zeroed when listening stops.
   - Each call attempt gets another fresh unlock, which the session manager owns and zeroes.
   - Start and stop run under one mutex.
   - If the partner stops being verified, the active call is hung up.
2. **App lock ends a call.** Locking forgets the partner's trust state, and the room connection then hangs up the call, stops listening and zeroes its keys. "Lock zeroes keys" (SECURITY_AND_THREAT_MODEL.md section 4.5) therefore has no call exception. The foreground service keeps a call alive while Nook is in the background and unlocked, for example while the person uses another app within the lock delay.
   - An earlier draft let a call outlive the lock. The security review found the code already hangs up, and the safer behaviour was kept. Keeping calls across a lock is a product decision for later: it would need its own key-lifetime design.
3. **TURN settings.**
   - The person types the TURN address, username and password in Settings → Connection.
   - They are stored only in the encrypted database (SQLCipher, ADR-008) and never in preferences, the APK, logs or diagnostics. TurnServer and TurnUri redact themselves in toString.
   - The URI parser is total and bounded. A TURN host is added to the egress allowlist only when the person saves it, with purpose Turn.
   - Only `turns:` (TLS) is accepted, and IceConfigs drops any other TURN entry as defence in depth. Plain `turn:` sends the user name, realm and an integrity tag keyed by MD5(user:realm:password) in clear (RFC 8489 section 9.2), so anyone on the path could guess the password offline. It would also break "no cleartext traffic" (CLAUDE.md rule 1). Every TURN server, plain or TLS, sees both phones' addresses; relayed media stays DTLS-SRTP and session-sealed end to end.
   - The TURN rows are written in one upsert and removed in one statement, so a crash never pairs an old credential with a new host.
   - Not verified: how libwebrtc validates `turns:` certificates (bundled roots or the platform store) and whether it follows a TURN ALTERNATE-SERVER redirect. Both need a check against the pinned revision before release.
   - Relay-only mode can be switched on only while a TURN server is set. It hides this phone's address from the partner's network path, at some cost in latency.
4. **Public STUN.** Cloudflare, Google and Nextcloud STUN endpoints are on the egress allowlist with purpose Stun. They see only the phone's public address, not who it calls. Relay-only mode stops STUN use.
5. **Foreground service.** While a call is active, a foreground service of type microphone (plus camera, only when the camera is permitted) keeps the call alive in the background.
   - Its notification is low importance and uses VISIBILITY_SECRET on the lock screen. Its text is neutral ("Call in progress") with no partner name and no content.
   - The service starts and stops with the coordinator's call state. It holds no keys.
   - POST_NOTIFICATIONS is not requested. On Android 13 and later the notification then shows only in the Task Manager, without the End action. The system microphone and camera indicators still show, and the call screen ends the call.
   - The room policy is one pure function (RoomPolicy): listen only when unlocked, verified, and in the foreground or in a call; end a call at once on lock or loss of verification. A fault while applying it stops listening and hangs up (fail closed).
6. **Permissions and camera.** RECORD_AUDIO and CAMERA are requested when the person first calls or joins, never at install. Every call starts with the camera off, and the person turns it on.
   - Without the CAMERA permission the engine opens no capturer (PermittedEngine). The phone then sends no video, but can still see the partner's.
   - MODIFY_AUDIO_SETTINGS is used for the speakerphone.
7. **Video surfaces.** The call's SurfaceViews are marked secure themselves (setSecure), because a SurfaceView has its own surface that the window's FLAG_SECURE may not cover on every API level (INTIMATE_MEDIA_PROTECTION.md). The call video follows the screenshot choice of ADR-059 like every other screen: its surfaces are secure when the person has turned screenshots off or protected content is open, and a change of choice recreates them, because a SurfaceView's secure flag only takes effect before it is attached.

Consequences:
- A phone whose app is closed does not ring until the Companion Link exists (ADR-060).
- STUN providers learn that a phone ran Nook-style ICE at a given time. Relay-only mode with a person's own TURN server removes that, at the cost of latency.
- Not yet verified on two physical phones: real NATs, TURN relays and background behaviour on OEM builds.
- The CVE status of the libwebrtc revision in stream-webrtc-android 1.3.10 is not verified. libwebrtc's STUN, DTLS, SDP and RTP parsers are reachable by the partner and, for STUN, by anyone on the network. A human must check the revision against the Chrome release security notes before each release.
- The session log stores either an ErrorCode stable id or a CallEnd ordinal in one column. A later migration should split the two.

## ADR-062 — Post-quantum calls: hybrid ML-KEM handshake and mandatory media frame encryption

Status: Accepted (2026-12-23). Supersedes ADR-027 for calls. Updates ADR-060 (the handshake is now version 2) and ADR-029 (BouncyCastle also provides ML-KEM).

**Context.** The owner made calls the top security priority: partners share their most intimate moments over voice and video, and the calls must stay private against future quantum computers.

In M4 the gap was this:
- Nook's own session keys protected the data channels, and they already mixed in the out-of-band pairing secret.
- Call audio and video, however, were protected only by WebRTC's DTLS-SRTP, whose key exchange is classical elliptic-curve Diffie-Hellman.
- Someone who records a call today ("harvest now, decrypt later") could decrypt it once a cryptographically relevant quantum computer exists.

The same applied to the session handshake's own X25519 exchange, if the pairing secret were also ever exposed.

**Decision.**
1. **Hybrid handshake, version 2.** The application handshake adds an ephemeral ML-KEM-768 exchange (NIST FIPS 203, security category 3).
   - The initiator sends an encapsulation key in Init, and the responder sends the ciphertext in Response.
   - The ML-KEM shared secret joins the three X25519 results and the relationship secret in the master-secret input.
   - Digests of the ML-KEM key and ciphertext are part of TH, so both identity signatures cover them.
   - The transcript, handshake, signature, ML-KEM digest and media-key labels are `nook/v2/...`, so nothing signed under v1 can be confused with v2. The key-expansion labels (`key/initiator`, `key/responder`, `channel-key`) keep their `nook/v1` names; that is safe because their input, the master secret, only exists under v2.
   - Combining the classical and post-quantum secrets in one KDF input under a transcript salt is the pattern of Signal's PQXDH (Signal, "The PQXDH Key Agreement Protocol", 2023). The session stays secret while either X25519 or ML-KEM holds.
   - Layout: PROTOCOL.md section 3.1.
2. **No downgrade.** The handshake carries its own major version (2), separate from the protocol version that pairing and signaling use.
   - A v1 peer is told to update (PEER_INCOMPATIBLE_VERSION). There is no fallback, so an attacker cannot strip ML-KEM by claiming to be an older app.
   - Both phones must run a build with this ADR before they can call. That is accepted: Nook has two users, and updates are offered in the app.
3. **ML-KEM implementation.** BouncyCastle 1.87's lightweight API (org.bouncycastle.crypto.kems), which is already an allow-listed dependency. Its pure-Java code keeps the ADR-029 property of no native crypto in Nook's own code.
   - Nook adds the FIPS 203 section 7.2 encapsulation key check itself before every encapsulation.
   - Ephemeral private keys exist only as their 64-byte seed and are zeroed as soon as the keys are derived.
   - Verified against NIST's ACVP vectors (vsId 42, FIPS203): key generation, encapsulation, decapsulation including implicit rejection, and the key check.
   - BouncyCastle's ML-KEM is not a FIPS 140-3 validated module. That would matter for certification, not for this threat model.
4. **Mandatory media frame encryption.** Every audio and video frame is encrypted end to end with libwebrtc's FrameCryptor (AES-GCM). Each direction uses a media key derived from the hybrid session, so the keys are fresh per call and never shared between directions (PROTOCOL.md section 3.2). This sits on top of DTLS-SRTP, which stays.
   - Keys go in before the handshake's last message leaves, so a phone that cannot encrypt its frames never lets the partner count the session as established. A call whose keys cannot be installed does not connect.
   - The library reports a cryptor's state when it *changes*, not per frame (both M4Q reviews; confirmed on the emulator by FrameEncryptionLoopbackTest), so Nook never counts failing frames. Instead the session puts deadlines on the partner's media: no partner frame authenticated within 15 seconds of connecting, or partner frames failing for 5 seconds with a working path, followed by a 2-second inbound packet count, ends the call as a security event (CRYPTO_MEDIA_PROTECTION_FAILED) when packets arrive and none authenticate. A partner who sends nothing is not an attack: the call continues without the claim. More than 8 passing-to-failing turns in a call (forged frames interleaved with real ones) also end it. Failing frames are dropped by the cryptor, never played.
   - Accepted residuals (M4Q re-reviews): a receiving stream whose last frame failed and which then stops keeps counting as failing, so a call could end wrongly in that rare case; and a stream that was already failing before the keys were installed and keeps failing, with no new state, is masked by a good stream. Neither plays anything unauthenticated; both only affect detection.
   - A frame that this phone cannot encrypt also ends the call that way.
5. **Living with the library's FrameCryptor (stream-webrtc-android 1.3.10).** It is built from GetStream/webrtc tag m125.4, which is libwebrtc M125 with LiveKit's FrameCryptor patches. These findings come from reading that source; they were not confirmed against the shipped binary.
   - Disabled cryptors pass frames in the clear. Nook enables every cryptor the moment it is created and never disables one: on hang-up the peer connection is disposed first, while every cryptor is still enabled, then the cryptors and the key provider.
   - What an enabled cryptor without a key does is not relied on, and neither is the "discard when not ready" option (not copied by that build's options copy constructor). The key provider starts with random placeholder keys that only this phone ever holds, so a frame sent before the session's keys arrive is encrypted under a key nobody has.
   - Creating a cryptor for a sender without a track crashes the library (null dereference, found by FrameEncryptionLoopbackTest: an audio-only call's receive-only video slot). Senders without a track get no cryptor; they send nothing, and attaching a track to an existing sender is a forbidden API, so they stay silent for the whole call. Transceivers created by the partner's description are protected right after it is applied, before any of their frames can flow.
   - Cryptors are created outside any lock that WebRTC's threads take, and the state observer takes only a short Kotlin lock, so the library cannot deadlock against Nook's code.
   - Frames ending in configured "magic bytes" skip decryption. Nook passes an empty value, which turns the path off, and never sets a SIF trailer.
   - The key ratchet on failure can make the receiver run key derivations. Nook sets the window to 0, so failed frames are dropped.
   - The build logs raw and derived keys at INFO level. Nook keeps native logging off (ADR-061); enabling it, and the library's key export, ratchet and shared-key calls, are forbidden APIs.
   - H.264 frames can fail to decrypt because of an escaping bug, and their parameter sets stay in the clear. Nook leaves H.264 out of video negotiation, and refuses any local or remote description whose video section still offers it, so the call fails closed rather than run with H.264.
   - The raw keys and the derived AES keys live in native memory until the peer connection and factory are disposed, and are not zeroed when freed. Nook zeroes its own copies at once.
   - The key is turned into **AES-128** with PBKDF2-SHA256. AES-128 is in NIST's post-quantum security category 1 (NIST, "Submission Requirements and Evaluation Criteria for the Post-Quantum Cryptography Standardization Process", 2016): Grover's algorithm does not make it practical to break.
6. **Honest wording.** The call screen says "Post-quantum encrypted" only while the partner's frames are passing authenticated decryption under the call's keys, so the claim about incoming media is observed on the phone, not assumed; this phone's outgoing frames are encrypted by construction. No copy says "unhackable" or compares Nook with a named product (CLAUDE.md rule 20).
7. **Less metadata on the path.** Under the frame encryption, DTLS-SRTP prefers AES-GCM suites (the library cannot remove AES-CM; two Nook phones negotiate GCM), and RTP header extensions are encrypted (RFC 6904; the instrumented test checks both descriptions), so the per-packet audio level (RFC 6464, whose section 5 warns about exactly this) is not visible. Each phone asks for constant-bitrate Opus (RFC 7587 "cbr") and applies it to the partner's description too, because the sizes of variable-bitrate encrypted speech packets can reveal spoken phrases (Wright et al., IEEE S&P 2008; White et al., IEEE S&P 2011).
8. **Calls end after 12 hours.** The library builds frame IVs from the SSRC, the RTP timestamp and a counter; the 90 kHz video timestamp wraps after about 13.3 hours, after which an IV could repeat under the same key, which would break AES-GCM. A call therefore ends at 12 hours with a calm notice, and the next call has fresh keys. Rekeying in place is future work.

**Consequences.**
- **Harvest now, decrypt later:** a recording of a call's packets reveals no audio, video or data content unless the attacker breaks both X25519 and ML-KEM-768, plus the out-of-band pairing secret for the data channels. Packet timing and video frame sizes remain visible, as for any real-time call.
- **Not protected:**
  - a compromised phone;
  - a partner who records the screen (ADR-059 limits capture, but cannot stop another camera);
  - metadata that STUN, brokers or a relay can see, such as timing, sizes and addresses;
  - a quantum attacker who forges Ed25519 signatures during a live call. That is an active attack, not "record now", and out of scope until post-quantum signatures are adopted.
- **Media encryption gaps:**
  - The media layer is AES-128, not AES-256. Getting AES-256 means replacing the library's FrameCryptor with Nook's own native encryptor, which is a larger change with its own native attack surface. It is tracked for a later milestone.
  - The codec header bytes (at most 10 per frame for VP8) are authenticated but not encrypted. They reveal frame type and size class, not content.
- **Library risk:** a malformed frame from the authenticated peer can make the 1.3.10 receiver read out of bounds. Upstream fixed this in livekit/libwebrtc PR #324 (November 2026). Only the partner, or someone who has broken DTLS, can send such frames. A human must recheck for a stream-webrtc-android release that carries the fix.
- **Pairing is still classical:** the pairing exchange stays X25519, but it also mixes in the invitation's out-of-band secret. A recorded pairing is safe unless the invitation was captured as well. A hybrid pairing handshake (FR-E2E-4) remains open.
- **Cost:** the handshake carries about 2.3 KB more. Each call spends well under a millisecond on ML-KEM and four PBKDF2 key setups in the library (two placeholders at setup, two session keys; tens of milliseconds each), and constant-bitrate audio spends a little more bandwidth in silence. AES-GCM on frames uses ARMv8 AES instructions where present. This must still be measured on real phones (CALL_QUALITY.md).


## ADR-063 — Call quality: adaptation, privacy-preserving audio profiles and the Quality Lab

Status: Accepted (2026-12-23). Implements M4A (CALL_QUALITY.md sections 3 to 6). Deviates from CALL_QUALITY.md section 3.2 (Data Saver DTX) and section 5 (probe burst); extends ADR-051 (network callback) and ADR-062 (media rules).

**Context.** M4 calls used fixed sender settings plus a "low data" switch. CALL_QUALITY.md asks for:
- adaptation with hysteresis;
- audio profiles and a video ladder with presets;
- codec choice by hardware capability;
- handover without dropping the call;
- heat and battery awareness;
- a local Quality Lab.

All of this must happen without weakening ADR-062's media protections or sending anything new about the person.

**Decision.**
1. **Adaptation controller** (core:rtc quality package, pure and deterministic). Each second, the call's own statistics feed one controller, which sets the ceiling the library's congestion control works under:
   - **Video rung.** The rungs are section 4.3's ladder: 1080p down to 180p, then paused with voice only.
   - **Audio bitrate** stays within the active profile.
   - **Audio first.** The video budget is the uplink estimate minus the audio profile's maximum, at 90 percent.
   - **Down quickly.** Two congested seconds (5 percent loss, a round trip of 600 ms or more, or a budget below the current rung's minimum) drop straight to the rung that fits. Video pauses only for lack of bandwidth, never for loss alone. Video that is already paused stays paused until the up rule resumes it.
   - **Up slowly.** One rung after 10 healthy seconds, with a 25 percent margin above the next rung's minimum. An up-step undone within 120 seconds doubles the wait, up to 120 seconds; one that holds resets it. The window is as long as the longest hold, so a link that fails some time after each up-step cannot keep the wait short.
   - **The estimate only proves what has been tried.** libwebrtc probes the path only up to the configured encoder limit, and its estimate stays close to what is sent. So:
     - each rung's encoder limit leaves room to prove the next rung (125 percent of its minimum);
     - for 6 seconds after the call starts and after each up-step, a low estimate (still ramping up) lowers nothing, while loss and round trip still do; loss or a long round trip ends the warm-up at once;
     - paused video is tried again when the estimate only echoes the audio being sent (at most 1.6 times the sent rate plus 15 kbps). A resume that fails doubles the next wait up to 8 minutes, because each try costs the voice a few seconds of congestion on a link too small for video. Another network kind resets the wait.

     These rules follow the library's documented behaviour and **must be measured on real phones**; unit tests cannot show the library's estimate. A property test runs random networks and checks that no change comes sooner than these holds, and that a steady network settles and stays.
   - **Unknown metrics count for nothing.** An unknown metric neither raises nor lowers anything. Gaps or out-of-order samples restart the counting.
   - **Ceilings apply at once:**
     - the preset (Balanced allows 1080p on Wi-Fi and 720p on mobile data);
     - "Moderate" heat lowers the ceiling one rung, and "Severe" caps it at 360p;
     - 1080p needs this phone's encoder (WebRTC's `powerEfficientEncoder` statistic) and the partner's decoder (Capabilities) in hardware for the codec in use; anything unknown caps it at 720p;
     - low-data mode (FR-CALL-2) caps it at 180p, close to the M4 footprint;
     - Stream mode will cap it at 360p (M6).
   - **Senders change only on decisions,** never every second. The camera moves to 1080p only on the 1080p rung.
2. **Privacy in the audio profiles.** Every profile keeps constant bitrate (ADR-062) and **turns discontinuous transmission off, Data Saver included**. This deviates from section 3.2, which lists "DTX on" for Data Saver. DTX stops sending during silence, which would show anyone on the path exactly when each person speaks. Data Saver keeps its lower bitrate range and a wideband limit (maxplaybackrate=16000).
   - Some settings are fixed when the call starts, because they are part of the description: Data Saver's 40 ms packet time is not applied (20 ms frames stay); stereo for High Fidelity, and the receive ceiling each phone advertises, take effect from the next call. The send bitrate changes at once, within the ceiling the partner advertised.
   - Each phone's own description carries its profile. The partner's description is held only to the two protection rules (constant bitrate, no DTX) before this phone's encoder follows it, so the partner's own receive preferences are kept. Audio must lead with Opus in both descriptions, payload types are compared as numbers, and after every remote description the audio sender's negotiated codec is read back: it must be Opus with cbr=1 and without usedtx=1, or the call fails closed (CRYPTO_MEDIA_PROTECTION_FAILED).
3. **Codec choice** (FR-QUAL-2). The order is:
   - VP9 when both phones encode and decode it in hardware;
   - otherwise VP8.
   H.264 is never offered (ADR-062). **Neither is AV1.** In the frame-encryption loopback test on the emulator, AV1 frames never rendered under the right key, while VP8 and VP9 frames did (and never rendered under a wrong key). So AV1 is refused like H.264:
   - this phone's codec preferences and its own descriptions use an allow-list (VP8, VP9, and the rtx, red, ulpfec and flexfec entries);
   - a partner's description must not list H.264 anywhere, and each active video section must lead with VP8 or VP9 (the leading codec is the one sent). A partner on v0.2.0 lists AV1 after VP8, which this phone never chooses, so calls with it keep working;
   - after every description the negotiated video send codec is read back and must be VP8 or VP9, or the call fails closed. This deviates from section 4.2, which ranks AV1 first. It can come back only with a library version that passes the loopback test, and after a run on a phone with hardware AV1 (not available here).
   - **Hardware support.** It comes from the library's own hardware encoder and decoder factories, so it reflects what a call would actually use.
   - **Sharing it.** Each phone sends two bits in the existing Capabilities feature field (PROTOCOL.md section 3.3): bit 0 is AV1 in hardware (stated, not used while AV1 is refused), bit 1 is VP9 in hardware. The field travels inside the authenticated control channel after confirmation.
   - **Applying it.** A codec cannot change mid-call without renegotiation, so the partner's bits are kept in memory, tied to the partner's signing key (a new partner starts unknown), and used from the next call. Within the call they decide only whether 1080p is allowed. The first call after the app starts, and any call with an older build, uses VP8 first.
   - **A false claim** can only make the claiming partner's own phone work harder: the ranking requires hardware on both sides.
4. **Handover** (FR-QUAL-5). When the default network changes, the offerer restarts ICE at once instead of waiting for the old path to time out.
   - **Paced** (ARCHITECTURE.md section 5 back-off). A restart in flight is not repeated, and successive handovers are spaced 5, 10, 20, 40 and then 60 seconds apart until the network has been quiet for two minutes. A change inside the spacing is left to the ordinary recovery.
   - **Best effort.** Signaling is often reconnecting at that very moment, so a failed send of any restart offer never ends the call. With the path down, an unsent offer shrinks the wait to the 5-second grace, after which the ordinary reconnect takes over, counted against the reconnect budget and backed off. If no path comes up within 10 seconds of a handover, the same happens.
   - **No racing offers.** If the path drops while a restart is in flight, the restart keeps its own timer rather than starting a Degraded grace. A restart that went unanswered over a live path restores the ufrag in use, so the partner's trickled candidates are accepted again.
   - **Honest state.** The call shows Reconnecting only when the path is actually down. When the old path stays up (make-before-break), the call stays Connected throughout, and the restart answer ends it.
   - The answerer does not restart itself. It relies on continual gathering to trickle its new candidates, which is not yet confirmed on two physical phones.
5. **Device signals** (feature:call CallDeviceMonitor). Registered only while a call is active:
   - the default network's transport type (Wi-Fi, mobile or other);
   - the platform thermal status;
   - whether the battery is under 10 percent and not charging.

   Never sent, stored or logged as such. They still shape the call: the partner may be able to infer heat or the network kind from the video quality they receive. ADR-051's callback still reads only the internet and validated capabilities; this second callback reads only the transport type and tells one network from the next. Low battery offers Data Saver and changes nothing by itself.
6. **Locks** (CALL_QUALITY.md section 5). During an active call the foreground service holds two locks: a low-latency Wi-Fi lock (high-performance before Android 10), and a partial CPU wake lock with a 12-hour-and-one-minute timeout as a backstop. Both are released on every exit path.
   - Lock names are neutral ("nook:call").
   - This adds the WAKE_LOCK permission, which has normal protection. It is added to the allow-list, the smoke test and the E2E check.
7. **Quality Lab** (feature:qualitylab, FR-QUAL-7). A panel over the call shows:
   - the live numbers;
   - the adaptation's decisions;
   - the preset and audio choices;
   - "Test our connection".

   The module reads the call through core:rtc's QualityControls interface and imports no other feature.
   - The last minute of samples stays in memory until the next call starts (the replay). Nothing is persisted or sent, and samples hold no addresses: the connection copies only the statistics members the reader uses out of the native report.
   - **Deviation from section 5's probe burst.** The connection test judges ten seconds of the call's own statistics (median uplink estimate, round trip, worse-direction loss, jitter) against the section 1 targets. It sends no burst on the data channel and adds no message type. It needs a call in progress.
     - Every measure must be known, or the verdict is Unknown.
     - A link that is only far away keeps clear speech, because fewer bits would not shorten the round trip.
     - The estimate it reads stays near what the call sends, so "Excellent" (4 Mbps or more) is reachable only once the call has climbed high. Read it as "what this call can do now".
   - The quality view is cleared when a new call starts. The statistics copied out of the native report are only the members the reader uses, under opaque identifiers (`s0`, `s1` ...), with the entries the reader needs kept first within a 256-entry bound.
8. **TLS relay** (FR-QUAL-8). ADR-061 already makes TURN TLS-only (`turns:`), on whatever port the person configures. Port 443 is the one for restrictive networks.
   - A plain UDP relay is not offered, because plain TURN exposes the credential exchange (ADR-061). Section 5's "UDP relay first" therefore does not apply.

**Consequences.**
- Measured targets (section 1 and FR-QUAL-11) are not yet met. They need the reference device matrix and lab tooling: objective audio and video metrics, and 2-hour soak calls. The adaptation is unit-tested and property-tested, and the emulator E2E exercises it, but **no physical-phone measurement exists yet**.
- Not yet built:
  - per-device audio processing overrides (FR-QUAL-10);
  - ring light (FR-QUAL-9);
  - content-aware degradation (the library default "balanced" is used);
  - the pre-call probe.
- Pausing video is visible to the partner as a frozen frame until it resumes. A "video paused" indicator on the partner's side needs a control message, which is planned. While paused the camera keeps capturing (the indicator stays on), so resuming is instant.
- Not yet built, from CALL_QUALITY.md: an Auto audio profile and redundancy (RED) on loss (section 3.2); a "Switching network" label and an audio-only offer under severe heat (section 5); quantizer, audio level and A/V sync in the Lab (section 6). The replay of the last minute is reachable only during a call.
- Review record (2026-12-23):
  - **Security review: conditional FAIL, then PASS.** M1 was answered by the VP9 and AV1 loopback tests and the quality-cycling tests (VP8 and VP9): AV1 is refused, VP9 passes. L1 to L6 and the re-review's R1 to R4 are fixed.
  - **Protocol review: FAIL, fixed.** H1, H2, M1, M4, M5 and L1 to L11 are fixed, and the re-review's findings (the fallback restart offer, the hardware fallback, racing offers, the stale ufrag, the resume back-off and lossy device events) too. H3 (estimate limited by the encoder cap) is mitigated as described in item 1, and still needs a two-phone measurement. M3 (the answerer's own handover) is open.

## ADR-064 — Chat ratchet: libsignal with PQXDH and the sparse post-quantum ratchet

Status: Accepted (M5, 2026-12-23). Decides ADR-020. Needs the owner's confirmation (licence, item 5).

**Context.** Rule 19 requires a ratchet for chat. Chat must keep forward secrecy and post-compromise recovery for messages written while the partner is away. The owner asked for the strongest protection available ("quantum level"). Writing a new double ratchet would need an external review before release (ADR-020).

**Decision.**
1. **Library.** libsignal 0.110.0 (org.signal:libsignal-android, with libsignal-client as its Java API), used only in core:ratchet through `ChatRatchet`.
   - It is fetched only from Signal's own Maven repository: an exclusiveContent filter in settings.gradle.kts, so no other repository can serve the org.signal group.
   - Its checksums are pinned like every dependency (ADR-011).
2. **Protocol.**
   - Sessions start with PQXDH: X25519 plus ML-KEM-1024 ("Kyber"). Every bundle carries a fresh one-time X25519 key and a fresh one-time ML-KEM key, both signed by the ratchet identity key.
   - Messages then use the Double Ratchet. Since 0.110 that includes libsignal's sparse post-quantum ratchet (SPQR, the "triple ratchet").
   - A session below version 4 (PQXDH) is refused and deleted.
   - Measured on the desktop build of the same release: the first message is 1,756 bytes, and ping-pong messages are 105 bytes against 72 without SPQR. This is evidence that SPQR is active. It is an observation of library behaviour, not something Nook enforces.
3. **Trust.**
   - The partner's ratchet identity key is pinned on first use. It only ever arrives inside a Nook session that the pairing keys authenticated (ADR-060), so the pin inherits pairing's verification.
   - A different key later fails closed (CRYPTO_IDENTITY_CHANGED, shown as a safety notice).
   - Records are bound to a digest of the verified partner identity. Removing or replacing the partner erases them in the same transaction that removes the partner (not at the next session), and a new pairing erases any that remain.
   - Chat is scoped to the pairing: messages queued for a removed partner fail, the read and change markers restart, and nothing created before the current pairing began is sent, changed, reacted to or acknowledged (security review H1).
   - A used one-time key is deleted at once, so a replayed first message cannot start a session twice.
   - The signed pre-key rotates weekly. Every record kind is capped.
4. **Storage.**
   - Ratchet records are rows of the SQLCipher database (`ratchet_record`). They are written in the same transaction as the message a decryption produced, so "delivered" always means "stored" (rule 17).
   - Records never appear in logs or toString.
5. **Licence.** libsignal is AGPL-3.0-only, which is compatible with Nook being open source. Anyone who receives the APK must be able to get the corresponding source. The public repository covers that. Signal states that use of libsignal outside Signal is unsupported: Nook gets no API stability or support promise.
6. **Network.**
   - libsignal also contains a client for Signal's servers (`org.signal.libsignal.net`). Nook never calls it, and checkForbiddenApis rejects any reference to that package. The code is still present in the native library.
   - The desktop natives in libsignal-client (Windows, macOS, Linux) are excluded from the APK.
   - The testing native library is excluded as well.
   - AGP strips the Android natives, so the app pins an NDK only for stripping: 135 MB becomes 10 MB per ABI.
   - libsignal-android needs core library desugaring: Google's desugar_jdk_libs 2.1.5, Apache-2.0. It is not a runtime dependency, but D8 compiles its backported `java.*` classes into the APK, so it is allow-listed and checked by checkForbiddenDependencies like one. It contains no network code.
   - libsignal ships no R8 rules, but its native library finds Java classes, members and Nook's store callbacks by name. core:ratchet's consumer rules keep the `org.signal.libsignal` package and the store's members, as Signal's own app does. Without them the release build's chat failed closed with a safety notice while debug passed; the release end-to-end run found it.

**Consequences.**
- Chat has forward secrecy, post-compromise recovery and a post-quantum key agreement. The call handshake stays hybrid ML-KEM-768 (ADR-062).
- The APK grows by roughly 30 MB across three ABIs.
- The ratchet is tested on the JVM with the desktop build of the same release, and the chat engine runs two real ratchets end to end. No independent audit of Nook's use of libsignal exists. A human security review is required before release.
- Async messages while the partner's app is closed still need the mailbox ratchet and Companion Link (M5B). Until then chat flows only while both phones have Nook open, or during a call.

## ADR-065 — Quiet sessions for chat (RoomHello, protocol minor 1)

Status: Accepted (M5, 2026-12-23).

**Context.** Chat needs a confirmed Nook session, but there is no server to hold messages, and a call should not ring just to deliver a message.

**Decision.**
1. **RoomHello.** A new signaling type (8, protocol minor 1) opens a data-only session through the same signed and sealed signaling, ICE, DTLS, application handshake and channel keys as a call.
   - No tracks or transceivers are created, and the audio mode is untouched (MediaOptions.DATA_ONLY).
   - A description with an audio or video section in a quiet session is a security failure.
   - Its state is a separate RoomView, so the call screen never shows it.
2. **When.**
   - A phone keeps a quiet session while its room connection listens, Nook is in the foreground, no call is active, and either "Online presence" is shared or the chat is on screen (COUPLE_FEATURES.md section 4, rule 11). A quiet session shows the partner that Nook is open, so presence has its own explained toggle; with it off, Nook connects only while the person has the chat open.
   - The partner's phone joins without ringing while Nook is open there, and only while it wants quiet sessions itself: the session manager joins only between connectRoom and leaveRoom.
   - An announcement nobody answers ends after 60 seconds and is repeated after 90 to 120 seconds. Answered sessions that fail back off from 6 to 60 seconds; a session that connected is renewed after 3 seconds.
   - A security failure (poison input, a changed identity) stops the repetition until the policy changes again (Nook goes to the background and is opened again), so a hostile or broken peer is never retried in a loop.
   - Leaving the foreground, or listening stopping, ends it.
   - The call screen's commands (hang-up, speaker, camera) never reach a quiet session, which keeps the audio route untouched.
3. **Calls win.** Calling, or the partner's call Hello, ends the quiet session and rings as usual. Leaving a quiet session never ends a call. A call carries chat itself on its own chat channel.
4. **Chat pipe.** `ChatTransport` (core:rtc) exposes the confirmed session to feature:chat: link, epoch, offerer, partner minor, inbound plaintexts and `sendChat`.
   - Frames are sealed with strict counters. Up to 32 frames that overtake the partner's Ready (two streams) are kept. The chat engine sends nothing but its bundle before the partner's bundle arrives, so in practice only that one frame can overtake.
   - A full inbound buffer (1,024) ends the session rather than dropping a message.
   - `sendChat` gives up after 5 seconds only for a frame the session loop has not taken: exactly one of the two claims each frame, so a frame taken back never leaves later. It is then Busy while the session is up (the sender tries again, so an envelope is never left half-sent) and Closed only once the session is gone. The loop always answers a frame it took, even when sealing or sending throws.
   - `abortChat(epoch, security)` with `security` ends the session as a security failure for input only a broken or hostile peer sends (PROTOCOL.md section 6.1); the phone then stops joining quiet sessions until it asks for them afresh, so the safety notice stays up. Without `security` (a local bound), a quiet session ends plainly and a call goes on without chat. The request is latched like a hang-up, never dropped. `setChatOpen` tells the room connection the chat is on screen.
   - The chat channel closing alone ends a quiet session; under a call it ends only chat.
   - Messages are de-duplicated by the unique message identifier in the database (O(log n) per insert, inside the transaction that stores the message), not by the bounded in-memory hash set of ENGINEERING_STANDARDS.md section 3: "delivered means stored" needs the check and the insert to commit together, and the index is already there. Signaling frames still use the bounded set.
   - During a call, chat is paced at 32 KiB/s with 16 KiB bursts (Android WebRTC exposes no data-channel priority; rule 16). Its effect on call quality is not yet measured on two phones.
5. **Compatibility.** A minor-0 build ignores RoomHello (an unknown type from a newer minor), so a mixed pair never rings by accident. A RoomHello is accepted whatever minor its signed header carries: only a minor-1 build sends one, and the partner's signature already authenticates it.
6. **Limits of newer minors.** An unknown enum value inside a known chat message (a Receipt kind 3, say) or an unknown envelope kind is refused as poison even from a newer minor. A future minor that adds one must gate it on the partner's minor (PROTOCOL.md section 10) rather than rely on being ignored.

**Consequences.**
- Presence is derived from the session alone: here, in a call, connecting, or not in Nook. Nothing else about the partner is sent. Typing and read receipts have their own toggle and are never sent when it is off. Both toggles default to on with a one-line explanation of what the partner sees (rule 11 allows "off by default or clearly explained"; chat without them would not meet FR-CHAT-1); until storage unlocks and the choice is known, both read as off.
- Each open app announces periodically. That is a few signed messages a minute through the brokers, which see only ciphertext and timing.
- A quiet session costs a peer connection while Nook is open.

## ADR-066 — Shared collections sync inside the chat ratchet (core:shared)

Status: Accepted (M5A, 2026-12-23).

**Context.** Lists, countdowns, the planner, packs, the journal and games all need state that both phones edit, offline included (rule 12). There is no server to order the edits, and only two writers ever exist. PROTOCOL.md section 12 gave the model but not the wire format, the causal rules or how to carry it.

**Decision.**
1. **Transport.**
   - Shared sync messages travel as a new chat message, Shared (type 7), inside the post-quantum Double Ratchet (ADR-064), so rule 19 holds: never under a static key, and with the ratchet's forward secrecy. The chat ratchet only exists for a verified partner, which is also what PartnerTrust requires for Sharing (ADR-045).
   - **Gating by a Caps feature bit, not a minor version.** Bit 16 of Caps (ProtocolFeatures.SHARED_SYNC) says "this phone speaks shared sync format 1". A phone sends type 7 only on a session where the partner announced the bit, so an older partner, which would refuse type 7 as poison, never sees one. This leaves the frozen chat corpus untouched. Bits 0 to 15 stay with video codecs (ADR-063), and a later format takes a new bit.
   - A Shared message from the partner also links sync up, because sending it proves the partner read this phone's bit (the partner's Caps can arrive after its first Shared message).
   - The chat engine never waits on the shared engine: receive is a non-blocking hand-off into a bounded inbox (32 messages). A full inbox ends the session plainly, without a security notice. The shared engine waits for the chat engine's answer for at most 30 seconds (Busy, retried). A send that timed out is claimed by exactly one side, so it is either sent once or reported Busy, never both (protocol review H1).
   - The chat engine asks shared sync to start its run again whenever shared messages of the session may have been lost: the offerer started a new ratchet session, a frame could not be opened because storage was locked, or a frame failed to decrypt (other than a duplicate).
2. **Operation identity and authors.**
   - Counters are per collection and author, from 1, contiguous. The primary key is (collection, author, counter), not (author, counter): a per-collection counter lets a summary say "I hold 1 to n" per collection in two numbers, and the index serves both the summary and the resend.
   - The author is implied by the sender: a phone only ever sends operations it wrote, so it cannot speak for the partner. Stored authors are relative (MINE = 0, PARTNER = 1).
   - Rank breaks ties between equal Lamport clocks: 0 for the offerer (the lower identity hash), 1 for the answerer. It is fixed at the first sync and stored (pairing-scoped). A session whose rank disagrees syncs nothing.
   - Only a session's first run may store the rank. A restarted run, and every batch applied, checks that the stored rank still equals the session's. A pairing reset under a live session wipes the rank, so that session's sync stops (PEER_REVOKED) and nothing of the old partner is stored (security review M2).
3. **Causality.**
   - Each operation carries `seen`: how many of the receiver's operations in that collection the author had applied when writing it. With two writers this is the full causal order: a happened before b if they share an author and a's counter is lower, or if a's counter is at most b's `seen`.
   - Operations are applied in causal order, which the protocol guarantees: per-author order on an ordered channel, and `seen` never exceeds what the receiver has sent. A repeat is recognised by counter (at or below what is held), not by the row still existing.
4. **Conflict rules** (deterministic on both phones).
   - **Presence is add-wins.** Remove clears every operation that happened before it (per-author "cleared" counters, the maximum over the removes' contexts). An item is present if either author has an Add newer than that author's cleared counter.
   - **Value and position are last-writer-wins registers**, ordered by (clock, rank), over the operations that survive. After a Remove they are recomputed from the item's surviving operations.
   - **The item type is fixed by the first Add.** A different type for the same item is refused.
   - **Typed helpers** in core:shared express each feature's rule: SharedRegister, SharedSet (put always re-adds, so a put concurrent with a remove keeps the member) and SharedList (an update never brings back a removed item).
5. **Ordering keys.**
   - Lists order by fractional position keys: base-62 `0-9A-Za-z`, at most 64 digits, never ending in `0`. ASCII order equals numeric order, so SQLite's text order is list order. Equal keys fall back to the item identifier.
   - Between two keys, a new key is their midpoint plus two random digits.
   - At an open end the neighbour's key is stepped by a random 1 to 61 in its last digit, and when that width is used up the key doubles its width. Tens of thousands of appends or prepends stay under 16 digits, where halving toward the end would have run out after a few hundred.
   - Neighbours whose keys are equal or crossed (both phones inserting at one spot at once) put the new item just after its anchor.
6. **Sync protocol** (PROTOCOL.md section 12.4).
   - On link-up each phone sends a Summary, in parts of up to 256 entries: the collection types it knows and, per collection, (held, own). The partner's operations it holds are 1 to held; own is its own highest counter.
   - After the partner's last part, each phone reconciles.
     - A collection whose numbers are impossible stops for that pairing's session with PEER_STATE_DIVERGED and is never repaired silently. Impossible means the partner claims to hold more of my operations than I wrote, less than it already acknowledged, or fewer of its own than I hold.
     - Otherwise this phone sends its own operations from held + 1, in Ops batches: at most 64 operations, at most 8,000 bytes, and at most 4 unacknowledged batches. A batch goes only for collection types both phones know.
   - Each batch is answered by an Ack with the receiver's progress. Live edits made during a session go out immediately the same way.
   - Only an Ack for a batch of this run that is still unacknowledged opens the window, and only once. An Ack whose numbers are impossible stops the collection (PEER_STATE_DIVERGED).
   - Ops that arrive before the partner's summary is complete were sent by the partner's previous run. They are ignored without an Ack, and the partner sends them again from what this phone holds. Ops for a collection type this phone never announced stop the session's sync: an honest partner never sends them.
   - Every operation received is checked before it is applied, and the batch is applied in one transaction with its materialized state (rule: delivered means persisted). The checks:
     - batches of one collection follow each other with no gap in the counters;
     - `seen` neither beyond what this phone wrote nor decreasing;
     - a clock above that author's previous clock in the collection and at most one above the highest clock this phone holds there (a Lamport clock never jumps, so a partner cannot use up the clock space: security review M3);
     - a known item type;
     - within the limits.
   - A duplicate must be byte-identical: a different operation under the same identity is equivocation, and the collection stops.
   - A malformed message ends the session as a security failure. A flood is paced by a token bucket (1,000 operations a second, bursts of 2,000), not dropped. A summary part costs one token plus one per entry, and an Ack costs one plus the operations it acknowledges.
   - **Restarts.** A run starts again from fresh summaries over the same session when something was lost. Triggers:
     - the chat engine asks for it (see Transport);
     - a watchdog finds no progress for 60 seconds while it waits for the partner's summary or an Ack, or while storage was locked;
     - the partner restarted.
   - The restart exchange avoids ping-pong. A summary carries an `answer` flag.
     - A plain summary after a complete one means the partner restarted: this phone restarts too and sends its own summary flagged as an answer.
     - An answer after a complete one restarts this phone's run silently: the partner already has this phone's summary.
     - An answer is never answered, so two restarts that cross end after one exchange.
     - Restart requests queued together count once, and a run answers at most once.
     - Summary parts carry a `first` flag. A first part drops what an earlier, broken-off summary left behind, and later parts without a first in the run are ignored. So a restart between parts never mixes two summaries.
     - A restart the partner causes costs it 1,000 tokens, and the bucket carries across restarts rather than refilling. A hostile partner therefore cannot make this phone redo its summary and reconciliation faster than about once a second.
     - At most 16 counted restarts in a row without progress, after which sync stops for the session. Progress is a complete summary or an Ack that advances what the partner holds: an Ack that advances nothing cannot keep a run alive. Restarts of a run halted on a locked database do not count, so a long lock never ends sync for the session (protocol review, second round).
     - Watchdog restarts are not counted. They back off instead: 1, 2, 4, 8 and then every 16 minutes, so a silent partner (its storage locked, say) is never given up on and never asked often. Only an Ack that advances resets the backoff, so a partner that answers summaries but never acknowledges is also asked ever more rarely.
     - A resync asked for by the chat layer also costs the partner 1,000 tokens, because a frame that does not open can be the partner's doing. Requests are coalesced as they arrive: one waits per session.
     - A halt is final for the session, except a halt on a locked database. No restart revives a halted run (security review, second round, M1).
     - A session sends at most 64 MiB of operations and summaries across all its runs, so restarts cannot multiply egress. The first halt reason stands: a later lock cannot turn a final halt into one the watchdog revives. An Ack costs the partner one token per operation it acknowledges.
     - The compaction sweep of every collection happens once per session. Later runs queue only the collections the partner newly holds, and a pass that changes nothing writes nothing (security review, second round, M3).
7. **Compaction.**
   - Dead operations are deleted. Dead means cleared by a Remove, an older Add of the same author, an older write of the same author to the same register, or a register write that happened before the winner. Because a newer own write always supersedes an older one, repeated edits of one item cannot pile up (security review H1).
   - The partner's dead operations can always go. Mine can go only once the partner acknowledged them; until then the item is marked for a later pass (64 items a pass after each Ack, and for every collection after a summary).
   - Each pass resumes after the last item it looked at, so items still waiting for an Ack are not scanned again and again (protocol review H2).
   - An item row goes when it is deleted and has no operations left. This keeps the log near the size of the live state.
8. **Limits.**
   - 1,024 collections, 10,000 items and 50,000 operations per collection, and 64 operations per local change.
   - 256 stored operations per item: further local writes to it fail (PLATFORM_RESOURCE_EXHAUSTED) until the partner's Ack lets compaction catch up.
   - 32 MiB of shared data in all, counted as stored bytes plus 96 bytes per operation. The partner may create at most 512 collections.
   - Limits on what the partner sends get twice the local headroom, so concurrent edits from both phones always fit. Rows are created only when something was accepted.
   - Values of at most 2,048 bytes: large content is referenced by hash and moved over the transfer channel (M6).
   - Counters within 31 bits and clocks within 48 bits.
   - A local write past a limit fails with a typed error and rolls back (PLATFORM_RESOURCE_EXHAUSTED, PROTOCOL_OVERSIZE, PROTOCOL_INVALID_FIELD, PROTOCOL_UNKNOWN_TYPE, STORAGE_LOCKED).
9. **Pairing scope.** Removing or replacing the partner wipes every shared table and the stored rank in the same transaction as the ratchet records (resetPairingData). Nothing shared with one partner can ever sync to another.
10. **Storage.** Three tables (schema version 4, migration 3 to 4) in the encrypted database: shared_collection (progress and counts), shared_op (the log) and shared_item (materialized state, with an order index on collection, deleted, position and item).

**Consequences.**
- Sync cost is the missed operations plus one summary entry per collection: O(d + c). The property tests check that exactly the missed operations are sent.
- Convergence is verified by property tests: 60 seeds of random edits over cut sessions, busy channels and live edits, plus 300 random causal histories in 6 interleavings each, rebuilt from the log. Hostile input is covered by scripted-partner tests and a mutation fuzzer.
- Restore of shared state from the partner (HISTORY_AND_RESTORE.md) is not part of M5A. A phone that loses its database starts its shared collections empty, and the partner's summary then shows impossible numbers, which stops those collections rather than overwriting anything. The restore milestone defines the repair.
- Sync needs a session, like chat (quiet sessions or a call) until the mailbox (M5B).
- The watchdog wakes the shared engine every 30 seconds while a session is up, and never otherwise.
- Pacing waits inside the shared engine's actor, never the chat engine's. A partner that floods fills the 32-message inbox, which ends its own session.
- Known limits, accepted until the restore milestone:
  - Lost data is detected only when the numbers are impossible. A phone whose database was lost looks new when the partner had acknowledged nothing of it. Losing the database also loses the pairing and the ratchet, so the phones must pair again either way.
  - Equivocation is detected only while the earlier operation is still stored. A compacted operation's identity is still recognised as a repeat and skipped.
  - An item whose operations and row were all compacted away can come back with another type.
  - Deleting a whole collection is not designed: features remove its items.
  - A first summary in a fresh run is not answered. If the partner's run started after this phone's summary went out, that run waits for one watchdog period (60 seconds) and then restarts. Exact run identifiers would remove the wait; this is left for a later format.
- Feature modules register their collection types from the milestones that build them (lists, countdowns, planner, packs, journal). M5A ships the engine and the test types only.
- Values are sealed by the database key at rest and by the ratchet in transit. Item identifiers and counts are visible to nobody but the two phones.

## ADR-067 — Mailbox ratchet, mailbox key tiers and the Companion Link (M5B)

Status: Accepted (M5B, 2026-12-23). Revised twice the same day after the security and protocol reviews. The first round found no Critical and two High (protocol). The second found no Critical and one High (protocol: a locked phone refused invitations). It also found that the receiving tier could forge frames, which this revision closes with sender signatures.

**Context.** A call should ring a phone whose Nook is closed (FR-CONN-6), and small asynchronous messages (pulses, alerts, location updates in later milestones) need a path that does not need a live session (rule 19). There is no push provider, so the phone must hold a light broker subscription itself. Today room signaling listens only while storage is unlocked and Nook is in the foreground, or during a call (ADR-061), because its keys are zeroed on lock.

**Decision.**
1. **Mailbox ratchet** (core:ratchet `MailboxRatchet`, SECURITY_AND_THREAT_MODEL.md section 12).
   - **Seeding.** Every confirmed Nook session (a call or a quiet session, after both Ready messages) seeds a new mailbox generation from the hybrid post-quantum session handshake.
     - The seed is `HKDF(ikm = master secret, salt = TH2, info = "nook/v1/mailbox/seed")`.
     - The generation is the first 8 bytes of `SHA-256(label("nook/v1/mailbox/generation") ‖ TH2)`.
     - Each direction's root is `HKDF(seed, "…/direction/initiator")` or `"…/direction/responder"`, by the roles in the seeding session.
     - From a root come the direction's topic key `HKDF(root, "…/topic-key")`, its tag key `HKDF(root, "…/tag-key")`, its signing seed `HKDF(root, "…/sign-key")` and its day tree.
     - The symmetric mailbox keys are therefore as post-quantum as the session that seeded them. The frame signature (below) is classical Ed25519.
   - **Day seeds: a puncturable tree.** A root is the root of a binary tree over the 32-bit UTC day number: a child is `HKDF(parent, "…/next-day" ‖ bit)`, and the leaf for day d is that day's seed. A phone keeps only nodes covering the days it may still need:
     - moving the floor forward replaces the covering node with the later siblings on the path;
     - once a day's chain is started, that day is **punctured**: its covering node is replaced by the siblings beside its path, so its seed can no longer be derived;
     - at most 33 + 3 × 32 = 129 nodes (a receiver holds at most three day chains, so at most three punctured days in its window); deriving a day costs at most 32 HKDF calls;
     - no anchor: both phones derive the same seed for a day whenever each was seeded;
     - the root itself is never kept: seeding always splits it, even on day 0, and a stored node of depth 0 is refused as corrupt (it is the direction root, which also derives the signing seed).
   - **Messages.** Day d's chain starts at `HKDF(seed_d, "…/chain")`. Index i takes the one-time key `HKDF(chain_i, "…/message-key")`; the chain moves on with `HKDF(chain_i, "…/next-chain")`. The AEAD is XChaCha20-Poly1305 under that key with a random 192-bit nonce and associated data `label("nook/v1/mailbox/frame") ‖ header`.
   - **Sender signatures (second security review M-1).** The sender signs `label("nook/v1/mailbox/signature") ‖ header ‖ sealed` with Ed25519 under its direction's signing seed.
     - The receiving side keeps only the public key; the seed is zeroed when the direction is derived.
     - A frame whose signature does not verify is refused before any key is derived or any budget spent.
     - So the receiving tier can derive every message key it can open, yet it cannot produce a frame its own phone, or the partner's, would accept.
     - The signature is classical. Someone who both extracted a receiving record and could break Ed25519 could forge frames into that phone until the next session. Mailbox frames only prompt; nothing they carry is trusted without the session handshake.
   - **Tags, not generations, on the wire.** The header carries `tag = HKDF(tag key, label("nook/v1/mailbox/tag") ‖ u32 day)[0..8]` instead of the generation. It names the generation for one day only, so a broker cannot link two days, or two sessions, of the same couple through the header. The receiver finds the generation by computing the tag of each held generation (at most two HKDFs).
   - **Sending.**
     - The sender keeps the newest two sending generations and seals every message under each, newest first (one frame per generation). A partner whose phone did not confirm the newest session (its Ready was lost, its storage was locked) still receives under the one before. The receiver delivers the message once (below).
     - The sender saves its advanced state before any frame leaves, so a key is never used twice, even across process death. A sender whose clock steps back keeps its later day.
   - **Receiving.**
     - A frame's day must be no earlier than the floor and no later than tomorrow on the receiver's clock. The floor moves to yesterday **by the clock** (`expire`, run before every open and hourly while the inbox runs) and to the day before any authentic frame's day. Expiry by the clock runs only while the inbox runs, and it trusts the phone's clock: a phone whose time is set back (by the person or a spoofed time source) keeps older days readable for that long.
     - An index may skip ahead of the next expected one: the keys of the last 64 indices crossed are kept (at most 256 a generation, each for **5 minutes**, which covers the 2-minute freshness window and reordering).
     - A larger gap, up to 1,024, is crossed without keeping keys, and only within a budget of 6 such frames a minute (each costs up to 2,048 HKDFs). Because the signature is checked first, only the partner's own frames can spend this budget.
     - An index already used, or skipped and expired, is a replay.
     - Opening computes into temporaries (no copy of the whole state; a day's first frame copies only the seeds) and commits only on success, so a forged, tampered or replayed frame changes nothing. A floor that cannot move (a derivation failure) shreds that generation's seeds rather than keep older days.
     - Two receiving generations are kept, the newest and the one before. The first frame that opens under the newest closes the older one: the sender holds the newest and seals every message under it from then on, so the older generation could carry only copies of messages already read or messages older than the session that seeded the newest (stale). Failure never falls back to another key.
   - **Known answers.** tools/vectors/mailbox_m5b.py recomputes the following with an independent HKDF; MailboxRatchetTest freezes the same values:
     - the seed and the generation;
     - a direction's topic, tag and signing keys, and the public key of the signing seed;
     - a day's tag and topic;
     - a day seed and the first message keys.
2. **Two mailbox key tiers** (feature:call `KeystoreMailboxVault`).
   - **Sending tier.** The sending direction, in its own record sealed by a Keystore key that requires an unlocked device (`WrappingPolicy(unlockedDeviceRequired = true)`). It is loaded only for one send or one seeding and never held in memory. A thief of a locked phone cannot send mailbox frames. Android enforces this from API 28; on API 26 and 27 the key works while the device is locked, so there the sending tier is protected only like the receiving tier (security review L-5).
   - **Receiving tier.** The receiving direction, in its own record sealed by a Keystore key that requires neither user authentication nor an unlocked device. The Companion Link can then open invitations while the phone is locked; the key is usable after the first unlock since boot.
     - It exists **only while "Ring when Nook is closed" is on**.
     - Turning it off crypto-shreds it at once. The switch itself starts the shred, with retries, so a quick off-and-on cannot skip it.
     - Seeding skips it while off; turning it on again takes effect after the next session.
   - **What they hold.** Ratchet state only (day-tree nodes, day chains, skipped keys, topic and tag keys, and the signing seed or, on the receiving side, the partner's public key). No identity key, relationship secret, chat, history, vault or Intimacy Mode key.
   - **A deliberate exception** to "lock zeroes keys" (SECURITY_AND_THREAT_MODEL.md section 4.5), limited to the receiving tier.
   - **Worst case if extracted.** Someone who extracts the receiving tier from a running phone:
     - can read mailbox messages addressed to it until the next session seeds a new generation;
     - cannot open frames already opened (punctured seeds, moved chains), nor days before yesterday (with the clock caveat above). One exception: until the first frame arrives under the newest generation, each message also has a copy under the other generation, and a copy a broker withheld stays readable to stolen state until that chain moves on;
     - cannot produce frames either phone accepts, because the signing seed is only on the sender.
   - **Removal.**
     - Both tiers are crypto-shredded (Keystore key first, then the file), with retries and back-off, when any of these happens:
       - the partner is removed or no longer verified;
       - a pairing appears under a different partner identity (a status flow can skip a short-lived "no partner");
       - the whole phone is wiped (with everything else).
     - A wipe bumps an in-memory **epoch**. A seeding captures the epoch when its session confirms and is refused if a wipe came in between, so a session confirmed just before unpairing cannot resurrect the mailbox.
     - A record that can never open again (its key destroyed, an impossible size, failed authentication) or that decodes as corrupt is deleted and reads as none. Any other failure (for example a locked device) is temporary and never overwrites the record.
     - Writes are atomic renames or fail.
3. **Mailbox topics.** Directional, per session and per day: `HKDF(topic key, label("nook/v1/topic/mailbox") ‖ u32 day)`, the first 20 bytes as a topic.
   - A topic changes with every session and every day, and a broker cannot link a mailbox topic to a room topic. The relationship secret is not used and never leaves the encrypted database.
   - The listener follows UtcDays (today, plus the neighbouring day near midnight) with one fan-out subscription per day carrying every held generation's topic for that day.
   - It changes subscriptions by difference: a day whose topics stay keeps its subscription (re-seeding a held generation changes nothing), and a changed day's new subscription opens before its old one closes.
   - A send borrows the inbox's current subscription, read again on every try, so a subscription closed at midnight is never retried. Without one, a short-lived subscription on the outbound topics carries the frames.
   - The fan-out's subscription limit rises from 4 (ADR-040) to 8. Room signaling uses up to 2 around midnight, the inbox 2, replacements during a change up to 2 (every changed day opens before any closes), a short-lived send 1 and pairing 1: 8 at most.
4. **Frames** (PROTOCOL.md section 17). The frame is 377 bytes:

   | Part | Bytes |
   |---|---|
   | version | 1 |
   | tag | 8 |
   | day (u32) | 4 |
   | index (u32) | 4 |
   | sealed message | 296 |
   | signature | 64 |

   Inside the ciphertext are the kind, the send time (ms) and a body, padded with zeros to 256 bytes.
   - **Kinds.**
     - Hello (1): a call invitation carrying the caller's session nonce.
     - Nudge (2).
     - Cancel (11): the caller gave up the invited call under this nonce.
     - Kinds 3 to 10 are reserved for their milestones; a reserved or unknown kind is authenticated and ignored. `Reserved` cannot be built with a defined kind.
   - **Receiver order.** Each step runs only if the one before passed:
     1. exact size, then the header;
     2. the tag lookup: a frame under no held tag costs two HKDFs and is refused;
     3. the day window;
     4. the signature;
     5. the ratchet (fast-forward budgeted);
     6. the save. It cannot be cancelled. A frame whose state cannot be saved is dropped, so it can never be accepted twice;
     7. the message: dropped when its send time is more than 2 minutes from the receiver's clock (a range check, so no hostile value overflows it);
     8. de-duplication by the hash of the plaintext (the copy sealed under the previous generation).
   - **Junk on a topic.** A frame under a tag a broker has seen costs one Ed25519 verification, and the fan-out already limits each broker to 20 frames a second. Junk therefore cannot make the phone accept anything or spend the fast-forward budget. A sustained flood above that rate (from a broker, or anyone who learns the topic, for example a wildcard subscriber on a public broker) can still crowd out genuine frames, because the per-broker limit is shared; a broker can also spend that much CPU on the receiving phone, and it can drop frames.
5. **Companion Link** (feature:call `CompanionService`; ADR-023).
   - **What it is.** An optional foreground service, off by default, in Settings → Connection with an explanation of its cost. It lives in feature:call, next to CallService and the room connection it hands invitations to, rather than in app as ARCHITECTURE.md first said.
   - Foreground service type remoteMessaging on Android 14 and later. Its notification is neutral, minimum importance and secret on the lock screen. It is started only while Nook is in the foreground (each time Nook opens) and is never restarted by the system (revised by ADR-083: it now comes back after a reboot, an update or the system ending the process, when the person turned it on). It never owns the peer connection or a session key. A failure in its inbox loop restarts the loop after 30 s; no failure ends the process.
   - **On a valid Hello.** It hands the nonce and send time to the room connection in-process. Nothing travels in an intent, because Nook's launcher activity is exported and any app could forge one. The room connection takes the invitation only if all of these hold:
     - it is not over: the send time plus 90 s, by the caller's clock;
     - no call is running;
     - the partner is not known to be removed or unverified, and calls are allowed.

     - the call was not cancelled, and has not ended or been declined here;
     - no newer invitation was taken already.

     While storage is locked the partner's status is unknown: the invitation is held, and the trust policy is applied when it rings (second protocol review High). It keeps the newest held invitation by send time. Once storage is unlocked and the partner verified, it rings exactly as if the signaling Hello had arrived (the trust policy and the ended-call list apply), until the same moment. A quiet session gives way, as for a signaled Hello. A newer mailbox invitation replaces an older one still ringing, without the ring stopping in between; an older one never does. A mailbox ring never lasts more than 90 s, whatever the send time claims, and a repeat of the caller's signaling Hello does not extend it.
   - **On a valid Cancel.** The held invitation for that nonce is dropped, a ring for it stops, the nonce is remembered so it never rings again, and the notification goes.
   - With Nook closed, and only for an invitation the room connection took, the service posts a neutral "Incoming call — Open Nook to answer" notification with a full-screen intent that only opens Nook. It is private on the lock screen. It goes when the invitation ends, when a Cancel arrives, when the ring ends in Nook (answered, declined, timed out), or when a call is running. The service posts nothing for an invitation the room connection refused. If the room connection took it but another call was already ringing, the notification still shows until that ring ends: it only opens Nook.
   - Answering sends the Hello under the caller's nonce, and the call is set up exactly as before: signed signaling, verified identities, the hybrid handshake. A forged invitation therefore cannot start a call without both partners answering, and cannot join one. Dismissing the notification is the only "decline" while Nook is closed; the caller's call ends when the invitation does.
   - **Health and cost.** Settings shows whether the link runs, the connected brokers, the time of the last mailbox message, and a measured battery figure: the phone-wide drop in the charge counter per hour while the link ran unplugged, shown after an hour of data and labelled as whole-phone.
   - **Vendor guidance.** Settings links to the system battery-optimization list. Nook never asks for an exemption in a dialog.
6. **Calling.**
   - Every call this phone places also sends a mailbox Hello carrying the attempt's nonce and its send time.
   - Once a broker took it, the call waits until the invitation ends: 90 s after the send by this phone's clock, at most 90 s. Meanwhile it repeats its signaling Hello every 10 s, so a partner who opens Nook from the notification hears the live call, and later its end, on room signaling (protocol review H2). Both phones measure from the same send time (second protocol review M-B).
   - **Glare while invited.** A partner who calls back while an invited call still repeats its Hello sees that call as current and resolves glare. So does this phone, even when the partner's call started more than the 30 s glare window after this one (second protocol review M-A).
   - **Lost join.** An answerer whose join Hello was lost sends it again when the caller repeats its own, at most 3 times (L-I).
   - **Glare as offerer.** An invited offerer that glares says Hello again at once, because the partner's call may have started after its last repeat (third protocol review H1). An answerer whose adopted call is withdrawn returns to its own invited wait: the same deadline, and the repeats resume.
   - **Cancel.** A call this phone placed and gave up before the partner joined (hang-up, no answer, failure) sends a mailbox Cancel. That includes a call given up before a broker took its invitation. The Cancel is sent only after its Hello went out, and only if it did. One the partner ended (declined, busy, hung up) sends none. A hang-up while the phone is locked sends none either, because the sending tier needs an unlocked device; the partner's ring still ends when the invitation does.
   - Without a seeded mailbox nothing is sent and the call works as before.
7. **Notifications.** POST_NOTIFICATIONS is requested when the person turns the Companion Link on; refusing it means the link can still ring an open Nook but shows no notification. USE_FULL_SCREEN_INTENT and FOREGROUND_SERVICE_REMOTE_MESSAGING are declared and allow-listed.
8. **Modules.** core:signaling hosts the mailbox engine (`Mailbox`) and depends on core:ratchet for the ratchet. core:rtc hands seeds, placed-call nonces, cancelled invitations and invitation results through constructor callbacks and commands, so it stays free of the mailbox.

**Consequences.**
- A closed Nook can ring only when all of these hold: the Companion Link is on; Nook was opened since boot and the device unlocked once (revised by ADR-083: the link now restarts after boot once the device is unlocked); a session completed since the link was turned on; at least one broker is reachable on both phones.
- Delivery is never guaranteed (RISKS R3). An invited call waits up to 90 s from its invitation.
- The receiving tier widens what a locked phone holds, by design and only for receiving mailbox frames, and only while the link is on.
- **Metadata.**
  - Brokers see fixed-size frames, their timing and the phone's address.
  - The header's day and index are in the clear: within one day and generation, a broker can count how many mailbox messages were sent.
  - A phone's address links its own subscriptions regardless of topic rotation.
  - Each placed call sends one invitation, and each call given up unanswered sends one Cancel.
- **Forward secrecy, precisely.** Stolen state cannot open frames it already opened (see the withheld-copy exception in item 2), nor frames of days before yesterday (by the phone's clock, while the inbox runs). It can open frames sent to it under the held generations until the next session, and it cannot sign frames. Mailbox keys are not "reseeded daily": each day's seed comes from the generation's root, and recovery comes only with the next session.
- **Clock.** A receiver clock that jumps ahead moves its floors, and frames from a correct-clock sender are refused until the sender's day catches up or a new session seeds. A sender clock that jumps far ahead makes its frames unreadable until the next session. Both recover with any session. Invitation timing is by the caller's clock, so a skew between the phones lengthens or shortens the ring by that skew.
- **Delivery edge.** A frame whose state was saved but whose message could not be handed on (the inbox was cancelled at that moment) is lost, never delivered twice (protocol review L-D).
- **Glare edge.** While a call is invited, the glare window for a partner's later call grows from 30 s to the invitation's 90 s. A late Bye from a call the partner abandoned in that window ends this phone's call as hung up (third protocol review L4).
- **Locked ringing after a failed wipe.** A locked phone does not know the partner's status, so it holds an authentic invitation and shows the neutral notification. A failed wipe is retried at every later partner status, and pairing a different partner after a removal counts as a replacement, within one process. If the wipe failed three times and the process then restarted, the removed partner's invitation can show that notification, and after unlock it may prompt in Nook; it can never connect, because signaling and the handshake are bound to the current partner's identity (third and fourth security review L-1).
- **Signing keys in memory.** The platform Ed25519 signer keeps its expanded private key in a Java object that cannot be zeroed; it lasts until garbage collection, as for the identity key.
- Battery cost depends on the device and the brokers. It is measured on the person's own phone, not claimed; emulators cannot measure it.
- **Not done here:**
  - starting at boot (the person opens Nook once after a reboot; done by ADR-083);
  - the UnifiedPush relay (P1);
  - SmallChat and the other reserved kinds;
  - a Decline action in the notification that tells the caller;
  - a capability bit telling the caller whether the partner's link is on (the caller always sends; an unseeded partner ignores it; ADR-083's bit 24 now covers this for Waiting alerts only);
  - the full phone wipe (StorageWiper) destroys both tiers' Keystore keys and files with every other Nook key and the key directory, but does not call the engine: its in-memory receiving state lasts until the process ends (security review L6);
  - which exception a Keystore key that requires an unlocked device throws while the device is locked is checked on real phones only (security review L-6). KeyWrapper maps UserNotAuthenticatedException to CRYPTO_USER_AUTHENTICATION_REQUIRED and other Keystore failures to CRYPTO_KEYSTORE_FAILURE; the vault treats both as temporary. Only a permanently invalidated key or failed authentication deletes the record.

## ADR-068 — Attachments: offers inside the chat ratchet, chunks under a per-file transfer key (M6)

Status: Accepted (M6, 2026-12-23).

Context: PROTOCOL.md section 7 sketched a resumable transfer (Offer, Accept, Chunk, Ack, Complete, Abort). Rule 19 says application data travels under the chat ratchet. INTIMATE_MEDIA_PROTECTION.md forbids plaintext media files that outlive their use and asks for crypto-shredding, a hash check before the vault, and resume after a disconnect. A file can be 2 GiB, far more than the ratchet can carry message by message.

Decision:
1. **The offer is a chat message.** Attachment (chat type 8) travels inside the ratchet with the message id, sent time, flags (capture-protected, view-once; view-once requires capture-protected), reply, disappearing timer, kind, size (1 byte to 2 GiB), media type, width, height, duration, the SHA-256 of the plaintext, a fresh random 32-byte transfer key, a thumbnail of at most 4 KiB (none for view-once), a caption and, for a file, a display name. The ratchet's post-quantum and forward-secrecy properties therefore cover the key that protects the file. Delivered still means the offer is stored on the partner's phone (rule 17); the file has its own transfer state. ViewOnceOpened (type 9) and DisappearTimer (type 10) complete the set.
2. **Chunks are sealed twice.** Each chunk is 16,000 plaintext bytes, the last one shorter. It is sealed with XChaCha20-Poly1305 under the transfer key, nonce 20 zero bytes then the index (u32), associated data L(`nook/v1/transfer/chunk`, message id ‖ index ‖ last flag); then the transfer-channel frame is sealed under the session's channel key. A nonce fixed by the index is safe because the key encrypts one file only and a chunk sent again is byte-identical. Known-answer vector: tools/vectors/transfer_m6.py (an independent HChaCha20, itself checked against draft-irtf-cfrg-xchacha).
3. **The receiver pulls.** Request (id, first chunk), Ack (id, next chunk) and Done (id) go from receiver to sender, Chunk from sender to receiver, Abort (id, reason) either way. The channel is ordered and reliable, so no selective bitmap is needed. The sender keeps at most 64 chunks beyond the last Ack in flight; a chunk the channel had no room for is kept and offered again, never re-read or re-sealed. One transfer runs at a time in each direction: voice notes, then photos, videos and files, oldest first. During a call the session manager paces the channel to 64 KiB/s with a 32 KiB burst (rule 16).
4. **No plaintext on the receiving disk.** Chunks are opened on arrival (to check them) and appended still sealed to a partial file in the private no-backup directory, synced, so a resume asks for the first chunk not held. After the last chunk the partial file is decrypted as a stream, hashed and written into the vault under a new per-file key; a size or hash mismatch shreds the new vault file and fails the item (Abort, corrupt). Only then is the partial file shredded, the transfer key dropped and Done sent; the sender drops its copy of the key on Done.
5. **Capability.** Caps feature bit 17 (ATTACHMENTS). Offers wait in the outbox, not failed, while the partner has not announced it; they go once the bits arrive.
6. **Acceptance.** By default nothing is fetched until the person taps the offer. A setting accepts automatically; "Pause incoming media" turns automatic accepting off and stops all fetching, even of items already accepted. Declining sends Abort (declined) and drops the transfer key and thumbnail.
7. **Failures fail one item.** An authenticated but wrong transfer payload fails only the item being received (Abort, corrupt, partial shredded); eight in one session stop transfers until the next session. Storage trouble on this phone (locked, full, I/O) pauses the item, which resumes later. A Request for anything but an own item of this pairing still waiting is answered Abort (unavailable). failure_code stores ErrorCode numbers, or an abort reason as its negative id.
8. **View-once and disappearing.** Consuming a view-once item marks it consumed with its caption gone, crypto-shreds its file and row, and sends ViewOnceOpened like an edit (when each step happens: ADR-069 point 10). The sender shreds its own copy of a view-once item as soon as the partner's Done arrives, or ViewOnceOpened if Done was lost (ADR-069 point 11). A disappearing message's deadline is its write time on the sender and its arrival time on the receiver, plus the timer; the timer itself follows the latest change on both phones. A sweeper in the chat engine runs at start, on every session and when the earliest deadline comes (one timer, capped at an hour for clock changes, none while nothing is due). It removes expired messages in bounded batches: attachments are crypto-shredded first, then the rows go and the write-ahead log is truncated.
9. **Names.** Own attachments are named by the media pipeline (32 lower-case hex digits); received ones by their message id (26 Crockford characters), so the two never collide.
10. **Metadata stripping keeps the bytes it keeps** (core:media, FR-MEDIA-2), no re-encoding:
    - JPEG: APP0 to APP15 are dropped except Adobe APP14 (needed to decode colour correctly), COM segments are dropped, and nothing after EOI is kept. ICC profiles go too: privacy over colour accuracy.
    - PNG: an allowlist of chunks (IHDR, PLTE, IDAT, IEND, tRNS, gAMA, cHRM, sRGB, sBIT, acTL, fcTL, fdAT); everything else (tEXt, iTXt, zTXt, eXIf, tIME, iCCP, pHYs) is dropped.
    - WebP: EXIF, XMP and ICCP chunks are dropped and the VP8X flags cleared.
    - GIF: comment and plain-text extensions and application extensions other than looping are dropped.
    - MP4 and MOV: the udta, meta, uuid and Xtra boxes become free boxes of the same size, so no offset moves; mvhd, tkhd and mdhd creation and modification times are zeroed. HEIF and AVIF brands are refused here and transcoded on the phone first.
    - Anything else is sent only as a file, with a warning that its contents are not cleaned.
11. **Capture and playback stay inside Nook.** Photos and videos are taken with CameraX 1.7.0 in an in-app screen (FR-MEDIA-1); the system camera app is never launched, so nothing reaches the shared gallery. A photo stays in memory until the vault writes it; a video is recorded to a file in the private temporary directory and shredded once it is in the vault. Voice notes use the platform MediaRecorder (AAC in MP4) the same way, capped at 15 minutes. Playback uses the platform MediaPlayer with a MediaDataSource that decrypts from the vault on demand, so no plaintext copy exists on disk. Media3 playback is not used for attachments; it stays reserved for Watch Together. Images that are HEIF, AVIF, an unknown type, or a JPEG with an Exif rotation are decoded and re-encoded as JPEG, which drops all their metadata. The thumbnail in the offer is a 32-pixel JPEG of at most 4,096 bytes, shown blurred.
12. **Dependencies.** CameraX brings camera2-pipe, camera-view, viewfinder-core, featurecombinationquery, Media3 common, container and muxer (camera-video muxes MP4 locally), exifinterface, full Guava with its annotation jars, and kotlinx atomicfu. They are listed in config/dependencies/allowlist.txt with the result of a network-API scan: only Guava's Resources.UrlByteSource can open a connection, and Nook never calls it.

Consequences:
- A file needs twice its size free (partial file and vault copy) plus a 64 MiB reserve; without it the item waits with "Not enough space".
- The receiver learns the size, kind and media type before accepting.
- A broker or relay sees only session-sealed frames, as before.
- The sending phone keeps its vault file until Done; deleting it before then makes the transfer unavailable on the partner's side.
- A Request the partner never answers keeps that item "receiving" until the session ends; the next session resumes it.
- Declining while no session is up fails the offer here only; the partner's copy stays waiting.

## ADR-069 — Vault screens, Cover and lock now, and deleting attachments with their message (M6)

Status: Accepted (M6, 2026-12-23).

Context: M6 asks for vault screens, secure delete and export with confirmation. INTIMATE_MEDIA_PROTECTION.md asks for crypto-shredding of all vault items and of chat message deletion (FR-MEDIA-8), a gallery-origin warning and an offer to delete the original (FR-MEDIA-9), a "Cover and lock now" action two taps from anywhere (FR-MEDIA-16), export off by default with re-authentication and a warning (FR-MEDIA-17, P1), and a once-only notice before the first media send (section 6). UX_SPEC.md 3.7 says opening any vault item requires the lock to be fresh "within the configured window" and asks for multi-select delete or export. Features never import other features, so feature:vault cannot use feature:lock.

Decision:
1. **The vault lists finished items only.** The grid shows complete attachments that have a vault file, by kind (photos, videos, voice notes, files) and by sent, received or both, newest first. It never shows view-once items or deleted messages. Pages use a (created_at, id) keyset on index_attachment_kind_created: 60 per page, at most 2,000 held at once. Thumbnails are shown blurred (FR-MEDIA-3).
2. **Fresh lock.** Opening an item needs an authentication (unlock or re-authentication) within the last 5 minutes, measured on boot-elapsed time so a changed wall clock cannot stretch it. Otherwise the system prompt asks again, with the same authenticators as the app lock (ADR-037). Every failure is a refusal. The app passes the check in as a LockFreshness value (core:media), so no feature imports feature:lock. The same check guards the chat viewer for protected and view-once items (security review M6). 5 minutes is the "configured window" until a setting exists.
3. **Delete is crypto-shredding on this phone.** The row with the wrapped key and thumbnail is deleted, the WAL is checkpointed and truncated, then the file is shredded (UnlockedStorage.shredAttachment). The chat message stays and shows "No longer on this phone"; the partner's copy is not touched. Multi-select by long press deletes several items.
4. **Deleting a message shreds its attachment on both phones.** A local delete and a delete that arrives from the partner both crypto-shred the message's attachment. A transfer still moving it is stopped first (TransferEngine.release), and the partner is told with Abort. release returns at once for an item that is not moving; for one that is, it waits at most 2 s. The loop usually answers within one chunk's work, but not while it decrypts a finished file into the vault: then the shred goes ahead and the open file fails closed (an authentication or I/O error). Previously the message was marked deleted while its file and key stayed.
5. **Export (FR-MEDIA-17).** Off until "Allow export" is turned on in the vault options. Then each export takes three steps: a plain warning that the copy leaves Nook's protection, device authentication, and the system's "save as" screen (Storage Access Framework, no storage permission). Photos and videos go through the metadata stripper again on the way out, in case a modified partner app sent them uncleaned. A document left half-written by a failure is deleted where the provider allows it. The item is then marked exported, and the viewer says so. Multi-select export is not offered: each copy is a separate, deliberate step.
6. **Cover and lock now (FR-MEDIA-16).** A small "Lock" tab sits on the end edge of every unlocked screen, above a running call. The first tap shows "Cover and lock now"; the second turns the call's camera and microphone off and locks at once. The armed tab folds back after 4 seconds, so a single stray touch never locks. A dialog is a window of its own, so every full-screen dialog that can show private media (the chat viewer, camera and send preview, the vault viewer) carries the tab too (security review M5). Shake is part of the panic gesture (FR-SEC-6, M10).
7. **Gallery origin (FR-MEDIA-9).** The first time the person picks from the gallery, a notice says that gallery copies may already be in cloud backup and offers Nook's camera instead. After a gallery or file item is sent, Nook offers to delete the original. It asks the system first (MediaStore.createDeleteRequest on API 30 and later, with the system's own confirmation), then a document delete. Where Android refuses, for example for photo picker addresses that are not media store items, the dialog says to delete it in the gallery app.
8. **First media send (section 6).** The send preview keeps Send disabled until the once-only notice has been acknowledged. The notice covers what is protected, what is not, and the two habits.

Review fixes (security and protocol reviews of M6):

9. **Transfer keys at rest.** The database key needs no user presence, but the vault key needs an unlocked device. So, from the moment a partial file holds a received item's sealed chunks, the database keeps that item's transfer key only sealed under the vault key: XChaCha20-Poly1305, associated data L(`nook/v1/vault/transfer-key`, attachment id). It is written in the same statement that names the partial file, so "partial_file_name is set" means "transfer_key is sealed". The plain key from the offer stays only until the transfer starts, when no ciphertext of the file is stored yet (security review H1).
10. **View-once is consumed as it opens.** A partner's view-once item is marked consumed and ViewOnceOpened queued before the viewer shows anything. The viewer keeps what it opened with, and its file is crypto-shredded when the viewer goes, however it goes. A consumed item can never be opened again, even while its file exists. After every unlock, before anything is shown, consumed view-once items whose files are still there are shredded (security review H2).
11. **Done is owed.** Done is persisted with the completion and sent again at the start of each of the next 4 sessions (the 32 newest). A ViewOnceOpened from the partner also completes the sender's item and shreds its copy (protocol review H2).
12. **Old partners and early frames.** Types 8 to 10 wait for the partner's feature bits (protocol review H3): offers are passed over and re-read when the bits arrive, a ViewOnceOpened notice holds the changes behind it, and both are released as soon as the bits arrive, with or without the attachments bit (re-review M3). The session layer marks the chat link up before it hands over frames that came early, and a transfer frame of the session that is up now brings its link in first, so an early Request is never dropped (protocol review H1, re-review M1).
13. **Stalls, pause and cost.** Every 10 s while something moves: a receiver with no chunk for 30 s (90 s during a call) asks again (3 times, then waits for the next session); a sender with no Ack or Request for 60 s stops serving, unless a sealed chunk is still waiting for room in the channel. After any Request the receiver ignores chunks until the one it asked for, so chunks of an earlier stream in flight are never taken as corrupt (re-review H1); an Ack past the current stream moves it on (re-review L1). A sender serves at most 8 Requests per item until an Ack reaches new ground, counted for at most 64 items. A stall Request or an owed Ack that finds no room is retried at the next check without spending an ask (round 3). Pausing incoming media stops a running transfer at its next chunk: the person's choice reaches the loop through a flag, not behind queued input, and wakes are never lost to a full queue (security re-review M1). Looking for the next item runs only when work may have changed, and a partial file is synced to disk only before an Ack (protocol review M2 to M4, security review M2). Acks, owed Dones and stall Requests make one send attempt and never hold the loop waiting for room (re-review L3).
14. **Leaving the vault.** Export refuses a photo, video or voice note in a format the stripper does not know, rather than copying it raw; only items filed as Files leave as they are (security review M4, re-review L7). The MP4/MOV stripper works on allowlists at every level it walks: at the top only ftyp, moov and mdat keep their contents and padding is zeroed; inside moov, trak, edts, mdia, minf, dinf and stbl only structural children are kept, and handler names are zeroed; a sample entry keeps only codec configuration boxes and loses its compressor name; a data reference must be self-contained, and its payload is zeroed; a track has one mdia and one handler (security re-review round 3). It accepts only video and sound tracks and refuses fragmented files, because the samples of any other track (timed metadata such as a GPS track, text, timecode) sit in mdat, and per-fragment boxes are not walked (security review M9, re-review M2).
15. **Plaintext temporary files.** The temporary directory is shredded at every lock and after every unlock. An unfinished voice note is shredded when its bar goes; a camera recording that fails is shredded at once; an import that was started always cleans up its input, even if the screen goes first. In-app video recordings stop at 1.5 GiB or 30 minutes (security review M7, M8).

Consequences:
- Opening the vault more than 5 minutes after unlocking costs one extra prompt.
- A partner on an older build that does not shred on delete still keeps its copy; this phone cannot force it.
- Exported copies are outside Nook's protection by design, and the app says so before each one.
- Whether the photo picker's addresses can be deleted depends on the Android version and device. Where they cannot, the person is told to delete the original themselves. This needs checking on physical phones.
- The coded video and audio streams themselves (for example SEI messages inside H.264 or HEVC) are not examined; Nook's own camera writes no location there.
- Videos with any track other than video and sound (timed metadata, text, timecode: GoPro, some iPhone and action-camera files) and fragmented MP4 files cannot be sent; Nook's own camera writes neither.
- A received item's plain transfer key exists in the database between the offer's arrival and the start of its transfer. Someone who copies the database then and keeps the copy could open the partial file later, if they also obtain it.
- Transfer keys of the items moving at the moment of a lock stay in memory until the next file operation fails (threat model section 4.5).
- The sender keeps its own copy of an outgoing item's transfer key plain in the database (under the database key only) until Done or Abort arrives. With a copy of the sender's database, someone who also obtains the receiver's partial file, whose chunks are sealed under that same transfer key, could open what that file holds.

## ADR-070 — Stickers: canonical WebP in pure Kotlin, hash-first over the transfer channel, procedural built-in packs (M6A)

Status: Accepted (M6A, 2026-12-23). Resolves ADR-014. Amends ADR-013 for M6A.

Context: STICKERS.md asks for static and animated stickers in a canonical WebP form with bounded, streaming conversion, an editor, packs, a tray, hash-first transfer, sensitive stickers and locked packs, and built-in starter packs. ADR-014 left the animated encoder open. ADR-013 left the minimum API at 26 and asked for a software decoder for API 26 and 27 if it stayed there. Features never import features, yet chat and the vault both open the sticker screens.

Decision:
1. **Encoder (resolves ADR-014).** Each frame is encoded by the platform (`Bitmap.compress` to lossless or lossy WebP, the deprecated WEBP format below API 30). A small pure-Kotlin muxer (core:stickers `AnimationWriter`) wraps the frames in a VP8X/ANIM/ANMF container. No native library and no new dependency. A static sticker tries lossless first, then lossy quality in a binary search (at most 6 encodes). An animated sticker searches quality over at most 5 passes and then steps the canvas down 512, 384, 256. If it cannot meet the hard cap it fails with MEDIA_SIZE_LIMIT_EXCEEDED and the editor suggests a shorter trim. One conversion runs at a time (a mutex, on the Default dispatcher). Frames are decoded, drawn and encoded one at a time, so memory does not grow with frame count. Out-of-memory becomes MEDIA_SIZE_LIMIT_EXCEEDED. The size estimate encodes at most 3 sampled frames.
2. **Decoders are ours and total.** GIF input is read by a pure-Kotlin decoder: bounded screen and frame sizes, bounded LZW, at most the frame cap after trim and subsampling, interlace handled. WebP input from the partner is read by `WebPContainer.inspect`: RIFF bounds, chunk sizes checked before any allocation, a canvas within 512 by 512, frame count and length within the caps. Both return a value or a typed error.
3. **Identity and storage.** A sticker's identity is the SHA-256 of its canonical bytes. The sticker table owns the file: one vault file per hash under its own key, with associated data bound to `file_id` (`sticker-<hex>` for a sticker made here, the attachment id for one received). Packs, favourites and chat messages refer to it by hash. An attachment row of kind Sticker has no vault file of its own. A sticker nothing refers to (no pack, not a favourite, no chat message) is crypto-shredded by `collect`. It runs after message deletes, after each expiry sweep that removed something, after pack removal, and after unfavouriting. Schema 6 adds the four sticker tables (DATA_MODEL.md).
4. **Wire (PROTOCOL.md sections 6.2, 7 and 13).** Chat type 11 Sticker carries hash, format, size, canvas, frames, duration, up to 3 tags, and a fresh transfer key. It is sent only when the partner announced feature bit 18 STICKERS (and 17 ATTACHMENTS). No protocol minor bump is needed, because a partner without the bit never receives it. Hash first is expressed with the existing transfer messages rather than new StickerHave and StickerNeed types. A receiver that already holds the hash answers Done without a Request, so zero bytes move. Otherwise Request is the "need". Received bytes must parse as WebP and match the offer's canvas, length and animation flag (the frame count is not compared: the attachment row does not hold it, and the library stores the count read from the bytes). The description read from the bytes, not the offer, is stored. Anything else is corrupt: the item is shredded and refused. Stickers are fetched first and without a tap, but "Pause incoming media" holds them. **The optional pack reference is not sent**: which packs exist stays on each phone (STICKERS.md section 5 rule 3).
5. **Sensitive and locked.** A sticker made from a capture-protected source is sensitive. Sensitive is sticky, and a sensitive sticker is always sent capture-protected. It is shown as a card and is not decoded until tapped, never appears in recents, and needs confirmation to enter an unlocked pack. A locked pack is left out of the pack list, recents, favourites and search until biometric re-authentication (core:media `reauthenticate`). It relocks when the tray or pack screen stops and whenever storage locks. The in-memory sticker cache (12 MiB bytes, 24 MiB bitmaps, no disk cache) is emptied on lock and on relock. The editor and pack manager always block capture; the tray sits inside the chat window and follows its protection.
6. **Built-in packs: procedural art, rendered on the phone (deviation from STICKERS.md section 1.1 and COUPLE_UI_AND_ASSETS.md's build-time asset pipeline).** The six starter packs (92 stickers, 30 animated) are vector drawings written in Kotlin (core:stickers `builtin`, original Nook art). On first open of the tray they are rendered through the same converter and saved as read-only BuiltIn packs; the version is recorded so a new catalog re-installs. No bitmap ships in the APK, so there is nothing for the asset license file to list beyond the bundled fonts it already lists. Built-in packs cannot be renamed, reordered internally, merged from or added to (STORAGE_CONSTRAINT_VIOLATION). Their stickers can be copied to the person's own packs.
7. **Slots across features.** feature:chat declares `ChatStickers` (tray, save to pack, make) and feature:vault declares `MakeSticker`; the app fills both from feature:stickers. Neither feature imports another.
8. **API 26 and 27 (amends ADR-013 for M6A).** No software animated decoder is shipped. Below API 28 animated stickers show their first frame; from API 28 the platform `ImageDecoder` plays them. Animation is also limited by a budget (12 in the tray, 6 in chat), and pauses when the screen is not resumed or reduce-motion is on.
9. **Reordering by buttons (deviation from "reorder by dragging", STICKERS.md section 1.4).** Packs and stickers move with Move up and Move down. These work with TalkBack and switch access, which a drag gesture does not.
10. **Delete pack with undo.** A deleted pack disappears at once and is removed after 10 seconds unless Undo is tapped. Its stickers are then collected if nothing else refers to them.

Review fixes (security and protocol reviews of M6A):

11. **A Done proves the offer is stored.** On Done the sender marks the message Delivered in the same transaction that completes the item, and the outbox treats a completed own item as delivered. Before this, a hash-first Done that outran a lost Delivered left the message Failed for good (protocol H1).
12. **Finishing a sticker.** A message deleted while its sticker was being checked is Gone, not corrupt, and counts as no malformed frame (protocol M1). A library row deleted since the offer is rebuilt from the bytes, so the Done is true (protocol M2). Local storage trouble pauses the item instead of aborting it as corrupt (protocol L1).
13. **A sticker that can no longer be served fails on the sender** with its transfer key dropped, whether it went missing before the offer was sent or before the partner asked for it (protocol M3).
14. **Cost.** Deleting messages and the expiry sweep collect only the stickers of the removed messages, through the primary key (O(k log n)); the library-wide scan runs only after pack and favourite changes (protocol M4). Held stickers do not count against the 8 starts of one pass, and their Done gets one attempt, never holding the loop (protocol M5). A held sticker that arrives while a large file is being received is answered when that transfer ends.
15. **Nothing protected or disappearing becomes a sticker.** "Make sticker" and "Save to pack" are not offered for a message its sender protected, a view-once item or a message with a disappearing timer, in chat and in the vault. A sticker would outlive the protection and the timer, and the sender would not know (security H1, H2, M3). The partner's tags are not indexed on arrival, and search shows only stickers that have their bytes.
16. **Capture and locking.** The tray always blocks capture while it is open. Closing the tray or the pack manager locks locked packs again, as leaving the app does (security H1, M1). The sticker cache empties itself as soon as storage locks and overwrites the decrypted canonical bytes; decoded bitmaps are dropped, not recycled, since one may still be drawn behind the lock cover (security H3). Bounded reads overwrite their buffers on every path; a growing buffer's earlier copies are only dropped (security L4).
17. **GIF work is bounded.** Every frame must lie on the logical screen, and all frames of one GIF together decode at most 300 megapixels per pass. A 1080p GIF of 300 frames is refused (MEDIA_SIZE_LIMIT_EXCEEDED); typical sticker GIFs are a few hundred pixels wide (security M4).
18. **Smaller fixes.** A sticker made on this phone is spared by the collector for 30 minutes, so a save on its way to a pack or a message is never shredded (security L1). A sensitive cover is shown as a card in the pack list (L3). The library's usage line counts only packs the person can see (L5). A sticker whose file the startup sweep finds missing is no longer treated as held (L7).

Deferred (P1, STICKERS.md section 7): FR-STK-11 video clips (the editor refuses video with MEDIA_UNSUPPORTED_FORMAT), FR-STK-13 pack sharing, FR-STK-14 collaborative packs, FR-STK-15 background removal (ADR-016 stays Proposed), FR-STK-16 sticker reactions and overlays, and FR-STK-17 the storage manager. FR-STK-12 text stickers are covered by the editor's blank Words and Drawing canvases with three bundled fonts and outlines. "Keep original GIF" is not offered: the GIF stays in the vault only if it was sent as a GIF.

Consequences:
- Animated encode time on a mid-range phone, and STICKERS.md acceptance test 1 (a 10 MB, 300-frame GIF), are not measured on a physical phone. JVM tests cover the frame plan, the GIF decoder and the WebP container, and emulator runs cover a real conversion.
- A sticker made and then neither filed, favourited nor sent stays in the vault (encrypted) until a library-wide collect runs after its 30-minute grace; nothing runs one at unlock yet.
- The partner learns, from a Done without a Request, that this phone holds a sticker with that hash, for any hash it can name and send, including stickers in locked packs. Probing needs the exact bytes, and only the verified partner can send an offer. FR-STK-8 asks for hash first, so this is accepted.
- Stickers are fetched without a tap and reach the platform WebP decoder when shown; our container check does not parse the compressed bitstream (RISKS_AND_LIMITATIONS.md R36). Only the verified partner's phone can send them.
- "Make sticker" does not yet show the gallery notice of FR-MEDIA-9 when the source is picked from the photo picker (security L6), and a failed sticker send is not yet shown to the person.
- Built-in art is simple vector work, not illustrated assets. Replacing it means a new catalog version.

## ADR-071 — History checks: range digests inside the chat ratchet, each phone repairs only its own side (M6B part 1)

Status: Accepted (M6B, 2026-12-24). Amends PROTOCOL.md section 16 and HISTORY_AND_RESTORE.md section 2 item 3 for the digest exchange. Partner-assisted restore, buddy backup and encrypted export come in later parts of M6B under their own decisions.

Context: HISTORY_AND_RESTORE.md section 2 asks for a completeness check on every connection: compact per-day digests of message identifiers and attachment hashes, with a bounded repair of the days that differ, O(days) in steady state and O(differences) on repair. PROTOCOL.md section 16 sketched DayRepairRequest and DayRepairData. Rule 19 forbids application data under a static key, and rule 17 makes Delivered mean "persisted on the partner's phone".

Decision:
1. **Carriage.** History check messages are chat message type 12 inside the chat ratchet. They are sent only on a session where the partner announced Caps feature bit 19 (HISTORY), and accepted only on such a session (unlike shared sync, a type 12 does not link the check by itself arriving). core:history holds no keys and opens no channel. A new history message type or flag needs a new Caps bit, because an older partner refuses unknown ones as malformed.
2. **Pairing epoch (security review H1).** A message's identifier time is set by its sender's clock and is not trusted for safety (PROTOCOL.md section 6.2). So every message row carries `pairing_epoch`, stamped by a SQLite trigger on insert from a counter in the setting table, and every unpairing (`resetPairingData`) advances the counter. A check covers only the current epoch. A message kept from an earlier pairing is never listed, compared or sent again, whatever its identifier says. The migration cannot tell old pairings apart for certain. With no partner, every kept message becomes epoch -1; with a partner, so does every message created before the pairing time. Both choices err toward not sharing. On top of that, the migration records the highest message rowid (`history.legacy_rowid`): a row at or below it is compared but never repaired (sent again, re-offered or marked Delivered), so no message kept from before this version can reach a partner through a check (security re-review M1).
3. **Coverage.** A check also requires an identifier time at or after the later of the two pairing times, so both phones compare the same set. View-once items, disappearing items and System items are never covered. An own outgoing message is covered only once the partner acknowledged it (Delivered or Read); an incoming one always is. A message's day is the UTC day of the time inside its identifier, set once by its sender, so both phones agree on it.
4. **Tombstones are held (reviews: security H2, protocol C1).** A deleted message stays covered. "Delete" on the partner's message hides it on one phone and is never sent, so a check that dropped deleted rows would take it for a loss and send the content again every session. Consequence: a check does not repair a deletion the partner missed. Deletions travel only through chat's own change log. Tombstones must be kept while their pairing is current: a future tombstone collection must not drop covered rows.
5. **Digests.** The digest of a set is its count and the XOR of 16-byte item hashes, where an item hash is a truncation of `SHA-256("nook/v1/history/item" ‖ identifier)`. Days add up to ranges in any order. Identifiers are primary keys, so no set holds one twice. A digest only finds differences between honest phones. A hostile partner could make any digest match, but gains nothing that withholding messages would not give it.
6. **No attachment hashes (deviation from section 2 item 3).** Whether an attachment's bytes are on a phone legitimately differs, because the person may pause or decline incoming media (section 2 item 2). Comparing them would report differences that are not errors. An attachment's message is compared like any other, and its bytes are repaired by offering the item again.
7. **Ranges, not single days (deviation from "per-day digest").** The opener sends one digest of the whole coverage. A differing range is split into at most 16 parts. A differing single day is listed: identifiers with a "written by me" mark, in pages of at most 400. This is one message in steady state, and about four rounds from ten years down to a day.
8. **No content in history messages (replaces DayRepairData).** A check carries only identifiers and digests. Each phone repairs only its own side, through paths that already exist:
   - **Lost by the partner.** An own covered message the partner does not list in two checks goes back to Queued. One sighting could be a message crossing the link, so it is only remembered, in memory, bounded (a restarted app starts counting again). The message must be older than 2 minutes and acknowledged more than 2 minutes ago. Chat's outbox then reads again from the oldest message put back, once per settled check, not from its start. An attachment is offered again under a fresh random 32-byte transfer key, only while its encrypted file is still on the phone (for a sticker, while the sticker library holds it), and only after its message was put back, so no key is minted for a message that is not sent.
   - **Held but unacknowledged.** An own message the partner lists, which this phone still holds as Queued, Sending or Sent, becomes Delivered, deleted or not (only its state changes). The partner's list says it persisted the message (rule 17). A Failed message stays failed.
   - A phone never sends the partner's messages back, never undoes a deletion, and never changes a message the partner did not write about. Every repair statement checks the covered rule again in its own transaction.
9. **Turns.** Only rank 0 sends Start, 10 seconds after the chat is ready and again every minute (at most 10 times) until the partner's Digest arrives. A Start that reaches the partner before this phone's feature bits is dropped there (item 1). Only rank 1 accepts Start, once, and it ignores repeats. Nothing else is accepted before Start. A day is listed at most once per session. Answer pages come only for days this phone asked about, at most 2 asked days wait at once, and newest days go first. A day the answering phone does not compare is answered with one empty "not compared" page, from which nothing is repaired: outside its coverage, more than 6,400 messages, or dropped because a page came out of order. A page out of order drops its day for the session. Anything else out of turn stops the check.
10. **Bounds** (`HistoryLimits`). Per session, received: 256 digests, 1,024 pages, 2,000 repairs, at most 4 days being collected. Waiting: 256 digests and 64 other messages, counted apart. Per session, sent: 2,048 messages and 16 MiB. A day of more than 6,400 covered messages is not compared item by item.
11. **Best effort.** A check that hits a bound, receives something out of turn, overflows its waiting bounds, or whose session chat reports as possibly lossy (a port resync) stops quietly. The rest of its messages are dropped and the next session starts over; the chat session is never ended for it. Only a malformed payload, which an honest partner never sends, ends the chat session as a security failure.
12. **Caching.** Whole days' digests are cached in `history_day`. Triggers on `message` (insert, delete, and updates of state, kind, view-once, the disappearing timer and the epoch) record the first 7 characters of the identifier in `history_dirty`. That prefix is 33 bits of time, so one or two days. While 4,096 marks may wait (checks cannot run, for example with a partner whose app has none), a write drops the whole day cache instead of adding a mark, and no computed day is stored. The bound is the span of the marks' rowids, O(log n) per write. The first day of the coverage is partial, so it is computed once per write-free stretch and never stored. The triggers are dropped and created on every open and by the migration. The covered read keeps every term off the secondary indexes (unary `+`), so it is always a primary-key range; an instrumented test checks the plan.

Consequences:
- A message that only one phone ever held, and that its writer then lost, cannot be repaired by a check. Partner-assisted restore (M6B part 2) covers a lost phone.
- A deletion that never reached the partner is not repaired by a check (item 4).
- Repair of a lost message takes two sessions.
- A partner learns the identifiers and "written by me" marks of the messages on a differing day. It already holds them, unless it lost them.
- Clock skew: a message written by the phone with the slower clock just after pairing can fall before the later pairing time and is never checked. Skew of more than a day can put a fresh message outside the receiver's coverage until its clock catches up.
- On an install upgraded from 0.8.0 or earlier, a message of an earlier pairing that a clock running ahead dated after the current pairing time stays covered, so its identifier and mark can be listed to the current partner (metadata, not content). It is never sent again (item 2). The epoch closes this for every pairing from this version on.
- A missed "delete for both" is not repaired by checks (item 4). Repairing it needs telling a local hide apart from a deletion for both (a local-only marker), so that the deletion state can enter the digest without the C1 loop. This is a follow-up, not a regression: no released version had history checks.
- Performance is measured with JVM tests (the second check of an unchanged 400-day history reads four pages) and a query-plan test, not on a physical phone with a large history.
- Intimacy Mode (M9G) must keep its rows out of `message`, or exclude them from the covered rule, under rule 18.

## ADR-072 — Partner-assisted restore: restore invitation, identity swap after the linger, message pages inside the chat ratchet (M6B part 2a)

Status: Accepted (M6B, 2026-12-24). Implements HISTORY_AND_RESTORE.md section 3 for messages and amends PROTOCOL.md section 16 (RestoreInvite, RestorePage, RestoreAck, RestoreComplete). Attachments, stickers, shared collections, sealed items and the call log come in later parts under their own decisions.

Context: HISTORY_AND_RESTORE.md section 3 lets a partner who lost their phone get the history back from the other phone, only with the source phone's explicit approval and a mandatory SAS (rule 17). The pairing protocol (ADR-042 to ADR-047) refuses to pair while a partner exists, keeps exactly one partner row, and a pairing reset (`resetPairingData`) ends the chat ratchet, shared collections and the history coverage (ADR-071). Rule 19 forbids application data under a static key.

Decision:
1. **Restore invitation.** Same 112-byte body as a pairing invitation (PROTOCOL.md section 2.5); the text prefix is `NOOKR1:` and the checksum label is `nook/v1/pair/restore-invitation`, so a restore code never parses as a pairing code and the reverse. The pairing secret is the one-time restore token; expiry is 30 minutes, like any invitation.
2. **Creating one (source).** Only with a Verified partner, only after the device credential or biometric prompt (fresh, not a recent unlock), from Settings, "Help your partner restore". The screen states: "This will give the new phone a full copy of your private history." The old partner stays paired and working while the code is out; "Cancel" ends it.
3. **Pairing while paired (source).** The restore pairing runs the normal handshake (ADR-042) and SAS comparison, but the new identity is not pinned in the partner table while comparing: it lives only in the wrapped pairing state. An abort or a mismatch leaves the old partner untouched. The joining phone must have no partner.
4. **Identity swap after the linger (source).** When both confirmed, the source lingers 60 seconds as usual (ADR-047 item 4). A proven abort during the linger discards the attempt and changes nothing. When the linger ends, one transaction:
   - blocks the old identity (revoked list; it can never open a session again, HISTORY_AND_RESTORE.md section 4);
   - writes the new identity as the Verified partner, keeping the original pairing time, so the history checks keep their coverage;
   - deletes the chat ratchet records (a new identity needs a new ratchet; queued messages go to the new phone, the same person by SAS);
   - keeps messages, the pairing epoch, shared collections and the vault: this is the same relationship, not a new pairing;
   - resets the chat settings bound to the old ratchet (read position, read receipt sent, disappear timer) and stamps the time changes were sent as now;
   - adds the permanent chat line "Safety code changed: your partner restored their history", stored as an own Delivered System row whose body is a stable code, so it never becomes the read position sent to the partner;
   - records the restore as approved for that identity (the restore source state) and sets the shared hold (item 10).
   The transaction refuses, and changes nothing, when there is no Verified partner, when the new identity is the old one, or when the new identity is revoked.
   A linger that ends while the app is locked is committed at the next unlock, like a normal linger.
5. **Requester.** A phone that joined with a restore code records the restore as expected from that partner. It accepts restore pages only from that partner, only until the restore completes or is cancelled.
6. **Carriage.** Restore messages are chat type 13 inside the chat ratchet, sent and accepted only on a session where the partner announced Caps feature bit 20 (RESTORE), with the strict port rule of ADR-071 item 1. Each message is at most 9,000 bytes, so a page always fits one maximum text. Source and requester each refuse type 13 unless their restore state names the current partner.
7. **Flow.** The source sends Plan (message count), then Pages newest first: each page holds whole messages, older than the previous page's last. The requester imports a page in one transaction, idempotently by identifier, then sends Ack with the page's sequence number and its oldest identifier. At most 4 pages are unacknowledged. The source stores the acknowledged cursor, so an interrupted restore resumes from the last committed page in the next session. After the last page, once every page was acknowledged, the source sends Done; the requester ends its state, records "History restored" and answers Done; the source then ends its state and records the same line. A phone whose state does not name the partner answers a Plan, Page or Ack with one Cancel per session (a stale restore heals), and a Done with one Done per session (the answer to an earlier Done was lost).
8. **What a page carries.** Identifier, direction (as seen by the requester), kind, creation and edit times, flags (edited, capture-protected, reply), reply identifier, body, and read state. The direction is transformed by the source; read state is conservative: the requester's own messages are Delivered, or Read when the source read them; the source's messages are unread unless the source's own copy is Read.
9. **What is not restored.** View-once items (opened or not), disappearing messages, deleted messages (either deleted for both, or hidden by the source), System lines, and in this part every message with an attachment or a sticker. Messages from an earlier pairing (epoch, ADR-071 item 2) are never sent; messages kept from before schema 7 belong to epoch 0 and are sent while that is the current epoch. Own messages not yet acknowledged by the partner are not sent: they reach the new phone through the outbox. The requester's screen says what is not restored.
10. **Shared collections are held.** A restored phone starts with an empty shared log; its new counters would collide with its old operations and its rank may change. Until shared restore exists, both phones keep their shared collections and do not sync them after a restore (a stored hold, set on the source by the swap and on the requester when it verifies), so nothing is lost or corrupted. Shared sync stops at its start with PEER_STATE_DIVERGED while the hold is set. The hold is released by the part that restores shared collections.
11. **Cancel.** Either phone can cancel; the source stops sending and both drop the restore state. Imported pages stay.
12. **Bounds.** Per session: received 4 waiting pages, 64 other waiting messages; pages of at most 9,000 bytes; at most 400 messages per page; resumable cursor; the import is O(page) per page and O(log n) per message.

Consequences:
- Restoring needs the source to still be paired with the lost identity. A source that already unpaired cannot restore that history to a new pairing (the pairing epoch has ended).
- Until the later parts: photos, videos, files, voice notes, stickers, reactions, shared collections, sealed items and the call log are not restored, and shared collections do not sync between the two phones after a restore.
- Restored messages are not compared by the history checks on the restored phone until its coverage includes them (its pairing time is the restore time).
- The optional security delay (FR-HIST-6, P1) and the scope choice are not built yet.
- A leaked restore code alone moves nothing: the person holding the source phone must also compare and confirm the safety words, and the code expires in 30 minutes and works once.
- Restore state is pairing-scoped: an unpairing on either phone ends it.

Amendment (2026-12-24, after the security and protocol reviews of part 2a; before release):

13. **Restored messages are of this pairing.** On the restored phone every restored message predates the pairing time, so chat treated it as an earlier partner's: deletions, edits, reactions and receipts on it were dropped silently in both directions, which broke "delete for both" for the whole restored history. Chat now decides "this pairing" by the pairing epoch (ADR-071 item 2): the message's epoch is current, and either it was created at or after the pairing time, or it was written after epochs existed (a restore's import). An earlier partner's messages (an older epoch, or legacy rows from before epochs) still never qualify.
14. **The code's kind is bound into the handshake.** The restore and pairing checksums are unkeyed, so anyone relaying a code could switch `NOOK1:` and `NOOKR1:`. TH1 now uses the label `nook/v1/pair/restore-transcript` for a restore code. Phones that disagree about the kind derive different transcripts, and key confirmation fails before any safety words are shown. Pairing codes keep the original label, so pairing with older builds is unchanged.
15. **Nothing keyed to the lost phone outlives the swap.**
    - The call coordinator's room policy includes the Verified partner's identity. When it changes, the call and any session are ended, and listening (keyring, room topics, relationship secret) is closed and rebuilt for the new identity.
    - The restore engine binds each chat link to the partner it was opened with, and neither sends on nor answers a link whose partner has since changed.
    - The swap transaction records a mailbox wipe owed, outside the pairing scope. The call coordinator crypto-shreds the mailbox and only then clears the debt, so a status flow that skipped the old identity on a cold start still wipes.
16. **The swap keeps what the restore needs, inside its transaction.** It copies the old pairing time to the new partner (no read outside the transaction) and saves chat's read position before resetting it. The restore's read state uses the later of that saved position and chat's current one. It also records the swap time.
17. **Changes that overtake their message are sent again.** When the source ends a restore, it moves chat's "changes sent" mark back to the swap time. Edits, deletions and reactions made since then are sent again; each is idempotent on the receiver. A deletion that reached the restored phone before its message was imported therefore applies once the message is there.
18. **Rounds and an Ack watch instead of a stall.**
    - Plan carries the next page's sequence number, and the source starts a round from its stored cursor when no Ack arrived for 60 seconds (at most 20 times a session).
    - The requester takes pages only after a Plan and in order. After a gap or a failed import it waits for the next round, instead of stopping the session.
    - A round with nothing left below the cursor sends only Done, so a lost answer to Done ends in "History restored", not "Restore cancelled".
    - A Plan for a phone with no restore is not answered.
    - The source reads at most 200 rows for one page.
19. **A Cancel is never lost.** A Cancel that cannot be sent now is stored and sent first in the next session, so both phones end the restore (item 11).
20. **The source refuses before the words.** When the comparison starts, the source checks that a Verified partner exists. It also checks that the joining phone is not that partner: the lost phone joining its own restore code is a security failure. Either way it aborts with proof before the new phone commits.
21. **The requester takes only history.** It drops any item whose identifier time or creation time is not before its own pairing time. Such an item cannot be history from before the restore, and it could push this phone's own message identifiers into the future, or be sent later as this phone's own message.

Amendment consequences (open, for owner and security sign-off; each is a limitation, not a weakened control):
- **The approval gate lives in the screen that calls the pairing coordinator.** It is a fresh device credential or biometric prompt, and it accepts class 2 biometrics on Android 9 and older (the vault's rule). No Keystore operation binds the restore code to the authentication.
- **Revoked identities.** The revoked list keeps the 16 newest. An identity blocked by a restore can drop off it after 16 later blocks.
- **No backing out after confirming.** Once the source confirms the words, the swap commits when the linger ends. The source has no cancel during the linger, and the security delay (FR-HIST-6) is not built.
- **A swap that cannot be read back is dropped.** A linger record that cannot be read after its deadline is discarded without telling the source, and the new phone then waits for a restore that never comes. It can be removed and the restore started again.
- **Restore pauses during a call** (amended after the protocol re-review, R2). While a call is active the source sends no pages, so restore never competes with call audio (CALL_QUALITY.md principle 1, rule 16); a restore on a couple who are always on a call therefore waits for the call to end. A chat resync no longer stops the session's restore (R1): the requester waits for the next round instead. The pause follows the latest call state, however the signals interleave, and the final Done still passes during a call.
- **The compare and linger window is not restorable.** Messages exchanged with the lost phone between the start of the comparison and the swap are new to that pairing, not history, so the new phone drops them (item 21).
- **A Done answered while the source is locked is lost.** It is sent again with the next round or session.
- **The link binding is approximate.** A chat link is bound to the partner read when the link came up, not to the identity its session authenticated. The call coordinator's teardown on an identity change closes the gap.
- **Progress can stop short of 100%.** The new phone counts only messages it did not already hold, so its progress can end below 100%.

## ADR-073 — Restore of attachments and stickers: media items in restore pages, derived restore transfer keys, the new phone pulls over the transfer channel (M6B part 2b)

Status: Accepted (M6B, 2026-12-24); the serving window and the batch acceptance are open for owner and security sign-off. Extends ADR-072 (restore of messages) to photos, videos, voice notes, files and stickers (HISTORY_AND_RESTORE.md section 3 step 7). Shared collections, sealed items and the call log stay for part 2c.

Context: part 2a restores text only. Each phone keeps attachments in its vault: an own item's transfer key is cleared once the partner has it (ADR-068), and the transfer engine serves only own outgoing items not yet delivered. Received items cannot be served at all. Restored rows predate the new phone's pairing time, and the transfer engine still decided "this pairing" by creation time. INTIMATE_MEDIA_PROTECTION.md, which overrides every other document, requires acceptance of incoming media by default (FR-MEDIA-6).

Decision:
1. **Carrier.** Media items ride in the same restore pages (chat type 13), gated by a new Caps bit 21 `RESTORE_MEDIA`; a source sends them only to a partner that announced it. Item kinds Photo, Video, VoiceNote, File and Sticker are added to RestoreItem, with the metadata the new phone needs (size, media type, content hash, dimensions, duration, a sanitized name for files, the small thumbnail, the capture-protected flag, and for stickers the sensitive flag) and, when the source holds the file, the item's transfer key. The worst-case item stays under the 9,000-byte message bound. Two messages are added: MediaPlan (item count and byte total, for the space warning) and MediaDone (the new phone holds or gave up every restored file).
2. **Restore transfer keys are derived.** The source draws one random 32-byte restore secret per restore and stores it sealed under the vault key, bound to the partner's identity hash. An item's key is HKDF-SHA256(secret, label "nook/v1/restore/transfer-key" plus its message identifier). A page sent again carries the same key, so a skipped duplicate never leaves a stale key. Deleting the one secret destroys every restore key (crypto-shredding), and a new restore has a new secret, so a chunk index never repeats under one key with different content. An own item whose live transfer key still exists is sent with that key, so both phones always agree.
3. **The new phone pulls.** Restored attachment rows are imported with the new source value `Restored`, not accepted, and the transfer engine's receiver pulls them over the transfer channel exactly as it pulls live offers: chunks stay sealed in the partial file, are decrypted as a stream into the vault, and the SHA-256 must match the hash the page carried (authenticated by the ratchet). A mismatch is corrupt: the partial file is shredded and the item fails. On completion the row takes the source Sent or Received from its direction, so the vault's filters stay correct.
4. **Acceptance is explicit (FR-MEDIA-6 unchanged).** Nothing is fetched until the person accepts: one tap on an item, or "Restore photos and files" on the restore banner, which accepts every restored item at once after showing the count and total size. It is off until tapped. "Pause incoming media" holds restored items too. Before acceptance an item shows only the blurred tiny preview, as any incoming offer.
5. **The source serves without touching its rows.** When a Request names an item that is not an own pending item, the transfer engine asks core:history for a restore key. One exists only while a media grant names the current Verified partner and the row is restorable media whose file this phone holds. The source re-seals chunks from its vault file (or the sticker library file) under that key. Errors only send Abort; the source's own rows are never failed or completed by a restore.
6. **The grant is time-boxed and visible.** It starts with the restore and ends at MediaDone, on Cancel, on unpairing, or 14 days after the swap, whichever comes first. While it lasts, the source's banner says the new phone can still fetch photos and files, with "Stop".
7. **Order and calls.** Text pages first; media is fetched newest first, after any live incoming item. No restored item is fetched while a call is active (rule 16); a running one stops at its next chunk when a call starts.
8. **Exclusions.** As for text (current pairing, not deleted, not view-once, not disappearing, own items only once delivered). An item whose file the source no longer holds (never downloaded, declined, deleted from the vault) is sent without a key and shown as "Not on your partner's phone".
9. **Stickers by hash.** A sticker item names its hash and format; the new phone's library records it as offered, sensitivity only ever going up. The usual hash-first rule applies: a sticker already held is never fetched. Pack membership and tags are not restored (ADR-070); locked and private packs need the buddy backup.
10. **This pairing by epoch.** The transfer engine decides "this pairing" with the epoch rule of amendment item 13, like chat, so restored rows can be accepted, declined, aborted and acknowledged.

Consequences:
- Files the source no longer holds cannot be restored; the new phone says so per item.
- The serving window is up to 14 days after the swap (owner sign-off): an authenticated partner can fetch history media it already had during that time. It is bound to the identity, sealed under the vault key, visible and stoppable.
- Batch acceptance accepts every restored item with one tap after showing the count and size (security sign-off).
- The new phone's plain transfer keys sit in the encrypted database until each file completes, as for live offers (ADR-069).
- Hash-first lets the source learn which stickers the new phone already holds.
- A large restore needs free space for the files plus the transfer margin; the new phone warns below the MediaPlan total.
- Not measured on physical phones.

Implementation notes (as built):
- A source that holds no restorable files opens no grant and sends no MediaPlan, so it never shows a "Serving" banner for nothing; MediaPlan counts only files it holds. MediaPlan goes once per session, before that round's Plan, and only while pages remain.
- A grant that ended is never opened again for the same restore: MEDIA_ENDED records the swap time it ended for, and survives the grant's own keys. Without a stored swap time no grant opens.
- The new phone sends MediaDone only after its text restore is done, so a check before any media page arrives cannot end the grant early. It sends it once a session in up to three sessions, since one handed to a link that drops is lost; MediaPlan and MediaDone are sent and heard only on a session where the partner announced bit 21.
- Ending a grant changes a generation counter the transfer engine checks before every chunk it serves, and its end time is checked too: Stop, Cancel, MediaDone and expiry stop a file being served before its next chunk.
- A Request the source cannot answer now (storage locked, or a call on the source) gets no answer, never Abort, so the new phone asks again later and nothing fails for good. Pages are not sent without keys while a grant lives but its secret cannot be opened.
- Cancel on either phone, and the horizon, give up every restored file still to fetch, chosen or not: its key is dropped, and the transfer engine shreds any partial file and clears its name. The shredding runs on a give-up signal and at start, with or without a session, never on every wake; a name is cleared only once its file is gone.
- A call on the source stops a restored file being served before its next chunk, without Abort, so it resumes after the call.
- A "Stop" that storage refused (locked) is kept in memory and applied at the next event; Refresh follows every unlock.
- A "Stop" not yet stored refuses every Request and stops streams at once. Import marks the media phase from stored keyed rows as well as from MediaPlan. Restored Dones are sent once, never owed, so they cannot push a live item's owed Done out of its bounded list.
- Known limits, accepted for now: cancelling after the text restore is done is not offered (the person skips items one by one, or lets the 14 days pass; the source can tap "Stop"); a restore secret that can never be opened (a vault key changed) looks like a locked one, so serving waits until the grant ends; an authenticated new phone can ask for more than 64 different items in turn, each costing one vault open and HKDF, but only within the grant the source sees and can stop.
- Unpairing and the identity swap delete the grant's settings directly; a file being served then stops because the transfer session ends with the pairing, not through the grant's generation.
- A live offer accepted while a restored file is being fetched goes first; the restored one stops with its partial file kept and resumes after.
- A restored sticker the library holds already settles at once, with nothing to fetch.
- Derived keys are wiped once the page item holds its own copy; the new phone shows a partner's file name without format characters, as for a live offer.
- Schema 8 adds index_attachment_restored (source, accepted, created_at, id) for the restored-file queries.
- The new phone keeps its own horizon, 14 days after its first MediaPlan (never earlier than the source's end). After it, restored files nobody chose are given up with MEDIA_FILE_UNAVAILABLE, and MediaDone follows.
- A round that carries media tags its cursor "m:". A text-only cursor (an older build) restarts a media round from the newest; duplicates import nothing.
- The banner shows the count and size, not a free-space comparison; the per-item transfer still checks space before it starts (PROTOCOL.md section 7) and waits with "Not enough space" when short.
- Skip ("Decline") on a restored item fails it on the new phone and sends Abort. On the source, an Abort fails only rows still in transfer (Pending or Transferring): a live own offer of that id, or an incoming offer the partner, as its sender, may cancel anyway. Stored copies (Complete) are never touched.
- The serving query requires the message's attachment row. The engine then finds the file by the attachment id the query returned and checks that row's content hash against the query's, which guards against the row changing between the two reads rather than adding an independent check.

## ADR-074 — Messenger conventions for the app shell and chat, Nook's own identity kept (UI redesign)

Status: Accepted (2026-12-24, at the owner's request: "a genuinely good, convenient UI, Telegram-like preferably"). Amends UX_SPEC.md sections 2, 3.3, 3.4 and 3.6. COUPLE_UI_AND_ASSETS.md keeps precedence for visual identity.

Context: the shipped screens grew milestone by milestone: a Room screen of stacked text buttons, boolean flags for navigation, no icons, a chat with plain rounded boxes and text actions. People who use any modern messenger expect the conversation to be one tap away, the call buttons in the conversation header, bubbles with the time and delivery ticks inside them, swipe to reply and a composer that turns into a send button. UX_SPEC.md said "not a generic messenger"; the owner now asks for messenger ergonomics. Both hold: the conventions are about where things are and how they respond, the identity is about how it looks and feels.

Decision:
1. **Conventions only.** Nook adopts widely shared messenger interaction conventions (they belong to no one product): the conversation as home, header with avatar, name, presence and call actions, tailed bubbles, time and ticks inside the bubble, date pills, swipe to reply, long-press actions with a reaction row, a jump-to-newest button with an unread count, a composer whose microphone becomes send. It never uses another product's name, logo, icons, colours, sounds or artwork, and no copy compares Nook with a named product (CLAUDE.md rule 20).
2. **Shell.** After the lock, a paired phone opens the conversation. Its header (Us motif avatars, the partner's name, the presence line when shared, voice call and video call buttons, an overflow) leads by a tap on the name to the **Our space** page (the former Room): the Two Skies hero, connection quality, Watch together, the vault ("Shared photos and files"), Settings and the restore banners. Back from Our space returns to the conversation. Call and Watch stay full-screen modes over everything (ADR-061). The bottom navigation bar of UX_SPEC section 2 is dropped: with one conversation it only moved the chat one tap further away.
3. **Icons.** An original line icon family in code (core:designsystem `NookIcons`, 24 dp grid, 1.75 dp stroke, rounded caps), as COUPLE_UI_AND_ASSETS section 3.1 asks, authored for Nook (Original-Nook). They are code, not files in the asset pipeline, so they need no LICENSES.tsv row. Every icon-only control has a TalkBack label and a 48 dp target.
4. **Bubbles.** Mine in a tonal ember blend, the partner's in raised surface (both AA with text), a small tail on the last bubble of a run, runs grouped by author within two minutes, the time and my delivery state (clock, one tick, two ticks, two ticks in the accent when read and read receipts are shared) at the bottom right inside the bubble. Stickers stay bubble-less (STICKERS.md section 1.5).
5. **Player.** Watch Together's player follows familiar desktop and mobile media player conventions: tap to show or hide controls, double-tap left or right to skip 10 seconds, horizontal drag to seek with a time preview, vertical drag on the left for brightness and on the right for volume, a lock that ignores touches until unlocked, speed, aspect (fit, fill, crop), audio and subtitle tracks, and a scrubber with the partner's playhead (UX_SPEC section 3.5). No other player's name or artwork.
6. **Security unchanged.** Secure-window rules (ADR-059), the Cover and Lock tab (FR-MEDIA-16), notification and preview rules, and the unverified banner are untouched; the redesign changes layout and drawing only. Nothing new is shown on the lock screen or in recents.

Consequences: UX_SPEC sections 2, 3.3, 3.4 and 3.6 are rewritten to match; E2E flows that tap text buttons move to labels. The redesign ships in steps (icons and shell, chat, call screen, player), each verified on emulators; human design review on real phones is still needed.

## ADR-075 — Watch Together, Sync mode: a leader's timeline on the control channel, Lamport-ordered commands, drift nudges, Media3 for local files only (M7)

Status: Accepted (2026-12-24). Implements ARCHITECTURE.md section 6.1 and 6.3 and PROTOCOL.md section 5.1 for Sync mode; Stream mode is M8.

Context: Sync mode plays each person's own copy of the same file in step, with no video bytes sent (FR-WATCH-1). It needs: proof that both copies are the same file, a shared notion of time between two phones whose clocks differ, commands that both phones apply at the same instant, recovery from lost messages, stalls and reconnects, and a player. Nothing about the content may leave the phone beyond what the partner must see to agree to watch.

Decision:
1. **Transport.** One control message type, Watch (7), carries an opaque watch payload (PROTOCOL.md section 5.1) on the confirmed session's control channel, so watch messages get the session's sealing, counters and replay protection and need no new channel. It is gated by Caps bit 22 and sent only when both phones announced it; a Watch frame on a session where either phone did not announce it ends the session as a security failure (rule 3), which is why Caps is now essential on send (PROTOCOL.md section 4). core:rtc exposes it as `WatchTransport` (lossy bounded inbound queue of 64, never paced behind media: a late command is worse than a busy channel). Every watch payload is padded to 320 bytes, so its size does not reveal its type. Watching counts as a wish to talk, like an open chat: a session the person proposed or accepted keeps the quiet session while Nook is in front even when presence is not shared; an invitation alone never does, so a partner cannot make this phone show presence by proposing.
2. **Roles.** The proposer leads: its player defines the timeline and is never corrected. The follower corrects toward it. Either may issue play, pause, seek and speed (the "either of us can control" default of FR-WATCH-3; "host only" arrives with Stream mode's host).
3. **Ordering.** Commands carry a Lamport seq; the greater (seq, issuer) wins, the leader winning ties. Both phones run the same comparison, so a race converges on one winner within a round trip. Heartbeats (State, every 2 seconds) repair a lost command; a stale heartbeat (smaller seq, or sent before the receiver's last command took effect) is ignored, and none is sent between a command and its instant, so a heartbeat never undoes a newer command still in flight. Every command carries the session speed, so a lost Speed command is repaired by the next command or by the leader's heartbeat. A sequence jump of more than 1,024 ends the watch session (a hostile seq of 2^32 - 1 would otherwise lock the follower out of control).
4. **Time.** Monotonic clocks only (never wall time): NTP-style four-timestamp exchange, lowest round trip of the last eight fresh samples. A command names the media position at its instant; the instant is half the best round trip plus 100 ms ahead (150 to 800 ms), so it normally arrives before it is due on the other phone; a late one is applied at once, ahead by its lateness.
5. **Drift.** The follower holds under 40 ms, nudges speed by 1 to 5 percent proportionally from 40 to 300 ms until under 15 ms (hysteresis), and seeks beyond 300 ms at most once every 2 seconds (ARCHITECTURE.md section 6.3). Speed changes keep pitch (Media3 default).
6. **Buffering.** A stall longer than 0.9 seconds (longer than a local seek's own buffering) pauses both; the stalled phone resumes both from the stall with a one-second beat (FR-WATCH-4), unless a newer command was applied meanwhile.
6a. **Liveness and consent (reviews of 2026-12-24).** Partner traffic is valid only in the phase an honest phone could send it from: playback commands before this phone accepted never take over the screen (the invitation lapses instead). Every waiting phase has a deadline (invitation 2 minutes, preparing 60 seconds, reconnecting 5 minutes) and a connected partner silent for 10 seconds ends the session. Ready is resent until the start; crossed invitations resolve to the smaller id; traffic for a session this phone no longer has is answered with End. Mapped instants outside 5 seconds back to 5.8 seconds ahead act on arrival (never parked on, never caught up to). Instants on the wire carry a per-session random shift, so the partner never learns this phone's uptime; clock pings are answered only inside an accepted session. Inbound watch messages are rate limited (40 a second, bursts of 80). Any failure inside the watch handlers ends the watch session as "something went wrong" (the partner is told), never the call; from an invitation it only lapses. Out of sight (the process is not in front, which also covers an activity destroyed under a running call) this phone never starts playback by itself (countdown, stall resume) and pauses both when anything else starts it; visibility defaults to unseen until the process lifecycle reports otherwise. The screen is kept on only during the countdown and playback, so a paused or ended session lets the phone time out and lock.
7. **Session state machine** in core:media (`WatchSession`): Idle, Inviting, Invited, Preparing, Countdown, Playing, Paused, Waiting (my buffering, partner buffering, connection) and Ended (left, partner left, finished, file lost, partner's file lost, declined, different file, busy, no answer, connection lost, broken). It is pure and deterministic (every instant is an argument), so it is tested by a two-phone simulation with skewed clocks, asymmetric delays, dropped frames and a drifting player.
8. **Fingerprint.** Constant cost (at most 256 KiB read), SHA-256 with a domain label over the size and fixed blocks (PROTOCOL.md section 8.1). It is not a security boundary: each person plays their own file.
9. **Player.** Media3 ExoPlayer 1.9.0 (the version CameraX already brings, so one media3-common) in feature:watch, built with a ContentDataSource factory only: the player can read the picked content:// URI and nothing else, so its HTTP and UDP data sources are unreachable. Platform playback diagnostics are off, audio focus is not requested (a focus loss would pause one phone alone) and "becoming noisy" is not handled for the same reason. Exact seeks. PlayerView renders video and embedded subtitles; Nook draws all controls (ADR-074 item 5).
10. **Files.** The system document picker (local files only) grants access to the one file chosen; Nook asks for no storage permission. The grant is never taken as persistable and Nook stops using it when the session ends. Android may keep the picker's grant itself until the phone restarts (not verified on a device); Nook holds no standing access through it after the session. The file name is cleaned of control and direction-override characters and bounded to 200 UTF-8 bytes before it is sent or shown. Nothing is copied, cached, indexed or logged. Audio and subtitle choices are local (FR-WATCH-5).
11. **Calls.** Watch fills the screen. A running call shrinks to a pill over the player whose Mute and End stay one tap away, which keeps ADR-061's promise; the call goes on unchanged underneath.

Consequences and known limits:
- Picking a film opens the system file picker, which puts Nook in the background, locks it on the default lock delay and ends the quiet session (ADR-065) the invitation needs. While a picker opened from Watch Together is in front, the lock and the quiet session both count the trip as being in Nook, for at most 2 minutes (ADR-077); the partner sees Nook as open during that time, which matches what the person is doing (choosing a film to watch together).
- The partner sees the file's name, size and duration with the invitation (needed to pick the same copy). Nothing else about the file is sent.
- An invitation reaches the partner only while both phones have a session (Nook open on both, quiet session or call). Inviting a partner who is away shows "Watch together needs your partner in Nook right now". Mailbox invitations are not part of M7.
- The partner's position marker and the sync chip are estimates from the last heartbeat.
- Not yet: Stream mode (M8), reactions, on-screen text and the partner camera bubble (M9), automatic ducking while the partner speaks (needs a remote audio level from the call engine; the movie volume slider is the mix for now), "match my partner's language", external subtitle files (P1), resume positions (P1), and a ringing call is not shown over the player (its notification still rings).
- The acceptance targets (median drift under 150 ms, p95 under 400 ms across the chaos matrix, and on two real phones) are checked in the simulation and on emulators only; two real phones are still needed.
- Watch messages share the session loop's outbound queue with chat and transfer frames (PROTOCOL.md section 4), so a command can wait behind a burst of chat; a dedicated priority lane is future work.
- Starting or ending a call during a watch session started over a quiet session changes the session (epoch), which pauses both phones; a person's Play resumes.
- Without any clock sample (every pong lost for 5 seconds) the follower starts on arrival while the leader counts down, until the first heartbeat corrects it.
- Android reports Nook leaving the screen to the process about 0.7 seconds after the last activity stops; playback can run for that long before it is held. Unseen, no command can start the player.
- If the video surface's own secure flag lags a change (a protected item opening over the film), one frame may be capturable on some Android versions; not verified on a device.
- The per-session clock shift hides uptime from one session; a partner who joins many sessions within one boot can narrow it (to about 3.3 days divided by the number of sessions). Each needs consent.
- Traffic analysis: fixed 320-byte frames every 2 seconds, plus bursts when someone acts, show a network or relay observer that a watch session runs and when people use the controls (no content, no file details).
- Media3 1.9.0's vulnerability status was not checked against a CVE database for this change; recheck before a release. Only the local ContentDataSource path is reachable, which narrows but does not remove parser exposure to a hostile file the person chose.

## ADR-076 — Watch Together, Stream mode: ranges over an ordered stream channel, paced at the film's bitrate, a memory-only guest cache (M8)

Status: Accepted (2026-12-24). Implements ARCHITECTURE.md section 6.2 and PROTOCOL.md section 8 for Stream mode, on top of ADR-075.

Context: Stream mode lets the two watch a film only one of them has. The guest's player needs random access to the host's file (headers at either end, seeks), the bytes must not starve a running call (CALL_QUALITY.md sections 2 and 4.4), memory must stay bounded through a two-hour film, and nothing about the film may outlive the session on the guest's phone.

Decision:
1. **Channel.** The session's stream channel (id 3) carries Stream messages, sealed under its own channel key like every channel. It is opened **ordered** and reliable, a deviation from ARCHITECTURE.md's "unordered with chunk identifiers": the session cipher accepts a counter at most 64 frames behind the highest seen on an unordered channel, and a bulk stream retransmitting under loss can reorder further than that, which would fail a valid session as a replay. Ordered delivery keeps the strict counter check; chunk identifiers stay in the messages. Stream traffic is gated by Caps bit 23 (WATCH_STREAM), sent only when both phones announced it, and a stream frame on a session where either did not is a security failure (as for Watch, rule 3). Caps travels on the control channel, a separate stream, so stream frames that arrive before the partner's Caps are kept (up to 32) and judged once it arrives, never failed early (protocol review H2). The stream channel's send buffer is held to 128 KiB (bulk channels allow 1 MiB), so a seek's urgent chunk waits behind at most about a quarter second of film at 4 Mbit/s (up to 4 seconds at the 256 kbit/s in-call floor; protocol review M3). Stream frames kept past 32 before Caps, or a sealed frame the channel would not take, close the stream for that session; the call goes on (protocol re-review M-C, M-D). Kept frames from a partner whose Caps then lack bit 23 are a security failure. An inbound overrun (more than 320 frames waiting, far above what the guest's window allows an honest host) or the channel closing ends Stream mode for that session, never the call: core:rtc reports it (`WatchTransport.streamClosed`) and the watch session ends as "something went wrong" instead of buffering forever. Older phones open the channel unordered; nothing flows on it unless both announce bit 23, so the difference is never exercised.
2. **Negotiation.** A Stream proposal is a Propose under its own type (11) with the same body, so a Sync-only phone refuses it. The proposer is the host and the leader. The guest accepts with nothing to pick: the proposal's size and fingerprint name the file. Each Stream message carries the watch session's id; messages for any other session are ignored.
3. **Messages** (PROTOCOL.md section 8): Request (number, offset, length up to 256 KiB, priority), Cancel, Data (number, offset within the range, a last flag, 1 to 16,000 bytes) and Refused (out of bounds, unavailable, throttled). Requests are numbered by the guest as unsigned 32-bit values. Not padded: chunks are nearly one size and requests are tiny.
4. **Host** (core:media `StreamHost`): Urgent before Normal (Background is defined for later use and not sent today), a chunk at a time, so an Urgent range waits for at most one chunk of another plus what the channel already buffered. Cancel is O(1); queues are compacted past twice their bound, so request-and-cancel floods never grow memory. At most 32 requests are held, beyond which the guest is told Throttled. A range is clipped at the end of the file; one starting past it is refused. A read failure or a change in the file's size refuses everything as Unavailable and ends the session as this phone's file lost. Pacing: a token bucket at twice the film's average bitrate (size over duration), between 2 and 64 Mbit/s (256 KiB/s to 8 MiB/s; 16 Mbit/s when the duration is unknown), so the guest's read-ahead builds faster than playback drains it but the film never takes the whole link. During a call, core:rtc paces the stream at the call's own budget for bulk data (`BulkBudget`), a background flow in the manner of LEDBAT (RFC 6817), re-read every second from the call statistics: it starts at 256 kbit/s, grows by a quarter each healthy second up to 12 Mbit/s, halves when the round trip rises more than 50 ms above its lowest of the last 30 seconds (the call's packets are queuing), and drops to the floor when this phone's packets are lost (over 5 percent), the round trip passes 300 ms, or any measure is missing or older than 2.5 seconds. The library's congestion estimate is not used, because it sees only the call's own media and never the data channel's bytes (protocol re-review H-A); bursts are about 100 ms at the current rate. So the film backs off before the voice suffers, and fails toward the floor (security re-review M2). Outside a call, a quiet session paces it the same way with its own profile (ADR-080). The host's call video is capped at step 4 (`QualityConditions.streaming`, CALL_QUALITY.md section 4.4); audio is never reduced. The host tracks which link its requests came on, so a reconnect never mixes the old link's requests with the new one's, and requests that arrive before it starts are kept (up to 32) until it does.
5. **Guest** (core:media `StreamClient`, feature:watch `StreamDataSource`): the player's only data source. Reads become requests for fixed 256 KiB blocks, kept in an LRU cache of at most 16 MiB **in memory only** (below ARCHITECTURE.md's 64 MiB default, because the player keeps its own buffer ahead and small phones have small heaps; the player's buffer is bounded at 32 MiB too): the encrypted spill file ARCHITECTURE.md allows as optional is not built, so nothing of the film touches the guest's storage, and every cached byte is zeroed when the session ends, and each chunk's transient copies are zeroed once used. At most 8 read-ahead blocks are in flight, reading 8 ahead of the player, plus the one block the player waits on (asked Urgent; a read-ahead request for it that has not started is cancelled and asked again as Urgent, protocol review M7); a read far from them (a seek) cancels what is no longer wanted. Fixed blocks replace the interval set ARCHITECTURE.md section 6.2 describes: a block is either cached whole or not, which keeps the bookkeeping O(1). Reads block the player's loading thread in slices and answer its interrupt at once. The host serves one request at a time, so a request counts as stuck only when the whole stream moved nothing for 15 seconds (protocol review M4); it is then asked again under a new number. On a new link every waiting request is asked again from its start, the Urgent one first, then in file order, and anything queued for the old link is dropped rather than sent on the new one (protocol review M5). A chunk that does not continue its request exactly (including a length that does not match the range), or a refusal of a range inside the file, ends the session as broken; the reasons are not told apart to the person. A bad read call from the player is an IO error, never a crash. A refusal or chunk for a number not asked on the current link is ignored; the host's "unavailable" ends the session as the partner's file lost. A Stream invitation from a phone that did not announce bit 23 lapses. The player keeps 30 to 60 seconds ahead (ARCHITECTURE.md section 6.2), so the stream rests between bursts.
6. **Too heavy for the link.** Over the last 20 seconds, once at least 10 of them were spent waiting for data (a gap between checks counts for at most half a second, so a paused process is not taken for waiting), the bytes received per second of waiting are compared with the film's average bitrate; under it, the guest sees "Your connection is slower than this film needs, so it may pause to load", until it recovers to 130 percent or the guest hardly waits any more. No transcoding (ADR-006).
7. **Choosing.** Picking a film when the partner's phone supports Stream mode asks: "Stream from my phone" or "We both have it". The invitation reads "streamed from their phone. Nothing is saved on yours." with a Watch button.

Consequences and known limits:
- The guest's player parses a file the partner's phone sends: Media3's extractors run in Nook's process on bytes the partner controls (in Sync mode, the person chose their own file). The partner is verified, but a compromised partner phone could attempt a parser exploit. Media3 1.9.0's vulnerability status is not verified (ADR-075).
- The streamed bytes are not checked against the fingerprint (only the session's authenticated encryption protects them in transit). A host file replaced by another of the same size is not detected; the PROTOCOL.md section 8 rolling block check is not built.
- The guest holds up to 16 MiB of cache plus the player's own buffer (at most 32 MiB). Heap use on a small phone is not measured.
- A watch session started on a link whose stream channel already closed fails at once rather than waiting (security re-review M1).
- The host reads its file under its own lock, so stopping it may wait for one 16 KB read (protocol re-review L-D). Media3's own buffers (up to 32 MiB) hold film bytes until the player is released and are not zeroed; Nook's copies are.
- The call budget for bulk data is a rule on one-second statistics, not a measured guarantee: whether voice stays clear on a weak uplink while a film streams must be checked with the harness on real phones (rule 16).
- Traffic analysis: a large, steady encrypted transfer during a watch session shows a network or relay observer that something big is moving, not what.
- Seeks, link loss, timeouts, floods, pacing and corruption are tested in JVM tests over an in-memory pipe and on emulators with a short film. The milestone's acceptance (a two-hour 1080p film across two networks with a forced 20-second drop, memory over two hours, call audio during streaming) needs two real phones.
- Not yet: "host only" control, the spill file, rolling block checks, resume positions (P1).

## ADR-077 — A system picker Nook opens counts as being in Nook, once and for at most two minutes (app lock)

Status: Accepted (2026-12-24). Amends ADR-037 (app lock policy). Security-relevant: this narrows the "lock immediately" default for one case.

Context: the app lock's default delay is Immediately (ADR-037): leaving Nook locks storage and zeroes its keys at once. Picking a film for Watch Together opens the platform's file chooser, a separate activity, so Nook "leaves" itself: storage locked, the quiet session ended, and the person came back to the lock screen with no session to send the invitation on. The two-emulator run of M7 found it. The same holds for any system picker Nook opens.

Decision:
1. A feature that opens a system picker for the person, in one of Nook's own flows, announces it first (core:common `PickerTrips.opening`) and again from the picker's result callback (`returned`). Today only Watch Together does.
2. The app lock counts that one trip as still being in Nook: on leaving, it waits until the trip's bound (two minutes from the announcement) or the chosen delay, whichever is longer, instead of locking at once. The return is checked synchronously against the boot-elapsed clock, as for every delay, so a late timer never shows content after the bound.
3. The trip ends at the next return, whichever way the person came back; the next departure locks as chosen. An announcement while locked does nothing.
4. The quiet session is kept while the picker is in front, within the same bound (ADR-075), only if one was already wished for (presence shared, the chat open or a watch session), read at the moment the picker opens: a picker never starts one, so with presence off the partner learns nothing new. The hold ends when the picker returns, when the screen turns off, and when a watch session ends. A person who leaves the picker for the home screen sends no result, so the hold (the partner sees Nook as open) can last the rest of the bound in the background; it only applies when a session was already wished for.
5. A lock or an unlock clears any announcement. A picker launch that fails (no picker on the phone) calls the trip off at once and shows a notice. Only the two picker launch sites in feature:watch announce trips; this is a coding rule, not enforced by the type system. The bound is one constant, `PICKER_TRIP_MILLIS` in core:common, shared by the lock and the session hold.
6. The screen turning off ends the trip and the hold (security review M-1), because timers do not count while the phone sleeps: without this, a picker left open on a dark phone could keep the keys in memory far beyond two minutes of wall time. Nook is then held to the chosen delay, counted from when it left; with the default, it locks when the screen goes dark, as soon as Android delivers that signal to Nook (see below). The broadcast receiver is registered at run time and is not exported.

What the bound guarantees, and what it does not:
- Guaranteed: no content is shown after the bound. Every return is checked against the boot clock (which counts deep sleep) before a frame is drawn, so coming back after two minutes, or after the chosen delay if longer, shows the lock screen.
- Not guaranteed: when the storage keys leave memory. The lock timer and the screen-off receiver run only while Android lets Nook run. If the person leaves the picker for the home screen or another app, Android may cache and freeze Nook (the cached-apps freezer; on Android 14 and later, broadcasts to a cached app are also deferred). The timer and the screen-off signal then take effect only when Nook runs again or is killed, so the keys can stay in a frozen process's memory past the bound. This is the same as for any timed lock delay (ADR-037). Behaviour differs between Android versions and manufacturers and has not been measured on devices.

Residual risk (flagged): if the person leaves the picker for the home screen or another app instead of returning, with the screen on, Nook stays unlocked in the background for up to two minutes from when the picker opened, though the default promises an immediate lock. Nothing is on screen in that time (Nook is not in front; recents show the secure-window snapshot rules of ADR-059 unchanged), and opening Nook again within it shows the conversation without asking. The bound is short, checked on the boot clock at every return, and only an announced picker starts it. Keeping Nook running for the trip with a short foreground service, so that the keys always leave on time, was considered; it would show a notification during every pick. It is left for a later ADR, after the behaviour is measured on real phones.

Alternatives rejected: keeping the immediate lock (Watch Together's Sync mode could then never be started on the default setting); an in-app file browser (needs storage permission, which Nook never asks for, ADR-075).

## ADR-078 — Call video: the send estimate starts at the chosen rung on Wi-Fi

Status: Accepted (2026-12-24). Implements part of CALL_QUALITY.md section 5 ("a start bitrate estimate ... so quality starts high instead of ramping from zero").

Context: the library's send-side congestion estimate starts at its default (about 300 kbit/s) and climbs over several seconds, so the adaptation controller (ADR-063) holds a video call at a low rung until the estimate proves more, and every call opens blurred even on a fast link.

Decision:
1. **Start estimate.** The adaptation controller adds to each target the estimate at which the current rung fits its own video budget at once: the rung's minimum divided by the video share (0.9), plus the audio profile's maximum (`startEstimateBps`), so an estimate still at the seed after the warm-up never reads as congestion (protocol review 2). For 720p with standard speech that is about 1.71 Mbit/s.
2. **Unmetered Wi-Fi only, before the transport connects only.** On cellular, metered Wi-Fi (another phone's hotspot, which rides a cellular link: protocol re-review) or an unknown network the target carries no start, because an uplink at the edge of a cell may carry less than the rung; there the library's default stays. The connection seeds once (`PeerConnection.setBitrate(min = null, current = start, max = null)`), and only before the transport first connects: a later call would reset the library's settled estimate (protocol review 5). A refusal keeps the default. Audio-only calls and paused video carry no start.
3. **Rejected for now: the encoder's degradation policy by camera.** A first version set BALANCED for the front camera and MAINTAIN_FRAMERATE for the back one. The protocol review found that the library's default BALANCED tiers stop at 640×480, so above that it lowers resolution first like MAINTAIN_FRAMERATE, and below it drops to 15 fps first; that changing the policy clears the encoder's CPU and quality adaptations on every switch; and the security review found that applying it from the camera switch callback, under a Nook lock, could deadlock with the library's camera lock (H1: hang-up would never run and the microphone would stay live). It is not built. Section 4.3's "degradation policy by content" stays open until it can be measured on real phones, with field-trial tiers chosen for Nook's rungs.

Consequences and known limits:
- Rule 16: unmeasured on real phones. The emulator lab cannot show the start-up gain (its "room to send" stays 0.05 to 0.3 Mbit/s, CPU bound); two-emulator calls were used only to check for harm (calls connect, partner frames decrypt, the EDGE-speed chaos check holds, camera flips keep the call). Time to sharp video must be measured with the Quality Lab on two real phones before "starts sharp" is claimed anywhere.
- A seed above what the path carries costs some loss at call start until the congestion control backs off; voice shares that queue (its budget allowance is bookkeeping, not a reservation on the path). The seed is the rung's minimum, not its maximum, to keep this short.
- Before negotiation the library clamps the start to its default maximum (2 Mbit/s), so a 1080p seed is clamped; 1080p is reached by the controller as before.
- On a network route change the library would restart its estimate from the stored start, so a Wi-Fi seed could overshoot a cellular path right after a handover. The factory therefore enables the library's `WebRTC-Bwe-SafeResetOnRouteChange/Enabled,ack/` field trial, which restarts from the rate the partner recently acknowledged instead. The trial's name is present in the pinned native library (checked); its behaviour was read from upstream source, not measured.
- The seed is checked against a flag the library's signaling thread sets, so a target applied at the very moment the transport connects can still seed once, resetting an estimate that is still at its default; harmless (security re-review L-new-1).
- A call opens before the device monitor's first network report (the network is "unknown" until then), so the seed depends on that report arriving before the transport connects; it normally does, but it is not covered by a test yet.
- The seed shows a path observer the chosen rung within the first second through start-up probing; steady-state rates show the same a little later (security review L2).

## ADR-079 — Watch Together drift seeks aim ahead, back off, and do not count as stalls (M7)

Status: Accepted (2026-12-24). Amends ADR-075 (drift correction) and ARCHITECTURE.md section 6.3. Not security-relevant.

Context: in the two-emulator run of M7 the follower kept falling out of step. Its drift correction seeked whenever the gap passed 300 ms (ARCHITECTURE.md section 6.3), aimed at where the leader was at that moment. An exact seek decodes from the previous key frame, and the leader keeps playing meanwhile, so the follower landed behind again; the seek's own buffering lasted longer than the 900 ms stall threshold, so both phones paused (FR-WATCH-4) and resumed, and the cycle repeated. A real film with key frames several seconds apart does the same on a real phone.

Decision:
1. The drift controller learns the seek latency. One second after each drift seek, it measures the gap that remains and folds half of it into a lead, bounded to 0 to 3 seconds; later seeks aim that far ahead of the leader. The lead belongs to the phone, so an explicit seek or pause keeps it.
2. Drift seeks back off. A seek needed again within four cooldowns of the last one doubles the cooldown (2 seconds at first, 16 seconds at most), and the speed nudge (at most 5 %) closes the gap in between. A quiet spell, or any explicit seek or pause, restores the base cooldown. Amended by ADR-081: only a seek that missed (landed behind) counts toward the backoff.
3. Buffering within 3 seconds of a seek the player made itself (a drift seek, a scheduled start or a resume) is the tail of that seek, not a stall. Buffering that lasts beyond the grace is still a stall and pauses both phones; outside the grace the 900 ms threshold is unchanged.
4. While the follower's player is buffering, its position says nothing about drift: no correction is made, so a seek is never issued on top of one still landing, and the latency is measured only once the seek has landed.
5. A drift seek's learned lead never carries it into the last 5 seconds of the film (it aims no further than the expected position or 5 seconds before the end, whichever is later): a lead near the end would otherwise seek past it and end the film on one phone only.

Consequences: a seek that misses lands closer each time, and a phone that cannot hold the timeline converges by speed instead of looping. A real stall right after a seek is announced up to about 2 seconds later than before. No wire or security change. A phone that cannot decode the film in real time still stalls and pauses both phones, as FR-WATCH-4 requires; the emulator run found one such virtual device (host GPU rendering), and both E2E emulators now use the same software renderer.

## ADR-080 — A film streamed in a quiet session is paced by the round trip too (M8)

Status: Accepted (2026-12-24). Amends ADR-076 item 4.

Context: ADR-076 paced Stream mode at the call's bulk budget only during a call; in a quiet session (ADR-065, no call) the film was limited only by the host's token bucket, at twice its average bitrate and never under 2 Mbit/s. The two-emulator run found what that does on a path slower than the bucket: the stream filled the path's queue. Every data channel shares one SCTP association, and SCTP's congestion control is loss-based, so it keeps filling a deep queue before it slows. The watch messages and the ICE consent checks then waited behind seconds of film: the guest stalled again and again, the playheads drifted apart, and after one to two minutes ICE declared the path disconnected on both phones and the watch session ended. The emulators' user-mode network carried about 1 Mbit/s (measured with /proc/net/dev counters during the run). A phone on a weak mobile uplink would see the same.

Decision:
1. While this phone streams a film in a quiet session, core:rtc reads the connection's statistics once a second (only then, to save the battery) and paces the stream channel with `BulkBudget`'s Quiet profile: the same LEDBAT-style rule (RFC 6817) as in a call, fed by the selected candidate pair's round trip, which ICE consent checks measure without any media.
2. The Quiet profile paces at 512 kbit/s until the first statistics, then from 1 Mbit/s. It grows by 15 percent on each fresh round-trip measurement (a consent check answered since the last sample, by the `responsesReceived` counter; a figure read again does not grow it, and without the counter every sample counts as missing). It halves when the round trip rises more than 100 ms (LEDBAT's target) above its lowest of the last 30 measurements, or when no fresh measurement has come for 6 seconds (consent answers stuck behind a queue are the congestion signal). It holds 512 kbit/s as its floor; three more signals to back off at the floor drop it to 128 kbit/s, for an uplink slower than the floor, and a fresh clear measurement grows it again. It falls to the floor (or stays lower) when the round trip is missing or the statistics stop for 2.5 seconds: missing data never means sending more. A new candidate pair (the counter went down) or a completed restart forgets the base round trip, so a longer path is not read as a queue. While the path is degraded or reconnecting, the film is paced at 128 kbit/s so the restart's checks get through; when it is back, the budget leaves the starved rate for the floor (512 kbit/s) and grows from there, because the backing off during the outage measured the outage, not the path; not the start rate, so a path flapped on purpose cannot undo the starved rate each time. A handover that keeps the path up onto a pair whose counter is already higher is not seen as a new path; the old base round trip then holds the budget lower until it rotates out (about 75 seconds), which errs on the side of sending less. It needs no loss figure (a quiet session has no media to report one) and has no absolute round-trip limit, so distant partners are not held at the floor.
3. During a call nothing changes: the Call profile (ADR-076) still applies. The host's own token bucket still caps the film at twice its bitrate.
4. The statistics read in a quiet session are the same allow-listed members as in a call, plus the candidate pair's `responsesReceived` counter; no address, port or identifier leaves the connection (CLAUDE.md rule 2).

Consequences: a film can no longer fill the path ahead of the messages that keep the session and the watch timeline alive; the cost is a slower start on a fast path (the budget grows from 1 Mbit/s as consent checks come back, a few seconds apart; the guest waits for its starting cushion meanwhile). How often libwebrtc runs consent checks on a stable pair is taken from its source (about every 2.5 seconds), not measured. A path slower than the film itself is still too slow, and the guest says so (ADR-076). The stream E2E scenario uses a light film (about 0.4 Mbit/s), because the emulator path cannot carry the default test film; behaviour on real phones and networks is not yet measured.

## ADR-081 — Watch Together follows a leader that drifts, and outlives an ICE restart (M8)

Status: Accepted (2026-12-24). Amends ADR-079 item 2 and ADR-075's silence rule.

Context: the Stream mode emulator runs (M8) showed two weaknesses that Sync mode shares.
1. The leader's own playback ran slower than real time on a loaded virtual device (about 0.5 to 0.8 of normal speed, with short buffering blips too brief to count as stalls). The follower's drift seeks landed on the leader each time, but ADR-079's backoff counted each one as a repeat and doubled the cooldown to 16 seconds; the 5 % speed nudge cannot follow a leader at half speed, so the phones drifted up to 7 seconds apart between seeks.
2. When ICE lost its consent checks and restarted, the session kept its identity (a Degraded and then Reconnecting state, not a new session), so the watch layer saw no link loss, only a partner gone quiet. A restart took about 7 to 9 seconds from the last packet; the 10-second silence rule ended the film on one phone about a second before the path came back.

Decision:
1. A drift seek is measured one second after it. One that landed within the seek threshold (300 ms) of the leader restores the base cooldown of 2 seconds; one that landed behind (this phone's own seek latency) counts toward ADR-079's doubling; one that ended ahead is ambiguous (an overshoot, or a leader that plays slowly) and keeps the cooldown as it is, and two in a row restore the base. A slow leader is then followed at the base cooldown, while a phone whose seeks overshoot and undershoot in turn still backs off (protocol reviews). A heartbeat up to 250 ms early still counts as the next one, because the base cooldown equals the heartbeat cadence.
2. core:rtc exposes whether the current session's path is degraded or reconnecting (`linkDegraded`, true in the Degraded and Reconnecting states, false whenever a session ends or a new one begins). Meanwhile a watch session does not end on the partner's silence: each phone plays on by its own clock. It still sends its heartbeat, at half the rate (every 4 seconds), because the two phones can disagree about the path (one may already be Connected while the other waits for its restart timer) and the healthy one would otherwise end the session on silence; clock pings and Ready resends wait, so nothing else queues behind the restart. When the path is back, the partner gets a fresh silence grace (10 seconds), the clock is pinged again, drift correction starts afresh and the leader sends its position at once. Silence ends the session after 180 seconds on one connection whatever the path does (above core:rtc's budget for one outage, about 100 to 115 seconds with its default timeouts; a change to those must keep it above them), and after 8 minutes (the 5-minute reconnect deadline plus that) across new connections, so outages or reconnects one after another cannot keep a silent session, and its film cache, alive (security review M1, re-review N1). A restart that fails ends the link, and the existing reconnect deadline applies.
3. No wire change. The silence rule still applies on a healthy path.

Consequences: a slow or unsteady leader is followed with a seek about every 2 seconds (each heartbeat) instead of drifting apart, so a follower behind a half-speed leader jumps back about a second at each; on a phone whose seeks are slow, ADR-079's backoff still applies. An honest but slow leader, or a partner that misreports its position, can keep the follower seeking every 2 seconds; this costs battery and, in Stream mode, re-requested blocks (bounded by the request caps), not memory. A brief outage no longer ends the film. While degraded, nothing tells either phone that the other has left; a person who stops watching during an outage is noticed when the path returns, or when the session ends. The leader's slow playback itself was seen only on an emulator; it is not known whether real phones do the same while serving a stream.

Open item: on the emulators' path (about 1 Mbit/s), film data can queue in one direction only, so the clock exchange's round trips are asymmetric and its offset estimate is biased (roughly 350 ms was seen). On emulators loaded by long uptime (both playing at about half speed), the "Both in sync" chip showed in only a few samples while streaming, though the phones still stopped on the same second after a pause; on freshly booted emulators it showed in 8 of 8. The emulator test checks stop positions and reports the chip count without gating on it. Measuring the bias on two real phones, and estimating the offset from the shortest round trips if it matters there, is left for the call and stream quality work.

## ADR-082 — Encrypted archive export and import (M6B, FR-HIST-8)

Context: HISTORY_AND_RESTORE.md section 6 and FR-HIST-8 (export and import are P0) cover the case where both phones are lost: the person exports the history and their phone-only data to one file protected by a passphrase, and imports it on a new install. SECURITY_AND_THREAT_MODEL.md section 6 requires "a single file encrypted under a key derived from a user passphrase with Argon2id using conservative cost parameters, with an authenticated format and a version header", and section 6 of the history document requires that "import is validated completely before any data is replaced". Restoring ratchet or identity state from a file would reuse message keys and resurrect revoked identities, and a history merged into the current pairing would be repaired to, that is sent to, whoever the phone is paired with next (ADR-071).

Decision:
1. **File format, version 1.** A 49-byte plaintext header: the magic `NOOKARCH`, version (u16, 1), KDF identifier (u8, 1 = Argon2id v1.3), memory in KiB (u32), passes (u8), lanes (u8) and a random 32-byte salt. The reader refuses any other magic or KDF (STORAGE_ARCHIVE_INVALID), a later version (STORAGE_ARCHIVE_UNSUPPORTED, so the screen can say "update Nook"), and any parameters below Argon2id's conservative set (RFC 9106 section 4, second recommended option: 64 MiB, 3 passes, 4 lanes; fewer lanes are refused too) or above its bounds (128 MiB, 10 passes, 16 lanes), so a crafted header can neither weaken the key nor exhaust memory. The writer always uses the conservative set.
2. **Keys.** The archive key is Argon2id(passphrase, salt, parameters, 32 bytes, associated data = `nook/v1/archive/key` bound to the header). The body is one Tink AES-256-GCM-HKDF streaming ciphertext (StreamingFileCipher, 64 KiB segments) under that key with associated data `nook/v1/archive/content` bound to the header, so every header byte is authenticated and a changed parameter or salt fails. The passphrase is at least 12 characters (code points), normalized to Unicode NFC and encoded as UTF-8 into a buffer that is zeroed after use and never stored. The text field's own String cannot be zeroed on the JVM; it lives only as long as the screen. A wrong passphrase and a damaged file are one error (STORAGE_ARCHIVE_UNREADABLE): the format cannot tell them apart, and saying which would help an attacker guess.
3. **Records.** The plaintext is a sequence of records: type (u8), length (u32, at most 128 KiB, checked before any allocation) and a payload whose fields are fixed-order, length-checked and total (every input yields a record or a typed error). Order: one Manifest (content version, export time, the exporter's identity fingerprint); messages in identifier order (canonical spelling only), each followed by its reactions and, for media, its attachment and the file in chunks of at most 64 KiB; watch progress; and one End record with the count of every type and the total file bytes. Nothing may follow End. Identifiers are canonical: a message identifier is the 26-character time-sortable form, an attachment identifier that or 32 lowercase hex characters (the form a sent attachment gets). The writer checks every record against the reader's rules before writing it: a row the format cannot hold as stored (an empty reaction, an over-long body) is left out and counted, and the screen says how many, rather than written into an archive that would then be refused whole.
4. **What an archive carries.** Text and media messages of the current pairing and earlier imported archives, sent or received: own messages only once Delivered or Read; with their reactions, edits marker and the sender's capture protection; media only when this phone holds the file (a sticker sent or received travels as its message's file); watch progress. **Never**: identity keys, ratchet records, pairing state, invitations, revoked identities, restore state, crash records, settings, view-once items, disappearing items, items deleted on this phone, system lines, messages of earlier partners, and Intimacy Mode data (rule 18). The sticker library and private packs (content version 2, new record types in the same container), shared collections, the call log and subtitles are not in content version 1; the screen says so. An importer refuses a content version or record type it does not know.
5. **Import is validated completely first.** Pass one reads the whole archive without writing anything: every segment authenticates, every record parses, chunks add up to their declared sizes, each file's SHA-256 equals its recorded content hash, references point to earlier records, counts match End, and the stream ends right after End. Pass one also copies the encrypted bytes, as read, into a private staging file in the app's never backed up directory (bounded by the free space found at the start, STORAGE_FULL beyond it). Only then, and only if the phone has room for the files plus a margin (STORAGE_FULL otherwise), does pass two read the staged copy, which only this app can change, and apply it: pass two applies exactly the bytes pass one checked, whatever happens to the person's file in between, and it still checks the header against pass one's. The staged copy stays encrypted under the archive key; it is deleted when the import ends, is cancelled, the confirmation waits more than 10 minutes, or storage locks (which also zeroes the key), and at the next start after a process death.
6. **Merge only.** Import never replaces or deletes anything. A message or attachment already present is skipped (with its reactions and file); each file is written to the vault under a new key before its row, and shredded if the row turns out to exist or another row in the same batch already took its attachment identifier or sticker file. Shredding runs even when the import is cancelled, and a batch's transaction is not cancellable, so a committed batch's files are never taken for uncommitted ones. A media file the vault no longer holds leaves its message out of the export, counted; a sticker's bytes must be a WebP of exactly its recorded shape (the live chat's check), and its fields meet the live chat's sticker rules, or the item is skipped. Times are clamped below both the moment of import and the start of the current pairing (the earlier of the two, item 7), and the edit time is not kept, and a message whose identifier is dated more than a day ahead is skipped. Imported rows never feed the chat's own cursors (the newest own or partner identifier, unread counts, the read marker), so even an identifier within that day cannot push this phone's identifiers or times into the future. A reply reference is kept as written; it shows only if its target is in the same earlier history. Rows go in bounded batches (at most 200 messages or 1 MiB per transaction), so the screen never waits on one long transaction. An import that stops part way leaves only validated data and can be run again to finish.
7. **Imported history is kept apart.** Imported messages get pairing epoch -2 ("archive"): they are never covered by history digests, never repaired, never offered to a partner's restore and never sent anywhere. They appear in a read-only "Earlier history" view, which always blocks screenshots and recording because its rows may carry their sender's capture protection; their media appear in the vault as sent or received, with that protection. A live message whose reply points at an imported identifier shows no quote. Their directions are kept as exported. A live message or a partner-assisted restore that later brings the same identifier replaces the imported copy (its file is swept), so an imported row never hides or blocks a message of the current pairing. Schema 9 adds an `archived` flag, set with the archive epoch, and the index (archived, created time, identifier): the chat window and the earlier history each seek their own half, O(k + log n) whatever the size of the other (protocol re-review H-B). Imported created times are clamped below the current pairing's start.
8. **Someone else's archive.** When this phone is paired and the archive's exporter fingerprint is the current partner's, import is refused (STORAGE_ARCHIVE_FOREIGN): their history would show with every direction reversed. An unpaired phone shows the export date and counts before anything is applied. Nothing in an archive proves who wrote it: anyone who knows the passphrase can write one with any content. The confirmation and the earlier-history view say so, and an archive without an exporter fingerprint is marked as of unknown origin.
9. **Who may export.** Export needs a fresh device credential or biometric check (as vault export does), shows a warning that a cloud-synced folder keeps copies outside the two phones, and writes only to a file the person picks with the system file picker. A failed or cancelled export deletes the partial file where the provider allows. Nothing about an archive is logged beyond counts and error codes.

Consequences: an archive is exactly as strong as its passphrase; a 12-character minimum with Argon2id at 64 MiB and 3 passes makes offline guessing costly but cannot rescue a guessable passphrase, and the screen says so. Import reads the file twice, so it takes about twice as long as reading it once. Settings, the sticker library, shared collections and the call log are not carried yet, and the history arrives as an earlier history beside the new chat rather than inside it. An export left part way by the process dying leaves a file that fails import (it is authenticated and truncation-checked). Measured times on a real phone are not known yet.

## ADR-083 — Calls ring and messages alert while Nook is closed

Status: Accepted (2026-12-25; revised after three rounds of security and protocol review: items 1, 2, 3 and 4 below carry the fixes). It revises parts of ADR-067 (Companion Link) at the owner's request: "calls should ring the phone and messages should reach the receiver even if they have not opened Nook, with a notification that they received a message from their partner".

**Context.**
- **Calls make no sound.** A ringing call showed a screen and, with Nook closed, a notification that played the channel's single notification sound. A phone in a pocket did not ring.
- **The Companion Link is easy to lose.** It started only when Nook came to the foreground and was never restarted. A reboot or the system ending the process stopped ringing until Nook was opened again.
- **Messages sent while apart gave no sign.** A message written while the two phones had no session waited in the sender's outbox, and the partner learned of it only by opening Nook.
- **Chat cannot be delivered to a closed Nook.** Chat keys live in the encrypted database, which is locked while Nook is locked (SECURITY_AND_THREAT_MODEL.md section 4.5). A closed, locked Nook cannot decrypt or store a chat message, and this ADR does not change that.

**Decision.**
1. **The phone rings** (feature:call `CallRinger`).
   - **Sound and vibration.** An incoming call plays the person's default ringtone (`Settings.System.DEFAULT_RINGTONE_URI`), looping, with ringtone audio attributes, plus a repeating vibration.
   - **It follows the phone's own choices.** Silent means nothing plays; vibrate means vibration only; normal plays the tone, and vibrates too when the phone's "vibrate for calls" setting is on. Any Do Not Disturb filter means no sound and no vibration (the notification still follows its channel's rules), because the sound is not tied to a notification the system could filter (security review M1). With a call or voice chat already running on the phone, it only vibrates (protocol review M1).
   - **It cannot get stuck.** Each source's ask expires on its own after 95 s, past the longest invitation; system failures make it ring less, never crash its caller; the Companion Link changes its ring state under one lock, and a timeout ends only the ring it was set for (protocol review H1). A ringtone that cannot play falls back to vibration. It loops on every supported version (a MediaPlayer, since a Ringtone loops only from API 28).
   - **Silence.** The ring notification has a Silence action (the notification itself is never marked silent, which would suppress its heads-up and full-screen screen; protocol review round 3, H1), and swiping it away silences too: this phone goes quiet until both sources stop asking, so opening Nook after a Silence does not start it again; the caller keeps waiting until the invitation ends (security review M2, protocol review round 2 M1). Each ring's Silence carries that ring's tag, so a Silence left over from an earlier ring never quiets a later one.
   - **Only what a notification shows.** Outside Nook's foreground nothing rings unless notifications are allowed for Nook and the ring channel, if it exists, is at high importance or above. A person who blocked the channel, or made it silent or low, gets no sound or vibration from either source, since nothing would show what rings (security review M1, both rounds). Any importance the person lowered on the old channel (blocked, silent, low or default) carries over to the new one, so an update never makes a discreet phone ring loudly (round 3, M-A). A ring that began with Nook on screen stops when Nook leaves the screen if nothing would show it then (round 3, L-E); before any closed-Nook ring has created the channel, nothing rings outside Nook. A newer invitation replacing the ringing one rings again even after a Silence (round 3, M1). A locked Nook on screen holds a mailbox invitation without ringing until it is unlocked, as before. The tone is prepared asynchronously, so a slow media server never blocks the main thread.
   - **It rings while the room connection's call rings.** It stops when the call is answered, declined, cancelled or times out.
   - **With Nook closed, it rings for a mailbox invitation.** It rings while the Companion Link shows its "Incoming call" notification and stops with it (a Cancel, the invitation's end, or the ring ending in Nook).
   - **One sound for both sources.** It plays while either source asks, so opening Nook from the notification neither doubles nor restarts it.
   - **The notification itself is silent.** The ring notification moves to a silent channel, `nook_ring_call`. The old `nook_ring` channel, whose sound cannot change, is deleted.
   - **Permission.** `VIBRATE` is declared (normal protection).
2. **The Companion Link comes back on its own.**
   - **After a reboot or an update.** A receiver for the protected `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` broadcasts starts it again when the person turned it on. The receiving tier is readable after the first unlock since boot, which is when Android sends `BOOT_COMPLETED`.
   - **Receiver not exported.** The system delivers its own protected broadcasts to a non-exported receiver, so no other app can reach it (security review L1). It ignores any other action and starts nothing the person did not turn on.
   - **After Android ends the process.** The service is `START_STICKY`, so Android starts it again. A restart Android refuses ends it until Nook is next opened, as before. A restart finds the switch off (turned off, or wiped) and stops at once (security review L2). Within one process the switch is read from memory, so a wipe must also stop the service; the wipe flow does that when it is wired (round 3, L-D).
   - **Permission.** `RECEIVE_BOOT_COMPLETED` is declared (normal protection).
   - **Not verified on a real phone.** Which Android versions and vendors honour a sticky restart, or a remoteMessaging foreground service started from `BOOT_COMPLETED`, has not been checked on real phones. Android 15's list of service types that cannot start from `BOOT_COMPLETED` does not include remoteMessaging, as far as the platform documentation reads.
3. **Message alerts.** A new mailbox kind, **Waiting (12)**, with an empty body (PROTOCOL.md section 17).
   - **Sending** (core:signaling `PartnerAlerts`). When this person's message, attachment or sticker is stored while the chat has no ready link, one Waiting frame goes to the partner.
     - **Only while the sender shares it** (rule 11, security review round 3 M-B). Settings → Sharing with your partner → "Tell your partner when you write" explains that the partner sees "New message", that brokers see when it is sent, and that the partner learns something was written even if it is deleted before it arrives. Like the other sharing items it is on unless turned off: the owner asked for exactly this alert, and the toggle is explained where it is shown. Off, nothing is sent until the phones meet.
     - **Only to a partner that listens.** Each session announces whether this phone would show an alert now (Caps bit 24, ALERTS, a choice rather than code): set only while the Companion Link is on and running, notifications are allowed for Nook, and message notifications are not hidden (security review round 2 M2, protocol review round 2 M2). The partner keeps the last value in the encrypted database, scoped to the pairing, and forgets it while storage is locked. Waiting goes only to a partner whose last session announced it (security review M3).
     - **It does not read the chat's own notification channel.** A person who blocked or quietened only the "Messages" channel in system settings is still announced as listening; Waiting frames then arrive and show nothing (limit d; the chat feature owns that channel, and features never import each other).
     - **Limits of a value announced once per session.** (a) A change after the session started (the link turned off or stopped, notifications blocked, message notifications hidden) reaches the partner only at the next session. (b) Until then the partner may still send Waiting frames; this phone receives them and shows nothing, so a broker sees frames that alert nobody. (c) A person who turns alerts on while apart gets them only from the next session.
     - **At once.** The first message stored apart alerts immediately, while the person is in Nook and the device is unlocked, which the sending key needs (protocol review H2).
     - **Spaced.** Within one spell apart, at most one alert every 10 minutes; a burst, a photo and its caption, or a long conversation share one. Never two alerts within 60 s, even when a link forms and drops in between (protocol review M3). Measured on the boot clock.
     - **The spell ends when the link becomes ready.** The next message stored apart then alerts again, after the 60 s minimum.
     - **A failed send is not retried.** No seeded mailbox or no broker count as failures; the next stored message tries again, but no sooner than 60 s after the failed attempt started, so a failing broker never brings two frames closer (security review round 2 L3).
     - **Never sent for** edits, deletions, reactions, typing or read markers, nor while the partner's identity changed (the chat's security alert).
     - **Cost.** O(1) time and memory: one pending job, two times (the last attempt and the last success) and two flags.
   - **Receiving.** The Companion Link hands a Waiting frame to the chat's own notification (`WaitingNotice`, bound to `ChatNotifier.onWaiting`), only while Nook is not in the foreground and the partner passes the same trust rule as a ring (security review L3). A partner allowed to ring may alert: the frame carries nothing, so it is not checked against the Chat capability separately. At most one notice every 60 s, on the boot clock (security review round 2 L6).
     - **Same rules as FR-CHAT-9.** "New message", never a name, content or count. Private on a secure lock screen, one notification replaced rather than stacked, none while the chat is on screen, and none when the person hid message notifications.
     - **The hide choice is mirrored outside the database.** It lives in the encrypted database, so it is also copied into plain app preferences (core:storage `NoticeMirror`): a single flag with no content, which a locked Nook can read. Until a first unlock has written it, alerts count as hidden; hiding takes effect before the database write and is written synchronously, showing again only after it, and the two never interleave (security review H1, round 2 L8). The phone wipe deletes every preference file.
     - **Older versions.** Earlier builds see kind 12 as reserved: they authenticate it and ignore it.
   - **What the alert does not do.** It does not deliver the message. The message still waits in the sender's outbox and is delivered, under the chat ratchet, when the two phones next have a session. Delivery while the sender's Nook is closed would need a store-and-forward path for the chat ratchet's ciphertext. That is SmallChat (reserved kind, P1), which is not built.
4. **The offer.** The Companion Link stays off by default, because it keeps a receiving key on a locked phone (ADR-067 item 2).
   - The conversation shows a one-time card under its header that says what turning it on costs: an encrypted connection, battery, and unlocking Nook to read or answer.
   - The card also says that public brokers see the phone's network address and when encrypted messages arrive, and that one receiving key stays readable while Nook is locked.
   - The card says that the partner's phone is told alerts are on, so it can send them.
   - "Turn on" asks for notifications if needed and starts the link only when they are allowed, on every Android version; otherwise the card stays and says why (security review M4, round 2 L4).
   - "Not now" hides the card for good; Settings keeps the switch.
5. **Wire.** Kind 12, body length 0, the same 256-byte padded message and frame as every other kind (golden bytes in MailboxCodecTest).

**Consequences.**
- **What brokers see.** They already see every mailbox frame's timing and size. They now see one more fixed-size frame per spell apart, at most one every 10 minutes, and only when the partner's link is on. Its timing tracks when the sender writes while apart; a Waiting is indistinguishable from an invitation (Hello) on the wire, but a broker can correlate frames with the sender's address. The header's day and index let a broker count frames within a day and generation (ADR-067), and a frame's kind stays inside the ciphertext.
- **What the partner learns.** Each session tells the partner whether this phone would show an alert now: that its Companion Link runs, notifications are allowed and message notifications are not hidden. A Waiting alert tells the partner that something was sent, which delivery would have told them anyway. It says nothing about what was sent. A message deleted before it was delivered still leaves the alert: the partner learns that something was written.
- **No security control is weakened.**
  - The receiving tier, the locked-storage rule and the chat ratchet are unchanged.
  - No new exported component: the boot receiver is not exported.
  - The plain preferences hold only flags with no content: the hide choice (`nook_chat_notice`) and the Companion Link's switch and offer state (`nook_companion`). Who the partner is and whether their link is on stay in the encrypted database.
- **Still needs both phones to meet.** A notification can arrive before the message can. When the partner opens Nook after the sender's Nook closed, the message arrives when the sender's Nook next opens and the two phones form a session.
- **Not measured.** Ringing, alerts and restarts are checked on emulators only. Behaviour under vendor battery managers needs real phones (RISKS R3).

## ADR-084 — Leaving Nook does not cut off what is on its way (delivery hold)

Status: accepted after security and protocol review (four rounds; the first two failed the design, the third passed on conditions, and the items carry every fix). Security-relevant: it extends how long storage keys stay in memory, bounded. Needs human review and measurement on real phones.

Context: the default lock delay is Immediately (ADR-037), and the room connection listens only while Nook is on screen (ADR-061). So the moment the person switches apps, storage locks, keys are zeroed and the session ends. A photo or video sent just before switching, or one arriving while the person glanced at another app, stopped part-way and waited for the next time both phones had Nook open: on real use this looked like media that "never arrives". The receiver also gave a stalled item up for the whole session after three asks.

Decision:

1. **The hold.** When Nook leaves the screen while storage is unlocked, the app lock starts a delivery hold (core:common `DeliveryHold`); a hold never starts while storage is locked. The first probe runs at once. The probe (`DeliveryProbe`, bound by the chat feature) answers whether the phones are linked and something is moving now: own messages the partner has not stored, an own file the partner is fetching in this session, a file arriving, or a received file being completed into the vault. An offer the partner has not asked for, and an item paused, skipped or resting after a stall, are not owed, so leaving Nook with only those changes nothing (second-round review H1). It does this with one count on the message state index (no message body is read, O(log n + k) for k undelivered) and three in-memory values. Its progress value changes with every chunk sealed, received or acknowledged, every message the partner stores, and every probe while a file is being completed, which is local work bounded by the file's size that no partner can stretch. When nothing is owed at the first probe, the hold ends at once and storage closes as before. A hold never starts while the screen is off: pressing the power button inside Nook closes storage at once, as before (third-round security review M2). Messages kept from an earlier pairing never count as owed. A restore stream served or fetched counts as a file moving. The bound assumes each probe returns; it is one indexed count, which the timer cannot interrupt mid-query.
2. **When it ends.** At the first of:
   - nothing owed for 2 seconds;
   - no progress for 10 seconds;
   - 120 seconds from its start, by the timer and by a boot-elapsed backstop;
   - the keep-alive service (item 4) not confirming within 5 seconds of delivery being found;
   - the screen turning off before that confirmation;
   - Nook returning to the screen;
   - an explicit Lock now;
   - Android refusing the keep-alive service, a wake lock it cannot hold, or the service's own time limit.

   Nothing the partner or another app sends can end a hold early or make it longer than these bounds; a panic lock or wipe happens from inside Nook, and so ends it first. A hold is released on every path, a failing or cancelled probe included (third-round reviews).
3. **The screen locks as chosen; content leaves memory; only keys and the session wait.** A lock that comes from leaving Nook switches to Locked at once (content leaves the screen) and veils storage. `StorageSession.contentShown` goes false, and every flow that hands decrypted content to the UI or a memory cache follows it and goes empty: the chat window, shared lists, the sticker frame cache. So the chat window, shared lists and sticker frames do not stay in the heap behind the lock screen (INTIMATE_MEDIA_PROTECTION.md row 7). The archive screen follows it too: its passphrase is zeroed and a running export or import is cancelled at the lock. Plaintext temporary files (a recording cut short by leaving) are shredded at the lock, and no new one starts behind it (third-round reviews); a recording already being imported into the vault is left to its import, which shreds it as it ends (fourth-round review M2). Not every screen's state is tied to this yet: a media draft's thumbnail and the sticker editor's images live in their screens' state until those screens end, as they did before this change. Content shows again only after an unlock and its sweep of view-once and temporary files. The transfer engine and the chat engine keep working on the open storage and store what arrives. Storage closes when the hold ends.
4. **A foreground service keeps the promise, or the hold fails closed.** Once a hold finds something on its way, the app starts a not-exported foreground service of type dataSync (`FOREGROUND_SERVICE_DATA_SYNC`, normal protection). It shows a neutral, lock-screen-secret notification ("Finishing a delivery") at once, without Android's usual deferral; it shows even when message notifications are hidden, since Android requires one. It holds a partial wake lock, renewed for each hold, and confirms the hold. A wake lock it cannot hold ends the hold. The service holds no key and no session. It is never stopped from outside before it has promoted itself. Its notification channel is silent and low importance, so it shows a status-bar icon. When the hold ends it stays awake until storage has closed its database and dropped its keys, for at most 5 seconds, so keys never wait out a sleeping phone, and then stops itself. If Android refuses it, the hold ends at once.
   - **Calls end as the screen locks.** A hold keeps delivery, never a microphone or camera: the room connection ends an active call when content stops showing, as ADR-061 requires (second-round security review H-N1).
   - **Calls wait for the unlock.** An invitation that arrives during a hold, by the mailbox or over the kept session, does not ring behind the lock screen and does not end the kept session: it waits, as it would with storage locked, and rings once Nook is unlocked while the caller still waits (third-round security review M1). A mailbox invitation is held; a session Hello alone is dropped and rings only when the caller repeats it, which a caller with a mailbox invitation does every 10 seconds (fourth-round review L1). With the Companion Link on, its neutral "Incoming call" notification rings the phone as it does with Nook closed (ADR-083), and the call itself rings in Nook once it is unlocked.
5. **The session stays only if it was wished for.** The room connection treats a hold as presence only while the phones are already linked and the session was wished for as Nook left: presence shared, or the chat or a film open then or within the last 3 seconds. A hold never starts or rebuilds a session. The app calls the lock and the room connection in a fixed order (leaving: lock first; returning: room connection first). The room connection receives "in front" and "held" as one value, written once, so it never sees a moment with neither (second-round protocol review M1), and it also follows the hold's end to let go of the session; a hold that ended while that value was being written is checked again afterwards (third-round protocol review M1).
6. **Stalled items rest instead of being dropped.** After the three asks of a stall, a receiving item rests for 1, 2, 4 then 8 checks of 10 seconds and is asked for once after each rest, from its first missing chunk, in the same session. That makes 8 Requests in all, exactly the sender's budget without progress (security L1), so a partner gains nothing. A Request from further into the file than any Ack went counts as progress on the sender, as such an Ack does, so a round after chunks arrived without an Ack is still served; each such reset needs strictly more chunks that this phone really sent in this session, so a partner cannot claim progress it never received (third-round protocol review M3). Whatever Requests and Acks claim, one item never costs more than 4 copies of itself plus 8 windows of chunks per session; counts are kept only for items this phone really serves, at most 64 per session and never forgotten within it, so Requests for made-up ids cannot reset them (fourth-round review M1). Between rests the item first waits its 3 idle checks (9 during a call), counted from the check after it starts again, so the whole in-session retry takes about 5 minutes, longer during a call. Afterwards the item is skipped for the session as before. Resting and skipped items are each capped at 64, and a finished or failed item leaves the resting set; checks run only while a rest is pending. An item that comes back from its rest goes before a restored item that runs meanwhile.

Security consequences (flagged per the org rules: this weakens a control, bounded):
- Storage keys stay in memory for up to two minutes after Nook's screen locks, plus at most the 2-second close that follows, while a delivery is moving and the keep-alive service runs. The chat window, shared lists and sticker frames do not (item 3). A call does not survive the lock (item 4). An attacker who can read Nook's process memory in that window gains the keys a 2-minute lock delay would have left. With nothing in flight, nothing changes.
- A partner or the network can influence the length: by trickling progress, up to the full two minutes; by stalling, up to 10 seconds after delivery stops.
- The partner may see Nook as open for up to two minutes after the person left, only for a session already up and wished for (item 5).
- The hold is visible as a notification from its start. When notifications are not allowed (Android 13 and newer), it is visible only in the system's task manager.
- During a hold the room connection keeps listening, so a neutral "New message" notification can arrive while Nook's screen is locked, as it would with a timed lock delay. Calls wait for the unlock (item 4).
- Android's freezer, Doze and vendor policies were not measured on real phones. Item 4 and the boot-elapsed backstop make a failure end the hold rather than prolong it.

Alternatives rejected:
- Changing the default lock delay: it weakens the screen lock for everyone, all the time.
- Finishing transfers through the mailbox: the brokers would carry large encrypted files, and store-and-forward is a separate, later decision.
- WorkManager jobs: they would need storage keys while locked, which is the same key-lifetime question with less control over the bound.

## ADR-085 — Messenger-grade design system v2

Status: Accepted (2026-12-25). Context: the owner judged the UI poor and asked for a production-grade, convenient interface in the conventions of popular messengers (conventions only: no third-party names, icons, artwork or copied looks). A survey of the UI code found:
- Material components (menus, dialogs, switches, progress) fell back to Material's baseline purple greys: only 9 colour roles were mapped, and the type roles not at all.
- Screens were stacks of buttons in cards; Settings had its Back button at the bottom and a row under the 48 dp touch target (the E2E accessibility check failed on it).
- There were no shared building blocks for headers, list rows, banners, badges, progress or empty states, so every screen styled its own.

Decision (this is the first of a series of small UI PRs; the plan covers chat rendering, the context menu, the composer, media bubbles and viewer, the call screen and the watch player):
1. **Theme.** Every Material colour role and type role maps onto the Nook tokens. New derived tokens (UX_SPEC 1.1):
   - **on accent**: black or white by contrast;
   - **on media**: light ink over pictures and video;
   - **scrim**.

   `inkOn(color)` picks the ink for any accent fill.
2. **Components** (core:designsystem): `NookTopBar`, `NookSectionHeader`, `NookGroup`, `NookListRow`, `NookSwitchRow`, `NookChevron`, `NookBanner`, `NookBadge`, `NookProgressRing`, `NookEmptyState`, `NookAvatar`. Every touch target is at least 48 dp and every row at least 56 dp. New line icons drawn in the existing style: ChevronRight, Info, Smile, Download, Retry, CheckCircle, Volume, Unlock, AudioTrack.
3. **Settings** uses them: a top bar, then grouped rows for Partner, Privacy, Sharing and App updates. Labels are unchanged, so the E2E flows and TalkBack users find the same words.
   - **The conversation.**
     - A faint doodle wallpaper behind the messages: hearts, stars, the two circles, a moon, a letter and a note, at 4 to 6 percent ink. It is drawn in code into one tile and repeated by a shader, so each frame is one rectangle, with no image asset and nothing downloaded.
     - The partner's initial avatar with a "here now" dot in the header.
     - Notices as centred pills.
     - An empty state with a headline.
     - The jump-to-newest button fades and scales in, carries a badge, and jumps most of a long distance at once before animating the rest.
     - List rows declare their kind (text, media, sticker, system), so the list reuses compositions by kind.
     - Follow-up (media viewer): the chat viewer is full screen on black with a close button at the top start; photos zoom with a pinch (1x to 5x) or a double tap (2.5x at the tapped point), pan within their own edges while zoomed, and at 1x a swipe down closes the viewer through the same path as Close, so a view-once item is shredded exactly as before. The vault's viewer zooms the same way. Gestures cost O(1) per pointer event, and nothing new is decoded or kept.
     - Follow-up (call screen): over the partner's video the status pill, the low-data and quality chips and the control bar fade after four seconds without a touch, and a tap on the video brings them back. The Cover chip never hides (FR-CALL-4 requires one tap). Nothing hides while covered, with the Quality Lab open, without partner video, or while touch exploration (TalkBack) is on, since controls that vanish on a timer would strand those users. The self view stays on screen while dragged and settles in the nearest corner. Colours over video come from the on-media, scrim and ink tokens.
     - Follow-up (message menu): the actions card has the reactions as a pill row (the chosen one filled, a tap removes it), icons on every action and delete in the danger colour; it is still the same in-window popup, so the secure flag is inherited as before.
     - Follow-up (chat list): a floating date pill while scrolling, reactions as a pill under the bubble, a tappable reply quote that scrolls to the original and lights it (an O(n) lookup only on the tap), the bubble width at most 78 percent of the window, and each message's time formatted once instead of on every recomposition.
     - The Companion Link offer (ADR-083) is a compact banner: the title, its cost in one line, Turn on, Not now and Details (the full explanation). It hides while the keyboard is open. Before, the full card and the keyboard together left the message list no room on a small screen, and new messages could not be seen while typing.
     - The offer also waits while a restore banner shows, so only one offer is on screen at a time.
     - Everything pinned under the header (banners and notices together) takes at most 40 percent of the window and scrolls beyond that. However many are showing, the messages keep room (an emulator run after a restore showed two banners leaving the list no visible message).
   - **The film player.**
     - A volume or brightness swipe shows a vertical level meter with its icon, on the side being swiped.
     - A double tap to skip shows a half-ellipse ripple on that side with a running total. Taps on one side within a second add up: "+10 s", "+20 s".
     - The scrubber's touch area is 48 dp, and its track and thumb grow while dragged.
     - Every colour over the film comes from the on-media and scrim tokens instead of hard-coded white and black.
4. **Security unchanged.**
   - Secure-window rules, `ProtectFromCapture`, dialogs drawn in the same window, the Cover tab above everything, neutral notifications and the absence of link previews all stay exactly as they are.
   - Nothing here reads content or adds a dependency.

Consequences:
- **Material components now carry Nook's colours and type.** A Material component added later inherits the tokens by default.
- **Some screens change appearance.** The Connection section (feature:call) is still card-styled; it moves to rows in a later PR.
- **Not yet reviewed by a human designer on real phones.** It has been checked by the contrast test, the E2E accessibility checks and emulator screenshots only.

## ADR-086 — Short messages reach a closed Nook (SmallChat)

Status: Accepted (2026-12-25), revised after two rounds of security and protocol review (round 1: FAIL and changes needed; round 2: FAIL on three Medium findings, and changes needed; every finding below is addressed). It builds the reserved mailbox kind SmallChat (PROTOCOL.md section 17, P1) at the owner's request: "messages should reach the other receiver even if they have not opened Nook". It amends ADR-083 item 3 ("What the alert does not do").

**Context.** ADR-083 tells a closed Nook that something waits, but the message itself waits in the sender's outbox until both phones have a session. If the sender's Nook closes before the partner opens theirs, the partner opens Nook from the notification and finds nothing. The chat ratchet cannot run on a locked phone: its state lives in the encrypted database, which is open only while the app lock is passed. PRD section 4 rules out server-side offline storage, and no helper stores frames: a broker only forwards to a live subscriber.

**Decision.**
1. **A new mailbox kind, SmallChat (13).** Its body is the message id (16 bytes), part (u8), parts (u8) and a chunk of 1 to 227 bytes. Every part but the last is exactly 227 bytes, and a message has at most 3 parts. The joined chunks are the payload:
   - flags (u8): bit 0, a reply id follows; bit 1, something written earlier in this spell apart did not go this way and waits for the next session; other bits must be 0;
   - the replied-to id (16 bytes, only with bit 0);
   - the text in strict UTF-8, at least one byte.

   A payload is at most 681 bytes. The codec is total; golden bytes, fuzzing and a round-trip property cover it.
2. **Consent on both sides, both off by default.**
   - The receiver: "Receive short messages while Nook is closed", under the Companion Link, shown only while the link is on.
   - The sender: "Send short messages to a closed Nook" (`SharedItem.EarlyTexts`), under "Tell your partner when you write" and only with it (security review H2). The content-free alert switch alone never sends content.

   Each switch states what it costs where it is shown. Turning the sender's off withdraws its queued texts at once. Turning the receiver's off crypto-shreds the kept messages directly, not only when a flow observes the switch (protocol review M2). The partner learns of it only at the next session, so until then SmallChat frames may still arrive: they are opened in memory, counted for one notice, and dropped.
   - **Android 9 (API 28) and later only.** Below it Android cannot make the private key of item 8 unusable while the device is locked, so the receiver's switch is never shown, never on, and bit 25 is never announced (security review round 2, M-3: no weaker fallback).
3. **Announced like alerts.** Caps bit 25 (SMALL_CHAT) is set only when bit 24 is set and the receiver's switch is on. The partner keeps it with the bit 24 answer in the encrypted database, scoped to the pairing.
4. **The sender's side** (core:signaling `PartnerAlerts`). A message goes as SmallChat instead of Waiting only if all of these hold:
   - the sender shares both switches of item 2 (rule 11), checked when queued and again before every part;
   - the partner's last session announced bit 25;
   - it is plain text, by an allow-list: a text row with no attachment, no capture protection, no disappearing timer, not view-once (stickers, media and Intimacy Mode never qualify);
   - its payload fits 681 bytes;
   - the bounds allow it: 8 at once, then 6 a minute, at most 8 queued, and at most 120 parts a UTC day (protocol review M4). Each part takes one index of each held generation's day chain, so texts move a chain by at most 120 a day: a receiver that missed all of them still crosses that gap well inside ADR-067's bound of 1,024, and invitations keep their room.

   Parts go in order, one at a time, each stamped as it goes; bit 1 is set as a text goes, when something earlier in the spell did not go early. A message that does not qualify, does not fit, or fails falls back to the ADR-083 Waiting policy unchanged, under the same lock. A sent SmallChat counts as the spell's alert. "Tell your partner when you write" is checked before every alert, a fallback Waiting included, so turning it off sends nothing more (round 2, M2). An edit or deletion of the message before it went withdraws it, and stops the remaining parts of one on its way (a part already published cannot be withdrawn); what it was for is then told as a Waiting, within the same spell apart (round 2, M3; round 3, L-A). Turning text sharing off, locking storage, or a partner that no longer keeps texts withdraws everything queued, the same way. A link that becomes ready drops what is still queued.
5. **The early copy never replaces delivery.** The message stays in the sender's outbox, Queued, and is still delivered under the chat ratchet at the next session; the receiver then acknowledges Delivered. "Delivered" keeps its meaning: stored on the partner's phone, acknowledged over the ratchet (rule 17). Losing the early copy (a switch off, the inbox full, a frame dropped) loses nothing. The ratchet copy is the message (security review M1, round 2 M-1): an early copy is only ever inserted, never changes a row; the ratchet copy corrects an early row that differs (body, reply, send time, protection, timer), and the update can only touch a row an early copy could have made (no protection, no timer).
6. **Deletions win** (security review H1). The receiver remembers the last 128 ids the partner deleted for both, scoped to the pairing; an early copy of one of them is never stored afterwards, whatever order the frames and the session came in. Early copies from before the current pairing are never stored either.
7. **Read is never claimed for what was not seen** (protocol review M7, round 2 H1 and M-2). A message read here from its early copy may have its Read go before the sender has its Delivered, and the sender does not apply it (a Read applies only to delivered messages), so it may show Delivered until a later message is read. No extra Read is sent: read receipts are cumulative, and a re-sent Read would also cover older messages the person never saw, or reveal a read taken while receipts were off. When a message is stored with an id below the read marker (it came after a newer one was read), the marker is held back until the next read.
8. **The receiver's Companion Link** (core:signaling `EarlyInbox`), write-only while closed (security review M2, M3):
   - **Joining parts.** In memory, at most 16 messages at a time, each for at most 5 minutes, the oldest dropped first and every dropped chunk zeroed. A part that repeats is ignored; a part count that disagrees with its message's drops the message, including a single-part message for an id with an open partial.
   - **Two records, two keys.** The *box* is wrapped under a Keystore key with no user authentication, because the Companion Link appends to it in the background. It holds an X25519 public key, a tag key and up to 64 sealed entries. The *keys* record holds the matching private key and the pairing binding, wrapped under a second Keystore key that is usable only while the device is unlocked. Both records live in the no-backup key directory.
   - **Sealing.** Each message is sealed to the box's public key: a fresh ephemeral X25519 key, HKDF-SHA256 with domain label `nook/v1/early-inbox/entry`, and XChaCha20-Poly1305 with associated data binding both public keys. A message is named in the box only by a keyed hash of its id. So while the device is locked nobody can read them back, the background code that keeps them included; anyone who can only use the no-auth key never can.
   - **Bound to the pairing.** The binding is SHA-256 over a domain label, the partner's identity fingerprint and the pairing time. A box made for another pairing is shredded, never opened.
   - **Lifecycle.** The keys are made after an unlock, while the switch is on. Once the chat has taken every message, both records are shredded and fresh keys for the same pairing are made in the same critical section, so each spell apart uses fresh keys and the next one is kept too (round 2, H2); parts being joined survive the rotation. An entry that does not open is dropped when taken, so the box still empties (round 2, L4). A full box keeps the oldest and refuses the newest, which arrives later anyway. A shred that fails is tried again.
   - **Notifying.** The neutral "New message" notification shows once per complete message, also when it could not be kept or the switch is off (parts are joined in memory either way), by the same rules as Waiting: Nook not in the foreground, the partner passing the ring's trust rule, the person's hide choice, never a name or content. A message with bit 1 makes the conversation say that more arrives when both phones are online, until the partner's phone is next ready on a link.
   - **Shredding.** Both records are shredded with the mailbox's receiving tier: either switch of the receiver turned off, the Companion Link turned off, unpairing, trust loss, restore, the phone wipe.
9. **Moving into the chat.** After each unlock, and whenever a message is kept while unlocked, the chat prepares the keys for this pairing, takes what is kept and applies each message exactly as it applies a ratchet Text from the partner, in one transaction: an incoming row with the sender's id and its id's time, state Delivered, its reply, the pairing scope check, the withdrawn ids and the unread count. It then removes what it took; a box that cannot be trimmed is shredded. A failure is tried 4 times in all, waiting 2, 4 and 8 seconds between tries (protocol review M6). This is safe to repeat: a crash between the steps inserts nothing twice. Nothing moves while the chat shows the identity-changed alert; the box is shredded instead.
10. **Cost.** Sending is O(parts) per message, at most 3 sends, and O(1) per call for the bounds. Joining is O(1) amortized per part, with memory bounded at 16 × 681 bytes. Keeping is one X25519 agreement and a rewrite of one box of at most 64 entries (at most about 50 KiB), O(n) with n ≤ 64. Taking is O(n) AEAD opens. Moving is O(n) inserts in one transaction, plus O(k) for k ≤ 128 withdrawn ids; each partner Delete also rewrites that list, O(k).

**Consequences.**
- **A security control is weakened, by both partners' choice (flagged).** While both switches are on, up to 64 short messages may wait on the receiving phone outside the chat database, until the next unlock moves them in.
  - The difference from the database is the app lock, not the device unlock. The database's Keystore wrapping key also needs no user authentication (`StorageSession`, policy as in ADR-036); the app lock keeps the database closed.
  - The kept messages are sealed to a key usable only while the device is unlocked. Reading them takes code running as Nook, or a compromised OS, on an unlocked device, but without passing the app lock.
  - The exposure is limited:
    - only text the sender did not protect;
    - at most 681 bytes per message and 64 messages;
    - only until the next unlock;
    - only while both switches are on.

  View-once, disappearing, protected, Intimacy Mode and media never take this path. Off by default on both sides (CLAUDE.md rule 3 and INTIMATE_MEDIA_PROTECTION.md threat 14: each person decides, with the cost stated where the switch is).
- **What brokers see.** One to three fixed-size frames per message (times two while two generations are held), instead of one Waiting per spell. The frame count reveals a coarse length (up to 227, 454 or 681 bytes) and the timing of each message written apart. Content stays sealed under the mailbox ratchet, signed by the sender.
- **Crypto.** Mailbox keys are symmetric, one per message, seeded from the hybrid post-quantum session (ADR-067). The early copy is not protected by the chat ratchet's post-compromise healing. The at-rest sealing uses classical X25519: its purpose is that the background cannot read back what it kept while the device is locked, not long-term confidentiality, and the box is shredded within one spell apart. Rule 19 allows async messages under the mailbox ratchet.
- **Residual risks.**
  - A part already published cannot be withdrawn: an edit or deletion arriving later corrects or removes the message at the next session, and item 6 keeps a deleted one from being stored again.
  - The sender's day count and queue live in memory: a restarted process starts them again. More than about 1,024 frames in one day on one chain would then exceed what a receiver that missed them can cross, and its early copies fail until the next session (nothing else is lost).
  - An early copy read before the phones met may show Delivered rather than Read at the sender until a later message is read.
  - The withdrawn-id list keeps the partner's last 128 deletions: a waiting early copy of an older deleted message that never reached this phone by the ratchet could be stored again (bounded by the box's 64 messages).
  - Each sent part's encoded frame is zeroed after use, but the mailbox and MQTT layers may hold sealed (encrypted) copies briefly.
- **Older versions** see kind 13 as reserved: authenticated, then ignored. They never announce bit 25, so they are never sent one.
- **Still needs the receiver's link running.** A phone that is offline when the frames pass gets the message at the next session, as before.
- **Not measured on real phones** (RISKS R3).

## ADR-087 — "Thinking of you" pulses and "Can you talk?" ride the chat ratchet (M9A)

Status: Accepted (2026-12-25). Builds COUPLE_FEATURES.md B4 (FR-LD-7) and A4 (FR-LD-3) from roadmap M9A. Refines PROTOCOL.md section 14, which named Pulse, TalkRequest and TalkAnswer as control-channel messages.

**Context.** A pulse and a "Can you talk?" are tiny, explicit, asynchronous signals between the two phones: queued while apart, shown once, never lost silently. The control channel is not encrypted under the chat ratchet, has no store-and-forward, and a control type unknown to the partner ends the session. Shared collections (rule 12) are for state both partners edit, not for one-way messages that are consumed once. feature:together may not import feature:chat (ARCHITECTURE.md section 3), and rule 19 forbids application data under a static key.

**Decision.**
1. **Carriage: chat type 14 (Together) inside the chat ratchet, behind Caps feature bit 26 (TOGETHER).** The payload is one Together message (PROTOCOL.md section 14.1), 1 to 258 bytes, padded like every chat message. Every message the engine sends today (a signal, or an Ack naming one id) fits the 256-byte bucket; an Ack naming all 16 ids it may carry (258 bytes, a 263-byte padded body with the chat type, length and padding prefix) would move to the 1,024-byte bucket, so batching Acks would change the size pattern and needs its own review. Like types 12 and 13 it is never sent outside the ratchet, so it inherits the ratchet's authentication and post-quantum protection. A phone never sends type 14 to a partner whose bits for the session do not announce bit 26. The port is not strict (like shared sync): a Together message proves the partner read this phone's bit, so it is accepted before the partner's own bits arrive.
2. **The boundary.** core:protocol owns the codec (`TogetherCodec`: Pulse, TalkAsk, TalkReply, Ack; total, golden-tested, fuzzed). core:shared owns the port type `TogetherSyncPort : SharedSyncPort`, the same `SharedLink` contract shared sync, history checks and restore use, so feature:chat links it like any other ratchet port (`RatchetPort`) and feature:together implements it without either importing the other. The app binds the one piece that crosses features: the neutral notice for a closed or backgrounded Nook goes through the chat's own notification (`ChatNotifier.onWaiting`), so it says only "New message", follows the person's hide choice, and is spaced like every other notice.
3. **Delivery means stored.** Own signals wait in an outbox until the partner's Ack says they are stored on its phone (rule 17's meaning of Delivered). They go again on every new session and on every resync the chat asks for. The receiver de-duplicates by message id (the last 64 ids) and acknowledges a duplicate again. A signal that arrives while storage is locked, or that could not be written, is not acknowledged, so the sender sends it again.
4. **Bounds** (ENGINEERING_STANDARDS.md section 4):
   - **Outbox:** at most 16 signals.
   - **Merging:** taps on a pulse that has not left yet only raise its count (at most 50 on the wire). So taps while apart travel as one message. A pulse handed to a link, or kept as handed before a crash, is never merged into: a resend under the same id would lose the extra taps.
   - **Sending rate:** a token bucket for pulses (6 at once, then one per 10 s) and one for questions (2 at once, then one a minute). Over the limit the tap is refused with a calm line ("That is a lot at once"), never queued without bound.
   - **Receiving rate:** 32 signals at once (an honest partner's full outbox on a new session plus once more on a resync), then one a second. Duplicates count. More are dropped unacknowledged and come again later.
   - **Floods:** pulses that arrive within 2 minutes of the newest pulse card join it (its count stops at 999), so a flood is one card. At most 3 haptics at once, then one per 5 s, and at most one notice a minute.
   - **Cards:** at most 12, the oldest dropped first.
   - **Chat side:** at most 64 inbound messages wait for the actor; more ends the chat session plainly, as for shared sync. An honest partner sends at most 48 at once (its outbox on a new session and on a resync, plus one Ack per signal of ours).
   - **Local taps:** at most 8 of the person's actions and dismissals wait for the actor. More are refused at once with the "That is a lot at once" line, so taps during a slow send never take the inbox places the chat port relies on.
5. **Haptics: a fixed, bounded table.** The wire carries only a pattern number (1 Tap, 2 Heartbeat, 3 Kiss, 4 Knock, 5 Hug). The phone plays its own waveform for it: at most 12 segments, 1.6 s and amplitude 160 of 255, alternating off and on so a motor without amplitude control keeps the rhythm. A haptic plays only while Nook is in front and never while the ringer is silent. It uses the VIBRATE permission already allow-listed by ADR-083.
6. **"Free to talk" follows presence sharing (rule 11).** An answer carries the "free to talk" flag only while the answerer shares presence (`SharedItem.Presence`), and only with Now or In 10 minutes. Sharing is read when answering and again before every send: an answer queued while sharing was on, and still waiting when it is turned off, has the flag cleared (kept under the same id) before it leaves. The flag is the only state the feature could reveal beyond the person's explicit answer, and with presence off it never leaves the phone (unit tests for both paths). An answer counts only when it names a question this phone has open (one still waiting, or one of the last 4 the partner stored and has not answered); any other answer is acknowledged and shows nothing. Dismissing the answer card ends its "Free to talk". The receiver shows "Free to talk" for 30 minutes from the answer (from 10 minutes later for "In 10 minutes"), by its own clock. Partner times are display hints, clamped to the past week and never the future.
7. **Storage.** One row of the encrypted database's setting table (`together.state`): the pairing epoch, a colon and the state in Base64, at most about 5 KiB. It needs no schema migration. The row is pairing-scoped: unpairing (`resetPairingData`, used by removal and by a rolled-back verification) deletes it in the same transaction that advances the pairing epoch, and the engine reads its state again whenever the partner changes, so a new partner never sees the last one's pulses, questions or "Free to talk", not even before the first session. As a second guard, a value of another epoch reads as empty and is deleted, and a save under a stale epoch deletes instead of writing. A restore swap (ADR-072) keeps the row, like history: it is the same relationship. The state codec is local, versioned and total: a torn or foreign value reads as empty.
8. **UI.** Our space gains a Together panel from the app through a new `together` slot of `RoomScreen`, shown only with a verified partner. It holds a 64 dp heart: tap sends a heart pulse, hold opens the pattern row. Beside it is "Can you talk?". Under them are one quiet status line and the cards: pulses ("Your partner is thinking of you (3 times)") and the partner's answer, each with Dismiss, and the partner's question with the four answers. A pulse that arrives while the panel is on screen makes the heart beat once, unless motion is reduced (the design system's flag or the system's animator scale), and is announced politely to screen readers. Every target is at least 48 dp; icon-only controls carry labels.

**Consequences.**
- **Not built: the mailbox path for a closed Nook.** Mailbox kinds Pulse and TalkRequest stay reserved (PROTOCOL.md section 17). A signal reaches the partner only when both phones have a session (a quiet session while both are open, or a call). Until then it waits in the outbox, and the card shows when they next connect. A partner whose Nook is closed learns nothing until then.
- **Older builds** never announce bit 26 and are never sent type 14; a phone without the feature ignores the port entirely (`together` is optional in `ChatEngine`).
- **Residual risks.**
  - The de-duplication window is 64 ids: a signal whose Ack was lost and that is resent after 64 newer ones arrived would show twice (one extra card, nothing else).
  - The send limits live in memory, so a restarted process starts them again. The outbox bound still holds.
  - "Free to talk" uses the partner's send time, clamped, so a partner's clock that is far behind shortens the window.
- **Cost.** O(k) per signal over lists bounded by item 4, and one state write of at most about 3.5 KiB per change; the haptic table lookup is O(1).
- **Not verified on real phones** (RISKS R3): checked in JVM tests only, including the real ratchet over the fake chat pipe.

## ADR-088 — Shared countdowns and special dates (M9A, FR-LD-4, FR-LD-5)

Status: Accepted (2026-12-25). It builds COUPLE_FEATURES.md A5 (shared countdown) and the special-date part of A6 in feature:planner, as the first collection type registered with the shared collections engine (ADR-066). It also changes how the app registers collection types (item 6) and places countdowns in feature:planner rather than feature:together (item 8).

**Context.** Both partners want to see "how long until we meet" and their special dates, edit them from either phone, offline included. Rule 12 says every collaborative feature is a typed layer over core:shared, and rule 11 says a person's state (a time zone among it) is never sent unless they choose to. Time maths must hold across daylight-saving changes and with the partners in different zones.

**Decision.**
1. **One collection, one item type.** Collection type `0x0201` (planner countdowns), a singleton per pairing; item type 1 (a countdown). Each countdown is an item of an add-wins set whose whole value is one last-writer-wins register (PROTOCOL.md section 12.4): concurrent edits of one countdown keep the later one (equal logical clocks: the higher author rank), an edit concurrent with the partner's deletion keeps the countdown, and a deletion after an edit removes it. Fields are not merged separately: a countdown is small and edited as a whole. No per-feature sync exists: the engine carries and merges the operations under the chat ratchet (rule 19).
2. **Three kinds.**
   - **At:** one moment (epoch milliseconds), the same instant on both phones.
   - **On day:** an all-day date, floating. It begins at midnight wherever each phone is.
   - **Yearly:** a special date or anniversary (month and day, optionally the first year for "3 years"), floating. February 29 falls on February 28 in years without one, which is how most people keep a leap-day birthday; editing keeps the 29th.
3. **The value bytes** (PROTOCOL.md section 12.5): version 1, kind, flags, the title (1 to 240 bytes of strict UTF-8), the zone (only for At, only with flag bit 0), then the kind's fields. The decoder is total: a newer version or a broken value gives null and the item is skipped, never shown wrong; a zone this phone's time zone database does not know is dropped, not the countdown. Golden bytes, a round-trip property, fuzzing, mutation and truncation tests cover it.
4. **The time zone is opt-in per countdown (rule 11).** A moment carries its setter's zone only when the setter turns on "Show my time zone" in the editor, off by default; then the partner also sees the time "in Kolkata". Off, the zone is not in the bytes at all; floating dates never carry one. The switch starts off in every editing session, a new countdown and an edit alike, and never from the stored zone or this phone's zone: countdowns do not record who set them, so a stored zone equal to the editor's may be the partner's, and starting the switch from it would share the editor's zone without their choice (and whether a zone survived an edit would tell the partner whether the editor is in their zone). So any edit drops a stored zone, the editor's own or the partner's, unless the editor turns the switch on in that session (the more private choice). The switch is also subordinate to the global sharing controls of COUPLE_FEATURES.md ("Sharing with [partner]": "Local time and time zone" and "Pause all sharing"), not built yet: when they are, time zone off or sharing paused means no zone in the bytes whatever this switch says (`CountdownDraft.toCountdown`'s `zoneSharingAllowed`, which the editor passes as true until then). Unit tests check the bytes for both states, that the saved value does not depend on the editor's zone, and that the global hook removes the zone.
5. **Time maths from an injected clock** (`NookClock`) and the phone's current zone, read at every tick (20 seconds) so a zone change while travelling shows at once.
   - A moment counts exact elapsed time: days are whole 24-hour periods, then hours and minutes. Across a daylight-saving change the hours shown are the hours that will pass (noon Saturday to noon Sunday over New York's spring-forward is 23 hours).
   - A floating date counts calendar days in the viewer's zone ("Tomorrow" is 1, whatever the hours). Its ring shows how much of today has gone, on the day's real length (23 or 25 hours); a midnight a gap skips begins at the first valid instant.
   - A local time the editor picks inside a gap moves forward by the gap; one inside an overlap takes the earlier offset (java.time's rules).
   - Cost: O(1) per countdown (a zone-rules lookup is a binary search in a bounded table); the list is sorted in O(n log n): today's first, then upcoming by when they begin, then passed ones (most recent first), ties by identifier so both phones agree.
6. **Collection types are a Hilt multibinding.** The app builds `SharedEngine` with `SharedTypes(Set<SharedType>)`, the set declared with `@Multibinds` in the app (so it may be empty) and filled by each feature's own Hilt module with `@Provides @IntoSet` (feature:planner provides `0x0201`). The app no longer lists types; features still never import each other. Types are sorted by identifier, and a duplicate identifier fails at startup (the `SharedTypes` invariant). A partner whose build lacks a type is never sent its operations (the summary lists types), so older versions simply do not see countdowns.
7. **Bounds.** Titles: 1 to 60 characters (code points) and 240 bytes, trimmed; control characters, direction overrides and isolates, line and paragraph separators and lone surrogates are refused. Dates: years 1900 to 2200. An add is refused (PLATFORM_RESOURCE_EXHAUSTED) once 100 countdowns are present as this phone sees them, both phones' together and unreadable ones included, since countdowns do not record who set them; the New button uses the same count. The list reads at most 200, since both phones may each add up to 100 while apart. Local writes are serialized and time out after 10 seconds (STORAGE_IO). A storage transaction cannot be stopped partway, so a timed-out write may still commit; the editor therefore takes one item identifier per editing session and an add of an identifier already present writes nothing and succeeds, so a retried Save never adds a countdown twice; STORAGE_LOCKED while locked; STORAGE_NOT_FOUND when editing one the partner removed.
8. **Where it lives.** Countdowns are in feature:planner (dates and plans), not feature:together as ARCHITECTURE.md listed; feature:together keeps presence-like features (Two Skies, status, pulse). ARCHITECTURE.md section 3 is updated.
9. **UI** (UX_SPEC.md section 3.10). Our space shows a "Next countdown" card (only with a verified partner, like Watch together) with the countdown ring: days in serif type in the centre, the part of the day gone in the couple's blended gradient, and a small heart at the arc's end. The arc eases in over the long motion duration; with reduce motion (the theme's flag, or the system's animator duration scale at 0) it is drawn at its value at once. The card opens the list; a tap on a row edits it; New adds one. Date and time pickers open in dialogs that inherit the window's secure flag (ADR-059). Every control is at least 48 dp, icon-only ones have labels, and TalkBack reads each row as one button with its title, time left and date.

**Consequences.**
- Countdowns sync only through the chat ratchet session, so a change made apart reaches the partner at the next session (as all shared state, ADR-066).
- Whole-value registers mean two partners editing different fields of one countdown at the same time keep only one edit; acceptable for a title and a date, and stated in the screen's footer.
- The title and dates are shared content the person chose to share; they are stored sealed in the encrypted database, never logged (`Countdown.toString` is redacted), and never shown in notifications.
- Not built yet: advance reminders on both phones (A6), "days together" counters, the home-screen widget (P1), a cover image, and the sealed surprise attached to a date (C4).
- Checked in JVM tests only; not on emulators or real phones.

## ADR-089 — Sealed letters ride the shared collections engine (M9B, C1 text)

Status: Accepted (2026-12-25). Builds COUPLE_FEATURES.md C1 (scheduled reveal, P0) for **text only**. Photo, voice, sticker and video letters, C2 to C5, the voice alarm and the sender's "peeked early" flag are future work. It replaces the control messages SealedDeliver and SealedOpened that PROTOCOL.md section 14 listed for this purpose: they were never built.

**Context.** A letter is written now and opens later on the partner's phone. Rule 19 requires it to ride the chat ratchet, never a static key. Rule 17 requires delivery to mean "stored on the partner's phone". It must survive both phones being offline, a reboot and process death. And features may not import each other: feature:sealed cannot call feature:chat.

**Decision.**
1. **Transport: the shared collections engine, not a new chat message.** Letters are items of one singleton shared collection, type 0x5E01, item type 1 (letter), registered by the app. The engine already gives what is needed:
   - its operations ride the chat ratchet as chat type 7 (ADR-066), so rule 19 holds;
   - they are stored in the encrypted database (SQLCipher) on both phones, the same at-rest protection as chat messages;
   - they wait in an outbox while apart and are acknowledged once stored on the partner's phone (rule 17);
   - they are bounded, paced and resynced.

   Nothing in feature:chat, core:rtc or the chat wire format changes, so there is no feature-to-feature dependency and no per-feature sync (rule 12). The port is the engine's own: feature:sealed writes through `SharedEngine.change` and reads `SharedEngine.items`, and the app wires chat's ratchet to the engine as before. A partner build that does not register the type never receives letters: a batch goes only for types both phones listed. Letters then wait until both phones know the type.

   **Frozen item types (security review L4).** The engine refuses an Add with an item type outside the registered set, which stops the collection's sync for the session. So the item-type set of 0x5E01 stays {1}: new letter kinds use the value's kind byte (item 2), which older builds skip. A new item type would need a new collection type (PROTOCOL.md section 12.5).
2. **The value codec lives in core:protocol** (`nook.core.protocol.sealed.SealedCodec`, PROTOCOL.md section 12.5), next to the other wire codecs, with golden bytes, a round-trip property, truncation, mutation and random-input tests. Layout: version (1), kind (1 = text), mode (1 = moment, 2 = local minute), time (i64), text (u16 length, 1 to 2,000 bytes of strict UTF-8). It is at most 2,013 bytes, inside the 2,048-byte shared value. An unknown kind (a newer phone's photo letter) is skipped, never shown wrong.
3. **Sent and received are told apart by the engine's authenticated author.** `CollectionItem.valueByPartner` (core:shared, additive) is true when the value came from the partner's phone over the session. The letter carries no sender field that could be forged or go stale after a restore.
4. **Reveal time without the partner's zone.** By default the sender picks a wall-clock time "in their time zone": the letter carries a *local minute* (date and time, no zone). The receiving phone reads it in its own current zone, so "Dec 31, 23:59" opens at 23:59 wherever the partner is, and nobody's zone is ever sent or needed (rule 11: nothing about either person's state is shared).
   - Turning the switch off seals an exact *moment*, computed in the sender's zone, the same instant for both.
   - Daylight-saving gaps move forward by the gap; a repeated hour opens at its first occurrence.
   - **Zone pin:** a local-minute letter never opens earlier than it would have in the zone the receiver was in when it arrived. Moving the phone's zone east cannot open it up to a day early. Travelling west still opens it at the later local time.
   - **Send window:** a moment must be in the future. A local minute must still be ahead somewhere on Earth (UTC-12). Both are at most five years ahead. A local time that has already passed where the partner is opens on arrival.
5. **Seal and reveal state machine** (`SealedLedger`, pure). A received letter is Sealed, then Ready, then Opened. Phases only move forward and are kept per phone in two encrypted settings rows (`sealed.records`, `sealed.clock`; at most 512 records, oldest out first). Before Opened the screen is never given the text: a sealed or ready envelope shows only a countdown or "Ready to open". Opening plays a short flap animation, or none under reduce motion (the app's setting, or the phone's animator scale at 0).
6. **Clock tamper evidence** (`ClockGuard`). It persists the high-water wall time and an anchor (wall time, boot-elapsed time, Android's `BOOT_COUNT`):
   - **Rewound:** a wall clock more than 2 minutes below the high-water mark. Nothing opens, already opened letters stay open, and the screen says calmly that letters wait until the time looks right. This survives reboots.
   - **Ahead:** within one boot, time may not run ahead of the anchor plus elapsed time by more than 2 minutes. Letters then open by the monotonic estimate, not the moved clock, for as long as the boot lasts or until the clock is put right. The anchor does not move within a boot, so creeping forward under the tolerance gains nothing.
   - **Release (rewinds only):** a rewind that lasts 24 hours of real time in one boot is accepted as the truth, so a phone whose clock was genuinely behind is not stuck for ever; this can only make letters open later. A clock *ahead* is never released within the boot (security review M1: releasing it let a clock moved forward for a day open every letter in between early). The cost: a phone whose clock was genuinely wrong and then corrected forward opens letters by the monotonic estimate, late by at most the old error, never early, until the next reboot. "Late, never early" is the rule throughout.
7. **Reveal while closed.**
   - While Nook is unlocked, the engine evaluates at each opening instant, whenever letters change, and at least once a minute.
   - It arms one AlarmManager alarm on the elapsed-realtime clock, so changing the wall clock neither fires it early nor delays it. The alarm uses `setExactAndAllowWhileIdle` only below Android 12, where no permission is needed. From Android 12 it uses the inexact `setAndAllowWhileIdle`, which can come some minutes late in Doze; opening Nook always checks at once. **No new permission:** SCHEDULE_EXACT_ALARM is not requested, and RECEIVE_BOOT_COMPLETED and POST_NOTIFICATIONS are already allow-listed.
   - So the alarm can be re-armed after a reboot without the database, the next up to 16 opening instants (times only: no text, names or identifiers) are mirrored in app-private preferences (`nook_sealed_alarm`). They are AES-256-GCM-wrapped under their own Android Keystore key (`nook.sealed-alarm`, label `nook/v1/wrap/sealed-alarm`; no user authentication and no unlocked device, since the receivers run while the phone is locked), so a copy of the file alone reveals nothing (security review M3). When the key cannot be used the entry is removed, never written in the clear; the letters then open at the next unlock. Like every Nook file they are excluded from backup, and the wipe deletes the key and the file (SECURITY_AND_THREAT_MODEL.md section 4.5).
   - The app's scheduler re-arms whenever the mirror differs from what the pass wants, not from an in-memory copy: the alarm receiver rewrites the mirror by the wall clock while Nook is closed, and a force stop clears alarms but not the mirror (security review L2).
   - Two non-exported receivers handle the alarm and BOOT_COMPLETED / MY_PACKAGE_REPLACED.
   - A letter whose time came while the phone was off, offline or locked opens on the next unlock.
8. **Notification:** "Something for you". There is no text, name or count, it is private on a secure lock screen, there is none while Nook is in the foreground, and there is none when the person hid Nook's notifications or that choice was never read (fail closed, ADR-083). One already posted is withdrawn on the next pass once notifications are hidden. The channel is named "Reminders", since system settings show channel names (security review L3).
9. **Bounds and cost.**
   - At most 256 letters are read, both partners together, and a phone may have 128 of its own at once (PLATFORM_RESOURCE_EXHAUSTED beyond).
   - The sender may take a letter back at any time, and the receiver may delete it once opened. Both remove it from this phone at once and from the other at the next session.
   - The sender's phone never learns whether a letter was opened. Once a letter's time may have come anywhere (a moment: that instant; a local minute: when it comes in UTC+14; less a 5-minute margin for clocks and refresh), Take back becomes "Delete from both phones" and the confirmation says the partner may already have read it. Before that, it says the letter leaves their phone only when both are next online, so they may read it if its time comes first (security review M2, rule 20).
   - One pass costs O(n log n) for n ≤ 256 letters, plus two settings reads and one write, and one Keystore unwrap of the alarm mirror (a wrap too when the instants changed). Codecs are O(size). The clock guard is O(1).
   - Records of letters no longer in the collection are dropped when the whole collection was read; when the read was cut off at 256, absent records are dropped oldest first only above 512, so a present letter's record is never evicted (an evicted Opened record would go back to Ready, and a Sealed one would lose its zone pin). `sealed.records` is pairing-scoped (`SharedSettingKeys.PAIRING_SCOPED`): unpairing deletes it; `sealed.clock` is the phone's own and stays (security review L1).

**Consequences.**
- **A gentle lock, not a security boundary (honest claim, rule 20).** The receiving phone holds the letter and the key to read it, in the same encrypted database as chat. Sealing is a UI and time lock, not cryptographic time-lock: someone with the unlocked phone and tools can read a letter early, and a clock moved forward *before a reboot* is trusted (only the high-water mark survives a reboot). Key withholding by the sender was considered and rejected for this slice. It would need the sender's phone online at reveal time, which contradicts "opens while offline". The composer says so in one line.
- **Metadata outside the database:** the alarm mirror holds up to 16 future instants in app-private storage, wrapped under a no-auth Keystore key: unreadable from a file copy, readable by code running as Nook. The alarm itself is visible to the OS as with any app.
- **Not built (security review L4, second half):** the sender's screen does not yet show whether a letter has reached the partner's phone ("Waiting to reach their phone" or "On their phone" from the engine's acknowledgement state), nor a note when the partner's build has not listed type 0x5E01. Until then a letter to an older build waits silently.
- **Without a boot count** (a platform that does not give one) a reboot is detected only when elapsed time went back, so a forward jump just before a long-uptime reboot could go unnoticed. That is the same playful-lock caveat.
- **Delivery needs both phones online at once**, like every shared operation. Letters do not use the mailbox.
- Media letters, C2 to C5 and the sender's "opened" and "peeked early" signals are not built.
- Not verified on emulators or real phones (JVM tests only). The security review's Medium findings (M1 to M3), Low findings L1 to L3 and the documentation half of L4 are addressed above; the Keystore wrapping of the mirror is JVM-tested with the fake wrapper only.

## ADR-090 — Live reactions over calls and films (M9 overlays)

Status: Accepted (2026-12-25). It builds the first traffic of the overlay channel (PROTOCOL.md section 9, ARCHITECTURE.md 6.4) for FR-WATCH-7 and the call's reactions (UX_SPEC.md 3.4 and 3.5), and resolves the open question of PROTOCOL.md section 4 about replays on that channel.

**Context.** M9 asks for a reactions tray and floating reactions over video calls and the watch player, with rate limiting and a flood test. Both screens must render the same thing, but feature:call and feature:watch may not import each other, and the overlay channel (id 4, unordered, unreliable, its own keys and a 64-entry sliding window) was negotiated but never read.

**Decision.**
1. **Wire.** Overlay message type 1, Reaction: kind u8 (six closed values: heart, kiss, laugh, fire, tear, blush) and position u8 (0 none, or 1 to 100 percent across). Exactly 3 bytes; the codec (core:protocol `OverlayCodec`) is total with typed errors and covered by a round-trip property, frozen golden bytes, an exhaustive single-byte mutation test, random input and the mutation fuzzer. The planned timestamp is not sent: the phones' clocks differ and it adds metadata without use; staleness is measured on the receiver (1.5 seconds from opening).
2. **Gating.** Caps bit 27 (`ProtocolFeatures.OVERLAY`), which both phones must announce, as for Watch. Bit 26 was first chosen but is held for Together (ADR-087), so the overlay moved before either merged (security review H1); core:protocol's `ProtocolFeaturesTest` finds every feature constant by reflection and fails when two share a bit, so a merge that keeps both on one bit cannot pass. Once Caps is known, an overlay frame from a partner that did not announce it, or to a phone that did not, is a security failure of the session, checked before the channel's closed state (as for the stream channel). Frames before the partner's Ready and Caps are dropped unopened (the channel is lossy; nothing is kept, no counter moves) but remembered, and judged when Caps arrives: a partner whose Caps lack the bit fails the session the same way.
3. **Replays stay fatal.** A frame that fails authentication or the 64-entry window ends the session, as on every channel (CLAUDE.md rule 3: fail closed). Honest traffic cannot reach the window's edge: the sender bound below allows at most 20 frames in any burst. No security control is weakened.
4. **Bounds (all O(1) per event).**
   - Sender: the app's `LiveReactions` takes a token bucket of 5 a second, burst 10 (press and hold sends 5, 200 ms apart); the session manager adds its own ceiling of 8 a second, burst 20, whatever its callers ask. A send never waits for a busy channel; the reaction is dropped.
   - Receiver: an opened payload longer than 16 bytes (a reaction is 3) is malformed, zeroed before any copy and turns the overlay off for the session; the session queue holds 32 payloads of at most 16 bytes and drops the newest; every plaintext copy, inbound or outbound, is zeroed once read, sent or dropped; then payloads of another session or older than 1.5 seconds are dropped, and PROTOCOL.md section 9's limiter (8 a second, burst 20) runs before decoding. The sender's bound sits below the receiver's, so an honest phone is never cut.
   - Screen: core:designsystem `ReactionStage` shows at most 12 reactions, pushing out the oldest; add is O(1), each frame touches at most 12 layers and recomposes nothing. A flood test feeds 10,000 reactions and proves the cap and the constant work per event; another feeds 10,000 payloads to the receiver and proves only the bucket's share gets through.
5. **Malformed means off for the session.** A payload that passes authentication but does not decode turns reactions off for that session on that phone (sending too), the analogue of a malformed Watch message ending the watch session. The call and chat go on. The overlay channel closing, before or after confirmation, likewise only stops reactions for that session. In each case the reactions button and tray go away for that session (`OverlayTransport.overlayClosed` and the reactions layer's own refusal both feed `LiveReactions.available`).
6. **Live only.** Reactions are never stored, logged, put in the chat history, counted or shown in a notification. A screen that is not open misses them. The overlay is not a person's state (rule 11): every reaction is an explicit tap.
7. **Modules.** core:rtc gets `OverlayTransport` (implemented by feature:call's `CallCoordinator`, like `WatchTransport`) and the app-wide `LiveReactions`, provided by feature:call's Hilt module and injected into both view models. core:designsystem gets the tray, the floating layer and the stage, plus its first string resources (the reaction labels), so both features show the same thing without a new module. The tray's codes and the wire's are checked against each other in feature:call's tests (the two core modules do not depend on each other).
8. **Accessibility and motion.** Every tray target is 48 dp and labelled ("Send a heart"); press and hold is also TalkBack's second action ("Send several"). A partner's reaction is announced politely through a live region at most every 2 seconds, and ticks the haptics (CLOCK_TICK, following the system's haptic setting) at most every 250 ms. With Nook's reduce-motion, or the system's animator duration scale at 0, a reaction appears in place and fades, without rising, wobble or pop. Colours come from tokens only (my accent and the partner's as a soft halo).
9. **Placement.** In a call, the reactions button and the tray live among the controls (ADR-085): they fade with them and the tray closes when they hide. In the player, the button sits in the top bar and the tray just under it at the end, clear of the centre transport buttons in either orientation; it closes when the controls fade or the screen is locked. Neither shows while the partner cannot see a reaction.

**Consequences.**
- An observer of the encrypted path sees a 55-byte frame when someone reacts, and when, but not which reaction or where. Timing of reactions was already visible to the partner by design.
- Bit 27 is the overlay's Caps bit; bit 26 belongs to Together (ADR-087). Any later feature takes the next bit no constant uses, and `ProtocolFeaturesTest`'s frozen table changes with it (PROTOCOL.md section 5 and `ProtocolFeatures` change together).
- Older builds never announce bit 27, so they are never sent a reaction, and their phones never show the tray.
- Not built: the custom favourite reaction, TextBubble and CoverPulse (still planned in PROTOCOL.md section 9), sticker reactions over video (M9D), and a setting to turn reaction haptics off (the system's haptic setting applies).
- Not measured: frame time under a flood on a real phone (the ROADMAP's "no frame drops beyond threshold") and TalkBack's announcements on a device. Checked in JVM tests only.

## ADR-091 — Messenger-grade voice notes: hold to record, inline player, waveform computed on each phone

Status: Accepted (2026-12-25). Context: voice notes worked (M6) but felt like files. You tapped the microphone, pressed Stop, confirmed a send preview, and the note arrived as a blurred "Voice note · 42 KB · Tap to view" tile that opened a full-screen player with only Play and Pause. The owner asked for voice notes in the conventions of popular messengers (conventions only, as in ADR-085: no third-party code, icons, artwork or names).

Decision:
1. **Recording (feature:chat `VoiceGesture`, `VoiceComposer`).**
   - Holding the microphone records. Releasing sends. Sliding left past 120 dp cancels. Sliding up past 80 dp locks the recording hands-free, and the strip then offers Cancel and Send.
   - Anything shorter than 600 ms counts as a tap: it is discarded and a hint explains "hold to record".
   - While recording, a pulsing red dot (steady when motion is reduced) and the elapsed time replace the text field.
   - The attach menu's Voice note and TalkBack's activate action both start a hands-free recording, since a screen reader cannot hold.
   - The gesture is a pure state machine with O(1) work per event, tested without a device. The recorder, the private temporary file, and its shredding on every path that does not send (cancel, too short, the screen paused or gone, lock or cover through `StorageSession.contentShown`) are unchanged from M6 (security review M7).
   - The microphone permission is asked on the first press, as before.
2. **Release sends without a preview.** The note goes through the same import, stripping and offer as any recording (`ChatMediaViewModel.sendVoiceNote`), with the composer's reply and its screenshot-protection chip.
   - Until the person has seen the first-media notice, the note opens the send preview instead, so that notice still comes first (INTIMATE_MEDIA_PROTECTION.md section 6).
   - **What the preview said is shown while recording (security review of this ADR, M1 and M2).** For as long as a note is held or locked, the composer shows the preview's "Encrypted for [partner], who you verified" line (FR-MEDIA-5) and, when the note is protected, the best-effort caption (FR-MEDIA-19). The screenshot-protection chip shows whenever a new message can be written or recorded (not only once the field has focus), so protection can be chosen before the release that sends. The chip's value at the moment of sending is the one used.
   - Voice notes sent from this phone were never view-once, and still are not.
   - **A received view-once voice note never plays inline (security review H1).** The wire allows view-once on any attachment kind (PROTOCOL.md section 6), so another version or a modified app can send one. Such a note keeps the "tap to view" tile and opens in the viewer, which consumes it before anything is decoded or played, tells the sender, and crypto-shreds it when it closes (FR-MEDIA-7). No waveform is decoded for it.
3. **Inline player (feature:chat `VoicePlaybackCoordinator`, core:media `VaultVoiceTracks`).** The bubble has:
   - a 48 dp play and pause button;
   - waveform bars that fill with progress, where a tap or drag seeks (a 48 dp strip, a slider for TalkBack, mirrored right to left);
   - the elapsed or total time;
   - a speed chip that cycles 1x, 1.5x and 2x and stays chosen for the following notes.

   **One note plays at a time.** Starting another note releases the first. A note opened after another was chosen is released as soon as its open ends. Opening is bounded by 10 seconds.

   **Playback pauses** when the screen pauses, when a call starts (the conversation's presence turns to In call), and when another app or a phone call takes the audio (transient audio focus).

   **Playback is released** (the `MediaPlayer`, its decrypting vault channel and the unwrapped file key freed) when the app goes to the background (ON_STOP), when the conversation leaves the composition, and when the loaded note leaves the conversation: deleted for both, disappeared, or shredded (security review M3 and L3). The player and the bars are also dropped when content may no longer be shown (lock, cover, a delivery hold). A seek that would open the note again (not loaded, ended or failed) asks for the fresh lock first, like a tap on play (security review L2).

   **Same stack as before.** It is the platform `MediaPlayer` reading the vault's decrypting channel, as `VaultPlayer` did: no file path and no new dependency (Media3 is not added to core:media).

   **Protected notes need a fresh lock.** A note whose sender protected it plays only with a fresh lock or a new authentication, the same rule as the viewer (UX_SPEC.md 3.7).

   Notes that are still being offered or received keep their existing tiles. The full-screen viewer still plays any note opened from elsewhere.
4. **Waveform (core:media `PeakEnvelope`, `VoiceWaveforms`), computed on each phone, not sent.**
   - The vault's decrypting stream feeds the platform decoder (MediaExtractor and MediaCodec), and its 16-bit PCM is folded into exactly 48 peak bars in one streaming pass.
   - Buckets of frames keep only their peak. When the 2 × 48 slots fill, neighbouring pairs merge and the bucket size doubles. This is O(n) time and O(bars) memory with no length known in advance, and the result does not depend on how the bytes were chunked.
   - No plaintext file is written, and no audio is held.
   - Only the bars are cached: in memory, in an LRU of at most 128 notes keyed by the attachment's random id, owned by the conversation's view model and cleared with the player. Each clear starts a new generation, and a decode that started before the clear neither caches nor returns its bars, so nothing derived from a note refills the cache behind the lock (security review L1). One decode runs at a time, each bounded by 20 seconds. A bubble that scrolls away cancels its own decode.
   - **Added parsing surface (security review L4).** A held voice note's audio reaches the platform MediaExtractor and MediaCodec as soon as its bubble scrolls into view, without a tap, including notes accepted automatically. Before, it was parsed only when the person opened the viewer. Only the verified partner's phone can supply that content (every frame is sealed to the session), so the network, brokers and relays of the threat model cannot reach it. The 20-second bound is soft: the timeout cannot interrupt a blocking `MediaExtractor.setDataSource`, and while one decode is stuck the others wait behind it. Recorded as RISKS_AND_LIMITATIONS.md R37.
   - **Why not sent.** The Attachment message (PROTOCOL.md section 6, kind 8) has no optional metadata slot. Reusing the thumbnail field would hand bytes that are not a picture to every receiver's image decoder, and adding a field is a protocol change for a cosmetic gain. Computing locally costs one decode per note per phone and needs no wire change.
5. **Reduce motion.** The theme's `reduceMotion` is honoured. Because it is not yet wired to the system setting everywhere, the voice UI also treats the system animator duration scale set to 0 (Settings.Global) as reduced motion.

Consequences:
- **No wire, storage or dependency change.** The bubble reads the duration the offer already carried (`att_duration`).
- **Security controls unchanged.** The send preview no longer appears for voice notes after the first-media notice, but what it disclosed is kept: the verified line, the protection choice and its best-effort caption are on screen while the note records, before the release that sends it (item 2). Recipient verification, stripping, the vault and shredding are untouched, and the chat engine still refuses an attachment to a partner who is not verified, as for any attachment. View-once stays enforced on the receiving side for any kind of attachment.
- **Bars are derived from intimate media.** They never leave memory, never reach logs or notifications, and are dropped behind the lock. They reveal only loudness over time.
- **Residual.** At the recorder's 15-minute cap the platform recorder stops capturing, but the strip's clock keeps counting until the person sends or cancels. What happens to the file at that point is the same as in M6, and it has not been checked on a device.
- **Not verified on real phones or emulators.** Checked in JVM tests only: the envelope algorithm (silence, sine, clipping, exact bar counts, chunk boundaries as a property), the single-player state machine (including releasing a note that left the conversation), the speed cycle, the gesture state machine, which notes play inline (never view-once), when a loaded note must be freed, what the composer discloses while recording, and the waveform cache's clear-wins rule. The MediaCodec decode, the gestures and the composer on a screen are untested; there is no Compose UI test yet.

## ADR-092 — Two Skies, the overlap finder and granular sharing with "Pause all" (M9A, FR-LD-1, FR-LD-2, FR-LD-13)

Status: Accepted (2026-12-25). It builds COUPLE_FEATURES.md A1 (Two Skies hero) and A2 (overlap finder) in feature:together, and the first part of section 4 (sharing controls): "Pause all sharing", "Local time and time zone" and "Sleep hours". It changes A1's default (item 2) and the transport PROTOCOL.md section 14 planned for these fields (item 1). It needs no Caps bit and no chat type: the numbers reserved for this slice, Caps bit 29 and chat type 16, are not used. It uses shared collection type 0x0401.

**Context.** Two Skies needs the partner's time zone; the overlap finder needs both people's usual sleep hours. Both describe a person's state, so rule 11 applies: each is off until the person turns it on, and it must verifiably not be transmitted while off. COUPLE_FEATURES.md section 4 also asks for one switch that stops all sharing. Features may not import each other, and rule 12 forbids per-feature sync.

**Decision.**
1. **Transport: a shared collection with one register per author.** Collection type `0x0401`, a singleton per pairing, item type 1 (a share), value `SkyCodec` (core:protocol, PROTOCOL.md section 12.5).
   - A new core:shared class, `PersonalRegister<T>`, gives "state only its owner writes". Each phone keeps at most one item of its own. The engine's authenticated author (`CollectionItem.valueByPartner`, ADR-089) tells whose an item is, so the value carries no sender field.
   - Publishing null removes the phone's item. The remove clears the value in the partner's materialized item, and compaction drops the partner's copy of the old write at once, so the partner's phone forgets the value, not only hides it (tested on the store).
   - Why not presence control messages (PROTOCOL.md section 14 as planned): a control message reaches only a partner who is connected now, and a withdrawal would need its own delivery and retry. The shared engine already gives the outbox while apart, acknowledged delivery (rule 17), the chat ratchet (rule 19), bounds and resync. A partner build that does not list 0x0401 is never sent it (the summary lists types), so no capability bit is needed.
   - Bounds: at most 8 items are read (`PersonalRegister.MAX_ITEMS`). A crowded collection (a misbehaving partner build) takes no new item of this phone's (PLATFORM_RESOURCE_EXHAUSTED); a withdrawal is never refused for crowding. The item-type set is frozen at {1}, like 0x5E01.
   - An item is this phone's only if this phone wrote its value; an item without a value (which only a misbehaving partner build makes) is neither person's, so it never carries this phone's value and is never removed by a withdrawal (security review, tested).
   - Known limits (security review, Low, not yet fixed): the publish decision reads the first 8 items in identifier order, outside the write transaction. A partner build that crowds the collection with 8 or more lower identifiers can push this phone's item out of that window, and a read that comes back empty (shared state hidden, a query error) looks like "nothing of mine"; in both cases a withdrawal writes nothing and reports success, and the item stays until the window or the read changes. Honest partner builds keep one item each, so this needs a misbehaving partner. The fix is to choose and withdraw by authorship inside the change transaction (a bounded "items whose value I wrote" query in `SharedWriter`).
2. **Defaults: off.** `SharedItem.LocalTime` and `SharedItem.SleepWindow` (core:storage `SharingSettings`) are off by default. COUPLE_FEATURES.md A1 said "default on at pairing, with an explicit explanation"; rule 11 and the more private choice win, and A1's status line says so. The card tells the person when their partner cannot see their sky.
3. **A sleep window never travels without the zone.** The window is wall-clock minutes of the person's own day, meaningless without the zone it is read in. Sending it converted to UTC instead would hint at the zone the person chose not to share. So the codec refuses a window without a zone, and the publisher sends sleep hours only while both toggles are on. Each toggle is still chosen separately: zone alone shows the sky; zone and sleep enable the overlap finder; sleep alone sends nothing.
4. **Pause all sharing.** One more stored choice in `SharingSettings` (`share.pausedAll`, off by default). While it is on, `shared(item)` reads off for every item (typing and read receipts, presence, write alerts, early texts, local time, sleep hours), so every existing sender stops at once without code changes. The individual choices (`choice(item)`) are kept and come back when it is turned off. The publisher sees local time off and withdraws the shared sky. Settings shows Pause first; under it the rows show the kept choices (`choice(item)`), greyed out and disabled, so the person sees what turning the pause off shares again (security review), and the pause's explanation says so. The optional "Alex paused sharing" line is not built.
   - `load`, `set`, `setPaused` and the pairing reset (item 10) run one at a time under one mutex, so a reload after unlock that read the rows before a change can never apply its stale values after it (a pause pressed during the read stays on; security review, tested).
5. **Fail closed, and never withdraw by accident.**
   - Until the choices are read after unlock, every item reads off and `ready` is false. A read failure on any row keeps `ready` false (before, a failed row read as off but others could read on).
   - The publisher decides only when `ready` is true and the shared state is on screen (`StorageSession.contentShown`, behind which the collection reads as empty and a publish would add a second item). It reads one atomic `SharingSnapshot`, never several flows, so it cannot see one toggle updated and another not yet.
   - Locking, a delivery hold behind the lock screen or a slow unlock never withdraws and re-adds a share (tested).
6. **Publisher.** `SkyPublisher` (feature:together, created at launch by an injected field in the application) keeps this phone's share equal to the choices.
   - It writes only when the wanted share differs from the present one: a toggle, new sleep hours, or a zone change. Zone changes come from the system's ACTION_TIMEZONE_CHANGED broadcast, through a non-exported receiver registered only while collected, read once more after a second because the broadcast can come before the process's default zone updates. There is no polling.
   - Failed writes are retried after 30, 60 and 120 seconds, then wait for the next change. Each write has a 10-second timeout.
   - The sleep hours themselves are kept only on this phone (`skies.sleepHours` setting row, encrypted database). They are the person's own, not the pairing's, so unpairing keeps them.
7. **Overlap finder** (`OverlapFinder`, pure). It finds the windows in the next 24 hours, in UTC, when both are usually awake.
   - Each night is placed on the real local calendar of its own zone: start on a date at the sleep minute, end at the wake minute on the same date or the next (crossing midnight). It covers every date from the day before now to the date at the horizon.
   - java.time resolves gaps (moved forward by the gap) and overlaps (earlier offset). So a spring-forward night is an hour shorter and a fall-back night an hour longer in UTC.
   - Nights are clipped, merged and complemented into awake spans; the two lists are intersected by a linear merge. Windows under 15 minutes are not offered.
   - O(1): at most four nights and five awake spans per person.
   - Without the partner's zone and sleep hours nothing is guessed: the card says what is missing.
   - Tests cover New York, London and Sydney transitions with hand-computed UTC instants, midnight-wrapping and same-day windows, zero and full overlap, and a property over random zones, instants and windows.
8. **Two Skies card** (UX_SPEC.md 3.3). It is a RoomScreen slot (`skies`), wired by the app with a verified partner only, like the countdown card.
   - Skies are a deterministic gradient by local minute from a new design-system palette (`SkyPalette`: night, dawn, day and dusk stops blended in Oklab). The light ink meets AA body-text contrast against both ends at every minute (tested). No sunrise data and no network.
   - Clocks tick on the minute boundary (`minuteTicks`: one wake-up a minute, never zero delay).
   - The time difference comes from both zones' offsets at the current instant ("5 h 30 min ahead").
   - Under reduce motion (the theme's flag, or the animator scale at 0) colours change without a fade.
   - An unknown partner zone reads as "Time zone not shared".
9. **Countdowns honour the global control** (ADR-088 item 4's hook). The countdown editor passes `zoneSharingAllowed` from "Local time and time zone" (paused reads off). With it off the editor's "Show my time zone" switch reads off, is disabled and says where to change it.
10. **Consent ends with the pairing** (security review). "Local time and time zone" and "Sleep hours" were chosen for one partner, so their rows (`share.localTime`, `share.sleepWindow`, `SharedItem.PAIRING_SCOPED_KEYS`) are deleted by `PairingDao.resetPairingData` with the rest of the pairing. Without this, a re-pair with someone else would have sent the zone, and the sleep hours, to a person nobody chose to share them with (rule 11).
    - `RoomPartnerRecords` runs every call that ends a pairing (remove partner, rolling back a verification, a join that replaces a partner) inside `SharingSettings.resettingPairing`: the two items read off in memory before the transaction runs, so the publisher never acts on the old consent while or after the rows go, and the choices are read again afterwards (a failed transaction keeps the rows, and they come back).
    - The pause, typing and read receipts, presence, write alerts and early texts stay this phone's own, as before this ADR; carrying them over is unchanged behaviour, not extended here. The sleep hours themselves stay too (item 6); only the choice to share them ends.
    - Tested: the reset deletes exactly these rows (instrumented DAO test), the in-memory state follows, and after a reset and a pairing with a new phone no 0x0401 value leaves this phone (JVM, two real engines).

**Consequences.**
- A share and its withdrawal travel only while both phones have a chat session, like all shared state. While apart, the partner keeps seeing the last shared zone until the next session. The Settings copy says "the next time your phones are connected".
- Countdowns saved earlier with a zone keep it until they are edited. Turning local time off, or pausing, does not rewrite them, and the Settings copy says so (rule 20; a JVM test keeps the copy in line with this line). Removing the partner deletes the countdowns with the rest of the shared state.
- The partner learns, from the absence of a share, only that the person does not share (or paused). The pause itself is not announced.
- Not built: the "time zone changed" announcement, "Probably asleep" (A3), quiet hours, mood, battery, city and activity rows, the per-row preview, clouds and continuous sky animation.
- Checked in JVM tests only; not on emulators or real phones. The receiver, the dialog and the card have not been seen on a device; there is no Compose UI test yet.

## ADR-093 — Check-ins and "Call me when free" extend the Together signals (M9A, FR-LD-6, FR-LD-12)

Status: Accepted (2026-12-25). Builds COUPLE_FEATURES.md B3 (check-ins, FR-LD-6) and H3 ("call me when free", FR-LD-12) from roadmap M9A in feature:together, as three new Together message types on ADR-087's channel. It uses no new Caps bit and no new chat type: a Together feature exchange inside the existing channel gates the new types (item 2). It refines PROTOCOL.md sections 14 and 14.1 (CheckIn as built) and UX_SPEC.md section 3.3.

**Context.** A check-in ("Arrived safely", "Home", "Going to bed", "Awake", "Leaving now", with an optional short note) and a "call me when you're free" are, like a pulse, tiny explicit asynchronous signals: queued while apart, shown once, never lost silently. ADR-087 already carries such signals in the chat ratchet (chat type 14, Caps bit 26) with an outbox, Acks, de-duplication and rate limits. No Caps bit was available for this slice. ADR-087's decoder refuses an unknown Together type as a broken partner and ends the session (ADR-060), so a phone must never send a new type to a partner whose build predates it, and bit 26 alone cannot tell the two builds apart. ADR-087 is not released yet, but it may ship before this change does. feature:together may not import feature:call (ARCHITECTURE.md section 3).

**Decision.**
1. **Wire (PROTOCOL.md 14.1).**
   - Type 5 CheckIn: id, sent, kind (u8, 1 to 5), note length (u8, 0 to 200) and the note in strict UTF-8.
   - Type 6 CallMe: id and sent.
   - Type 7 CallMeDone: id, the CallMe it takes back, and sent.

   The note is one calm line: at most 80 characters and 200 bytes, with no control characters, line or paragraph separators, bidi embeddings, overrides or isolates, or unpaired surrogates. Both the encoder and the decoder enforce this. `TogetherCodec.fitNote` turns what the person typed into such a line. The largest check-in is 227 bytes, inside ADR-087's 258-byte payload, and its padded body stays in the 256-byte bucket. Kinds are a closed enumeration: a new kind needs a new feature bit. The codec stays total, and a round-trip property, frozen golden bytes, every truncation, every single-byte mutation and the fuzzer cover the new types.
2. **Gating without a Caps bit: a Together feature exchange.**
   - **The Features message.** On every link, and again after every resync, the engine first sends a Features message. Its bit set is u32; bit 0 means check-ins and types 5 to 7, and every other bit is reserved and sent as 0. On the wire it is an Ack of count 1 naming one reserved identifier: a zero clock (no phone makes one, since identifiers start with the sender's clock), the tag "nookTF", and the bits. ADR-087's decoder reads that as a valid Ack of an identifier it never sent: it removes nothing, writes nothing and answers nothing. So an older build ignores it safely, and its session goes on.
   - **The gate.** Types 5 to 7 leave only once the partner has announced bit 0 on the current link. That knowledge is forgotten when the link goes down. Until then they wait in the outbox like any signal while apart, and leave in the same session once the partner announces the bit.
   - **Older partners.** A newer build always sends Features first on a link, before any Ack. So when a partner's first message on a link is anything else, its build predates this change, and Our space says "Check-ins reach your partner once their Nook is updated." This line is display only: the gate depends on receiving Features, never on this guess.
   - **Unknown types still fail closed.** A newer phone still treats an unknown type as a broken partner. Later Together features gate their types on a new feature bit in the same way.
3. **Not ambient state (CLAUDE.md rule 11).** A check-in and a call request leave only when the person taps them. They say nothing the person did not choose to say, and nothing is sent on a timer, from a sensor or from location. No location is attached (COUPLE_FEATURES.md B3). They therefore need no sharing toggle. The tests show that nothing leaves the phone without a tap: a request taken back before it left never reaches the wire. The note is the person's own words. It shows only on the partner's card: never in a notification, log, toString or diagnostics. The notice for a closed or backgrounded Nook is ADR-087's neutral "New message", at most once a minute.
4. **"Call me when free" lifecycle.**
   - **Set.** "Call me when free" sets one request. Setting it again replaces the request (or restamps it, if it has not left yet), and the partner's card follows the newest one.
   - **Partner's card.** It reads "Your partner would love a call when you are free", with Call and Dismiss.
   - **Calling.** Call starts a voice call through the app's call entry, a lambda slot of `TogetherPanel` that AppRoot fills with the conversation header's voice-call path, so the call permissions work the same way. Only the call feature ever starts a call.
   - **Clearing.** A request clears when a call connects. The app binds the call feature's state into feature:together through `TogetherCalls` (a Provider, so there is no cycle in the object graph). Both phones see the call, so each clears its own side without sending anything. If a request was in flight but not yet acknowledged when the call connected, a CallMeDone follows it. "Take back" sends a CallMeDone whenever any request may be on the partner's phone, unless one already waits unsent; when none ever left, the request is only dropped.
   - **Tracking what the partner may hold (security review).** Asking again replaces the request, so the newest request alone cannot say whether the partner shows a card: an older one may have been stored, or may still be in flight. The asker therefore keeps a persisted flag, "the partner may hold a request". It is set when any CallMe leaves the phone, and cleared only when a CallMeDone is acknowledged with no request set or queued since, or when a call connects with nothing in flight. A replaced CallMe that left stays queued until its Ack, and a take-back or a call removes every queued CallMe. On the partner's phone, a CallMeDone removes every request card, whichever request it names: at most one is shown, and the asker's outbox is first-in, first-out, so a newer CallMe always arrives after a CallMeDone for an older one. If the CallMeDone does not fit in a full outbox, the take-back changes nothing and the person sees "Full"; a call always has room, because the CallMe it withdraws is removed first.
   - **Expiry.** A request expires 12 hours after it was set: by the asker's clock on the asker's phone, and by the partner's send time (clamped to the past week, never the future) on the partner's phone. A CallMe that arrives already expired is acknowledged and shows nothing.
5. **Bounds** (ADR-087 item 4 carries over; ENGINEERING_STANDARDS.md section 4):
   - At most 4 own check-ins wait for an Ack, inside the outbox of 16.
   - Check-ins are rate limited to 4 at once, then one a minute.
   - Setting a request is rate limited to 2 at once, then one a minute. Taking a request back is never limited: it only ends one, and each request cost a token.
   - At most 3 check-in cards are kept, the oldest dropped first, and at most one partner request card. The cards together stay within the 12 of ADR-087.
   - A Features message is applied before the receive limit, like an Ack. It only replaces one in-memory value and flushes once.
   - Received check-ins and requests count toward ADR-087's receive limit and de-duplication window.
6. **Storage.** ADR-087's `together.state` row moves to state version 3. Version 3 adds the person's own request (identifier and time set), the "partner may hold a request" flag (item 4), and two card kinds, check-in (kind and note) and call request. Version 2 still reads. The state stays pairing-scoped, total and bounded, at most 8 KiB. The row is still in the encrypted database, and no schema migration is needed.
7. **UI (UX_SPEC.md 3.3).**
   - **Buttons.** Under the heart row are two buttons: "Check in" and "Call me when free". While a request lasts, the second becomes "Take back", with a caption that the request lasts 12 hours and ends when the two talk.
   - **Check-in chooser.** "Check in" opens a one-line optional note field (80 characters, no personalised keyboard learning) and the five kinds. One tap on a kind sends.
   - **Cards.** Check-in cards show the kind ("Your partner is home"), the note and the time, with Dismiss.
   - **Arrivals.** While Our space is on screen, an arrival is announced politely to screen readers. There is no haptic and no animation, so reduce motion has nothing to change.
   - **Touch targets and labels.** Every target is at least 48 dp, and icon-only controls are labelled.

**Consequences.**
- **No new Caps bit, chat type or mailbox kind.** Chat type 15 stays free. ProtocolFeaturesTest's frozen table and PROTOCOL.md section 5 are unchanged.
- **Not built.**
  - Check-ins do not appear in the chat timeline or as a presence line (COUPLE_FEATURES.md B3), and they are not mirrored by the history engine (HISTORY_AND_RESTORE.md lists check-ins). Both would need the chat or core:history, outside this module.
  - Nothing reaches a closed Nook through the mailbox yet. As with pulses, a check-in waits in the sender's outbox until both phones have a session.
  - The partner's request card shows no "free to talk" presence.
- **Residual risks.**
  - **Lost Features.** If the partner's Features message is lost on a link, the new types wait until the next link or resync. This costs only delay.
  - **A full outbox.** If 16 signals wait, a CallMeDone may not fit. "Take back" then says "Full" and the request stays, so the person is never told it was taken back while the partner still shows it; it can be taken back once a signal is acknowledged.
  - **A withdrawal the partner dropped.** A partner over its receive limit drops a signal unacknowledged and gets it again later. If it drops a CallMeDone but stores a newer CallMe sent after it, the late CallMeDone clears the newer card early. This fails towards showing less, never more.
  - **Partner clock.** As for "Free to talk", a partner's clock far behind shortens the card's 12 hours. A clock ahead is clamped to now.
  - **A tampered build.** A hostile partner could announce bit 0 without implementing it. It only hurts itself: the new types are still authenticated ratchet messages, and the receiver checks them.
- **Cost.** Each signal is O(k) over the bounded lists of item 5. Each change makes one state write of at most 8 KiB. Fitting a note is O(n) in what was typed.
- **Not verified on real phones or emulators** (RISKS R3). Checked in JVM tests only:
  - the codec's goldens, mutations and property (including that Features is a valid ADR-087 Ack);
  - the gate against a simulated older partner that would end the session on an unknown type;
  - rate limits and bounds;
  - the request's lifecycle: set, seen, call connected, taken back, taken back while apart, and expiry after 12 hours;
  - asking again and taking back when the older request was stored or still in flight, a call with an older request in flight, and a take-back against a full outbox;
  - state version 3 and the reading of version 2.

  The panel, the call through the card and the notice have not been seen on a device, and the security review of this change is still owed.

## ADR-094 — Shared lists with templates (M9C, FR-LD-9)

Status: Accepted (2026-12-25). It builds the core of COUPLE_FEATURES.md D1 (shared lists, P0) in feature:planner as the second collection type registered with the shared collections engine (ADR-066), through the `Set<SharedType>` multibinding of ADR-088. Notes, due dates and "Watch now" from a film list are future work.

**Context.** Partners keep lists together: packing for a visit, groceries, date ideas, films to watch. Both edit them, often apart. Rule 12 says every collaborative feature is a typed layer over core:shared, with no per-feature sync, and rule 19 says the operations ride the chat ratchet. Rule 11 does not apply: a list shares only what the person types into it, nothing about their state (no time zone, presence, location or activity), so there is nothing to make opt-in.

**Decision.**
1. **One singleton collection, three item types.** Collection type `0x0202`, instance zero, holds every list:
   - item type 1, a **list header**: its value is the name, its position orders the lists;
   - item type 2, an **entry**: its value is the list's identifier and the text, its position orders it within its list;
   - item type 3, an entry's **checked register**: identifier = the entry's with the top bit of its last byte flipped (an involution), value = checked or not, no position.

   One collection rather than one per list, because the engine never deletes a collection row: lists created and deleted over the years would otherwise use up the engine's collection quota (1,024, shared by every feature). Position keys are per collection, so the entries of different lists interleave in key order; each list keeps the relative order of its own entries, which is all the screens need. The item-type set {1, 2, 3} is frozen, as ADR-089 explains for sealed letters: the engine refuses an Add with another item type and stops the collection's sync for the session, so new kinds of item need a new value version or a new collection type.
2. **Conflict rules** (PROTOCOL.md section 12.4 underneath).
   - Lists and entries are members of an add-wins set. Each is added once, under a fresh identifier, so an add never meets a concurrent removal of itself. Edits never re-add (as core:shared's `SharedList.update`): a rename or a check concurrent with a deletion leaves the list or entry deleted. ADR-088's countdowns re-add on edit; lists do not, because re-adding would have to rewrite the value and position registers too, and that would undo a concurrent rename or move by the partner.
   - The name, an entry's text, an entry's checked state and every position are separate last-writer-wins registers. A rename on one phone and a check on the other of the same entry both survive; two concurrent renames keep the later (equal logical clocks: the higher author rank).
   - **Deleting a list** is a tombstone (a Remove) on its header. Its entries and checked registers are then removed in batches of 32 per change. An entry added, or a check set, on the other phone concurrently with a deletion becomes an **orphan** (an entry whose header is absent, a register whose entry is absent); `ListStore.sweep` collects orphans in bounded batches, each re-checked inside its transaction, when a list is deleted and whenever the Lists screen opens. Both phones may sweep at once: removing twice is harmless.
3. **Value bytes** (PROTOCOL.md section 12.5): header = version 1, name length u8 (1 to 240), name; entry = version 1, list identifier (16 bytes), text length u16 (1 to 800), text; checked = version 1, 0 or 1. Texts are strict UTF-8, already trimmed, 1 to 60 characters for names and 1 to 200 for items, without control characters, direction overrides or isolates, line or paragraph separators, or lone surrogates. Decoders are total: anything else gives null and the item is skipped, never shown wrong. Golden bytes, round trips, mutation and random-input tests cover them.
4. **Order without rewriting the list.** An insert or a move writes one SetPosition with a key between its neighbours (equal or crossed neighbour keys, from inserts at one spot on both phones at once, use the next distinct key as the upper bound, as `SharedList` does). When no key fits (repeated inserts at one spot exhaust the 64-character keys), the same change **respaces a window** around the spot: 8 items, then 16, 32 and at most 60 (so the change stays within the engine's 64 operations), with fresh keys between the keys just outside the window, chosen by bisection so they grow by about log2(window) halvings rather than one per item. If even the largest window has no room the write fails with PLATFORM_RESOURCE_EXHAUSTED; tests insert 1,000 times right after one item, and 350 times into the middle of a 100-item list, without a failure, every key within 64 characters. Concurrent respacing on both phones is just concurrent moves: positions are last-writer-wins and converge.
5. **Bounds.** This phone refuses its own write past a bound with PLATFORM_RESOURCE_EXHAUSTED: 32 lists, 500 items per list, 2,000 items over all lists (they share one collection: two phones' worth of entries and checked registers, plus headers, stay under the engine's 10,000 items). Both phones may each reach a bound while apart, so up to twice each bound is shown. **What the partner sent beyond that is truncated deterministically:** the first 64 lists and the first 1,000 items of a list in collection order (position, then identifier), which is the same on both phones once synced; the list says "Showing the first 1,000 items of this list". Beyond the engine's own bounds the partner's operations are refused with a typed error and the collection stops for the session (ADR-066). Local writes are serialized and time out after 10 seconds (STORAGE_IO); a new list or item takes one identifier per attempt and a create of an identifier already present writes nothing, so a retry never adds twice. A list is created from a template in one change: at most 20 items.
6. **Templates are bundled strings** (string arrays in feature:planner's resources): Packing for a visit, Groceries, Date ideas and Films to watch, the last as prompts rather than film titles (no third-party content). They are local, translated with the app and never fetched. Creating from one copies its items in this phone's language; the template is not referenced again. A unit test reads the resource file and checks every template's size and text.
7. **UI** (UX_SPEC.md section 3.12): a Lists row in Our space (verified partner only, like the other shared features), the lists overview, the new-list page with the templates, and a list page with a check per item, an options menu per item (change, move up, move down, remove) that a long press also opens and that TalkBack offers as custom actions, so reordering never needs a drag, and the add field pinned at the bottom, where the keyboard's Done adds the item. `NookTextField` gains an optional `onImeAction` (core:designsystem) for that. Item placement animates, and not with reduce motion (the theme's flag or the animator scale at 0).
8. **Cost.** A snapshot decodes the collection once, O(n) for n items (at most 10,000 read); a write is one snapshot read plus one engine transaction of at most 64 operations; a respace is O(w log w · k) for a window of w and keys of k characters; a sweep is at most 128 batches.

**Consequences.**
- Lists sync only through the chat ratchet session, like all shared state: a change made apart reaches the partner at the next session. A partner whose build does not register `0x0202` is never sent list operations.
- Names and items are shared content the person chose to share: stored in the encrypted database, never logged (`toString` is redacted on every list type), never shown in notifications.
- A deletion beats a concurrent edit, and an item the other phone added to a list while it was being deleted is removed by the next sweep.
- Every snapshot reads the whole collection, so a phone with very large lists does O(n) work per change; bounded by item 5.
- Not built yet: notes and due dates on items, more templates (bucket list, places, gift ideas), list reordering, "Watch now" for films, and a Compose UI test.
- Checked in JVM tests only; not on emulators or real phones.

## ADR-095 — Daily question with commit-reveal over the shared collections engine (M9C, FR-LD-11)

Status: Accepted (2026-12-25). Builds COUPLE_FEATURES.md E1 (daily question, P0) and FR-FUN-2's commit-reveal primitive in core:games, which until now was an empty module. The DeckProgress entity of DATA_MODEL.md is not built as a table; this ADR replaces it for the daily question (item 4).

**Context.** Each day both partners answer the same question, privately, at whatever time suits them, and see each other's answer only once both have answered, so the second answer cannot be shaped by the first (FUN_ACTIVITIES.md section 1). There is no server to hold answers or choose questions. Rule 12 requires shared state to use core:shared; rule 19 requires the chat ratchet; rule 14 requires every bundled asset to be licensed.

**Decision.**
1. **Transport.** Collection type `0x0301`, a singleton per pairing, item type 1 (one person's answer to one day), registered by feature:play through the app's `Set<SharedType>` multibinding (ADR-088 item 6). Each person writes only their own register (a fresh item identifier per answer). Operations ride the chat ratchet as every shared operation does (ADR-066). A partner whose build lacks the type is never sent its operations. No Caps bit, wire message or chat type is added. The item-type set is frozen at {1}, as for sealed letters (ADR-089 item 1): new phases use the value's version byte.
2. **One question per date, without talking.** The bundled deck `decks/daily_questions.tsv` (core:assets) has 90 original questions in six categories (fun, deep, memories, future, values, long-distance), warm and non-graphic. It is licensed `Original-Nook` in assets/LICENSES.tsv, so `verifyAssetLicenses` passes. Edition 1 is cards 1 to 90 and is frozen. The pairing seed is `SHA-256(L("nook/v1/game/pair-seed") || len || lower key || len || higher key)` over the two identity signing public keys in unsigned byte order (core:games `PairSeed`), so both phones derive it alike. It is not secret; it only makes the order the couple's own. For date d, cycle c = floor(d / 90) and position p = d mod 90, and the question is card `order(c)[p] + 1`. Here `order(c)` is a Fisher-Yates permutation of 90 seeded by `seed || c` (big-endian i64), drawn from SHA-256 in counter mode under `nook/v1/game/order` with rejection sampling, so there is no modulo bias (core:games `SeededOrder`). Every question comes once per 90 days. When a cycle would begin with the previous cycle's last question, its first two positions are swapped, so no question shows two days running. Known answers (commitments, pair seeds, permutations and the daily pick, including a cycle-boundary swap) come from an independent Python reference, tools/vectors/games_m9c.py (standard library only), which recomputes every frozen value in CommitRevealTest, SeededOrderTest and DailyDeckTest. The value carries the card id, so a phone with another edition still shows the partner's answer honestly, with "They answered: …". A new edition needs an ADR.
3. **What a day is.** A date is its epoch day number. A phone's *today* is the date of its wall clock in its current zone, read afresh at every evaluation, so travelling moves it. The question depends only on the pairing and the date, never on a zone. A person may answer their today or yesterday. Partners' dates differ by at most one, except for two hours a day at the extremes (UTC+14 against UTC-12, 26 hours apart), when they differ by two. The one-day grace gives every date a shared window of at least 22 hours, and a late-night answer after midnight still counts. Partner registers dated up to two days ahead are kept, not shown as today. Dates are limited to 2020-01-01 to 2200-01-01. A wrong phone clock shows another day's question, and the pick is honest about the date it used. A partner register outside this phone's window (more than two days ahead, or more than 60 days old) is ignored: never pinned, shown or removed. So with a clock gap of more than about two days the phones do not meet on a date, but neither deletes the other's answers and neither writes anything again (item 5). The gap costs the exchange for those dates and nothing more; a two-phone test with a 90-day gap checks that the operation count stays fixed.
4. **Commit-reveal** (core:games `CommitReveal`, reusable for later games). The commitment is `H = SHA-256(u32 len(L) || L || u32 len(ctx) || ctx || nonce || answer)`, with L = `nook/v1/game/commit` (a new `DomainLabel`), a 32-byte nonce from the secure random source, and the answer in strict UTF-8. The context for the daily question is `1 || day (i32) || question (u16) || the author's item id (16)`. So a commitment cannot be replayed on another day or question, nor copied into the partner's own register and then "revealed" with the partner's opening. Verification is total and constant time.
   - **Answer:** the phone writes only a Commit value (version, phase 1, day, question, H: 40 bytes whatever the answer, so not even its length leaks). The opening (nonce and answer) stays in this phone's encrypted settings row `daily.records`.
   - **Pin:** the first partner commitment seen for a day is pinned in that record before this phone reveals (the smallest partner item id if there are several, as both phones would choose).
   - **Reveal:** only when this phone's own commitment is written and the partner's is pinned does it write the Reveal value (phase 2, the same header, then nonce and answer). So its answer cannot reach the partner before the partner has committed.
   - **Verify:** a partner reveal is shown only if its commitment equals the pin and it opens it. Anything else is "Could not verify", and its text is never shown. A partner reveal that arrives before this person has answered is not shown either (only "Your partner has answered").
   - **Fail closed** after a restore that lost this phone's opening: the partner's reveal cannot be checked, so it is not shown. The card says so honestly ("Your answer's check is not on this phone, so theirs cannot be shown."), never that the partner changed anything; that copy is kept for a reveal that does not open the pin.
   - This phone never reveals into a register the partner wrote.
   - Reveals happen automatically, whenever Nook is unlocked and sees both commitments. Showing the answers is then a local tap ("Both answered — tap to reveal"), remembered per phone.
5. **Bounds and cost.**
   - Answers: 1 to 280 characters, at most 10 lines, trimmed; no controls (line breaks allowed), direction overrides, isolates, separators or lone surrogates. Received reveals must be canonical by the same rules or are skipped. The value is at most 1,194 bytes.
   - Each phone removes only its own registers dated more than 60 days before its today, with their records. A partner register that old is hidden until the partner's phone removes it. So a phone with a wrong clock can never delete the other phone's live answers (security review, 2026-12-25).
   - The newest 256 items are read (newest identifier first, core:shared `SharedEngine.latestItems`), and 64 records are kept (one row, base64, about 100 KiB at worst). Whether this phone's own registers, and the pinned partner ones, exist is looked up by identifier (`SharedEngine.lookup`, at most 256 per call, tombstones included). It is never inferred from the capped read, so a collection the partner fills cannot hide them.
   - A register is written again only if it never landed and was never removed, and only for a day at most two back. "Landed" is a record flag set after its first successful write, or once it is seen in the collection. A landed register that disappears was removed on purpose. Whatever the partner writes and whatever the clocks say, each answer costs this phone at most a commit and a reveal, plus one retry if the commit did not land. Two-phone tests (a 90-day clock gap; 300 partner registers) check that the operation count stays fixed. Of several partner registers for one date, only the smallest identifier counts.
   - Each evaluation is O(n log n) for n ≤ 256, plus one SHA-256 per record and per partner reveal.
   - Evaluation and answering check that content may be shown (ADR-084) first, and again before the board is published. Behind the lock they return STORAGE_LOCKED and leave the board empty; nothing is planned from the empty read the lock gives.
   - The deck is read once, bounded at 512 KiB, and validated by core:games `DeckFormat` (total, typed problems with a line number, at most 2,000 cards); a broken deck shows no question (fail closed).
   - Local writes are serialized and time out after 10 seconds (STORAGE_IO).
   - Answering twice is refused (STORAGE_CONSTRAINT_VIOLATION); a day outside today and yesterday is PROTOCOL_INVALID_FIELD.
6. **Privacy (rule 11).** Nothing is written or sent until the person answers. A test runs both phones connected and evaluating, and finds no operation in the collection. The answer is content the person chose to share, and the partner sees it only after answering too. Nothing reaches notifications, logs (codes only, `toString` redacted everywhere) or search. `daily.records` is pairing-scoped (`SharedSettingKeys.PAIRING_SCOPED`): an unpairing deletes it.
7. **UI** (UX_SPEC.md section 3.13). Our space shows a Daily question card, with a verified partner only, as for countdowns. It holds:
   - the question;
   - the answer field (no keyboard learning, no autofill) with "Your partner sees it only once they have answered too." and Answer;
   - "Waiting for your partner", then "Both answered. Opening when their answer arrives.", then "Both answered — tap to reveal";
   - both answers side by side, fading in, or at once under reduce motion (the theme's flag or an animator scale of 0);
   - "Yesterday's question is still open" when the partner answered yesterday's and this person has not;
   - a history of earlier days, five rows with "Show all" for the rest (at most 60).
   Every control is at least 48 dp.
8. **Where things live.** core:games: `CommitReveal`, `SeededOrder`, `PairSeed`, `DeckFormat` (depends on core:crypto for SHA-256 and labels). feature:play: the value codec, the ledger (pure rules), the orchestrator started at launch (like sealed letters), the card and its view model. core:crypto gains the labels `GameCommit`, `GamePairSeed` and `GameOrder`. core:storage gains the key `daily.records` and the `latestItems` query (the order index read backwards). core:shared gains `SharedEngine.latestItems` and `SharedEngine.lookup`. The app adds one RoomScreen slot and the injection.

**Consequences.**
- **What commit-reveal does and does not promise (rule 20).** Neither phone can learn the other's answer before committing its own, and neither can change its answer after seeing the other's without the change showing as "Could not verify". It does not hide that the partner has answered, or roughly when. The receiving phone holds both answers in its encrypted database once revealed, like chat.
- A partner who never reveals (an old build, or a phone that stays locked) leaves the day at "Both answered. Opening when their answer arrives." Nothing is shown wrongly.
- Exchange needs both phones online at once, like every shared operation; answers do not use the mailbox.
- Not built: the other decks, custom and imported cards, streaks (off by default anyway), a notification for a new question, and the Play tab (the card lives in Our space for now).
- Checked in JVM tests only; not on emulators or real phones. The card has no Compose UI test.

## ADR-096 — Private and Sleep calls: Date Modes kept on this phone (M9D, FR-LD-14 P0 subset)

Status: Accepted (2026-12-25). It builds the P0 Date Modes of COUPLE_FEATURES.md section F that M9D names: Private call and Sleep call, with Movie night reachable from the same chooser. The other modes (Cook, Dinner, Study, Workout, Walk with me) stay P1.

**Context.** A call has one look today: voice or video, the screen kept on, the screenshot setting (ADR-059) deciding the secure flag. COUPLE_FEATURES.md asks for a Private call (secure window enforced, no snapshots, notifications hidden, cover armed) and a Sleep call (dim black UI, audio first with a low bitrate, an auto-end timer, a night clock). FR-SEC-2 and SECURITY_AND_THREAT_MODEL.md already list "Private call" among the screens the secure flag always protects; nothing implemented it.

**Decision.**
1. **A mode is local and never sent.** feature:call's `CallModes` keeps the mode of the current call on this phone only. No wire message, no Caps bit (bit 28 was reserved for this and is not used), no storage. Each phone's protection is its own: the partner's phone follows its own screenshot setting unless the partner also chooses Private. A message asking the partner's phone to go private was considered and left out: a modified or older app could ignore it, so it would promise more than it can keep, and it would add a protocol surface for an advisory hint. The chooser's Private line says so ("Your partner's phone follows its own settings").
2. **The state machine** (`CallModeMachine`, pure, O(1) per event, tested by example and as a property over random event sequences):
   - Modes: Standard, Private, Sleep. A choice is Armed before its call and takes effect when the call becomes active within 15 seconds; a call that becomes active otherwise (joined from the ringing strip, or after a stale choice) is Standard.
   - **Amendment (security review M-2): a Private choice is never downgraded.** A slow start (PeerSessionManager first tears down a quiet room session and loads the identity, one command at a time) could make a Private choice stale, and the call then started as Standard with no prompt. A Private choice now does not lapse: it is kept through Expire and "no call" until the next call becomes active (which is then Private) or a new choice replaces it. Private only adds restrictions, so a late one costs nothing; at worst a later call, even one joined from the ringing strip, starts Private, and its chip says so. Only Sleep and Standard choices lapse after 15 seconds, since Sleep has side effects (a timer that hangs up, another audio profile). `CallModes` schedules no expiry for a Private choice.
   - A running call's mode changes only from Standard to Private ("Make private" on the call screen). Private is one-way until the call ends (fail closed).
   - The end of a running call returns to Idle, so nothing of a mode outlives its call. An Armed choice survives a "no call" seen first and lapses only after its window, so the order in which the call's first state is collected can never silently drop a Private choice.
3. **Private call.**
   - From the moment the call is active until it ends, `CallModes` holds one `ScreenCapture.protect()` handle (ADR-059): every activity window, the dialogs over it and the call's video surfaces carry the secure flag whatever the person's screenshot setting. Recents screenshots are already off on Android 13 and newer; below that the secure flag hides the thumbnail.
   - The call's video surfaces now follow `ScreenCapture.blocked` instead of only the person's setting, so a call made private mid-call recreates them secure (a SurfaceView's secure flag only applies before it is attached).
   - The ongoing-call notification is the same in every mode: "Call in progress", no name, no content, no mode, hidden on the lock screen (ADR-061). The string has no format argument, which a test checks against strings.xml.
   - **Amendment (security review M-1): other notifications are hidden.** The call notification alone did not meet M9D's "hides notifications". A Private call now also holds one `NotificationQuiet.hold()` handle (core:common, process-wide and counted) for exactly as long as it holds the secure flag. Every feature notifier reads `NotificationQuiet.quiet` just before posting and posts nothing while it is true: ChatNotifier (messages and the Companion Link's "something waits") and the sealed-letter notifier. feature:call never imports another feature. What arrives meanwhile is in Nook (unread counts, letters) but is not announced afterwards; a notice already in the shade before the call is not withdrawn (it carries no content). Pulse and countdown notifiers on other branches must read the same flag when they merge. The incoming-call ring and the call's own ongoing notification are unaffected.
   - There is no snapshot or recording feature; `CallModePolicy.snapshotAllowed` is false in a Private call for the consented snapshot when it is built (COUPLE_FEATURES.md H1). Cover and lock stays one tap away as on every screen. A separate cover *gesture* (COUPLE_FEATURES.md "cover gesture armed") is **not built**: the Cover control on the call screen, one tap and never hidden (FR-CALL-4), is the cover in every mode.
   - A subtle "Private" chip with a lock sits beside the status pill; TalkBack reads the full sentence.
   - **Live reactions stay** (ADR-090): they are live only, never stored, logged or notified, and each is an explicit tap, so they reveal nothing a Private call protects.
4. **Sleep call.**
   - Audio only: the camera starts off and the Sleep screen has no camera control.
   - **Opus profile.** Quiet Voice, the profile CALL_QUALITY.md section 3.2 names for sleep and night calls (40 kbps, mono, 20 ms, FEC, gain lifted for whispers), or Data Saver when the person turned low data on. **DTX stays off** and the bitrate constant, as in every profile (ADR-062, ADR-063): silence suppression would show anyone watching the encrypted packets when someone speaks or sleeps, so a lower-power DTX setting is deliberately not used. Frame encryption is unchanged. The person's own profile is put back when the call ends or the choice lapses, unless they changed it during the call (Quality Lab).
   - **Power.** The savings come from no camera, encoder or decoder, a black screen with its brightness turned right down (0.02) while the Sleep screen shows, and a proximity wake lock on the earpiece that turns the screen off against a cheek or a pillow (never on the speaker; released with "wait for no proximity"; bounded at the call limit). Audio keeps its priority over everything (CLAUDE.md rule 16); the call's existing Wi-Fi and partial wake locks are unchanged.
   - **Amendment (security review H-1): the screen is kept on, as in every call.** The first version let the Sleep screen time out and promised "Your call goes on". It did not: a screen timeout stops the activity, the app lock (default Immediately) locks storage, and ADR-061 ends the call, so the call ended at the first timeout. ADR-061 is not weakened for Sleep: `CallModePolicy.keepsScreenOn` is true for every mode, the Sleep screen sets keepScreenOn like the other call screens, and the proximity lock on the earpiece is the only thing that turns the display off. A JVM test checks that a lock or a hidden screen still ends a call in every mode. Whether the proximity screen-off leaves the activity started (as dialers rely on) is **not verified on a device**. A dark-screen sleep call that survives the lock would weaken a control and needs its own ADR first.
   - **Screen.** Near-black, a dim night clock (the phone's 12 or 24 hour format), the call's status, "Covered" when covered, the timer choices, "The screen stays very dim and turns off against your cheek on the earpiece. Leaving Nook or locking your phone ends the call, as with any call.", Cover and Uncover (one tap, FR-CALL-4, at least 48 dp; a cover carried over from an earlier call shows here), and large Speaker (64 dp), Mute and End (88 dp) buttons. Nothing animates, so reduce motion has nothing to remove; live reactions do not float there.
   - **Timer.** Off, 30 minutes, 1 hour, 2 hours or "In the morning" (the next 07:00 on the phone's clock, through daylight-saving changes by java.time). Every end is at least a minute and at most 12 hours, the call limit (ADR-062). The end is a boot-clock deadline, so changing the wall clock or time zone later does not move it. At the end the call is hung up normally (the partner sees an ordinary end); the call's partial wake lock keeps the process awake for it, and a late wake only makes it later, never earlier.
5. **Entry points.** The one-tap Voice and Video buttons stay as they were. "More ways to call" under Our space's Call button, and a long press on either header call button (TalkBack's second action, "More ways to call"), open the chooser: Voice call, Video call, Private video call, Sleep call and Movie night. Movie night opens the existing Watch together start (ADR-075), passed in by the app so feature:call never imports feature:watch.
6. **Modules.** Everything is in feature:call (`mode/CallMode.kt`, `mode/CallModes.kt`, the chooser and the Sleep screen). core:designsystem gains a Moon icon and an optional long-press action on `NookIconButton`. The app passes Movie night in. core:rtc and core:protocol are unchanged.

**Consequences.**
- No wire, storage, dependency or permission change (WAKE_LOCK was already held for the call).
- A Private call protects this phone only. Both partners choosing Private protects both screens; the copy says so plainly and never claims more.
- No security control is weakened: the secure flag is only ever added, DTX stays off, encryption is untouched.
- Not built: Sleep's optional video thumbnail, the gentle end sound, Do Not Disturb awareness and the good-night sticker; Private's blurred partner tile and a separate cover gesture; withdrawing notices already posted when a Private call starts; the P1 modes; starting a mode from the date planner.
- **Not verified on real phones or emulators.** Checked in JVM tests only: the state machine (examples and a seeded property over random sequences), the secure-flag decision (Private is always secure), the protection handle held exactly while a Private call runs, the notification's words (no name, no format argument), the Opus profile choice and its restoration, and the Sleep timer (lengths, "until morning" across midnight and both daylight-saving changes, the cap, firing at its time and never before). The dimming, the proximity lock and the screens themselves have not been seen on a device; there is no Compose UI test yet.

## ADR-097 — Picture-in-picture for video calls and Watch Together (M10, FR-CALL-5)

Status: Accepted (2026-12-25). Builds M10's picture-in-picture (PRD FR-CALL-5, P1; ROADMAP M10). Picture-in-picture (PiP) is local to each phone: no wire message, no Caps bit, no chat type, no storage, no permission and no dependency change.

**Context.** Leaving Nook during a video call or a film used to show nothing of either: the call went on behind a neutral notification (within the lock delay; ADR-061) and the film paused (Watch Together pauses while Nook is unseen). Android's PiP keeps the activity visible in a small window and the process in front, so it interacts with every control that depends on "Nook left the screen": the app lock (FR-SEC-1, ADR-037), the end of a call on lock (ADR-061), the secure window (ADR-059), Private call (ADR-096), Cover (FR-CALL-4) and protected media (INTIMATE_MEDIA_PROTECTION.md). A PiP window must never let content outlive the lock.

**Decision.**
1. **When PiP may start: one pure decision.** `PipPolicy.decide` (core:designsystem, O(1), table-tested) refuses, in this order:
   - PiP unsupported (below API 26, or no `FEATURE_PICTURE_IN_PICTURE`);
   - the app lock not Unlocked;
   - **a lock that would engage on leaving**: the lock delay is Immediately (the default, ADR-037). Leaving then locks at once, as before, and the call ends (ADR-061);
   - protected content on screen: any open `ScreenCapture.protect()` handle (view-once, sender-protected media, Intimacy Mode, Private call, secret screens). Checked as one counter (`ScreenCapture.protecting`), so a later protected screen is covered without a change here;
   - a Private call (ADR-096), also checked by its mode so the refusal never depends on one signal alone;
   - Cover on (FR-CALL-4);
   - a Sleep call (voice only; its dark screen is not for a small window).
   Otherwise a running film session (Countdown, Playing, Paused or Waiting with a player open) gives Watch mode, else a connected call with the partner's camera on gives Call mode, else nothing.
2. **Entering.** On API 31 and newer `setAutoEnterEnabled` follows the decision; the activity's PiP parameters are refreshed whenever an input changes (call, mode, lock, watch, protection). On API 26 to 30, `onUserLeaveHint` decides again at that instant and enters. A platform refusal (`IllegalArgumentException`, `IllegalStateException`) means no PiP, never a crash. Parameters count as sent only once the platform took them, and a refusal turns auto-enter off at once with parameters that set nothing else (the platform merges only what is set, so no range check can refuse them): parameters registered earlier with auto-enter on never stay behind (security review).
   - Transition window (API 31+): the system enters with the parameters last registered, and they follow the inputs through an asynchronous collector. A window entered where `decide` now refuses is closed in its entry callback, before the composition draws a frame in it (and that frame would be blank, item 4), but the system's own entry animation, drawn from the last full-screen frame, can still show for a moment. This is accepted; protected screens are also covered by the secure flag in that animation whenever capture is blocked.
   - Aspect ratio: the film's picture (Media3 video size times its pixel ratio) or the partner's frame as received (core:rtc's `CallVideo.remoteFrameSize`, rotation applied); 16:9 for a film and 9:16 for a call while unknown. Clamped to Android's range, 1:2.39 to 2.39:1, by integer cross-multiplication, then reduced to lowest terms, so the partner's resolution steps along one ratio (640x360, 960x540, 1280x720) never send the parameters again.
   - `sourceRectHint`: the largest rectangle of that aspect centred in the window, which is where the film (fit) and the partner (filled) are drawn.
3. **In PiP: the picture only.** A composition local (`LocalPictureInPicture`) removes all chrome: status pill, controls, self bubble, reactions, the Quality Lab, the film's HUD, controls and dialogs (Tracks, Speed and the leave-the-film confirmation are dialog windows, so amendment M1 applies: none is composed in the window, one open refuses it, and one open at entry closes the window itself), the call pill over the film and the Cover-and-lock tab. The screens kept composed under a call or a film (ADR-061: the conversation, its thumbnails, the update card) are never drawn in the window, only composed (app `BeneathCallAndFilm`), and once neither the call nor the film covers them (the partner hung up, the film session ended) an opaque blank is drawn above them until the window closes (security review). The video surfaces are the same views as before, not new ones, so their secure flag is unchanged and no frame is lost.
   - Remote actions: a call shows Mute (or Unmute) and Hang up; a film shows Play or Pause. Each is a `PendingIntent.getBroadcast` with `FLAG_IMMUTABLE` and a package-scoped intent to a receiver registered at runtime with `RECEIVER_NOT_EXPORTED`, for the activity's lifetime: no manifest component and nothing exported. The receiver accepts only a known action code and only while the window is open. Every action is explicit and repeatable: Mute and Unmute set the microphone, Hang up hangs up, Play and Pause call `WatchCoordinator.play` and `pause`, which do nothing when the film already plays or is paused. A press made against a state that changed meanwhile (the partner paused just before) therefore never does the opposite of its label, and a press on a button the window still shows is never dropped.
   - Audio continues: the process stays in front, so the call and the film keep running (CLAUDE.md rule 16). Watch Together still pauses when the PiP window is closed (process ON_STOP).
4. **The lock and PiP.** PiP counts as having left Nook for the app lock: entering it starts the lock delay exactly as ON_STOP does (`AppLockController.pictureInPicture(true)`), but starts no delivery hold, since the process is still in front and nothing is cut off. Closing the PiP window (ON_STOP afterwards) keeps the departure time of PiP entry, so the delay is never restarted or extended. While the window is open, a process stop and start (the screen turned off and on) is not a return either: the delay keeps running from the window's opening, and one that passed meanwhile locks at once. Expanding PiP back is a return, reported when the activity resumes and checked synchronously on the boot clock as every return is: the composition keeps its PiP form (no chrome, the screens beneath not drawn) until that check has run, so no full-screen frame is drawn after the delay passed.
   - When the lock fires while in PiP, the lock gate drops all content at once (only the lock screen is composed) and does not start the unlock prompt from the small window, then the activity finishes and removes its task, which closes the PiP window. The call ends as ADR-061 says, the film pauses at ON_STOP, and the next open shows the lock. A decision that turns to a refusal for any other reason in PiP (the call or film ended, Cover, protected content) closes the window the same way. Finishing is asynchronous and the window keeps drawing until it is gone, so `PipHost.closing` is raised first and kept until the activity is destroyed: the composition then draws an opaque blank over everything, the lock screen included.
   - An activity recreated inside an open window (a configuration change the manifest does not handle, item 6) takes the window over: it reads `isInPictureInPictureMode` at creation and at each start, tells the lock again (which keeps the departure time of the window's opening) and checks `keepsWindow` at once, so the buttons, the lock and the close-on-refusal path keep working.
   - **With the default lock delay, Immediately, PiP never starts.** ADR-037's lock delay setting is not in Settings yet, so until it is, PiP is built and tested but not reachable on a phone. A bounded PiP exception like the picker trip (ADR-077) was considered and not taken: it would keep the keys in memory after leaving for a time the person never chose, a weakening of the lock that would need its own ADR and the owner's approval.
5. **FLAG_SECURE.** The PiP window is the activity's own window, so it keeps the secure flag whenever `ScreenCapture` blocks capture (the person's screenshot setting off), and the video SurfaceViews keep their own secure flag; a screenshot or recording of the PiP window is then black, as the full window is. Protected content refuses PiP (item 1), so a PiP window never shows it. Recents behaviour is unchanged (ADR-059).
6. **Manifest.** `MainActivity` gains `android:supportsPictureInPicture="true"`. Its `configChanges` list `screenSize|smallestScreenSize|screenLayout|orientation`, so entering and leaving PiP does not recreate the activity and the player and call views survive, and also `locale|layoutDirection|fontScale|keyboard|keyboardHidden|navigation|uiMode|density`, which a person can change in Settings while the window floats (security review; a JVM test holds the list). Compose reads these from the configuration, so nothing else needs the activity recreated. No exported component and no permission is added, so the exported and permission allowlists (config/manifest) are unchanged.
7. **Modules.** core:designsystem: `PipPolicy`, `LocalPictureInPicture`, `ScreenCapture.protecting`. core:rtc: the partner's frame size on `CallVideo` (O(1) per frame, published only on a change, reset at each connection). core:assets: five original icons for the remote actions (the NookIcons shapes as vector drawables, licensed Original-Nook). feature:lock: `pictureInPicture` and `locksOnLeave`. feature:call and feature:watch: chrome hidden in PiP and small read-outs for the app. app: `PipHost` (parameters, actions, receiver, leave-on-lock) and `MainActivity`. No feature imports another.

**Consequences.**
- No security control is weakened: PiP never starts where the lock would engage, is refused for every protected screen and mode, starts the lock delay at entry and closes when the lock fires. Nothing new is exported.
- PiP is unreachable until a lock delay longer than Immediately can be chosen in Settings (ADR-037); that setting is a separate change.
- The screens under a call stay composed (ADR-061), so a sender-protected message in the loaded conversation holds a protection handle and also refuses PiP. This errs on the closed side and is accepted.
- The partner turning the camera off keeps an open window (it shows their placeholder); it does not open a new one.
- Not built: a PiP self-view, a Cover or Lock action in PiP (Cover stays one tap away on the full screen; PiP is refused while covered), seamless resize hints on API 31+ (`setSeamlessResizeEnabled` is left at its default), PiP for the Sleep call.
- **Deviation from FR-MEDIA-16 and FR-CALL-4, pending the owner's approval.** From the PiP window, Cover-and-lock is not reachable in two taps (FR-MEDIA-16) and Cover not in one (FR-CALL-4): the window carries no Cover or Lock action, and expanding it first takes a tap. The window shows only the partner's picture or the film, never the conversation or the vault (item 3), and closes the moment the lock fires. The compliant alternative is a third remote action, Lock (Android guarantees at least three), which would call `lockNow` and close the window; it needs a licensed icon from the asset pipeline and is the recommended follow-up. PiP stays unreachable (item 4, lock delay Immediately) until either this deviation is approved or that action is built.
- Other dialog windows: a dialog or popup is a window of its own, so the window blanking of item 3 never reached one, and dialogs that remote or asynchronous events open over a call or film do exist (an import that finishes opens the chat's send preview with the thumbnail, the file name and the partner's name; the film's "file too large" notice; the delete-original offer). The first version said none was known; that was wrong. Amendment M1 below closes this: no dialog or popup is composed in PiP, and an open one refuses or closes the window.
- **Not verified on real phones or emulators.** Checked in JVM tests only: the decision table (every refusal), the aspect clamp, its lowest terms and its fallbacks, the source rectangle, the action set per mode, the action codes' parsing, the manifest's `configChanges`, and the lock's PiP timing (entry starts the delay, closing never extends it, expanding after the delay locks synchronously, Immediately locks at once). An instrumented Compose test (`PipLayersTest`: in the window, the call ends and not one pixel of the screens beneath is drawn) is compiled but has not been run. The PiP window itself, the remote actions, the finish-on-lock path, the blank while closing, a recreation inside the window and FLAG_SECURE in PiP have not been seen on a device.

**Amendment (integration review, 2026-12-25).** Found before any lock delay other than Immediately can be chosen, so before PiP can start on a phone; each fails closed.
- **M1, dialog and popup windows.** Every Compose `Dialog`, Material 3 `AlertDialog`, `DatePickerDialog` and `DropdownMenu` in shipped code now goes through a core:designsystem wrapper (`NookDialog`, `NookAlertDialog`, `NookDatePickerDialog`, `NookDropdownMenu`, one file, `NookPopups.kt`) with the wrapped composable's parameters and defaults, so each call site keeps its `DialogProperties` (the secure policy above all). Each wrapper composes nothing while `LocalPictureInPicture` is true, so a dialog that would open in the window never gets one. A dialog already open when the window opens (opened in the moment before entry, before the refusal reached the platform) does not keep the window: `enteredWindow()` checks the policy synchronously while `DialogWindows.open` is still true, `keepsWindow` fails, and the window is closed as any window that may not stay is (item 4: `closing` blanks the activity's own window, then the activity and its task are finished). The dialog is a window of its own, so it may draw in the small window for a frame or two before the recomposition removes it and the activity is gone. This fails closed and is accepted. (The first text of this amendment said the dialog was removed with its caller's state kept and shown again after the return check; that was wrong, security review L-5.) Each holds a `DialogWindows.present()` handle (process-wide, counted, O(1) `open` StateFlow) for as long as its window can exist: before the dialog's own show and after its dismiss, and for a menu also from inside the popup's content, which covers its exit animation. `PipInputs.dialogOpen` refuses PiP (`PipRefusal.DialogOpen`) and fails `keepsWindow`, which closes a window that opened in the same moment a dialog did. Outside the wrapper file, window-creating APIs are banned by family rather than by list (widened after security review M-1, since a list missed the windows Material 3 1.5.0 added), so a composable a later version adds is caught too. `config/forbidden-apis.txt` (`:checkForbiddenApis`, which sees fully qualified uses and wildcard imports as well as imports) has three rules. (a) Every `androidx.compose.material3`, `material` or `ui.window` name containing `Dialog`, `Popup`, `DropdownMenu`, `SearchBar`, `NavigationRail`, `BottomSheet` or `Tooltip`, among them 1.5.0's `DropdownMenuPopup`, `ExpandedFullScreenSearchBar`, `ExpandedFullScreenContainedSearchBar`, `ExpandedDockedSearchBar`, `ExpandedDockedSearchBarWithGap` and `ModalWideNavigationRail`, except configuration types, recognised by suffix (`Defaults`, `Properties`, `State`, `Colors`, `Item`, `Scope`, `Provider`: `DialogProperties`, `PopupProperties`, `AlertDialogDefaults`, `MenuDefaults`, `TooltipDefaults`, `DropdownMenuItem`, `rememberModalBottomSheetState`, `DialogWindowProvider`). Members of a family that open no window (`NavigationRail`, `BottomSheetScaffold`, `PlainTooltip`) are banned too, failing closed; allowing one needs an ADR. Search bar names stay banned in any case by the ADR-050 rule. Only `NookPopups.kt` is exempt, and only from this rule. (b) With no exemption, the platform's windows: `android.app` and AppCompat dialogs, `DialogFragment`, `ComponentDialog`, `Presentation`, `PopupWindow`, `ListPopupWindow` and popup menus, `Toast`, tooltips (`View.setTooltipText`, `TooltipCompat`), `Spinner`, `MediaController`, `ZoomButtonsController`, Material Components' dialog and sheet packages, and wildcard imports of those packages. (c) With no exemption, every `addView` and `updateViewLayout` call whatever its receiver (`WindowManager.addView`), since the scan has no types; Nook adds no views by hand. Detekt `ForbiddenImport` mirrors (a) and (b) for imports with one `forbiddenPatterns` regex (the wrapper file suppresses it, as the updater's fetcher does for ADR-057); it cannot see calls or qualified uses, which the scan covers. `Popup`, `BasicAlertDialog`, `TimePickerDialog`, `ExposedDropdownMenuBox`, `ModalBottomSheet`, `TooltipBox` and the 1.5.0 windows have no wrapper; none is used today, and a wrapper must be added before one is. Outside these rules: windows a library opens internally (the scan reads only Nook's sources) and those the system draws for Nook (the text selection toolbar, the keyboard, the biometric prompt).
- **L1, a lock stuck in PiP.** An activity destroyed inside the window without `onPictureInPictureModeChanged(false)` left `AppLockController` believing Nook was still in the window, so every later process start skipped the return path (the panic's prompt hold, the delivery hold's end, the pending lock's cancel, the departure reset and the device-security check). `PipHost` now ends the window for the lock at ON_DESTROY when it was in the window, not closing (`close` already told the lock) and not changing configurations (the next activity adopts the window). A process start in the window also re-checks device security: a screen lock removed meanwhile locks and refuses, as on a return.
- **L3, the capture banner in PiP.** The capture notice banner (ADR-101) is not composed in PiP, and it read a stream with no replay, so the person who captured the PiP window never saw it. `CaptureWatch.undisplayed` now keeps the newest capture not yet shown (one at most, with a serial so a newer capture is never cleared by an older one's display), and the banner shows it when it is next composed, after the window ends. The partner's chat notice is unchanged.
- **L4, discreet mode.** Discreet mode refused PiP only on Android 12 and below, and there under the wrong reason (its protection handle, "protected content"). The more private reading is taken (CLAUDE.md, when ambiguous): discreet mode refuses PiP on every Android version, under its own `PipRefusal.Discreet`, checked before protected content, and turning it on closes an open window. `PipHost` reads `DiscreetMode.on` (true until the choice is loaded, so fail closed).
- **L-4 (security review), a window that ended during a recreation.** L1 leaves a window to the next activity when the activity is destroyed for a configuration change (a gap in `configChanges`, such as `fontWeightAdjustment`, still recreates it). If the window ended before that activity existed, no callback reached either one and the lock kept believing Nook was in the window. Now an activity created outside any window ends the window for the lock (`AppLockController.pictureInPicture(false)`, which returns whether Nook was in one and changes nothing when it was not: no departure time, timer or state is touched). When it was, the next resume is a return (`processStarted`) with the picture-in-picture form kept until then, as after any expansion; a stop first leaves the return to the next process start, as after any closed window.
- Tests: the decision table, the guards that close a window and the property over every input now include both new inputs; the `DialogWindows` counter (double close, nesting, any order); the lock (a screen lock removed in the window; a window ended at destroy makes the next start a full return; ending a window never entered changes nothing; a window that ended unseen across a recreation makes the resume a full return; an end and a re-entry keep the first departure time); `CaptureWatch.undisplayed`. **Not verified on a device**: the wrappers in a real PiP window, the window closing for a dialog open at entry (and how many frames the dialog draws first), the ON_DESTROY path, the recreation path of L-4 and the banner after expanding.

## ADR-098 — Panic lock and discreet mode (M10, FR-SEC-5, FR-SEC-6)

Status: Accepted (2026-12-25). Builds the panic lock and discreet mode of ROADMAP M10. Amends ADR-037 item 6 (how `lockNow()` is reached in a panic) and ADR-069 item 6 (the Lock tab gains a press-and-hold).

**Context.** FR-SEC-6 asks for a shake or quick gesture that locks Nook at once and clears in-memory secrets; FR-MEDIA-16 asks that "Cover and lock now" also work by shake if enabled; INTIMATE_MEDIA_PROTECTION.md row 14 lists cover and panic actions and discreet mode against another person picking up the phone. FR-SEC-5 asks for a neutral launcher label and icon alias and neutral notification text. ADR-061 item 2 says that the app lock ends a running call. Features never import each other, so feature:lock cannot reach the call, the film or the sticker cache directly.

**Decision.**
1. **Three ways to panic, one sequence.** Pressing and holding the Lock tab (the edge tab of ADR-069, armed or not; TalkBack's long-press action "Lock and leave now"), shaking the phone when "Shake to lock" is on, and the Quick Settings tile ("Quick lock", item 4) all run `PanicLock.trigger` (feature:lock). The tab's two taps keep their meaning (cover and lock, staying on Nook's lock screen).
2. **Order, all synchronous on the main thread up to the key zeroing:** (a) Cover participants: the call's camera goes black and its microphone mutes (CallCoordinator.setCovered, FR-CALL-4); (b) Media participants: a film pauses, for both phones as any pause does (WatchCoordinator.pauseForPanic); (c) Memory participants: the sticker cache drops its decoded stickers; (d) the app lock hides content (`AppLockController.hideNow`: the state becomes Locked and storage is veiled, so every flow that follows `contentShown` empties: chat rows, thumbnails, voice note players and waveforms; recordings stop and are shredded as on any lock); (e) storage closes and keys are zeroed in order (`lockInOrder`, the existing `lockNow` in the controller's own scope, which no screen can cancel); (f) the task moves to the back (`PanicLeave`): below Android 13 a panic first forces the secure flag (`PanicRecentsGuard`, one `ScreenCapture.protect()` handle held process-wide until the next successful unlock), because there the secure flag is the only thing that blanks the recents snapshot and it otherwise follows the screenshot choice (allowed by default); then the task leaves only after two Choreographer frames (bounded by a 250 ms fallback), so the flag's relayout and the lock screen have reached the window manager before Android takes the snapshot (security review H: leaving in the same main-thread turn as the hide could snapshot the content being hidden). While the panic's handle is held, screenshots of the lock screen are blocked too, which costs nothing. After a panic the lock screen does not open the system prompt by itself (`AppLockController.promptHeld`, set by `hideNow`, cleared when Nook next comes to the foreground or unlocks): Nook is still STARTED while it leaves, and a prompt then could flash over the home screen or bring Nook back in front of the person the panic hides from (security review M); Unlock still works on a tap, and coming back offers the prompt as usual. Participants are a DI multibinding contributed by the app module (app/di/PanicWiring.kt), sorted by stage on each trigger (O(p log p) for a handful), and built only when content may be on screen. When Intimacy Mode is built, its section lock joins as a Cover-stage participant (INTIMACY_MODE.md: "panic lock locks the section first").
3. **Shake.** Off by default: a shake can happen by accident, and locking ends a call. `ShakeDetector` counts a jolt above 2.5 g, at most one per 120 ms; three jolts within 1.2 s make a shake, then 2 s of cooldown. It reads the accelerometer at the UI rate (no permission) only while the unlocked app is composed and started; the samples never leave the listener. O(1) per sample, a ring of three timestamps.
4. **Quick Settings tile.** `LockTileService`, exported because the system UI binds tile services, protected by `android:permission="android.permission.BIND_QUICK_SETTINGS_TILE"` (held only by the system), with no other entry point; allow-listed in config/manifest/exported-allowlist.txt. It never asks to unlock the phone first: locking needs no authentication. Its manifest label is the neutral "Quick lock": the system shows that label in the tile list and before the service first binds (after a reboot, for example), whatever discreet mode says. Once bound it reads "Lock Nook" and its state shows whether Nook is open; under discreet mode it keeps "Quick lock" and a fixed inactive state, since Quick Settings is reachable from the lock screen (security review L). The exported allow-list pins it to its permission (`nook.feature.lock.LockTileService android.permission.BIND_QUICK_SETTINGS_TILE`), and the manifest hardening check fails the build if an allow-listed exported service declares no permission or a different one. Its icon is the Lock glyph as a vector drawable in core:assets with a license entry.
5. **Fail closed and idempotent.** A participant, the participant graph or the hide that throws is skipped and counted (a log event with the trigger name and a count, nothing else); the lock and the leave always run. A trigger while a panic runs is coalesced into it, so each step runs once; a trigger while already locked only locks again, which changes nothing. The wait for the lock is bounded (5 s) only to free the panic for a later trigger; the lock itself is never cancelled. `hideNow` uses compare-and-set under a small monitor shared with the last step of `open` (re-check, show content again, publish Unlocked), so a panic can never land between showing content and publishing Unlocked (security review L); and `open` now moves Authenticating to Opening and Opening to Unlocked by compare-and-set too: a panic during the system prompt makes its success open nothing, and a panic while storage opens closes it again without ever publishing Unlocked.
6. **Calls.** A panic does not hang up by itself, but it locks, and the app lock ends a running call (ADR-061 item 2, unchanged). Cover runs first, so the partner sees the neutral placeholder in the moment before the call ends. Keeping a call through a panic would need its own key-lifetime design and is not offered.
7. **Discreet mode** (Settings, Privacy and Security, "Discreet mode", off by default, this phone only, never sent):
   - Every notification Nook posts (messages, sealed letters, the ongoing call, the ring and the Companion Link, the delivery hold) passes through one pure function, `DiscreetNotice.content` (core:designsystem). With the mode on it returns only "New activity" (a string resource, never built from data), no body, VISIBILITY_SECRET, and no separate lock-screen version. Nook's notifications already carried no names or content; the mode also removes the kind of event from the text. The action buttons of the ongoing call and the ring ("End call", "Silence") keep their labels, since a person must be able to use them; they show only on an unlocked phone, as the notification is secret on the lock screen.
   - Turning the mode on also reaches notifications already showing (security review M): `DiscreetMode.set` posts each of Nook's active notifications again in place (same id, `onlyAlertOnce`, rebuilt from the posted one) with the neutral title, no body, VISIBILITY_SECRET and no public version (`DiscreetNotice.repost`, pure and tested); one that cannot be rebuilt is withdrawn (fail closed). Turning it off applies from the next notification posted; those showing keep the neutral words until replaced, including the ongoing Companion Link notification until the link next starts.
   - **Amendment (integration review L5).** Re-posting every active notification raced its owner: one cancelled on another thread between the read of `activeNotifications` and the `notify()` (the Companion ring at its timeout, `ChatNotifier.clear()`) came back as a fresh alert, for the ring a CATEGORY_CALL alert with a full-screen intent and a timeout re-armed from the re-post, and nothing checked `NotificationQuiet` (ADR-096). Now `DiscreetNotice.neutralize` (pure, tested by example and as a seeded property) decides per notification: one already neutral with no public version is left alone (nothing is posted); a foreground-service notification (the Companion Link, the call in progress, the delivery hold) is posted again in place in the neutral form, even while quiet, because Android keeps it while its service runs and its words are already content-free; any other ongoing notification is posted again in place only when not quiet and is withdrawn while quiet; every other notification (a message, something for you, the ring) is withdrawn, and its owner posts it again, already neutral, on its next event. A notification withdrawn this way does not come back by itself: a message notice reappears with the next message. Not verified on a device: whether a foreground-service notification whose service stops in the instant between the read and the re-post can come back once as a neutral ongoing notice.
   - **Amendment (ADR-102).** The snapshot re-post above is removed: each owner (CallService, DeliveryService, CompanionService for the link and the ring) re-posts its own notification in the neutral form while it still shows it, ordered with its own stop, and `DiscreetMode` only withdraws notifications that are not neutral and not marked owner-managed. Discreet mode no longer withdraws the ring; its owner re-posts it neutral.
   - Below Android 13 the mode holds one `ScreenCapture.protect()` handle, because the secure flag is what hides the recents thumbnail there; on those phones screenshots of Nook are blocked while it is on, and the Settings explanation says so. Android 13 and later never take one (ADR-059).
   - The choice lives in the same app-private preferences file as the screenshot choice, is read in Application.onCreate before any notification can be posted, and counts as on until read (fail closed).
8. **Not built: the launcher alias.** gradle.properties carries `nook.discreetLabel=Notes` and the exported allow-list mentions an alias, but an icon labelled "Notes" on a phone that ships its own Notes app would make Nook pass for another app, which this change does not do. A later alias must use a neutral label and a Nook-owned icon that imitate no other app, needs that icon through the asset pipeline, and must be checked on real launchers (enabling and disabling components can remove home screen shortcuts). The notification header and the status bar icon still show the app's own name and mark, which Android draws and Nook cannot change without such an alias.

**Consequences.**
- One more exported component (the tile), reachable only by the system. No new permission, no wire message, no Caps bit, no dependency, no storage schema change.
- A shake detector can misfire on unusual motion (a hard run, a rough ride); it is off by default and only ever locks.
- Under discreet mode on Android 12 and below, the person's "Allow screenshots" choice is overridden while the mode is on.
- **Not verified on real phones or emulators.** Checked in JVM tests only: the panic order (cover first, then media, memory, hide, lock, leave, over shuffled registrations), coalescing and repeat triggers, failing participants and a failing graph, the bounded wait, the controller's hide and its races with the prompt and with opening, the shake detector (examples and seeded random motion), and the discreet notice (seeded random names never appear; off leaves the text unchanged). The tile, the shake on a real accelerometer, moveTaskToBack and the notification appearance have not been seen on a device. The security review fixes are checked in JVM tests too (the panic's secure flag is on before the task leaves and the leave waits for the drawn frame; no automatic prompt after a panic until Nook is back; a panic racing the end of an unlock never sees content shown while Locked; the tile's fixed state; re-posting in the neutral form). Still owed on an Android 8 to 12 emulator: an instrumented check that the recents snapshot after a panic is blank, and that no system prompt appears as Nook leaves; the Choreographer timing and the platform's snapshot moment cannot be shown in JVM tests.

## ADR-100 — Messenger-grade media bubbles and the attach sheet (UI only)

Status: Accepted (2026-12-25). Context: ADR-085 planned media bubbles as one of its follow-up UI PRs. Photos, videos and files still showed as a fixed 180 dp blurred square with a text label, a linear bar with "Sending, 42%", and full-width Download and Decline buttons; the attach button opened a plain dropdown. This decision covers only the conversation's rendering. No wire message, Caps bit, storage schema, transfer rule or dependency changes.

**Decision.**
1. **Picture tiles.** A photo or video is a rounded tile (the card shape), sized before any byte arrives from the pixel size the offer already states (PROTOCOL.md section 7, `width` and `height`). The chat window query now also selects the attachment row's existing `width` and `height` columns. This is a query projection only: no migration and no new column.
   - The aspect ratio is clamped to 9:16..2:1, so a forged size cannot make a sliver or a wall. The tile is at most 260 by 320 dp, at most 66 percent of the window wide, and at least 120 dp on each side (`mediaTileSize`, O(1), total for any input).
   - An unknown size is square. **A view-once item is always square**: its stated size is dropped when the bubble is built, so nothing of it shows before it is opened.
2. **Nothing new is decoded.** The tile draws only the tiny blurred thumbnail the encrypted database already holds (FR-MEDIA-3, FR-MEDIA-6, INTIMATE_MEDIA_PROTECTION.md leak path 7), or a tinted placeholder when there is none (always for view-once). No full image is decoded inline. Tapping a ready tile opens the same in-memory viewer as before.
3. **States drawn over the tile:**
   - **offered:** a download arrow in a scrim circle, with the size ("2.4 MB", plus the length for a video) on a pill;
   - **moving:** a percentage-free progress ring with a cancel (X) in its centre;
   - **ready:** a "Tap to view" pill, or for a video a play glyph and its length;
   - **failed:** an alert glyph, with the reason under the tile.

   A bare ready or moving picture with no caption, quote or note drops the tonal bubble. Its time and ticks sit on a scrim pill in the bottom corner, in the on-media ink (`mediaLayout`). Anything with words or buttons under the tile keeps the bubble.
4. **File rows.** A file, or a voice note not yet on this phone, is a row: a round badge that is the action (download, or the ring with a cancel), the name on one ellipsized line, and the size (with the length for a voice note). A held voice note still plays inline (ADR-091).
5. **The phase mapping is one pure function** (`mediaPhase`): Gone, Failed, Offered, Moving or Ready, with the same rules as before (an offer waits for the tap; a restored item is fetched like an offer, ADR-073). It is tested by example and as a property over random rows.
6. **What the controls do, using only existing engine commands:**
   - **The sender's X** cancels, as before.
   - **The receiver's X** ("Stop download") declines the item. TransferEngine has no per-item pause, and adding one would change the transfer protocol, so a stopped download is final and says "Declined".
   - **Retry:** the only retry the engine has is accepting again an offer that stopped because the phone was full. Its arrow becomes "Try again". A terminal failure has no retry: it would need the sender to offer the file again, which is out of scope here.
7. **Progress is throttled.** The bubble reads the engine's live progress (`TransferEngine.incoming` and `outgoing`) through `ChatMediaViewModel.progress(id)`. This flow is conflated and passes at most one value per 100 ms, always the latest (`throttleLatest`, tested under virtual time). The bubble falls back to the stored count when no transfer of that item runs. The value is a derived state read only inside the ring, so a moving transfer recomposes the ring, not the list. The ring eases between values and does not animate with reduced motion.
8. **Albums are not built.** Each attachment is its own message with its own id, reply, reactions and delete. Nothing in the model groups photos sent together, so grouping them in the list would invent a grouping the data does not have. A grid needs a group identifier in the offer first, which would be a protocol change.
9. **The attach sheet** replaces the dropdown. It is a panel that rises above the composer with round choices, each at least 48 dp: Camera (Nook's own; the system camera is never launched, rule 10), Gallery (the system photo picker, FR-MEDIA-9, with the once-only gallery notice), Voice note, Sticker (when the app provides the tray), File, then entries the app adds through `ChatChrome.attach`. The app adds "Sealed letter", which opens the sealed letters page (ADR-089), so feature:chat imports no other feature.
   - The sheet is drawn in the chat's own window, like the sticker tray, so the conversation's capture protection and the Cover tab cover it. No separate sheet window is created.
   - Back closes it. With reduced motion (the theme's flag, or the system animator scale at 0) it appears without animating.
   - The pickers are registered with the composer, not inside the sheet, so a result that returns after the sheet closed still arrives.

**Consequences.**
- No protocol, schema, Caps or dependency change; core:storage changes only the chat window query's projection and its result class.
- The E2E harness waits for the offer's "Download" by its accessibility label instead of visible text (tools/e2e/run.py); "Tap to view" remains visible text on a ready photo.
- **Over a picture, every tick is in the on-media ink.** The accent colour has no contrast guarantee there, so read and delivered look alike on a picture tile. The spoken phrase still tells them apart.
- Not built: albums (item 8), a pause and resume for a download, a retry for a terminal failure, a bytes-of-total label.
- **Not verified on real phones or emulators.** Checked in JVM tests only: size and length labels, the progress fraction and live pick, the throttle, the tile sizing (examples and a seeded property), the phase mapping (examples and a property), the layout rule, and the view-once size rule. The tiles, the ring, the sheet and their touch targets have not been seen on a device, and there is no Compose UI test yet.

## ADR-101 — Capture Shield: screenshot and recording notices over the chat ratchet, and hold to view (M10, FR-MEDIA-11, FR-MEDIA-12)

Status: Accepted (2026-12-25). Builds two M10 deliverables of ROADMAP.md, "screenshot and recording detection" and "hold-to-view", for INTIMATE_MEDIA_PROTECTION.md FR-MEDIA-11 and FR-MEDIA-12 (that document has priority). Uses Caps feature bit 28 (reserved for Private calls and left unused by ADR-096) and chat type 15. Refines ADR-059 item 3 ("FR-MEDIA-11 screenshot and recording detection notices"), which named the notices without building them.

**Context.** ADR-059 made screenshots each person's choice, on by default. On a screen the person allowed to be captured, nothing told anyone when it was. FR-MEDIA-11 asks for a clear notice to the person who captured and a best-effort signal to the partner ("A screenshot was taken"), labelled best effort. FR-MEDIA-12 asks that protected media be visible only while a finger is held, releasing hiding it and counting as closing. Android reports screenshots to an app from Android 14 (Activity.ScreenCaptureCallback, normal permission DETECT_SCREEN_CAPTURE) and whether a screen recording shows the app from Android 15 (WindowManager.addScreenRecordingCallback, normal permission DETECT_SCREEN_RECORDING). Below Android 14 nothing is reported, and no software notices another camera.

**Decision.**
1. **The decision table (`CaptureDecision`, core:designsystem, pure and tested row by row).**
   - A screen is secure when ADR-059 says so: the person turned screenshots off, or protected content is open (view-once, sender-protected media, Intimacy Mode, Private call, secrets).
   - A secure window is left out of screenshots and recordings by Android, so a capture then shows nothing of Nook. It is not reported and nothing is sent.
   - On a screen that is not secure, a screenshot Android reports (Android 14+) and a recording that shows Nook (Android 15+) each become a notice. Below Android 14, nothing; Settings says so: "Android does not tell apps about screenshots on this version".
   - A recording is a state, not an event (`RecordingTracker`): one notice per recording, at the first moment it shows Nook while nothing is secure. A recording that starts over a protected photo is noticed when the photo closes (ScreenCapture tells CaptureWatch whenever the secure decision changes), but only while CaptureWatch is attached. When the activity detaches, the recording state is forgotten (`RecordingTracker.detach`). A policy change while Nook is stopped or being destroyed (for example a protected viewer disposed after onStop) therefore notices nothing, and a recording Android reports at the next attach is judged afresh. So a recording that lasts across leaving and returning to Nook may be noticed again. The bounds in item 5 keep that bounded: the rate limit, one waiting notice per kind, and the receiver's coalescing. This replaces an earlier rule that leaving and returning never noticed it again: that rule kept stale state, which could accuse the partner falsely or miss a new recording (security review).
2. **Detection (`CaptureWatch`, core:designsystem).** MainActivity attaches it from onStart to onStop; it registers Android's callbacks only on the versions that have them. Android says only that a capture happened, never what it shows: nothing about the content is read or kept. Kept captures go out on a bounded SharedFlow (8, oldest dropped) on the main thread. The two permissions are declared in core:designsystem's manifest and allow-listed with their reason. Detection never blocks anything; the secure flag does that, as before.
3. **The notice to this person.** A calm banner over every unlocked screen and a running call (`CaptureNoticeBanner`, placed once by the app): "Screenshot noticed" or "Screen recording noticed", with a best-effort sentence, read politely by TalkBack, gone after 6 seconds or on OK. It appears after the capture, so it is never in the image. Limitation: a non-protected media viewer is a dialog, a window of its own, so the banner shows behind it there; the chat line below remains.
4. **The signal to the partner: chat type 15 inside the chat ratchet, behind Caps bit 28 (CAPTURE_NOTICE).**
   - **Wire (PROTOCOL.md 6.2):** CaptureNotice: id (16), sent time (i64), kind (u8: 1 screenshot, 2 screen recording). 26 bytes, always the first padding bucket. The kind is a closed set, refused from any minor when unknown; a new kind needs a new bit. Golden bytes, round-trip property, every truncation, every single-byte change and the shared fuzzer cover it.
   - **Rule 19:** it never travels outside the ratchet, so it inherits its authentication and post-quantum protection. Not the control channel (unencrypted under the ratchet, no store-and-forward), not the mailbox.
   - **Gating:** sent only on a session whose partner announced bit 28; an older build would end the session on an unknown chat type. Until the partner's bits arrive, and to a partner without the bit, the notice waits in the outbox like an attachment offer (it is passed over, and walked again when the bits arrive). Accepted on receipt from any session, since a partner sends it only after reading this phone's bit.
   - **A chat line, delivered like a message (rule 17).** The capturing phone stores an own System row (SystemLines.CAPTURE_SCREENSHOT or CAPTURE_RECORDING, no timer, not protected) in the outbox; the partner stores an incoming System row under the same id in one transaction with the decryption and answers Delivered; a duplicate is acknowledged again and never shown twice. Re-sent on every session until Delivered, like any message. Pairing scope, removal and re-pairing behave as for messages (an own row of an earlier pairing is never sent).
   - **Explicit exception to rule 17: a coalesced notice.** A notice folded into a line of its kind shown less than a minute earlier (item 5) is answered Delivered without a row of its own. "Delivered" then means that the partner's phone holds a line of that kind from the last minute, not a row with this id. The exception is limited to System capture notices, which are best effort and not something a person wrote. The coalescing is not idempotent across the window: if the Delivered for a coalesced id is lost and the sender sends it again more than a minute later, it is stored then as a new line. That costs at most one extra line per kind, still within the receiver's limit of one line a minute per kind. Hidden rows were considered and not built: they would need a schema change and would have to be kept out of unread counts, date pills and the read marker.
   - **System lines are immutable (security review).** The partner chooses the id of an incoming capture row. Edits and deletions for both (`ChatDao.edit`, `ChatDao.deleteForBoth`: `kind != 'System'`) and reactions, both received and own, never touch a System row. So a modified partner build cannot send a notice and then an Edit that turns it into a restore or safety-code line, and cannot withdraw it. As a second layer, the chat screen shows the restore codes (RESTORE_*) only on own rows; restore lines are only ever written locally as own rows. An incoming row with such a code shows nothing.
   - **Not owed (security review).** Own capture notices are left out of the delivery hold's count (`ChatDao.undeliveredCount`, ADR-084) and of "Waiting for [partner]" (`waitingCount`). A notice waiting for a partner whose build lacks bit 28 would otherwise start a hold every time Nook is left, and show as waiting indefinitely. The consequence is that a notice is not a reason to keep Nook running in the background. It goes out at the next session, like an offer the partner has not asked for.
   - **Lines.** Own: "You took a screenshot of Nook. Nook tries to tell your partner when your phones connect." (or a recording). The wording is conditional because a notice can be rate limited, can wait indefinitely for an older build, or can be folded into one already waiting. The banner and Settings also say that Nook "tries to leave a note" (rule 20, security review). Partner: "Your partner's phone noticed a screenshot of Nook" (or a screen recording): what a phone noticed, not a claim about what was captured.
   - **Not mirrored, not restored, not archived.** System rows are outside history checks (HISTORY_COVERED), partner-assisted restore and the encrypted archive, as the restore lines already are. A notice on the partner's phone is therefore not repaired if lost after it was stored; it is a best-effort signal, not history.
   - **The partner's notification** is the chat's neutral "New message" (FR-CHAT-9), hidden during a Private call (ADR-096), at most as often as ChatNotifier already allows. A notice never wakes a closed Nook through the Companion Link (ADR-083): it is not something the person wrote.
5. **Bounds (ENGINEERING_STANDARDS.md section 4).**
   - Sending rate (`CaptureNotices`, feature:chat): a token bucket of 3 at once, then one a minute. Over the limit a capture is shown to this person only (the banner) and nothing is queued.
   - Waiting: at most one own notice of each kind is undelivered at a time (`ChatDao.noticeWaiting`, O(q + log n) on the state index). A capture while one waits adds no row and no frame. So at most two notices ever wait, whatever the person does while apart.
   - Receiving: a notice of a kind whose last line on this phone is less than a minute old is acknowledged without a new line, so a flood (or a hostile partner) is one line a minute per kind. Kept in memory, two entries; a restart starts it again.
   - CaptureWatch's flow holds at most 8 events.
6. **No sharing switch of its own (rule 11), and why.** A notice says only that this phone captured Nook while a screen was not protected. It is the consent signal FR-MEDIA-11 asks for, about what the partner shares, in the document that has priority over every other. An off switch would let a person capture the partner's messages silently, which is exactly what it exists to make visible. The person stays in control through the switch that already exists and decides whether there is anything to report: with "Allow screenshots and screen recording" off, every Nook screen is secure, no capture of it can be taken by the phone's own tools, and nothing is reported or sent (a JVM test checks that a secure screen hands nothing to the chat). Settings explains it beside that switch, per Android version. No state is shared on a timer or from a sensor; a notice exists only because a capture happened. JVM tests check the path from ScreenCapture's state through CaptureWatch: with capture not allowed, or with protected content open, the values the Android callbacks pass hand nothing on.
   - **Owner sign-off still owed.** This item is a deviation from rule 11, which asks for off-by-default sharing. The notice is on whenever screenshots are allowed, and screenshots are allowed by default (ADR-059). It has no switch of its own, and "Pause all sharing" (UX_SPEC 3.8) does not cover it. The security review did not accept this ADR's own justification as the owner's approval. Before release, the owner must decide two things: whether default-on stands, and whether "Pause all sharing" should also stop capture notices. The decision is to be recorded here. Until then this item stands as written.
7. **Hold to view (FR-MEDIA-12).**
   - **Which items:** in the chat viewer, a photo or video that is view-once or that its sender protected (`holdsToView`); in the vault viewer, a photo or video its sender protected. Voice notes and files show nothing to hold back and open as before.
   - **State machine (`HoldToView`, core:designsystem, pure):** Covered, Held, Timed and Closed. A finger down shows the item, every finger up closes it, Closed is final, so the viewer closes once.
   - **The viewer.** The item opens covered ("Press and hold to view. Letting go closes it."). While covered it is not composed at all, so nothing of it is decoded. Fingers are watched in the initial pass without being consumed, so pinch zoom and the player's buttons work while held.
   - **Closing.** Letting go closes through the same path as Close. A view-once item is therefore still consumed as the viewer opens and crypto-shredded as it goes (FR-MEDIA-7, ADR-069 point 10 unchanged).
   - **The secure flag stays on throughout** (ADR-059): the viewer holds ProtectFromCapture as before.
   - **Accessibility.** A held press is not something everyone can do. With TalkBack or another touch-exploration service on, the cover offers "Show for 10 seconds", and the same custom action is always on the cover's semantics. A timed reveal closes when its time is up, at most 30 seconds whatever the caller asks. Nothing animates, so reduce motion has nothing to change. Every control is at least 48 dp and labelled.
8. **Copy (rule 20).** Never "screenshots are impossible" or "blocked": the banner, the lines and Settings say "best effort" and that Android does not report every capture, and never another camera.

**Consequences.**
- Caps bit 28 and chat type 15 are taken; ProtocolFeaturesTest's frozen table and PROTOCOL.md sections 5 and 6.2 list them. Older builds never announce bit 28 and are never sent type 15.
- New permissions: DETECT_SCREEN_CAPTURE and DETECT_SCREEN_RECORDING, both normal protection, no data access. No new dependency.
- No security control is weakened. The secure flag is unchanged; hold to view only adds a step before protected media shows.
- **Residual risks.**
  - A person who photographs the screen with another camera, uses a modified build, or captures on Android 13 or older is not noticed. The copy says so.
  - A notice lost on the partner's phone after it was stored is not repaired, because history checks do not cover System rows.
  - The sending limit lives in memory, so a restarted process starts it again; the one-per-kind bound still holds.
  - Android 14's callback reports screenshots taken by the system's own screenshot action, not necessarily every way of capturing; Android 15's callback reports recordings that show the app's windows.
- **Not built:** notices for Intimacy Mode screens beyond what the secure flag already does (they are always secure, so nothing is reported); a distinct line for captures in a call; hold to view for voice notes; the banner above a non-protected viewer dialog.
- **Cost.** O(1) per capture event and per hold transition; O(log n + q) to queue a notice, O(log n) to store one.
- **Not verified on real phones or emulators** (RISKS R3). Checked in JVM tests only:
  - the decision table;
  - the recording tracker;
  - the hold-to-view state machine, by example and over random event sequences;
  - the codec's goldens, truncations, mutations and bounds;
  - the frozen feature bit;
  - the real ratchet between two chat engines: delivery, waiting for the bit, no session end with a partner that lacks it, one per kind waiting, coalescing at the receiver, no notice without a verified partner or while locked;
  - the rate limit, including an hour of screenshots;
  - after the security review: a partner's Edit, Delete and Reaction to a capture line change nothing; restore codes show only on own rows; the recording state is forgotten on detach, and a policy change after detach notices nothing; a secure screen hands nothing on from the callbacks' inputs; a notice waiting for an older partner is not owed; the copy never promises that the partner is told.

  The Android callbacks, the banner, the hold gesture and the TalkBack alternative have not been seen on a device. INTIMATE_MEDIA_PROTECTION.md acceptance test 11 (manual) is still owed, and so is the security review of this change.
- **Amendment (integration review L2).** A capture reported while content is hidden (`StorageSession.contentShown` false: locked, panicked, or veiled over a delivery hold) is now dropped, not queued for later. On Android 15 a lock or panic disposes protected views while CaptureWatch is still attached, so `onPolicy(false)` could raise a Recording notice that raced `storage.lock()`. The ChatModule follower (`CaptureNotices`) hands a capture on only while content shows, and a dropped one takes no token. `ChatEngine.queueCapture` refuses with STORAGE_LOCKED unless content shows, checked first and again inside the transaction; the engine's `contentShown` defaults to false, so it fails closed. The banner to this person is unchanged. JVM tests: an event while veiled or locked queues nothing and is not kept, a lock between the check and the write stores nothing, and an event while shown still queues.

## ADR-102 — Discreet mode: owners re-post their own notifications; the lock veils before it publishes Locked

Status: Accepted (2026-12-25). Amends ADR-098 item 7 (how turning discreet mode on reaches notifications already showing, including its integration review L5 amendment) and ADR-098 item 5 / ADR-084 (the order in which a lock hides content). Fixes three Low findings of the security review of the panic lock and discreet mode change.

**Context.**
- **L-1.** `DiscreetMode.set` read `activeNotifications` and re-posted every foreground-service notice in place, even while `NotificationQuiet` (ADR-096) was held. If the owning service stopped between the read and the `notify()`, Android had already removed its notice, so the re-post created a new ongoing "New activity" notice that no service owned and nothing ever cancelled, posted while quiet. A snapshot taken by code that does not own the notification can never be ordered with the owner's `stopForeground` or cancel.
- **L-2.** The same switch withdrew the Companion ring (`RING_NOTIFICATION_ID`). An app-side `cancel()` does not fire the delete intent, so `CallRinger` kept the looping ringtone and vibration going for up to 90 s with nothing on screen and no Silence action.
- **L-3.** `AppLockController.lockLocked` published `LockState.Locked` first, and `StorageSession.contentShown` went false only inside `storage.lock()`, after it took the storage transition lock. In that gap the UI could dispose protected views, `CaptureWatch` could report a Recording, and `ChatEngine.queueCapture` (which accepts only while `contentShown`, ADR-101 amendment L2) let it through.

**Decision.**
1. **The owner re-posts, nobody else does.** Each owner of a notification that stays on screen watches `DiscreetMode.on` and, when the mode turns on, posts its own notification again in place in the neutral form (same id, `onlyAlertOnce`, built by its ordinary builder through `DiscreetNotice.applyOwned`). The owners are CallService (feature:call), DeliveryService (app), and CompanionService (feature:call), for both the Companion Link notice and the ring. Each owner keeps one `OwnedNotice` (core:designsystem) per notification. It records "posted, built neutral or not" after each post and "ended" before each `stopForeground` or cancel. These calls are made under the same ordering that guards the stop: the main thread for CallService and DeliveryService, and `ringLock` for CompanionService (the link notice and the ring alike). The re-post happens only when `DiscreetNotice.ownerReposts(discreet, showing, shownNeutral)` holds (pure: the mode is on, the owner still shows it, and it was built in the ordinary form). So a re-post can never follow the owner's stop, and an owner never creates a notification it no longer owns. The owner also runs the same check right after each post, so a switch between reading the mode and posting is never missed: either the build read the new value, or the check, or the collector that follows, sees a notice built in the ordinary form. One window remains. Android removes a foreground-service notice when another component calls `stopService` (CallLifecycle), which happens before `onDestroy` reaches the main thread, and a re-post in between would post the id again. So every owner's `onDestroy` marks the notice ended and then cancels its id, on the same thread or lock: whatever was posted before that is withdrawn.
2. **`DiscreetMode` only withdraws.** Turning the mode on still reads `activeNotifications`, but it never posts. A notification that is already neutral with no lock-screen version is left alone. A notification marked as owner-managed (`DiscreetNotice.EXTRA_OWNER_REPOSTS`, set by `applyOwned`) is left to its owner. Every other one is cancelled (`DiscreetNotice.withdraws`, pure). This keeps the ADR-098 L5 rule for messages and "something for you", and now also covers any unmarked ongoing notice (fail closed: an unmarked foreground-service notice is kept by Android anyway). A cancel never creates anything, so `NotificationQuiet` no longer matters here.
3. **While quiet.** An owner's re-post replaces something its owner shows at that moment with fewer words, in place, so it runs even while `NotificationQuiet` is held. It is never a new notification, and it never happens once the owner has stopped. Nothing else changes for ADR-096: notifiers still post nothing new while quiet.
4. **The ring (L-2).** Discreet mode no longer withdraws the ring. CompanionService re-posts it, under `ringLock`, in the neutral form, with the same Silence action and tag, the same content and full-screen intents, `onlyAlertOnce`, and a timeout set to what is left of the invitation. A pure decision (`RingDiscreet.decide`, feature:call) chooses among three outcomes. *None*: the mode is off, no ring, the ring is already neutral, or its notification is already gone (swiped, which silenced it, or tapped, which opened Nook; superseded by amendment item 2: a gone or unknown ring now ends). *Repost*: the ring is shown in the ordinary form with time left. *End*: no time is left, Android cannot say whether the ring is shown, or the re-post fails. End stops the ringtone and the notice together (`cancelRing`), so the ring never sounds with nothing on screen and never stays in the ordinary form.
5. **The lock veils first (L-3).** `lockLocked` calls `storage.veil(true)` before it publishes `Locked`, as the delivery-hold path did. `contentShown` is therefore false before any collector of the lock state can react. The panic's `hideLocked` and the synchronous expiry check in `processStarted` now veil before they publish `Locked` too, for the same reason. Veiling is idempotent: a second `veil(true)` changes nothing. `StorageSession.publish(false)` clears the veil only when open storage actually closes; a lock of storage that is already closed returns early and leaves it. That leftover veil persists until the next `showIfStillOpening`, whose `veil(false)` shows content again, and until then it only keeps content hidden (fail closed). Only the app lock opens storage.

**Consequences.**
- Turning discreet mode on updates the call, delivery and Companion Link notices only while their services run, and the ring only while it is shown. A service that stopped leaves nothing behind.
- One more extra key on four notifications (a boolean, no data). No new permission, wire message, dependency or schema change.
- **Security controls:** none is weakened. The re-post path is narrower than before (owner only, ordered with its stop), the withdraw path is unchanged or stricter, and content hides earlier on every lock.
- **Residual risks.**
  - If the process dies between the system-side removal on `stopService` and `onDestroy`, an owner's re-post in that instant could survive as a neutral notice until the app next starts. This needs a discreet-mode switch in the same few milliseconds.
  - Whether Android launches the full-screen intent again when the ring is updated in place with `onlyAlertOnce` has not been seen on a device.
- **Not verified on real phones or emulators.** JVM tests cover the following:
  - `DiscreetNotice.withdraws`, by example and as a seeded property (never keeps a named notice unless it is owner-marked, never posts).
  - `DiscreetNotice.ownerReposts` and `OwnedNotice` across post, re-post, end and late-switch sequences.
  - `RingDiscreet.decide` over every input combination.
  - The lock: `contentShown` is false (the veil call comes first) at the moment the state turns `Locked`, for an explicit lock, the background timer, the synchronous check on return, a lock over a delivery hold and a panic. Veiling twice is harmless, and an unlock clears the veil again.

  The notifications' appearance, the ring update and the service stop windows have not been seen on a device.
- **Amendment (security review of this change, Lows L1 to L7).**
  1. *An orphaned ring (L1).* A ring posted with `notify()` outlives its process. Android then starts the link again (START_STICKY) with a fresh `OwnedNotice`, while `DiscreetMode` trusted the owner marker alone. Two changes:
     - `CompanionService.onCreate` cancels `RING_NOTIFICATION_ID` before anything else, since a new instance never owns a ring.
     - `DiscreetNotice.withdraws` trusts the marker only together with `FLAG_FOREGROUND_SERVICE` or a living owner. A living owner is an `OwnedNotice` in this process that holds the id: a process-wide set filled by `claim()`/`posted()` and emptied by `ended()`. A new process starts with it empty, so any other marked notice is withdrawn. The ring claims its id before its `notify()`, so a snapshot taken in between never takes it for an orphan.
  2. *A ring whose notice is gone (L2).* `RingDiscreet.decide` now ends the ring when Android no longer lists it: swiped, tapped, removed by its own timeout first, a blocked channel, or a post not yet listed. Before, it did nothing in that case, and the ringtone could sound with nothing on screen. `cancelRing()` never posts and only stops the Mailbox ringtone source.
  3. *Near the end (L3).* With less than 2 s of the invitation left (`RingDiscreet.REPOST_MARGIN_MILLIS`), the ring ends instead of being re-posted. Android may remove it at its timeout before the re-post lands, which would make the re-post a fresh alert (heads-up, possibly the full-screen intent).
  4. *A refused re-post (L4).* CallService, DeliveryService and the link try once more on the next turn of the main loop, still ordered with their stop. If that fails too, the ordinary wording stays until the owner's next post. That wording names no one and no content ("Call in progress", "Keeping your messages safe", "Nook can ring while closed"), and Android does not let a foreground-service notice be withdrawn while its service runs. A refused ring re-post ends the ring (item 4 of the decision above).
  5. *A panic while storage opens (L5).* `StorageSession.unlock()` publishes `contentShown` as storage opens, and the unlock sweeps run after that. A panic in that window published `Locked` while content still counted as shown, because `hideLocked` veiled only from `Unlocked`. `open()` now veils before `storage.unlock()`, so only `showIfStillOpening` lifts the veil, and `hideLocked` veils from every state it hides (`Unlocked`, `Authenticating`, `Opening`). The sweeps (`sweepOnStart`, `sweepAfterUnlock`) use `withStorage`, which depends on the storage being open and not on the veil, so they still run. The veil does refuse new temporary files during the sweeps, and the sweeps create none.
  6. *Test fakes (L6).* The lock tests' fakes clear the veil on `lock()` only when storage was open, as `StorageSession.lockLocked` does. The sentence about the veil in item 5 of the decision is corrected accordingly.
  7. *Lock scope (L7).* `ringLock` no longer covers binder work other than the post itself. Reading `activeNotifications` and building the ring or link notification (pending intents, channel) run outside it. Under it, the owner only checks that it is the same ring (its generation), still shown in the ordinary form, then notifies. `promote()` and `onDestroy` on the main thread no longer wait for that work.

  JVM tests: the marker is trusted only with the service flag or a living owner, and an orphan is withdrawn; an `OwnedNotice` is held from `claim()` until `ended()`; `RingDiscreet.decide` over every combination, with a ring that is gone or within the margin ending; a panic while the unlock sweeps run publishes `Locked` with content already hidden; and the fakes' veil rule. Not verified on a device: the restart of the link after process death, and how Android reports a notice removed by its timeout.
