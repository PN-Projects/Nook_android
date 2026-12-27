# SECURITY AND THREAT MODEL — Nook

Note: INTIMATE_MEDIA_PROTECTION.md extends this model for private photos, videos and chat and has priority when documents conflict.

The product promise: content exists only on the two phones. This document defines exactly what that means, what it does not mean, and how it is enforced.

## 1. Assets

1. Message bodies, attachment bytes, voice notes, call audio and video, movie bytes in transit.
2. The couple's identity keys and the relationship itself (that these two devices talk to each other).
3. Data at rest on each phone: history, vault, settings.
4. The couple's privacy at the moment of use (who is nearby, what the lock screen shows).

## 2. Adversaries and Outcomes

| Adversary | Capability | Required outcome |
|-----------|-----------|------------------|
| Passive network observer (Wi-Fi owner, ISP, carrier) | Sees all packets | Cannot read content; sees only that the phone talks to STUN, a broker and the partner's or relay's IP |
| Active network attacker | Can drop, alter, replay, impersonate | Cannot read or forge anything; session fails safe |
| Rendezvous broker operator | Sees topics, timing, IPs, ciphertext | Cannot read, forge, or replay-accept signaling; may deny service |
| STUN or TURN operator | Sees IPs; TURN sees encrypted packets | Cannot read content |
| Pairing-channel eavesdropper (the app used to send the invitation) | Sees the invitation link | Cannot impersonate the partner without being caught by SAS verification; invitation is single-use and short-lived |
| Another app on the phone | Standard sandbox; may hold overlay or accessibility powers | Cannot read private storage; the secure flag blocks capture of protected content always, and of every screen when the owner turns screenshots off (ADR-059); document residual risk from accessibility abuse |
| Person who picks up the unlocked or locked phone | Physical access | Auth gate on the app; hidden previews; quick lock; secure wipe |
| Stolen powered-off phone | Offline attack | Database and files unreadable without the Keystore key; passphrase backup is strongly encrypted |
| Cloud or OS backup services | Pull app data | Backups disabled; nothing eligible for transfer |
| Malicious update or dependency | Supply chain | Minimal pinned dependencies, verified checksums, signed builds, owner-controlled signing key |
| Attacker on the update channel (network, GitHub CDN, forged release) | Serves or alters the manifest or APK | Install refused unless size, SHA-256, package, version and signer all match the installed app; the person confirms every install; releases come only from reviewed `main` through CI (ADR-056, ADR-057) |

## 3. Out of Scope (and said honestly in the app)

- **A partner who captures the screen with another camera or device.** No software can stop this. The app offers view-once, timers and the secure flag as friction and consent signals, not as guarantees.
- **A compromised phone** (rooted by malware, malicious keyboard with full access, spyware). The app reduces exposure with keyboard learning disabled and a secure window, but cannot defend a hostile OS.
- **Traffic analysis.** A network observer can tell when and roughly how much the couple communicates.
- **IP exposure to the partner and to STUN/TURN operators.** A direct peer-to-peer connection necessarily reveals each phone's IP address to the other, and to STUN servers. Relaying through TURN hides the partner's address from the other partner but exposes it to the relay operator. This must be explained plainly in onboarding with the option to force relay-only mode (requires a configured TURN server).

## 4. Cryptographic Design (described in prose)

### 4.1 Identity

Each phone creates a long-term **signing identity** and a long-term **key-agreement identity**. Private keys are stored as Keystore-wrapped blobs; the wrapping key is hardware-backed where available and uses StrongBox when present. The public identity fingerprint is a hash of both public keys.

### 4.2 Pairing

- The inviter creates a random one-time **pairing secret** (at least 128 bits) and an invitation containing: protocol version, inviter public identities, the pairing secret, an expiry time, and a list of rendezvous hints.
- A rendezvous topic for the first meeting is derived from the pairing secret using a domain-separated key derivation. Both phones then run an authenticated key exchange in which each side proves possession of the pairing secret and signs the transcript with its identity key.
- After the exchange, both phones derive a **Short Authentication String** from the transcript hash and display it as several words from a fixed list or a short emoji sequence. The partners compare aloud over a live channel. If it matches, both tap "It matches"; the relationship moves from Unverified to Verified.
- The pairing secret is destroyed after first use or at expiry. A fresh session key schedule uses only identity keys from then on.
- **As implemented (M3, ADR-043 to ADR-045, PROTOCOL.md 2.5 and 2.8.1):**
  - The invitee commits to its nonce before it sees the inviter's response, so neither side can grind the safety words.
  - Both transcripts bind every public key, nonce and the invitation itself. The handshake secret mixes the ephemeral and static X25519 results with the pairing secret.
  - The safety words are four words from a 256-word list (32 bits), so an attacker in the middle succeeds with probability 2^-32 per attempt, and every attempt is a visible failure.
  - Verification is mutual: a phone becomes Verified only after its own person confirmed and the partner's verified token arrived.
  - Until then the partner is Unverified, which allows text chat only (ADR-045). Exactly one partner exists; replacing one removes it first (never blocking it, ADR-047 item 7). A changed identity for the current partner is refused with CRYPTO_IDENTITY_CHANGED.
  - Someone holding the invitation cannot end or split an honest comparison: aborts need a reason-bound proof from the handshake, counters must match their timestamps, and forged frames are counted until a visible warning ends the pairing (ADR-047).

### 4.3 Per-Session Handshake and Forward Secrecy

Every connection starts with signed, encrypted signaling. The offer and answer carry the sender's DTLS certificate fingerprint inside a signed, encrypted envelope; the receiver rejects the session if the fingerprint in the WebRTC description does not match the signed one. This binds the media transport to the pinned identity and defeats a malicious broker or relay.

On top of the WebRTC transport encryption (DTLS-SRTP and SCTP over DTLS), an **application-layer session** is established on the control channel with a Noise-style handshake using ephemeral keys and the pinned identity keys, producing fresh send and receive keys. All chat, transfer, stream and overlay payloads are sealed with an AEAD cipher under these keys, with a monotonic nonce counter per direction and replay rejection. Result: compromise of a long-term key later does not reveal past sessions' content, and even a TURN operator who somehow breaks transport-layer assumptions learns nothing.

### 4.4 Signaling Envelope

Every signaling message is: version, message type, sender identity hash, per-sender monotonically increasing counter, timestamp, sealed payload, signature. Receivers enforce a tight timestamp window, counter monotonicity per sender, and a bounded de-duplication window, so replays by brokers are discarded. Messages are published to multiple brokers; the first valid copy wins and duplicates are dropped.

What a broker sees is narrower than that list (PROTOCOL.md section 2.6, ADR-039, ADR-040):
- The message type, the counter and the session nonce are inside the sealed payload.
- The sender identity hash is sent only as a per-day tag that only the two phones can compute.
- The signature is masked, so only the partner can verify it. A third party who knows both public identity keys can neither verify a frame nor link it to an identity.
- Each frame carries a fresh random salt for its own key. The per-day tag links frames within one UTC day only, as the day's topic already does.
- Still visible: the version, the timestamp (needed before any keyed work), the padded size bucket, and the publish time and network address. The timestamp's offset from true time is a weak clock fingerprint that can link frames across days and networks; it is the one protocol-level cross-day signal, accepted in ADR-039. Network addresses can link connections regardless of the protocol (ADR-040).
- Signaling keys are static-static, so signaling has no forward secrecy against later theft of an identity key; media and chat do (section 4.3; RISKS_AND_LIMITATIONS.md R31).

### 4.5 Data at Rest

- Database encrypted with SQLCipher using a random 256-bit key wrapped by the Keystore.
- Attachment files encrypted individually with a streaming AEAD; per-file keys live in the encrypted database.
- Optional setting requires fresh biometric authentication to unwrap keys after a timeout, so that a locked app has no usable keys in memory.
- On lock, in-memory secrets are zeroed where feasible. Locking also ends an active call, so no call keeps keys past the lock (ADR-061). The one bounded exception is the delivery hold (ADR-084): after leaving Nook, storage keys can stay up to two minutes behind the lock screen while a delivery is moving. The call still ends at the lock, and the chat window, shared lists and sticker frames leave memory at once. On wipe, keys are deleted first, then files are overwritten and removed.
- Outside the encrypted database, app-private plain preferences hold only switches with no content: whether message notifications are hidden (`nook_chat_notice`) and the Companion Link's switch and offer state (`nook_companion`), which a locked Nook must read (ADR-083); whether screenshots are allowed (`nook_privacy`, ADR-059); the updater's automatic-check choice (`nook_updates`); and whether "Cancel restore" was pressed on the restore delay's notice and is still to be carried out (`nook_restore`, ADR-103 amendment), which a locked Nook must be able to write so the cancel never fails open. Who the partner is, whether their alerts are on, and every message stay in the encrypted database. A wipe deletes every preferences file.
- One preferences file holds more than a switch: `nook_sealed_alarm` (ADR-089 item 7) keeps up to 16 upcoming opening instants of sealed letters, so the reveal alarm can be re-armed after a reboot while Nook is locked. It holds times only (no text, names, identifiers or count in the clear), and they are AES-256-GCM-wrapped under their own Keystore key (`nook.sealed-alarm`, no user authentication and no unlocked device, because the alarm and the boot receiver run while the phone is locked), bound to the label `nook/v1/wrap/sealed-alarm`. A copy of the file alone reveals nothing; code running as Nook on an unlocked-at-least-once phone can read the instants, as it can open the database. When the key cannot be used the entry is removed, never written in the clear. A wipe deletes the key with every Nook key and the file with every other.
- A second such file, `nook_location_ledger` (ADR-106 amendment), keeps what makes a location stop final while Nook is locked: the running own share's id, highest reserved sequence and boot-clock deadline, up to 8 owed Stop messages and up to 8 refused partner share ids. No coordinate, name or content. It is AES-256-GCM-wrapped under its own Keystore key (`nook.location-ledger`, no user authentication and no unlocked device, because a share is stopped from its notification while the phone is locked), bound to the label `nook/v1/wrap/location-ledger`. When the key cannot be used the entry is removed, which fails closed: no live mark, so no share resumes. Wiped like the sealed-letter mirror.
- Likewise `nook_plan_alarm` (ADR-110 item 3) keeps up to 16 upcoming date reminder instants, times only, AES-256-GCM-wrapped under their own Keystore key (`nook.plan-alarm`, no user authentication, label `nook/v1/wrap/plan-alarm`), with the same properties: unreadable from a file copy, removed rather than written in the clear when the key cannot be used, and deleted with every Nook key and file by the wipe.
- Remembered watch positions (ADR-105) live in the encrypted database's `watch_progress` table, each named by HMAC-SHA256 under a non-exportable Keystore key (`nook.watch-resume.v1.hmac.noauth.unlocked`: no user authentication, unusable while the device is locked, API 28 and later; `.anylock` on API 26 and 27, where that cannot be enforced, and replaced after an upgrade). The key never leaves the Keystore, so another phone, or anyone with a copy of the database or an archive, cannot tell which film a row names; rows hold no film name, fingerprint or duration, only a position and a watched time. "Forget watch positions" deletes the rows and the key (crypto-shredding); a wipe removes the key with every Nook key.
- One exception, by both partners' choice and off by default on both sides (ADR-086, a weakened control). With "Receive short messages while Nook is closed" on here and "Send short messages to a closed Nook" on at the partner, up to 64 short plain-text messages from the partner may wait outside the chat database until the next unlock moves them in. They are at most 681 bytes each, and never protected, disappearing, view-once or media messages.
  - They are sealed to an X25519 key whose private half is wrapped under a Keystore key usable only while the device is unlocked (Android 9 and later; below it the feature is not offered). The box itself is under a no-auth key, so while the device is locked messages can be added but not read back, by Nook's own background code too.
  - The box is bound to the pairing, and both records are shredded once the chat has taken the messages.
  - Compared with the database, they skip the app lock, not the device unlock: the database's own wrapping key needs no user authentication either.
  - Turning either receiver switch or the Companion Link off, unpairing, trust loss and restore shred both records. The switch itself is the `early_texts` preference in the Companion Link's no-backup preferences.
- Backup export is a single file encrypted under a key derived from a user passphrase with Argon2id using conservative cost parameters, with an authenticated format and a version header.

## 5. Platform Hardening Checklist

- Cloud backup and device transfer disabled through both the legacy and the current data extraction rules.
- Cleartext network traffic disabled globally; all brokers over TLS with certificate validation by the platform trust store.
- Window secure flag on every window that shows protected content (view-once, sender-protected media, Intimacy Mode, Private call, secrets), including dialogs and the player; elsewhere it follows the per-phone screenshot setting (ADR-059).
- Picture in picture (ADR-097) only for a video call or a film, never with protected content, discreet mode, an open dialog or popup window, a Private or Sleep call, Cover, or a lock delay of Immediately; the small window is the activity's own window and keeps its secure flag, entering it starts the lock delay as leaving does, and the window closes when the lock engages. The screens kept under a call are never drawn in the window, and a window that is closing (or whose call or film ended) draws only an opaque blank. Dialog and popup windows, which that blank cannot cover, exist only through design-system wrappers that compose none in the window. Elsewhere the window-creating APIs are banned by family, not by list: a source scan (`:checkForbiddenApis`) bans the Compose and Material 3 dialog, popup, menu, tooltip, sheet, rail and search bar names (configuration types such as `DialogProperties` and `*Defaults` excepted), the platform's dialogs, popups, toasts and tooltips, and every `addView` call, and a Detekt import rule mirrors the import side (ADR-097 amendment M1). Windows a library opens internally or the system draws for Nook (the text selection toolbar, the keyboard, the biometric prompt) are outside those rules. Its actions are immutable broadcasts to a runtime receiver that is not exported, each explicit (a stale press never does the opposite of its label).
- Recents thumbnail hidden on Android 13 and newer, and on older versions while the secure flag is set (screenshots off or protected content on screen, ADR-059); app lock engaged on return. One exception (ADR-077): a system picker Nook opens for the person counts as being in Nook, once, for at most two minutes, ending when the screen turns off (once Android delivers that signal); leaving the picker for elsewhere with the screen on leaves Nook unlocked in the background for the rest of that bound. The bound limits what is shown (every return is checked on the boot clock); when the keys leave memory depends on Android letting Nook run, so a cached or frozen Nook can hold them longer, as with any timed lock delay. A second exception (ADR-084, the delivery hold): leaving Nook while a message or file is still moving locks the screen as chosen, ends any call (an incoming call waits for the unlock), empties the chat window, shared lists, sticker frames and the archive screen's passphrase, and shreds plaintext temporary files, but keeps the storage keys and an already wished-for session until the delivery settles, stops progressing for 10 seconds, or two minutes of real time pass (plus the 2-second close). An offer the partner has not asked for, or a paused or skipped item, does not start one. It holds only while a not-exported foreground service with a neutral, lock-screen-secret notification shown at once and a bounded wake lock confirms it within 5 seconds; otherwise, or if the screen is off when Nook leaves or turns off before that confirmation, storage closes at once. Returning to Nook or Lock now ends it; with nothing in flight nothing changes. A partner who keeps a transfer trickling can keep the keys in memory for the full two minutes.
- Composer fields flagged to disable personalized keyboard learning; autofill disabled; no suggestions stored.
- Clipboard: never place message content on the clipboard except on explicit user copy, then clear after a short time on supported API levels and mark as sensitive.
- Notifications: neutral text, no sender, no previews, lock-screen visibility set to private or secret.
- Exported components: none except the launcher activity and explicitly required service entry points; all others declared not exported.
- No custom URL scheme or app link that executes actions; invitations are parsed only after the user opens the Join screen or explicitly shares into the app, and every field is validated.
- Logging in release builds: off. Debug builds redact secrets and message content by construction.
- Screenshots of the diagnostics screen contain no raw addresses.
- Dependencies: allow-listed in a document, pinned, checked with Gradle dependency verification, scanned for known issues before each release, SBOM generated.
- Reproducible builds as far as practical; release APK signature fingerprint shown in Settings.

## 6. Abuse and Safety Considerations

- The app is for two consenting adults. Pairing and every sensitive feature are explicit, mutual and reversible by either partner at any time.
- Either partner can instantly cover their camera, end the call, and block media from arriving into the vault ("pause incoming media").
- Delete-for-both and view-once are best-effort and are labeled so in the UI. Never claim a guarantee the platform cannot give.
- Age and consent are the users' responsibility; the app contains no discovery, public profiles, or contact with strangers by design.

## 7. Network Egress Allowlist

The only destinations the app may contact: the configured STUN servers; the configured rendezvous brokers; the configured TURN server; the optional wake-up relay; the partner (peer-to-peer). Anything else is a defect. One user-initiated exception exists: downloading optional detailed map regions from a host the user chooses (LOCATION_SHARING.md), never active during location sharing and off by default. One release-channel exception exists (ADR-057): official release builds fetch the update manifest `nook-update.txt` from the project's GitHub Releases at most daily, and download the release APK only when the person taps Update. Daily checks are on by default, but only after a one-time notice; the person can switch them off there or in Settings. These requests go over HTTPS to exactly `github.com`, `release-assets.githubusercontent.com` and `objects.githubusercontent.com`. Every redirect hop is checked by the host rule and authorised by EgressPolicy (purpose Update). They reveal the IP address, the time and the app version, and nothing else. Debug, local and fork builds never make them. The egress gate (ADR-054, tools/e2e) runs the app on two emulators from installation through pairing.

- It samples every socket of the app's UID about five times a second.
- It fails on any TCP endpoint other than the configured brokers' (host, port) pairs, any listening socket and any UDP socket (until STUN arrives in M4).
- It also fails if it could not watch the app.

It sees where the app connects, including DNS queries, which it allows only to the device's own resolvers; it does not see which names are looked up. It can miss a connection shorter than one sampling interval. The runtime EgressPolicy, the endpoint scan and the idle-traffic smoke test are the other layers. A recording proxy is not used: it would need a user CA, which the network security config refuses.

## 8. Key Management Lifecycle

Generation at first run; rotation of the database wrapping key on each successful unlock after 30 days; no rotation of identity keys except via re-pair; destruction on wipe; export only inside the encrypted backup. Loss of the phone means re-pairing and losing history unless an encrypted backup exists.

## 9. Incident Response (personal scale)

If a phone is lost or compromised: the other partner uses "Remove and block" in Settings, which deletes the pairing locally and refuses the old identity for good (ADR-047 item 7). Re-pair on a clean install with a fresh identity and fresh SAS.

## 10. Pre-Release Security Checklist (must be fully ticked)

1. Static manifest review shows no unexpected permission, no exported component beyond the allowed list, backups disabled, cleartext disabled.
2. Egress allowlist test passes.
3. Fuzz run of the protocol codec for at least one hour with zero crashes and zero unbounded allocation.
4. Cryptographic known-answer tests pass; nonce reuse test proves counters never repeat across reconnects.
5. MITM test: a broker that rewrites the SDP is detected and the session is rejected.
6. Replay test: a replayed offer is rejected.
7. Secure flag verified on every protected screen (view-once, sender-protected media, Intimacy Mode, Private call, secrets), including the player and dialogs, and on all screens while the screenshot setting is off (ADR-059).
8. Database file inspected at rest on a rooted test device: no plaintext message or file name fragments found.
9. Wipe leaves no readable database, attachment, key alias or preference residue (including the `nook.sealed-alarm` and `nook.plan-alarm` keys and the `nook_sealed_alarm` and `nook_plan_alarm` mirrors, ADR-089, ADR-110, and the `nook.location-ledger` key and the `nook_location_ledger` file, ADR-106).
10. Dependency list matches the allow-list; no analytics or tracking library present in the final APK (verified by inspecting the merged manifest and class list).
11. All acceptance tests in INTIMATE_MEDIA_PROTECTION.md section 7 pass.
12. Metadata stripping verified on sample images and videos containing location and device tags.
13. No decrypted media bytes found in any cache, temporary, thumbnail or media-index location after a full usage session.
14. Crypto-shredding verified: after delete the per-file key no longer exists anywhere and the ciphertext cannot be decrypted.
15. Capture never invokes the system camera app and never writes to shared storage (verified by code search and a runtime storage scan).
16. Vault refuses to open on a device without a secure lock screen.


## 11. Layered End-to-End Encryption Stack

The aim is the strongest practical protection of intimate content between two people, assessed layer by layer.

1. **Identity and verification:** pinned long-term identities, mandatory Short Authentication String verification, loud alerts on any key change, permanent audit lines in chat for identity replacement.
2. **Transport:** WebRTC DTLS with certificate fingerprints bound to the pinned identities through signed signaling; SRTP media; SCTP data channels over DTLS.
3. **Application session:** the Noise-style handshake with ephemeral keys per connection (section 4.3) sealing every channel payload.
4. **Chat and history messages:** an asynchronous **Double Ratchet**, giving forward secrecy and post-compromise recovery even when messages are produced offline and delivered later. Implemented with the Signal protocol library, libsignal (ADR-020, ADR-064): sessions start with PQXDH (X25519 plus ML-KEM-1024) from bundles exchanged only inside a Nook session the pairing keys authenticated, and the ratchet includes libsignal's sparse post-quantum ratchet. The partner's ratchet identity is pinned under the pairing's verification; the records are bound to the pairing and erased when the partner is removed. A custom ratchet would be allowed only with an external review.
5. **Mailbox ratchet:** for small asynchronous messages through the rendezvous brokers (location updates, pulses, alerts, call invitations): a symmetric hash ratchet per direction, reseeded at every session handshake, with a new chain each UTC day and a bounded skip window. Each message uses a one-time key.
6. **Media frame encryption (mandatory for every call, ADR-062):** every audio and video frame is encrypted end to end with AES-GCM, on top of DTLS-SRTP.
   - The keys are per direction, derived from the hybrid post-quantum session handshake, and fresh for every call.
   - A call that cannot encrypt its frames never connects.
   - So neither a compromised transport endpoint (for example a malicious relay with a forged certificate) nor someone who records the call and later breaks DTLS's classical key exchange can read media.
   - Wire details: PROTOCOL.md section 3.2. The library's limitations: ADR-062.
7. **At rest:** database and files under hardware-backed keys, per-file keys, crypto-shredding, a separate key tier for Intimacy Mode.
8. **Post-quantum protection:** resists "record now, decrypt later" collection of intimate traffic.
   - **Calls (done, ADR-062):** the session handshake is hybrid, X25519 plus ML-KEM-768 (NIST FIPS 203). Every call's data-channel and media keys depend on both, with no downgrade to a classical-only handshake.
   - **Pairing (open, FR-E2E-4):** still classical X25519 plus the invitation's out-of-band secret.
   - **Signatures:** Ed25519 everywhere. Forging one would take a quantum computer during a live session, which is an active attack and out of scope today.
9. **Metadata minimization:** no phone numbers, no accounts, no contact discovery, no server-side graph; rotating opaque topics; padding of mailbox and channel messages to bucket sizes to reduce size leakage.

## 12. Mailbox Ratchet Specification (prose)

Each direction has a chain key. A message key and the next chain key are derived from the current chain key with distinct domain labels; the message key is used once and discarded; message index is included as authenticated data. The receiver may skip ahead at most a fixed number of indices, storing skipped keys in a bounded, expiring cache. Both chains are reseeded from the application session secret at every successful handshake, and each UTC day starts a new chain from a puncturable tree under that seed, so stolen state cannot open frames it already opened, nor days before yesterday by the phone's clock while the inbox runs; it can read messages sent to it until the next session reseeds (it is not reseeded daily). Replays are rejected by index. Failure to decrypt never falls back to a weaker key.

**As implemented (M5B, ADR-067).**
- **Seeding.** Every confirmed session derives a seed from its master secret and final transcript (hybrid X25519 plus ML-KEM-768), and with it a generation. Each direction's root gives a topic key, a tag key, an Ed25519 signing seed and a day tree.
- **Directions.** Each direction's root is the root of a puncturable binary tree over the UTC day. A day's seed is a leaf of that tree.
  - Moving the floor forward erases every node that could derive an earlier day; starting a day's chain punctures that day's seed. Forward secrecy holds per day and within a day per message.
  - Each day's chain gives one-time message keys.
- **On the wire.** The header carries a per-day tag from the tag key, not the generation, and topics come from the topic key per day. Neither the header nor the topic links days or sessions for a broker; the phone's network address still links its own subscriptions. Day and index are in the clear (a broker can count a day's messages).
- **AEAD.** XChaCha20-Poly1305 with a random nonce under the one-time key, with the header as associated data.
- **Signature.** The sender signs the header and the sealed message with Ed25519 under its direction's signing seed; the receiver holds only the public key and checks the signature before any message key is derived (only the tag lookup, at most two HKDFs, comes first). The signature is classical, unlike the post-quantum seeding.
- **Windows.**
  - The keys of the last 64 indices crossed are kept; a gap up to 1,024 is crossed without keeping keys, within a budget of 6 frames a minute.
  - At most 256 skipped keys a generation, each kept 5 minutes.
  - Days from the floor to tomorrow; the floor moves to yesterday by the phone's clock even without frames, while the inbox runs. A clock set back keeps older days readable for that long.
  - Two generations per direction; the sender seals under both, so a partner that missed the newest session still receives. The first frame that opens under the newest generation closes the older one. Both copies of a message go out together and the receiver listens to both generations' topics at once, so a broker can link consecutive sessions while two generations are held.
- **Commit rules.** Opening commits only after authentication, so a forged or replayed frame changes nothing. The sender stores its advanced state before a frame leaves.
- **Storage.** Two tiers (section 4.5 exception in ADR-067).
  - The sending tier's Keystore key needs an unlocked device (enforced from Android 9, API 28) and is loaded only per send.
  - The receiving tier's key needs no user authentication. It exists only while the Companion Link is on and is shredded when it is turned off.
  - Neither holds anything but ratchet state.
  - Both are crypto-shredded when the partner is removed or unverified, or a different partner identity is paired. A wipe epoch refuses a seeding captured before the wipe.
- **What an attacker with the receiving tier can do.** Read mailbox messages sent to this phone under the held generations until the next session. It cannot open frames already opened, nor days before yesterday (by the phone's clock, while the inbox runs). One exception: until the first frame arrives under the newest generation, each message also has a copy under the other generation, and a copy a broker withheld stays readable to stolen state until that chain moves on (ADR-067). It cannot produce frames either phone accepts, because the signing seed is only on the sender; forging one would also need breaking Ed25519. A forged invitation, even from the partner's own sending state, cannot start a call without both partners answering, and cannot join one.
- **Testing.**
  - Known-answer values come from an independent script (tools/vectors/mailbox_m5b.py), including the signing key and its public key.
  - Property tests cover any delivery order, replays, skips and fast-forward, punctured days, day rollover and clock expiry, generations (including a missed one), expiry and the stored-state codec.
  - Forgery tests check that a tampered sealed message, a moved header, a changed signature, or a frame signed with any other key is refused and changes nothing.

## 13. Honest Comparison with Mainstream Messengers

| Property | Nook (this design) | Typical mainstream messenger |
|----------|--------------------|------------------------------|
| Who runs servers that see metadata | Only public relays seeing IP addresses and opaque topics; no accounts or contact graph | The provider sees phone numbers, contact graph, timing, IPs, device data |
| Account identity | Pinned keys verified by the couple; no phone number | Phone number based; verification optional and rarely used |
| Chat encryption | Signal-class double ratchet plus session layer | Signal-class double ratchet (strong) |
| Call media encryption | DTLS-SRTP bound to verified identities, plus mandatory end-to-end frame encryption keyed by a hybrid post-quantum (X25519 + ML-KEM-768) handshake | Varies by product; check each provider's current documentation rather than assuming |
| Cloud backup | None; local archive and partner mirror only | Optional cloud backups that are often not end-to-end encrypted by default |
| Private media handling | Vault only, metadata stripped, no gallery write, crypto-shred, separate intimacy key tier, secure windows for view-once and sender-protected media | Media saved to the gallery by default in many setups |
| Open verification | Reproducible builds and external audit planned | Mostly closed clients |
| Reliability worldwide | Weaker: depends on public relays and an optional TURN; no push without Companion Link | Much stronger: global relay and push infrastructure |
| Multi-device and large groups | Not supported | Supported |
| Maturity | New code; needs audit | Years of scrutiny |

Product copy must stay honest: Nook can be stronger on privacy and on how private media is handled, but it cannot claim to be "more secure in every way" than mature, heavily audited products until independent review is complete. The release criteria include an external security review recommendation (section 14).

## 14. Assurance Plan

1. Threat model reviews at the end of each milestone touching crypto or protocol.
2. Continuous fuzzing of all parsers; property tests of ratchets (no key reuse, correct skipping, replay rejection).
3. Known-answer tests against the chosen ratchet library and independent reimplementation checks for derivations.
4. Dependency audit and software bill of materials per release.
5. Reproducible builds as far as the toolchain allows; signature fingerprint verification in the app.
6. Strongly recommended before sharing widely: an independent professional review of the protocol design and the Android implementation.
7. Public (or partner-shared) source availability if the chosen ratchet library's license requires it.

## 15. Additional Release Checklist Items

17. Ratchet tests: no message key reused, forward secrecy demonstrated by test (old keys cannot decrypt new messages after a ratchet step), recovery after compromise demonstrated.
18. Mailbox ratchet skip window and replay tests pass.
19. Intimacy key tier inaccessible when locked (memory and storage inspection).
20. Partner-assisted restore threat tests in HISTORY_AND_RESTORE.md pass.
21. Location payload inspection: approximate precision never leaks exact coordinates; retained broker data cleared at share end.
22. Mandatory frame-level encryption (ADR-062) verified on the real library: matching keys decrypt audio both ways and camera video renders, frames under another key or from a phone without the session's keys are never accepted or rendered, and both descriptions carry constant-bitrate Opus without silence suppression (DTX off), no H.264 or AV1 and encrypted header extensions (FrameEncryptionLoopbackTest, instrumented); VP9 frames pass the same right-key and wrong-key tests, frames stay authentic through every quality step, AV1 is never negotiated (its frames did not survive frame encryption), and the negotiated audio and video send codecs are read back after every description (ADR-063); the two-phone E2E shows authenticated partner frames on both phones, and the session ends calls whose partner frames do not authenticate (PeerSessionManagerTest). Still open: an RTP capture proving frame layout and IV uniqueness on the wire.
