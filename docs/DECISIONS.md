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
- Around midnight a phone briefly holds two connections per broker (three while pairing); bounded by the fan-out's limit of 4 subscriptions.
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
- **Logging:** the "io.netty" java.util.logging logger is switched off. HiveMQ logs through SLF4J, which the app does not ship. RxJava's undeliverable errors are counted, never logged.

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
- **Freshness:** the timestamp must be within the same window as signaling. The counter goes through a replay window of 32, recorded only after the AEAD verifies, so injected junk cannot poison it. A replayed PairAbort is rejected.
- **Type sealed, fixed size:** header byte 2 is the constant frame kind 16, the message type is the first plaintext byte, and every frame has the same size. A broker cannot tell the message types apart.
- **PairAbort:** a new type, so a SAS mismatch or cancellation on one phone shows the security warning on both, as the spec requires.

Consequences: M3 implements the handshake over these layouts without changing the wire format. The pairing counter is in the clear, unlike signaling's, which is acceptable only because M3 creates one PairingCipher per invitation and never reuses it, and the pair topic already links that invitation's frames; M3 must keep it that way. A layout change would need a new minor version. KnownAnswerTest opens a pairing frame built by the independent Python implementation.
