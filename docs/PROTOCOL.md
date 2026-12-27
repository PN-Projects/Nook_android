# PROTOCOL — Nook Wire Specification

Natural-language specification of every message that crosses a boundary between the two phones or between a phone and a rendezvous helper. Implement exactly this in core:protocol and core:signaling. Protocol version for v1 is 1; this build speaks minor 2 (section 10, ADR-107).

## 1. General Rules

1. Binary framing, big-endian integers, explicit lengths, no reliance on platform serialization.
2. Every parser validates length, version, type, and bounds before allocating anything. Maximum sizes are constants defined once in core:protocol.
3. Unknown message types from a newer minor version are ignored and counted; unknown major version ends the session with a clear error.
4. Parsers never throw across the module boundary; they return a typed parse result with a stable error code.
5. Every sealed payload uses an AEAD with associated data covering version, type, channel and counter. Exception: in signaling and pairing envelopes the type (and, in signaling, the counter) travel inside the sealed plaintext instead, so they are authenticated by the AEAD tag rather than as associated data; the associated data covers the whole header (sections 2.6 and 2.8).
6. Counters never repeat within a key epoch. New key epoch on every connection.

## 2. Rendezvous (Signaling) Layer

### 2.1 Topics

- First-meeting topic: derived from the one-time pairing secret with a domain label "pair".
- Steady-state topic: derived from the shared relationship secret established during pairing plus both identity hashes, with a domain label "room". Two directional sub-topics (A-to-B, B-to-A) are derived so each phone listens only to the other's channel.
- Topic strings are long random-looking identifiers; they carry no names, versions or app identifiers.
- Topic epoch rotates daily using a date-based label so brokers cannot link long-term traffic by topic. Phones listen on today's epoch and, within five minutes of midnight UTC, also on the neighbouring day's, each day over its own broker connections (section 2.7, ADR-040).

### 2.2 Transport Abstraction

The Signaling Transport interface offers: connect, publish a sealed frame to a topic, subscribe to a topic, and health status. Implementations: MQTT over TLS (v1 primary, several brokers in parallel), Manual (two-code exchange, section 2.9, ADR-116). The multi-transport fan-out publishes every frame to all healthy transports. On receive it de-duplicates exact frame bytes before any checks, recording a frame only once it is delivered; after authentication the counter window rejects replays (ADR-039).

### 2.3 Signaling Message Types

| Type | Purpose |
|------|---------|
| Hello | Announces presence and intent to connect; opens a session with a fresh session nonce (carried sealed, like every message's) |
| Offer | Session description plus signed transport fingerprint |
| Answer | Session description plus signed transport fingerprint |
| Candidate | One ICE candidate (batched when possible) |
| CandidateEnd | No more candidates |
| Bye | Session ended cleanly |
| Nudge | Optional, content-free wake-up (only via wake-up relay) |
| RoomHello | Type 8, protocol minor 1 (ADR-065). Like Hello, but opens a quiet, data-only session for chat: the partner's phone joins without ringing while Nook is open there. An older build ignores it as an unknown type from a newer minor. No body. |

All carry: version (in the clear), type and counter (both sealed inside the payload, section 2.6), sender identity hash (sent as a per-day sender tag derived from it), timestamp, a random per-frame salt, sealed payload, signature over everything preceding (masked so that only the partner can verify it). Sealed payload keys come from a static-static key agreement between the two pinned identity keys, salted per frame with the frame salt. The session nonce travels inside the sealed payload, never in the clear (ADR-040).

Receiver validation order: see section 2.6. In short, nothing is decrypted before the signature against the pinned partner key verifies and the timestamp is within ±120 seconds (plus a learned skew); the counter must be new within a small reorder window for multi-broker arrival.

### 2.4 Pairing Messages

PairInit, PairResponse, PairConfirm and PairVerified exchanged on the first-meeting topic, with transcript hashing that feeds the SAS. Both phones must see identical transcript hashes. Any mismatch aborts pairing and shows a security warning. PairAbort tells the other phone that pairing was abandoned, so it can show the same warning (ADR-042). Their byte layouts are in section 2.8.

### 2.6 Signaling Envelope Layout (v1.0, ADR-039)

All integers are big-endian. One envelope is one MQTT payload.

| Offset | Size | Field |
|--------|------|-------|
| 0 | 1 | Major version, 1 |
| 1 | 1 | Minor version: the sender's minor (1 since M5, 2 since ADR-107; section 10) |
| 2 | 1 | Frame kind: always 1 (signaling). The message type is sealed, see Plaintext |
| 3 | 16 | Sender tag: the first 16 bytes of HKDF-SHA256(static secret, empty salt, label `nook/v1/signaling/sender-tag`, sender identity hash, UTC day as u32) |
| 19 | 8 | Timestamp: milliseconds since the Unix epoch, 1 to 2^53 |
| 27 | 16 | Frame salt: 16 random bytes, fresh for every frame. Salts the seal key and the signature mask |
| 43 | 2 | Sealed length L: 24 + P + 16, where P is one of the padding buckets 256, 1024, 4096 or 12288 |
| 45 | L | Sealed: 24-byte XChaCha20-Poly1305 nonce, ciphertext, 16-byte tag |
| 45 + L | 64 | Masked signature: the sender's Ed25519 signature XOR the signature mask |

- **Static secret:** X25519 between the two pinned identity agreement keys.
- **Seal key:** HKDF-SHA256(static secret, salt = frame salt, info = label `nook/v1/signaling/seal`, sender identity hash, recipient identity hash). Every frame has its own key. The direction is part of the key, so a frame cannot be reflected back to its sender.
- **Associated data:** label `nook/v1/signaling/seal`, then header bytes 0 to 44. It covers version, frame kind, sender, timestamp, frame salt and length; the label stands for the channel.
- **Signature input:** label `nook/v1/signaling/signature`, then bytes 0 to 44 + L.
- **Signature mask:** the first 64 bytes of HKDF-SHA256(static secret, salt = frame salt, info = label `nook/v1/signaling/signature-mask`, sender identity hash, recipient identity hash, SHA-256 of bytes 0 to 44 + L). Only the two partners can unmask, so nobody else can verify a frame or link it to an identity.
- **Labels:** each label enters as a 4-byte length followed by the label (`DomainLabel.associatedData`).
- **Plaintext:** a u16 length B (25 to P - 2), then B bytes: the 16-byte session nonce, the 8-byte counter, the message type (1 Hello, 2 Offer, 3 Answer, 4 Candidate, 5 CandidateEnd, 6 Bye, 7 Nudge, 8 RoomHello from minor 1), then the body; then zero bytes up to P. Non-zero padding is malformed.
- **Session nonce:** random per connection attempt (section 3). It travels only inside the sealed plaintext, so a broker cannot link one session's frames across UTC days, topics or networks; the header has nothing constant across frames except the per-day sender tag. The receiver returns it with every verified signal, and the session layer (M4) matches it against the current session.
- **Size:** a frame is exactly 109 + L bytes; anything else is malformed. The smallest frame is 405 bytes and the largest 12,437.
- **Counter:** unsigned, 1 to 2^63 - 1, strictly increasing per sender. The sender uses max(previous counter + 1, timestamp in milliseconds × 1024), so it keeps increasing across restarts unless the wall clock moves backwards. It travels sealed: after a backward clock step the counter runs ahead of the clock as a sequence that would link frames across days and networks, so it must never be visible (ADR-039 item 5).
- **Counter source:** one counter per keyring, shared by everything that seals for that partner.
- **Receiver order:** size and structure; major version; frame kind; timestamp plausibility (stateless: within 180 seconds of local time, the window plus the largest skew, so no keyed work is done for a frame that can never be fresh); sender tag (must be the partner's tag for the timestamp's UTC day); unmask and verify the signature; timestamp window; decrypt and unpad; counter (read from the plaintext); session nonce, type and body. Each step has its own error code (plausibility: SIGNALING_TIMESTAMP_IMPLAUSIBLE; window: SIGNALING_TIMESTAMP_OUT_OF_WINDOW). Nothing is decrypted or recorded before the signature verifies, and the skew is learned only from accepted frames.
- **Authenticated but invalid:** if the signature verifies but decryption, unpadding or decoding fails, the result is SIGNALING_AUTHENTICATED_FRAME_INVALID, a security event (ADR-039 item 9). If the counter could be read, it stays consumed, so a replay of the same frame is SIGNALING_REPLAY_REJECTED.
- **Timestamp window:** ±120 seconds around local time plus a learned skew. The skew is a moving average of accepted messages' offsets, clamped to ±60 seconds.
- **Counter check:** each sender has a replay window of the 128 most recently accepted counters. A counter already in the window, or below its minimum once the window is full, is a replay.
- **Version handling:** a different major version is PROTOCOL_UNSUPPORTED_VERSION. An unknown type with a newer minor version is ignored and counted once authenticated. An unknown type at the same or an older minor version is PROTOCOL_UNKNOWN_TYPE.

Body layouts, after the u16 length, the session nonce, the counter and the type byte:
- **Hello:** intent u8 (1 Connect, 2 Reconnect).
- **Offer and Answer:**
  - flags u8 (bit 0: ICE restart; other bits must be zero);
  - fingerprint algorithm u8 (1: SHA-256);
  - DTLS certificate fingerprint, 32 bytes;
  - SDP length u16 (1 to 10,240), then strict UTF-8 SDP.
- **Candidate:** count u8 (1 to 16), then for each candidate:
  - mid length u8 (0 to 32) and mid (UTF-8);
  - m-line index u8;
  - candidate length u16 (1 to 512) and candidate line (UTF-8).
- **CandidateEnd and Nudge:** empty body.
- **Bye:** reason u8 (1 Hangup, 2 Busy, 3 Declined, 4 Failure, 5 Incompatible).
- **Trailing bytes** after a body are malformed.

### 2.7 Topic Derivation (ADR-040)

- **Topic string:** the first 20 bytes of HKDF-SHA256 output, as lowercase RFC 4648 base32 without padding. That is 32 characters from a to z and 2 to 7, with no separators, wildcards or names.
- **Room topic** (one per direction and UTC day): HKDF(relationship secret, empty salt, info = label `nook/v1/topic/room`, sender identity hash, recipient identity hash, UTC day as u32). The UTC day is floor(epoch milliseconds / 86,400,000).
- **Pair topic:** HKDF(pairing secret, empty salt, info = label `nook/v1/topic/pair`). It does not rotate, because an invitation expires sooner than a day.
- **Rotation:** a phone publishes to the partner's inbound topic for its own current UTC day. It listens on today's inbound topic, also on tomorrow's from 23:55 UTC, and also on yesterday's until 00:05 UTC. UTC is used because partners may be in different time zones.
- **One connection per day:** each listening day has its own broker connections, which subscribe only to that day's inbound topic and publish only on that day's outbound topic. A connection never changes its topics. The pair topic has its own connections too (ADR-040).

### 2.8 Pairing Envelope and Messages (ADR-042)

| Offset | Size | Field |
|--------|------|-------|
| 0 | 1 | Major version, 1 |
| 1 | 1 | Minor version: the sender's minor (1 since M5, 2 since ADR-107; section 10) |
| 2 | 1 | Frame kind: always 16 (pairing). The message type is sealed |
| 3 | 8 | Counter (computed as in section 2.6). In the clear here, unlike signaling: one pairing cipher, with its own counter state, exists per invitation and is never reused, and the pair topic already links all of one invitation's frames, so the counter links nothing more (ADR-042) |
| 11 | 8 | Timestamp |
| 19 | 2 | Sealed length: always 296 (24 + 256 + 16) |
| 21 | 296 | XChaCha20-Poly1305 under the sender's direction key; associated data: label `nook/v1/pair/seal`, then header bytes 0 to 20 |

- **Fixed size:** a pairing frame is always 317 bytes. The plaintext uses the same u16 length and zero padding, with P = 256; the first byte inside is the type: 16 PairInit, 17 PairResponse, 18 PairConfirm, 19 PairAbort, 20 PairVerified.
- **Direction keys:** HKDF-SHA256(pairing secret, empty salt, info = label `nook/v1/pair/seal`, then the sender's role byte: 1 inviter, 2 invitee), 32 bytes. A frame cannot be reflected back to its sender. The pairing secret is at least 16 bytes.
- **Authentication:** possession of the pairing secret authenticates the envelope. The identity signatures over the pairing transcript are inside the bodies.
- **Receiver order:** size and structure; major version; frame kind; timestamp window (as in section 2.6); decrypt; counter; type and body.
- **Counter rule (ADR-047 item 5):** anyone holding the invitation can seal a frame, so nothing depends on the largest counter seen.
  - The counter must agree with the frame's own timestamp: |counter / 1024 − timestamp| ≤ 120 s. A sender whose clock stepped back restarts its counter from the clock.
  - The receiver refuses exact duplicates: the same counter and the same SHA-256 of the whole frame. A different frame that reuses a counter is checked like any other, so a forged frame cannot use up an honest frame's counter. The AEAD tag is not used as the identity, because holders of the invitation know the Poly1305 key and can make a different frame with the same tag. Entries are forgotten, by the receiver's own clock, once they can no longer be fresh (2 × 120 s + 60 s), and older counters are refused.
  - At most 256 entries are held, and none is evicted to make room. While the set is full, only a PairVerified or a PairAbort carrying a proof is processed (each is checked against the handshake secret as usual); any other frame is a security event.
  - Entries are recorded only for frames that decrypted.
- **Security events:** a frame that decrypts but whose padding or body is invalid, or whose counter disagrees with its timestamp, is SIGNALING_AUTHENTICATED_FRAME_INVALID, a security event (section 2.8.1). So is any other frame arriving while the counter set is full. An unknown type in a frame whose minor version is newer than the receiver's is dropped without counting (section 1.3), unless the counter set is full.
- **Bodies** (amended in M3 before any release, ADR-043):
  - **PairInit** (16, invitee to inviter): signing public key 32, agreement public key 32, ephemeral X25519 public key 32, commitment 32.
  - **PairResponse** (17, inviter to invitee): ephemeral public key 32, nonce 32, signature 64, key confirmation 32.
  - **PairConfirm** (18, invitee to inviter): revealed nonce 32, signature 64, key confirmation 32.
  - **PairAbort** (19, either side): reason u8 (1 SasMismatch, 2 Expired, 3 Cancelled, 4 Failure), then, once the sender has the handshake secret, a 32-byte abort proof bound to that reason (section 2.8.1). The body is exactly 1 or 33 bytes (ADR-047). It is sent three times, one second apart.
  - **PairVerified** (20, either side): verified token 32, sent when that person taps "It matches".

#### 2.8.1 Handshake computations (ADR-043)

Notation: `L(label, x)` is the label's length (4 bytes, big-endian), the label's UTF-8 bytes, then x. `K(label, x)` is HKDF-SHA256(ikm = hs, salt = empty, info = L(label, x)), 32 bytes. I is the inviter, E the invitee; `inv.*` are invitation fields (section 2.5).

| Value | Definition |
|-------|------------|
| Commitment | SHA-256(L(`nook/v1/pair/commit`, nE)), nE the invitee's 32-byte random nonce |
| TH1 | SHA-256(L(`nook/v1/pair/transcript`, major ‖ minor ‖ inv.expiry (8) ‖ inv.signing ‖ inv.agreement ‖ E.signing ‖ E.agreement ‖ E.ephemeral ‖ commitment ‖ I.ephemeral ‖ nI)). For a restore code (section 2.5) the label is `nook/v1/pair/restore-transcript` (ADR-072 amendment item 14): a code relabelled in transit fails key confirmation before any safety words |
| TH2 | SHA-256(L(`nook/v1/pair/transcript-final`, TH1 ‖ nE)) |
| hs | HKDF-SHA256(ikm = X25519(E.ephemeral, I.ephemeral) ‖ X25519(E.agreement, I.agreement) ‖ pairing secret, salt = TH1, info = L(`nook/v1/pair/handshake`, empty)), 32 bytes |
| Inviter signature | Ed25519(I.signing, L(`nook/v1/pair/sign/inviter`, TH1)) |
| Invitee signature | Ed25519(E.signing, L(`nook/v1/pair/sign/invitee`, TH2)) |
| Inviter key confirmation | K(`nook/v1/pair/confirm/inviter`, TH1) |
| Invitee key confirmation | K(`nook/v1/pair/confirm/invitee`, TH2) |
| Verified tokens | K(`nook/v1/pair/verified/inviter`, TH2) and K(`nook/v1/pair/verified/invitee`, TH2) |
| Relationship secret | K(`nook/v1/pair/relationship`, TH2) |
| Abort proofs | K(`nook/v1/pair/abort/<sender role>`, T ‖ reason u8), the sender role being `inviter` or `invitee`. T is TH2, or TH1 for an inviter that has not yet received PairConfirm (ADR-047) |
| SAS | bytes 0 to 3 of SHA-256(L(`nook/v1/pair/sas`, TH2)), each an index into the 256-word list (core:crypto SasWords), shown in order |

Receiver checks, each failing closed:
- **Inviter, on PairInit:** keys are not its own and not revoked; the Ed25519 key decodes as a curve point (RFC 8032 section 5.1.3); both DH results are non-zero.
- **Invitee, on PairResponse:** the signature verifies under the invitation's signing key; the key confirmation matches.
- **Inviter, on PairConfirm:** the nonce matches the commitment; the signature verifies under PairInit's signing key; the key confirmation matches.
- **Either side, on PairVerified:** the token matches the partner role's token.
- **Either side, on PairAbort while comparing or lingering:** the proof matches the partner role's abort proof for the stated reason, over TH2 (an invitee also accepts the inviter's TH1 proof). A proven abort during the 60-second linger rolls the verification back (ADR-047 item 10). Before the safety words exist the receiver cannot check a proof, so an abort is taken as is: Expired or Cancelled means "pairing stopped", SasMismatch or Failure the security warning.

Every comparison is constant-time. What a failed check does depends on who could have sent the frame (ADR-047):
- a PairResponse or PairConfirm that fails a check aborts the handshake with PairAbort(Failure) and the security warning. Anyone holding the invitation can forge one; that is the denial of service before the comparison which ADR-043 accepts, and it is never silent;
- the following are **dropped and counted** as security events:
  - a PairInit that is refused (blocked, own keys, bad or small-order key, any respond failure), or a different PairInit after the inviter committed;
  - a message type the partner's role never sends;
  - a wrong PairVerified token;
  - an abort without a valid proof while comparing or lingering;
  - the envelope events above, and frames arriving while the counter set is full.

  They come from someone holding the invitation, and acting on them would let that person end an honest comparison;
- at 8 security events in one pairing the phone stops with the security warning (PairAbort(Failure) to the partner). Any pairing that ends after at least one security event tells the person that someone else may have tried to interfere.

A phone that fails locally (storage, Keystore) sends PairAbort(Cancelled), not Failure, so the partner does not see a security warning for an ordinary fault. Repeats, timeouts and the single-use rule are in ADR-043.

### 2.5 Invitation Format (ADR-044)

| Offset | Size | Field |
|--------|------|-------|
| 0 | 1 | Major version, 1 |
| 1 | 1 | Minor version: the sender's minor (1 since M5, 2 since ADR-107; section 10) |
| 2 | 8 | Expiry, epoch milliseconds (1 to 2^53) |
| 10 | 32 | Inviter Ed25519 signing public key |
| 42 | 32 | Inviter X25519 agreement public key |
| 74 | 32 | Pairing secret (256 random bits) |
| 106 | 2 | Broker hints: bit i set means built-in broker i+1 (Brokers.defaults order); unknown bits ignored, at least one known bit required |
| 108 | 4 | Checksum: bytes 0 to 3 of SHA-256(L(`nook/v1/pair/invitation`, bytes 0 to 107)) |

- **Text and QR:** `NOOK1:` followed by the 112 bytes as 180 characters of upper-case RFC 4648 base32, no padding. Not a URL (ADR-044). The QR code holds the same text, in alphanumeric mode.
- **Parsing:**
  - input longer than 2,048 characters is refused;
  - the prefix is found case-insensitively anywhere in the input;
  - after it, spaces, line breaks and hyphens are skipped, and exactly 180 base32 characters must follow;
  - trailing bits must be zero, then the checksum is verified, then the version and every field.
- **Validity:**
  - the invitation is rejected once expired, or when its expiry is more than 32 minutes ahead (30 plus skew);
  - it is rejected when it names the invitee's own identity or a revoked identity;
  - expired or malformed invitations produce a precise error and never partial state.
- **Custom broker host names** are not carried in this version (ADR-044).
- **Restore codes (ADR-072).** A restore invitation has the same 112 bytes, but its text prefix is `NOOKR1:` and its checksum label is `nook/v1/pair/restore-invitation`. A restore code therefore never parses as a pairing code, and a pairing code never parses as a restore code. When both prefixes occur in the input, the earlier one is used. The pairing secret is the one-time restore token. The same validity rules apply. On top of them:
  - only a phone with a Verified partner creates one, after a fresh device credential or biometric prompt;
  - only a phone with no partner at all joins one (PEER_ALREADY_PAIRED otherwise).

### 2.9 Manual Signaling Codes (ADR-116)

A transport for the Offer and the Answer when no broker can be reached. It carries the section 2.6 envelope unchanged; the receiver runs the full section 2.6 receive order with the same opener (replay window and skew) as its broker channel, so every check, error and fail-closed rule applies as for a broker frame.

- **Code bytes:** the envelope, then a 4-byte checksum: bytes 0 to 3 of SHA-256(L(`nook/v1/signaling/manual-code`), envelope), L being the 4-byte big-endian length then the label. It detects copying errors only.
- **Text:** `NOOKS1:` and the code bytes as upper-case RFC 4648 base32 without padding.
  - Parsing: input over 32,768 characters is refused; the prefix is found case-insensitively anywhere; spaces, line breaks, tabs and hyphens are skipped; the first 72 characters decode to the 45-byte header, whose sealed length gives the frame size (it must be 109 plus a padding bucket plus 40); exactly as many characters as the code needs are taken (what follows is ignored); trailing bits must be zero; then the checksum is verified. Every failure is PROTOCOL_MALFORMED (PROTOCOL_OVERSIZE for the length bound).
  - Sizes: 409 to 12,441 code bytes; at most 19,913 characters.
- **QR:** a code whose text is at most 1,000 characters is one QR code of that text. A longer one is split into parts of 512 code bytes (the last 1 to 512), at most 32 (25 for the largest envelope). Part text: `NOOKP1:` and base32 of index u8, count u8 (2 to 32), the code's 4-byte checksum as its id, and the chunk; at most 837 characters, refused over 2,048. A reader joins the chunks by index once every part of one id and count is read (a part of another id or count starts over), then checks the joined code as above. All QR content is alphanumeric mode.
- **What travels:** only the first Offer (offerer) and the first Answer (answerer) of a session, never a restart, never on its own a Hello, Candidate, CandidateEnd or Bye. Trickle is replaced by gathering first: the description is sealed when gathering completes or after 5 seconds, with up to 16 of its candidates as `a=candidate:` lines at the end of their media section (by mid, else m-line index), never past the 10,240-byte description bound. Only lines starting `candidate:` with no line break and at most 512 bytes are taken.
- **Freshness:** a code is accepted for about two minutes after it was made (the timestamp window plus the learned skew, at most 180 seconds). A code read twice is a replay.

## 3. Session Establishment

Implemented by the Peer Session Manager (core:rtc, ADR-060). Only a partner whose verification allows calls (PartnerCapability.Calls) can start or join a session. A Hello from a partner who is not allowed to call never rings, and pressing Call fails with PEER_UNVERIFIED without sending anything. If the trust state changes while a call is ringing, pressing Join fails the same way and sends Bye (Failure), so the caller stops waiting.

A phone listens for signaling only while Nook is in the foreground and unlocked, or while a call is active. A phone whose Nook is closed can ring only through the optional Companion Link and the mailbox (section 17, ADR-067).

1. **Call.** Phone X's person presses Call. X publishes Hello (intent Connect) under a fresh 16-byte session nonce.
2. **Consent.** Phone Y rings (incoming-call prompt). Its person either joins, which publishes Hello under the **same** nonce, or declines, which publishes Bye (Declined). A ring stops after 45 seconds, or when X's Bye under that nonce arrives. Without a join, the caller gives up after 45 seconds with Bye (Hangup). A call whose mailbox invitation reached a broker waits instead until the invitation ends (17.1), and repeats its Hello every 10 seconds meanwhile. A ring started by a mailbox invitation lasts until that invitation ends (at most 90 seconds), and a repeat of the same Hello does not restart it. After glare the wait restarts when the offer is sent, so an offerer can wait up to about 90 seconds and then ends with SIGNALING_WAIT_TIMEOUT. An Offer under a nonce this phone did not call or join with is ignored.
   - **Implicit join.** An Offer signed under the nonce this phone called with also counts as the partner's join. Only the partner can sign it, and its Hello may still be on a slower broker.
   - **Ordering.** The partner's Hellos are processed in signaling-counter order. A Hello older than the last one seen (delayed or replayed) changes nothing. Every other signal of the current attempt moves this baseline forward too, so a Hello delayed behind an Offer cannot restart the call. A Hello or RoomHello under the attempt's own nonce passes the ordering check itself instead (moving the baseline first would make the partner's join look stale). Five minutes after the last accepted signal the baseline is forgotten, whatever is running, so a partner whose clock stepped back can still reach this phone; only accepted signals refresh that time. Signals that old are already refused by signaling freshness (at most 3 minutes of skew), so the reset reopens nothing.
   - **Ended nonces.** The last 64 ended or declined nonces are remembered (quiet sessions end often, so their nonces pass through this set too). A late Hello under one of them does not ring, including a Hello that a faster broker's Bye overtook.
3. **Roles and glare.** The phone whose identity fingerprint sorts lower (hex) is the offerer.
   - If both phones called at once, the offerer keeps its nonce and treats the answerer's as an alias. The answerer adopts the offerer's nonce and publishes Hello again under it.
   - **Glare window.** Both phones apply the same rule to a partner Hello under another nonce while their own call is unanswered. The rule compares the Hello's signed timestamp with the start of this phone's attempt:
     - within 30 seconds either way: both called, and glare is resolved as above;
     - more than 30 seconds later: the partner gave up waiting and called back, so this phone's call ends quietly (Bye Hangup, no notice) and the partner's call rings. Exception: while this phone's call is invited through the mailbox it repeats its Hello, so the partner sees it as current and resolves glare, and so does this phone; an invited offerer says Hello again when it glares, in case the partner's call started after its last repeat (ADR-067);
     - more than 30 seconds earlier: the Hello is one a broker withheld from an abandoned call, and it changes nothing.
     Timestamps come from each phone's own clock. With clocks more than 30 seconds apart, the cases shift: the attempt times out or rings instead, but never connects the wrong call.
   - **Withdrawn glare.** If the call the answerer adopted ends (its Bye arrives) before any connection exists, the answerer returns to its own call and keeps waiting for the partner's join, instead of ending with it.
   - **Offer nonce.** The offerer never changes its nonce. When the answerer receives the first Offer under one of its own nonces, that nonce becomes the session's, and the Answer and the handshake use it.
   - **Offer re-send.** An Offer under a nonce this phone has not called or joined with is ignored, even during glare. If the offerer's Offer reached the answerer before the offerer's Hello did, the answerer drops it. When the answerer's adopting Hello then arrives, the offerer re-sends the same Offer, its candidates and CandidateEnd. It does so every 2 seconds while no answer has come, at most 3 times per attempt, and only before confirmation and before any restart. The initial Offer and the candidate list are forgotten at confirmation.
   - **Join re-send.** An answerer that joined but has no Offer yet sends its join Hello again when the caller repeats its own Hello, at most 3 times per attempt, in case the first was lost.
   - A new Hello under another nonce **during setup** means the partner started over. The setup ends and the new call rings.
   - A new Hello under another nonce **during a confirmed call** is either stale or from a partner who lost the session (for example after a restart). The phone sends a sealed Ping on the live control channel. A Pong within 3 seconds keeps the call and ignores the Hello. Silence ends the call, and the new call rings.
4. **Offer.** The offerer creates the WebRTC offer and publishes Offer. Its SessionDescription carries the DTLS fingerprint (SHA-256) inside the signed, sealed envelope. Candidates trickle in batches of at most 16 (150 ms batching), then CandidateEnd. Remote candidates that arrive before the remote description are buffered, at most 64.
5. **Binding.** Each receiver extracts every `a=fingerprint:` line of the SDP. All must be sha-256, all must be equal, and they must equal the signed fingerprint. Otherwise the session fails with CRYPTO_FINGERPRINT_MISMATCH and a security notice. An ICE-restart description must keep the same fingerprint.
6. **Answer.** The answerer verifies, answers likewise and trickles its candidates.
7. **Data channels** are negotiated with fixed ids (section 4), so nothing about them travels in-band. A channel the partner opens in-band is refused. When the control channel opens, the phones run the application handshake (3.1). Until it completes, only handshake frames on the control channel are accepted.
8. **Key confirmation.** Each side's first sealed frame is Ready. A side counts the session as Connected only after it has opened the partner's Ready. Before that, any other sealed message ends the session.
   - **Media gating.** Until confirmation, the microphone and camera tracks are disabled (the camera is not even capturing), and received audio and video are not played. A transport whose DTLS certificate does not match therefore never carries media. A path that ICE connected but whose DTLS then failed is reported as CRYPTO_FINGERPRINT_MISMATCH with a security notice.
9. **After confirmation:** Caps and Media are exchanged, the call timer starts, and the path (Direct or Relayed) is shown. Clock sync and presence follow in later milestones.

**Calls by hand (ADR-116, section 2.9).** When no broker can be reached, each person taps Connect by hand. The trust policy applies as for any call. The offerer (by the glare rule) makes its Offer at once under a fresh nonce, without a Hello: each person's tap is their consent and the partner's code is the join. The answerer waits for the partner's code under an all-zero placeholder nonce that is never sent; the first Offer read from a code on this phone (never one from a broker) names the session's nonce. The rest is steps 5 to 9. Both the signaling wait and the answerer's ICE wait are 5 minutes, since the path can come up only once the offerer has read the Answer; an answerer that reads no code ends with SIGNALING_WAIT_TIMEOUT and sends nothing. A partner Hello arriving over a broker during the wait ends it and rings. Restarts go to the brokers (best effort), so a call by hand that loses its path ends after the reconnect budget.

Timeouts, each with its own error code:
- signaling wait: 45 seconds (SIGNALING_WAIT_TIMEOUT);
- ICE: 30 seconds (PEER_ICE_TIMEOUT);
- handshake and key confirmation: 10 seconds (CRYPTO_HANDSHAKE_TIMEOUT).

Reconnect policy, once confirmed:
- A transport that disconnects shows Degraded for a 5-second grace period. If it reconnects in that time, nothing else happens.
- If it fails, the offerer performs an ICE restart: a new Offer with `iceRestart`, under the same nonce and fingerprint.
- Restarts use exponential back-off with jitter. The base is 1, 2, 4 seconds and so on, capped at 60 seconds. The actual wait is drawn uniformly between half the base and the full base ("equal jitter", ADR-060). This keeps a floor on the wait, so a restart is not retried at once.
- A restart drops any candidates still buffered for an earlier, unanswered generation.
- Restart offers are best effort: a failed send never ends the call. With the path down, the wait for the answer shrinks to the Degraded grace, and the next restart counts against the budget below.
- Handover (ADR-063): when the default network changes, the offerer restarts at once, with a 10-second answer timer. Handovers are spaced 5, 10, 20, 40 and then 60 seconds apart until the network has been quiet for two minutes. This is a guard, not a scheduled retry, so it has no jitter; a change inside the spacing is left to the ordinary recovery. While the old path stays up the call stays Connected, and the restart answer, or the timer, ends the restart. If the path drops while a restart is in flight, the restart keeps its own timer rather than starting a Degraded grace, so a second offer never races the first one's answer. A restart that went unanswered over a live path restores the ufrag in use, so the partner's trickled candidates are accepted again.
- Remote candidates are matched to their ICE generation by ufrag. Candidates of a newer generation wait (at most 64) until its description is applied.
- A restart answer that arrives after the path recovered by itself is applied, but does not start another cycle.
- One outage counts once: a transport failure that follows the Degraded grace, or that happens while a restart is in flight, does not start a second cycle. A path that comes back resets the count. After 3 recovery cycles in a row without the path returning, the session ends with PEER_CONNECTION_FAILED. The person can call again, which starts a new session with a new nonce.
- The state is visible at every step: Preparing, Signaling, Connecting, Connected, Degraded, Reconnecting, Failed.
- Remote candidates of a generation older than the newest applied one (stale ufrag) are dropped.
- **Known limitations** (v1.0):
  - A restart answer for generation k that is delayed past offer k+1 cannot be told apart from the answer to k+1. The ICE timeout and the back-off recover from it.
  - When the control channel's buffer is full, informational messages (Caps, Media, Ping, Pong) are skipped, not queued. A skipped Media leaves a stale indicator on the partner's screen until the next change, and a skipped Ping or Pong can make a probe end the call.
  - The sealed Hangup is queued on the control channel, and the channel may close before it is flushed. The signaling Bye covers that case.
  - A hang-up tapped while the engine is creating or applying a description (at most 10 seconds) is handled when that call returns. A hang-up is lost only if 64 person commands are already pending.
  - A stale Hello that arrives while the path is Degraded or Reconnecting starts a probe that cannot be answered within 3 seconds, so the call ends and the new call rings.
  - With continual gathering, libwebrtc may never report gathering as complete. CandidateEnd is then not sent, and the partner relies on its ICE timeout. This needs checking on a device.
  - WebRTC on Android exposes no data-channel priority. During a call, chat is paced instead: at most 32 KiB/s on average with 16 KiB bursts, refused (Busy) before any channel counter is used (rule 16). The effect on call quality still has to be measured with the CALL_QUALITY.md harness on two phones. Transfers (M6) will need the same.
  - A DTLS failure after ICE connected is reported as CRYPTO_FINGERPRINT_MISMATCH. A DTLS failure caused by a network fault (for example a middlebox that drops the handshake) is therefore also shown as a security notice. This errs on the side of warning.

Ending:
- **Hang-up.** When the session is confirmed, the control Hangup is sealed and queued first, while the keys still exist. The local session (media, transport and keys) is then torn down at once, and a signaling Bye (Hangup) follows. Either message ends the partner's session. A slow broker never delays the local teardown.
- **Best effort.** Bye, Candidates and CandidateEnd are best effort. When the outgoing queue is full or a broker refuses them, they are dropped without failing anything (essential messages that overflow the queue fail the attempt with PLATFORM_RESOURCE_EXHAUSTED). The partner's own timeouts end its side. Hello, Offer and Answer are essential: if one cannot be sent, the attempt fails with the sending error. The exception is a restart (an Offer or Answer with `iceRestart`, section 4): it is best effort, because a call that is already up must not end over a broker outage, and its timers and the reconnect budget recover a lost one.
- **Failure.** A phone whose attempt fails tells the partner with Bye (Failure), or with Bye (Incompatible) for a major version mismatch, unless the failure was itself caused by the partner's Bye.
- **Resource limits.** The session's input queues are bounded: 64 person commands, 32 timers, 1,024 network and engine events, and 64 outgoing signaling messages. An overflow fails the attempt with PLATFORM_RESOURCE_EXHAUSTED instead of losing events silently.

### 3.1 Application Handshake (ADR-060, ADR-062)

The handshake is hybrid: classical X25519 and post-quantum ML-KEM-768 (NIST FIPS 203) together, so its keys stay secret as long as either one is unbroken. Someone who records a call today and later has a large quantum computer must still break ML-KEM to read it.

It runs as three Handshake frames on the control channel, with frame counters 0, 1 and 2 in each direction. The handshake has its own major version, **2**, separate from the protocol version that pairing and signaling use:

| Message | Sender | Body |
|---|---|---|
| Init (1) | initiator (offerer) | type, major (2), minor, e_i (X25519, 32 bytes), n_i (32 random bytes), ek_i (ML-KEM-768 encapsulation key, 1184 bytes) |
| Response (2) | responder | type, major (2), minor, e_r, n_r, ct_r (ML-KEM-768 ciphertext for ek_i, 1088 bytes), Sig_r(TH) (Ed25519, 64 bytes) |
| Finish (3) | initiator | type, Sig_i(TH2) |

The largest message (Init, 1251 bytes) fits a 4 KiB control frame.

- **D(x)** = SHA-256(L(`nook/v2/session/kem`, x)) turns the ML-KEM key and ciphertext into 32-byte transcript fields.
- **TH** = SHA-256(L(`nook/v2/session/transcript`, major ‖ initiator minor ‖ session nonce (16) ‖ initiator DTLS fingerprint ‖ responder DTLS fingerprint ‖ S_i signing ‖ S_i agreement ‖ S_r signing ‖ S_r agreement ‖ e_i ‖ n_i ‖ D(ek_i) ‖ e_r ‖ n_r ‖ D(ct_r))). All fields have fixed sizes.
- **TH2** = SHA-256(L(`nook/v2/session/transcript-final`, TH ‖ Sig_r ‖ responder major ‖ responder minor)). The responder's version is therefore authenticated by the initiator's signature.
- Signatures are made over L(`nook/v2/session/sign/responder`, TH) and L(`nook/v2/session/sign/initiator`, TH2). They are made with the identity signing keys pinned at pairing.
- **K_kem**: the responder runs ML-KEM.Encaps(ek_i) and the initiator ML-KEM.Decaps(ct_r).
  - Before encapsulating, the responder runs the FIPS 203 section 7.2 check on ek_i: correct length, and every coefficient below q = 3329. A key that fails the check fails the handshake.
  - A wrong ciphertext of the right length decapsulates to an unrelated key (implicit rejection), and the handshake then fails.
- **ms** = HKDF-SHA256(ikm = DH(e_i, e_r) ‖ DH(e_i, S_r) ‖ DH(S_i, e_r) ‖ K_kem ‖ relationship secret, salt = TH, info = L(`nook/v2/session/handshake`)).
  - TH holds D(ek_i) and D(ct_r), so the combined secret is bound to that exact ML-KEM exchange. This follows the same pattern as Signal's PQXDH.
- The direction keys are HKDF(ms, salt = TH2, info = L(`nook/v1/session/key/initiator`)) and the same with `responder`.
- Each channel key is HKDF(direction key, info = L(`nook/v1/session/channel-key`, channel id)).
- Each **media key** is HKDF(direction key, info = L(`nook/v2/session/media-key`)). See section 3.2.

Properties:
- **Bindings:** the session is bound to the signaling exchange (session nonce) and to the exact transport (both DTLS fingerprints). It is bound to both identities, to the pairing (relationship secret) and to the ML-KEM exchange (both digests are signed).
- **Forward secrecy:** the ephemeral X25519 and ML-KEM keys give forward secrecy. Each is zeroed as soon as the keys are derived.
- **Harvest now, decrypt later:** someone who records a call and later breaks X25519 still needs K_kem, so they must also break ML-KEM-768.
  - Authentication still uses Ed25519. A quantum attacker would have to forge signatures during the call itself, which is outside the threat model today.
- **No downgrade:** a v1 handshake (from a phone that has not updated) is refused with PEER_INCOMPATIBLE_VERSION on both phones, with no security notice. Nook never falls back to a handshake without ML-KEM, so an attacker cannot strip the post-quantum half.
  - Init and Response from another major are recognised from their second byte, before their size is checked, so a future layout is also reported as a version mismatch.
- **Known-answer tests:**
  - The key schedule's vectors are frozen in SessionKeyScheduleTest and reproduced by the independent script tools/vectors/session_m4.py.
  - ML-KEM-768 is checked against NIST's ACVP vectors in MlKemKnownAnswerTest: key generation, encapsulation, decapsulation including implicit rejection, and the encapsulation key check.
- **Failures:** any other unexpected, malformed or unverifiable message fails with CRYPTO_HANDSHAKE_FAILED. It is never retried silently.

### 3.2 Media Frame Encryption (ADR-062)

Every audio and video frame is encrypted end to end under the session's media keys. This is on top of WebRTC's own DTLS-SRTP, whose key exchange is classical.

- **Keys:** each phone encrypts its own frames with its sending media key and decrypts the partner's with its receiving media key.
  - The two directions never share a key.
  - The keys are fresh for every call.
- **Algorithm:** AES-GCM per frame, using libwebrtc's FrameCryptor as shipped in stream-webrtc-android 1.3.10.
  - The library derives a 128-bit AES key from each 32-byte media key with PBKDF2-SHA256.
  - The frame's IV is built from the SSRC, the RTP timestamp and a per-sender counter.
  - The codec's small header is authenticated as associated data, not encrypted: 1 byte for Opus, 10 bytes for VP8 key frames and 3 for other VP8 frames, none for VP9 or AV1.
- **Interop parameters** (as the library implements them; both phones run the same build): PBKDF2 salt `nook/v2/media-frame`, key index 0, one key per direction, no ratchet. Per the library's source (not yet checked on the wire), each encrypted frame ends with a trailer of the 12-byte IV, one byte for the IV length and one byte for the key index.
- **Codecs:** video negotiation leaves out H.264, because this library build cannot reliably decrypt H.264 frames. A local or remote description whose video section offers H.264 is refused (CRYPTO_MEDIA_PROTECTION_FAILED).
- **Audio:** each phone asks for constant-bitrate Opus (`cbr=1` on the Opus fmtp line) in its own description and applies the same to the partner's before using it, so encrypted packet sizes do not follow speech.
- **Transport:** DTLS-SRTP with AES-GCM suites offered and preferred (the library cannot remove the classic AES-CM suite; two Nook phones negotiate GCM), and encrypted RTP header extensions (RFC 6904), negotiated in both descriptions.
- **Before the keys:** every sender with a track and every receiver gets an enabled cryptor before the first offer, and transceivers a remote description creates get one as soon as it is applied. Until the session's keys are installed (after the handshake, before Finish or Ready leaves), each phone's cryptors hold random placeholder keys that only it has, so a frame sent early cannot be decrypted by anyone. A sender without a track sends nothing and never gets a track later. Cryptors are never disabled; on hang-up the peer connection goes first.
- **Failures:**
  - Keys that cannot be installed end the call with CRYPTO_MEDIA_PROTECTION_FAILED, as a security event.
  - A frame this phone cannot encrypt ends the call the same way.
  - A partner frame that fails authentication is dropped, never played. If no partner frame has authenticated within 15 seconds of connecting, or partner frames fail for 5 seconds while the path works, the phone counts inbound packets for 2 more seconds: packets that arrive and still do not authenticate end the call the same way. No packets at all (a path outage, or a partner whose microphone produces nothing) is not a security event; "Post-quantum encrypted" simply stays off.
  - Partner media that turns from passing to failing more than 8 times in a call (forged frames mixed into real ones) ends it the same way.
- **Duration:** a call ends after 12 hours (frame IVs use RTP timestamps, which wrap after about 13.3 hours for video).
- **Library settings:**
  - No key ratcheting.
  - No unencrypted "magic bytes" pass-through.
  - No SIF trailer.
  - Native logging off, because this build logs keys at INFO level.

## 4. Channel Frame Layout

Every data-channel message is one frame with a 12-byte header:

| Byte(s) | Field |
|---|---|
| 0 | frame version (1) in the high nibble, kind in the low nibble: 0 = handshake, 1 = sealed |
| 1 | flags, must be 0 |
| 2 to 9 | counter, signed 64-bit big-endian, never negative |
| 10 to 11 | body length, unsigned 16-bit |

A sealed body is XChaCha20-Poly1305 output: a 24-byte random nonce, then the ciphertext and the 16-byte tag. It is sealed under the sender's channel key, with associated data L(`nook/v1/session/frame`, channel id ‖ header).

Counters:
- Each channel has its own counter in each direction.
- Handshake frames use 0, 1 and 2. Sealed frames start again at 0 under their own keys.

Receivers authenticate first, then check replay, so a forged counter never moves the window:
- on ordered, reliable channels the counter must be exactly the next one;
- on the others a 64-entry sliding window applies.

A failure ends the session: CRYPTO_AUTHENTICATION_FAILED or SIGNALING_REPLAY_REJECTED.
- Since minor 1 the control and chat channels carry traffic; both are ordered and reliable, so any replay on them is fatal.
- Since ADR-090 the overlay channel carries live reactions. It keeps the rule: a frame that fails authentication or the 64-entry window ends the session, as on every channel (the sender's bound of section 9 keeps honest traffic far inside the window). Since ADR-106 the location channel carries live location (section 15.1) under the same rule: a frame that fails authentication or the 64-entry window ends the session, as on the overlay channel (the session's own bound of 4 location frames a second, burst 8, keeps honest traffic far inside the window). Latest-wins is applied above the channel, by the share's sequence number, never by dropping replays at this layer.

Sending:
- Back-pressure is checked before a frame is sealed, so a full buffer never uses up a counter.
- The control channel's buffer limit is 256 KiB; bulk channels allow 1 MiB.
- Informational control messages (Media, Ping, Pong) are skipped while the buffer is full. If Ready or Caps cannot be sent, the attempt fails: a skipped Caps would make the partner treat this phone's later feature messages (Watch, section 5.1) as an attack.
- Watch (type 7) is never skipped and never paced behind media: when the buffer is full the sender is told Busy and retries (20 times, 25 ms apart) before giving the message up; the watch session's heartbeats repair a message given up. Watch shares the session loop's outbound queue (64 entries) with chat and transfer frames, so a command can wait behind them; this is a known limit (ADR-075).

| Channel | Id | Max frame | Ordered | Reliable |
|---|---|---|---|---|
| control | 0 | 4 KiB | yes | yes |
| chat | 1 | 4 KiB | yes | yes |
| transfer | 2 | 16 KiB | yes | yes |
| stream | 3 | 16 KiB | no | yes |
| overlay | 4 | 4 KiB | no | no |
| location | 5 | 4 KiB | yes | no |
| history | 6 | 16 KiB | yes | yes |

Larger logical messages are split by the layer above. A frame larger than its channel's maximum is rejected before any allocation (PROTOCOL_OVERSIZE).

## 5. Control Channel Messages

Implemented in v1.0 (M4), as type byte then body:
- **Ready (1):** key confirmation (section 3, step 8).
- **Caps (2):** app version code (u32), protocol minor (u8), feature bits 0 to 31 (u32), then, only to a partner on minor 2 or later, feature bits 32 to 63 (u32; the extension, ADR-107, rules below the bit list). Feature bits (ADR-063): bit 0 means this phone encodes and decodes AV1 in hardware (stated but unused: AV1 is refused under frame encryption), and bit 1 means the same for VP9. Bits 2 to 15 are reserved for video codecs. Bit 16 (ADR-066) means this phone speaks shared sync format 1 (section 12.4): the partner sends Shared chat messages only on a session where it was announced, and the bit belongs to that session. Bit 17 (ADR-068) means this phone speaks attachments (chat types 8 to 10 and the transfer channel); bit 18 (ADR-070) means it speaks stickers (chat type 11); bit 19 (ADR-071) means it speaks history checks (chat type 12, section 16.1); bit 20 (ADR-072) means it speaks partner-assisted restore (chat type 13, section 16.2); bit 21 (ADR-073) means it speaks restored attachments and stickers (section 16.3); bit 22 (ADR-075) means it speaks Watch Together in Sync mode (control type 7, section 5.1); bit 23 (ADR-076) means it speaks Stream mode (the stream channel, section 8); bit 26 (ADR-087) means it speaks Together signals (chat type 14, section 14.1); bit 27 (ADR-090) means it speaks live reactions on the overlay channel (section 9), which both phones must announce. Bit 28 (ADR-101) means it speaks capture notices (chat type 15, section 6.2); it was reserved for Private calls and left unused by ADR-096. Bit 30 (ADR-104) means it speaks buddy backup (chat type 16, section 16.5): type 16 is sent and accepted only on a session where the partner announced it, and a buddy blob moves only on such a session. Bit 31 (ADR-106) means it speaks live location on the location channel (section 15.1), which both phones must announce: a phone never sends a location frame to a partner whose Caps lacked it, and a location frame from a partner that did not announce it is a security failure of the session. Bit 29 (ADR-103) means it speaks the restore's collection phase and scope (restore types 8 to 13, section 16.4), which both phones must announce. One bit has one meaning on every build: core:protocol's `ProtocolFeaturesTest` refuses two features on the same bit. Bit 25 (ADR-086) is also a choice: it is set only with bit 24, on Android 9 or later, and while this person keeps "Receive short messages while Nook is closed" on; the partner sends SmallChat (section 17.1) only while the last session it saw announced both, and only while its own person shares "Send short messages to a closed Nook". Bit 24 (ADR-083) is a choice rather than code: when the session starts, this phone's Companion Link is on and running, notifications are allowed for Nook and message notifications are not hidden, so a mailbox Waiting would reach a notification. The partner sends Waiting only while the last session it saw announced it, and this bit never widens what either phone accepts. It is announced once per session: a change during the session reaches the partner at the next one, and until then Waiting frames may arrive that show nothing. All other bits are reserved: they are sent as 0 and ignored on receipt. Bit 32 (ADR-113, the first bit of the extension below) means this phone speaks on-screen text (overlay type 2, section 9.2); it needs bit 27, and type 2 is sent only to a partner that announced both. Bit 33 (ADR-117, in the extension) means it speaks live location's part 2: location over the mailbox (kind 14, section 17.1) and Find each other (location types 5 and 6 and update mode 3, section 15.2); it is meaningful only with bit 31. A phone sends a mailbox Location only to a partner whose last session announced bits 31, 33 and 24, takes one only from a partner whose last session announced 31 and 33, and a Find message or Find update on a session whose partner did not announce bit 33 turns location off for that session. Bit 34 (ADR-118) means this phone speaks listen together and looking at photos together (watch types 12 to 17 inside control type 7, section 5.1), which both phones must announce together with bit 22: those types are sent only to a partner that announced both on the current link and are unknown types from any other. Bit 35 (ADR-119, in the extension) means it speaks the call extras on the overlay channel (types 3 and 4, section 9.3), which both phones must announce together with bit 27: a phone never sends type 3 or 4 to a partner whose Caps of the session lacked it, and type 3 or 4 from such a partner is malformed (the overlay goes off for that session). Bits 33, 34 and 36 to 63 are reserved. The partner's bits order the next call's video codecs (CALL_QUALITY.md section 4.2); an older build sends 0, which counts as software.
  - **Extension (minor 2, ADR-107).** A phone holds all 64 bits as one value. Bits 0 to 31 keep their meaning and travel in every Caps; bits 32 to 63 travel only in the trailing u32 (big-endian, bit 32 is its least significant bit). Caps is therefore 10 bytes (short form) or 14 bytes (long form), type byte included.
  - **Who gets which form.** The partner's minor is known before Caps: it is in the authenticated handshake (Init and Response carry it, TH binds the initiator's and TH2 the responder's), which completes before Ready, and Caps is sent only after Ready. A phone writes the long form when the lower of its own minor and the partner's handshake minor is at least 2, always, even when bits 32 to 63 are all zero, so the size never says which features are on. To a partner on minor 1 or older it writes the short form and drops bits 32 to 63 (they are masked off, never clamped). A minor-1 phone therefore never sees the long form, and a feature on bits 32 to 63 is simply absent on such a session.
  - **Receiving.** From a partner on exactly this phone's minor (2) Caps is exactly 14 bytes: such a partner always writes the extension, so the 10-byte short form or 11 to 13 bytes from it is PROTOCOL_TRUNCATED, and anything after the extension is PROTOCOL_TRAILING_BYTES; either ends the session like any malformed control message. One value therefore has one encoding, and a dropped extension can never read as "bits 32 to 63 off". From a partner on minor 1 or older only the short form is valid. From a newer minor the extension is required too (every sender at minor 2 or later writes it), and anything after it is skipped (the rule below). An older build that did get a long form would skip the extension the same way, as a known type with trailing fields from a newer minor; it never needs to.
  - **The Caps minor byte** states the sender's minor for information; the session decides by the handshake minor, which is authenticated before any sealed frame.
- **Media (3):** flags byte; bit 0 is microphone on, bit 1 is camera on.
- **Ping (4) / Pong (5):** 64-bit token.
- **Hangup (6).**
- **Watch (7):** the rest of the frame is one Watch Together message (section 5.1), 1 to 4,043 bytes. Sent and accepted only on a session where both phones announced Caps bit 22; a Watch frame from a partner that did not announce it ends the session as a security failure.

A type unknown to this build is ignored only when the sender's minor version is newer (learned from the handshake). Otherwise it ends the session.
- From a newer minor, known types may also carry extra trailing fields, and Media may carry extra flag bits. Both are skipped, never copied.
- From the same or an older minor, a known type must have exactly its size and its defined bits.

Planned for later milestones (types assigned when implemented):
- **Presence:** foreground, background, in-call, in-movie, cover active.
- **Capabilities extensions:** supported watch modes (Stream mode, M8), maximum chunk size.
- **LanguageHint:** preferred audio and subtitle language tags (optional match).
- **QualityHint:** bandwidth and cover-mode adjustments.

### 5.1 Watch Together Messages (M7, ADR-075)

Carried inside control type 7, so they ride the control channel's sealing, counters and replay protection. Every watch payload is padded to exactly 320 bytes before it is carried (u16 length, the message, then zeros that must be zero; anything else is malformed), so a frame's size does not tell an observer which message it is. The first byte of the message is the watch type; integers are big-endian; instants are the sender's monotonic clock in nanoseconds (i64, never wall time); positions are media milliseconds (i64, 0 to 86,400,000); speeds are per mille (u16, 250 to 2,000); the watch id is 8 random bytes chosen by the proposer. Every message has exactly its size: trailing bytes, an unknown type or an out-of-range field is malformed, and the receiving phone ends the watch session (not the call).

| Type | Message | Body after the type byte |
|------|---------|--------------------------|
| 1 | Propose | id 8, file size i64 (1 to 2^40), fingerprint 32 (section 8.1), duration i64 (milliseconds, 0 when unknown, at most 86,400,000), name length u8 (1 to 200), name (strict UTF-8) |
| 2 | Accept | id 8 |
| 3 | Decline | id 8, reason u8 (1 NotNow, 2 DifferentFile, 3 Busy) |
| 4 | Ready | id 8, position i64 |
| 5 | Command | id 8, seq u32, action u8 (1 Play, 2 Pause, 3 Seek, 4 Speed), position i64, instant i64, speed u16 |
| 6 | State | id 8, seq u32 (the last applied), playing u8 (0 or 1), position i64, instant i64, speed u16 |
| 7 | Buffering | id 8, position i64 |
| 8 | End | id 8, reason u8 (1 Left, 2 Finished, 3 FileLost) |
| 9 | ClockPing | token i64, t0 i64 |
| 10 | ClockPong | token i64, t0 i64 (echoed), t1 i64 (ping received), t2 i64 (pong sent) |
| 11 | Propose, Stream mode (M8, ADR-076) | as type 1; only the proposer has the file, and the partner reads it over the stream channel (section 8). Sent only when both phones announced Caps bit 23 |
| 12 | Propose, listen track (ADR-118) | as type 1, then mode u8 (0 Sync, 1 Stream; Stream also needs Caps bit 23), set id 8 (the leader's, one per playlist), index u8, count u8 (1 to 50, index below count) |
| 13 | ListenSkip (ADR-118) | id 8 (the current session), step u8 (1 Next, 2 Previous) |
| 14 | ViewPhotos (ADR-118) | view id 8, total u8 (1 to 30), offset u8 (below total), count u8 (1 to 16, offset + count at most total), count × 16-byte attachment identifiers |
| 15 | ViewReply (ADR-118) | view id 8, answer u8 (1 Join, 2 NotNow) |
| 16 | ViewFrame (ADR-118) | view id 8, seq u32, index u8 (below 30), zoom u16 (per mille, 1,000 to 5,000), pan x u16 and pan y u16 (each 0 to 20,000, meaning −10,000 to 10,000 per ten thousand of the furthest pan at that zoom) |
| 17 | ViewEnd (ADR-118) | view id 8 |

Rules (core:protocol `WatchCodec`, core:media `WatchSession`):
- **Sync mode only in M7.** The proposer leads the shared timeline; the other phone follows. Accept is sent only when this phone's own copy has the same size and fingerprint; otherwise Decline DifferentFile.
- **Gating.** Sent and accepted only when both phones announced Caps bit 22; a Watch frame on a session where either phone did not is a security failure of the session.
- **Phases.** Ready, Command, State and Buffering are valid only in an accepted session. One that arrives while this phone is only invited is never obeyed: the invitation lapses (Decline NotNow); while running, a sequence number more than 1,024 above the highest seen ends the watch session. Decline is valid only while inviting; End withdraws an unanswered invitation silently. Such traffic for a session this phone does not have (or has ended) is answered with End Left, so a partner whose End was lost while apart stops too.
- **Crossed invitations.** When both phones propose at once, the invitation with the smaller id (unsigned byte order) stands on both: the other phone withdraws its own with End and shows the partner's invitation.
- **Timeouts.** An invitation lapses after 2 minutes, preparing after 60 seconds, and a session without a connection after 5 minutes. While connected, a partner silent for 10 seconds (it sends State every 2 seconds) ends the session. While the session's path is degraded or reconnecting (ADR-081) a phone sends State every 4 seconds but no clock pings or Ready resends, and silence does not end the session; the path's return, or a new connection, gives a fresh 10-second grace. Silence ends the session after 180 seconds on one connection, and after 8 minutes across new connections, however the path behaves.
- **Clock.** Each phone pings five times, 400 ms apart, once the session is accepted, then once every 30 seconds, and five times again after any instant it could not map; a ping is answered only inside an accepted session. The offset is the NTP estimate of the lowest round-trip sample of the last eight, none older than two minutes or with a round trip over three seconds; the echoed t0 must equal the one this phone sent with that token. Every instant a phone sends is its monotonic clock plus a random shift fixed for the session (below 2^48 ns), so the partner learns clock differences but never this phone's uptime. Ready waits for one sample (at most five seconds).
- **Ready** carries the position the player opened at (informational; the first Play names where the film starts). It is resent every second until the session starts, so a lost Ready never strands both phones.
- **Commands.** A command names the position the timeline has at its instant; the instant is the issuer's now plus half the best round trip plus 100 ms (150 to 800 ms). The receiver maps the instant to its own clock and acts then, or at once, ahead by the lateness, when it has passed. A mapped instant more than 5 seconds in the past or more than 5.8 seconds ahead is never honoured as given: the command acts on arrival and the clocks are measured again. Every command carries the session speed, which the receiver adopts with it; speed changes take effect at the instant. The first Play, which the leader issues once both phones are Ready, starts three seconds out (the countdown) at position 0, or at the position the leader's person chose to resume from (ADR-105); the receiver needs nothing new, as it parks at any command's position before its instant.
- **Order.** seq is a Lamport counter: a phone issues max(seen) + 1. A command applies only when (seq, issuer) is greater than the last applied, the leader winning an equal seq, so concurrent commands converge on the same winner on both phones within one round trip.
- **State** every 2 seconds in an accepted session (not while preparing or disconnected, and never between a command and its instant, when the player still shows the old position). A State whose instant is before the receiver's last applied command took effect, or more than 10 seconds old, is ignored. One with a greater seq than the receiver's last applied repairs a lost command by adopting the sender's state (also for a follower still preparing because the start was lost); one with a smaller seq is stale and ignored; the follower also adopts the leader's play state and speed when they disagree for more than 1.5 seconds after the last command. The follower corrects drift from it: under 40 ms nothing; 40 to 300 ms a speed nudge of 1 to 5 percent (proportional, until under 15 ms); beyond 300 ms a seek, at most once every 2 seconds.
- **Buffering.** A phone whose player stalls for more than 0.9 seconds sends Buffering and a Pause; when it is ready again it sends Play from the stalled position, one second further out than usual, so both resume together, unless a newer command (a seek, a pause, a play) was applied meanwhile, which then stands.
- **Link loss** pauses locally; the watch session survives a reconnect (a new epoch), realigns the clock and resumes on a person's Play; a session lost while preparing prepares again. An invitation does not survive a link loss. An End or Decline written while apart is sent on the next connection.
- **Out of sight.** A phone on which Nook is not in front never starts playback by itself (the countdown waits, a stall does not resume), pauses both when anything else starts it, and so answers a partner's Play with Pause until Nook is in front again. One exception (ADR-118): while a listen-together playlist runs, the session's file is one of its tracks and its "Listening together" foreground-service notification is verified on screen (notifications on, its channel not blocked, the notification among the app's active ones), the phone counts as in front; without it the rule holds.
- **End** stops the session on both phones. No message carries anything about the file's content beyond its name, size, duration and fingerprint.

Listen together and photo viewing (ADR-118, Caps bit 34; core:protocol `TogetherWire`, core:media `ListenPlaylist`, `ListenFollow` and `PhotoMirror`):
- **Gating.** Types 12 to 17 are sent only when both phones announced Caps bits 22 and 34 on the current link. From a partner that did not announce bit 34 they are unknown types (malformed), which end the watch session. A minor-1 partner never sees bit 34 (ADR-107). Types 13 to 17 never reach the watch session's state machine.
- **Listen together.** Every track is one ordinary watch session under the rules above (Sync or Stream mode), offered with type 12. A phone that joined a playlist takes later tracks of the same set id without asking again: Stream mode at once; Sync mode only with its own copy of the same size and fingerprint, otherwise Decline DifferentFile, and the leader skips that track (at most as many skips in a row as tracks). ListenSkip is honoured only by the leader, only for its current session and at most once a second; a move ends the current session as End Finished, then the next track's Propose follows on the same ordered channel. A partner waiting more than 30 seconds for the next track leaves the playlist.
- **Photos.** ViewPhotos pieces go in order (a set of 17 to 30 takes two); a piece out of order or of another set is dropped and a partial set lapses after 10 seconds. One set at a time: an offer while one is open is answered NotNow; crossed offers resolve as crossed invitations (the smaller id stands). Only the offering phone sends ViewFrame, at most one every 66 ms (latest wins) and again every 2 seconds while nothing moves; a frame from the other phone, or of an index outside the set, ends the set (ViewEnd). A frame with a seq not above the last is ignored. The follower closes after 10 seconds without a frame; an unanswered offer lapses after 2 minutes; a lost link ends a set. Only attachment identifiers of photos both phones may show as ordinary media are offered, and each phone looks every identifier up in its own vault, never showing view-once, sender-protected or disappearing media (INTIMATE_MEDIA_PROTECTION.md).

## 6. Chat Channel Messages

Chat travels on the Chat channel (section 4) of any confirmed Nook session: a quiet session (ADR-065) or a call. Each chat-channel payload is sealed under the session's chat key with strictly increasing counters, like every channel frame. Inside it sits the chat ratchet layer (section 6.1), and inside the ratchet the messages below (section 6.2).

Message, Edit, Delete-request, Reaction, Receipt (delivered, read), Typing, DisappearTimerUpdate, ViewOnceConsumed, AttachmentOffer. Message (with an attachment) and AttachmentOffer carry a capture-protected flag (FR-MEDIA-19, ADR-059): set by the sender, always set for view-once, and honoured by the receiver with the secure window flag while the item is shown. All carry a globally unique message identifier generated as a time-sortable random identifier by the sender, so receivers de-duplicate with the database uniqueness constraint (O(log n); M5 keeps no separate in-memory cache, since every message is stored in the same transaction anyway). Message state machine for outgoing: Queued, Sending (not used in M5), Sent (handed to a session; not yet confirmed), Delivered (stored on the partner's phone), Read (only after Delivered), Failed (with reason: the message cannot be encoded, or the partner it was written for was removed). Transitions are monotonic and idempotent.

**Quiet sessions (ADR-065).** While Nook is open on both phones, a data-only session carries chat without ringing: RoomHello (section 2.3) announces one, the partner's phone joins without a prompt, and roles, glare and the handshake are those of section 3. A phone joins only while it wants quiet sessions itself (open, listening, no call, and presence shared or the chat on screen). A call Hello replaces a quiet session and rings; a RoomHello under the attempt's own nonce is the partner's join; a RoomHello under another nonce while a session is confirmed starts the liveness probe, and one that arrives while this phone's own announcement is unanswered follows the glare window. An announcement nobody joins ends after 60 seconds. A quiet session never changes the audio route or the camera, and the call screen's commands never reach it.

**Pairing scope.** Chat belongs to one pairing. Removing or replacing the partner erases the ratchet records, fails every message still queued for that partner and restarts the read and change markers, in the same transaction. Nothing created before the current pairing began is sent, changed, reacted to or acknowledged, and an incoming message never sorts before it.

### 6.1 Chat Ratchet Layer (M5, ADR-064)

Every chat-channel payload (at most 4,044 bytes, the 4 KiB frame less header, nonce and tag) starts with a type byte:

| Type | Name | Layout |
|------|------|--------|
| 1 | Bundle | flags (u8: bit 0 needSession), registration id (u32, 1..16383), identity key (33 bytes), signed pre-key id (u32, at most 2^24 - 1), signed pre-key (33), its signature (64), Kyber pre-key id (u32, at most 2^24 - 1), Kyber pre-key (ML-KEM-1024, 1,569 bytes), its signature (64), one-time pre-key flag (u8 0 or 1), then when 1: one-time pre-key id (u32, at most 2^24 - 1) and key (33). Nothing may follow. |
| 2 | Fragment | flags (u8: bit 0 last, bit 1 first; a single piece sets both), length (u16, 1..4,040), data. A start while an envelope is open, or a continuation with none open, ends the session (the channel is ordered and reliable, so this is a broken or hostile sender). |

Unknown types from a newer minor are ignored; from the same or an older minor they are a protocol error. The envelope's kind byte (below) is not versioned: an unknown kind is refused from any minor, so a newer minor must not add one without a capability check.

- **Poison input ends the session** (ADR-060). Everything on this channel is already authenticated by the session, so a frame that does not parse, a spliced or oversized envelope, an envelope that does not parse and a decrypted message that does not decode (from the same or an older minor) can only come from a broken or hostile peer. The session ends as a security failure, shown as a safety notice. Neither phone joins or keeps the quiet session going on its own after that: the phone that saw the failure joins again only once Nook is opened again, and the partner's phone backs off as after any failure.
- **Local limits are not attacks.** A bound of this phone's own (more than 32 frames of a session whose link is not known yet) ends chat in that session without a safety notice: a quiet session ends plainly and is replaced, and a call goes on without chat. The same holds when the chat channel alone closes under a call; under a quiet session it is a failure that backs off, and before confirmation it fails the attempt like any channel.
- **Authentication failures.** A ratchet message that fails authentication is dropped; crossing session restarts produce a few honestly. Three in a row ask the partner for a new ratchet session; eight in one Nook session end it as above. libsignal reports an envelope whose inner serialized message does not parse in the same way, so such an envelope counts as an authentication failure, not as poison at once.
- **Sending.** Nothing but the Bundle is sent before the partner is ready: its Bundle arrived and (responder) this phone has a session the offerer did not ask to replace, or a message from the partner decrypted. Once a message's first fragment has left, its remaining fragments follow on the same session however long the channel stays full; only the first may be given up (after 5 seconds of Busy). A send the session loop could not take within 5 seconds is reported Busy while the session is up and is tried again, never Closed. If a later fragment still cannot leave (the session or its chat channel ended), chat ends in that session without a safety notice; the partner discards the half envelope with it. Bundles wait for room in the same way, and count towards the limit below only once they have left.
- **Opening late.** Chat opens when the session's link is known, the pairing is readable and storage is unlocked. A phone that could not open chat at the start of a session (locked) and opens it part-way skips fragments until one starts an envelope, and asks for a new ratchet session (needSession), because it may have missed the partner's Bundle. A storage retry runs as one job, every 2 seconds while that session lasts.
- **Envelope.** Fragments are joined (at most 16 KiB, then the session ends as above) into one envelope: a kind byte (1 PreKey message, 2 Signal message) followed by libsignal's serialized ratchet message.
- **Sessions.** On every confirmed Nook session both phones send a fresh Bundle. needSession is set when the sender has no usable ratchet session. The offerer (section 3) starts a session from the partner's Bundle (PQXDH: X25519 plus ML-KEM-1024) when it has none, the partner asked for one, or its own last decryption found no session. It then sends one Typing(false) message, so the partner's phone builds its side even with nothing queued. That message says nothing about typing (it is the state the partner already shows) and is sent whatever the sharing setting.
  - A phone without a usable ratchet session, or opening late, sets needSession on its Bundle. The responder answers any Bundle with needSession set by sending a fresh Bundle, because one-time pre-keys work once, and becomes ready only when the new session's first message decrypts.
  - At most 4 Bundles sent each way per Nook session; the responder ignores Bundles beyond 4, the offerer beyond 8.
- **Post-quantum only.** A ratchet session below version 4 (PQXDH) is refused and deleted. libsignal 0.110 also runs its sparse post-quantum ratchet (SPQR, the "triple ratchet") by default. Measured evidence: a ping-pong message is 105 bytes, against 72 without it. This is an observation of the library's behaviour, not a protocol guarantee of Nook's.
- **Trust.** The partner's ratchet identity key is pinned the first time it arrives. It only ever arrives inside a session that the pairing keys authenticated. A different key later fails closed (CRYPTO_IDENTITY_CHANGED, shown as a safety notice).

### 6.2 Chat Messages inside the Ratchet (M5)

Plaintexts are padded to the buckets 256, 1,024, 4,096 or 10,240 bytes (u16 length, the message, then zeros that must be zero) before encryption. The first byte is the type:

| Type | Name | Fields |
|------|------|--------|
| 1 | Text | id (16), sent time (i64 ms), flags (bit 0 capture-protected), reply flag (u8), [reply id (16)], disappear seconds (u32, at most 28 days), body (u16 length, UTF-8, at most 8,192 bytes) |
| 2 | Edit | target id (16), edited time (i64), body (u16 length, at most 8,192 bytes) |
| 3 | Delete | target id (16), time (i64) |
| 4 | Reaction | target id (16), time (i64), emoji (u8 length, at most 32 bytes; empty removes) |
| 5 | Receipt | kind (1 Delivered, 2 Read), count (u8), ids (16 each). Delivered: 1 to 64 ids. Read: exactly 1, cumulative. |
| 6 | Typing | active (u8 0 or 1) |
| 7 | Shared | payload (u16 length, 1 to 8,000 bytes): one shared sync message (section 12.4). Sent only on a session where the partner announced Caps feature bit 16 (ADR-066). |
| 8 | Attachment | id (16), sent time (i64), flags (bit 0 capture-protected, bit 1 view-once; view-once requires capture-protected), reply flag (u8), [reply id (16)], disappear seconds (u32, at most 28 days), kind (u8: 1 photo, 2 video, 3 voice note, 4 file), size (u64, 1 to 2^31 bytes), media type (u8 length, 3 to 64 bytes of lower-case `a-z 0-9 . + - /` with exactly one `/`), content hash (32: SHA-256 of the plaintext), transfer key (32), width (u16), height (u16), duration (u32 ms, at most 24 hours), thumbnail (u16 length, at most 4,096 bytes), caption (u16 length, at most 1,024 bytes of UTF-8), name (u8 length, at most 128 bytes of UTF-8 without `/`, `\` or control characters; files only, empty for other kinds) |
| 9 | ViewOnceOpened | target id (16), time (i64): the recipient opened the sender's view-once item |
| 10 | DisappearTimer | seconds (u32, 0 off, at most 28 days), time (i64): the chat's default timer for new messages; the latest time wins |
| 11 | Sticker | id (16), sent time (i64), flags (bit 0 capture-protected, bit 1 sensitive; sensitive requires capture-protected), reply flag (u8), [reply id (16)], disappear seconds (u32, at most 28 days), format (u8: 1 static, 2 animated), size (u32: static 1 to 300 KiB, animated 1 to 1.5 MiB), content hash (32: SHA-256 of the canonical WebP bytes, the sticker's identity), transfer key (32), width (u16, 1 to 512), height (u16, 1 to 512), frames (u16: static exactly 1, animated 1 to 120), duration (u32 ms: static 0, animated 1 to 6,000), tag count (u8, at most 3), tags (u8 length, 1 to 32 bytes of UTF-8 without control characters, each). No pack reference is sent (ADR-070). |
| 12 | History | payload (u16 length, 1 to 8,000 bytes): one history check message (section 16.1). Sent and accepted only on a session where the partner announced Caps feature bit 19 (ADR-071); received on any other session it is dropped. |
| 13 | Restore | payload (u16 length, 1 to 9,000 bytes): one restore message (section 16.2). Sent and accepted only on a session where the partner announced Caps feature bit 20 (ADR-072); received on any other session it is dropped. |
| 14 | Together | payload (u16 length, 1 to 258 bytes): one Together signal (section 14.1). Sent only on a session where the partner announced Caps feature bit 26 (ADR-087); accepted before the partner's bits arrive, since sending it proves the partner read this phone's bit. |
| 15 | CaptureNotice | id (16), sent time (i64), kind (u8: 1 screenshot, 2 screen recording; any other value is refused from any minor). 26 bytes. The sender's phone noticed a capture of Nook while nothing on screen was secure (ADR-101, FR-MEDIA-11). Sent only on a session where the partner announced Caps feature bit 28; until the bits arrive, and to a partner without it, it waits in the outbox like an offer. Accepted from any session. Stored by the receiver as a System chat line under the same id and acknowledged with Delivered like a Text; a notice of a kind whose last line is under a minute old is acknowledged without a new line. Never covered by history checks, restore or the archive. |
| 16 | Buddy | payload (u16 length, 1 to 122 bytes): one buddy backup message (section 16.5). Sent and accepted only on a session where the partner announced Caps feature bit 30 (ADR-104); received on any other session it is dropped. |

Type 11 is sent only on a session where the partner announced both Caps feature bit 17 and bit 18 (STICKERS, ADR-070), and waits like an offer until the bits arrive. It needs no protocol minor change: a partner without bit 18 is never sent one. Types 8 to 10 are sent only on a session where the partner announced Caps feature bit 17 (ATTACHMENTS, ADR-068). Until the partner's feature bits for the session arrive, offers are passed over and sent again once the bits arrive; a ViewOnceOpened notice holds the changes queued behind it until then; the timer waits. To a partner known to lack the bit, offers and the timer wait for a later session and a ViewOnceOpened notice is passed over (that partner cannot have sent a view-once item), so the changes behind it go on.

Identifiers are 48 bits of the sender's clock in milliseconds, then 80 random bits. Each phone keeps its own identifiers strictly increasing. They are stored as 26 characters of Crockford base32, which sort like the bytes.

- **Delivered means stored** (HISTORY_AND_RESTORE.md). A Text is decrypted and stored in one database transaction, then acknowledged with Delivered. A duplicate is acknowledged again and never applied twice.
- **Bodies.** Text and Edit bodies are 1 to 8,192 bytes of strict UTF-8; text with no UTF-8 form (a lone surrogate) is refused before it is stored, never sent as Sent.
- **Read follows Delivered.** A Read receipt moves only messages already Delivered: a message the partner never stored stays in the outbox whatever the partner has read.
- **Sharing.** Typing and Read are sent only while the person shares "Typing and read receipts" (COUPLE_FEATURES.md section 4); when off, neither leaves the phone. The read position is still kept locally, and what was read while sharing was off is never reported later. Two exceptions carry no information: turning sharing off withdraws a "typing" this phone already sent (one Typing(false)), and a new ratchet session's first message is Typing(false) (section 6.1).
- **Re-sending.** The sender keeps a message Sent until that receipt arrives, and sends every message not yet Delivered again on the next Nook session. A message deleted before it was delivered is not sent; its deletion is. It sends them again in the same session when the partner's phone starts a new ratchet session.
- **Changes.** Edits, deletions and reactions carry their change time; the latest wins on both phones. They are sent on each session after the last one handed over (best effort, FR-CHAT-2).
- **Attachments (M6, ADR-068).** An Attachment is stored and acknowledged with Delivered like a Text; its file follows on the transfer channel (section 7) and has its own transfer state. The transfer key opens only that file's chunks. The thumbnail is the sender's tiny preview, shown blurred.
- **View-once.** A view-once item is consumed on the recipient's phone as its viewer opens, before anything is shown, and ViewOnceOpened is sent; the file is crypto-shredded when the viewer goes, however it goes, and any consumed item whose file is still there (the viewer was ended by a lock or a crash) is shredded after the next unlock (FR-MEDIA-7, ADR-069 point 10). The sender's phone shreds its own copy once the transfer is Done, or when ViewOnceOpened arrives if Done was lost, so a view-once item is never shown again on either phone.
- **Stickers (M6A, ADR-070).** A Sticker is stored and acknowledged like an Attachment, and its file moves on the transfer channel the same way, with the hash first (section 13). It is fetched without a tap (it is at most 1.5 MiB), but "Pause incoming media" holds it like any other item. The received bytes must be a WebP container whose own description (canvas, frame count, length, animated or not) equals the offer's; otherwise the item is corrupt, shredded and refused. A sensitive sticker is shown as a card until tapped and its message is capture-protected.
- **Disappearing.** A message with a timer disappears that long after it was written on the sender's phone and after it arrived on the recipient's (ADR-068 point 8), so an unread message can disappear unseen. Counting from the read is planned, not implemented. DisappearTimer sets the default both phones apply to new messages.

## 7. Transfer Channel (attachments, M6, ADR-068)

The offer is the chat Attachment message (section 6.2): it travels inside the ratchet with the content hash and a fresh transfer key. The file then moves on the transfer channel (id 2, ordered and reliable). Each payload is at most 16,332 bytes (a 16 KiB frame less header, nonce and tag) and starts with a type byte. The id is the attachment message's id.

| Type | Name | Direction | Layout |
|------|------|-----------|--------|
| 1 | Request | receiver to sender | id (16), first chunk (u32) |
| 2 | Chunk | sender to receiver | id (16), index (u32), flags (u8: bit 0 last), sealed length (u16, 17 to 16,016), sealed chunk |
| 3 | Ack | receiver to sender | id (16), next chunk (u32): every chunk below it is stored |
| 4 | Done | receiver to sender | id (16): the hash matched and the file is in the vault, or (a sticker) this phone already holds that hash and sends no Request. Done also proves the offer is stored: the sender marks the message Delivered if it was not yet. |
| 5 | Abort | either | id (16), reason (u8: 1 declined, 2 unavailable, 3 corrupt, 4 cancelled, 5 no space) |

- **Chunks.** A file is cut into 16,000-byte chunks, the last one shorter (a 0-byte file is refused). Chunk i is sealed with XChaCha20-Poly1305 (a 24-byte nonce of 20 zero bytes then i as u32) under the transfer key, with associated data L(`nook/v1/transfer/chunk`, id ‖ i ‖ last flag). The key encrypts one file only, so a nonce fixed by the index is safe; a chunk sent again is byte-identical.
- **The receiver pulls.** It sends Request when it accepts an item, from the first chunk it does not hold, and Ack every 16 chunks it stores. The sender keeps at most 64 chunks beyond the last Ack in flight, and waits for room in the channel's buffer before sealing a frame (section 4). One transfer runs at a time in each direction: stickers first, then voice notes, photos, videos and files, oldest first. A running item is not preempted; a sticker the receiver already holds completes without taking the slot only when nothing is being received. Transfer frames are acted on as soon as they arrive, before the partner's feature bits for the session: only a phone that announced attachments sends them.
- **Stalls.** Both sides check every 10 seconds while something moves. A receiver that got no chunk for 30 seconds (90 during a call) sends Request again from the first chunk it does not hold, at most 3 times in a row; then the item rests for 1, 2, 4 and then 8 checks (each after its 3 idle checks, 9 during a call, counted from the check after the item starts again) and is asked for once more after each rest, from the first chunk it does not hold, before it waits for the next session (ADR-084). So one stalled item sends at most 1 + 3 + 4 = 8 Requests without progress, the most a sender serves. Checks continue while a rest is pending. After any Request, until the chunk it asked for arrives, chunks of an earlier stream still in flight are ignored, never corrupt, whatever their index. A sender with no Ack or Request for 60 seconds, while nothing it sealed is waiting for room in the channel, stops serving the item and keeps it pending; the receiver asks again. A Request or an owed Ack that finds no room in the channel is tried again at the next check and does not count as an ask. A sender serves at most 8 Requests for one item in one session without progress; an Ack past the furthest one so far resets the count, and so does a Request from further than that (the partner holds chunks that arrived without an Ack), but only up to the chunks this phone sealed for that item in this session: progress never sent buys no reads. An Ack past what the current stream sent (the partner stored chunks of the stream before a Request) moves the stream on to that index.
- **Pausing.** "Pause incoming media" also stops a transfer that is running, at the next chunk that arrives; its partial file stays and it resumes when media is resumed.
- **Checks.** A chunk must be the next index of a transfer the receiver requested, the last flag must be set exactly on the final index the size implies, and it must open under the transfer key. Anything else is corrupt: the receiver sends Abort (corrupt), shreds what it holds and marks the item Failed. Corrupt chunks and hash mismatches count with malformed transfer messages: at 8 in one session, transfers stop until the next session. Ack for an id this phone is not sending now is ignored. Done for an own item still pending or transferring completes it (the transfer key is dropped, a view-once copy shredded), whether or not it is being sent now; for anything else it is ignored. Abort for an item of this pairing that is still pending or transferring fails it on this phone, in either direction; for anything else it is ignored. Request for an id the sender does not hold (deleted, or not its own) is answered with Abort (unavailable); a sticker whose library file is gone also fails the sender's own item and drops its key. A receiver that cannot start an item at all (an invalid offer, a key it cannot open) fails it and sends Abort (corrupt), so the sender lets go of its key.
- **No plaintext file.** The receiver appends chunks still sealed under the transfer key to a partial file in the private no-backup directory. After the last chunk it decrypts the partial file as a stream, checks the SHA-256 against the offer and writes it into the vault under a new per-file key. Then it shreds the partial file and sends Done. A hash mismatch is corrupt. While the partial file exists, the database keeps the transfer key only sealed under the vault key (ADR-069 point 9).
- **Done is owed.** Done is sent again at the start of each of the next sessions, up to 4 sessions, for the 32 items completed most recently (stickers included, hash-first ones too); a repeat is ignored by the sender. The list belongs to the pairing: it is cleared with it, and an item that is no longer on the phone or predates the pairing is dropped from it. Each owed Done gets one attempt per session, with no wait for room in the channel. An item that was declined or deleted while it was being decrypted is shredded and gets no Done.
- **Resume.** A transfer cut by a disconnect or a restart continues on the next session from the first chunk the partial file does not hold. Chunks already held are not opened again; the hash check at the end catches any a crash damaged.
- **Space.** Before Request the receiver checks it has room for the partial file and the vault copy; otherwise the item waits with "Not enough space" and Request is not sent.
- **Accepting.** Stickers are fetched without a tap (ADR-070). By default any other offer waits for the person to tap it. A setting accepts automatically; "Pause incoming media" turns automatic accepting off and keeps offers waiting. Declining sends Abort (declined) and shreds the offer's key and thumbnail.
- **Unknown types** from a newer minor are ignored; from the same or an older minor they abort the transfer as corrupt. A frame that fails the session layer (section 4) still ends the session. A payload that is authenticated but wrong fails only its item: the transfer is aborted, the session goes on.

## 8. Stream Channel (Stream mode)

Guest to host: RangeRequest (request identifier, byte offset, length up to a maximum, priority), RangeCancel (identifier). Host to guest: RangeData (request identifier, relative offset, bytes, last-flag), RangeError (identifier, reason: out of bounds, file unavailable, throttled).

Rules:
- Priority levels: Urgent (the player is stalled), Normal (read-ahead), Background (index or end-of-file metadata).
- Host serves Urgent before Normal before Background; cancellations drop queued work in constant time using an identifier map.
- Host enforces a maximum concurrent requests and a bitrate cap from settings; when throttled it replies with an advisory so the guest slows read-ahead rather than retrying aggressively.
- Guest verifies the total length announced in WatchPropose against any range response; a mismatch aborts playback with a clear error.
- The file's fingerprint (see below) is exchanged in WatchPropose; in Stream mode the guest does not verify the whole file, but verifies a rolling hash of selected blocks on the host's request to detect a file replaced mid-session.

As implemented (M8, ADR-076, core:protocol `StreamCodec`), every message is bound to the watch session's 8-byte id, all integers big-endian:

| Type | Message | Body after the type byte and the session id |
|---|---|---|
| 1 | Request (guest to host) | number u32, offset i64 (0 to 2^40 − 1), length u32 (1 to 262,144), priority u8 (0 urgent, 1 normal, 2 background) |
| 2 | Cancel (guest to host) | number u32 |
| 3 | Data (host to guest) | number u32, offset within the range u32 (under 262,144), last u8 (0 or 1), then 1 to 16,000 bytes to the end; the offset plus the bytes stay within 262,144 |
| 4 | Refused (host to guest) | number u32, reason u8 (1 out of bounds, 2 unavailable, 3 throttled) |

Decoding is total: unknown types, out-of-range fields and trailing bytes are refused. The stream channel is ordered and reliable (ADR-076 item 1), so a range's chunks arrive in order; each must continue its range exactly. Stream mode is proposed with a Propose under type 11 (section 5.1) and gated by Caps bit 23. Not implemented: the rolling block check named above (ADR-076 known limits).

Session rules (ADR-076): stream frames that arrive before the partner's Caps are kept (at most 32) and judged when Caps arrives; a stream frame from a partner whose Caps lack bit 23 is a security failure. More than 32 kept frames, an inbound overrun, the channel closing or a sealed frame the channel would not take close the stream for that session, never the session. A message queued for one link is never sent on the next: the guest asks again there under new numbers, and the host answers on the link each request came on. The stream channel's send buffer is held to 128 KiB. Background priority is defined but not sent today.

### 8.1 File Fingerprint

Computed in the background, never blocking playback: size plus hashes of the first, middle and last blocks plus a sampled hash of evenly spaced blocks (fixed count, fixed size) so the cost is constant regardless of file size. Used in Sync mode to verify both phones have the same file, and as the key for resume positions.

As implemented (M7, core:media `WatchFingerprint`): SHA-256 over the UTF-8 label `nook/v1/watch/fingerprint`, the size as a big-endian i64, the 64 KiB at offset 0, the 64 KiB centred on the middle (from max(0, size/2 − 32 KiB)), the last 64 KiB (from max(0, size − 64 KiB)), then sixteen 4 KiB blocks at offsets size/17 × i for i = 1 to 16 (integer division), each range cut at the end of the file. At most 256 KiB is read whatever the size. It proves that two copies are the same file with overwhelming likelihood for real media; it is not a security boundary (each phone plays its own file, and no content moves).

## 9. Overlay Channel

Planned: Reaction (type, optional position hint, timestamp), TextBubble (short text up to 120 characters, style, lifetime), CoverPulse. Reaction is built as section 9.1 and TextBubble as on-screen text in section 9.2 (without style or lifetime fields); CoverPulse is not built. Unreliable delivery with a short maximum lifetime; receivers drop stale items and apply the rate limiter (default 8 events per second sustained, burst 20).

### 9.1 Live Reactions (M9, ADR-090)

Implemented (core:protocol `OverlayCodec`, core:rtc `LiveReactions`). Each overlay frame carries exactly one message: the type byte, then exactly its body; trailing bytes, an unknown type or an out-of-range field is malformed. The channel is unordered and unreliable (maxRetransmits 0), sealed like every channel (section 4).

| Type | Message | Body after the type byte |
|------|---------|--------------------------|
| 1 | Reaction | kind u8 (1 Heart, 2 Kiss, 3 Laugh, 4 Fire, 5 Tear, 6 Blush), position u8 (0 none, or 1 to 100: percent of the screen's width from the start edge where the sender showed it) |

Golden bytes: `01 01 00` is a heart with no position; `01 02 32` a kiss at 50 percent.

Rules:
- **Gating.** Sent and accepted only on a session where both phones announced Caps bit 27. Once the partner's Caps is known, an overlay frame from a partner that did not announce it (or to a phone that did not) is a security failure of the session, as for Watch, and this is checked before anything else, so a closed overlay channel never turns such a frame into a quiet drop. Frames that arrive before the partner's Ready and Caps are dropped unopened (the channel is lossy, so nothing is kept and no counter moves), but remembered: if the partner's Caps then lack bit 27, that is the same security failure.
- **No timestamp.** The planned timestamp is not sent: the two phones' clocks differ, and it would tell the partner nothing the arrival does not. Staleness is measured on the receiver: a reaction opened more than 1.5 seconds before the screen takes it is dropped.
- **Sender bound.** The app sends at most 5 a second, burst 10 (press and hold sends 5, 200 ms apart); behind it the session manager refuses more than 8 a second, burst 20, whatever its callers ask. A send never waits: a busy channel drops the reaction.
- **Receiver bound.** An opened payload longer than 128 bytes (16 before ADR-113) is malformed: it is zeroed before any copy is made and turns reactions off for that session. The session queue holds 32 opened payloads and drops the newest beyond that; every plaintext copy is zeroed once read or dropped. The reaction layer then drops payloads of another session or older than 1.5 seconds, and applies the section's limiter (8 a second, burst 20) before decoding. A malformed payload from the authenticated partner turns reactions off for the rest of that session (the session itself goes on). The overlay channel closing, before or after confirmation, also only stops reactions for that session. At most 12 reactions show on a screen; a new one pushes out the oldest.
- **Live only.** Nothing on the overlay channel is stored, logged, put in the chat history or shown in a notification.
- **Size.** A reaction frame is 12 + 24 + 3 + 16 = 55 bytes, so an observer of the encrypted path can tell that a small message went, and when, but not which reaction or where.

### 9.2 On-Screen Text (M9, ADR-113)

Implemented (core:protocol `OverlayCodec` and `OverlayText`, core:rtc `LiveText`). Same channel, framing and rules as section 9.1 unless stated here.

| Type | Message | Body after the type byte |
|------|---------|--------------------------|
| 2 | Text | length u8 (1 to 120), then exactly that many bytes of strict UTF-8, then zero bytes up to 120 bytes after the length byte (every Text payload is exactly 122 bytes) |

Golden bytes (each followed by zero bytes up to 122 in all): `02 02 48 69` is "Hi" (and 118 zero bytes); `02 02 c3 a9` is "é"; `02 04 f0 9f 98 82` is one emoji (U+1F602); `02 07 6f 6b 20 f0 9f 91 8d` is "ok 👍". A Text payload shorter than 122 bytes is PROTOCOL_TRUNCATED, a longer one PROTOCOL_TRAILING_BYTES, and a padding byte that is not zero PROTOCOL_INVALID_FIELD.

Rules:
- **Gating.** Sent only on a session where the partner announced Caps bits 27 and 32 for that session (bit 32 travels only in the minor-2 extension, so a minor-1 partner is never sent type 2). A Text from a partner whose Caps of the session lack bit 32 is malformed: it turns the overlay off for that session, as any malformed payload does (section 9.1); the session goes on.
- **Text.** One line that shows something: at least one character that is not whitespace, a format character (Cf) or a letter that draws nothing (U+3164, U+115F, U+1160, U+FFA0, U+2800). Refused: control characters (Unicode Cc), every format character (Cf) except the joiners U+200C and U+200D (so the direction embeddings, overrides, isolates and marks U+202A to U+202E, U+2066 to U+2069, U+200E, U+200F and U+061C, zero-width spaces and word joiners, U+FEFF, U+FFF9 to U+FFFB and the tag characters U+E0000 to U+E007F), U+2028 and U+2029, more than 4 combining marks (Mn, Me) in a row, malformed or overlong UTF-8 and encoded surrogates; each is PROTOCOL_INVALID_FIELD. A length of 0 or above 120 is refused before anything is read. The sender cleans what was typed first: refused characters and marks beyond 4 in a row dropped, the ends trimmed, cut at a character boundary to 120 bytes; nothing is sent when nothing visible is left.
- **Sender bound.** At most one Text every 2 seconds, burst 3, before the session manager's overlay ceiling (section 9.1). A send never waits: a busy channel drops it and the person is told to wait a moment.
- **Receiver bound.** After the section 9.1 checks (session, 1.5-second staleness, 8 a second, burst 20), Text has its own limiter of 1 a second, burst 4; at most 3 wait for the screen (the oldest is dropped) and a screen shows at most 3, each for 6 seconds.
- **Live only.** Never stored, logged, put in the chat history or search, or shown in a notification. TalkBack speaks the partner's newest line politely, at most every 2 seconds.
- **Size.** Every Text frame is 12 + 24 + 122 + 16 = 174 bytes whatever its length (SECURITY_AND_THREAT_MODEL.md section 11 item 9), so an observer of the encrypted path can tell a line from a reaction (55 bytes), and when, but not how long the line is or what it says.

### 9.3 Call Extras: Consented Snapshot, Stickers Over Video, Hold Hands (M9D, ADR-119)

Implemented (core:protocol `CallExtrasCodec`, feature:call `CallExtras`). Same channel and frame rules as 9.1: one message per frame, the type byte, its body, then zero bytes up to 122 bytes in all. Every type 3 and type 4 payload is exactly 122 bytes, the length of a Text payload (section 9.2).

| Type | Subkind | Message | Body after the type byte | Body size with the type byte |
|------|---------|---------|--------------------------|------|
| 3 | 1 | SnapshotAsk | subkind u8, request id (8 bytes, fresh and random per ask) | 10 |
| 3 | 2 | SnapshotAnswer | subkind u8, request id (8 bytes), reply u8 (1 Accept, 2 Decline, 3 Unavailable) | 11 |
| 3 | 3 | SnapshotCancel | subkind u8, request id (8 bytes) | 10 |
| 3 | 4 | Hold | subkind u8, state u8 (1 holding, 0 released) | 3 |
| 4 | — | Sticker | the sticker's identity: SHA-256 of its canonical bytes (32 bytes) | 33 |

Golden bytes (each followed by zero bytes up to 122 in all): `03010102030405060708` asks request 0x0102030405060708; `0302ffffffffffffffff01` accepts request −1; `030401` is a hold ping; `04` followed by 32 hash bytes is a sticker. A payload shorter than 122 bytes is PROTOCOL_TRUNCATED and a longer one PROTOCOL_OVERSIZE, both before anything is read; an unknown subkind is PROTOCOL_UNKNOWN_TYPE; an unknown reply or hold state, or a padding byte that is not zero, PROTOCOL_INVALID_FIELD.

Rules:
- **Gating.** Both phones must announce bits 27 and 35. Checked on every send; on receipt, type 3 or 4 from a partner whose Caps of that session lacked bit 35 is malformed and turns the overlay off for the session, reactions and text included. The reaction layer stays the channel's only reader: it applies 9.1's session, staleness and limiter checks to every payload first, then hands types 3 and 4 to the call extras. There is one record of a refused overlay per phone, written by the reaction layer for a malformed payload of any type (reaction, text or call extra) and read by the call extras, so a refusal on any path turns every overlay message off for that session, both ways.
- **Session bound.** The overlay's per-payload bound of 128 bytes (section 9.1) covers the padded 122; longer is malformed as in 9.1.
- **Consented snapshot.** An Ask is answered within 30 seconds or lapses on both phones. The receiver shows a fresh dialog for exactly that request; only the person's Accept answers Accept, and an Accept sooner than 600 ms after the question arrived is ignored (a stray tap). A phone in a Private or Sleep call, covered, with its camera off, with the call screen not in front (picture in picture, paused, another screen) or already busy answers Unavailable without a dialog. After Accept both phones count down 3 seconds and each takes one still of its own camera. The call screen leaving the front, like covering, ends a request at once on that phone: an ask is cancelled, an open question is answered Unavailable, and a countdown stops (Cancel) before any still. A request belongs to the session it was asked in: when the session changes, it ends on each phone without a message. The still never crosses the overlay: it travels as a capture-protected attachment (section 6.2, chat type 8) and is kept only in the vault. Either side may Cancel until the still is taken. Each snapshot message is sent 3 times, 300 ms apart (the channel is lossy); a repeated request id is ignored, so a repeat never opens a second dialog. Receiver limit: 4 snapshot messages a second, burst 8.
- **Stickers.** Only the identity is sent. The receiver shows a sticker only if it holds it and it is neither sensitive nor in a locked pack; it never fetches one. A sender never sends a sensitive or locked-pack sticker. Sender 1 a second, burst 3; receiver 2 a second, burst 4.
- **Hold.** While a finger holds the heart, a Hold (1) at most every 500 ms (2 Hz; sender bucket 2 a second, burst 3); a Hold (0) on release. The receiver treats the partner as holding until a release or 1.2 seconds without a ping. Receiver limit: 4 a second, burst 6.
- **Live only.** As in 9.1: nothing here is stored, logged, put in the chat history or shown in a notification; the only thing kept is a snapshot both people accepted, in the vault.
- **Size.** Every type 3 and type 4 frame is 12 + 24 + 122 + 16 = 174 bytes, the size of a Text frame (SECURITY_AND_THREAT_MODEL.md section 9), so an observer of the encrypted path cannot tell an ask, an answer, a cancel, a hold ping, a sticker or a line of text apart by size; it can tell them from a reaction (55 bytes). Timing still shows: hold pings go about twice a second while a finger is on the heart, and an attachment transfer follows an accepted snapshot.

## 10. Versioning and Compatibility

- Major version change breaks compatibility; the app refuses to connect and tells both partners to update.
- Minor version adds optional types; capabilities exchange gates their use. Chat is used only with a partner whose authenticated handshake minor is at least 1.
- Minor 1 (M5) adds RoomHello (section 2.3) and the chat channel content of section 6.1. A minor-0 build ignores RoomHello, so the newer phone's quiet session simply ends unanswered.
- Minor 2 (ADR-107) adds the Caps extension: feature bits 32 to 63 in a trailing u32 (section 5). It is written only when both phones' authenticated handshake minors are at least 2; a minor-1 partner always gets the short form, and a minor-2 phone accepts only the long form from a minor-2 partner. Nothing else changes: every type, layout and rule of minor 1 stays as it is, and every comparison of the partner's minor (chat at minor 1 or later, the newer-minor leniency of each decoder) keeps its meaning. A feature on bits 32 to 63 is therefore never used with a minor-1 partner, which needs no gate of its own: such a partner can never announce it. A minor-1 build sees every frame from a minor-2 phone as a newer minor's, so its decoders apply the newer-minor leniency on every channel; a minor-2 build therefore never writes, outside Caps, anything minor 1's strict rules would refuse (no new type, flag bit or trailing field), which core:protocol's `MinorOneStrictDecodeTest` checks for every chat, chat-frame, transfer, control, signaling and pairing type.
- Within a minor, new chat types arrive behind Caps feature bits instead of a minor bump: type 7 behind bit 16, types 8 to 10 behind bit 17, type 11 behind bit 18, type 12 behind bit 19, type 13 behind bit 20, type 14 behind bit 26; restore's media kinds and MediaPlan and MediaDone behind bit 21; the restore's SharedPlan, SharedPage, SharedAck, SharedDone, Scope and SharedReleased behind bit 29, which both phones must announce; control type 7 (Watch) behind bit 22, which both phones must announce; overlay type 1 (Reaction) behind bit 27, which both phones must announce. A phone never sends a type the partner's bits for that session do not announce. Closed enumerations inside a type (the attachment kind, the sticker format) are not versioned: a new value needs a new bit.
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

### 12.4 Implementation and Wire Format (M5A, ADR-066)

As built, the model above is refined as follows. ADR-066 has the reasons.
- **Collections.** A collection is a type (u16, 1 to 65,535, registered by a feature) and a 16-byte instance (all zero for a singleton). It is stored as four lowercase hex digits, a dot, and the instance's 26-character Crockford form.
- **Operations.**
  - Counters are per collection and author. The author is the sender and is never on the wire.
  - Each operation carries `seen`: how many of the receiver's operations in that collection its author had applied. This gives the exact causal order between two writers.
  - Kinds are Add (the item's type, fixed by its first Add; presence is add-wins), Remove (clears everything that happened before it), SetValue and SetPosition (last-writer-wins registers by clock, then rank: the offerer is 0).
- **Carriage.** Shared sync messages ride in the chat ratchet as chat message type 7 (section 6.2).

All integers are big-endian. Counters and batch numbers are u32 at most 2^31 - 1. Clocks are i64, 1 to 2^48 - 1. A message is at most 8,000 bytes, and nothing may follow it.

| Type | Name | Fields |
|------|------|--------|
| 1 | Summary | flags (u8: bit 0 last part, bit 1 answer to the partner's restart, bit 2 first part; other bits zero), type count (u8, at most 64), types (u16 each, nonzero, distinct), entry count (u16, at most 256), entries |
| 2 | Ops | batch (u32), collection, op count (u8, 1 to 64), operations |
| 3 | Ack | batch (u32), entry |

- **Collection:** type (u16, nonzero), instance (16).
- **Entry:** collection, held (u32: the receiver's operations the sender holds, 1 to held), own (u32: the sender's highest own counter). Distinct collections within one Summary.
- **Operation:** counter (u32, from 1), seen (u32), clock (i64), kind (u8), item (16), then by kind:
  - Add (1): item type (u8, nonzero);
  - Remove (2): nothing;
  - SetValue (3): value (u16 length, at most 2,048 bytes);
  - SetPosition (4): key (u8 length, 1 to 64 ASCII characters `0-9A-Za-z`, not ending in `0`).

**Sync.**
- Each phone sends its Summary, in parts, on link-up. After the partner's last part, it sends its own operations from the partner's held + 1, in batches (at most 64 operations, 8,000 bytes and 4 unacknowledged batches). A batch goes only for types both phones listed.
- Each batch is answered by an Ack carrying the receiver's entry for that collection. Live edits go out the same way. Only an Ack for an unacknowledged batch of the current run counts, and only once.
- Ops that arrive before the partner's summary is complete are ignored without an Ack (the partner's previous run sent them, and it sends them again).

**Restarts.** A run starts again from fresh summaries over the same session when messages may have been lost. Triggers:
- the chat layer asks for it: a new ratchet session, storage locked while opening a frame, or a decrypt failure other than a duplicate;
- no progress while waiting for the partner's summary or an Ack: after 1 minute, then 2, 4, 8 and every 16 minutes (these watchdog restarts are not counted, and only an Ack that advances resets the backoff);
- a summary that arrives after a complete one (the partner restarted).

How a phone answers a restart:
- A plain summary after a complete one: this phone restarts and sends its summary with the answer bit set.
- An answer after a complete one: this phone restarts silently.
- An answer is never answered, so crossing restarts settle after one exchange.
- Restart requests queued together count once. A phone answers at most once per run.
- A restart the partner can cause (its summary, or a frame the chat layer could not open) costs it 1,000 tokens from its bucket, and a restart never refills the bucket.
- After 16 counted restarts in a row without progress, sync stops for the session. Progress is a complete summary or an Ack that advances. Restarts of a run halted because storage was locked do not count, so sync resumes after an unlock.
- A halt is final for the session, except one caused by locked storage: no restart brings a halted run back.
- A session sends at most 64 MiB of operations and summaries (twice the shared store), across all its runs.

**Summary parts.** A first part drops any part held of an earlier summary. A later part counts only after a first part in the same run, and is otherwise ignored.

**Checks on receipt.** Unknown message types and malformed messages end the session as a security failure. Within an Ops batch, the following stop that collection for the session (PEER_STATE_DIVERGED), and nothing more from it is applied:
- a gap in the counters, within a batch or between batches;
- `seen` beyond what this phone wrote, or lower than an earlier `seen`;
- a clock not above that author's previous clock in the collection, or more than one above the highest clock this phone holds there;
- an unknown item type;
- a duplicate that is not byte-identical (equivocation);
- a summary or Ack claiming impossible numbers.

Other outcomes:
- At a bound, the collection stops for the session with PLATFORM_RESOURCE_EXHAUSTED. The bounds are the per-collection limits, 256 operations per item, 32 MiB of shared data in all, and 512 collections created by the partner; partner limits have twice the local headroom.
- An Ops batch for a collection type this phone never listed stops sync for the session (PROTOCOL_INVALID_FIELD).
- A batch arriving after the pairing was reset under the session stops sync for the session (PEER_REVOKED), and nothing from it is stored.

Partner messages are paced at 1,000 operations a second with bursts of 2,000 (a Summary part counts one plus one per entry, an Ack one plus the operations of the batch it acknowledges), and at most 32 messages wait to be applied; a full inbox ends the session plainly.

### 12.5 Registered Collection Types

Each feature registers its types from its own Hilt module (ADR-088). Identifiers are stable forever; a phone is never sent operations of a type it did not list in its summary.

| Type | Feature | Items | Value |
|------|---------|-------|-------|
| `0x0201` | feature:planner countdowns and special dates (ADR-088), one singleton collection | 1: countdown | below |
| `0x0401` | feature:together Two Skies shares (ADR-092), one singleton collection, one register per author | 1: share | below |
| `0x5E01` | feature:sealed letters (ADR-089), one singleton collection | 1: letter | below |
| `0x0202` | feature:planner shared lists (ADR-094), one singleton collection holding every list | 1: list header, 2: entry, 3: entry's checked state | below |
| `0x0301` | feature:play daily question (ADR-095), one singleton collection | 1: one person's answer to one day | below |
| `0x0302` | feature:play game move logs (ADR-099), one singleton collection holding every game | 1: game header, 2: move | below |
| `0x0203` | feature:chat pinned messages (ADR-108), one singleton collection, one item per pinned message | 1: pin | below |
| `0x0204` | feature:planner dates (ADR-110), one singleton collection | 1: date, 2: a date's proposal register | below |
| `0x0205` | feature:planner Our story (ADR-110), one singleton collection | 1: milestone | below |
| `0x0206` | feature:planner doodle boards (ADR-115), one collection per board in ten fixed places | 1: board header, 2: stroke | below |
| `0x0601` | feature:intimacy key registers (ADR-109), one register per author, in the clear | 1: this phone's Intimacy public key | below |
| `0x0602` | feature:intimacy activity (ADR-109), co-edited, sealed under the pair key | 1: session, 2: card position | below |
| `0x0603` | feature:intimacy stances (ADR-109), one register per author, sealed | 1: heat level and stance | below |
| `0x0604` | feature:intimacy boundaries exchange (ADR-109), one register per author, sealed | 1: mutual-match rounds | below |
| `0x0605` | feature:intimacy sparks, notes and invitations (ADR-109), add-wins set, sealed | 1: note, 2: reply | below |
| `0x0606` | feature:intimacy the couple's own cards (ADR-121), add-wins set, sealed | 1: card | below |
| `0x0607` | feature:intimacy gallery photos on their way and the receiver's answers (ADR-121), add-wins set, sealed, removed once answered | 1: piece (version 1) or receipt (version 2) | below |

**Countdown value** (version 1, big-endian, nothing may follow, at most 317 bytes):
- version (u8, 1), kind (u8: 1 At, 2 OnDay, 3 Yearly), flags (u8: bit 0 a zone follows the title, At only; other bits zero);
- title length (u8, 1 to 240) and title (strict UTF-8, 1 to 60 characters, trimmed, no control, direction-override, separator or lone surrogate characters);
- with flag bit 0: zone length (u8, 1 to 64) and zone id (ASCII `A-Za-z0-9/_-+:`), present only when the setter chose to show their time zone;
- At: epoch milliseconds (i64); OnDay: year (u16), month (u8), day (u8); Yearly: month (u8), day (u8, February 29 allowed), first year (u16, 0 when years are not counted). Years are 1900 to 2200.

A value that breaks any of these rules, or has another version, is skipped by the receiver (never shown); a zone the receiver's time zone database does not know is dropped and the moment kept.

**Shared list values (type 0x0202).** Big-endian, version 1, nothing may follow; texts are strict UTF-8, trimmed, with no control, direction-override, isolate, separator or lone surrogate characters:

| Item type | Value | Position |
|-----------|-------|----------|
| 1, list header | version (u8, 1), name length (u8, 1 to 240), name (1 to 60 characters); at most 242 bytes | orders the lists |
| 2, entry | version (u8, 1), list identifier (16 bytes, a header's item identifier), text length (u16, 1 to 800), text (1 to 200 characters); at most 819 bytes | orders the entry among its list's entries |
| 3, checked | version (u8, 1), checked (u8, 0 or 1) | none |

- The checked register of entry `e` has the identifier of `e` with the top bit of its last byte flipped, so a rename and a check of one entry are separate registers and both survive concurrent edits.
- Edits never re-add an item: a rename or check concurrent with a deletion leaves it deleted. Deleting a list removes its header (a tombstone); its entries and registers, and any the other phone added meanwhile (orphans), are then removed by ordinary Remove operations.
- A value that breaks these rules, or has another version, is skipped (never shown). An entry whose list is absent is not shown.
- **Receive bounds:** a phone shows at most 64 lists and 1,000 entries per list, the first in collection order (position, then identifier), so the truncation is the same on both phones; it refuses its own writes past 32 lists, 500 entries per list or 2,000 entries in all.
- **Frozen item types:** {1, 2, 3}, as for 0x5E01 below.

**Pin value (type 0x0203, item type 1).** The item identifier is the pinned message's own identifier (16 bytes); the item has no position. The value is the pin time only: version (u8, 1) and epoch milliseconds (i64, big-endian, not negative), exactly 9 bytes, nothing may follow.
- **No content on the wire:** never the text, a caption, media, a hash or the message kind. Both phones hold the message (rule 17) and each works out what the pin shows (ADR-108 item 4).
- Add-wins set: a pin concurrent with an unpin keeps the pin; the pin time is last-writer-wins and only orders pins. A value that breaks these rules reads as "pinned, time unknown" and is ordered last.
- **Bounds:** a phone refuses its own pin once 20 are present (PLATFORM_RESOURCE_EXHAUSTED) and shows the newest 20 (pin time, then identifier) of at most 64 read, the same on both phones once synced.
- **Older partner:** a build that does not register 0x0203 never lists it, so it is never sent pin operations; pins wait on the pinning phone and every other collection syncs as before.
- **Frozen item types:** {1}, as for 0x5E01 below.
- Stars (ADR-108 item 9) are local to each phone and have no wire format.

**Date values (type 0x0204, ADR-110).** Big-endian, version 1, nothing may follow; texts as for 0x0202:

| Item type | Value |
|-----------|-------|
| 1, date | version (u8, 1), kind (u8: 1 movie night, 2 cook together, 3 dinner, 4 sleep call, 5 workout, 6 study, 7 just talk), flags (u8: bit 0 weekly, bit 1 a zone follows the title, weekly only, bit 2 confirmed; other bits zero), reminder (u8: 0 none, 1 at the start, 2 15 minutes, 3 1 hour, 4 1 day before), round (u32), start (epoch milliseconds, i64, years 2000 to 2200), title length (u8, 1 to 240) and title (1 to 60 characters), then with bit 1 zone length (u8, 1 to 64) and zone id (ASCII `A-Za-z0-9/_-+:`); at most 322 bytes |
| 2, proposal | version (u8, 1), the round it answers (u32), proposed start (i64); exactly 13 bytes |

- The proposal register of date `d` has the identifier of `d` with the top bit of its last byte flipped. A proposal counts only while its round equals the date's round and its time differs; accepting writes the date with the next round and `confirmed`, and removes the register, so an acceptance concurrent with a proposal wins on both phones.
- **Rule 11:** the zone is written only on a weekly date and only while the saver shares "Local time and time zone" (paused reads off); a one-off date never carries one. Without a zone a weekly date repeats every 7 × 24 hours exactly.
- Edits re-add the date (an edit concurrent with a deletion keeps it). A proposal left by a concurrent deletion is an orphan, removed by a bounded sweep.
- **Bounds:** a phone refuses its own add at 500 present dates and reads at most 1,000 dates (2,000 items with their proposals). Unknown kinds, reminders, flags or versions are skipped (never shown); an unknown zone is dropped and the date kept.
- **Frozen item types:** {1, 2}.

**Milestone value (type 0x0205, item type 1, ADR-110).** Big-endian, version 1, nothing may follow, at most 1,386 bytes: version (u8, 1), flags (u8: bit 0 a note follows the title, bit 1 a photo reference follows; other bits zero), source (u8: 0 the person, 1 first message, 2 first call, 3 100 hours on calls, set only when that suggestion was accepted), day (year u16 1900 to 2200, month u8, day u8), title length (u8, 1 to 240) and title (1 to 60 characters), then with bit 0 note length (u16, 1 to 1,120) and note (1 to 280 characters, line feeds allowed), then with bit 1 the photo's vault item identifier (16 bytes; a reference only, the media never travels with it). A phone refuses its own add at 1,000 present milestones and reads at most 2,000. Frozen item types: {1}.

**Doodle board values (type 0x0206, ADR-115).** Board `p` (1 to 10) is the instance of sixteen bytes, all zero but the last, which is `p`; no other instance is read. Items have no position; identifier order is drawing order.

| Item type | Identifier | Value |
|-----------|------------|-------|
| 1, board header | all zero | version (u8, 1), exactly 1 byte |
| 2, stroke | fresh (creation time first) | version (u8, 1), style (u8: bits 0 to 2 ink 0 to 7, bits 3 and 4 width 0 Fine, 1 Medium, 2 Bold; bits 5 to 7 zero), count (varint, 1 to 512), x (varint, 0 to 3071), y (varint, 0 to 4095), then count − 1 steps of zigzag varint dx and dy; at most 2,048 bytes |

- Varints are unsigned LEB128 and must be minimal; every point, the first and each one a step reaches, lies inside the 3,072 × 4,096 unit sheet; nothing may follow. Errors are typed: PROTOCOL_OVERSIZE, PROTOCOL_TRUNCATED, PROTOCOL_UNSUPPORTED_VERSION, PROTOCOL_INVALID_FIELD, PROTOCOL_MALFORMED (a non-minimal varint), PROTOCOL_TRAILING_BYTES. A stroke that breaks a rule is skipped (never shown) but counts toward the bounds.
- **The author is never on the wire:** the engine's authenticated author of the value tells "mine" from "the partner's"; Undo removes only this phone's own newest stroke.
- Add-wins set: strokes are added once and never edited. Clear and Delete board are ordinary Removes of what the phone holds (in batches of 64); a stroke added concurrently stays. Drawing re-adds a missing header.
- **Bounds:** a phone refuses its own stroke once 2,000 strokes are present on the board or their values take 512 KiB, and an eleventh board; it reads the header and at most 4,000 strokes, the first in identifier order, the same on both phones.
- **Older partner:** a build that does not register 0x0206 never lists it, so it is never sent board operations; boards wait on the drawing phone.
- **Frozen item types:** {1, 2}, as for 0x5E01 below.

**Sealed letter value (type 0x5E01, item type 1).** The SetValue register of one letter (COUPLE_FEATURES.md C1). Big-endian, nothing may follow, at most 2,013 bytes:

| Field | Size | Meaning |
|-------|------|---------|
| version | u8 | 1; any other value is refused (PROTOCOL_UNSUPPORTED_VERSION) |
| kind | u8 | 1 = text; any other kind is skipped, never shown (PROTOCOL_UNKNOWN_TYPE) |
| mode | u8 | 1 = moment, 2 = local minute; anything else is PROTOCOL_INVALID_FIELD |
| time | i64 | moment: Unix epoch milliseconds; local minute: minutes since 1970-01-01T00:00 as a local date and time with no zone. Either way within 2020-01-01 and 2200-01-01 |
| text length | u16 | 1 to 2,000 |
| text | n | strict UTF-8 |

- The sender is never on the wire: the engine knows which phone wrote the value.
- A local minute opens at that wall-clock time in the receiving phone's current zone, and never earlier than in the zone it was in when the letter arrived. The partner's zone is never sent.
- Each phone keeps when a letter opens and whether it was opened, locally, never shared. Either phone may remove a letter (the sender's take-back, or the receiver's delete after opening), which removes it on both.
- **Extension rule (frozen item types).** The item-type set of 0x5E01 is frozen at {1}: a build refuses an Add operation with any other item type for this collection (PROTOCOL_INVALID_FIELD), which stops the collection's sync for the session. New letter kinds (photo, voice, sticker) must therefore use the value's kind byte under item type 1, which older builds skip without stalling. Adding an item type needs a new collection type.

**Sky share value (type 0x0401, item type 1).** One person's shared time zone and, only with it, their usual sleep window (COUPLE_FEATURES.md A1 and A2). Each phone writes only its own item (`PersonalRegister` in core:shared: at most one item per phone, the engine's authenticated author tells whose an item is), so there is no "who" on the wire. Big-endian, nothing may follow, at most 71 bytes:

| Field | Size | Meaning |
|-------|------|---------|
| version | u8 | 1; any other value is refused (PROTOCOL_UNSUPPORTED_VERSION) |
| flags | u8 | bit 0 zone (always set), bit 1 sleep window; any other bit, or bit 0 clear, is PROTOCOL_INVALID_FIELD |
| zone length | u8 | 1 to 64 |
| zone | n | IANA-style identifier: ASCII `A-Za-z0-9/_+-:`, a letter first |
| sleep minute | u16 | with bit 1 only: minute of the person's own day they usually fall asleep, 0 to 1439 |
| wake minute | u16 | with bit 1 only: minute they usually wake, 0 to 1439, not equal to the sleep minute (smaller: the window crosses midnight) |

- A field is in the bytes only while its own sharing toggle is on ("Local time and time zone", "Sleep hours") and sharing is not paused; with local time off nothing is written at all, and a value written before is removed (the item's Remove clears the value on both phones). This covers the 0x0401 share only: a countdown (0x0201) saved with "Show my time zone" keeps its zone until it is edited (ADR-092 Consequences). A sleep window is never sent without the zone (ADR-092 item 3). Both toggles end with the pairing, so nothing is written for a new partner until the person turns them on again (ADR-092 item 10).
- A value that breaks any rule, has another version, or names a zone the receiver's time zone database does not know reads as "not shared", never shown wrong.
- **Extension rule (frozen item types).** As for 0x5E01, the item-type set of 0x0401 is frozen at {1}; new fields (mood, battery band, home city) go in a new value version or a new collection type, never a new item type.

**Daily answer value (type 0x0301, item type 1).** The SetValue register of one person's answer to one date's question (COUPLE_FEATURES.md E1), written only by its author. Big-endian, nothing may follow, at most 1,194 bytes:

| Field | Size | Meaning |
|-------|------|---------|
| version | u8 | 1; anything else is skipped |
| phase | u8 | 1 = commit, 2 = reveal |
| day | i32 | the date as an epoch day, 2020-01-01 to 2200-01-01 |
| question | u16 | the deck card id, 1 to 65535 |
| commitment | 32 bytes | `SHA-256(u32 len(L) \|\| L \|\| u32 len(ctx) \|\| ctx \|\| nonce \|\| answer)`, L = `nook/v1/game/commit`, ctx = `1 \|\| day (i32) \|\| question (u16) \|\| the register's item id (16)` |
| nonce | 32 bytes | reveal only |
| answer length, answer | u16, n | reveal only: 1 to 1,120 bytes of strict UTF-8, trimmed, 1 to 280 characters, at most 10 lines, no other control, direction-override, isolate or separator characters |

- A commit is always 40 bytes: it carries nothing about the answer but the hash.
- A phone writes its reveal only after its own commit and after it has pinned the partner's first-seen commitment for that day. A receiver shows a reveal only if its commitment equals the one it pinned and it opens it; otherwise "Could not verify", never the text.
- Each phone removes only its own registers, once they are dated more than 60 days before its today. A receiver ignores partner registers outside its window (more than two days ahead, or more than 60 days old): it never pins, shows or removes them.
- A phone writes its own register again only if it never landed (was never written successfully or seen) and was never removed. A register that landed and then went missing was removed on purpose and stays removed.
- **Extension rule (frozen item types).** As for 0x5E01, the item-type set is frozen at {1}; changes use the version byte.

**Game values (type 0x0302, ADR-099, ADR-120).** Every game's header and every move are items of one singleton collection; each is added once under a fresh identifier and never edited. Big-endian, version 1, nothing may follow:

| Item type | Value |
|-----------|-------|
| 1, header | version (u8, 1), kind (u8: 1 tic-tac-toe, 2 "Would you rather", 3 "How well do you know me", 4 "Two truths and a lie", 5 "On the same wavelength"; 1 to 255), first (u8, the slot that moves first, 0 or 1), flags (u8: bit 0 a rematch identifier follows; other bits zero), [rematch of (16 bytes, the finished game's header identifier)], parameters length (u8, 0 to 64), parameters; at most 85 bytes |
| 2, move | version (u8, 1), game (16 bytes, the header's identifier), slot (u8, 0 or 1), basis (u16, the accepted moves its author had seen, 0 to 128), parent (32 bytes, the state hash after `basis` accepted moves), payload length (u8, 1 to 64), payload; at most 117 bytes |

- **Slots.** The header's author is slot 0 of that game, the other person slot 1, taken from the engine's authenticated author of each value, never from the bytes alone. A move whose claimed slot differs from its authenticated one is refused.
- **Replay** (core:games `GameReplay`). Both phones sort a game's moves by (basis, identifier as unsigned bytes), drop duplicate identifiers, keep the first 128, and apply them in order. A move is refused when its basis exceeds the accepted count (it waits for moves not received yet), when its parent is not the state hash after `basis` accepted moves (diverged), past the game's move bound, or when the game's reducer refuses it. Refusals are the same on both phones; a waiting move applies once the missing ones arrive.
- **State hash.** `SHA-256(u32 len(L) || L || kind (u8) || game (16) || canonical state)`, L = `nook/v1/game/state`.
- **Tic-tac-toe payload:** one byte, the cell 0 to 8 row by row; no parameters. A move must come from the player whose turn it is and have basis equal to its position (made on the current board).
- **"Would you rather" parameters:** 1 to 10 distinct card identifiers (u16, non-zero) of the bundled deck `decks/would_you_rather.tsv`. **Payloads:** commit = `1, round (u8), commitment (32)`, reveal = `2, round (u8), nonce (32), pick (u8, 0 or 1)`. The commitment is core:games `CommitReveal` (`nook/v1/game/commit`) over the context `2 || game (16) || round (u8) || slot (u8)` and the one-byte pick. A reveal is accepted only once both have committed in that round, only with a basis at least the accepted count when the second commitment landed, and only if it opens the author's commitment. Every commit payload is 34 bytes whatever the pick.
- **"How well do you know me" (kind 3) and "On the same wavelength" (kind 5), ADR-120. Parameters:** 1 to 10 distinct card identifiers (u16, non-zero) of the bundled deck `decks/know_me.tsv` or `decks/wavelength.tsv`, whose every card has a prompt and exactly four options. **Payloads:** as "Would you rather", with the secret `self (u8, 0 to 3), guess (u8, 0 to 3)` for kind 3 and `pick (u8, 0 to 3)` for kind 5: commit = `1, round (u8), commitment (32)` (34 bytes whatever the secret), reveal = `2, round (u8), nonce (32), secret`; context `kind || game (16) || round (u8) || slot (u8)`; the same rules for when a reveal is accepted. A guess scores when it equals the partner's own answer of that round.
- **"Two truths and a lie" (kind 4), ADR-120. Parameters:** the number of rounds (u8, 1 to 4; this build starts 2). Tellers alternate, starting with the header's first slot. **Payloads:** commit = `1, round, commitment (32)` from the teller, over the context `4 || game (16) || round || slot` and the lie's position (u8, 0 to 2); statement = `2, round, index (u8, 0 to 2), text` from the teller, text 1 to 60 bytes of strict UTF-8, trimmed, with no control, direction-override, isolate, separator or lone surrogate characters, none of the invisible format characters of ADR-120 amendment A (among them the left-to-right and right-to-left marks, zero-width space, soft hyphen and byte order mark), and at least one code point that is not blank; guess = `3, round, pick (u8, 0 to 2)` from the other person, only once the commitment and all three statements are in and with a basis at least the accepted count when the last of them landed; reveal = `4, round, nonce (32), lie (u8, 0 to 2)` from the teller, only after the guess, with a basis at least the count when the guess landed, and only if it opens the commitment. The commitment and statements are written in one change and may apply in any order. The next round begins after the reveal.
- **Rematch.** Of several headers naming the same finished game, the smallest identifier is the rematch on both phones; its creator removes any other.
- **Bounds.** A phone reads at most 4,096 items, considers the newest 32 headers by identifier, refuses to start a ninth unfinished game or one while 32 headers are present (readable or not), keeps the newest 12 finished games and removes older ones (headers first, then moves), and removes moves whose header is absent (never while its read was capped).
- **Extension rule (frozen item types).** The item-type set is frozen at {1, 2}; changes use the version byte or a new kind.

**Intimacy Mode values (types 0x0601 to 0x0607, ADR-109, ADR-121).** The range 0x0601 to 0x060F is reserved for Intimacy Mode. Every collection is a singleton and its item-type set is frozen as listed above. Big-endian, version 1, nothing may follow; a value that breaks a rule is skipped, never shown.
- **0x0601, key register** (in the clear, 33 bytes): version (u8, 1), the X25519 public key of the author's Intimacy tier (32 bytes, not all zero). Present only while that person shares Just us; its presence is the invitation.
- **Sealed values (0x0602 to 0x0607).** `version (u8, 1) || XChaCha20-Poly1305(K, plaintext, AD)` with a random 24-byte nonce first, where K = HKDF-SHA256(X25519(mine, theirs), salt = lo || hi, info = `nook/v1/intimacy/pair-key`, 32) over the two 0x0601 keys in unsigned byte order, and AD = `L("nook/v1/intimacy/value") || type (u16) || item type (u8) || the author's public key` (the author is the engine's authenticated writer). A value that does not open is skipped. Plaintexts:

| Type, item | Plaintext | Size |
|------------|-----------|------|
| 0x0602, 1 session (fixed id `00..01`) | version, session id (16), kind (u8: 1 question cards, 2 Intimacy call, 3 the couple's own cards; ADR-121: a phone that does not know a kind reads no session), level (u8: 1 Romantic, 2 Flirty, 3 Sensual, 4 Spicy), seed (16) | 35 |
| 0x0602, 2 position (fixed id `00..02`) | version, session id (16), card position (u16) | 19 |
| 0x0603, 1 stance | version, heat level (u8, 1 to 4), session tag (16: the first 16 bytes of SHA-256 over the session's whole 0x0602 item 1 plaintext; zeros for none), flags (u8: bit 0 joined, bit 1 paused, bit 2 stopped; others zero) | 19 |
| 0x0604, 1 boundaries | version, run id (16), count (u8, 24), 24 round-1 values (32 each), has reply (u8, 0 or 1), then with a reply: the partner run it answers (16), count (u8, 24), 24 round-2 values (32 each) | at most 1,572 |
| 0x0605, 1 note | version, kind (u8: 1 spark, 2 note, 3 invitation), spark line (u8: 1 to 8 for a spark, else 0), plan (u8: 1 tonight, 2 tomorrow, 3 weekend for an invitation, else 0), text length (u16, at most 1,120), text (strict UTF-8; a note 1 to 280 characters, at most 10 lines, no control other than line feed, direction-override, isolate or separator; empty for a spark; optional for an invitation), then zero padding | exactly 1,126 |
| 0x0605, 2 reply | version, invitation item id (16), answer (u8: 1 yes, 2 not tonight, 3 another time), then zero padding | exactly 1,126 |
| 0x0606, 1 card | version, level (u8, 1 to 4), text length (u16, at most 1,200), text (strict UTF-8, 1 to 300 characters, trimmed, no control, direction, isolate or separator characters, core:games card rules), then zero padding | exactly 1,204 |
| 0x0607, 1 piece | version, photo id (16), index (u16), count (u16, 1 to 207), total (u32, 1 to 393,216), digest (32: SHA-256 of the whole photo), data length (u16), data (1,900 bytes for every piece but the last, the rest for the last; count = ceil(total / 1,900)), then zero padding | exactly 1,959 |
| 0x0607, 1 receipt | version (2), photo id (16), stored (u8: 1 accepted and stored, 0 declined or broken), then zero padding | exactly 1,959 |

- **0x0606 and 0x0607 (ADR-121).** Every card and every piece is padded to its one size (a value of any other length, or with a non-zero padding byte, is skipped), so a sealed size shows neither a card's level or length nor where a piece sits in its photo. A photo is a JPEG of at most 384 KiB and at most 1,600 pixels a side (read from its frame header before anything decodes it), re-encoded on the sending phone. The receiving phone offers it only when every piece of the photo arrived, all pieces agree on count, total and digest, the SHA-256 of the whole matches and it passes the JPEG checks after every application segment is removed again (core:media's JPEG stripper); it stores it only when the person accepts it, and never while "Pause incoming media" is on (FR-MEDIA-6), when the pieces are left untouched. Accepting, declining, or a broken photo (pieces that disagree, a wrong digest, not a JPEG, too many pixels) writes a receipt, the same item type and padded size as a piece so the two look alike, before every piece of that photo is removed for both phones. The sender shows the photo as sent only on a stored receipt, and as not delivered on a not-stored receipt or when its pieces are gone without one; it then removes the receipt. A phone has at most 2 photos of its own on their way and keeps at most 200 cards of its own.
- Every 0x0605 plaintext is zero-padded to exactly 1,126 bytes before sealing (a value of any other length, or with a non-zero padding byte, is skipped), so its sealed size does not show its kind or length.
- A round-1 value is `X25519(a, H(t))` for a topic marked Yes or Maybe and a dummy `X25519(r, 9)` (a fresh scalar times the base point) otherwise. `H(t)` is the first `SHA-256(L("nook/v1/intimacy/match") || u16 t || u8 c)`, c = 0, 1, ..., with its top bit cleared, that is the u-coordinate of a point on curve25519 itself (below p and u^3 + 486662 u^2 + u a square mod p), never its twist; so every round-1 value is a point of the same prime-order subgroup. A partner run with any round-1 value off the curve is void (never answered, shown as "could not verify"). A round-2 value is the answering phone's scalar over the partner's round-1 value at the same position. Topic i is mutual when the two double-blinded values at i are equal.
- A stance counts only for the session whose tag it carries, so a session rewritten under the same id (another level) is joined again by both. A phone shows cards at the lower of the session's level and the level both currently agree to.
- The phase of an activity follows both stances (ADR-109 item 5): consent is never co-edited. Each phone keeps at most one stance, boundaries and key register of its own, at most 32 of its own notes, and one reply per invitation.
- A phone whose mode is off writes nothing here except removals and the withdrawal of its own key register.

## 13. Sticker Messages and Pack Sharing

- **Chat message kind Sticker:** content hash, format (static or animated), dimensions, frames, duration, up to three tags (chat type 11, section 6.2). The optional pack reference is not sent (ADR-070): which packs exist stays on each phone (STICKERS.md section 5 rule 3).
- **Hash first (implemented as Done and Request, ADR-070).** StickerHave and StickerNeed are not separate messages. A receiver that already holds a sticker with that hash answers Done (section 7) straight away and never sends Request, so no byte moves; the Done is owed like any other. A receiver that lacks it sends Request, which is StickerNeed. The lookup is one primary-key read of the sticker table.
- **PackOffer:** pack identifier, name, cover hash, list of sticker hashes with tags and ordering, kind. **PackAccept** carries the accepted subset; **PackDecline** ends it. Sticker bytes then move over the transfer channel only for hashes the receiver lacks.
- **Collaborative packs** are shared collections of type stickerpack.
- **Sticker overlay reaction (watch and call):** overlay channel event with the sticker hash; if the receiver lacks the sticker the event falls back to a default heart and a background fetch is started.

## 14. Presence Extensions (control channel)

Presence adds optional, individually gated fields: time zone identifier, local sleep window, mood, battery band, home city identifier, activity. A field is sent only if its sharing toggle is on. As built (ADR-092), the time zone and sleep window are not control messages: they travel as the shared collection 0x0401 of section 12.5, so they reach a partner who is offline at the next session and a withdrawal is delivered like any other edit. Additional control messages: **Pulse** (thinking of you, with haptic pattern identifier; as built it is a chat-ratchet signal, section 14.1), **CheckIn** (kind and optional short note; as built a chat-ratchet signal, section 14.1, ADR-093), **CallMe** ("call me when you're free", section 14.1), **TalkRequest** and **TalkAnswer** (as built TalkAsk and TalkReply, section 14.1), **HoldHands** (touch state with timestamps), **TouchStroke** on the overlay channel (batched points, bounded rate), **SnapshotRequest, SnapshotAccept, SnapshotDecline, SnapshotCountdown**, **DeckAnswerCommit and DeckAnswerReveal** (commit hash first, plaintext after both commits). All are gated by capability exchange so older versions ignore them. Sealed items need no control message: they travel as the shared collection of section 12.5 (ADR-089).


### 14.1 Together Signals: Implementation and Wire Format (M9A, ADR-087)

"Thinking of you" pulses (COUPLE_FEATURES.md B4), "Can you talk?" (A4), check-ins (B3) and "call me when free" (H3, ADR-093) ride in the chat ratchet as chat message type 14 (section 6.2), behind Caps feature bit 26, never outside it. The code is core:protocol `TogetherCodec` and feature:together `TogetherEngine`, linked through core:shared `TogetherSyncPort`.

Big-endian; every message has exactly its size. Times are the sender's clock in epoch milliseconds (i64, 0 to 2^48 - 1), a display hint only.

| Type | Name | Body after the type byte |
|------|------|--------------------------|
| 1 | Pulse | id (16), sent (i64), pattern (u8: 1 Tap, 2 Heartbeat, 3 Kiss, 4 Knock, 5 Hug), count (u8, 1 to 50: taps queued while apart travel as one) |
| 2 | TalkAsk | id (16), sent (i64) |
| 3 | TalkReply | id (16), question (16: the TalkAsk it answers), sent (i64), answer (u8: 1 Now, 2 In 10 minutes, 3 Later tonight, 4 Can't today), flags (u8: bit 0 "free to talk", allowed only with answer 1 or 2 and set only while the answerer shares presence; other bits 0) |
| 4 | Ack | count (u8, 1 to 16), ids (16 each): these signals are stored on the sender of the Ack |
| 4 | Features (ADR-093) | an Ack of count 1 naming the reserved identifier: 6 zero bytes (a zero clock, which no phone makes), the tag "nookTF" (6e 6f 6f 6b 54 46), then the feature bits (u32: bit 0 check-ins and types 5 to 7; others reserved, sent as 0) |
| 5 | CheckIn (ADR-093) | id (16), sent (i64), kind (u8: 1 Arrived safely, 2 Home, 3 Going to bed, 4 Awake, 5 Leaving now), note length (u8, 0 to 200), note (strict UTF-8, at most 80 characters, no control characters, line or paragraph separators, bidi embeddings, overrides or isolates) |
| 6 | CallMe (ADR-093) | id (16), sent (i64): "call me when you're free"; a newer one replaces an older one |
| 7 | CallMeDone (ADR-093) | id (16), request (16: the CallMe taken back), sent (i64) |

Rules:
- **Total parsing.** An unknown type is PROTOCOL_UNKNOWN_TYPE, an out-of-range field PROTOCOL_INVALID_FIELD, extra bytes PROTOCOL_TRAILING_BYTES, more than 258 bytes PROTOCOL_OVERSIZE. Patterns and answers are closed enumerations: a new value needs a new Caps bit. Check-in kinds are a closed enumeration too, and a new kind or a new Together type needs a new Together feature bit (ADR-093). A Together payload that does not decode ends the chat session as a security failure (ADR-060).
- **Delivered means stored.** A Pulse, TalkAsk, TalkReply, CheckIn, CallMe or CallMeDone is stored on the receiving phone, then acknowledged with an Ack; a duplicate (by id, last 64) is acknowledged again and applied once. Features is never stored or acknowledged, and it is applied before the receive limit. The sender keeps each signal until its Ack and sends it again on every new session and on every resync. Nothing is acknowledged while the receiver's storage is locked or the write failed.
- **Bounds.** At most 16 unacknowledged signals per phone. Sending: pulses 6 at once, then one per 10 s, and questions 2 at once, then one a minute; a tap on a pulse that has not left raises its count instead. Receiving: 30 at once, then one a second (more are dropped unacknowledged). Pulses arriving within 2 minutes of the newest pulse card join it. At most 3 haptics at once, then one per 5 s, and one notice a minute.
- **Haptics.** The receiver plays its own fixed waveform for the pattern number; nothing on the wire sets a duration or strength.
- **Feature exchange (ADR-093).** Each phone sends Features first on every link and after every resync; it is never acknowledged. Types 5 to 7 are sent only after the partner announced bit 0 on the current link: a build that predates them reads Features as an Ack of nothing, never announces the bit, and is never sent a type it would refuse. Check-ins: 4 at once, then one a minute, at most 4 waiting; setting CallMe: 2 at once, then one a minute (taking it back is not limited). A CallMe lasts 12 hours (the receiver counts from the clamped send time) and clears on both phones, without a message, when a call connects; CallMeDone follows only when a request may be on the partner's phone (any CallMe left since the last stored CallMeDone), and the receiver then removes its request card whatever request the CallMeDone names.
- **Closed Nook.** Not carried by the mailbox yet: mailbox kinds Pulse and TalkRequest stay reserved (section 17), and signals wait for the next session.

## 15. Location Messages (location channel and mailbox)

- **Channel:** a dedicated location data channel, ordered, no retransmissions, latest-wins by sequence number.
- **ShareStart:** share identifier, mode, precision label, start, expiry, extras flags, protocol capabilities. **ShareAccept / ShareDecline** for requests. **ShareExtend, ShareStop** (either side may stop; stop is final), **ShareEnded** acknowledgment.
- **LocationUpdate:** share identifier, sequence, timestamp, coordinates at the chosen precision, accuracy, optional speed, bearing, altitude, battery band, motion state.
- **LocationRequest:** a request to start a share with suggested duration.
- **SafeWalkStart, SafeWalkCheckIn, SafeWalkArrived, SafeWalkAlert**, **SosAlert** (with burst flag), **PlaceEvent** (arrived or left, user-chosen label).
- Receiver rules: drop updates past expiry, with older sequence, from a non-active share, or exceeding the rate limit; sizes bounded; all payloads sealed.
- Mailbox form: the same messages, sealed with the mailbox ratchet, published to the partner's room subtopic with a retain flag only for LocationUpdate and a mandatory clear on stop or expiry. As built (ADR-117, section 15.2): mailbox kind 14 carries one padded Live update or Stop, on the partner's mailbox topic; at a share's end the Stop is retained in place of the update, then cleared on every broker that may hold either (section 17.1).

### 15.1 Live Location, Part 1: Implementation and Wire Format (M9E, ADR-106)

Implemented (core:protocol `LocationCodec`, core:rtc `LocationTransport` on `PeerSessionManager`, feature:location `LocationEngine`). Live path only: the mailbox form above, Find each other, Safe walk, SOS and places are not built. The planned ShareStart, ShareExtend and ShareEnded are folded into the update (every update carries the share's mode, precision and remaining time) and Stop.

Each location frame carries exactly one message: the type byte, then exactly its body, padded to exactly 64 bytes (u16 length, the message, then zeros that must be zero; anything else is malformed), so a frame's size never tells an observer which message it is. Integers are big-endian. Times are relative (milliseconds left, the fix's age, the window in seconds), never wall clock, so the two phones' clocks never matter. Identifiers are 8 random bytes, never all zero.

| Type | Message | Body after the type byte | Size |
|------|---------|--------------------------|------|
| 1 | Update | share id (8), sequence u32 (1 to 2^32-1), mode u8 (1 Live, 2 Once), precision u8 (1 Exact, 2 Approximate, 3 City), remaining ms u32 (1 to 604,800,000), fix age ms u32 (0 to 600,000), window s u16 (1 to 3,600: the next update comes within it), latitude i32 (degrees × 10^7, ±900,000,000), longitude i32 (±1,800,000,000), accuracy m u32 (1 to 50,000), flags u8 (bit 0 low battery; other bits must be 0) | 38 |
| 2 | Request | request id (8), suggested duration ms u32 (1 to 604,800,000), suggested precision u8 | 14 |
| 3 | Answer | request id (8), answer u8 (1 Accepted, 2 Declined), share id (8): the share the acceptance started, all zero exactly when declined | 18 |
| 4 | Stop | share id (8), reason u8 (1 Stopped, 2 Expired, 3 Unavailable) | 10 |

Golden bytes (unpadded): `04 0102030405060708 02` stops share 0102…08 as Expired; `02 a1a2a3a4a5a6a7a8 0036ee80 03` asks for one hour at City precision. Every golden form is frozen in `LocationCodecTest`.

Rules:
- **Gating.** Sent and accepted only on a session where both phones announced Caps bit 31 (section 5). Once the partner's Caps is known, a location frame from a partner that did not announce it is a security failure, checked before anything else. Frames that arrive before the partner's Ready and Caps are dropped unopened but remembered: if the Caps then lack bit 31, that is the same security failure.
- **Sender bound.** The sampling policy sends at most one update a second; behind it the session manager refuses more than 4 location frames a second, burst 8, whatever its callers ask. A send never waits or queues: Busy or Closed drops it, and the next sampling window sends a fresh update.
- **Receiver bound.** An opened payload that is not exactly 64 bytes is zeroed and closes location for that session (the session goes on). The session queue holds 16 opened payloads and drops the newest beyond that; every plaintext copy is zeroed once read. A payload that does not decode turns location off for the rest of that session.
- **Latest wins.** The receiver drops an update whose sequence is not above the last one of the same share, an update for any of the last 32 shares that stopped or expired on this phone (a share is never revived), and anything above 2 updates a second (burst 6). A new share id from the partner replaces the current share (the partner started it by their own action).
- **Expiry on both phones.** The sharer ends its share at its own boot-clock deadline and sends Stop (Expired). The receiver computes its own deadline as the update's arrival plus the remaining time and wipes the point and trail then, whatever the sharer's phone does. A Once snapshot is kept one hour. Both deadlines are checked against the boot clock every second, on every fix and before every send (ADR-106 amendment), so no update is sent after the deadline even if a timer paused in deep sleep.
- **Owed Stops.** Every Stop (the sharer's, and the viewer's "Stop seeing") is sent once in every session until the share's own end, whether or not an earlier session took it (the partner may have missed it): on Busy or Closed it is retried within the session after 1 second, doubling to 32 seconds, and it is kept in the sharer's or viewer's ledger across a process death. At most 8 are owed. A Stop therefore arrives more than once; a repeated Stop is harmless (the share is already ended, and its id is remembered as ended). A Stop for a share the receiving phone holds as interrupted, or only as a live mark while its storage is locked, ends that share there too.
- **Restarts.** After a process death a share is never continued by itself (ADR-106 amendment 2): it is offered to the person, and continues only on their tap, above the highest sequence it reserved (blocks of 256 recorded before use in a ledger that works while Nook is locked), so the receiver never drops a resumed share's updates as old. Until then the receiver sees it go quiet. If a block cannot be recorded, nothing more is sent. A share stopped before the process died, or whose process the person force-stopped, is never continued.
- **Requests.** A request never starts a share. The receiver's person answers, choosing duration and precision; while sharing, paused, or with "Never accept location requests" on, the answer is an automatic Declined, indistinguishable from a person's. At most one request a phone, lapsing after 5 minutes; a phone takes at most 2 requests a minute.
- **Stop from the viewer.** A Stop for the receiving phone's own share ("Stop seeing" on the other phone) ends that share, final.
- **Precision.** Approximate and City points are the centre of the person's cell in a stateless partition (600 m and 16 km cells, each edge moved by a secret per-pairing shift of up to 0.2 of a cell), never the exact point; a change of cell is shown after a fresh random 0 to 3 sampling windows. Their accuracy is the farthest the true point can be, 594 m and 15,839 m, and never better than the platform's; their fix age is always 0, and their window is fixed (30 seconds and 5 minutes) whatever the motion (ADR-106 item 4 and amendments; LOCATION_SHARING.md section 14 states the guarantee).
- **Live only.** No location message is stored, logged or put in a notification; the receiver keeps the latest point and a trail of 64 points in memory only. The chat shows system lines without coordinates (section 6.2 system codes `location.*`, own rows, never sent).
- **Size.** A location frame is 12 + 24 + 64 + 16 = 116 bytes whatever it carries.

### 15.2 Live Location, Part 2: Mailbox Path, Long Shares and Find Each Other (M9E, ADR-117)

Implemented (core:protocol `LocationCodec` and `MailboxCodec`, core:signaling `Mailbox`, core:rtc `LocationMailbox`, feature:location `LocationEngine`). Everything in section 15.1 stays; this adds:

| Type | Message | Body after the type byte | Size |
|------|---------|--------------------------|------|
| 5 | FindInvite | find id (8), duration ms u32 (1 to 900,000) | 13 |
| 6 | FindAnswer | find id (8), answer u8 (1 Accepted, 2 Declined), the answering phone's Find share id (8): all zero exactly when declined | 18 |

and update **mode 3, Find**: valid only with precision Exact (1) and at most 900,000 ms left. Every message is still padded to exactly 64 bytes, so a location frame stays 116 bytes. Golden bytes (unpadded): `05 b1b2b3b4b5b6b7b8 000dbba0` invites to 15 minutes; `06 b1b2b3b4b5b6b7b8 01 0102030405060708` agrees with Find share 0102…08. Frozen in `LocationPartTwoWireTest`.

Rules:
- **Gating (Caps bit 33).** FindInvite, FindAnswer and Find updates are sent and accepted only on a session where the partner announced bits 31 and 33; from a partner without bit 33 they turn location off for that session (the rule of an undecodable payload).
- **Find each other.** A FindInvite is the asker's consent; the partner's person agrees with a tap, which starts that phone's Find share and sends FindAnswer (Accepted) naming it; the asker's Find share starts when that arrives. Each Find share is Exact, at most 15 minutes, live path only, never stored and never resumed. A Find update is taken only from the partner's agreed Find share. An invitation lapses after 2 minutes; a phone that is paused, never accepts requests, or already shares declines it (looking like a person's decline). Either Stop, either end or a lost session ends Find on both phones: each stops its own Find share (Stop owed) and sends Stop for the partner's (owed, and refused here). A FindAnswer (Accepted) for an invitation no longer held is answered with Stop for the named share.
- **Long shares.** The remaining time of a Live update is never more than the sender's confirmation deadline (a day after the start or the last confirmation, LOCATION_SHARING.md section 15); after a confirmation the next update carries the later end. The wire bound stays 7 days.
- **Mailbox path.** See section 17.1, kind 14. The mailbox carries Live updates and Stops only. A Live update sent through the mailbox keeps the share's own sequence, so latest-wins holds across both paths. The receiver measures its time left from the message's `sent at` (the sender's clock), drops it when that time ran out before arrival, and shows it with its age.

## 16. History Sync and Restore Messages

- **Digest exchange (every connection):** per-day digest entries (day, message count, rolling hash of identifiers, attachment hash count and hash). Mismatch leads to **DayRepairRequest** and **DayRepairData** for only the differing items. As built (M6B, ADR-071), section 16.1 replaces this: no attachment hashes, ranges of days instead of single days, and identifier lists instead of repair data.
- **RestoreInvite (carried in the invitation):** restore token, source identity, expiry, requested scope hint.
- **RestoreRequest / RestoreApprove / RestoreDeny / RestoreCancel** with a mandatory prior SAS confirmation flag.
- **RestorePlan:** counts per category and total bytes, so the requester can show progress.
- **RestorePage:** category, cursor, items (messages newest first), per-item hash; **RestoreAck** with the last committed cursor.
- **RestoreAttachment:** uses the transfer channel frames with a restore context so attachments resume and verify by hash.
- **RestoreComplete:** both sides record the audit line and destroy the token.
- **As built for messages (M6B part 2a, ADR-072):** section 16.2 replaces RestoreInvite, RestoreRequest, RestoreApprove, RestoreDeny, RestorePage, RestoreAck and RestoreComplete for messages. The invitation is a restore code (section 2.5). The approval is the source's device credential prompt plus the safety words of the pairing it starts. Pages carry no per-item hash: they ride in the chat ratchet, which authenticates every message. RestoreAttachment and the other categories come with later parts.
- **BuddyBackupPut / BuddyBackupGet / BuddyBackupInfo / BuddyBackupDelete:** opaque blobs with version, size, and authenticated header; the holder cannot read content. As built (ADR-104), section 16.5 replaces them with BuddyOffer, BuddyHave, BuddyDelete and BuddyFetch, and the blob itself moves on the transfer channel.

### 16.1 History Checks: Implementation and Wire Format (M6B, ADR-071)

History check messages ride in the chat ratchet as chat message type 12 (section 6.2). They are never sent outside it, so they inherit its authentication and post-quantum protection. The code is core:protocol `HistoryCodec` and core:history `HistoryEngine`.

**Coverage.** A message is covered when all of these hold:
- it arrived or was written under the current pairing (its pairing epoch, kept by the phone itself and advanced by every unpairing; never an identifier's time);
- its identifier's time is at or after the later of the two phones' pairing times;
- it is not a System item, not view-once and not disappearing;
- it is incoming, or outgoing and acknowledged by the partner (Delivered or Read).

Deleted messages stay covered: a tombstone is held. A message's day is the UTC day (days since 1970-01-01) of the time inside its identifier. Coverage runs from the day of the later pairing time to tomorrow by the receiving phone's clock.

**Digest.** The digest of a set of messages is its count and the XOR of every item hash, where an item hash is the first 16 bytes of `SHA-256("nook/v1/history/item" ‖ identifier bytes)`.

**Flow** (one check per session; anything out of turn stops it):
1. The phone of rank 0 sends Start 10 seconds after the session's chat is ready, and again every minute (at most 10 times) until the partner's first Digest arrives: a type 12 that reaches the partner before this phone's feature bits do is dropped there. Only rank 1 accepts a Start, once, and ignores repeats; nothing else is accepted before it.
2. The partner answers with a Digest of the whole coverage.
3. A phone that receives a Digest compares every range with its own, newest first. Equal ranges end there; a range wholly outside its coverage is ignored. A differing range longer than a day is split into at most 16 parts, whose digests are sent back in Digest messages of at most 32 ranges. A differing single day is queued.
4. Queued days are listed with the answer flag, at most 2 waiting for the partner's pages at once.
5. A phone that receives the last page of a day it did not ask about sends its own pages of that day without the answer flag. Pages without the answer flag are accepted only for days this phone asked about. A day is listed at most once per session. A day the answering phone does not compare (outside its coverage, more than 6,400 messages, or dropped because a page came out of order) is answered with one empty page with the "not compared" flag (bit 2), and nothing is repaired from it. A page out of order drops only its day for the session; its later pages are ignored.
6. Each phone repairs only its own side:
   - its own covered messages the partner does not list go back to its outbox. They must have been found missing in two checks (remembered in memory only, so a restarted app starts counting again), and be older than 2 minutes both since written and since acknowledged. Messages kept from before this version are never put back. An attachment is offered again under a new transfer key, and only while its encrypted file is still on the phone. Chat reads its outbox again from the oldest message put back, once the check settles.
   - its own messages the partner lists but this phone holds as Queued, Sending or Sent become Delivered (a deleted one too; it stays deleted).

   A phone never sends the partner's messages back and never undoes a deletion.

All integers are big-endian. Pairing times (`since`) are i64 milliseconds, 0 to 2^48 - 1, and must not change within a check. Days are u32, at most 100,000. A message is at most 8,000 bytes, and nothing may follow it.

| Type | Name | Fields |
|------|------|--------|
| 1 | Start | since |
| 2 | Digest | since, range count (u8, 1 to 32), ranges in increasing order and disjoint: from day (u32), to day (u32, at least from), count (u32, at most 2^31 - 1), hash (16) |
| 3 | DayItems | since, day (u32), page (u8, 0 to 15; page 15 must be the last), flags (u8: bit 0 last page, bit 1 answer, bit 2 not compared, which requires page 0, the last flag and no items; other bits zero), item count (u16, at most 400), items: identifier (16, distinct within the page), mark (u8: bit 0 written by the sender of the page; other bits zero) |

**Bounds per session** (`HistoryLimits`):
- Received: 256 Digest messages, 1,024 pages, 2,000 repairs, at most 4 days being collected. Waiting to be handled: 256 Digest messages and 64 others, counted apart, so an honest narrowing burst never overflows.
- Sent: 2,048 messages and 16 MiB.
- A day of more than 6,400 covered messages is not compared item by item.
- A check is best effort. Out of turn, past a bound, past its waiting bounds, or when chat reports that frames of the session may have been lost, it stops, and its remaining messages are dropped until the next session; the chat session goes on.
- A malformed payload ends the chat session as a security failure: it was authenticated by the ratchet, so only a broken or hostile partner sends one.
- New types or flags need a new Caps bit, because an older partner refuses them as malformed.

### 16.2 Partner-Assisted Restore: Implementation and Wire Format (M6B part 2a, ADR-072)

Restore messages ride in the chat ratchet as chat message type 13 (section 6.2), on a strict port. They are never sent outside it. The code is core:protocol `RestoreCodec` and core:history `RestoreEngine`.

**Roles.** The pairing coordinator records the roles; they are pairing-scoped settings, deleted by any unpairing:
- the **source** is the phone that kept the history. It made the restore code and swapped the lost identity for the new one after the linger (ADR-072 item 4);
- the **requester** is the new phone that joined with the restore code.

A phone acts on a restore message only when its stored role names the current Verified partner.

**Flow.**
A link is bound to the Verified partner it was opened with. Once the partner's identity changes (a restore's swap), restore messages on that link are neither sent nor answered (ADR-072 amendment item 15).

1. **Rounds (source).** 5 seconds after the session's chat is ready, so chat's own outbox goes first, the source starts a round from its stored cursor:
   - when nothing restorable is left below the cursor, it sends only Done;
   - otherwise it sends Plan, with the number of messages it sends in all and the next page's sequence number, then pages newest first, at most 4 unacknowledged.
   While storage is locked it tries again every 30 seconds, at most 10 times. When no Ack has arrived for 60 seconds, it starts a new round from the cursor, at most 20 times a session. Sequence numbers only grow within a session.
2. **Pages.** Each page holds whole messages, each older than the one before it, filled up to 9,000 bytes or 400 messages.
3. **Import (requester).** The requester takes pages only after a Plan and only in sequence order:
   - a page of an earlier round is ignored;
   - after a gap, or a page it could not store, it waits for the next round's Plan.
   It drops any item whose identifier time or creation time is not before its own pairing time: restored history predates the restore. It imports each page in one transaction:
   - a message whose identifier it already holds is kept as it is;
   - only new rows are counted.
   It then sends Ack with the page's sequence number and its oldest identifier.
4. **Ack (source).** An Ack of an earlier round's page is ignored. Any other Ack must match the oldest unacknowledged page, or this session's restore stops. The source then stores the page's oldest identifier as its cursor and adds the page to its sent count, in one transaction. A session that ends mid-restore resumes from the cursor in the next session; pages sent again import nothing twice.
5. **Done.** When no message is left below the cursor and every page was acknowledged, the source sends Done with its sent count. The requester ends its restore state, adds the local line "History restored" and answers Done. On that answer the source ends its own state, adds the same line, and moves chat's "changes sent" mark back to the swap time, so an edit, deletion or reaction that overtook its message is sent again.
6. **Cancel.** Either phone can send Cancel. Either way, both phones end the restore state and add the local line "Restore cancelled". What was imported stays. A Cancel that cannot be sent at once is stored and sent first in the next session.
7. **A message this phone has no role for** (a stale restore):
   - Page and Ack are answered with one Cancel per session, so the other phone ends its stale state;
   - Done is answered with Done once per session, because the answer to an earlier Done was lost;
   - Plan and Cancel are ignored.

**What is sent** (ADR-072 item 9): messages of the current pairing epoch that are text, not deleted, not view-once, not disappearing, with no attachment, and incoming or acknowledged by the partner (Delivered or Read). Nothing else is sent:
- System lines;
- stickers;
- messages of an earlier pairing.

**Transformation.** The source turns each message around for the requester:
- a message the source received (written by the requester) becomes the requester's own, Read when the source had read it (at or before its read position), Delivered otherwise;
- a message the source wrote becomes the requester's incoming, read when the requester had read it (the source's copy is Read).

The requester keeps no edit time on its own restored messages, so chat never sends their edits again.

All integers are big-endian. A message is at most 9,000 bytes, and nothing may follow it.

| Type | Name | Fields |
|------|------|--------|
| 1 | Plan | messages (u32, at most 2^31 - 1), next page's seq (u32) |
| 2 | Page | seq (u32), item count (u16, 1 to 400), items newest first with distinct identifiers: identifier (16), flags (u8: bit 0 the requester wrote it, bit 1 read, bit 2 edited, bit 3 capture-protected, bit 4 reply; other bits zero), kind (u8: 1 text; others refused), created (i64 ms, 0 to 2^48 - 1), [edited (i64 ms, same range) when bit 2], [reply identifier (16) when bit 4], body (u16 length, 1 to 8,192 bytes of UTF-8) |
| 3 | Ack | seq (u32), oldest identifier of that page (16) |
| 4 | Done | messages (u32, at most 2^31 - 1) |
| 5 | Cancel | (no fields) |

**Bounds per session** (`RestoreLimits`):
- received: at most 4 pages and 64 other messages waiting to be handled. A page past its bound is dropped and the requester waits for the next round; past the other bound this session's restore stops and the next session resumes from the cursor;
- a chat resync (a frame chat could not open, or a new ratchet's first contact, which chat signals before that frame's own restore message) does not stop the restore: the requester takes no page until the source's next round. A source that resyncs starts that round at once; otherwise its Ack watch does;
- sent: at most 4 pages unacknowledged, and at most 21 rounds in a row without an Ack (each Ack resets the count). A page that could not be sent keeps its sequence number and goes next;
- the source reads at most 200 rows for one page;
- a busy chat link is waited out 8 times with growing pauses, then left to the Ack watch; a closed one ends the session's restore.

**Calls (CALL_QUALITY.md principle 1, rule 16).** While a call is active the source sends no pages; Plan, Ack, Done and Cancel are a few bytes and still pass. The Ack watch counts no rounds during the pause, and the pages resume when the call ends.

**Failures.**
- A malformed payload ends the chat session as a security failure: it was authenticated by the ratchet, so only a broken or hostile partner sends one.
- A failed import sends no Ack, so the page comes again in the source's next round.
- A Done that reaches the source while its storage is locked is not answered; the requester's Done comes again with the next round or session.
- When the restore ends, finished or cancelled, chat is asked to send the changes made since the swap at once.
- New kinds or flags need a new Caps bit.

**Shared hold.** Both phones set the shared hold when the restore starts (ADR-072 item 10). While it is set, shared sync (section 12.4) stops at its start with PEER_STATE_DIVERGED: nothing is sent and anything received is dropped. A local write is refused too. The hold's stored value names the phone's role in the restore that set it (`source` or `requester`) and stays with the hold after that restore ends; any value means held. The one exception is on the source of the restore only (a hold of `source` and no requester key; a hold of `1` from an earlier build counts as the source's only with the source's key or swap time stored), in an owner-written collection type (one whose items each phone writes only for its own person, as section 12.5's 0x0401): the removal of an item that only this phone added and whose current value this phone wrote, which only withdraws what its person shares. A Remove clears every Add it has seen, so an item the partner also added is never removed under the hold, and the requester takes no write at all (ADR-103 amendments B and C). Between phones that both announced bit 29 it ends after a completed collection phase (section 16.4); otherwise it stays.

### 16.3 Restored Attachments and Stickers (M6B part 2b, ADR-073)

On a session where the partner announced Caps bit 21, a restore also carries the messages with a photo, video, voice note, file or sticker. Their files never ride in a page: a page describes each file and carries the key to fetch it, and the new phone fetches the file over the transfer channel (section 7) only when the person chooses. The code is core:history `RestoreEngine`, `RestoreItems` and `RestoreGrants`, and feature:chat `TransferEngine`.

**What is sent.** The section 16.2 rules hold, with one change: a message of the five media kinds with an attachment is sent too. Its file is offered with a key only when the source holds it:
- an attachment it sent, or received and fully stored, with its vault file and key;
- a sticker whose library row holds the file.
A message the source never fetched, or whose file was deleted, is described without a key; the new phone marks it failed at once with MEDIA_FILE_UNAVAILABLE ("Not on your partner's phone any more").

**Keys (ADR-073 item 2).** The source makes one random 32-byte restore secret per restore, sealed under its vault key with associated data L("nook/v1/vault/restore-media") followed by the UTF-8 bytes of the partner's stored identity-hash text, and bound to that partner. Each item's transfer key is HKDF-SHA256(secret, salt empty, info = L("nook/v1/restore/transfer-key") followed by the item's 16-byte message identifier), 32 bytes. Known-answer vector: tools/vectors/restore_media_m6b.py. An own item still offered live keeps that offer's key instead, so either fetch works. The chunks are sealed exactly as for a live offer (section 7), under the item's key and with its message identifier.

**The grant (ADR-073 items 5 and 6).** The secret is the source's grant. While it lives, the source answers a transfer Request for a restored item:
- only for a restorable media message of this pairing whose file it holds;
- with the key derived again for that item alone;
- without changing its own row: nothing about the source's copy fails, completes or moves.
Anything else is answered with Abort (Unavailable), as for an unknown item. Some cases get no answer at all, so that nothing fails for good and the new phone asks again later: storage on the source is locked (or its pairing cannot be read), the restore secret cannot be opened, and the source is in a call (rule 16 holds on both phones: a file being served stops before its next chunk when a call starts, without Abort). A restored file's Done is sent once and never owed. Every chunk is sent only while the grant it was asked under lives; when the grant ends, the stream stops before its next chunk with Abort (Unavailable). The grant ends, and with it every restored key, when:
- the requester sends MediaDone;
- either phone cancels the restore;
- the person on the source taps "Stop";
- 14 days have passed since the swap;
- the phones unpair.

A grant that ended is never opened again for the same restore (the same swap): a later round still sends the remaining items, without keys. Without a stored swap time no grant opens at all.

**Order and calls.** Text first, as before; restored files are fetched after live offers, newest first. The new phone starts none during a call, and a running one stops at its next chunk (its partial file is kept); a live offer accepted while a restored file is being fetched goes first, the restored one resuming after it. The source sends MediaPlan once per session, before the round's Plan, only when pages remain and it holds files to serve; its counts are the files it holds. A source with none sends no MediaPlan and opens no grant. Only a partner that announced Caps bit 21 in the session is sent, or heard on, MediaPlan and MediaDone.

**Cursor.** A round that carries files stores its cursor tagged "m:". A cursor stored by a text-only round skipped every file above it, so a media round starts again from the newest; pages sent again import nothing twice.

**New phone.** It imports each item's message, then for a new message only:
- an attachment row named by the message identifier, source Restored, not accepted, with the item's key;
- for a sticker, a library offer by hash. A sticker already in the library becomes sensitive if this one is, and never less so.
Nothing is fetched until the person taps "Restore" on an item or "Restore photos and files" on the banner. A fetched item settles as Sent or Received by its message's direction. A restored sticker whose file the library holds already settles at once, with nothing to fetch. Once the text restore is done and no restored file is still to fetch or decide on, it sends MediaDone, once a session in up to three sessions in case one is lost with its link; it is idempotent at the source. The media phase starts with the first MediaPlan or the first stored restored file with a key, whichever comes first, so a lost MediaPlan loses nothing. 14 days after that, or when either phone cancels the restore during its text phase, every restored file still to fetch, chosen or not, is given up with MEDIA_FILE_UNAVAILABLE: its key is dropped and any partial file is shredded.

**Wire additions** (all big-endian):

| Type | Name | Fields |
|------|------|--------|
| 6 | MediaPlan | items (u32, at most 2^31 - 1), bytes (i64, 0 to items cap times the attachment cap; 0 when items is 0) |
| 7 | MediaDone | items (u32, at most 2^31 - 1) |

Page items gain:
- flags bit 5 (HELD): a 32-byte key follows the item's media or sticker fields;
- flags bit 6 (SENSITIVE): a sensitive sticker. It is allowed only on a sticker and only with bit 3 (capture-protected).
- kinds: 2 photo, 3 video, 4 voice note, 5 file, 6 sticker.
The body is 1 to 8,192 bytes for text, 0 to 1,024 (a caption) for the four attachment kinds, and 0 for a sticker. After the body:
- media: size (i64, 1 to the attachment cap), media type (u8 length, 3 to 64 lowercase ASCII bytes as in chat type 8), content hash (32), width (u16), height (u16), duration (u32 ms), thumbnail (u16 length, at most the chat thumbnail cap), name (u8 length; empty unless a file), [key (32) when HELD];
- sticker: format (u8: 1 static, 2 animated), size (u32), content hash (32), width (u16), height (u16), frames (u16), duration (u32 ms), [key (32) when HELD]. The shape follows chat type 11's rules.
A key on a text item, a sensitive flag anywhere but a protected sticker, a caption on a sticker, a name on anything but a file, and any field outside these bounds are refused as malformed.

### 16.4 Restored Shared Collections, Scope and Delay (M6B part 2c, ADR-103)

On a session where both phones announced Caps bit 29, a restore also carries the scope and every shared collection. The code is core:protocol `RestoreCodec` and `RestoreSharedCodec`, core:shared `SharedRestore` and core:history `RestoreEngine`. A phone never sends these kinds to a partner without bit 29 and ignores them from one.

**Rounds (source).**
- Each round starts with Scope (12), then the message phase of section 16.2.
- When every message page was acknowledged and the scope gives collections, the round sends SharedPlan, then SharedPages from the stored export cursor (at most 4 unacknowledged), then SharedDone, then Done.
- Sequence numbers continue those of the session's message pages.
- A round whose message cursor is exhausted goes straight to the collection phase. One whose export cursor is at its end sends SharedPlan, SharedDone and Done.
- The Ack watch of section 16.2 covers SharedAck too.

**Security delay.** No round starts before the delay chosen in Settings has passed, fixed the first time the restore is looked at (ADR-103 amendment): both the stored wall-clock deadline (`restore.source_start_at`) and the real time waited (`restore.source_wait`, counted on the boot clock and never faster than the wall clock) must have passed. A shorter delay chosen in Settings counts only after the delay it replaces has passed. While a "Cancel restore" is still to be confirmed (storage locked), nothing but Cancel is sent.

**Scope.** The scope is fixed (`restore.source_scope_locked`) in the transaction before the first message of the first round, and a later choice is refused. A stored scope that cannot be read gives Chat only. Plan and MediaPlan count only what the scope gives.

**Export.** For every collection of a registered type, co-edited types first and owner-written types (section 16.2) last, each group in identifier order (ADR-103 amendment C9). The order is a property of the source only: the requester takes records in any order.
- one CollectionRecord, then its item rows in item order, then its operations by author and counter (the source's own, then its partner's);
- the cursor names the collection, the phase, the last row sent and a fingerprint of the collection's counters, clock and sizes. If the fingerprint changed when the export resumes, the collection is sent again from its record;
- everything is turned round to the requester's view: MINE and PARTNER swap for operation authors, register writers and the add and clear counters;
- the record's own counter is the source's held counter, and the record holds the source's own counter;
- acked equals the source's held counter;
- partner seen and partner clock are the context and clock of the source's latest own operation, or 0 when compaction removed it.

**Import (requester).**
- Pages are taken in sequence after a SharedPlan, as in section 16.2, and each page is imported in one transaction through core:shared, then acknowledged with SharedAck.
- A CollectionRecord replaces whatever the requester held of that collection.
- An item or operation is taken only for a collection whose record came and whose type is registered.
- Each import stays within the partner headroom of section 12, the total byte bound, the record's counters (an operation's counter is at most its author's counter), and the registered item types.
- Anything else is not taken and marks the import incomplete, which keeps the hold.
- SharedDone is noted. On Done:
  - with SharedDone noted, the requester stores the rank SharedPlan named as `shared.rank`, sets `shared.rank_flip` when that rank differs from its session offerer rank, and deletes the hold. With an incomplete import (or no rank named) it keeps the hold and, in the same step, deletes every collection of an owner-written type it holds (they come afresh with a later restore; ADR-103 amendment C). A requester whose restore is cancelled does the same deletion, owed until storage takes it (amendment C7). Either way it sends SharedReleased (13) with what it did, then answers Done;
  - without SharedDone, it waits for the next round.
- A requester whose restore already ended answers a repeated Done with SharedReleased (whether its hold is gone) and Done, once per session. When storage refuses the read of its hold it sends neither, and answers a later Done instead (at most 8 tries a session).
- The source releases the same way, with its own stored rank, when the requester answers Done after SharedReleased with released 1. After released 0 it keeps its hold and ends the restore, so both phones keep it. Without SharedReleased in the session it does not end the restore; its next round's Done is answered with the word again (ADR-103 amendment B).
- Shared sync uses `shared.rank` for its materialization order and expects the session rank `shared.rank` xor `shared.rank_flip`.

**What is not sent.** Each phone's own ledgers (`sealed.records`, `daily.records`), the call log (there is none, only per-phone `session_log` diagnostics), sticker packs and the partner profile.

**Scope.** Rows of section 16.2 and 16.3 outside the scope are passed over like rows no page can hold. The scope is fixed before the first message of the first round (ADR-103 amendment A1), and a later choice is refused. The requester shows it. The source's media grant keeps the fixed scope (`restore.media_scope`) and serves no file outside it, also after the text restore ended; while a "Cancel restore" waits for storage it serves nothing.

**Wire additions** (all big-endian, inside chat type 13):

| Type | Name | Fields |
|------|------|--------|
| 8 | SharedPlan | collections (u32, at most 2^31 - 1), requester's rank (u8, 0 or 1), next page's seq (u32) |
| 9 | SharedPage | seq (u32), record count (u16, 1 to 160), records |
| 10 | SharedAck | seq (u32) |
| 11 | SharedDone | collections (u32, at most 2^31 - 1) |
| 12 | Scope | flags (u8: bit 0 media, bit 1 stickers, bit 2 collections, bit 3 from, bit 4 to; other bits zero), [from (i64 ms, 0 to 2^48 - 1)], [to (i64 ms, same range, not before from)] |
| 13 | SharedReleased | released (u8: 1 the requester's hold is gone, 0 it kept it; other values refused) |

Every record starts with its kind (u8: 1 collection, 2 item, 3 operation), the collection type (u16, not 0) and the instance (16):
- **Collection:** origin flag (u8: bit 0, the requester created it; other bits zero), own counter, held, partner seen, acked (u32 each, at most the section 12 counter bound; acked and partner seen not above own counter), clock, partner clock (i64 each, 0 to the section 12 clock bound; partner clock not above clock).
- **Item:** identifier (16), item type (u8), flags (u8: bit 0 deleted, bit 1 collection pending, bit 2 value present, bit 3 position present, bit 4 the requester wrote the value, bit 5 the requester wrote the position; other bits zero), value clock and position clock (i64), add and clear counters for the requester and the source (u32 each), operation count (u16, at most 512), [value (u16 length, at most the section 12 value bound)], [position (u8 length, a valid position key)].
- **Operation:** flags (u8: bit 0 the requester wrote it; other bits zero), then the operation as in section 12 (counter and seen u32, clock i64, kind, item, and the kind's field). Counter and clock are not 0.

A message is at most 9,000 bytes, and nothing may follow it. A malformed payload ends the chat session as a security failure, as in section 16.2.

### 16.5 Buddy Backup: Implementation and Wire Format (M6B, ADR-104)

Buddy backup messages are the payload of chat type 16, inside the chat ratchet (never under a static key, CLAUDE.md rule 19), only on sessions where the partner announced Caps bit 30. Each is a type byte then a fixed body; the codec (`BuddyCodec`, core:protocol) is total, refuses unknown types, trailing bytes, unknown flag bits and out-of-range values, and refuses any input over 122 bytes before reading it. The layout below is the one after the security re-review (ADR-104 amendment); bit 30 never shipped with the earlier one.

| Type | Name | Layout |
|------|------|--------|
| 1 | Offer | id (16, the transfer item id), purpose (u8: 1 Keep, the owner offers its newest blob; 2 Return, the keeper returns the blob to the owner's new phone), size (i64, 51 to 67,108,864: the 50-byte header and more, up to the one cap, `BuddyCodec.MAX_BLOB_BYTES`), hash (32: SHA-256 of the blob), transfer key (32), and for Keep only the return check (32: SHA-256 of the return token, below). 90 bytes for Return, 122 for Keep. |
| 2 | Have | flags (u8: bit 0 a blob is kept, bit 1 the latest offer was refused, bit 2 the latest Fetch's token did not match), and with bit 0: size (i64, 51 to the cap), hash (32), stored time (i64, 0 to 2^48 - 1 ms), header (50: the blob's first 50 bytes, copied verbatim; the keeper never interprets them). What the keeping phone holds for its partner now. |
| 3 | Delete | reason (u8: 1 the owner turned buddy backup off, so the keeper shreds the copy bound to the current pairing and any half-received one, never an orphan of an earlier pairing; 2 the keeper deleted the copy, so the owner stops offering until its person asks again) |
| 4 | Fetch | return token (32): the owner's new phone asks for the blob kept for it and proves the recovery code |

**The return token** (security re-review M5). token = HKDF-SHA256(key, empty salt, info = L(`nook/v1/buddy/return-token`) || header, 32 bytes), where key is the blob's Argon2id key; the owner sends SHA-256(token) with every Keep offer and the keeper stores it with the blob. The new phone derives the key from the typed recovery code against the header Have described, and sends the token in Fetch; the keeper compares SHA-256(token) with the stored check in constant time and answers with a Return Offer only on a match, otherwise with Have (bit 2 set), at most 4 times a session (later Fetches of the session are ignored). Testing a guess against the check costs the same Argon2id run as testing it against the ciphertext the keeper already holds, so the check is no new guessing oracle; the token is one-way from the key.

**Any type 16 payload that does not decode** (a size over the cap, an unknown type, Delete reason or Have flag included) is a protocol violation from a broken or hostile peer and ends the session as a security failure (security re-review L1; no unbounded stream of dropped input). Because of that, **a new buddy type, Delete reason or Have flag needs a new Caps bit**: bit 30 means exactly these four messages and their defined values. An Offer the keeper cannot take (no room: twice the size plus 64 MiB must be free; or it keeps an orphaned blob from a replaced pairing, ADR-104 item 7) is answered with Have, bit 1 set, describing the blob still kept. Before a pairing ends, a phone whose backup the partner keeps sends Delete (reason 1) on a session that is up (ADR-104 item 9), and neither phone offers, serves, receives or returns on that session again. The keeper answers at most 16 Requests per item and session.

**The blob on the transfer channel.** The offered blob moves with section 7's Request, Chunk, Ack, Done and Abort under the Offer's id and transfer key: 16,000-byte chunks sealed with the chunk key and bound to the id, index and last flag, a window of 32 chunks, an Ack every 16, resumable from the first chunk not held. The transfer engine hands the frames of ids the buddy engine claims to it and never treats them as attachments. The receiver decrypts the chunks into a new vault file while hashing it; only a matching SHA-256 and size replace the previous blob, in one transaction, after which the receiver sends Done and the old file is shredded. A chunk that does not open, a chunk of the wrong length or a hash that does not match ends the item with Abort (3 corrupt) and the previous blob stays. A blob that finishes after its pairing ended (its pending entry gone) is shredded, never stored. Nothing moves during a call (CLAUDE.md rule 16).

**The blob format** (opaque to the keeper). A 50-byte header: magic `NOOKBUDY` (8), version (u8, 1), content version (u8, 1), secret kind (u8: 1 recovery code, the only one; the passphrase kind 2 was removed before release and is refused), KDF (u8: 1 Argon2id), memory KiB (u32), passes (u8), lanes (u8), salt (32); the archive's bounds apply (ADR-082). Then one AES-256-GCM-HKDF streaming body (64 KiB segments, ADR-082's `StreamingFileCipher`) under the Argon2id key, with the header as associated data (domain labels `nook/v1/buddy/key` and `nook/v1/buddy/content`). Its plaintext is a sequence of records, each type (u8), length (u32, at most 128 KiB) and body: Manifest (content version u16, built time i64, parts u8), Settings in increasing key order, Stickers in increasing hash order each followed by Chunks (at most 64 KiB, every one but the last full) that hash to it and are a WebP of exactly its shape, Packs in increasing id order, Memberships in increasing (pack, hash) order naming an earlier pack and sticker, and one End whose counts and sticker bytes must match. Nothing may follow End. Known-answer vectors: `tools/vectors/buddy_m6b.py`.

## 17. Companion Link and Mailbox Kinds

Mailbox frame kinds: Hello (call invitation), Cancel (the caller gave up that call), Location (kind 14, ADR-117: live location while the phones have no session, section 15.2 and below), Waiting (something new waits in Nook, ADR-083; only while the sender shares "Tell your partner when you write"; sent at once for the first own message stored while the chat has no ready link, then at most once per 10 minutes in that spell apart and never twice within 60 s, only to a partner whose last session announced Caps bit 24; shown only by a Nook that is not in the foreground, for a partner that passes the ring's trust rule), Nudge, Pulse, CheckIn, TalkRequest, LocationShareMessages, SosAlert, SafeWalkAlert, SmallChat (a short plain text itself, ADR-086: only to a partner whose last session announced Caps bits 24 and 25, only while the sender shares both "Tell your partner when you write" and "Send short messages to a closed Nook", checked again before every part, never for protected, disappearing, view-once or media messages, and at most 120 parts a UTC day; it falls back to Waiting otherwise), SealedReveal reminders. All are sealed with the mailbox ratchet, signed by the sender, and fixed in size. Inbound frames are rate limited per broker by the fan-out, and the costly fast-forward has its own budget (17.1). The Companion Link service keeps a single long-lived subscription per healthy broker with keep-alive tuned for low power, backs off with jitter on failure, and reports broker health and battery cost.

### 17.1 Implementation and Wire Format (M5B, ADR-067)

Mailbox frames travel on directional mailbox topics, one per generation and UTC day (ADR-067 item 3), as raw MQTT payloads, outside the signaling envelope. Every value is big-endian; the code is core:protocol `MailboxCodec`. As implemented, the listener holds one subscription per listening day (carrying every held generation's topic) rather than the single long-lived subscription described above, and changes subscriptions only by difference.

**Frame** (exactly 377 bytes):

| Field | Size | Rule |
|-------|------|------|
| version | u8 | 1; anything else is PROTOCOL_UNSUPPORTED_VERSION |
| tag | 8 | names the generation for this day only: `HKDF(tag key, label("nook/v1/mailbox/tag") ‖ u32 day)[0..8]` |
| day | u32 | sender's UTC day |
| index | u32 | at most 2^31 - 1 |
| sealed | 296 | XChaCha20-Poly1305: 24-byte nonce, 256-byte ciphertext, 16-byte tag |
| signature | 64 | Ed25519 over `label("nook/v1/mailbox/signature") ‖ header ‖ sealed`, under the sending direction's signing key |

The associated data is `label("nook/v1/mailbox/frame") ‖ the 17 header bytes`, so the header cannot be moved to another key. The receiving side holds only the sender's public key, so a stolen receiving record cannot make frames anyone accepts. A frame of any other size is dropped before any cryptography.

**Message** (the 256-byte plaintext, one bucket):

| Field | Size | Rule |
|-------|------|------|
| kind | u8 | nonzero; 1 Hello, 2 Nudge, 11 Cancel, 12 Waiting (ADR-083), 13 SmallChat (ADR-086), 14 Location (ADR-117), 3 to 10 reserved, others from newer versions |
| sent at | i64 | sender's clock, epoch ms; refused when more than 2 minutes away from the receiver's clock (Location: up to 24 hours in the past, since the latest is retained; never more than 2 minutes ahead) |
| body length | u16 | at most 245 |
| body | length | Hello and Cancel: the 16-byte session nonce; Nudge and Waiting: empty; SmallChat: below; Location: below; reserved and unknown kinds: skipped |
| padding | rest | zeros; any nonzero byte is PROTOCOL_MALFORMED |

**Location body** (kind 14, ADR-117; length exactly 64): one padded location payload of section 15.1, holding a Live Update (mode 1) or a Stop; any other type or mode, a damaged payload or another length is PROTOCOL_INVALID_FIELD. Golden bytes: `0e 0000018bcfe56800 0040` then `000a 04 0102030405060708 01` and zeros is a Stop of share 0102…08 sent at 1,700,000,000,000. Older builds see kind 14 as reserved: authenticated, then ignored; they never announce bit 33, so they are never sent one.
- **Sending.** Only to a partner whose last session announced Caps bits 31, 33 and 24, only while the sender's own share runs with its verified notification, its person's "Keep updating when not connected" is on, there is no session at all (a session whose location channel closed, or whose Caps have not arrived, pauses it), and its device is unlocked (checked by the sender before every send, and by the sending tier's key on Android 9 and later). An Update is published as each topic's **MQTT retained message** where the broker reports retention available, with a message expiry of the share's time left (at most a day); at the share's end the Stop is published the same way, retained in place of the Update for as long as the Update could still be kept, so a broker that misses the clear hands out the Stop. The sender then clears what it retained (an empty retained message) **per broker**: a topic counts as clear only once every broker it sent a retained message to (less those that answered they keep no retained messages) took the clear; after a process death today's sending topics are owed by every configured broker. Retried until taken or expired; a later retained send clears an earlier topic it no longer uses. **What brokers learn:** no position, but the sender's network address on each publish (approximate location), the time and rate of updates (with Exact, the rate shows moving or still), which frames are location (only location carries the retain flag), and when a share ends (the retained Stop and the empty clear). Rate: section 15.2 and LOCATION_SHARING.md section 15 (Exact 30 to 60 seconds moving, 3 to 5 minutes still; Approximate 3 minutes and City 5 minutes fixed; at most 512 Exact updates a UTC day at the faster rates).
- **Receiving.** The Companion Link's inbox hands it to the location engine (at most 4 waiting), which applies section 15.2's rules.

**SmallChat body** (kind 13, ADR-086; length 19 to 245):

| Field | Size | Rule |
|-------|------|------|
| message id | 16 | the chat message's id (section 6), the same id the chat ratchet later delivers it under |
| part | u8 | 0 to parts - 1 |
| parts | u8 | 1 to 3 |
| chunk | length - 18 | 1 to 227 bytes; every part but the last is exactly 227 |

The chunks, joined in part order, are the **payload** (at most 681 bytes): flags (u8; bit 0: a reply id follows; bit 1: something written earlier in this spell apart did not go as SmallChat and waits for the next session; every other bit 0), the replied-to message id (16 bytes, only with bit 0), then the text in strict UTF-8, at least one byte. Anything else is PROTOCOL_INVALID_FIELD.

The receiver joins parts in memory, at most 16 messages at a time, for at most 5 minutes each (the oldest goes first); a part that repeats is ignored, and one whose part count disagrees drops its message. Parts are joined even while the receiver's switch is off, so a message counts once. A complete message is sealed for the chat (ADR-086 item 8) and the neutral notification shows once for it, also when it could not be kept. After the next unlock it is inserted into the chat as an incoming message, never changing an existing row, unless the partner deleted it since (ADR-086 item 6). The ratchet copy that follows is the message: it is acknowledged as Delivered and corrects an early copy that differs. No extra Read is sent for an early copy (ADR-086 item 7). Bit 1 makes the conversation say that more arrives when both phones are online, until the next session.

The sender sends the parts of one message in order, one mailbox send each, stamped as each goes, with bit 1 set as it goes. It sends at most 8 messages at once and then 6 a minute, with at most 8 queued and 120 parts a UTC day. Each part moves each held generation's day chain by one index, so a receiver that missed a whole day of texts still crosses the gap within the fast-forward bound of 1,024 (ADR-067). An edit or deletion withdraws a message not yet sent and stops the rest of one on its way; what it was for is then told as Waiting.

A reserved or unknown kind is authenticated and then ignored; `Reserved` cannot be built with a defined kind (1, 2, 11, 12, 13 or 14). Golden bytes and the mutation fuzzer cover both parsers (MailboxCodecTest, ProtocolFuzzTest).

**Sending.** One frame per held sending generation (at most two), newest first, each on its own generation's topic for the sender's day, all published at once. The send succeeds when a broker took the newest frame. The receiver delivers the message once.

**Receive order.** Each step runs only if the one before passed:
1. size, then header decode;
2. the tag lookup among the held receiving generations (no match: CRYPTO_RATCHET_NO_SESSION);
3. the day window;
4. the signature (CRYPTO_AUTHENTICATION_FAILED);
5. the ratchet, which refuses replays and windows, and fast-forwards a gap above 64 only within a budget of 6 frames a minute (SECURITY_AND_THREAT_MODEL.md section 12);
6. the state is saved (not cancellable);
7. the message is decoded, checked for freshness, and de-duplicated by the hash of its plaintext.

A frame under a tag a broker has seen costs one signature check before it is refused; the fan-out limits each broker to 20 frames a second. Every refusal is counted and logged without content.

**Invitation timing.** A Hello is honoured until its send time plus 90 s, by the caller's clock.
- The caller's call waits until that moment once a broker took the invitation, repeating its signaling Hello every 10 s.
- The callee rings until the same moment, at most 90 s. A newer invitation replaces an older one still ringing; an older one never does. An invitation that was cancelled, ended here or is older than one already taken shows nothing.
- A call given up before the partner joined (hang-up, no answer, failure) sends a Cancel under its nonce, after its Hello and only if that went out. The callee then drops the held invitation, stops ringing, remembers the nonce and removes the notification. One the partner ended sends none.
- While the callee's storage is locked, the invitation is held and the trust policy is applied when it rings.

## 18. Game and Activity Messages

**GameInvite, GameAccept, GameDecline, GameMove** (sequence, move payload), **GameStateHash**, **GameRepairRequest, GameRepairData**, **GameEnd, Rematch**, **DeckCommit, DeckReveal** (commit-reveal for hidden information and dice), **BoundariesCommit and BoundariesReveal** (intimacy mode), **ActivityPause, ActivityResume, ActivityStop** (mutual pause and stop, honored immediately), **BreathSync** (timed phase markers for synchronized breathing).

## 19. Call Quality Negotiation Additions

Implemented so far (ADR-063): hardware AV1 and VP9 support as Caps feature bits (section 3.3). Not implemented: the connection test judges the call's own statistics instead of a ProbeStart / ProbeData / ProbeResult burst, and media frame encryption is mandatory (ADR-062), so FrameCryptoEnable is not used. The rest is planned:

Capabilities carry per-codec encode and decode support with hardware flags, supported audio profiles, stereo support, maximum resolution and fps per codec, thermal state band, battery band and a per-device processing profile identifier. Additional control messages: **ProbeStart / ProbeData / ProbeResult** for the connection probe; **QualityPreset** (partner's requested ceiling); **ThermalNotice**; **FrameCryptoEnable** (optional media frame encryption with key identifier).

## 20. Intimacy Mode Routing

Messages belonging to Intimacy Mode collections are marked with a collection class that causes the receiver to hold them in the separate intimacy store; if the receiver has not enabled Intimacy Mode, the messages are not processed, are not acknowledged as read, and a neutral "not available" signal is returned without revealing the feature's content or nature.
