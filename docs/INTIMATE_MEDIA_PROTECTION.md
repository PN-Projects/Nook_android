# INTIMATE MEDIA PROTECTION — Highest Sensitivity Data Handling

This document has priority over every other document when they conflict. It governs all private photos, videos, voice notes and chat text between the two partners. The product owner's requirement: these items must exist **only on the sender's phone and the partner's phone**, must not be intercepted in transit or afterwards, and must not reach the internet, any cloud, any gallery, or any third party.

Treat every item of media in the app as maximally sensitive by default. There is no "normal" tier that is handled more loosely.

## 1. Leak Path Analysis

The most common real-world leaks of private media do not come from breaking encryption. They come from the surrounding system. Every path below must have an explicit control in the implementation.

| # | Leak path | Control |
|---|-----------|---------|
| 1 | Network interception during sending | Signed and encrypted signaling; DTLS fingerprint bound to the pinned identity; application-layer sealed session on top; sending refused unless the partner is Verified and the session passed the application handshake |
| 2 | Relay or broker operator | They only carry ciphertext; no plaintext ever reaches them |
| 3 | Photo taken with the system camera app lands in the gallery and syncs to a cloud photo service | In-app capture only, written to the private vault; the system camera is never launched |
| 4 | Original file picked from the gallery remains there and may already be backed up | Warn before first import; after sending offer a one-tap request to delete the original through the system delete dialog; recommend in-app capture |
| 5 | Location, device and time metadata inside the file | Strip all metadata on send by default; location metadata removal cannot be disabled |
| 6 | Received media saved to the gallery or the system media index | Never write to shared storage or the media index; vault only |
| 7 | Thumbnails and image caches (system or library) holding decrypted copies | No disk cache for decrypted content; thumbnails stored only inside the encrypted database; memory-only bounded rendering caches cleared on lock |
| 8 | Temporary plaintext files during capture, edit, transfer or export | Temporary data only inside the private non-backed-up directory, encrypted wherever the platform allows, deleted immediately after use, and swept on every start; transfers stream through bounded buffers without plaintext files |
| 9 | Share sheet, "open with", file URIs, clipboard | Disabled for media by default; export is an explicit, confirmed, separate action; no file URIs ever granted to other apps |
| 10 | Cloud or OS backups | Disabled at platform level; nothing eligible |
| 11 | Screenshots, screen recording, recents thumbnail, assistant screen context | Each phone's owner chooses whether screenshots are allowed (ADR-059); the secure window flag always protects view-once media, media the sender protected (FR-MEDIA-19), Intimacy Mode, Private call and secret screens; recents screenshots off on Android 13+; content-capture and assist exclusion; screenshot and recording detection where the OS offers callbacks (see section 4) |
| 12 | Notifications | Neutral text only; hidden on lock screen; never attach media |
| 13 | Keyboard learning, dictation and suggestions | Composer flags disable personalization; no voice dictation integration; no link previews; no cloud processing of any text or media |
| 14 | Another person using the unlocked or locked phone | App lock with biometrics, fast auto-lock, cover and panic actions, hidden-by-default blurred media, discreet mode |
| 15 | Lost or stolen phone | Database and files encrypted with hardware-backed keys; secure device lock screen required; crypto-shredding delete; optional remote wipe request (section 5) |
| 16 | Deleted data recoverable from flash storage | Crypto-shredding: each file has its own random key; destroying the wrapped key makes the ciphertext permanently unreadable, then the file is overwritten and removed (flash wear leveling makes overwriting alone unreliable) |
| 17 | Crash logs, bug reports, diagnostics | No media names, text, paths or addresses in any of them; core dumps and debug attach disabled in release |
| 18 | Malicious apps and accessibility services | Warn when risky accessibility services or overlay permissions are active; secure window flag; keep the app free of third-party SDKs; advise no sideloaded apps on either phone |
| 19 | Rooted or tampered phone | Detect root, debugger, emulator and unknown installers; show a persistent warning and offer to disable the vault; the owner may override only with a deliberate acknowledgement |
| 20 | The partner's own phone and the partner herself | Not preventable by software; mitigated by consent features, view-once, timers and detection signals. Both partners should apply the same hygiene on their own phones |

## 2. Requirements

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-MEDIA-1 | In-app camera and video capture writing directly into the vault; the system camera app is never used; no MediaStore or external-storage writes ever | P0 |
| FR-MEDIA-2 | Metadata stripping on every outgoing image, video and voice note, including location, device model, software, timestamps, thumbnails embedded in the file, and container-level tags; verified by tests against sample files that contain such metadata | P0 |
| FR-MEDIA-3 | Every item is treated as sensitive: shown blurred until the user taps, always, with a setting to make this permanent | P0 |
| FR-MEDIA-4 | Received media stored only in the encrypted vault; viewing decrypts in process through a stream or bounded memory buffer; the plaintext file path is never exposed; video playback reads through a custom encrypted data source | P0 |
| FR-MEDIA-5 | Sending is refused with a clear message unless the partner is Verified, the identity is unchanged, and the session handshake completed; the send screen shows "Verified and encrypted with [partner]" (for a voice note sent by holding the microphone, the composer shows it for as long as the note records, before the release that sends it; ADR-091) | P0 |
| FR-MEDIA-6 | Incoming media requires acceptance by default; the offer shows only a heavily blurred tiny preview; "pause incoming media" blocks all offers | P0 |
| FR-MEDIA-7 | View-once and timed media; when consumed or expired the per-file key is destroyed immediately (crypto-shred), then the file is overwritten and removed; the partner is notified | P0 |
| FR-MEDIA-8 | Crypto-shredding delete for all vault items and chat message deletion, including thumbnails and any derived data | P0 |
| FR-MEDIA-9 | Gallery-origin imports: first-use warning about cloud-synced originals; after send, offer a system delete request for the original file | P0 |
| FR-MEDIA-10 | Require a secure device lock screen; refuse to unlock the vault if the device has none | P0 |
| FR-MEDIA-11 | Screenshot detection (Android 14 and newer where the system callback exists) and screen recording detection (Android 15 and newer where available): show a clear notice to the viewer and send a best-effort signal to the partner, e.g. "A screenshot was taken". Labeled best effort in the UI | P1 |
| FR-MEDIA-12 | "Hold to view" mode: media is visible only while the finger is held; releasing hides it and counts as closing | P1 |
| FR-MEDIA-13 | Environment integrity warnings (root, debugger, emulator, unknown installer, risky accessibility or overlay services) | P1 |
| FR-MEDIA-14 | Authenticated remote wipe request: either partner can ask the other phone to wipe the app's data; honored by the other phone the next time it is connected and unlocked-or-running; shown clearly in advance as a feature that depends on the phone coming online. Requires typed confirmation to send | P2 |
| FR-MEDIA-15 | Content capture and assistant exclusion: private windows are marked as not available for content capture, autofill and assistant context | P0 |
| FR-MEDIA-16 | A single "Cover and lock now" action reachable in two taps from anywhere in the app, and by shake if enabled | P0 |
| FR-MEDIA-17 | Export of media to the gallery is off by default, requires re-authentication and an explicit warning that the file leaves the protected vault; exported files also have metadata stripped | P1 |
| FR-MEDIA-18 | Startup sweeper that deletes orphan temporary files and any media found outside the vault directory structure | P0 |
| FR-MEDIA-19 | Sender-chosen capture protection: the send preview has a "Protect from screenshots" switch (always on, and locked on, for view-once). The receiving phone shows that item only with the secure window flag, whatever its own screenshot setting. Best effort: a modified app or another camera can still capture it, and the send screen says so (ADR-059; for a voice note sent by holding the microphone, the composer's protection chip is the switch and the caption shows while it records, ADR-091) | P0 |

## 3. Capture Pipeline Notes for Implementers

- Image capture: take the frame in memory, strip metadata, encrypt through the streaming AEAD into the vault. No plaintext file is produced.
- Video capture: platform recorders usually need a file output. Record into the app-private, non-backed-up directory (protected by the platform sandbox and file-based device encryption), then encrypt into the vault and delete the temporary file at once; sweep leftovers at every start. Investigate a non-seekable fragmented output that can be encrypted on the fly; if it works on the target devices record an ADR and switch to it.
- Voice notes: record into memory-bounded chunks and encrypt as they arrive where the recorder allows; otherwise the same temporary-file rule.
- Metadata stripping for images should rewrite container segments without re-compressing pixels so that quality is unchanged; for video, rewrite container metadata without re-encoding.
- Importing from the picker: read through the provided stream directly into the encrypt-and-strip pipeline; never copy to a cache folder first.

## 4. Detection Features, Honestly Described

Screenshot and recording detection depend on operating-system callbacks that exist only on recent Android versions and can be bypassed by photographing the screen with another device. They are a signal between two people who trust each other, not a guarantee. The UI says so in one plain sentence wherever the feature is described.

## 5. Remote Wipe Limits

A wipe request is a signed message and can only be executed by a phone that is running the app and connects to the partner. A thief who keeps the phone offline will never receive it. The primary protections for a lost phone are encryption at rest, the secure lock screen, auto-lock and the biometric requirement; remote wipe is an additional convenience, not a substitute.

## 6. Onboarding Copy Requirements

Before the first media send the app must display, once and in plain language:
1. What is protected: no server can read your media; nothing is saved to your gallery or the cloud by this app.
2. What is not protected: a screenshot or camera photo of the screen by the other person; malware on either phone; a copy you made in your own gallery before sending.
3. Two habits that matter most: capture inside the app, and keep both phones locked, updated and free of unknown apps.

## 7. Acceptance Tests (all automated unless stated)

1. Capture a photo in the app, scan the whole device storage visible to the app and to the media index: no copy exists outside the vault.
2. Send a photo containing location metadata; the received file contains none.
3. Receive 10 items; the shared media index and gallery are unchanged; the library cache directories contain no decrypted bytes.
4. Consume a view-once item: wrapped key row is gone, file is gone, thumbnail is gone, memory caches are cleared.
5. Rewrite SDP in a simulated broker: media send is refused and no bytes are transmitted.
6. Change the partner identity: sending is blocked until re-verification.
7. Move the app to the background and capture the recents thumbnail: it is blank.
8. Grep the release build logs and crash records after a full session: no file names, text, or addresses.
9. Device with no screen lock: the vault refuses to open and explains why.
10. Orphan temporary file planted in the private directory is removed at next start.
11. Manual: take a screenshot on a recent Android version; the viewer is warned and the partner receives the best-effort notice.
