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
Status: Accepted (M0, 2026-12-21). Context: every dependency must be maintained, compatibly licensed, pinned and checksum-verified. Decision: versions are pinned in gradle/libs.versions.toml and every resolved artifact is pinned by SHA-256 in gradle/verification-metadata.xml (Gradle dependency verification, regenerated only deliberately with `--write-verification-metadata sha256`). Toolchain: Gradle 9.9.4 (wrapper distribution checksum pinned), Android Gradle Plugin 9.5.3 with built-in Kotlin, Kotlin 2.4.21, KSP 2.3.16, Detekt 1.23.8. Kotlin stays on 2.4.x because Hilt 2.61 cannot read Kotlin 2.5 metadata; revisit when Hilt supports it. Libraries: coroutines 1.11.0, Compose BOM 2026.12.00, activity 1.13.1, lifecycle 2.11.1, navigation 2.10.2, core-ktx 1.20.0, Hilt 2.61 with androidx.hilt 1.4.0, Room 2.8.5 with androidx.sqlite 2.7.1, SQLCipher for Android 4.22.0, Tink 1.24.0, BouncyCastle bcprov-jdk18on 1.87 (Argon2id only, see ADR-029), biometric 1.4.0, Media3 1.11.1, HiveMQ MQTT client 1.4.2, Stream WebRTC Android 1.3.10, ZXing core 3.6.0, CameraX 1.7.0, Coil 3.7.0. Test: JUnit 4.13.2, Kotest property 6.3.0, Turbine 1.2.1, Robolectric 4.18.1, AndroidX test runner 1.7.0 and ext-junit 1.3.0. Licenses as understood at selection time (Apache-2.0 for the AndroidX, Google, HiveMQ, Stream WebRTC, ZXing and Coil artifacts; MIT-style Bouncy Castle licence; BSD-style SQLCipher community edition) must be re-confirmed by a human against each artifact's published licence before release. The libsodium binding is not used (ADR-029). Consequences: a dependency change fails the build until verification metadata is regenerated and reviewed; checkForbiddenDependencies rejects tracking, Play Services and crash-reporting groups.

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

