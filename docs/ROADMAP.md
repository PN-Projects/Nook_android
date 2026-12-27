# ROADMAP — Milestones for Claude Code

Build in this order. Each milestone is independently verifiable, ends with a runnable app state, and has explicit acceptance criteria. Do not start a milestone until the previous one passes its gates. Use the /implement-milestone command with the milestone identifier.

## M0 — Foundation and Decisions

Deliverables: Gradle multi-module skeleton per ARCHITECTURE.md; convention plugins; version catalog; dependency verification; Detekt and Lint configuration with warnings as errors; Hilt wiring; error taxonomy and result type; logger; dispatcher provider; clock and random interfaces; design system tokens from UX_SPEC.md; build identity configuration; manifest hardened (no backup, no cleartext, minimal permissions, non-exported components); DECISIONS.md filled with confirmed library versions and the chosen default brokers and STUN servers.
Acceptance: app launches to an empty themed screen; all gates pass; a manifest test asserts hardening; the egress allowlist test harness exists (may have no traffic yet).

## M1 — Identity, Crypto, Storage, Lock

Deliverables: identity generation with Keystore wrapping; crypto wrappers with known-answer tests; encrypted database with entities from DATA_MODEL.md and migration test harness; attachment vault with streaming encryption; app lock with biometrics; secure flag policy; wipe.
Acceptance: restart persistence; stolen-file inspection shows no plaintext; wipe leaves no residue; lock engages on background; benchmark of the vault streaming path recorded.

## M2 — Protocol Core and Signaling

Deliverables: frame codec and validation for all signaling and pairing messages; fuzz and property tests; Signaling Transport interface; MQTT transport with multi-broker fan-out, de-duplication, health, circuit breaker; topic derivation and rotation; in-memory hub in core:testing.
Acceptance: two in-process peers exchange signed sealed signaling messages through the hub under chaos profiles; replay and forgery rejected; one hour fuzz clean.

## M3 — Pairing and Verification

Deliverables: invitation creation and parsing (QR and text), expiry and single-use; pair handshake; SAS derivation and screens; verified/unverified gating; identity-change blocking; revoke and re-pair.
Acceptance: two emulators pair using real public brokers (manual test) and via the hub (automated); mismatched SAS aborts; attack simulations pass.

## M4 — Peer Session and Calls

Deliverables: Peer Session Manager state machine; WebRTC wrapper; STUN and optional TURN configuration UI; session establishment with signed fingerprint binding; application handshake; data channels; audio and video tracks; reconnect and ICE restart; foreground service with correct types; call UI with cover, mute, flip, routing, low-data; diagnostics screen.
Acceptance: two phones on different networks call successfully with a direct path; network switch survives; relay path works with a configured TURN; MITM test rejects rewritten SDP; state machine tests complete.

## M4Q — Post-Quantum Calls (inserted 2026-12-23 at the owner's request)

Deliverables: hybrid X25519 + ML-KEM-768 session handshake (version 2, no downgrade); mandatory end-to-end AES-GCM frame encryption of all call audio and video under per-direction, per-call keys from that handshake; NIST ACVP known-answer tests for ML-KEM; call screen status "Post-quantum encrypted" (ADR-062).
Acceptance: both phones derive mirrored media keys in every call and fresh keys for each new call; a call that cannot install its frame keys never connects; tampering with the ML-KEM key or ciphertext fails the handshake; a v1 handshake is refused, never downgraded to; emulator E2E call passes with encryption active.

## M4A — Call Quality Engineering

Deliverables: everything in CALL_QUALITY.md sections 3 to 6: audio profiles, device processing allow-list, capability-based codec selection, video ladder and presets, connection probe, adaptation controller with hysteresis, handover without dropping, TLS relay fallback, thermal and battery adaptation, Quality Lab panel and connection test; automated chaos and objective-metric harness.
Acceptance: all targets in CALL_QUALITY.md section 1 met on the reference device matrix and recorded in docs/perf; adaptation never oscillates under the chaos matrix; audio remains intelligible at 20 percent loss.
Status (2026-12-23, ADR-063): the following are built and tested on emulators:
- adaptation, audio profiles and the video ladder with its presets;
- hardware codec ranking, handover restart, and heat and battery inputs;
- call locks;
- the Quality Lab and the stats-based connection test;
- the emulator chaos scenario.

Status (2026-12-25, ADR-123): also built and tested in JVM tests:
- the objective metric harness (`./gradlew :core:rtc:callQualityMetrics`: PSNR and SSIM of the ladder, segmental SNR and an E-model MOS under loss, the chaos matrix over the controller; docs/perf/call-quality-metrics.md);
- the per-device audio processing list (P1; it ships empty, so every phone uses the software path until lab results exist), shown in the Quality Lab;
- the ring light (P1);
- a chaos-matrix oscillation property test; it found and fixed video staying paused after an outage.

Still open:
- the device-matrix measurements, latency, soak and perceptual metrics (no physical phones yet);
- telling random loss from congestion (5 percent random loss sends video to 180p), pending two-phone measurement.

## M5 — Chat and Presence

Deliverables: chat channel protocol sealed with the Double Ratchet per ADR-020 and the history mirror write path (delivered only after the partner persisted the item); message state machine; outbox persistence; receipts, reactions, replies, typing; presence; neutral notifications; composer privacy flags; chat UI with paging.
Acceptance: 100 messages exchanged with correct states across process death and reconnect; offline queue delivers after reconnect; 500,000-message fixture paginates smoothly.
Status (2026-12-23, ADR-064, ADR-065):
- Chat runs over libsignal PQXDH with the Double Ratchet. It is carried by calls and by quiet sessions while both apps are open.
- 100 messages across process death and reconnect, and the offline queue, pass in the engine tests with two real ratchets.
- The 500,000-message fixture pages within bound on the emulator (docs/perf/chat-paging.md).
- A two-emulator chat run over the real brokers is in tools/e2e.

Still open:
- two physical phones;
- delivery while the partner's app is closed (the mailbox, M5B);
- chat pacing measured against CALL_QUALITY.md during a call.

## M5A — Shared Collections Sync Engine

Deliverables: core:shared per PROTOCOL.md section 12: operations, logical clock, register, add-wins set and ordered list types, summaries, batched sync with acknowledgments, tombstone collection, compaction, flood limits; typed collection helpers; in-process two-peer tests.
Acceptance: concurrent offline edits on both peers converge deterministically after reconnect across the chaos matrix; property tests prove convergence, idempotency and order independence; sync cost is proportional to missed operations.
Status (2026-12-23, ADR-066):
- core:shared syncs inside the chat ratchet, gated by Caps feature bit 16.
- Property tests pass:
  - 60 seeds of offline and live edits converge over cut sessions, busy channels and process death;
  - 300 causal histories converge in 6 interleavings each, with repeats;
  - sync sends exactly the missed operations.
- Hostile-partner tests and a mutation fuzzer cover the receive path. The security and protocol reviews' findings are fixed: rising clocks, superseded writes compacted, storage budget and partner quota, per-item cap, Ack window tracking, the restart handshake, and the rank check under a pairing reset.
- Restarts on one or both phones, crossing or not, converge and then go quiet (30 seeds); compaction does not rescan items waiting for an Ack.
- Two ChatEngines with real ratchets converge a shared list across offline edits and process death. A 600-item sync does not hold chat back, and a chat loop blocked for longer than a shared send waits never sends an operation twice.
- Storage tests pass on the emulator: migration 3 to 4 on the encrypted file, list order and the pairing wipe.

Still open:
- no feature uses it yet (lists, countdowns and the rest arrive with their milestones);
- restore of shared state is left to the restore milestone;
- two physical phones.

## M5B — Mailbox Ratchet and Companion Link

Deliverables: mailbox ratchet with skip window and replay rejection; mailbox message kinds; Companion Link foreground service with multi-broker low-power subscription, health reporting, battery cost display and vendor guidance; incoming-call ringing from the mailbox; neutral notifications.
Acceptance: a call invitation rings a closed app within 5 seconds on healthy broker connectivity; battery cost measured over 12 hours and reported; ratchet property tests pass; broker outages degrade gracefully.
Status (2026-12-23, ADR-067):
- The mailbox ratchet is seeded from the post-quantum hybrid session. It has per-day key trees, a skip window, replay and freshness rejection, and Ed25519 sender signatures. The receiving copy holds only the public key, so it can check messages but cannot forge them.
- Every frame is 377 bytes. Its topics rotate daily, and an older generation closes once a newer one opens.
- Property, known-answer (tools/vectors/mailbox_m5b.py) and fuzz tests pass. So do the engine tests for broker outages, floods, restarts and generation changes.
- The Companion Link is a foreground service, off by default. It subscribes on several brokers and reports their health in Settings. Its ring notification is neutral.
- A call invitation rings a closed Nook and carries the caller's wait. A Cancel stops the ring when the caller gives up, and glare (both calling at once) is resolved.
- Locked storage holds an invitation until the phone is unlocked. Losing trust in the partner wipes the mailbox state, and a failed wipe is retried.
- The security and protocol reviews passed; their findings are fixed or listed in ADR-067.
- Emulator E2E: a call with the link on seeds the mailbox; a closed Nook shows the incoming call; answering joins the call with post-quantum frame keys. The closed phone posted the incoming call 1.4 s (debug) and 1.3 s (release) after the caller's tap on public brokers (one run each: the post time, corrected for the emulators' clock offset; not a distribution).

Still open:
- battery cost over 12 hours on a real phone (emulators cannot measure it), and vendor-specific guidance checked on real devices;
- start at boot and after an update is done (ADR-083) but unverified on real phones;
- SmallChat short messages to a closed Nook are done (ADR-086) but unverified on real phones;
- Decline on the notification does not tell the caller, whose call ends at the invitation's deadline;
- no Cancel when the Hello's publish outcome is unknown (protocol review N1), and the clock-skew limits in ADR-067;
- two physical phones.

## M6 — Attachments and Vault

Deliverables: transfer channel with resume and hash verification; thumbnails; media capture and picker integrations; voice notes; view-once and disappearing; vault screens; secure delete; export with confirmation; pause-incoming-media.
Also deliver everything in INTIMATE_MEDIA_PROTECTION.md marked P0 (in-app capture, metadata stripping, vault-only storage, crypto-shredding, secure lock requirement, sensitive-by-default blur, send gating on verified sessions, startup sweeper) with its acceptance tests.
Acceptance: all acceptance tests in INTIMATE_MEDIA_PROTECTION.md section 7 that are automatable pass; 20 mixed attachments including a 500 MB video transfer with a forced disconnect resume correctly; view-once consumed once; no plaintext attachment files anywhere on disk.
Status (2026-12-23, ADR-068, ADR-069):
- Photos, videos, voice notes and files travel as offers inside the chat ratchet. The file follows over the transfer channel in chunks sealed with XChaCha20-Poly1305 under a per-file key. The receiver pulls, resumes from the first chunk it does not hold, and checks the SHA-256 before the file enters the vault.
- Nothing is written in plaintext to disk. Chunks are appended still sealed. While a partial file exists its key is kept sealed under the vault key. Temporary capture files are shredded at every lock and after every unlock.
- Nook's own camera and voice recorder are used; the system camera app never is. JPEG, PNG, WebP, GIF, MP4 and MOV metadata is stripped by allowlist.
- View-once is consumed as it opens and shredded on both phones. Disappearing messages follow the chat timer. Sender-chosen screenshot protection is honored, and is always on for view-once.
- The vault lists items blurred and asks for authentication within 5 minutes before opening one. Delete is crypto-shredding. Export is off by default and needs a warning plus authentication. "Cover and lock now" is on every unlocked screen.
- Send is gated on a verified partner. A once-only notice comes before the first media send. Gallery originals can be deleted after a send.
- Tests pass:
  - JVM: transfer, engine and stripper tests, including resume, pause and resume, lost Ack and Done, early Request, and view-once with a lost Done;
  - instrumented: storage tests on an emulator;
  - fuzz: the strippers and transfer codec.
- The security and protocol reviews passed after three rounds; their findings are fixed or listed in ADR-069.
- Emulator E2E, debug 79/79 and release 79/79:
  - Nook's camera takes a photo, and the partner's phone fetches nothing before the tap;
  - the photo arrives and opens in the in-memory viewer;
  - neither phone adds anything to the media index;
  - the debug build keeps no plaintext photo in its private files (the release build cannot be inspected);
  - the call screen exposes only its own controls.

Still open:
- the 500 MB transfer with a forced disconnect and the run of 20 mixed attachments (the resume is tested with 1.6 MB in JVM tests, and one photo end to end);
- disappearing timers count from write or arrival, not from the read;
- videos with tracks other than video and sound, and fragmented MP4, cannot be sent;
- deleting gallery originals depends on the device;
- the shake gesture (M10);
- two physical phones.

## M6A — Stickers and Sticker Packs

Deliverables: core:stickers conversion pipeline (static and animated, bounded memory, size fitting, cancellation); sticker editor (crop shapes, cut-out, outline, text, emoji, doodle; animated timeline with trim, speed, loop, boomerang); send-as-sticker and send-as-animated-sticker flows on the attachment preview; sticker tray; pack manager; received sticker save flow with duplicate detection; hash-first transfer; sensitive flag and locked packs; built-in starter packs; P1 items once P0 passes: video to sticker, text stickers, pack sharing, collaborative packs, background removal, sticker reactions.
Acceptance: all acceptance tests in STICKERS.md section 8; conversion memory does not grow with frame count; storage scan shows no stickers outside the vault.
Status (2026-12-23, ADR-070):
- `core:stickers` converts images and GIFs to static or animated WebP stickers. It works frame by frame, holds a bounded number of frames, fits the 512 by 512 size and byte limits, and can be cancelled. The animated WebP writer is Nook's own; decoding uses the platform decoders, with Nook's own bounded GIF decoder.
- The editor offers crop shapes, outline, words and emoji, and drawing. The tray has Recent, Favorites, search by tag and the packs. The pack manager creates, renames, reorders, locks and deletes packs, with undo.
- Sticker files live in the vault, keyed by content hash. A sticker message carries the hash; the file is pulled only when the receiver does not hold it, and it is checked against the hash.
- Received stickers can be saved to a pack, and duplicates are detected. Sensitive stickers and locked packs never show in Recent, search, notifications or caches; locked packs need authentication. Stickers cannot be made from protected or disappearing media.
- Six built-in starter packs (92 stickers, 30 animated) are drawn by code, so they need no third-party art.
- Tests pass:
  - JVM: the converter, WebP writer and GIF decoder (including bounds and fuzz), tags, and the sticker transfer engine (12 cases including lost Delivered, deletion mid-transfer and missing files);
  - instrumented: the sticker storage tests and the schema 6 migration on an emulator.
- The security and protocol reviews' findings are fixed or listed in ADR-070.
- Emulator E2E, debug 61/61 and release 61/61:
  - the starter packs install, and a starter sticker reaches the partner without a tap;
  - sending it again from Recent arrives too;
  - the partner saves it into a new pack;
  - a sticker made from words in the editor converts and arrives;
  - neither phone keeps a plaintext sticker, photo or GIF in its private files (debug) or adds anything to the media index.

Still open:
- conversion speed and memory are bounded by design but not measured on a low-end phone;
- video to sticker, background removal, pack sharing, collaborative packs and sticker reactions (P1);
- a failed sticker send is not shown in the chat;
- two physical phones.

## M6B — History Mirror, Partner-Assisted Restore, Backups

Deliverables: daily digests and repair; restore source and requester flows with biometric-gated invitation, mandatory SAS, scope choice, identity replacement and audit lines; newest-first paged restore with resumable attachments and shared collections; exclusions; buddy backup with recovery code; encrypted export and import and scheduled export to a chosen folder; disclosure screens.
Acceptance: all acceptance tests in HISTORY_AND_RESTORE.md section 8; restore time to first usable screen under 15 seconds on a healthy link.
Status, encrypted export and import (2026-12-25, ADR-082): built. Settings, Backup and archive saves a passphrase-locked archive (Argon2id, streaming AES-GCM, typed records) and brings one back in two passes (check everything, confirm, merge); imports live in a read-only Earlier history. JVM tests: independent known-answer vectors (argon2-cffi, `cryptography`), frozen record bytes, fuzzing, walker rules, and export to import end to end. Not yet: sticker library, shared collections and call log in the archive, scheduled export.
Status, buddy backup (2026-12-25, ADR-104): built, checked in JVM tests only. Settings, Backup and archive keeps an opt-in encrypted backup of non-secret settings and the private sticker library on the partner's phone: recovery code only (130 bits, shown once; it also gates the return of the blob through a return token, ADR-104 amendment), Argon2id and the archive's streaming AEAD, one 64 MiB cap, chat type 16 behind Caps bit 30 with the blob on the transfer channel, atomic hash-verified replace on the keeper, two-pass restore after re-pairing. JVM tests: blob and record known answers, wrong code, truncation and tampering, codec golden/property/refusal/fuzz, cap, keeper cannot decrypt, cut and corrupt transfers keep the old blob, no type 16 without bit 30. Not yet: drafts (none exist), vault items, saved places and Intimacy Mode preferences in the blob; emulator and real-phone runs.
Status, part 1 (2026-12-24, ADR-071): history mirror checks are built and tested on emulators.
- `core:history` compares both phones' message history over the chat ratchet (chat type 12, capability bit 19):
  - per-day digests are a count plus an XOR of item hashes;
  - differing ranges are split, then single days are listed page by page.
- Repair:
  - an own message missing on the partner in two checks running is sent again;
  - a message the partner holds becomes Delivered;
  - deletions are never undone.
- Coverage is bounded to the current pairing (a pairing epoch). Messages kept from before the schema 7 upgrade are compared but never repaired.
- Everything is bounded: inbox, pages, repairs, bytes sent, dirty marks.
- Tests pass:
  - JVM: the codec (property, refusal and fuzz cases) and the engine (24 cases including lost pages, floods, deletions, epochs and random loss);
  - instrumented: the history DAO and the schema 7 migration.
- Emulator E2E, debug 61/61 and release 61/61.

Status, part 2a (2026-12-24, ADR-072): partner-assisted restore of text messages is built and tested on emulators.
- A Verified partner makes a restore code (`NOOKR1:`) after a device credential prompt. The new phone joins with it, and both compare safety words. After the linger, one transaction blocks the old identity and keeps the history, the pairing time and the vault, with a permanent chat line.
- `core:history` `RestoreEngine` sends text messages newest first in acknowledged pages inside the chat ratchet (chat type 13, capability bit 20). The phones resume from a stored cursor, import idempotently, and finish or cancel with a Done or Cancel handshake.
- Shared collections are held on both phones until part 2c.
- After the security and protocol reviews (ADR-072 amendment):
  - chat counts restored messages as this pairing's;
  - the code's kind is bound into the handshake;
  - sessions, listening and the mailbox keyed to the lost phone end at the swap;
  - stalls are retried in rounds;
  - a Cancel is never lost.
- Tests:
  - the codec: golden, property, refusal and fuzz cases;
  - the handshake: a relabelled code fails;
  - the engine: 14 cases, including loss, a stall within a session, restarts, cancel while apart, stale state, an old-identity link and future items;
  - the pairing coordinator: 6 restore cases;
  - chat: deletions of restored messages in both directions;
  - the shared hold;
  - instrumented on SQLite: the restore DAO, the swap and the pairing rule.

Status, part 2b (2026-12-24, ADR-073): the restore of attachments and stickers is built and tested on emulators.
- On a session with capability bit 21, the restore pages also carry photo, video, voice note, file and sticker messages. Each item describes its file and, when the source holds it, carries a transfer key derived for that item alone from a sealed per-restore secret.
- The new phone fetches nothing until the person chooses, per item or all at once. Files come after live offers, newest first, and never during a call.
- The source serves restored files through a grant without touching its own rows, and shows it with "Stop". The grant ends on MediaDone, Cancel, Stop, 14 days after the swap, or an unpairing.
- Tests: the derived-key known answer, the codec (goldens, refusals, generators, fuzz), the engine (12 media cases), the transfer engine (7 restored-item cases), and the restore DAO on SQLite.

Status, part 2c (2026-12-25, ADR-103): the restore of shared collections, the scope choice and the security delay are built and tested in JVM tests only.
- On a session where both phones announce capability bit 29, after the messages the source sends every registered shared collection (restore types 8 to 11). The collections go as a snapshot of the compacted state with authorship turned round, in acknowledged, resumable pages. The shared hold ends on both phones only after the Done handshake, the source's only on the requester's word that its own ended (type 13); Cancel, failure, an older partner or a scope without collections keep it. Sealed letters keep their seal.
- The source chooses Everything, Chat only or its own scope (dates, photos and files, stickers, collections). The scope is stored with the cursor and announced to the new phone (type 12).
- An optional delay of 1, 4 or 24 hours runs from the swap, with a stored deadline, a notice without content and "Cancel restore".
- The call log is not restored: none exists beyond each phone's own diagnostics.
- Tests: the codec (goldens, property, refusals, fuzz), core:shared (randomized export and import, convergence after release, idempotent pages, the authorship transform), and core:history (8 cases: hold only after Done, Cancel, randomized interruption, an older partner, scope across a restart, the delay, a lost SharedDone).

Still open:
- the restore of sticker packs and the partner profile; buddy backup, scheduled export and the disclosure screens;
- emulator and device runs of part 2c;
- a "delete for both" whose notice was lost is not repaired by the checks (ADR-071, needs owner sign-off);
- two physical phones.

## M7 — Watch Together: Sync Mode

Deliverables: Media3 player module; file picker with persisted access; fingerprinting; watch negotiation flow; clock sync; transport commands; drift correction; buffering coordination; countdown; track and subtitle selection (embedded); player UI; audio mix and ducking; resume positions deferred to P1.
Acceptance: median drift under 150 ms and p95 under 400 ms across the chaos matrix in the harness and on two real phones; simultaneous commands converge; per-person track selection works.

Status (2026-12-24, ADR-075): Sync mode is built and tested in a deterministic two-phone simulation (skewed clocks, asymmetric delays, dropped commands, a drifting player, stalls, races, link loss) and on emulators. Not yet measured: the chaos matrix and two real phones. Deferred, as ADR-075 lists: ducking while the partner speaks (a movie volume slider is the mix for now), "match my partner's language", invitations by mailbox, and resume positions (P1).

## M8 — Watch Together: Stream Mode

Deliverables: Range Server on host; custom data source on guest; block cache with interval set; request prioritization and cancellation; pacing and bandwidth cap; spill file with ephemeral key; end-of-file-first access pattern support; link-too-slow detection and messaging; host revoke handling.
Acceptance: a 2-hour 1080p film streams across two networks with a forced 20-second drop and automatic recovery; seeking storms stay responsive; memory under target; call audio remains clear during streaming.

Status (2026-12-24, ADR-076): Stream mode is built and tested in JVM tests over an in-memory pipe (exact bytes, seek storms with bounded queues and cache, pacing, cancellation floods, link loss and timeouts, a replaced file, corruption) and on emulators. Not yet measured: the two-hour film across two networks, memory over two hours and call audio while streaming, which need two real phones. Not built: the spill file (memory-only by choice), rolling block checks and host-only control.

## M9 — Overlays and Couple Features

Deliverables: reactions tray and animations; on-screen text bubbles; partner camera bubble; haptics; rate limiting and flood tests; scrubber partner marker; polish of countdown and sync chips.
Acceptance: overlay flood test shows no frame drops beyond threshold; accessibility announcements work; reduce-motion honored.

Status (2026-12-25, ADR-090, ADR-113): reactions tray and animations, haptics, rate limiting and flood tests, and the scrubber's partner marker are built (ADR-090). On-screen text (overlay type 2, Caps bit 32) and the partner's camera bubble during a video call are built (ADR-113) and checked in JVM tests only (codec, limits, gating, the text board and the bubble's visibility rule); not yet on emulators or real phones, and the overlay flood test's frame-drop threshold is not measured on a phone.

## M9A — Together Basics

Deliverables: presence extensions with granular sharing controls; Two Skies hero; overlap finder; Can you talk ping; call me when free; shared countdowns; anniversaries and special dates; check-in cards; thinking-of-you pulse with haptic patterns; couple theme system, per-partner accents and the Us motif.
Acceptance: all P0 FR-LD items in these areas pass; DST and time zone change tests pass; sharing toggles verifiably stop the corresponding data from leaving the phone.

## M9B — Sealed Deliveries

Deliverables: scheduled reveal, open-when letters, anniversary surprises, voice alarm with exact alarm handling, sealed envelope UI and reveal animation, tamper-evidence checks.
Acceptance: items arrive while sealed, reveal at the right instant in the receiver's time zone, survive reboot and process death, detect clock rewind, and open correctly when the phone was offline at reveal time.

Status (2026-12-25, ADR-089): scheduled reveal for text letters is built. That covers the sealed envelope UI and reveal animation, rewind and forward-jump detection, and the reveal alarm with an inexact fallback (no exact-alarm permission). The acceptance cases pass in JVM tests with two in-memory phones; reboot is covered only as far as the boot receiver's code (not run on a device). Not built: open-when letters, anniversary surprises, the voice alarm and media letters.

## M9C — Shared Planner and Play

Deliverables: shared lists and templates; date planner with dual time zones and local reminders; journal and timeline; starred and pinned messages; daily question commit-reveal; decks; quick games; shared doodle board.
Acceptance: offline concurrent edits converge; commit-reveal proven not to leak the first answer; reminders fire on both phones.

Status (2026-12-25, ADR-095): the daily question with commit-reveal is built. A two-phone JVM test inspects every payload sent before the partner commits and finds neither the answer nor its nonce. The commit-reveal primitive, seeded orders and the deck schema are in core:games. Not built: lists, planner, journal, starred messages, other decks, quick games, doodle board.

Status (2026-12-25, ADR-115): the shared doodle board is built. Boards are shared collection type 0x0206, one per board in ten fixed places; each stroke is an item of at most 512 delta-encoded, quantized points and 2 KiB, simplified with Ramer–Douglas–Peucker at 4 units; at most 2,000 strokes per board. Undo removes this person's own last stroke, Clear (confirmed) removes all. Strokes are baked into a cached bitmap so drawing stays O(new strokes). Codec golden, property, refusal and fuzz tests, an RDP property test and a two-phone convergence test over random interleavings with duplicated and reordered delivery pass. Checked in JVM tests only; not on emulators or real phones.

Status (2026-12-25, ADR-108): starred and pinned messages are built. Pins are shared collection type 0x0203 (only the message identifier and pin time travel, at most 20 pins); stars stay on this phone (encrypted table, schema 10, at most 1,000). A convergence property test over random interleavings with duplicated and reordered delivery passes. Checked in JVM tests only; the instrumented migration test was not run.

Status (2026-12-25, ADR-120): more decks and quick games are built: "How well do you know me", "Two truths and a lie" and "On the same wavelength" over the game engine (kinds 3 to 5 of collection 0x0302), with two new bundled decks. JVM tests inspect every payload sent before the partner commits or guesses and find neither the nonce nor a reveal. Checked in JVM tests only.

Status (2026-12-25, ADR-110): the date planner (dual time zones, weekly recurrence, accept or suggest another time, "Find a time", local reminders on each phone that survive a reboot, the matching action when due) and the journal "Our story" (milestones with notes and vault photos by reference, paged, local suggestions) are built over shared collections 0x0204 and 0x0205. Convergence under random interleavings, the overlap finder, daylight-saving and zone changes, reminder re-arming and pagination are covered by JVM tests; that reminders fire on both phones is not yet verified on devices.

## M9D — Date Modes, Listen and View Together, Call Extras

Deliverables: Date Modes (Movie night, Sleep call and Private call as P0; Cook, Dinner, Study, Workout, Walk with me as P1); hold hands; touch canvas; listen together; photo viewing together; consented snapshot; stickers over video; call notes; home screen widgets with privacy-safe content.
Acceptance: Private call mode disables snapshots and hides notifications; consented snapshot never occurs without a fresh acceptance; listen together meets the Watch sync bounds.

Status (2026-12-27, ADR-114): call notes and the home screen countdown widget are built. A note is written during a Standard call (never Private or Sleep), kept in the encrypted database on this phone only (2,000 characters, the newest 200 notes, schema 11) and never sent; the chat's local "Call note" line opens it and Delete removes it. The widget shows the next countdown's title and days only while Nook is unlocked and discreet mode is off, the number only in discreet mode, the last number or "Nook" while locked, and reads nothing while locked. Checked in JVM tests only; the instrumented DAO and migration tests were compiled, not run, and the widget was not tried on a launcher.

Status (2026-12-27, ADR-119): hold hands, the consented snapshot and stickers over video are built on the call screen, over overlay types 3 and 4 behind Caps bit 35. A snapshot needs a fresh Accept on the other phone every time (a 30-second answer window, then a 3-second countdown), each phone takes only its own camera's still, both go to the vault only as protected attachments, and it is never offered in a Private or Sleep call, while covered or with the camera off. Stickers send only their identity and never sensitive or locked-pack ones; hold hands pings at most 2 Hz and stops at once on release. Checked in JVM tests only; not on emulators or real phones. Not built: the side-by-side composite, the touch canvas, listen together, photo viewing together.

Status (2026-12-27, ADR-118): listen together and photo viewing together are built on the Watch Together engine, behind Caps bit 34. A playlist of up to 50 local audio files plays track by track as watch sessions in Sync or Stream mode, with a compact player, the partner's playhead, previous and next from either phone, and background play through a Media3 MediaSession and a "Listening together" foreground-service notification; the two-phone simulation keeps the drift over whole playlists under the Watch sync bound as tested there: median under 150 ms and 95th percentile under 400 ms over every sample while both phones play the same track (recovery after a seek is not measured for playlists). Up to 30 photos both phones already hold open in a shared viewer whose swipe, zoom and pan are mirrored, with Follow or look on my own; view-once, protected and disappearing media are refused on both phones. Checked in JVM tests only; not on emulators or real phones.
Status (2026-12-25, ADR-096): Private and Sleep calls are built. In a Private call the secure flag is held and no Nook notifier posts (NotificationQuiet); notices already posted are not withdrawn, and a separate cover gesture is not built (Cover is one tap on every call screen). Checked in JVM tests only.

## M9E — Live Location and Safety

Deliverables: core:location with platform location APIs and adaptive sampling; location channel and mailbox path; share, request, once and extend and stop flows; persistent notification; daily re-confirmation; bundled coarse world map and radar fallback; optional imported regions; find each other; places and arrival alerts; safe walk; SOS; Companion Link integration.
Acceptance: all acceptance tests in LOCATION_SHARING.md section 13; no coordinates in logs or diagnostics; sharing ends exactly on time on both phones.

Status, part 1 (2026-12-25, ADR-106): live location on the live path is built, checked in JVM tests only. Built: core:location (platform location manager, adaptive sampling with low-battery reporting, jitter smoothing, the keyed Approximate and City grid), the location channel's four messages behind Caps bit 31, share (presets and custom up to 24 hours), extend, instant stop, precision mid-share, share once, request with accept or decline, the persistent notification of a location foreground service with one-tap Stop, banners on both phones, the Our space card and the Location screen's radar, persistence of the own share across process death, expiry on both phones, chat lines, and the pause and never-accept switches. Acceptance tests 1, 2, 3, 5, 7 and 8 pass in JVM tests. Not built: the mailbox path (acceptance test 4), shares over 24 hours and daily re-confirmation, extras, the bundled coarse map and imported regions, find each other, places, safe walk (acceptance test 6), SOS and Companion Link integration. Not verified on emulators or real phones.

Status, part 2 (2026-12-27, ADR-117): built and checked in JVM tests only. The mailbox path (Caps bit 33, mailbox kind 14 under the mailbox ratchet, one fixed frame size, adaptive low rate with fixed coarse rates and a daily allowance, the latest update retained on brokers with an expiry at the share's end and cleared at every end, "Last seen" on the receiver through the Companion Link, behind the off-by-default switch "Keep updating when not connected"); shares up to 7 days with the 12-hour reminder in the notification and a daily confirmation through the verified notification, kept on the boot clock in the ledger across restarts; and Find each other (consent from both, Exact for at most 15 minutes over the live path, direction, distance and a warmer or colder haptic that honours reduce motion, ending for both on either Stop). Acceptance test 4 now passes in JVM tests. Not built: extras, the bundled coarse map and imported regions, places, safe walk (acceptance test 6), SOS, trip logging and "Until I stop". Not verified on emulators or real phones, nor against the real public brokers' retained messages.

## M9F — Fun Activities and Game Engine

Deliverables: core:games with registry, reducers, move log, commit-reveal; deck schema and loaders; P0 games and decks; P1 games, virtual dates library, challenges and suggestions.
Acceptance: determinism and divergence-repair tests pass; offline play converges; commit-reveal cheating detected.

Status (2026-12-25, ADR-099): core:games (registry, pure reducers, replayed move log, state hashes, commit-reveal) with tic-tac-toe and "Would you rather".

Status (2026-12-25, ADR-120): FR-FUN-4 is complete with "How well do you know me" and "Two truths and a lie", plus "On the same wavelength" and two new decks. Property tests show any delivery order with duplicates gives the same state; two phones playing apart converge; a reveal that does not open its commitment is refused on both phones and stops the game; move logs are bounded. Not built: the other FR-FUN-5 games, P1 games, virtual dates, challenges and suggestions. Checked in JVM tests only.

## M9G — Intimacy Mode

Deliverables: feature:intimacy with separate navigation graph, key tier and store; enable and disable flows; mutual enablement; consent tools, pause and stop; boundaries map; heat levels; Spark, invitations, notes; custom cards and deck import; Intimacy Call Mode; intimacy gallery and identity-protection tools; P1 games and guided experiences; isolation tests.
Acceptance: all acceptance tests in INTIMACY_MODE.md section 6.
Status, part 1 (2026-12-27, ADR-109): built, checked in JVM tests only. feature:intimacy ("Just us") with its own key tier (Keystore-wrapped Intimacy key needing fresh authentication) and sealed store; enable from Settings with adult confirmation and a fresh credential, disable with crypto-shredding; mutual enablement over a pair key (nothing opens until both shared; either ends it at once on both phones); its own page stack and lock prompt from a small Our space tile, secure flag always on, locked by leaving, the app lock, Cover and the panic lock; Pause and Stop on per-person stances; heat levels; the boundaries map by private set intersection with tamper detection; sparks, notes and invitations; 48 bundled non-graphic question cards. Acceptance tests 1 to 6 of section 6 are covered by JVM tests as far as part 1 reaches; 7 (Intimacy Call Mode) and 8 (restore under the intimacy key) are not built. Not yet: Intimacy Call Mode, gallery and identity-protection tools, custom cards and deck import, safe word, check-ins and aftercare, P1 games and guided experiences, devices.
Status, part 2 (2026-12-27, ADR-121): built, checked in JVM tests only. Intimacy Call Mode: a Call activity both join before a Private call starts on both phones, a consent bar over the call screen (Pause turns both cameras off and hides both pictures, Stop ends the call, lights low, End and lock), no notification and no call record. The Just us gallery under the Intimacy key tier only, photos sent sealed in pieces and removed once stored, hold to view, metadata stripped on both phones, on-device face hiding with Android's platform detector and a blur and cover brush, crypto-shred delete. The couple's own cards sealed under the pair key, sessions of them, and a bounded, total TSV deck import that refuses decks marked graphic. Acceptance test 7 of section 6 is covered by JVM tests for the consent and call rules (not the call screen on a device). Not yet: safe word, check-ins and aftercare, slow burn, P1 games and guided experiences, the wellbeing library, videos in the gallery, encrypted deck files, view-once and timer defaults in the gallery, devices, restore of intimacy items.

## M10 — Hardening and P1 Features

Deliverables: optional per-frame media encryption layer with measured CPU cost; padding to size buckets; evaluation of hybrid post-quantum key agreement (ADR-027); external security review preparation; encrypted backup and restore; manual signaling fallback; subtitle files; resume positions; edit and delete-for-both; picture-in-picture; discreet mode; panic lock; screenshot and recording detection; hold-to-view; environment integrity warnings; guarded export; optional remote wipe request; optional wake-up nudge; battery and OEM guidance screens; soak tests; performance documentation.
Acceptance: full security checklist ticked; soak test clean; battery report recorded.
Status (2026-12-27, ADR-116): the manual signaling fallback is built: "Connect by hand" swaps the Offer and Answer as codes (turning QR parts or text) when no broker can be reached, through the same signed, sealed and checked envelope as the brokers. Checked in JVM tests only.
Status (2026-12-25, ADR-098): the panic lock (press and hold the Lock tab, shake when enabled, the "Lock Nook" Quick Settings tile) and discreet mode (neutral "New activity" notifications hidden on the lock screen, recents preview hidden) are built. The discreet launcher alias is not built. Checked in JVM tests only.
Status (2026-12-25, ADR-112): the discreet launcher alias is built as "Plain app icon" in Settings, Quick lock and discretion: a neutral label ("Corner", nook.discreetLabel) and an original plain icon that imitate no other app, switched between two activity aliases without ever leaving no launcher entry. The About section in Settings shows the running copy's signing certificate. Checked in JVM tests only; launcher behaviour on real phones is not verified.

## M11 — Release

Deliverables: signed release build with ABI splits and R8; SBOM; dependency allow-list verification; release report with PRD acceptance run on two real phones; installation guide for the partner including signature fingerprint check.
Acceptance: every item in PRD section 13 passes and the report is saved in /docs/release-reports.

Status (2026-12-25, ADR-112): built without phones: ABI split APKs (arm64-v8a, armeabi-v7a, x86_64) next to the universal APK, each signed and checked against the pinned certificate by the release job; R8, resource shrinking and not-debuggable enforced on the release build type; a CycloneDX SBOM of the release runtime classpath built on every pull request and attached to each release; the dependency allow-list checked by the build and against the SBOM; docs/INSTALL.md for the partner (SHA256SUMS, apksigner and the in-app fingerprint); docs/release-reports/TEMPLATE.md for the acceptance run. Not done: the PRD section 13 run on two real phones, so M11's acceptance is still open.

## Cross-Milestone Rules

- Each milestone ends with an updated CHANGELOG entry and any DECISIONS entries.
- Never reduce the security posture to unblock a feature; raise it in DECISIONS.md first.
- Keep the app runnable on the main branch at the end of every milestone.
