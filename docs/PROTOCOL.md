# PROTOCOL — Nook Wire Specification

Natural-language specification of every message that crosses a boundary between the two phones or between a phone and a rendezvous helper. Implement exactly this in core:protocol and core:signaling. Protocol version for v1 is 1.

## 1. General Rules

1. Binary framing, big-endian integers, explicit lengths, no reliance on platform serialization.
2. Every parser validates length, version, type, and bounds before allocating anything. Maximum sizes are constants defined once in core:protocol.
3. Unknown message types from a newer minor version are ignored and counted; unknown major version ends the session with a clear error.
4. Parsers never throw across the module boundary; they return a typed parse result with a stable error code.
5. Every sealed payload uses an AEAD with associated data covering version, type, channel and counter.
6. Counters never repeat within a key epoch. New key epoch on every connection.

## 2. Rendezvous (Signaling) Layer

### 2.1 Topics

- First-meeting topic: derived from the one-time pairing secret with a domain label "pair".
- Steady-state topic: derived from the shared relationship secret established during pairing plus both identity hashes, with a domain label "room". Two directional sub-topics (A-to-B, B-to-A) are derived so each phone listens only to the other's channel.
- Topic strings are long random-looking identifiers; they carry no names, versions or app identifiers.
- Topic epoch rotates daily using a date-based label so brokers cannot link long-term traffic by topic. Phones subscribe to today's and yesterday's epoch and, near midnight, tomorrow's.

### 2.2 Transport Abstraction

The Signaling Transport interface offers: connect, publish a sealed frame to a topic, subscribe to a topic, and health status. Implementations: MQTT over TLS (v1 primary, several brokers in parallel), Manual (two-code exchange, v1.1). The multi-transport fan-out publishes every frame to all healthy transports and de-duplicates on receive by (sender, counter).

### 2.3 Signaling Message Types

| Type | Purpose |
|------|---------|
| Hello | Announces presence and intent to connect, carries session nonce |
| Offer | Session description plus signed transport fingerprint |
| Answer | Session description plus signed transport fingerprint |
| Candidate | One ICE candidate (batched when possible) |
| CandidateEnd | No more candidates |
| Bye | Session ended cleanly |
| Nudge | Optional, content-free wake-up (only via wake-up relay) |

All carry: version, type, sender identity hash, counter, timestamp, sealed payload, signature over everything preceding. Sealed payload keys come from a static-static key agreement between the two pinned identity keys with the session nonce mixed in.

Receiver validation order: size bound, version, signature against the pinned partner key, timestamp window (default plus or minus 120 seconds with a skew allowance learned from past messages), counter strictly greater than the last accepted for that sender in this epoch (with a small reorder window for multi-broker arrival), then decrypt.

### 2.4 Pairing Messages

PairInit, PairResponse, PairConfirm exchanged on the first-meeting topic, with transcript hashing that feeds the SAS. Both phones must see identical transcript hashes. Any mismatch aborts pairing and shows a security warning.

### 2.5 Invitation Format

A compact binary blob, base32 or base64url encoded for text and QR: version, expiry, inviter identity public keys, pairing secret, broker hint list (short indices into a built-in list plus optional custom host names), checksum. Parsing is strictly validated; expired or malformed invitations produce a precise error and never partial state.

## 3. Session Establishment

1. Both phones are subscribed. Phone X presses Connect: it publishes Hello with a fresh session nonce.
2. If both published Hello within the glare window, the phone with the lower identity hash is the offerer; the other waits.
3. The offerer creates the WebRTC offer, wraps it with the DTLS fingerprint signed by its identity key, publishes Offer, then trickles Candidates.
4. The answerer verifies signature and fingerprint binding, answers likewise.
5. When the data channels open, the phones run the **application handshake** on the control channel: an ephemeral key exchange authenticated by the identity keys, yielding two directional session keys. Until the handshake completes, nothing other than handshake frames is accepted on any channel.
6. After the handshake: capability exchange (app version, supported features, device class), clock sync begins, presence set to Connected.

Timeouts: signaling wait 45 seconds, ICE 30 seconds, handshake 10 seconds, each with a distinct error code. Reconnect policy: ICE restart first, full new session second, exponential back-off with jitter capped at 60 seconds, user-visible state at every step.

## 4. Channel Frame Layout

Every data channel message is one frame: a one-byte frame version and type, a one-byte flags field, a counter, a length-prefixed sealed body. The control channel carries handshake frames in the clear (authenticated) and everything after as sealed frames.

Maximum single message size: 16 KiB for bulk channels (portable and avoids fragmentation problems), 4 KiB for control, chat and overlay. Larger logical messages are split by the layer above.

## 5. Control Channel Messages

- **Presence:** foreground, background, in-call, in-movie, cover active.
- **ClockPing / ClockPong:** four timestamps for offset estimation.
- **Capabilities:** app version, codecs, supported watch modes, maximum chunk size.
- **WatchPropose:** file descriptor (display name, size, duration if known, fingerprint, mode Stream or Sync, controller policy).
- **WatchAccept / WatchDecline / WatchReady:** negotiation and readiness (player prepared, buffer filled to threshold).
- **WatchCommand:** Play, Pause, Seek, SetSpeed, with command sequence, target media position, target shared-timeline instant, issuer.
- **WatchState:** periodic position heartbeat (every 2 seconds) for drift correction and recovery.
- **WatchBuffering / WatchResumed:** buffer stalls and coordinated resume with countdown.
- **WatchEnd.**
- **LanguageHint:** preferred audio and subtitle language tags (optional match).
- **QualityHint:** bandwidth and cover-mode adjustments.

## 6. Chat Channel Messages

Message, Edit, Delete-request, Reaction, Receipt (delivered, read), Typing, DisappearTimerUpdate, ViewOnceConsumed, AttachmentOffer. All carry a globally unique message identifier generated as a time-sortable random identifier by the sender, so receivers de-duplicate in constant time with a bounded recent-identifier cache plus a database uniqueness constraint. Message state machine for outgoing: Queued, Sending, Sent (reached partner), Delivered (stored), Read, Failed (with reason). Transitions are monotonic and idempotent.

## 7. Transfer Channel (attachments)

Resumable chunked transfer with these frames: Offer (identifier, size, type, hash, thumbnail, mode flags), Accept (with resume offset), Chunk (transfer identifier, offset, bytes), Ack (cumulative offset plus a small selective bitmap), Complete (final hash), Abort. Receiver verifies the final hash before moving the file into the vault and then sends Complete. A transfer interrupted by a disconnect resumes from the last acknowledged offset on reconnect. Transfers run one at a time by default, sequentially by priority (voice note over photo over video). The sender never has more than a bounded window of un-acknowledged bytes, and honors the data channel buffered-amount threshold.

Thumbnails: generated by the sender, tiny, sent inline with the offer so the chat can render a blurred preview before the download is accepted. In "pause incoming media" mode the offer is displayed but not accepted automatically.

## 8. Stream Channel (Stream mode)

Guest to host: RangeRequest (request identifier, byte offset, length up to a maximum, priority), RangeCancel (identifier). Host to guest: RangeData (request identifier, relative offset, bytes, last-flag), RangeError (identifier, reason: out of bounds, file unavailable, throttled).

Rules:
- Priority levels: Urgent (the player is stalled), Normal (read-ahead), Background (index or end-of-file metadata).
- Host serves Urgent before Normal before Background; cancellations drop queued work in constant time using an identifier map.
- Host enforces a maximum concurrent requests and a bitrate cap from settings; when throttled it replies with an advisory so the guest slows read-ahead rather than retrying aggressively.
- Guest verifies the total length announced in WatchPropose against any range response; a mismatch aborts playback with a clear error.
- The file's fingerprint (see below) is exchanged in WatchPropose; in Stream mode the guest does not verify the whole file, but verifies a rolling hash of selected blocks on the host's request to detect a file replaced mid-session.

### 8.1 File Fingerprint

Computed on the host in the background, never blocking playback: size plus hashes of the first, middle and last blocks plus a sampled hash of evenly spaced blocks (fixed count, fixed size) so the cost is constant regardless of file size. Used in Sync mode to verify both phones have the same file, and as the key for resume positions.

## 9. Overlay Channel

Reaction (type, optional position hint, timestamp), TextBubble (short text up to 120 characters, style, lifetime), CoverPulse. Unreliable delivery with a short maximum lifetime; receivers drop stale items and apply the rate limiter (default 8 events per second sustained, burst 20).

## 10. Versioning and Compatibility

- Major version change breaks compatibility; the app refuses to connect and tells both partners to update.
- Minor version adds optional types; capabilities exchange gates their use.
- A compatibility test suite replays recorded frames from version 1 against every future build.

## 11. Fuzzing and Validation Requirements

- Property-based tests: encode then decode is identity for all message types.
- Fuzz tests: random and mutated frames never crash, never allocate beyond bound, never loop unboundedly, and always return a typed parse error.
- Replay and reorder tests for signaling and channel counters.
- Adversarial tests: oversized length fields, nested length overflow, negative values from signed parsing, truncated frames, duplicated counters, wrong-direction keys.

## 12. Shared Collections Sync (replicated state for both phones)

Used by collaborative sticker packs, countdowns, anniversaries, lists, the date planner, journal, boards, decks and games. Two participants only, so the design is deliberately simple and exact.

### 12.1 Model
- A **collection** is identified by a type name and an identifier (for example "countdowns", "list:<id>", "stickerpack:<id>").
- Every change is an **operation** with: collection, operation identifier (author plus per-author counter), a logical clock value (Lamport style, advanced on every send and receive), author, kind, target item identifier, and a sealed payload.
- Item kinds of conflict rule: **register** (last writer wins, ties broken by logical clock then author order), **add-wins set** (members added or removed; a concurrent add and remove resolves to present), and **ordered list** (ordering by fractional position keys so inserts and moves never rewrite the whole list).
- Deletions are tombstones; tombstones are garbage collected once the partner has acknowledged them.

### 12.2 Synchronization
1. Each phone stores every operation it authored or received in the encrypted database, indexed by (author, counter).
2. On connect, each side sends a compact **summary**: for each collection, the highest contiguous counter it holds per author.
3. Each side computes missing operations by index lookup and sends them in order, in bounded batches with acknowledgments. Cost is O(d) for d missed operations plus O(c) for c collections.
4. Operations are idempotent; duplicates are ignored using the (author, counter) key. Out-of-order arrival is buffered within a bounded window or re-requested.
5. During a live session, new operations are streamed immediately on the chat channel's reliable ordered stream; offline operations simply wait in the local log.
6. Compaction: once both sides acknowledge, old operations of a register can be collapsed into a snapshot; snapshot plus recent tail is exchanged for new installs or restores.
7. Large payloads (sticker bytes, images) are never inside operations; operations carry content hashes and bytes move over the transfer channel on demand.

### 12.3 Safety
Every operation is sealed with the session keys when streamed and stored sealed under the database key at rest. Operations from a phone are accepted only for collections the partner is allowed to edit (both for shared collections; read-only for built-in content). Maximum operation size, batch size and collection size are constants; a flood from the partner is rate limited and closes the session if abusive.

## 13. Sticker Messages and Pack Sharing

- **Chat message kind Sticker:** content hash, format (static or animated), dimensions, duration, up to three tags, optional pack reference.
- **StickerHave / StickerNeed:** hash-first exchange so a sticker the receiver already holds costs zero bytes.
- **PackOffer:** pack identifier, name, cover hash, list of sticker hashes with tags and ordering, kind. **PackAccept** carries the accepted subset; **PackDecline** ends it. Sticker bytes then move over the transfer channel only for hashes the receiver lacks.
- **Collaborative packs** are shared collections of type stickerpack.
- **Sticker overlay reaction (watch and call):** overlay channel event with the sticker hash; if the receiver lacks the sticker the event falls back to a default heart and a background fetch is started.

## 14. Presence Extensions (control channel)

Presence adds optional, individually gated fields: time zone identifier, local sleep window, mood, battery band, home city identifier, activity. A field is sent only if its sharing toggle is on. Additional control messages: **Pulse** (thinking of you, with haptic pattern identifier), **CheckIn** (kind and optional short note), **TalkRequest** and **TalkAnswer**, **HoldHands** (touch state with timestamps), **TouchStroke** on the overlay channel (batched points, bounded rate), **SnapshotRequest, SnapshotAccept, SnapshotDecline, SnapshotCountdown**, **SealedDeliver** (sealed item transfer descriptor), **SealedOpened** (receipt), **DeckAnswerCommit and DeckAnswerReveal** (commit hash first, plaintext after both commits). All are gated by capability exchange so older versions ignore them.


## 15. Location Messages (location channel and mailbox)

- **Channel:** a dedicated location data channel, ordered, no retransmissions, latest-wins by sequence number.
- **ShareStart:** share identifier, mode, precision label, start, expiry, extras flags, protocol capabilities. **ShareAccept / ShareDecline** for requests. **ShareExtend, ShareStop** (either side may stop; stop is final), **ShareEnded** acknowledgment.
- **LocationUpdate:** share identifier, sequence, timestamp, coordinates at the chosen precision, accuracy, optional speed, bearing, altitude, battery band, motion state.
- **LocationRequest:** a request to start a share with suggested duration.
- **SafeWalkStart, SafeWalkCheckIn, SafeWalkArrived, SafeWalkAlert**, **SosAlert** (with burst flag), **PlaceEvent** (arrived or left, user-chosen label).
- Receiver rules: drop updates past expiry, with older sequence, from a non-active share, or exceeding the rate limit; sizes bounded; all payloads sealed.
- Mailbox form: the same messages, sealed with the mailbox ratchet, published to the partner's room subtopic with a retain flag only for LocationUpdate and a mandatory clear on stop or expiry.

## 16. History Sync and Restore Messages

- **Digest exchange (every connection):** per-day digest entries (day, message count, rolling hash of identifiers, attachment hash count and hash). Mismatch leads to **DayRepairRequest** and **DayRepairData** for only the differing items.
- **RestoreInvite (carried in the invitation):** restore token, source identity, expiry, requested scope hint.
- **RestoreRequest / RestoreApprove / RestoreDeny / RestoreCancel** with a mandatory prior SAS confirmation flag.
- **RestorePlan:** counts per category and total bytes, so the requester can show progress.
- **RestorePage:** category, cursor, items (messages newest first), per-item hash; **RestoreAck** with the last committed cursor.
- **RestoreAttachment:** uses the transfer channel frames with a restore context so attachments resume and verify by hash.
- **RestoreComplete:** both sides record the audit line and destroy the token.
- **BuddyBackupPut / BuddyBackupGet / BuddyBackupInfo / BuddyBackupDelete:** opaque blobs with version, size, and authenticated header; the holder cannot read content.

## 17. Companion Link and Mailbox Kinds

Mailbox frame kinds: Hello (call invitation), Nudge, Pulse, CheckIn, TalkRequest, LocationShareMessages, SosAlert, SafeWalkAlert, SmallChat (optional P1, small text only), SealedReveal reminders. All sealed with the mailbox ratchet and subject to a global rate limit and size cap. The Companion Link service keeps a single long-lived subscription per healthy broker with keep-alive tuned for low power, backs off with jitter on failure, and reports broker health and battery cost.

## 18. Game and Activity Messages

**GameInvite, GameAccept, GameDecline, GameMove** (sequence, move payload), **GameStateHash**, **GameRepairRequest, GameRepairData**, **GameEnd, Rematch**, **DeckCommit, DeckReveal** (commit-reveal for hidden information and dice), **BoundariesCommit and BoundariesReveal** (intimacy mode), **ActivityPause, ActivityResume, ActivityStop** (mutual pause and stop, honored immediately), **BreathSync** (timed phase markers for synchronized breathing).

## 19. Call Quality Negotiation Additions

Capabilities carry per-codec encode and decode support with hardware flags, supported audio profiles, stereo support, maximum resolution and fps per codec, thermal state band, battery band and a per-device processing profile identifier. Additional control messages: **ProbeStart / ProbeData / ProbeResult** for the connection probe; **QualityPreset** (partner's requested ceiling); **ThermalNotice**; **FrameCryptoEnable** (optional media frame encryption with key identifier).

## 20. Intimacy Mode Routing

Messages belonging to Intimacy Mode collections are marked with a collection class that causes the receiver to hold them in the separate intimacy store; if the receiver has not enabled Intimacy Mode, the messages are not processed, are not acknowledged as read, and a neutral "not available" signal is returned without revealing the feature's content or nature.
