# INTIMACY MODE — A Separate, Private Section for Adult Long-Distance Intimacy

Intimacy Mode is an optional, completely separate area of the app for two consenting adults. It is **off by default**, enabled only from Settings, and when enabled it appears as its own screen with its own lock. It never mixes with the everyday app: its content is excluded from recents, statistics, widgets, "On this day", suggestions, notification text and screenshots.

This document specifies the product, safety design and content policy. It deliberately keeps built-in content tasteful (flirty, romantic, sensual and playful) and gives the couple tools to author and exchange anything more explicit entirely among themselves, locally and encrypted.

## 1. Principles

1. **Consent first, always visible.** Every activity starts with a mutual opt-in and can be stopped by either person at any time with one tap, no explanation needed.
2. **Mutual enablement.** Each partner enables Intimacy Mode independently and privately. Mutual features appear only when both have enabled it. A partner who has not enabled it is never told that the other has, except through an explicit, gentle invitation card the sender chooses to send, which the other can ignore silently.
3. **Separation by cryptography, not just by screen.** Intimacy data lives under its own encryption key that is wrapped separately and unlocked only by fresh authentication. When locked, the data is unreadable even inside a running app.
4. **Nothing leaves the two phones.** All the rules of INTIMATE_MEDIA_PROTECTION.md apply with stricter defaults.
5. **Adults only.** Enabling requires an explicit confirmation that both partners are adults and consenting; the feature is unavailable otherwise.
6. **Content policy.** Built-in content is non-graphic. The app ships no explicit imagery, no explicit scripts and no third-party adult content. The couple can write their own cards, stories and plans and import their own decks from local files.
7. **Wellbeing.** Tools support comfort, pacing and aftercare. Nothing pressures anyone; declining is easy and private.

## 2. Enabling and Access

- Settings, Privacy, "Intimacy Mode". Turning it on shows a short plain explanation, the adult confirmation, a choice of how it is locked (biometrics required every entry, with an optional separate passcode), and a choice of how it appears (a separate tab, or hidden entirely behind a long press on a neutral element; the app icon and discreet mode are independent).
- Entering the section requires authentication every time and relocks within 30 seconds of leaving the app, switching tabs or on the cover gesture.
- Turning it off asks whether to keep or destroy the data; destroying crypto-shreds the intimacy key.
- Notifications about intimacy activities are always neutral ("Something new") and can be disabled.

## 3. What Is Inside

### 3.1 Connection and Flirting
- **Spark:** a daily flirty or romantic prompt for each partner with a sealed exchange of replies.
- **Compliment roulette** and **desire notes**: send short, private notes that open when the partner chooses.
- **Sealed invitations:** propose a private date night for a chosen time in the partner's time zone as a sealed card they can accept, change or decline gently ("Not tonight, love you").
- **Slow burn:** multi-day challenges that build anticipation through small, timed, sealed surprises (voice notes, playlists by name, questions) with an optional heat level chosen by both.

### 3.2 Heat Levels
Every activity has a level chosen jointly before starting: Romantic, Flirty, Sensual, Spicy. Built-in content stops at Spicy and remains non-graphic. The couple's own custom cards can be labeled with any level and are never judged or inspected by the app.

### 3.3 Consent and Comfort Tools
- **Boundaries map (Yes, Maybe, No):** each partner privately marks a large list of ideas. The app reveals only the items both marked Yes or Maybe, using commit-reveal so that nothing about a mismatch is ever disclosed to either side. The list can be edited and re-run at any time.
- **Pause and stop:** a prominent Pause button on every intimacy screen and call. When pressed, both screens show a calm pause state with options to resume, change level, take a break or end the activity. No questions asked.
- **Safe word:** a configurable word that either person can type or say (voice detection is not used; it is a button label and agreement) that ends the activity immediately.
- **Check-in prompts:** optional gentle prompts during longer activities ("Still good?") with one-tap answers.
- **Aftercare:** at the end of an activity an optional card offers a short check-in, a calming prompt, a sticker, and a note.
- **Decline gracefully:** pre-written kind declines.

### 3.4 Intimate Games
All turn-based or real-time on the Fun Activities engine, with commit-reveal where secrecy matters. Examples: Truth or dare with leveled decks; Would you rather (intimate edition); Never have I ever (intimate edition); Fantasy exchange (each writes privately, then both reveal on a shared timer); Heat dice (local dice produce an action and a body-part-free theme card from the chosen level, and the partners agree before doing it); Whisper game (voice notes with a prompt, revealed together); Blindfold voice date (guided audio-only experience with prompts); Compliment duel; Desire jar (a shared jar of sealed ideas drawn at random with veto); Memory lane (relive a favorite moment prompts); Quiz: how well do you know my desires (answers by commit-reveal); Co-write a story (alternate lines, any level the couple selects, stored encrypted and exportable only under guarded export).
- **Custom cards and decks:** the couple writes cards, labels the level, and the app can import encrypted deck files from local storage. Authoring never touches any server.

### 3.5 Guided Private Experiences
Scripted, timed "date night" sequences for private calls that coordinate lighting reminders, music from local files, pacing prompts and pauses: Candlelight call, Slow dance (shared music sync using the Listen Together engine), Letters and lights, Breathe together (synchronized breathing visual with matching haptics), Massage-for-yourself relaxation guide narrated by prompts, Sleep together (the Sleep call mode with soft sound), Morning wake-up message routine. Content is relaxation- and connection-oriented and non-graphic.

### 3.6 Intimacy Call Mode
An enhanced Private call mode, started only after a short mutual consent check:
- Both phones show who will see what; either can start with video blurred or off.
- One-tap Cover (blank video, mute) and Pause available on a thumb-reachable control; shake to cover optionally.
- No snapshots, no recording, no stickers burned into the video, secure window enforced, screen kept awake, notifications and previews suppressed, system Do Not Disturb suggested, auto-lock and cover when the app is interrupted.
- Subdued UI, a "Lighting tips" card, and a framing helper that shows each person's own preview before going live.
- Data Saver off, quality presets tuned for low light.
- Optional "End and lock" that ends the call, locks Intimacy Mode and clears memory in one gesture.

### 3.7 Private Media Tools
Built on the main vault rules with a separate Intimacy gallery under the intimacy key:
- Everything is sensitive by default, view-once or timer defaults selectable, ask-before-showing for incoming items.
- **Identity-protection tools** in the editor: cover or blur regions, an automatic on-device face-hide option (P1, bundled model, no network), and a "remove distinguishing marks" blur brush. These help reduce harm if something ever leaks.
- Screenshot and recording detection notices where the OS supports them.
- Guarded export with extra confirmation; no share sheet.

### 3.8 Devices (P2, evaluate carefully)
Optional pairing with third-party partner-controlled devices over short-range wireless using open device-control standards, strictly local with no cloud account. Safety requirements before any implementation: explicit per-session permission from the person using the device, a global emergency stop reachable on every screen and honored within one second, no auto-start, strict command rate and intensity limits, no background control, minimal retention of device identifiers, and a security review of the wireless pairing. If these cannot be met, the feature is not built.

### 3.9 Wellbeing and Communication Library
A small bundled library of respectful, non-graphic guidance about communication, consent, long-distance intimacy, handling mismatched desires, rebuilding closeness after a conflict, and sexual health and safety references to consult professionals. Presented as reading cards the couple can discuss.

## 4. Data and Security Design

- **Separate key tier:** an Intimacy key, wrapped by the hardware-backed keystore with required user authentication and a short validity window, protects a separate encrypted store and a separate attachment area. When the section is locked, the key is not available to the process.
- **Isolation:** intimacy data is excluded from search, statistics, widgets, suggestions, shared timeline suggestions, "On this day", backups of other categories, notifications text, accessibility announcements of content, and diagnostics.
- **Sync:** mutual activities use the same shared collections engine and sealed session, but under collection types marked Intimacy so they are routed to the separate store and are stored only after the partner is verified.
- **History restore:** intimacy items sent between partners are part of the mirrored history and are restored from the partner's phone into the separate store, but only after the restoring person unlocks Intimacy Mode on the new phone; if they never enable it, those items stay sealed in the archive transfer and are discarded after confirmation.
- **Wipe and panic:** panic lock locks the section first; "Wipe this phone" destroys the intimacy key first.
- **Telemetry:** none, as everywhere.
- **Screens:** secure window flag always on, recents thumbnail blank, no automatic previews anywhere.

## 5. Requirements

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-INT-1 | Optional, off-by-default section enabled in Settings with adult confirmation, separate lock and relock policy | P0 |
| FR-INT-2 | Separate key tier and storage with fresh authentication required to unlock | P0 |
| FR-INT-3 | Mutual enablement and private invitation card | P0 |
| FR-INT-4 | Pause, stop, safe word, check-ins and aftercare tools on every activity | P0 |
| FR-INT-5 | Heat levels with mutual selection; built-in content capped at non-graphic Spicy | P0 |
| FR-INT-6 | Boundaries map with commit-reveal that reveals only mutual matches | P0 |
| FR-INT-7 | Spark, sealed invitations, desire notes, slow burn challenges | P0 for Spark, invitations and notes; P1 for slow burn |
| FR-INT-8 | Intimate games on the game engine (Truth or dare, Would you rather, Never have I ever, Fantasy exchange, Heat dice, Whisper game) | P1 |
| FR-INT-9 | Custom cards, custom decks and local deck import | P0 |
| FR-INT-10 | Intimacy Call Mode with consent check, cover, pause and lock gestures | P0 |
| FR-INT-11 | Intimacy gallery with sensitive defaults, view-once or timer defaults, ask-before-showing | P0 |
| FR-INT-12 | Identity-protection editing tools including on-device face-hide | P1 |
| FR-INT-13 | Guided private experiences (Candlelight call, Slow dance, Breathe together, Blindfold voice date) | P1 |
| FR-INT-14 | Wellbeing and communication library | P1 |
| FR-INT-15 | Third-party device integration | P2, gated by the safety requirements in section 3.8 |
| FR-INT-16 | Exclusion of intimacy data from every non-intimacy surface (verified by tests) | P0 |
| FR-INT-17 | Destroy-on-disable option using crypto-shredding | P0 |

## 6. Acceptance Tests

1. With Intimacy Mode off, no intimacy UI, strings, storage or network messages exist for that user.
2. Locked state: a memory-and-storage inspection shows the intimacy key is unavailable and data unreadable.
3. Boundaries map reveals exactly the mutual set; a malicious partner modifying their reveal is detected; mismatches are never disclosed.
4. Pressing Pause on one phone pauses the other within one second and leaves no residual activity running.
5. No intimacy content appears in notifications, recents, widgets, statistics, suggestions, search or logs (automated scans).
6. Disable and destroy leaves no readable data, key, or file residue.
7. Intimacy Call Mode disables snapshots, previews and notifications and responds to cover and end-and-lock gestures instantly.
8. After a partner-assisted restore, intimacy items come back only under the intimacy key and only after unlocking.

## 7. As Built (part 1, ADR-109)

Shown as **"Just us"**. Built in part 1, checked in JVM tests only:
- **Key tier and store (FR-INT-2, FR-INT-17).** The Intimacy key is made only when the mode is turned on and wrapped by its own Keystore key that needs a fresh strong biometric or device credential within 15 seconds. Everything kept on this phone is one record sealed under it in its own file, unreadable while locked; no other module has a path, class or query for it. Turning the mode off destroys the Keystore key first (crypto-shredding), then overwrites and deletes the files; wipe destroys every Nook key.
- **Enabling (FR-INT-1, part).** Settings, Privacy, "Just us": off by default, the plain explanation and the adult confirmation, a fresh credential prompt. Entering needs authentication every time; the section relocks at once on leaving the page, the app stopping, the app lock, Cover and the panic lock (which locks it first). Turning it off always destroys (the "keep" choice, the separate passcode and the hidden appearance option are not built).
- **Mutual enablement (FR-INT-3).** Nothing is shared when the mode is turned on. Sharing publishes a public key (the invitation); the partner sees a neutral card they can ignore silently. Shared content is sealed under a pair key both phones can derive only once both have shared, so nothing opens before; either person stopping or turning off removes everything shared and withdraws their key, which ends access on both phones.
- **Consent and comfort (FR-INT-4 part, FR-INT-5).** Pause and Stop on every page while an activity runs, written as per-person stances so neither can be overwritten; only the person who paused resumes their pause; locking pauses for the partner. Heat levels Romantic, Flirty, Sensual, Spicy; an activity uses the gentler choice.
- **Boundaries map (FR-INT-6).** 24 non-graphic topics; answers stay on the phone; a Diffie-Hellman private set intersection on X25519 reveals only the mutual set; a partner changing their values within a run is detected. A person who said Yes or Maybe and does not see a topic can infer the partner did not: inherent in any mutual-match reveal. Changing an answer that counts withdraws the shared map; it is shared again only when the person taps "Share my map".
- **Connection (FR-INT-7, P0 part).** Sparks (bundled lines), notes that open when the partner chooses, and invitations (Tonight, Tomorrow night, This weekend) with kind replies, including "Not tonight, love you".
- **Question cards.** 48 original, non-graphic cards in four levels, in an order both phones derive alike.
- **Isolation (FR-INT-16).** No notifications at all, no logs beyond event names and codes, no widgets, search, statistics, shortcuts, caches or shared storage; secure window always on; checked by a source-scanning test.

Not in part 1: Intimacy Call Mode (FR-INT-10), the gallery and identity-protection tools (FR-INT-11, FR-INT-12), custom cards and deck import (FR-INT-9), safe word, check-ins and aftercare, slow burn, intimate games, guided experiences, the wellbeing library, devices, and restore of intimacy items (a restored phone starts the space again).

## 8. As Built (part 2, ADR-121)

Built in part 2, checked in JVM tests only:
- **Intimacy Call Mode (FR-INT-10, acceptance test 7).** "A private call" is an activity like the cards: one person asks, the other joins, and only then does the call start, on both phones, as a Private call (ADR-096): secure window, no snapshot, no call note, no notification posted while it runs, and no row in the call history. Both phones show a consent bar over the call screen with Pause and Stop, written as the part 1 stances: Pause on either phone turns both cameras off at once and hides both pictures (each phone also stops drawing the partner's video, whatever the partner's phone sends) until the person who paused resumes; Stop, or the call ending, ends both. The camera starts off unless the person chooses; "Lights low" (on by default) dims the screen and keeps video quality up for a dark room (data saver off, the Data Saver preset raised to Balanced; the person's own settings come back after the call). "End and lock" hangs up and locks the section in one gesture; the section locking during the call (leaving, the app lock, Cover, the panic lock) hangs up and pauses for the partner. Not built: a frame rate or exposure preset in the camera itself, "shake to cover", the framing helper beyond the call's own self-view, and Do Not Disturb suggestions.
- **Private gallery and identity protection (FR-INT-11 part, FR-INT-12).** "Our gallery" keeps photos only under the Intimacy key tier: each photo its own key, the keys in an index sealed under the Intimacy key, files only in the tier's own directory; never the vault's index, the chat, a cache or shared storage. A photo shared with the partner travels in sealed pieces over the shared collections engine; the partner's phone offers it once it arrived whole and checks out, stores it under its own key only when the partner accepts it (never while "Pause incoming media" is on), and answers with a sealed receipt before the pieces are removed for both. The sender shows "Sent" only on that stored receipt, otherwise "Not delivered". Photos are re-encoded from their pixels and stripped again on both phones, so no location, device or time detail survives. Hold to view (ADR-101); no thumbnails. "Hide faces" uses Android's own on-device face detector (part of the platform, no model, no network) and a Blur and Cover brush covers anything it missed. Delete crypto-shreds on this phone. Picking from the phone's gallery first warns that the original may be in a cloud backup, and after a picked photo is kept or sent the person is offered the system's delete request for the original (FR-MEDIA-9). Not built: videos, view-once and timer defaults, ask-before-showing for a photo already accepted (every photo is covered until held), screenshot notices (the section is always secure), and guarded export.
- **Custom cards and deck import (FR-INT-9).** "Our cards" are the couple's own question cards at any of the four levels, sealed under the pair key, played as a session like the bundled cards. A deck file chosen on the phone (text, one card per line: level, tab, question, optional tags) is read in memory, bounded and checked whole; a deck that marks any card graphic or explicit is refused. The text of a card is never read for meaning. Not built: encrypted deck files and export of the couple's cards.

Still not built: safe word, check-ins and aftercare, slow burn, intimate games, guided experiences, the wellbeing library, devices, the "keep" choice on turning off, and restore of intimacy items.
