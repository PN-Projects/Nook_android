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
Status: Pending (resolve in M0). Task: choose exact versions for WebRTC build, Media3, MQTT client, SQLCipher, Tink, libsodium binding, Compose BOM, Hilt, Room; verify each is maintained, licensed compatibly, and builds reproducibly; record checksums in the dependency verification file.

## ADR-012 — Default public endpoints
Status: Pending (resolve in M0). Task: select at least three public STUN servers and at least three public MQTT brokers that support TLS, verify availability and terms of use at build time, record them and provide a Settings override.

## ADR-013 — Consider raising minimum API to 28
Status: Proposed (decide in M0 after confirming both phones run Android 9 or newer). Context: native animated WebP and GIF decoding, StrongBox support and simpler foreground service behavior start at or near API 28; Android 8 usage is negligible. Decision if accepted: minimum API 28. Otherwise ship a software decoder for older devices.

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
