# PRD — Nook (working name): A Private, Backend-Free Android App for Two

Version 1.0 · Status: Ready for implementation · Audience: Claude Code and the product owner

> "Nook" is a placeholder name. Rename freely; the application id and display name are isolated in one build configuration place (see ARCHITECTURE.md, section Build Identity).

---

## 1. Summary

Nook is an Android-only application for exactly two people in a relationship, most often a long-distance one. It gives the couple a private room where they can talk on audio or video, chat, exchange photos, videos and voice notes, and, most importantly, watch any video file stored on either phone together, in sync, while still talking to and reacting at each other.

The product has one non-negotiable promise: **everything the couple says, sends, or watches travels directly between their two phones, end-to-end encrypted, and is stored only on those two phones.** There is no application server, no account system, no cloud storage, no analytics, no crash-reporting service and no advertising or telemetry SDK. The product owner pays for and operates nothing.

## 2. Problem Statement

The couple currently does many things together over general-purpose video-call apps: watching films, cooking, eating, and private intimate calls. Those tools are poor fits:

- Screen-sharing a film degrades quality, drops audio, and cannot offer audio-track selection or independent subtitles.
- General messengers and call apps store, index, back up and sometimes scan content on servers that the couple does not control, and they sit inside cloud backups and notification previews.
- Nothing combines call, chat, private media and synchronized movie watching in one place designed for two people and for privacy.

## 3. Goals

| ID | Goal |
|----|------|
| G1 | A private two-person room that connects phone-to-phone with no owned backend |
| G2 | Excellent synchronized movie watching from local video files, with in-playback talk, text, and reactions |
| G3 | Chat and media exchange whose content never exists outside the two devices (apart from encrypted transit) |
| G4 | Strong protection of the data at rest on each phone against casual or opportunistic access (lost phone, borrowed phone, snooping app) |
| G5 | Robust under real-world mobile networks: Wi-Fi, 4G/5G, carrier NAT, network switching |
| G6 | Small, modular, testable, scalable codebase that Claude Code can build milestone by milestone |

## 4. Non-Goals (v1)

- iOS, web, desktop, tablets-as-first-class, wearables.
- More than two people, group rooms, or multiple partners.
- Multi-device per person (one phone per person in v1).
- Public distribution through app stores (the channel is the signed APK on the project's GitHub Releases, with in-app updates, ADR-056 and ADR-057; Play Store compliance is out of scope).
- Server-side offline message storage, push through Google or Apple infrastructure, cloud backup.
- DRM-protected streaming services capture. Only user-owned local files.
- Preventing a partner from capturing content with another device. This is impossible and is stated honestly in the product (see SECURITY_AND_THREAT_MODEL.md).

## 5. Principles

1. **Privacy is the product.** When a feature conflicts with privacy, privacy wins.
2. **Zero owned infrastructure.** Only public, interchangeable, replaceable rendezvous services may be used, and they only ever see opaque encrypted bytes and network addresses.
3. **Two people, one trust relationship.** Identity is a pair of keys verified by the couple themselves. No usernames, phone numbers or emails.
4. **Consent and control.** Every intimate-media feature has an obvious off switch, a cover-up gesture, and disappearing options.
5. **Fail loudly and recover quietly.** Errors are typed, shown in human language, and retried intelligently.
6. **Boring technology, strict engineering.** Proven libraries, minimal dependencies, exhaustive tests.

## 6. Users

Primary persona is one of two partners: tech-comfortable, owns a mid-range Android phone (Android 8 or newer), has mobile data plus home Wi-Fi, may sit behind carrier-grade NAT, values privacy, uses the app for evenings of 1 to 4 hours, often with headphones, often with the phone propped on a stand.

## 7. Key Scenarios

1. **Movie night.** One partner opens a film from their phone. The other receives it in the room, both press play together. Each chooses their own audio language and subtitles. They talk, send kiss and heart reactions, and type short on-screen messages. Either can pause for both. If one partner's connection stalls, playback waits for them.
2. **Both have the film.** Each picks the same local file; the app verifies it is the same file and runs in light synchronized mode with almost no bandwidth.
3. **Cook or eat together.** Video call with camera propped, screen kept awake, low-data option, an easy mute and flip camera.
4. **Private moments.** Video call and chat with an instant cover gesture, hidden notifications, disappearing and view-once media, and the assurance that nothing is stored anywhere but the two phones.
5. **Everyday chat.** Text, photos, videos, voice notes, replies and reactions, delivered when both phones are reachable and queued until then.

## 8. Functional Requirements

Priority key: P0 required for v1 release, P1 required for the v1.1 polish release, P2 later.

### 8.1 Pairing and Identity

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-PAIR-1 | On first launch each phone generates a long-term identity (signing key and key-agreement key) protected by the Android Keystore. | P0 |
| FR-PAIR-2 | One phone creates an invitation; it is shown as a QR code and as a copyable text link, so it can be sent through any other channel because the partners are not physically together. | P0 |
| FR-PAIR-3 | The invitation contains a one-time pairing secret, the inviter's public identity, and rendezvous hints. It expires (default 30 minutes) and is single-use. | P0 |
| FR-PAIR-4 | The invitee scans the QR (from a photo or screenshot on their phone) or pastes the link. | P0 |
| FR-PAIR-5 | After the first connection both phones display a Short Authentication String (a short sequence of words or emoji) that the couple confirm by reading aloud over any live voice channel. Until both confirm, the pairing is "unverified" and calls, media and the vault are locked. | P0 |
| FR-PAIR-6 | The app supports exactly one active partner. Re-pairing requires an explicit destructive action and new verification. | P0 |
| FR-PAIR-7 | If the partner's identity key ever changes, the app blocks all traffic and demands re-verification. | P0 |
| FR-PAIR-8 | Passphrase-encrypted local backup and restore of identity and history to a file the user chooses. | P1 |

### 8.2 Connection and Room

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-CONN-1 | A single "Room" screen shows partner presence, a Connect button, and connection quality. | P0 |
| FR-CONN-2 | Session setup uses signaling through pluggable public rendezvous transports with all payloads end-to-end encrypted and signed; no owned server. | P0 |
| FR-CONN-3 | Connectivity ladder: direct local/IPv6/IPv4 via public STUN, then optional user-configured TURN relay. | P0 |
| FR-CONN-4 | Automatic ICE restart and reconnect on network change (Wi-Fi to mobile) without ending the call or movie. | P0 |
| FR-CONN-5 | Manual signaling fallback by exchanging two encrypted codes through any messenger, for when public rendezvous is unreachable. | P1 |
| FR-CONN-6 | Companion Link always-listening mode (low-power mailbox subscription) enabling ringing and alerts, plus an optional content-free wake-up nudge through a user-chosen UnifiedPush-style relay. | P0 for Companion Link, P1 for the relay |
| FR-CONN-7 | Settings page for STUN servers, TURN server, and rendezvous brokers, with health indicators. | P0 |

### 8.3 Calls

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-CALL-1 | Audio and video call in the room, with mute, camera on/off, front/back switch, speaker/earpiece/Bluetooth routing. | P0 |
| FR-CALL-2 | Adaptive bitrate and a manual Low-data mode; audio always has priority over video. | P0 |
| FR-CALL-3 | Screen kept awake during calls; call continues when app is in the background through a foreground service with correct service types. | P0 |
| FR-CALL-4 | "Cover" action: one tap or a configurable gesture instantly blanks the local video and mutes the microphone, and the partner sees a neutral placeholder. | P0 |
| FR-CALL-5 | Picture-in-picture for the call. | P1 |
| FR-CALL-6 | Echo cancellation, noise suppression and auto-gain enabled; headphone recommendation shown when a movie is playing on speaker. | P0 |

### 8.4 Chat and Media

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-CHAT-1 | Text messages with delivery and read states, typing indicator, replies, emoji reactions. | P0 |
| FR-CHAT-2 | Edit and delete-for-both requests (honored by the partner's app on a best-effort basis; stated as such). | P1 |
| FR-CHAT-3 | Outbound queue persisted on the sender phone; delivered automatically when the session is up; visible "waiting for partner" state. | P0 |
| FR-CHAT-4 | Photos, videos, voice notes and files sent through the encrypted data path in resumable chunks with progress, pause and cancel. | P0 |
| FR-CHAT-5 | Per-message modes: normal, view-once, disappearing after a timer. | P0 |
| FR-CHAT-6 | All attachments stored only in an encrypted app-private vault; nothing written to the shared gallery unless the user explicitly exports. | P0 |
| FR-CHAT-7 | Vault screen: browse sent and received media, secure delete (overwrite then remove), export with confirmation. | P0 |
| FR-CHAT-8 | Chat composer disables keyboard personalization and learning where the platform allows. | P0 |
| FR-CHAT-9 | Notifications are generic ("New message") with a setting to hide them entirely; no content or sender names. | P0 |

### 8.5 Watch Together

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-WATCH-1 | **Sync mode.** Both pick the same local file; the app confirms identity by comparing a content fingerprint; playback state is synchronized with no video bytes sent. | P0 |
| FR-WATCH-2 | **Stream mode.** One phone (host) picks any local video; the partner (guest) plays it by fetching byte ranges on demand from the host over the encrypted data path, with no transcoding, so every container, audio track and subtitle in the file is preserved. | P0 |
| FR-WATCH-3 | Shared transport: play, pause, seek, and speed are synchronized. A setting chooses "either of us can control" (default) or "host only". | P0 |
| FR-WATCH-4 | Buffering coordination: if either side stalls, both pause and resume together with a short countdown. | P0 |
| FR-WATCH-5 | Audio-track selection and subtitle-track selection are per person and local. An optional "match my partner's language" action sends a language preference. | P0 |
| FR-WATCH-6 | External subtitle files (SRT and WebVTT) can be added by either person and offered to the other. | P1 |
| FR-WATCH-7 | Reactions overlay: tap or long-press to float emoji, kisses and hearts over the video on both screens, with haptic feedback on the receiving phone. | P0 |
| FR-WATCH-8 | On-screen text: send a short message that appears over the video for several seconds on both screens, without leaving the player. | P0 |
| FR-WATCH-9 | The partner's camera appears as a small draggable bubble over the movie; it can be hidden or resized. Voice stays live. | P0 |
| FR-WATCH-10 | Mix control: a single slider balances movie volume against partner voice; automatic ducking of the movie while the partner speaks (toggle). | P0 |
| FR-WATCH-11 | Resume position stored per file fingerprint; offered next time the same film is opened. | P1 |
| FR-WATCH-12 | Playlist or queue of files. | P2 |
| FR-WATCH-13 | Countdown start (3-2-1) so both start simultaneously. | P0 |
| FR-WATCH-14 | Host-side bandwidth cap and visible bitrate versus link health, with a helpful message when the link is too slow for the file. | P0 |

### 8.6 Privacy Controls and Device Security

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-SEC-1 | App lock with biometrics and device credential; lock on background after a configurable delay. | P0 |
| FR-SEC-2 | Screenshots and screen recording follow a per-phone setting ("Allow screenshots and screen recording", on by default). Whatever the setting, the secure window flag protects view-once media, media the sender marked "Protect from screenshots", Intimacy Mode, Private call, and screens that show a secret. The recents thumbnail is hidden on Android 13 and newer (ADR-059). | P0 |
| FR-SEC-3 | Local database and attachments encrypted at rest with keys protected by the Keystore (hardware-backed or StrongBox where available). | P0 |
| FR-SEC-4 | Backups disabled at the platform level (cloud backup and device-to-device transfer). | P0 |
| FR-SEC-5 | Discreet mode: neutral launcher label and icon alias, neutral notification text. | P1 |
| FR-SEC-6 | Panic lock: shake or quick gesture locks the app instantly and clears in-memory secrets. | P1 |
| FR-SEC-7 | "Wipe this phone" in settings: destroys keys and data, irreversible, requires confirmation. | P0 |
| FR-SEC-8 | No network destination is contacted except the configured STUN, TURN, rendezvous brokers, the partner's peers, the optional wake-up relay, and, only when the user starts it, a map-region download host the user chooses. An automated test enforces an egress allowlist. | P0 |

### 8.7 Intimate Media Protection

All photos, videos, voice notes and chat text are treated as maximally sensitive. The full requirement set FR-MEDIA-1 through FR-MEDIA-19 lives in INTIMATE_MEDIA_PROTECTION.md and is part of the P0, P1 and P2 scope exactly as labeled there. That document has priority over this one when they conflict. In summary: in-app capture only, metadata stripping, vault-only storage with no gallery or cloud footprint, send only to a verified partner over a sealed session, crypto-shredding deletion, secure device lock required, screenshot and recording detection where the OS allows, and honest disclosure of what no software can prevent.

### 8.8 Stickers

Static and animated stickers, sticker packs, "send as sticker" for images, "send as animated sticker" for GIFs and clips, saving into existing or new packs, pack sharing and collaborative packs, with locked packs and sensitive-sticker rules. Full behavior and requirements FR-STK-1 through FR-STK-17 are in STICKERS.md.

### 8.9 Long-Distance Couple Features

Two Skies and time zone awareness, overlap finder, shared countdowns and anniversaries, check-ins and pulses, sealed deliveries (scheduled reveals, open-when letters, voice alarms), shared lists and date planner, journal and timeline, daily questions and games, date modes (movie night, cook together, dinner, sleep call, study, workout, walk with me, private call), listen and view together, consented snapshots, and granular sharing controls. Requirements FR-LD-1 through FR-LD-22 are in COUPLE_FEATURES.md.

### 8.10 Couple UI and Assets

The "Us" visual identity, per-partner accent colors with a blended shared color, themes, the Two Skies hero, couple components, the full icon, illustration, animation, sound, haptic and starter sticker pack catalog, and the deterministic asset pipeline are specified in COUPLE_UI_AND_ASSETS.md.

### 8.11 Call Quality

Audio profiles, codec selection, resolution ladder, adaptation, handover and the Quality Lab to reach the targets in CALL_QUALITY.md. Requirements FR-QUAL-1 through FR-QUAL-11.

### 8.12 Live Location and Safety

Live location for custom durations up to seven days, request, share once, find each other, safe walk, SOS, places, Companion Link, bundled offline map. Requirements FR-LOC-1 through FR-LOC-13 in LOCATION_SHARING.md.

### 8.13 History Preservation and Restore

Full mirrored history on both phones, partner-assisted restore, buddy backup, encrypted export. Everything is preserved except view-once, expired disappearing and deleted-for-both items. Requirements FR-HIST-1 through FR-HIST-10 in HISTORY_AND_RESTORE.md.

### 8.14 Fun Activities

Game engine, decks, games, virtual dates, challenges. Requirements FR-FUN-1 through FR-FUN-12 in FUN_ACTIVITIES.md.

### 8.15 Intimacy Mode

A separate, optional, settings-enabled section with its own lock and key tier, consent tools, boundaries map, intimate games and guided private experiences. Requirements FR-INT-1 through FR-INT-17 in INTIMACY_MODE.md. Built-in content is non-graphic; couples author their own custom content.

### 8.16 Encryption Upgrades

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-E2E-1 | Double Ratchet sealing of chat and history messages (ADR-020) | P0 |
| FR-E2E-2 | Mailbox ratchet for asynchronous small messages | P0 |
| FR-E2E-3 | Per-frame media encryption layer, mandatory for every call (ADR-062) | P0 |
| FR-E2E-4 | Hybrid post-quantum key agreement in pairing and handshakes (session handshake done in ADR-062; pairing open) | P0 for calls, P2 for pairing |
| FR-E2E-5 | Padding of channel and mailbox messages to size buckets | P1 |
| FR-E2E-6 | Verified badge and key-change alerts in calls and chat | P0 |

## 9. Non-Functional Requirements

| Area | Target |
|------|--------|
| Platform | Android 8.0 (API 26) minimum, with a proposal in ADR-013 to raise it to Android 9 (API 28) for native animated image decoding; target the latest stable API level at build time; no dependency on Google Play Services |
| Connect time | Median 6 seconds from tapping Connect to media flowing on a direct path |
| Call latency | Under 400 ms typical mouth-to-ear on healthy networks |
| Chat delivery | Under 300 ms at the 95th percentile on a live session |
| Watch sync | Median position difference under 150 ms, 95th percentile under 400 ms, recovery after seek under 2 seconds |
| Stream start | First frame within 6 seconds on a 10 Mbps path |
| Cold start | Under 1.5 seconds to the lock screen on a mid-range phone |
| Memory | Under 350 MB resident during a call plus movie |
| Size | Under 90 MB installed per ABI split (native WebRTC, map renderer and bundled coarse world map included) |
| Battery | Measured and reported per hour of call plus playback; no wake locks beyond necessity |
| Reliability | No crash on any malformed inbound message; fuzzed codec; no unbounded queues or buffers |
| Scalability | Chat history of 500,000 messages and a vault of 50,000 items must paginate without perceptible lag |
| Accessibility | TalkBack labels, 48 dp touch targets, dynamic type, contrast AA minimum |
| Localization | English first; all strings externalized; right-to-left safe layouts |

## 10. Release Scope

- **v1.0 (P0 set):** Identity, pairing with verification, connectivity ladder, calls, chat with media and vault, Watch Sync and Stream modes, reactions and on-screen text, app lock, secure flag, no-backup, wipe.
- **v1.1 (P1 set):** Subtitles files, resume position, encrypted backup, manual signaling fallback, wake-up nudge, discreet mode, panic lock, edit/delete, picture-in-picture.
- **Later (P2):** Playlist, shared drawing or whiteboard, shared photo slideshow, scheduled "date" reminders.

## 11. Assumptions and Constraints

- Both partners will sideload the signed APK that CI publishes on GitHub Releases (ADR-056), and later updates arrive through the in-app updater (ADR-057).
- Public STUN servers and public rendezvous brokers are available but unreliable; the design assumes any of them can vanish at any time.
- A TURN relay is optional, user-configured, and the single biggest factor in connection reliability on carrier-NAT networks (see RISKS_AND_LIMITATIONS.md).
- Mobile uplink limits what can be streamed; Sync mode is the recommended path for large or high-bitrate films.

## 12. Open Questions (decide during M0, record outcomes in DECISIONS.md)

1. Final product name and application id.
2. Which two or three public MQTT brokers ship as defaults (verify availability, TLS support and acceptable-use terms at build time).
3. Which TURN provider the couple will use; whether to self-host a small relay later.
4. Whether to include the Media3 FFmpeg audio decoder extension for AC-3 and DTS audio on phones without hardware support (increases build complexity and size).

## 13. Release Acceptance Criteria (summary)

The release is accepted when two physical Android phones, on different networks including at least one mobile carrier network, can: pair and verify remotely; hold a 30-minute video call surviving a Wi-Fi to mobile switch; exchange 100 mixed messages and 20 media items with correct states after one phone is killed and relaunched; watch a 2-hour 1080p film in Stream mode with a forced 20-second network drop and automatic recovery; watch the same film in Sync mode with under 400 ms drift at the 95th percentile; and pass the security checklist in SECURITY_AND_THREAT_MODEL.md section 10, including the automated egress allowlist test.
