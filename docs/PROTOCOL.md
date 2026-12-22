# PROTOCOL — Nook Wire Specification

Natural-language specification of every message that crosses a boundary between the two phones or between a phone and a rendezvous helper. Implement exactly this in core:protocol and core:signaling. Protocol version for v1 is 1.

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

The Signaling Transport interface offers: connect, publish a sealed frame to a topic, subscribe to a topic, and health status. Implementations: MQTT over TLS (v1 primary, several brokers in parallel), Manual (two-code exchange, v1.1). The multi-transport fan-out publishes every frame to all healthy transports. On receive it de-duplicates exact frame bytes before any checks, recording a frame only once it is delivered; after authentication the counter window rejects replays (ADR-039).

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

All carry: version (in the clear), type and counter (both sealed inside the payload, section 2.6), sender identity hash (sent as a per-day sender tag derived from it), timestamp, a random per-frame salt, sealed payload, signature over everything preceding (masked so that only the partner can verify it). Sealed payload keys come from a static-static key agreement between the two pinned identity keys, salted per frame with the frame salt. The session nonce travels inside the sealed payload, never in the clear (ADR-040).

Receiver validation order: see section 2.6. In short, nothing is decrypted before the signature against the pinned partner key verifies and the timestamp is within ±120 seconds (plus a learned skew); the counter must be new within a small reorder window for multi-broker arrival.

### 2.4 Pairing Messages

PairInit, PairResponse, PairConfirm and PairVerified exchanged on the first-meeting topic, with transcript hashing that feeds the SAS. Both phones must see identical transcript hashes. Any mismatch aborts pairing and shows a security warning. PairAbort tells the other phone that pairing was abandoned, so it can show the same warning (ADR-042). Their byte layouts are in section 2.8.

### 2.6 Signaling Envelope Layout (v1.0, ADR-039)

All integers are big-endian. One envelope is one MQTT payload.

| Offset | Size | Field |
|--------|------|-------|
| 0 | 1 | Major version, 1 |
| 1 | 1 | Minor version, 0 |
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
- **Plaintext:** a u16 length B (25 to P - 2), then B bytes: the 16-byte session nonce, the 8-byte counter, the message type (1 Hello, 2 Offer, 3 Answer, 4 Candidate, 5 CandidateEnd, 6 Bye, 7 Nudge), then the body; then zero bytes up to P. Non-zero padding is malformed.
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
- **Bye:** reason u8 (1 Hangup, 2 Busy, 3 Declined, 4 Failure).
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
| 1 | 1 | Minor version, 0 |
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
| TH1 | SHA-256(L(`nook/v1/pair/transcript`, major ‖ minor ‖ inv.expiry (8) ‖ inv.signing ‖ inv.agreement ‖ E.signing ‖ E.agreement ‖ E.ephemeral ‖ commitment ‖ I.ephemeral ‖ nI)) |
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
| 1 | 1 | Minor version, 0 |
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

## 3. Session Establishment

Implemented by the Peer Session Manager (core:rtc, ADR-060). Only a partner whose verification allows calls (PartnerCapability.Calls) can start or join a session.

1. **Call.** Phone X's person presses Call. X publishes Hello (intent Connect) under a fresh 16-byte session nonce.
2. **Consent.** Phone Y rings (incoming-call prompt). Its person either joins, which publishes Hello under the **same** nonce, or declines, which publishes Bye (Declined). A ring stops after 45 seconds, or when X's Bye under that nonce arrives. Without a join, the caller gives up after 45 seconds with Bye (Hangup). An Offer that was not preceded by both Hellos is ignored.
3. **Roles and glare.** The phone whose identity fingerprint sorts lower (hex) is the offerer. If both phones called at once, the offerer keeps its nonce and the answerer adopts it. A new Hello under another nonce, after both had joined, means the partner lost the session (for example after a restart). The current session ends and the new call rings.
4. **Offer.** The offerer creates the WebRTC offer and publishes Offer. Its SessionDescription carries the DTLS fingerprint (SHA-256) inside the signed, sealed envelope. Candidates trickle in batches of at most 16 (150 ms batching), then CandidateEnd. Remote candidates that arrive before the remote description are buffered, at most 64.
5. **Binding.** Each receiver extracts every `a=fingerprint:` line of the SDP. All must be sha-256, all must be equal, and they must equal the signed fingerprint. Otherwise the session fails with CRYPTO_FINGERPRINT_MISMATCH and a security notice. An ICE-restart description must keep the same fingerprint.
6. **Answer.** The answerer verifies, answers likewise and trickles its candidates.
7. **Data channels** are negotiated with fixed ids (section 4), so nothing about them travels in-band. When the control channel opens, the phones run the application handshake (3.1). Until it completes, only handshake frames on the control channel are accepted.
8. **Key confirmation.** Each side's first sealed frame is Ready. A side counts the session as Connected only after it has opened the partner's Ready. Before that, any other sealed message ends the session.
9. **After confirmation:** Caps and Media are exchanged, the call timer starts, and the path (Direct or Relayed) is shown. Clock sync and presence follow in later milestones.

Timeouts, each with its own error code:
- signaling wait: 45 seconds (SIGNALING_WAIT_TIMEOUT);
- ICE: 30 seconds (PEER_ICE_TIMEOUT);
- handshake and key confirmation: 10 seconds (CRYPTO_HANDSHAKE_TIMEOUT).

Reconnect policy, once confirmed:
- A transport that disconnects shows Degraded for a 5-second grace period.
- If it fails, the offerer performs an ICE restart: a new Offer with `iceRestart`, under the same nonce and fingerprint.
- Restarts use exponential back-off with jitter: 1, 2, 4 seconds and so on, capped at 60 seconds.
- After 3 failed restarts the session ends with PEER_CONNECTION_FAILED. The person can call again, which starts a new session with a new nonce.
- The state is visible at every step: Preparing, Signaling, Connecting, Connected, Degraded, Reconnecting, Failed.

Hang-up sends a sealed control Hangup (when confirmed) and a signaling Bye (Hangup). Either one ends the partner's session.

### 3.1 Application Handshake (ADR-060)

The handshake runs as three Handshake frames on the control channel, with frame counters 0, 1 and 2 in each direction:

| Message | Sender | Body |
|---|---|---|
| Init (1) | initiator (offerer) | type, major, minor, e_i (X25519, 32 bytes), n_i (32 random bytes) |
| Response (2) | responder | type, major, minor, e_r, n_r, Sig_r(TH) (Ed25519, 64 bytes) |
| Finish (3) | initiator | type, Sig_i(TH2) |

- **TH** = SHA-256(L(`nook/v1/session/transcript`, major ‖ initiator minor ‖ session nonce (16) ‖ initiator DTLS fingerprint ‖ responder DTLS fingerprint ‖ S_i signing ‖ S_i agreement ‖ S_r signing ‖ S_r agreement ‖ e_i ‖ n_i ‖ e_r ‖ n_r)). All fields have fixed sizes.
- **TH2** = SHA-256(L(`nook/v1/session/transcript-final`, TH ‖ Sig_r)).
- Signatures are made over L(`nook/v1/session/sign/responder`, TH) and L(`nook/v1/session/sign/initiator`, TH2). They are made with the identity signing keys pinned at pairing.
- **ms** = HKDF-SHA256(ikm = DH(e_i, e_r) ‖ DH(e_i, S_r) ‖ DH(S_i, e_r) ‖ relationship secret, salt = TH, info = L(`nook/v1/session/handshake`)).
- The direction keys are HKDF(ms, salt = TH2, info = L(`nook/v1/session/key/initiator`)) and the same with `responder`.
- Each channel key is HKDF(direction key, info = L(`nook/v1/session/channel-key`, channel id)).

Properties:
- The session is bound to the signaling exchange (session nonce) and to the exact transport (both DTLS fingerprints). It is bound to both identities and to the pairing (relationship secret).
- The ephemeral agreement gives forward secrecy.
- A major version mismatch fails with PEER_INCOMPATIBLE_VERSION.
- Any other unexpected, malformed or unverifiable message fails with CRYPTO_HANDSHAKE_FAILED. It is never retried silently.

## 4. Channel Frame Layout

Every data-channel message is one frame with a 12-byte header:

| Byte(s) | Field |
|---|---|
| 0 | frame version (1) in the high nibble, kind in the low nibble: 0 = handshake, 1 = sealed |
| 1 | flags, must be 0 |
| 2 to 9 | counter, signed 64-bit big-endian, never negative |
| 10 to 11 | body length, unsigned 16-bit |

A sealed body is XChaCha20-Poly1305 output: a 24-byte random nonce, then the ciphertext and the 16-byte tag. It is sealed under the sender's channel key, with associated data L(`nook/v1/session/frame`, channel id ‖ header).

Receivers authenticate first, then check replay:
- on ordered, reliable channels the counter must be exactly the next one;
- on the others a 64-entry sliding window applies.

A failure ends the session: CRYPTO_AUTHENTICATION_FAILED or SIGNALING_REPLAY_REJECTED.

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
- **Caps (2):** app version code (u32), protocol minor (u8), feature bits (u32).
- **Media (3):** flags byte; bit 0 is microphone on, bit 1 is camera on.
- **Ping (4) / Pong (5):** 64-bit token.
- **Hangup (6).**

A type unknown to this build is ignored only when the sender's minor version is newer (learned from the handshake). Otherwise it ends the session.

Planned for later milestones (types assigned when implemented):
- **Presence:** foreground, background, in-call, in-movie, cover active.
- **ClockPing / ClockPong:** four timestamps for offset estimation.
- **Capabilities extensions:** codecs, supported watch modes, maximum chunk size.
- **WatchPropose:** file descriptor (display name, size, duration if known, fingerprint, mode Stream or Sync, controller policy).
- **WatchAccept / WatchDecline / WatchReady:** negotiation and readiness (player prepared, buffer filled to threshold).
- **WatchCommand:** Play, Pause, Seek, SetSpeed, with command sequence, target media position, target shared-timeline instant, issuer.
- **WatchState:** periodic position heartbeat (every 2 seconds) for drift correction and recovery.
- **WatchBuffering / WatchResumed:** buffer stalls and coordinated resume with countdown.
- **WatchEnd.**
- **LanguageHint:** preferred audio and subtitle language tags (optional match).
- **QualityHint:** bandwidth and cover-mode adjustments.

## 6. Chat Channel Messages

Message, Edit, Delete-request, Reaction, Receipt (delivered, read), Typing, DisappearTimerUpdate, ViewOnceConsumed, AttachmentOffer. Message (with an attachment) and AttachmentOffer carry a capture-protected flag (FR-MEDIA-19, ADR-059): set by the sender, always set for view-once, and honoured by the receiver with the secure window flag while the item is shown. All carry a globally unique message identifier generated as a time-sortable random identifier by the sender, so receivers de-duplicate in constant time with a bounded recent-identifier cache plus a database uniqueness constraint. Message state machine for outgoing: Queued, Sending, Sent (reached partner), Delivered (stored), Read, Failed (with reason). Transitions are monotonic and idempotent.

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
