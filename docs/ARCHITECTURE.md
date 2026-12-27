# ARCHITECTURE — Nook

This document describes how the app is built. It is written as natural-language instructions for an AI coding agent. Follow it literally; if reality contradicts it, write an Architecture Decision Record in DECISIONS.md before deviating.

## 1. Shape of the System

There are only two runtime parties: **Phone A** and **Phone B**, running the same app. Everything else is an interchangeable public helper that only ever sees encrypted bytes or network addresses.

Helpers, from most to least important:

1. **STUN servers** (public). Tell each phone its public address. Learns the phone's IP address.
2. **Rendezvous brokers** (public MQTT over TLS, several used in parallel). Carry the encrypted, signed signaling messages that let the phones find each other. Cannot read them, cannot forge them. Learn IP addresses and an opaque topic name.
3. **TURN relay** (optional, configured by the couple). Relays encrypted media when a direct path is impossible. Cannot read content.
4. **Wake-up relay** (optional, P1). Delivers a content-free "please open the app" nudge.

All four are abstracted behind interfaces so that any one can be replaced without touching feature code.

## 2. Technology Choices (summary; rationale in DECISIONS.md)

| Concern | Choice |
|---------|--------|
| Language | Kotlin, coroutines and Flow, structured concurrency |
| UI | Jetpack Compose with Material 3 as a base, fully custom design system, unidirectional data flow |
| Dependency injection | Hilt |
| Real-time transport | WebRTC native library (a maintained Android build such as the Stream or webrtc-sdk distributions; pin one, record it in DECISIONS.md) |
| Media playback | AndroidX Media3 ExoPlayer with a custom data source |
| Signaling | MQTT 5 over TLS using a maintained client library (HiveMQ MQTT client), behind a Signaling Transport interface |
| Crypto | Google Tink for Ed25519, X25519, HKDF, XChaCha20-Poly1305, streaming AEAD and Keystore-wrapped keysets; BouncyCastle for Argon2id passphrase derivation and ML-KEM-768 (ADR-062); JDK SHA-256 and HMAC (ADR-029); libwebrtc's FrameCryptor for per-frame AES-GCM call media encryption (ADR-062) |
| Database | Room on top of SQLCipher |
| Attachment files | Tink streaming AEAD per file with a per-file key stored in the encrypted database |
| QR | CameraX plus ZXing core, fully offline, no Play Services |
| Image loading | Coil with a custom fetcher that reads from the vault |
| Logging | A thin logger that is silent in release builds and never prints secrets, message bodies, or full IP addresses |
| Build | Gradle Kotlin DSL, version catalog, convention plugins, ABI splits, R8 minification, dependency verification |

Forbidden: Firebase, Google Analytics, Crashlytics, any ad or attribution SDK, any library that phones home, Play Services dependencies, cleartext traffic.

## 3. Module Layout

A multi-module Gradle project enforces boundaries. Arrows show allowed dependency directions only. Features never depend on each other; they communicate through domain interfaces in the core modules.

- **app** — application class, navigation graph, dependency graph assembly, foreground service declarations, manifest, build identity (application id, label, icon alias).
- **core:common** — error taxonomy, result type, dispatcher provider, clock abstraction, ID generation, bounded collections (LRU cache, ring buffer, interval set), logger interface.
- **core:crypto** — identity, key agreement, session cipher, SAS derivation, passphrase KDF, secure random, key wrapping with the Keystore. No Android UI dependencies.
- **core:storage** — encrypted database, DAOs, attachment vault, settings store, outbox, migrations.
- **core:protocol** — message envelope definitions, binary framing, versioning, codec, validation, fuzz-safe parsing. Pure Kotlin so it is fast to unit test.
- **core:signaling** — Signaling Transport interface, MQTT transport, manual QR/text transport, multi-broker fan-out and de-duplication, topic derivation, rate limits.
- **core:rtc** — Peer Session manager (state machine), PeerConnection wrapper, data channel multiplexer, media track control, stats collection, ICE configuration and restart logic.
- **core:media** — Media3 integration, custom range data source, track inspection, fingerprinting, subtitle handling, audio routing and ducking (Watch Together). Since M6 also the attachment media pipeline (ADR-068, ADR-069): metadata stripping, import from the photo picker and documents into the vault, in-app capture with CameraX and the voice recorder, in-memory viewing and MediaDataSource playback of vault files, and the vault library (paged queries, crypto-shredding delete, export through the stripper).
- **core:designsystem** — theme, tokens, typography, reusable composables, haptics, motion specs.
- **core:testing** — fakes: in-memory signaling hub, loopback peer link, deterministic clock, fake keystore, test vectors.
- **core:shared** — shared collections sync engine (operations, logical clock, conflict rules, summaries, compaction) built on core:protocol and core:storage; every collaborative feature is a thin typed layer over it.
- **core:stickers** — sticker conversion pipeline (decode, transform, animated encode, size fitting), format validation, hash identity, animation budget manager; no UI.
- **core:assets** — generated icon, illustration, sound and haptic resources and the starter packs (output of the asset pipeline).
- **feature:stickers** (tray, editor, pack manager), **feature:together** (Two Skies, clocks, status, pulse, hold hands, touch canvas, date modes), **feature:planner** (countdowns and special dates (ADR-088), lists, date calendar, journal, timeline, boards), **feature:sealed** (sealed deliveries, voice alarm), **feature:play** (decks, daily question, games).
- **core:ratchet** — the chat ratchet over libsignal (PQXDH with ML-KEM-1024, Double Ratchet with the sparse post-quantum ratchet; ADR-064) behind `ChatRatchet` and a `RatchetRecords` store, and the mailbox ratchet (`MailboxRatchet`, ADR-067). feature:chat's engine is the single writer that calls it inside its database transactions; the chat pipe is core:rtc's `ChatTransport` over a quiet session or a call (ADR-065).
- **core:location** — platform location manager wrapper, adaptive sampling, precision fuzzing, geofences, offline map data access; no UI.
- **core:history** — history mirror, daily digests, repair, restore source and requester state machines, buddy backup, encrypted export and import.
- **core:games** — game registry, reducer contract, move log on top of core:shared, commit-reveal primitive, deck schema and loaders.
- **core:update** — in-app updates for official builds (ADR-057): update manifest parser, the HTTPS fetcher restricted to GitHub release hosts, APK verification (size, SHA-256, package, version, signer), the PackageInstaller session and the update state machine. Depends on core:common only; the app wires it and draws its card.
- **feature:location** (share, request, find each other, safe walk, SOS, places), **feature:restore** (restore and backup screens), **feature:play** (expanded to the full Play hub), **feature:intimacy** (separate section with its own navigation graph, lock and key tier), **feature:qualitylab** (call diagnostics).
- **Companion Link service** (feature:call `CompanionService`, next to CallService; ADR-067): a foreground service owning the low-power mailbox subscription; it never owns the PeerConnection, only hands call invitations to the room connection in-process (`CallCoordinator.ringFromMailbox`) and Waiting alerts to the chat notification (ADR-083), and keeps SmallChat short messages in core:signaling `EarlyInbox` (sealed to a key the background cannot use, bound to the pairing, shredded with the mailbox's receiving tier), which the chat engine moves into the encrypted database after the next unlock (ADR-086). It restarts after a reboot, an update, or the system ending it, as far as Android allows: a sticky restart the system refuses, or a vendor battery manager, leaves it stopped until Nook is next opened (not verified on real phones); `CallRinger` rings the phone for both the room connection's ringing call and a closed Nook's invitation. The mailbox engine itself (`Mailbox`) is in core:signaling over the mailbox ratchet in core:ratchet, which also derives the mailbox topics; core:rtc hands out confirmed sessions' mailbox seeds, placed calls' nonces and cancelled invitations through callbacks.
- **Delivery hold** (core:common `DeliveryHold`, app `DeliveryService`; ADR-084): leaving Nook with a message or file still moving keeps storage open behind the lock screen, with content flows veiled (`StorageSession.contentShown`), and an already wished-for linked session up (a call still ends), for at most two minutes, in a dataSync foreground service with a bounded wake lock. The chat feature binds the probe (`DeliveryProbe`); the app lock starts holds and ends them on Lock now or return; the screen-off receiver ends one the service has not confirmed, and none starts with the screen off; the room connection reads the hold as Nook leaves and follows its end to let go of the session, and rings no call behind the lock screen; the service confirms the hold, ends it when Android refuses or no wake lock can be held, and stays awake until storage closes.
- **feature:onboarding**, **feature:pairing**, **feature:room**, **feature:call**, **feature:chat**, **feature:vault**, **feature:watch**, **feature:settings**, **feature:lock** — screens, view models, and use cases for each area.

Dependency rule summary: feature depends on core modules only; core:rtc depends on core:crypto, core:protocol, core:signaling, core:common; core:media depends on core:rtc through interfaces defined in core:protocol or core:common; app depends on everything.

## 4. Layering Inside Features

Each feature uses three layers.

1. **Presentation:** Compose screens plus a view model exposing one immutable UI state flow and a single channel of one-shot effects. Events flow in as intents. No business logic.
2. **Domain:** use cases with a single public operation each, pure Kotlin where possible, returning typed results, never throwing across the boundary.
3. **Data:** repositories that coordinate storage and the peer session. Repositories hide whether data came from disk or the wire.

## 5. The Peer Session (heart of the system)

A single long-lived **Peer Session Manager** owns the only PeerConnection. It is a finite state machine with explicit states: Idle, Preparing, Signaling, Connecting, Connected, Degraded, Reconnecting, Closing, Failed. Every transition is logged (without sensitive data) and unit tested. It is hosted in a foreground service so it survives the app being backgrounded, and it exposes read-only flows to features.

Responsibilities:

- Build the ICE configuration from the settings (STUN list, optional TURN).
- Run the offer/answer exchange via the Signaling Transport, with signature and fingerprint binding (see PROTOCOL.md).
- Create the data channels (control, chat, transfer, stream, overlay) and the media tracks.
- Detect network change and perform ICE restart with back-off and jitter (handover restarts are paced by a spacing guard instead; PROTOCOL.md section 4 and ADR-063).
- Collect statistics every second into a small ring buffer for the quality indicator and the adaptive logic.
- Provide a "glare" resolution rule when both phones press Connect at the same moment: the phone whose identity key sorts lower becomes the offerer.
- Enforce that only the verified partner identity may establish a session.

### 5.0 Connectivity Ladder

Finding each other and reaching each other are separate rungs:

1. **Signaling** (finding each other): the public brokers in parallel (PROTOCOL.md section 2). When none can be reached for 20 seconds, the screen says "Can't reach the meeting point" and offers **Connect by hand** (ADR-116): the two phones swap their Offer and Answer as codes, shown as QR codes for Nook's own scanner or copied through any messenger. A code is the same signed and sealed envelope a broker would carry, checked by the same opener, so nothing about trust changes; only the transport does. Candidates are gathered first and folded into the description, since nothing can trickle.
2. **Path** (reaching each other): direct on the local network, IPv6 or IPv4 through public STUN, then the optional user-configured TURN relay (PRD FR-CONN-3). A call connected by hand uses the same ladder; it cannot restart ICE without a broker, so a call by hand that loses its path ends after the reconnect budget.

### 5.1 Data Channel Plan

| Channel | Reliability | Purpose |
|---------|-------------|---------|
| control | reliable, ordered | Session handshake extras, presence, clock sync, watch transport commands, settings negotiation |
| chat | reliable, ordered | Message envelopes, receipts, reactions, typing |
| transfer | reliable, ordered per transfer, flow-controlled | Attachment chunks, resumable |
| stream | reliable, unordered with chunk identifiers | Range requests and responses for Stream mode |
| overlay | unreliable with lifetime limit | Floating reactions and on-screen text during playback (lossy is acceptable) |
| location | ordered, no retransmissions, latest wins | Live location updates |
| history | reliable, ordered, flow-controlled | Digest exchange, repair, restore pages, buddy backup |

As built (ADR-071, ADR-072): history checks and restore pages do not use a history channel. They ride the chat channel inside the chat ratchet (chat types 12 and 13), so they inherit its authentication and post-quantum protection. Restore keeps at most 4 pages of 9,000 bytes in flight, and chat's own messages interleave with them in the chat actor. Restore sends no pages while a call is active, so it never competes with call audio (ADR-072 consequences, rule 16).

Note: all data channels share one underlying transport association and congestion controller, so channels do not add throughput; they exist for separation of concerns and head-of-line isolation. The transfer and stream channels must obey back-pressure through the buffered-amount low threshold so they cannot starve control and chat messages. Control and chat have strict priority by never being queued behind bulk data.

### 5.2 Media Tracks

One audio track (microphone) and one video track (camera). Movie audio is never sent as an RTP track in Stream mode; it travels as file bytes and is decoded by the guest's player. Echo of movie audio into the microphone is the user's physical concern and is mitigated with echo cancellation plus a headphone hint.

## 6. Watch Together Architecture

### 6.1 Roles

Either phone can be **Host** (owns the file) in Stream mode. In Sync mode both phones are peers with local files; the proposer leads the timeline and the other phone follows it (ADR-075). The watch session is a state machine independent of the transport (core:media `WatchSession`): Idle, Inviting, Invited, Preparing, Countdown, Playing, Paused, Waiting (my buffering, partner buffering, connection), Ended.

### 6.2 Stream Mode: Range Requests over the Data Channel

- The host registers the chosen file URI with a Range Server component that can read any byte range of the file using an efficient random-access file channel, with a small read-ahead.
- The guest's ExoPlayer is configured with a custom data source that translates each read into one or more range requests on the stream channel.
- The data source has a read-ahead window and an interval set of already-received ranges so duplicate requests are suppressed in logarithmic time per operation.
- Received bytes land in a bounded in-memory LRU block cache (default 64 MiB, block size 256 KiB) backed by an optional encrypted spill file with an ephemeral key. All of it is destroyed when the session ends.
- Request pacing is driven by the player's buffer level: aim for 30 to 60 seconds ahead, cap the in-flight bytes, and throttle so that call audio quality is not damaged.
- Because the guest receives the original bytes, container features (multiple audio tracks, embedded subtitles, chapters) work exactly as in a local file, and each person picks tracks independently.
- If sustained throughput is lower than the file's average bitrate, the guest sees a clear banner explaining that this film is too heavy for the current link and suggesting Sync mode or lower-bitrate versions. Real-time transcoding is out of scope for v1 (see DECISIONS.md, ADR-006).
- As built (M8, ADR-076): the stream channel is opened ordered (the replay window would refuse deep reordering); the host paces at twice the film's average bitrate and caps the call's video at step 4 while serving; during a call the stream follows the call's bulk budget, a background flow that yields when the call's round trip shows queuing (LEDBAT, RFC 6817), and in a quiet session the same rule with a Quiet profile fed by the ICE candidate pair's round trip (ADR-080); the guest's cache is memory only (no spill file is built), at most 16 MiB with the player's buffer bounded at 32 MiB, zeroed when the session ends. The guest asks for fixed 256 KiB blocks, so a block is cached whole or not at all; that replaces the interval set above with O(1) bookkeeping per block.

### 6.3 Sync Protocol

- Clock alignment: the two phones exchange a burst of timestamped pings over the control channel and select the sample with the lowest round-trip time to estimate the offset between their monotonic clocks (never wall time), repeated every 30 seconds.
- Every transport command carries a Lamport sequence number, a target media position and a target instant on the sender's monotonic clock; the receiver maps the instant to its own clock and schedules the action for it (PROTOCOL.md section 5.1).
- Steady-state drift correction: if the local player differs from the expected position by 40 to 300 ms, apply a tiny playback speed adjustment (a few percent) until aligned; beyond 300 ms, seek, aiming ahead by the seek latency this phone has measured, with a cooldown that doubles while seeks keep recurring; the buffering a seek causes is not a stall for its first 3 seconds (ADR-079).
- Conflict rule for simultaneous commands from both phones: the command with the higher (sequence, role) tuple wins, the leader winning an equal sequence; both phones apply the same rule, so they converge on one winner within one round trip.
- Resume (ADR-105): the leader may start the first Play at a remembered position instead of 0; positions are kept per phone in the encrypted database under keyed names (feature:watch `WatchResume`, at most 50). A person's own subtitle file is parsed by feature:watch's bounded `SubtitleParser` and drawn as a Compose layer over the video; the player itself still reads only the film.

### 6.4 Overlays

Reactions and on-screen text are tiny envelopes on the overlay channel, rendered by a Compose layer positioned above the player surface. Incoming overlay events pass through a rate limiter and a bounded ring buffer so a flood can never exhaust memory or frame time.

As built for reactions (M9, ADR-090): core:protocol `OverlayCodec` defines the wire; core:rtc's `OverlayTransport` (the session's overlay channel) feeds one app-wide `LiveReactions` (sender and receiver token buckets, staleness, a malformed-message latch), provided by feature:call's module and injected into both the call and the player, so neither feature imports the other; core:designsystem's `ReactionTray`, `FloatingReactions` and the bounded `ReactionStage` (12 on screen, oldest dropped) render them on either screen.

## 7. Storage Architecture

- One encrypted database. Key material: a random database key wrapped by an Android Keystore key. When the app lock is set to "require biometric to unlock keys", the wrapping key requires user authentication.
- Attachments are individual encrypted files in the app's private directory. File names are random identifiers; metadata lives in the database.
- Attachment transfers (M6, ADR-068): the offer is a chat message inside the ratchet; feature:chat's TransferEngine pulls chunks over the transfer channel (receiver-driven, a window of 64 chunks), keeps them sealed in a partial file in the private no-backup directory, and decrypts them into the vault with a hash check at the end. Recordings and temporary files live only in the private temporary directory and are shredded after use and at every start.
- Large result sets use keyset pagination on indexed columns so every page costs time proportional to page size, not history size.
- Writes go through a single-writer coroutine dispatcher per aggregate to avoid contention and to guarantee ordering of message state transitions.
- Migrations are tested from every earlier schema version.

## 8. Error Handling Architecture

- A closed error taxonomy lives in core:common with these top-level families: Network, Signaling, Crypto, Storage, Protocol, Peer, Media, Permission, Platform.
- Every module boundary returns a typed result, never an unchecked exception. Exceptions are caught at the lowest layer that understands them, wrapped into the taxonomy with a stable code and an optional cause, and propagated as values.
- A central **Error Presenter** maps error codes to user-facing copy and to a recommended action (retry, open settings, re-verify, contact partner). View models never craft error strings.
- A global uncaught-exception handler writes a redacted local crash record to the encrypted store and shows a "Something went wrong, your data is safe" screen on next launch with an option to export the redacted record. Nothing is ever uploaded.
- Retries use exponential back-off with full jitter, an upper cap, and cancellation awareness. Circuit breakers disable a failing broker for a cool-down period.
- Cancellation exceptions are never swallowed.

## 9. Concurrency and Scalability Rules

- No work on the main thread except rendering. Disk and crypto on I/O or default dispatchers as appropriate.
- Every queue, cache and buffer has a configured maximum size and a documented eviction or back-pressure policy.
- Hot paths have stated algorithmic complexity in ENGINEERING_STANDARDS.md; a change that worsens one needs an ADR.
- Flows exposed to UI are conflated or debounced where updates are high frequency (stats, buffer level, drift).

## 10. Android Platform Integration

- **Foreground service:** one service hosts the Peer Session. Its declared types depend on what is active (microphone, camera, media playback, connected device is not used). Types must be requested at the correct moment to satisfy the platform restrictions on starting camera and microphone services from the background.
- **File access:** use the system document picker with persisted read permission on the chosen URI. Do not request broad storage permissions. Handle URI permission loss gracefully.
- **Audio:** manage audio focus and routing explicitly; set communication mode during calls; honor Bluetooth headsets.
- **Notifications:** one low-importance ongoing notification for each foreground service with neutral text (calls, the Companion Link, a delivery hold); optional neutral message notifications; with Nook closed, a high-importance, itself silent "Incoming call" channel whose ringtone and vibration `CallRinger` plays (ADR-083). `CallRinger` is the one piece of mutable state the room connection and the Companion Link share, behind a locked interface.
- **Lifecycle:** tolerate process death at any moment; the Peer Session reconstructs from persisted state, and queued outbound items survive.
- **Doze and battery:** document and detect aggressive OEM battery managers and guide the user to whitelist the app when connections drop in the background.

## 11. Build Identity

Application id, display name, launcher icon and the discreet-mode alias are driven from a single build configuration so the product can be renamed without touching code. Official releases are built, verified and signed by CI with a key held in the `release` environment's secrets and an offline backup (ADR-056); local builds use a separate local key. The APK signature fingerprint is shown in Settings so partners can confirm they installed the same build.

## 12. Observability Without Telemetry

A local-only **Diagnostics screen** shows connection state history, ICE candidate types in use (host, server reflexive, relay) with addresses redacted, round-trip time, bitrate, loss, frame rate, sync drift, and broker health. A "copy redacted diagnostics" action lets the couple share it with each other if debugging a connection problem.


## 13. Additions for Location, History, Quality and Intimacy

- **Two services, one owner each:** the Peer Session service owns calls and data channels; the Companion Link service owns the mailbox subscription; the Location service owns sampling. They communicate through typed in-process interfaces and never share mutable state.
- **Quality control loop:** core:rtc exposes a statistics stream and an adaptation controller; the controller applies the policies in CALL_QUALITY.md through a small set of typed knobs (audio profile, video step, codec, preset). No feature touches encoder settings directly.
- **History mirror:** the message and attachment write path calls a single "persist both sides" use case; Delivered state is set only after the partner's persistence acknowledgment.
- **Intimacy isolation:** feature:intimacy depends only on core modules, owns its own database and file area under a separate key, and exposes no data to other features; other features cannot query it by construction (separate DAO set, separate dependency injection scope created only when unlocked).
- **Offline maps:** the map renderer reads bundled and imported map files through a small repository; no network client is linked into the map module.
