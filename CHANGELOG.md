# Changelog

All notable changes, one section per milestone (docs/ROADMAP.md). Generated code requires human review; nothing here is production-ready until the release plan in SECURITY_AND_THREAT_MODEL.md is complete.

## Intimacy Mode, Part 2 (2026-12-25)

### Added
- **A private call in Just us** (ADR-121, INTIMACY_MODE.md section 3.6). Ask for a private call inside Just us; it starts on both phones only once your partner joins. It is a Private call: screens protected from screenshots, no notification, no snapshot and nothing added to your call history. Both phones show Pause and Stop over the call the whole time: Pause turns both cameras off at once and hides both pictures until the person who paused resumes; Stop ends the call. Your camera starts off unless you choose, "Lights low" dims the screen and keeps video quality up in a dark room, and "End and lock" hangs up and locks Just us in one step.
- **Our gallery** (ADR-121, section 3.7). Take a photo with Nook's own camera or choose one, hide faces (found on your phone by Android's own detector) or brush over anything with Blur or Cover, then keep it in Just us or send it to your partner's. Photos are kept only in Just us under its own key, never in your phone's gallery, Nook's vault or the chat; location, device and time details are removed; a photo opens only while you hold it; delete destroys its key.
- **Our cards** (ADR-121, section 3.4). Write your own question cards at any level, or import a deck from a text file on your phone, and play them together like the built-in cards. They are sealed so only your two phones can read them; a deck that marks cards graphic or explicit is not imported.

### Fixed
- **While incoming media is paused, photos from your partner in Our gallery stay sealed and unopened on this phone** (ADR-121 amendment 2). The gallery page now says so. Your own sent photos show whether they arrived once you turn the pause off.
- **A private call that could not start as private is hung up**, and the activity stops for both of you, instead of continuing as an ordinary call.
- **A photo you declined is not offered again** if removing it was interrupted, and your partner sees "Not delivered" for it.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The call screen with the consent bar, the in-app camera, the photo picker, face finding and the screen dimming have not been seen on a device.

## Live Location, Part 2 (2026-12-25)

### Added
- **Keep updating when not connected** (ADR-117, FR-LOC-5). A new switch on the Location screen, off by default. With it on, while your phones are not connected, your share goes through the public relays as encrypted messages of one fixed size, sealed with the mailbox ratchet (a new key for every update), every 30 to 60 seconds while you move and every 3 to 5 minutes when you are still (Approximate every 3 minutes and City every 5, whatever you do), and only while your phone is unlocked. Only the latest one waits on a relay, and only until the share ends; it is cleared when you stop or the share ends. Your partner sees it as "Last seen 4 minutes ago", if their "Ring when Nook is closed" is on. It goes only to a partner whose Nook supports it (Caps bit 33, mailbox kind 14).
- **Shares up to 7 days** (LOCATION_SHARING.md section 2.1). New 3-day and 7-day choices and a custom length up to 7 days. Past a day, Nook asks you every day to keep sharing: from 12 hours after the start or your last answer, the notification and the banner show "Keep sharing", and the share ends if you do not tap it within the day. Restarting Nook or the phone does not reset that day.
- **Find each other** (FR-LOC-8). For meeting up: one of you asks, the other agrees, and then you both share your exact location for up to 15 minutes. The screen shows an arrow, the distance, and "Getting closer" or "Getting farther", with a gentle vibration for each change (none with reduce motion). Either of you can stop it for both, and it ends for both when the time runs out or the connection drops.

### Fixed (security re-review, ADR-117 amendment 2)
- **Clearing a relay's copy survives a restart.** If a relay was unreachable when your share ended and Nook was closed before it came back, its copy of your last update could stay until it expired by itself (up to a day). Nook now notes, before each update goes, which relays may keep a copy (no location, only the relay and the topic name it used), and clears it the next time Nook runs, on any later day and even while your phone is locked. It never forgets one early when the clock changes, and an update still on its way when you stop is waited for, so the clear always comes last.
- **The clearing starts as soon as Nook's process starts**, even if nobody opens the app and the phone stays locked, rather than waiting for the Location screen. A relay list you edited no longer sends a clear to the wrong relay, and the stop message still reaches your partner when its copy on the relay could not be recorded.
- **Nook does nothing in the background for location while nothing is shared**: it no longer wakes every second, and it checks your location permission only when a screen needs it. If its small location record cannot be read or written for a moment, Nook tries again by itself rather than waiting for you to open the app.
- **An ended share stays ended on your partner's side after a restart.** A copy of an old update that arrives late through the relays is no longer shown as "Last seen" once that share stopped, expired or you stopped seeing it, even after Nook restarted.

### Not verified
- Checked in JVM tests only; not on emulators or real phones, and not against the real public relays' retained messages.

## Call Quality: Objective Metrics, Audio Processing List and Ring Light (2026-12-25)

### Added
- **Ring light** (ADR-123, FR-QUAL-9). In a dim room during a video call with your front camera, a "Ring light" chip appears. Turn it on and your screen goes to full brightness with a soft white glow around its edges and your own picture, to light your face. It is off at the start of every call, appears without fading if you reduce motion, and is never offered in a Private or Sleep call. The light level is read from your own camera once a second, kept only in memory, and never sent.
- **Voice clean-up per phone** (FR-QUAL-10). Echo cancelling, noise reduction and level control now use the same built-in software on every phone unless a bundled, tested list names your phone for its own hardware. The list ships empty for now, because no phone has been through the lab yet. The Quality Lab shows which one your call uses.
- **Objective metric harness** (CALL_QUALITY.md section 7). `./gradlew :core:rtc:callQualityMetrics` computes PSNR and SSIM for each video ladder step, segmental SNR and an ITU-T G.107 E-model MOS estimate for speech under packet loss, and the adaptation's behaviour over the network chaos matrix, into docs/perf/call-quality-metrics.md. It can also compare recordings from two phones. It uses synthetic material and no codec, so its numbers are upper bounds and stand-ins, not device results.
- **Adaptation review.** A property test now holds the call's quality adaptation to a few changes a minute on every chaos profile. It found that video could stay paused for good after a 20-second network outage; video now comes back within a minute.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. No call-quality target has been measured on a phone, and the ring light's look and thresholds have not been seen on a device.

## Interface Polish and Accessibility (2026-12-25)

### Added
- **Your phone's "Remove animations" now reaches every screen** (ADR-122). Fades, jumps, the swipe's spring and the new loading pulse all go still when it is on, and they follow a change without restarting Nook.
- **Readable colours everywhere.** Coloured text (section headers, "typing...", "Replying to", dates and labels in your partner colours, danger and warning lines) now reaches the WCAG 2.1 AA contrast for normal text on every surface, in every theme and with every pair of partner colours. Some colours are a touch lighter or darker as a result. Text over photos and the film sits on a slightly darker shade, so it stays readable over a white picture.
- **The conversation.** A "New messages" line shows where the messages you had not read begin. Swiping a message to reply now resists a little past the reply point, and the reply arrow lights up when letting go will reply. The jump-to-newest button tells TalkBack how many messages are unread. While the conversation opens, soft placeholders show instead of "Say hello".
- **The vault** has the same header as every other page, a proper empty state, placeholders while it loads, and a "Try again" when it cannot open (before, a failure looked like an empty vault).
- **Our space** uses the same header and rows as Settings.
- **Back gestures** on Android 14 and later preview going back: the page shrinks a little as you swipe and returns if you change your mind.
- **The keyboard** no longer covers the connection fields in Settings, the statements in Two truths and a lie, or your notes in "Just us".
- **Sticker colours** are bigger targets and have names for TalkBack.
- Accessibility tests for the five most-used screens (every control named, every target at least 48 dp, nothing cut off at twice the text size), and a contrast test computed from the theme colours.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The screen tests are instrumented tests: they were compiled, not run, since no device was available.

## Listen Together and Look at Photos Together (2026-12-25)

### Added
- **Listen together** (ADR-118, Caps bit 34). Pick up to 50 audio files on your phone and both phones play them in sync, track after track: streamed from your phone, or each of you plays your own copies. A compact player under the chat header shows the title, "2 of 12", a scrubber with your partner's playhead, previous, play and pause, next and leave; either of you can skip. It keeps playing in the background while a notification that says only "Listening together" shows, and headset and lock-screen controls act for both. Nook never asks for audio focus, so one phone never pauses alone, and during a call the music plays under your voices.
- **Look at photos together** (ADR-118). Choose up to 30 photos you both already have in the chat and open them together: your swipe, zoom and pan show on your partner's phone, and they can follow you or look on their own. View-once, protected and disappearing photos can never be shown this way.
- Media3 session 1.9.0 for the background player's media session, allow-listed and checksum-pinned.

### Not verified
- Checked in JVM tests only; not on emulators or real phones.

## Call Extras: Consented Snapshot, Stickers Over Video, Hold Hands (2026-12-25)

### Added
- **Take a photo together** (ADR-119, COUPLE_FEATURES.md H1). During a video call either of you can ask; the other phone shows a fresh question every time, with Accept and Not now, and nothing happens without that Accept. After a three-second countdown each phone takes one photo with its own camera (never the other's video). Both photos go into your conversation and are kept only in Nook's vault with their metadata stripped, never in the gallery; each phone shows them with screenshots blocked (best effort: another camera can still capture the screen). A question nobody answers lapses after 30 seconds. It is never offered in a Private or Sleep call, while covered or with your camera off, and covering, making the call private, picture in picture or leaving the call screen stops a countdown at once, so the countdown and its Stop are always in sight. Accept works only from 0.6 seconds after the question appears.
- **Stickers over video** (COUPLE_FEATURES.md H2, FR-STK-16 part). Your own stickers float over your partner's view of you, like reactions. Only the sticker's identity is sent, and your partner sees it only if their phone already holds that sticker. Sensitive stickers and stickers in locked packs never appear in the tray and are never sent. Rate-limited; nothing is kept; reduced motion shows them in place.
- **Hold hands** (COUPLE_FEATURES.md B5). Press and hold the heart on the call screen; while you both hold, both phones glow softly and beat a gentle heartbeat, following your phone's touch-feedback setting. It stops the moment either of you lets go. TalkBack's activation toggles it.
- **Protocol.** Caps bit 35 and overlay types 3 and 4 (PROTOCOL.md section 9.3). A phone never sends either to a partner without bit 35, and treats either from such a partner as malformed (the overlay goes off for that call). Every type 3 and 4 payload is padded to 122 bytes, the size of an on-screen text, so a frame's size does not say which extra it is; the overlay's per-message bound stays 128 bytes.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. Taking a frame from a real camera, the photo's encode, the heartbeat haptics, the glow and the screens have not been seen on a device.

## More Games and Decks (2026-12-25)

### Added
- **How well do you know me** (ADR-120). Each round shows a question with four answers. You both pick what is true for you and guess your partner's answer, in secret; once you have both answered, both are shown and right guesses are counted. Neither of you sees the other's answers before sending your own.
- **Two truths and a lie.** Take turns writing three short things about yourself, one of them untrue. Which one is untrue is sealed before your partner guesses and opened after, so it cannot be changed once they have guessed: the guesser's phone keeps its own record of the guess, so a round that is quietly undone and sealed again stops the game instead.
- **On the same wavelength.** A word or an emoji and four ideas: see whether you both pick the same one.
- **Two new decks**, written for Nook and bundled with the app: 42 "know me" questions and 40 word and emoji prompts. Warm and non-graphic; nothing is downloaded.
- If a partner's phone ever sends an answer that does not match what it sealed, the game stops on both phones with "Something in this game did not add up", and only End game remains.
- Scores are shown during and at the end of a game; nothing is stored, kept or compared over time.
- Statements cannot contain invisible characters such as zero-width spaces or direction marks, and must show at least one visible character.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The new game boards have no Compose UI test.

## Manual Signaling Fallback (2026-12-25)

### Added
- **Connect by hand** (ADR-116, FR-CONN-5). When no rendezvous broker can be reached for 20 seconds, or a call ended unreachable, Nook says "Can't reach the meeting point" and offers "Connect by hand". Each person taps it; the phone that goes first shows its code, the partner reads it with Nook's own scanner or pastes it, then shows their code back. Two codes, then the call connects as usual.
- A code is exactly the signed and sealed signaling envelope a broker would carry, checked by the same opener: a tampered, replayed, stale (older than about two minutes) or foreign code is refused, as it would be on a broker. There is no weaker path.
- Text codes (`NOOKS1:`, base32 with a checksum, self-delimiting inside a longer message) and QR codes that turn through up to 25 parts (`NOOKP1:`), read in any order (PROTOCOL.md section 2.9).
- No trickle by hand: candidates are gathered first (up to 5 seconds) and folded into the description, at most 16, within the description bound, and never a line break.
- Nook's own QR scanner on CameraX for codes; the system camera app is never launched, and frames stay in memory.
- Tests: the codec (round trip, parts in any order, typing errors, bounds, fuzzing), the candidate folding (placement, injection refusal, bounds as a property), the exchange through the real sealer and opener between two parties (round trip, tampered, replayed, stale, foreign and misdirected codes, size bounds), and two in-process phones connecting by hand with no broker, which derive the very same session keys as a broker call between the same phones.

### Fixed (review round 2, ADR-116 amendment)
- A tap on Connect by hand that the call did not answer within 5 seconds no longer leaves a dead exchange behind: the next tap starts fresh.
- A code is reported as read only when the call actually moved on with it; a code the call answers for late says "still checking" instead of a refusal, and is marked read if it is taken.
- The check that ignores Hellos older than the tap accounts for a partner clock that runs ahead; codes read by hand no longer change the clock offset learned from brokers.
- The "Can't reach the meeting point" card shows only when a call could be placed now.
- Only real code refusals are counted in the connection statistics, in the listening period they belong to.
- Tests: ManualCode text, code bytes, QR parts and the assembler in the protocol fuzz suite; the skew and statistics rules of the exchange; taken and not-taken codes and a partner clock ahead in two-phone calls by hand; the late-answer feedback and the meeting-point condition.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The scanner, the turning QR parts, Share and Copy have not been seen on a device, and whether libwebrtc keeps the answerer's checks alive while the offerer reads the Answer is untested.
- A call by hand cannot restart ICE without a broker: after a network change it ends after the reconnect budget.

## Shared Doodle Board (2026-12-25)

### Added
- **Doodle in Our space** (ADR-115, COUPLE_FEATURES.md D6). Up to 10 boards you both draw on, with three pen widths and eight inks from the Nook palette. Strokes drawn apart reach the other phone the next time you are both online, and both phones end up with the same drawing.
- **Undo** removes your own last stroke, never your partner's. **Clear board** removes every stroke from both phones after you confirm. **Delete board** frees its place for a new one.
- Each stroke is simplified (Ramer–Douglas–Peucker, 4 units, about 1.4 pixels) and stored as quantized, delta-encoded points: at most 512 points and 2 KiB a stroke, at most 2,000 strokes and 512 KiB a board. A full board says so calmly and stops taking strokes.
- Drawing stays smooth on large boards: finished strokes are baked into a cached bitmap and only new strokes are drawn; your stroke stays on screen while it is saved.
- Boards ride the shared collections engine inside the chat ratchet (shared collection type 0x0206). Who drew a stroke comes from the engine, never from the stroke's bytes.
- TalkBack reads the board as "Board with 42 strokes"; every pen control is a 48 dp named radio button; reduce motion is honoured.

### Not verified
- Checked in JVM tests only; not on emulators or real phones, so drawing feel and frame times on devices are not measured.

## Home Screen Widget and Call Notes (2026-12-25)

### Added
- **Countdown widget** (ADR-114, COUPLE_FEATURES.md A5). A home screen widget shows the next countdown's title and the days left while Nook is unlocked, only the number in discreet mode, and only the last number (or "Nook") while Nook is locked. Nothing is read while Nook is locked, and it never shows a name, a message, a place, intimacy content or anything from the vault. A tap opens Nook as from its icon, carrying no data. The receiver is not exported, updates need no exact alarm and no new permission, and the picker preview is new original artwork.
- **Call notes** (ADR-114). During an ordinary call, "Note" opens a private note for that call, up to 2,000 characters, kept in the encrypted database on this phone only and never sent. After the call a "You wrote a note during this call" line in the chat opens it; Delete removes it. Not offered in Private or Sleep calls. At most 200 notes are kept. Database schema 11.
- Tests: the widget's content rules (examples and a seeded property: a title appears only unlocked with discreet mode off, nothing else personal ever does), discreet and locked output, the widget's updates with a fake home screen, its manifest entry, words and colours; call notes' availability, bounds and lifecycle; the chat's call note lines over the real engine; an instrumented call note DAO test and the schema 11 migration test (compiled only).

### Not verified
- Checked in JVM tests only; not on emulators, real phones or launchers. The instrumented DAO and migration tests were compiled, not run.

## Watch Together: On-Screen Text and Partner Bubble (2026-12-25)

### Added
- **On-screen text over a film** (ADR-113, FR-WATCH-8). "Write on screen" in the player opens a one-line field with the chat composer's keyboard privacy; Send shows the line as a pill near the lower third on both screens for six seconds. At most 120 bytes, cleaned of control and direction characters, at most one every two seconds (three at once), at most three on screen. Live only: never stored, never in the chat history or a notification. TalkBack reads the partner's lines politely, at most every two seconds; reduce motion shows them in place.
- **Overlay type 2 and Caps bit 32** (PROTOCOL.md sections 5 and 9.2): the first feature on the minor-2 extension. A phone with an older Nook keeps reactions and is never sent a line; a line from a partner that did not announce the bit turns the overlay off for that session.
- **The partner's camera bubble** during a video call over a film: a round, draggable bubble of the partner's video; double-tap to enlarge, swipe it off the screen to hide, bring it back from the controls. Never while the call is covered, during a Private call or in picture in picture; this phone's own camera is not shown. It is drawn inside the window, so the screenshot setting covers it like the rest of the screen.
- `NookLineField` (core:designsystem), a one-line private composer field; `CallVideo.detachLocal`/`detachRemote`, so a renderer leaving the screen never blanks the one that replaced it.

### Changed
- The session's overlay payload bound is 128 bytes (was 16), enough for the longest line.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The bubble's TextureView renderer, the keyboard flags and TalkBack announcements need a device.

## Intimacy Mode, Part 1 (2026-12-25)

### Added
- **Just us** (Intimacy Mode, ADR-109): an optional, separate space for two consenting adults, off by default and turned on in Settings, under Privacy, after a plain explanation, an adult confirmation and your fingerprint, face or screen lock.
- **Its own key and lock.** Everything in it is sealed under its own key, which opens only with a fresh fingerprint, face or screen lock. It locks again when you leave it, when Nook locks, and with Cover and the panic lock. Screenshots are always blocked inside it, and it never appears in notifications.
- **Both of you, or nothing.** Turning it on shares nothing. Invite your partner when you want; they see a quiet invitation they can ignore. Nothing inside opens until you have both joined, and either of you can stop sharing or turn it off at once, which removes what was shared from both phones. Turning it off destroys its key.
- **Pause and Stop** on every page during an activity, honoured on both phones at once. Only the person who paused resumes their pause.
- **Heat levels** (Romantic, Flirty, Sensual, Spicy): activities use the gentler of your two choices.
- **Boundaries map.** Mark ideas yes, maybe or no; your answers stay on your phone, and you both see only what you both marked yes or maybe.
- **Sparks, notes and invitations** ("Tonight", "Tomorrow night", "This weekend"), with kind answers such as "Not tonight, love you".
- **Question cards**: 48 original cards from romantic to spicy, never graphic.

### Security (re-review of this part, ADR-109 amendment)
- **Locking pauses for your partner at once.** When Cover, the timeout, the panic lock, "Lock now" or a lock held for a delivery closes Just us during an activity, your partner sees "Your partner paused" right away, instead of only when you came back. The app lock gives this last write at most 0.4 seconds before it closes storage, and locks regardless. A pause that could not be sent is tried again for about two minutes while Nook's storage is open, and again when it next opens.
- **Nothing in flight undoes a pause.** A Join or Resume still being saved as Just us locks is followed by a pause, so the activity never runs while you are away.
- **A withdrawn map stays withdrawn.** If taking your map back fails (for example, storage was busy), it is tried again while Just us is open.
- **Locking also pauses what is waiting.** An activity you proposed and your partner has not joined yet, or one only your partner paused, is paused too, so it never runs while you are away.
- **Changing an answer takes your map back.** Editing a yes, maybe or no that counts withdraws your shared map on both phones; it is shared again only when you tap "Share my map", so your partner cannot watch matches come and go while you decide.
- **Pause and Stop cannot get stuck.** Each consent write has its own 4-second limit (error E4012), so one stuck write never holds back the next Pause or Stop.
- **No unlock in the background.** If Nook goes to the background just as your fingerprint or screen lock succeeds, Just us stays locked.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The Keystore key's authentication window, the fingerprint and screen-lock prompts, the blank recents thumbnail and the screens' appearance have not been seen on a device.

## Release Readiness (2026-12-25)

### Added
- **Smaller downloads per phone** (ADR-112). Each release now has an APK for 64-bit ARM, 32-bit ARM and x86_64 next to the universal APK, all signed with the same key. The release job checks every APK's signer against the pinned certificate and that each holds only its own native libraries. Installed copies update to the APK for their phone; the universal APK stays for anyone unsure.
- **Software bill of materials.** Every build makes a CycloneDX 1.5 SBOM of the release build's libraries, with each library's checksum as pinned for dependency verification and the graph between them. Each release attaches it as `Nook-<version>-sbom.cdx.json`, checked against the dependency allowlist, and `SHA256SUMS.txt` now lists it with every APK.
- **Settings › About this copy** shows the signing certificate of the copy you are running, in the same form `apksigner` prints, and says whether it is the official release key. It says plainly that a copy that isn't Nook's could show anything there.
- **Plain app icon** (FR-SEC-5). Settings › Quick lock and discretion can show Nook on the home screen as "Corner" with a plain original icon. It opens the same app, with the same lock and screen protection. The planned "Notes" label is dropped, because it would make Nook pass for another app.
- **Install guide for your partner** (docs/INSTALL.md): which file to download, how to check `SHA256SUMS.txt`, how to check the signing fingerprint with `apksigner` or in the app, then install, pair and update.
- **Release report template** (docs/release-reports/TEMPLATE.md) for the PRD acceptance run on two real phones, with what emulator, JVM and CI runs already cover.
- The build now refuses a release build type without R8, without resource shrinking, or debuggable.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. A local unsigned split build gave the four APKs with the right native libraries (arm64 31 MB against 74 MB universal); the signed split APKs, their checks and the attached SBOM run only in the release job on `main`. How home screens react when the plain icon is switched (icon refresh, a dropped shortcut) and the About section on real phones have not been seen. The two-phone acceptance run is still to be done.

## Speed and Smoothness (2026-12-25)

### Added
- **A baseline profile ships with the app** (ADR-111). After it is installed (on first start), Android compiles Nook's hot paths ahead of time during its next background optimization, so later launches, scrolling and the call screen start from compiled code; the very first launches after installing still run partly interpreted. Not yet measured on a device. A starter profile covers Nook's code now; a new `:baselineprofile` module regenerates a measured one on a phone (`./gradlew :app:generateBaselineProfile`) and measures cold start and frame timing with and without it. The measurement builds install as a separate app (their own id, updater off, debug key only), and the generator places a call only when asked. No library is added to the release APK.
- **The conversation redraws only what changed.** Messages are compared by value and an unchanged message keeps its place in memory between reads, so a new message, a tick or a reaction redraws that bubble alone instead of every bubble on screen. An open photo no longer reloads when another message changes.
- **Blurred previews are decoded once**, also while a photo or video is still arriving, and kept in a small memory-only cache while the conversation is open (never on disk, dropped when Nook locks). A message that is deleted or disappears takes its preview out of that cache at once.
- **Coming back to the conversation shows it straight away**: no blank flash, the scroll position is kept, and messages you had scrolled away from are not marked read by the return.
- **The call timer turns over exactly on the second**, and only the timer pill redraws. The call screen's state now counts as stable for Compose, so its parts skip redrawing when nothing they show changed.
- **The player's controls redraw only the time row** while a film plays, instead of the whole player four times a second, and the controls' fade redraws nothing.
- **Faster start.** Four background engines (sealed letters, the shared sky, daily questions, games) are created just after start-up on a background thread instead of before the first frame. The lock, the secure window and the screenshot and discreet choices are still set up first. Start-up reports "fully drawn" when the lock screen or the first messages are on screen.
- **Developer tools, debug builds only:** StrictMode reports main-thread disk and network access, JankStats logs frame counts (never content), and `-Pnook.composeReports` writes the Compose compiler's stability report. ENGINEERING_STANDARDS.md has a new UI and start-up performance section.

### Not verified
- Checked in JVM tests and build-time reports only; not on emulators or real phones. The baseline profile has not been generated or measured on a device yet, and no start-up or frame-time number is claimed.

## Date Planner and Our Story (2026-12-25)

### Added
- **Plans in Our space** (ADR-110): two tabs, Dates and Our story, with a verified partner. Both ride the shared collections engine inside the chat ratchet (types 0x0204 and 0x0205); no new Caps bit or chat type.
- **Dates.** Seven kinds (movie night, cook together, dinner, sleep call, workout, study, just talk), the time shown in both time zones side by side (the partner's only while they share their local time), weekly recurrence and a reminder.
- **Accept or suggest another time.** A suggestion is one register write. Accepting starts a new round, so an acceptance made at the same time as a new suggestion wins on both phones.
- **Find a time.** The next hour in the coming week when both of you are usually awake, from the sleep hours you both share. Without them the button is off and says what is missing. Computed on the phone; nothing is sent.
- **Reminders on each phone.** Local alarms (inexact from Android 12, no exact-alarm permission). They follow every edit made on either phone and are armed again after a reboot from a wrapped list of times only. The notification says "A date is coming up" and nothing else.
- **Starting a due date** offers the matching action: a sleep or private call for a sleep call, Watch together for movie night, a call for the others.
- **Our story.** A shared timeline of moments with a day, a note and a vault photo by reference only (the photo is never copied, and view-once, protected or timed media cannot be chosen). Newest first, 30 at a time.
- **Suggested moments.** "Our first message", "Our first call" and "100 hours on calls", from the times on this phone since you paired. They are offered, never added, and only when known exactly (the call log keeps 200 calls).
- Bounds: 500 dates and 1,000 moments present, both phones' together as this phone sees them; titles of 60 characters, notes of 280.

### Security
- A weekly date carries the saver's time zone only while they share "Local time and time zone"; a one-off date never does. A JVM test checks every payload on the wire.
- New storage queries read times and blurred thumbnails only, and skip view-once, sender-protected, disappearing and deleted messages. The reminder mirror uses its own Keystore key and label.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The alarm, the boot receiver, the notification and the screens have not been seen on a device, and there is no Compose UI test.

## Live Location, Part 1 (2026-12-25)

### Added
- **Share your location live** (ADR-106, M9E). For 15 minutes, 1 hour, 4 hours, 8 hours, 24 hours, until midnight, or a custom length, never more than 24 hours. Extend it, change how precise it is, or stop it with one tap at any time.
- **Choose how precise.** Exact; Approximate, a point within about 600 m that stays the same while you stay in one area (your partner can see when you move into another area, a little after you do); or City only, within about 16 km.
- **Share once and ask.** Send a single snapshot, or ask for your partner's location. They choose how long and how precisely, or decline. "Never accept location requests" and "Pause location features" are on the Location screen; "Pause all sharing" pauses location too.
- **Always visible.** While you share, a notification says who sees your location and when it ends, with Stop. Discreet mode shortens it to "Location sharing is on" but never hides it. Both phones show a banner while any share runs, and Our space shows a location card.
- **Seeing your partner.** A radar shows how far away and in which direction (when you turn on "Use my position for distance", which never leaves your phone), how precise and how fresh the position is, and says when their location went quiet. There are no maps and no map downloads; "Open in another maps app" is there if you want it, after a warning.
- **Ends on time on both phones.** Each phone ends the share at its end time by itself, and your partner's phone then deletes the position and the short trail it kept in memory. A share survives Nook being closed by the system until its end. Chat shows when sharing started and ended, never where.
- Location is read through Android's own location service only, slower when you are still or your battery is below 15 percent (and both phones show that), and only while the notification shows. Nook never asks for location all the time. Updates travel only while both phones are connected (Caps bit 31, the location channel); nothing is kept on a server, and a relay, if your connection uses one, passes on only encrypted bytes.

### Fixed (security re-review, before release)
- **Nothing restarts by itself.** If Android closes Nook while you share, sharing does not come back on its own: Nook shows "Your location sharing was interrupted. Resume sharing?" with Resume and Stop, and nothing is shared until you tap Resume. If you force-stop Nook, sharing simply ends.
- **A stop holds even if saving fails.** If Nook cannot save that you stopped, it erases what it had saved instead, so an older record can never bring a share back.
- **Precision that is the same every time.** Approximate now puts a place in the same area whatever route led there, with area edges in places only your two phones' pairing decides, and shows a change of area a little after you cross it. It is within about 600 m; City only within about 16 km. Approximate and City send at one steady pace whether you are still or moving.
- **Stops get through.** A stop is sent again each time your phones connect until the share would have ended, and your partner stopping it also ends a share that was interrupted.
- Share once stops looking for your position as soon as you leave the Location screen.

### Fixed (security review, before release)
- **A stop is final.** A share you stopped while Nook was locked could come back after Android closed Nook. Stopping now records it, even while Nook is locked, before anything else, and a share is only resumed if that record says it is still running.
- **No sharing without the notification.** Sharing now checks every second, and before every update, that its notification is really on screen. It does not start, and it stops and tells you why, if notifications or the location channel are turned off for Nook. If you swipe the notification away (Android 14 and later), it comes back at once, and nothing is sent until it does.
- **Ends on time even in deep sleep.** Both phones check the end time against a clock that keeps running while the phone sleeps, so nothing is sent after the end and an ended share cannot be extended back to life.
- **Stops get through.** A stop that could not be sent is retried, keeps across Nook being closed, and goes out at the next connection; "Stop seeing" works the same way and the share is not shown again.
- A share that resumes after Android closed Nook while it was locked no longer goes quiet on your partner's phone, a moved clock does not lengthen a share that resumes, and the share sheet says that your partner sees when your battery is low.

### Not verified
- Checked in JVM tests only; not on emulators or real phones.

## More Room for Feature Bits (2026-12-25)

### Changed
- **Protocol minor 2** (ADR-107). Caps can now carry 64 feature bits: bits 32 to 63 ride a trailing u32 that is sent only to a partner whose Nook also speaks minor 2, so later features can be switched on per session without running out of bits. Nothing changes for people. For a pair where one phone has an older Nook (minor 1), what is checked is: the control channel in a two-phone session test with one phone modelled as minor 1, and that every message this build sends on any channel passes an older phone's strict checks (the chat, transfer, signaling and pairing formats are unchanged since v0.41.0). Such a phone treats every frame from this build as from a newer version and therefore checks it less strictly; this is stated in ADR-107 and shown not to be relied on.
- The Caps encoder masks bits it may not send instead of clamping them, so it can never announce features by accident.
- A partner on the same minor must send Caps in exactly the long form; the short form from it is refused, so one value has one encoding.
- The session manager refuses a protocol minor above this build's (or below zero) when it is built, not when a handshake starts.

### Added
- Tests: Caps golden bytes for both forms and for a minor-1 Caps, refusals of wrong lengths and trailing bytes, a 64-bit round-trip property, fuzzing, and a two-phone session test (a minor-1 partner never receives the long form; a minor-2 pair exchanges bits 32 and up); every chat, chat-frame, transfer, control, signaling and pairing type this build sends, with every flag, decoded strictly as from a minor-1 sender; the session manager's minor check.

### Not verified
- Checked in JVM tests only; not on emulators or real phones, and not against an installed older build or frames recorded from one (the older build is modelled in tests, and only partly: its handshake, Caps and control codec are minor 1, its other channels are this build's code).

## Pinned and Starred Messages (2026-12-25)

### Added
- **Pinned messages** (ADR-108, COUPLE_FEATURES.md D5). Pin a message from its options and it shows in a slim bar under the chat header on both phones, with "1 of 3" and one line of it; tap to jump to the message, tap again for the next pin, or open the list of all pins. Up to 20 pins; past that Nook asks you to unpin one first. Only the message's identifier (which includes the time it was written) and the time it was pinned travel to your partner's phone, never its words or media. A protected, view-once or disappearing message shows only "Pinned message". A message deleted for both is unpinned on both phones. Pinning adds a quiet line, "You pinned a message", without the message.
- **Starred messages** (ADR-108). Star a message from its options and find it again under "Starred messages" in the chat's menu, newest first, tap to jump. Stars stay on this phone and your partner is not told. Up to 1,000 stars. Protected, view-once and disappearing messages cannot be starred.
- Pins work with a partner on an older Nook too: theirs simply waits until they update, and nothing else stops syncing.
- Database schema 10 adds the starred messages table.

### Security review fixes
- **Only messages of your current pairing can be pinned or starred.** A message kept from an earlier pairing or brought back from an archive offers neither, and is refused if asked, so its identifier and the time inside it never reach your partner. A pin from your partner naming a message this phone does not hold in this pairing is ignored: it shows nothing and adds no line until the message arrives.
- **"[Partner] pinned a message" lines are bounded:** only for messages this phone holds, each pin once, and at most three an hour, so pinning and unpinning over and over cannot fill the chat.
- **Pinning a message that is already pinned adds no "You pinned a message" line.**
- **A pinned disappearing message is unpinned even if Nook was locked or closed when it disappeared:** the phone notes it when the message goes and unpins it at the next chance.
- **Stars end with the pairing:** removing your partner deletes every star, and the Starred page never lists an earlier partner's message under your current partner's name.
- A pin removed and made again is not announced again while this phone remembers it (the docs said otherwise).
- **Re-review fixes:** a pin is checked against your current pairing in the same step that saves it, so removing your partner at that moment can never leave it waiting for the next one; nothing shared is saved while no partner is verified; pins of messages this phone does not have no longer count toward its 20 (they only show once their message arrives); during a restore, pin changes wait and an unpin noted for a disappeared message is done once the restore finishes.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The instrumented migration test for schema 10 and the instrumented database checks of the pairing filter and the star deletion were not run.

## Restore of Shared Collections, Scope and Delay (2026-12-25)

### Added
- **Shared lists, plans, countdowns and letters come with a restore** (ADR-103). Both phones need this version (capability bit 29). After the messages, the helping phone sends every shared collection in acknowledged pages, with each item's author turned round. Shared features then sync again on both phones. Before, they stayed held for good after a restore. Sealed letters stay sealed until their time. An interrupted restore resumes where it stopped, and a page that comes twice changes nothing. With an older partner, nothing changes.
- **The hold ends only when both phones finish.** It is released after the Done handshake. Cancelling, a failure, or a choice without collections keeps the shared hold on both phones, so nothing is lost.
- **What to give** (HISTORY_AND_RESTORE.md step 5). On the helping phone, "Change what to give" offers Everything (the default), Chat only, or a choice of dates, photos and files, stickers, and shared lists and plans. It can be changed until the restore starts sending, and is fixed before anything goes. The new phone is told what it receives, and a resumed restore keeps the choice.
- **A wait before giving a restore** (FR-HIST-6). In Settings, under Partner: No wait (the default), 1, 4 or 24 hours. The helping phone shows "Restore for your partner's new phone starts at 21:40" with "Cancel restore", on its banner and as a notification that names no content. The start time is stored, so closing Nook or changing the setting never moves it.

### Security (review of this part, ADR-103 amendment)
- The scope is fixed before the first message goes; a later change is refused instead of being shown while the old scope still went.
- "Cancel restore" pressed while Nook is locked is kept: nothing but Cancel is sent, the notification says "Cancelling the restore", and the restore ends at the next unlock. The notification's button works after a process death too.
- The wait is counted in real time: moving the clock forward or rebooting does not shorten it, and a shorter wait in Settings counts only after the current one has passed.
- A stored choice that cannot be read gives Chat only (never everything) and the longest wait.
- While a phone holds shared collections after a restore, it refuses shared writes instead of keeping changes that would never sync.
- The restore importer refuses collection and item types this phone does not register; the chosen dates are local days; Plan and MediaPlan count only what the scope gives.
- **Call log:** Nook keeps no shared call history (only each phone's own connection diagnostics), so there is nothing to restore. The restore banner now says the call log is not restored.

### Security (re-review of this part, ADR-103 amendment B)
- Turning off Local time or Sleep hours while a restore holds shared state now withdraws your Two Skies share at once, and the new phone never receives the old one. Other shared changes still wait until the restore ends; a changed sky share is withdrawn until then and shared again after.
- The helping phone ends its hold only when the new phone says it ended its own, so the two never get out of step.
- The restore's first message no longer counts messages you chose not to give.
- A restore that could not start because Nook was locked starts shortly after, or at the next unlock, instead of waiting for the next connection.
- Changing what to give after the restore started sending says it was not applied, and the option disappears as soon as sending starts.
- Restored photos and files are served only within what you chose to give, and nothing is served while a cancel waits for Nook to unlock.
- The restore wait notification held back by hidden notifications or a Private call now appears once they end.

### Security (third review of this part, ADR-103 amendment C)
- While a restore holds shared state, only the helping phone can withdraw, and only its own Two Skies share. A shared list item, a set member or a register the partner also wrote can no longer be removed then, even if this phone wrote its value last.
- A new phone whose restore could not take everything, or was cancelled, also drops the Two Skies shares it received, so a share withdrawn on the helping phone after it was sent does not stay there. If Nook was locked at the cancel, this happens after the unlock.
- Withdrawing a sky share during a restore now reports whether the old share is still shared.
- After a restore that ended with shared state still held, the helping phone can still withdraw its Two Skies share, so a later restore never gives the withdrawn share to the next new phone.
- A restore whose answer could not be read because Nook was locked answers again after the unlock instead of never; an Ack wait that keeps meeting a locked Nook stops after ten tries and resumes at the unlock; a restore session whose partner changed ends.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The scope dialog, the delay row and the notification have not been seen on a device.

## Buddy Backup (2026-12-25)

### Added
- **Backup on your partner's phone** (ADR-104, M6B). An opt-in encrypted backup of your settings and your private sticker library, kept on your partner's phone. Off by default; turning it on asks you to confirm it's you, then shows a recovery code once that you type back to confirm. Nook never stores the code. There is no passphrase option: your partner's phone keeps the copy, and a chosen phrase is easier for the person who knows you best to guess.
- **Your partner's phone cannot open it.** It keeps the backup as locked data in its own vault, sees only its size, and can delete it; you are told when it does. A new backup replaces the old one only after it has arrived whole and its hash matches.
- **Bringing it back.** After pairing again, you type your recovery code on the new phone to ask for the backup; your partner's phone sends it only for the right code, so a backup it gives back after a re-pairing reaches no one else. The new phone checks the whole file before changing anything, then adds what is missing without replacing anything newer. A wrong code changes nothing. If the code is lost, the backup cannot be opened or brought back by anyone.
- **Security re-review fixes.** Removing your partner also stops a backup that is still arriving, and a blob that finishes after the pairing ended is thrown away; a half-received backup has the same 90-day limit as a whole one; your new partner cannot delete a backup kept from an earlier pairing; a rolled-back verification deletes the buddy state it should; moving or merging stickers out of a pack updates the backup too; a removal noticed while Nook was locked is handled at the next unlock; a damaged chunk from your partner ends that transfer instead of retrying it forever; a buddy message that does not decode ends the session; Nook's own copies of transfer keys and return tokens are zeroed after use (copies inside the encryption library are not).
- **Third review fixes.** A connection that comes up while your partner is being removed sends and takes no backup; asking for a backup back forgets the code's key when your partner's phone says it has nothing or deleted it; giving a backup back now says plainly that it goes to whoever enters the recovery code.
- Limits: at most 64 MB, updated at most once a day and only when it changed, never during a call, only with a partner whose Nook knows buddy backup (Caps bit 30, chat type 16). Vault photos and videos are not included.

### Not verified
- Checked in JVM tests only; not on emulators or real phones.

## Watch Together: Resume and Your Own Subtitles (2026-12-25)

### Added
- **Pick up where you left off** (ADR-105). When you invite your partner to a film you stopped partway through, Nook asks "Resume from 42:10" or "Start over" before the invitation goes, and both phones start at that place after the countdown. A position is offered only from a minute in and not in the last three minutes. Each phone keeps the last 50 films in its own encrypted storage (and in archives you export), named by a keyed code instead of the film's name, with no film length.
- **Forget watch positions** (ADR-105). Settings, Privacy, Watch together: forgets every remembered position and the key that named them.
- **Your own subtitle file** (ADR-105). In Audio and subtitles, "Add a subtitle file" opens the file picker for an SRT or WebVTT file on this phone. Its subtitles show over the film instead of the film's own, with a delay you can move from −5 to +5 seconds in tenths of a second. The file is read once, up to 2 MB, and kept in memory for this film only. It is never sent to your partner and never saved by Nook.

### Fixed (security review, before release)
- No film length is stored next to a remembered position, so a row cannot be matched to a film by its length.
- "Forget watch positions" is no longer undone by a film still playing.
- The resume question closes when it is out of date (your partner invited first, the connection dropped, Nook left the screen or a panic lock ran).
- The Keystore key's name states the lock policy it really has on Android 8.
- A subtitle file that cannot be read, or a file app that never answers, ends with a message instead of leaving "Add a subtitle file" disabled.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. Not yet seen on a device: the resume and subtitle screens, the file picker with real file apps, the Keystore key that names remembered films, and a resumed start on two phones.

## Games (2026-12-25)

### Added
- **Play** (ADR-099, FUN_ACTIVITIES.md): a Play row in Our space opens a page to start a game, see your games with whose turn it is, and play. Games travel only between your two phones, over the same encrypted link as your messages, and work while apart: moves arrive at the next connection.
- **Tic-tac-toe:** take turns on a 3 × 3 board with large cells; three in a row wins. "Play again" starts a rematch where the other person begins; if you both press it at once you land in the same game.
- **Would you rather:** five cards from a bundled deck of 60 original questions; you both pick in secret and see each other's picks only once both have picked (commit-reveal, as for the daily question), with "Same pick" when you agree.
- **Game engine** in core:games: a registry of games, each a pure rule function; both phones replay the same moves to the same state whatever order they arrive in, each move names the state its author saw so a mismatch is caught, and a phone that missed a move catches up on its own.
- "End game" ends a game for both of you. Up to 8 unfinished games at a time; older finished games are tidied away.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The Play page and boards have no Compose UI test and have not been seen on a device.

## Discreet Mode and Lock Fixes (2026-12-25)

### Fixed
- **Turning on discreet mode no longer leaves a stray notice** (ADR-102). A call, a delivery or "Ring when Nook is closed" each puts its own notification into the neutral "New activity" form, and only while it is still running. A service that stopped at that moment no longer leaves behind an ongoing notice that never goes away.
- **The closed-Nook ring keeps its notice under discreet mode** (ADR-102). Turning on discreet mode while a call rings changes the ring's notice to "New activity" in place, with Silence still there and no second alert. Before, the notice disappeared while the ringtone kept playing.
- **Locking hides content a moment earlier** (ADR-102). Content stops showing before the lock screen appears, so a screen recording noticed as protected screens close is no longer reported to your partner. This also holds for a panic while Nook is still opening.
- **A ring left behind is cleared** (ADR-102). If Nook was closed by Android during a ring, the ring's notice is removed when "Ring when Nook is closed" starts again. Turning on discreet mode in the last moments of a ring, or after its notice went away, now ends the ringtone.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. Not yet seen on a device: how the notifications change when discreet mode turns on, whether Android shows the ring's full-screen screen again when it changes in place, and the moment a service stops.

## Media Bubbles (2026-12-25)

### Added
- **Photo and video bubbles** (ADR-100): rounded pictures sized to their shape before they arrive, still blurred until you tap them. The time and ticks sit in the corner of a picture with no caption. A download arrow with the size ("2.4 MB") shows on something your partner sent; a progress ring with a cancel in its centre shows while it moves; a play button and the length mark a video; a failed item says why under the picture. A view-once item always shows as a plain square.
- **File rows:** an icon you can tap to download or cancel, the file name on one line, and its size.
- **Try again** on an item that stopped because your phone was full.
- **Attach sheet:** Camera, Gallery, Voice note, Sticker, File and Sealed letter as large round choices above the message field. Back closes it.
- Progress updates at most ten times a second per bubble, so long transfers stay smooth.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. Albums (photos sent together shown as a grid) are not built: messages are not grouped in the data. Stopping a download declines it, because transfers cannot be paused per item.

## Capture Shield (2026-12-25)

### Added
- **Screenshot and screen-recording notices** (ADR-101, FR-MEDIA-11). On Android 14 and newer, a screenshot of a Nook screen you allowed to be captured shows a short "Screenshot noticed" banner, leaves a line in your chat ("You took a screenshot of Nook"), and your partner's chat shows "Your partner's phone noticed a screenshot of Nook" once your phones connect. Android 15 and newer does the same for a screen recording that shows Nook. Protected screens (view-once, protected media, Intimacy Mode, Private call, secrets, or everything when you turn screenshots off) are already left out of captures, so nothing is reported for them. Best effort, and the app says so: Android does not report every capture, never another camera, and nothing at all below Android 14 (Settings says so on such phones).
- The notice rides the chat's end-to-end encryption, only to a partner whose Nook understands it, delivered like a message. It is rate limited (three at once, then one a minute), at most one of each kind waits while you are apart, and a burst arriving at your partner's phone shows as one line.
- **Hold to view** (ADR-101, FR-MEDIA-12). A view-once or protected photo or video opens covered: press and hold to see it, and letting go closes it (a view-once item is then gone, as before). With TalkBack on, "Show for 10 seconds" shows it without holding. The screen stays protected from capture throughout. The vault viewer does the same for protected photos and videos.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. Android's screenshot and recording callbacks, the banner, the hold gesture and the TalkBack alternative have not been seen on a device, and the manual acceptance test (INTIMATE_MEDIA_PROTECTION.md section 7, test 11) and the security review of this change are still owed.

## Panic Lock and Discreet Mode (2026-12-25)

### Added
- **Panic lock** (ADR-098, FR-SEC-6): press and hold the Lock tab on the edge of any screen, shake the phone (when "Shake to lock" is on), or tap the "Lock Nook" tile in Quick Settings. Nook covers a running call's camera and microphone first, pauses a film, drops decrypted stickers and previews from memory, locks, and goes to the background. Locking ends a call that is running, as any lock does. Doing it twice, or while already locked, changes nothing.
- **Shake to lock** (off by default) and **Discreet mode** (off by default) in Settings, under "Quick lock and discretion".
- **Discreet mode** (FR-SEC-5): every Nook notification says only "New activity", with nothing on the lock screen, and Nook's preview in recent apps stays hidden (on Android 12 and older this also blocks screenshots of Nook while it is on). The launcher name and icon do not change.
- The "Lock Nook" Quick Settings tile is labelled just "Lock" in discreet mode.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The tile, the shake on a real accelerometer, moving Nook to the background and how the notifications look have not been seen on a device.

## Picture-in-Picture (2026-12-25)

### Added
- **Picture in picture** (ADR-097, FR-CALL-5, M10): going Home during a video call or while a film plays together shrinks Nook to a small window showing only your partner's video or the film. The window offers Mute (or Unmute) and Hang up during a call, and Play or Pause for the film; the sound carries on. Expanding the window brings the full screen back.
- **Never in the small window:** a Private call, Cover, view-once or protected photos and videos, Intimacy Mode and other protected screens, a Sleep call, or a locked Nook. The window counts as leaving Nook for the app lock: the lock delay starts when it opens, and when the lock engages the window closes and Nook asks for the unlock next time. With screenshots turned off the window keeps the secure flag.
- With the default lock delay (Immediately) the window never opens, since leaving Nook locks it at once; it becomes available once a longer lock delay can be chosen in Settings.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The window itself, its actions, its ratio and source hint, closing on lock, and the secure flag in the window have not been seen on a device. No lock delay other than Immediately can be chosen in the app yet, so the window cannot be reached on a phone today.

## Private and Sleep Calls (2026-12-25)

### Added
- **Call modes** (ADR-096, COUPLE_FEATURES.md section F): "More ways to call" under Our space's Call button, or a long press on a call button in the conversation header, offers Voice call, Video call, Private video call, Sleep call and Movie night. The one-tap Voice and Video buttons work as before.
- **Private video call:** no screenshots or screen recording on this phone for the whole call, whatever your screenshot setting, and no new Nook message or letter notifications while it runs (what arrives waits in Nook); the call's own notification says only "Call in progress", as for every call. A Private choice is kept even when the call is slow to start. A small "Private" chip shows on the call screen, and "Make private" turns an ordinary call private until it ends. Your partner's phone follows its own settings unless they choose Private too. Live reactions still work.
- **Sleep call:** voice only, a near-black, very dim screen with a dim clock that stays on like any call's and turns off against your cheek on the earpiece (leaving Nook or locking your phone ends the call, as with any call), Cover one tap away, large Mute and End buttons, and a timer that ends the call in 30 minutes, 1 hour, 2 hours or in the morning (7:00). It uses the Quiet Voice audio profile, or Data Saver with low data on; your own profile comes back afterwards.
- **Movie night** in the same list opens Watch together.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The dimming, the proximity screen-off (and that it does not stop the activity, which would lock Nook and end the call), the timer's end in Doze, the notification quiet and the screens themselves have not been seen on a device. The security review's findings (screen kept on in Sleep, notifications hidden in Private, a Private choice never downgraded, Cover on the Sleep screen) are addressed in code and JVM tests.

## Daily Question (2026-12-25)

### Added
- **Daily question** (ADR-095, COUPLE_FEATURES.md E1): a card in Our space asks you both the same question each day, from a bundled deck of 90 original questions (fun, deep, memories, future, values, long distance).
  - Both phones pick the same question for the same date without talking: the order comes from your pairing, and every question comes once every 90 days, never two days running.
  - Answer whenever suits you. Your partner sees your answer only once they have answered too. Until then their phone holds only a fingerprint (a commitment) of it, not even its length.
  - When you have both answered, the answers are exchanged and checked against those fingerprints. Tap "Both answered — tap to reveal" to see them side by side. An answer that does not match what was first sent shows as "Could not verify" and is never displayed.
  - A day is your phone's local date. You can still answer yesterday's question, so partners in different time zones always share a window to answer the same date.
  - Earlier days stay in a short history for 60 days, then leave both phones.
- **Commit-reveal, seeded orders and the deck schema** in core:games, ready for later games (FR-FUN-2, FR-FUN-3).

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The card has no Compose UI test, and the security review of this change is still owed.

## Shared Lists (2026-12-25)

### Added
- **Shared lists** (ADR-094, FR-LD-9, COUPLE_FEATURES.md D1): from Our space, keep lists together: packing for a visit, groceries, date ideas, films to watch. Either of you can add, change, check, reorder and remove items, also while apart; changes reach the other phone the next time you are both online, inside the same end-to-end encrypted chat session.
  - If one of you renames an item while the other checks it off, both changes are kept. If you both change the same thing, the later change is kept.
  - Deleting a list deletes it from both phones, with everything in it.
  - Start from a template (Packing for a visit, Groceries, Date ideas, Films to watch). Templates are part of Nook and nothing is downloaded.
  - Reordering works with Move up and Move down in each item's menu, with a long press, or as TalkBack actions; no dragging needed.
  - Up to 32 lists and 500 items per list (2,000 in all). If the other phone sends more, both phones show the same first ones.
- The plain text field of the design system can now act on the keyboard's Done key.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The screens have no Compose UI test yet. The security review of this change is still owed.

## Check-ins (2026-12-25)

### Added
- **Check-ins** (ADR-093, COUPLE_FEATURES.md B3): in Our space, "Check in" lets you tell your partner Arrived safely, Home, Going to bed, Awake or Leaving now, with an optional one-line note. Your partner sees a small card with the note and the time. It is sent only when you tap, with no location attached.
- **Call me when free** (ADR-093, COUPLE_FEATURES.md H3): ask your partner to call when they are free. They see a card with a Call button. The request ends on both phones when a call connects, when you take it back, or after 12 hours.
- Both travel inside the same end-to-end encrypted chat session as pulses and "Can you talk?". They wait on your phone until you are both online, and they are never shown in a notification beyond the neutral "New message". A partner whose Nook is too old to receive them is never sent them: they wait, and Our space says so, until their Nook is updated.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The panel, the call from the card and the notice have not been seen on a device. The security review of this change is still owed.

## Two Skies (2026-12-25)

### Added
- **Two Skies** (ADR-092, FR-LD-1) in Our space: your sky and your partner's side by side, each with its local time, the weekday and the time difference ("5 h 30 min ahead"). The sky's colours follow each place's local hour, with the sun by day and a crescent and stars by night. Nothing is fetched from the internet. If your partner does not share their time zone, their half says so calmly.
- **Good time to talk** (FR-LD-2): set your usual sleep hours, and if your partner shares theirs, Nook shows the next time in the coming day when you are both usually awake ("Good time to talk: 7:00 – 9:30 pm your time"). Daylight-saving changes and nights that cross midnight are handled.
- **Sharing controls** (FR-LD-13) in Settings, "Sharing with your partner":
  - "Local time and time zone" and "Sleep hours", both off by default. Sleep hours are only ever sent together with your local time.
  - Turning either off takes it off your partner's phone the next time your phones are connected.
  - "Pause all sharing" stops everything at once, online presence and typing included, and keeps your choices for when you turn it off.
- Countdowns now follow "Local time and time zone": with it off, or sharing paused, a countdown never carries your time zone.

### Not verified
- Checked in JVM tests only; not on emulators or real phones.

## Sealed Deliveries (2026-12-25)

### Added
- **Sealed letters** (ADR-089, COUPLE_FEATURES.md C1): from Our space, write a letter and choose when it opens.
  - By default the time is in your partner's time zone ("23:59 their time"), without either phone ever sending its zone. Switch it off to choose one exact moment for both of you.
  - The letter goes to their phone the next time you are both online, inside the same end-to-end encrypted chat session, and is kept in their encrypted database.
  - Until its time it shows only as a sealed envelope with a countdown. Then a quiet "Something for you" notification appears, with no words, name or count, and the envelope opens with a short animation (none with reduce motion).
  - You can take a letter back before its time. It goes from your phone at once and from theirs the next time you are both online, so if its time comes on their phone first they may read it, and Nook says so. After its time you can still delete it from both phones, and Nook says they may already have read it. Your partner can delete it after opening it.
  - Text only for now. Photo, voice and sticker letters, "Open when…" letters and anniversary surprises come later.
- **Clock checks** for sealed letters: setting the phone's clock back keeps letters sealed, with a calm note, until the time looks right. Moving it forward opens nothing early while the phone stays on, however long it stays moved: letters open by the time actually passed until the clock is set right. A clock moved forward before a restart is not detected. This is a gentle lock, not a safe: the receiving phone holds the letter.
- **Reveal alarm** that comes back after a reboot. It is exact below Android 12; from Android 12 it may come a few minutes late, and opening Nook always checks at once. No new permission. The upcoming opening times it needs while Nook is locked are kept encrypted under their own Keystore key, never in the clear.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. The reboot path, the alarm timing in Doze, the notification and the animation have not been seen on a device. The security review of this change is still owed.

## Shared Countdowns (2026-12-25)

### Added
- **Shared countdowns and special dates** (ADR-088, FR-LD-4, FR-LD-5): count down to a moment (a flight, a call), an all-day date, or a yearly date such as a birthday or anniversary, with the years counted if you like. Either of you can add, change or delete one, also while apart; the change reaches the other phone at your next connection, and if you both change the same one, the later change is kept.
- **The next countdown in Our space:** a ring with the days left, the title and the date. Tap it to see and edit all of them. The ring's animation follows reduce motion.
- **Your time zone stays yours:** a countdown shows your partner your local time only if you turn on "Show my time zone" for it. It is off by default.
- Daylight-saving changes and different time zones are handled: a moment is the same instant on both phones; an all-day date begins at midnight wherever each of you is; February 29 falls on February 28 in other years.
- Under the hood, features now register their shared collection types themselves (a Hilt set), so more shared features can follow.

### Not verified
- Checked in JVM tests only; not on emulators or real phones.

## Voice Notes (2026-12-25)

### Added
- **Hold the microphone to record a voice note, and let go to send it** (ADR-091). Slide left to cancel, or slide up to keep recording hands-free and send when you are ready. A pulsing red dot and a timer show while you record; with reduced motion the dot stays still. A tap that is too short to be a note shows a short hint instead of sending.
- **Voice notes play right in the conversation:** a play button, a waveform that fills as it plays (tap or drag it to jump), the time, and a 1x / 1.5x / 2x speed chip. Only one note plays at a time. Playback pauses when you leave the chat, lock or cover Nook, or a call starts.
- **Waveforms are worked out on each phone** from the encrypted copy in the vault, as it is read. Nothing extra is sent, no unencrypted file is written, and only the small bar shapes are kept in memory, until Nook locks.

### Not verified
- Checked in JVM tests only (waveform maths, the one-player rules, speed cycling, the hold-to-record gestures). Not tried on emulators or real phones, and not with TalkBack on a device.

## Thinking of You (2026-12-25)

### Added
- **A heart in Our space** (ADR-087): tap it to tell your partner you are thinking of them, or hold it to pick a heartbeat, kiss, knock or hug. Their phone plays a soft haptic and the heart beats once if Nook is open; otherwise they find a card when you next connect. Many taps while you are apart arrive as one card ("3 times").
- **"Can you talk?"** with one tap; your partner answers Now, In 10 minutes, Later tonight or Can't today, and the answer shows as a small card. It shows "Free to talk" only if they share their presence.
- Everything travels inside the chat's end-to-end ratchet, waits until it is stored on your partner's phone, and is rate limited both ways, so a flood stays one calm card.

### Not verified
- Checked in JVM tests only; not on emulators or real phones.
- Not yet delivered to a closed Nook: pulses and questions wait until both phones are online.

## Live Reactions (2026-12-25)

### Added
- **Send a reaction during a call or a film** (ADR-090): tap the smile button to open a tray of six reactions (heart, kiss, laugh, fire, tear, blush). Tap one to send it, or press and hold to send a few in a row. It floats up on both phones, yours in your colour and your partner's in theirs, and your phone gives a light tick when your partner's arrives.
- **Calm by design:** at most twelve reactions show at once, sending is gently limited, and a flood from the other phone is cut short without slowing the call.
- **Accessible:** every reaction is labelled for TalkBack, your partner's reactions are read out politely (at most every two seconds), and with reduce motion on they fade in place instead of rising.
- **Live only:** reactions are never saved, never appear in the chat history and never show in a notification.

### Not verified
- Checked in JVM tests only; not on emulators or real phones. Frame time during a flood and TalkBack announcements have not been measured on a device.

## Photo Viewer (2026-12-25)

### Changed
- **Photos open full screen on black**, with a close button at the top (ADR-085).
- **Pinch or double tap to zoom** (up to 5x), and drag to look around while zoomed; in the chat and in the vault.
- **Swipe down to close** a photo or video at normal size. A view-once item is still erased the moment it closes, however it closes.

### Not verified
- Checked on emulators only. Not tried on real phones.

## Call Screen (2026-12-25)

### Changed
- **Video calls are more immersive** (ADR-085): over your partner's video the controls fade after four quiet seconds, and a tap brings them back. Cover never hides, so it is always one tap away. Nothing hides while TalkBack is on, while covered, or without video.
- **Your own preview snaps to a corner** when you let go of it, and can no longer be dragged off the screen.

### Not verified
- Checked on emulators only. Not tried on real phones or with TalkBack on a device.

## Message Menu (2026-12-25)

### Changed
- **The message menu is a tidy card** (ADR-085): the six quick reactions sit in a pill row on top (your current reaction is highlighted, and tapping it again removes it), every action has an icon, and delete is shown in the warning colour.

### Not verified
- Checked on emulators only (end-to-end chat, attachments and stickers: 61/61; screenshot). Not tried on real phones.

## Chat List Polish (2026-12-25)

### Changed
- **While you scroll, the day floats at the top** of the conversation, so you always know when the messages on screen were sent (ADR-085).
- **Reactions show as a small pill under the bubble**, not inside the time line.
- **Tap a reply's quote to see the original:** the conversation scrolls to it (when it is loaded) and lights it up for a moment.
- **Bubbles fit the screen:** at most 78 percent of its width, still capped at 320 dp.

### Not verified
- Checked on emulators only (end-to-end chat, attachments, stickers and restore: 84/84; screenshots). Not tried on real phones.

## Design System v2 (2026-12-25)

### Changed
- **A more polished, messenger-style look** (ADR-085):
  - Menus, dialogs, switches and progress indicators now use Nook's colours and type instead of the default greys.
  - Settings has a top bar and grouped rows, and every row is at least 56 dp tall.
  - The conversation has a faint doodle wallpaper, drawn on the phone with no image file and nothing downloaded.
  - The conversation header shows your partner's initial and a "here now" dot.
  - Notices appear as pills, and an empty conversation shows a headline.
  - The jump-to-newest button now carries a badge.
- **The film player** shows a level meter while you swipe for volume or brightness. Double taps to skip add up ("+10 s", "+20 s"). The scrubber is easier to grab.
- **The "Ring when Nook is closed" offer** is now a compact banner, with the full explanation behind Details. It hides while the keyboard is open, so new messages stay visible while you type.

### Security
- Unchanged:
  - Secure-window rules, screen-capture protection and neutral notifications are exactly as before.
  - No new dependency, and nothing reads message content.

### Not verified
- Not reviewed by a designer on real phones: checked only by the contrast test, the emulator end-to-end accessibility checks (chat, attachments, stickers and watch: 76/76) and emulator screenshots.

## Short Messages Reach a Closed Nook (2026-12-25)

### Added
- **Read short messages even after your partner's Nook has closed** (ADR-086). Two switches, both off by default:
  - the receiver turns on Settings, Connection, "Receive short messages while Nook is closed" (shown while "Ring when Nook is closed" is on);
  - the sender turns on Settings, Sharing, "Send short messages to a closed Nook" (shown while "Tell your partner when you write" is on).

  Short text messages then arrive while Nook is closed, show the usual "New message" notification, and are in the conversation as soon as you open Nook.
- Until you next open Nook, those messages wait on your phone sealed: Nook's background part can add to them but cannot read them back, and they can be opened only while the phone is unlocked. Photos, videos, files, voice notes, stickers, long, disappearing and protected messages never come this way and arrive when both phones next connect, as before.
- Editing or deleting a message stops its early copy if it has not left yet; a message deleted for both never reappears from an early copy.
- If something your partner wrote could not come early (a photo, for example), the conversation says that more arrives when both phones are online.
- Receiving needs Android 9 or later: older versions cannot lock the kept messages' key while the phone is locked, so the switch is not offered there.

### Changed
- Your partner's phone still delivers every message normally the next time you connect, and it shows "Delivered" only then. That delivery is the message: if an early copy ever differs, it is corrected.

### Security note
- With both switches on, up to 64 short messages may wait outside the encrypted chat database until you next open Nook: they skip Nook's app lock, not the phone's lock. Not yet measured on real phones. Needs human review.

## Reliability — Photos and Videos Arrive Even When You Switch Apps (2026-12-25)

### Fixed
- **Leaving Nook no longer cuts off a photo or video on its way** (ADR-084). Before, switching to another app locked Nook at once and stopped any transfer part-way until you both opened Nook again. Now Nook's screen still locks as you chose, but it finishes what is on its way, for up to two minutes, with a quiet "Finishing a delivery" notification. It stops as soon as nothing is left, when the transfer stops moving for 10 seconds, or when you lock the phone before Android has let it start. Only something actually moving counts: a photo your partner has not opened yet does not keep anything open. A call still ends when Nook's screen locks. With nothing in flight, nothing changes.
- **A transfer that stalls is tried again in the same session**, after rests of 10, 20, 40 and 80 seconds, from the first missing piece, instead of waiting for the next time you both open Nook.

### Security note
- For up to two minutes after Nook's screen locks, while a delivery is still moving, its storage keys stay in memory behind the lock screen; the chat window, shared lists and sticker images are dropped from memory at once, and the notification shows for as long as it lasts. Lock now, the panic lock and a wipe still close everything at once. Not yet measured on real phones: Android may end the delivery sooner, and a Nook that Android freezes can keep the keys longer, as with any timed lock delay. Needs human review.


## Calls Ring and Messages Alert While Nook Is Closed (2026-12-25)

### Added
- **Calls ring the phone** (ADR-083). An incoming call plays your ringtone and vibrates, following the phone's silent, vibrate and Do Not Disturb settings. A Silence button on the call notification quiets this phone while the call keeps waiting.
- **A notification when your partner writes while Nook is closed.** When your partner sends something while your phones are apart, your phone shows a plain "New message" notification, without a name, text or count. Open Nook to read it.
- **Ringing and alerts survive a restart.** With "Ring when Nook is closed" on, the connection that listens for calls comes back after a reboot, an app update, or Android closing it, where Android allows.
- **A one-time card in the conversation** offers to turn this on and says what it costs: battery, an encrypted connection to public brokers that see your network address and timing, and a receiving key that stays readable while Nook is locked.

### Not yet
- The notification does not bring the message itself: it arrives when both phones next have Nook open together.
- Ringing and alerts were checked on emulators only; behaviour under phone makers' battery managers needs real phones.

## M6B — Encrypted Backup and Archive (2026-12-25)

### Added
- **Save your history to one file** (FR-HIST-8, ADR-082). Settings, Backup and archive saves your messages, reactions, photos, videos, voice notes, files, the stickers you sent or received, and watch progress to a file you choose, locked with a passphrase of at least 12 characters. Use it if both phones could ever be lost.
- **Bring it back** on any phone with the passphrase. The whole file is checked first and nothing changes until you confirm; nothing already on the phone is replaced, and running it twice adds nothing twice. What comes back appears under Earlier history, apart from your current chat, and its photos and files in the Vault.
- **What an archive does not keep** is listed on the same screen (FR-HIST-10).

### Fixed
- **Choosing where to save or open an archive no longer locks Nook** behind the system's file screen.
- **The lock screen could get stuck** with Unlock greyed out when the system's PIN prompt was interrupted. Nook now notices when it comes back and lets you try again; a late answer from the interrupted prompt opens nothing.

### Security and privacy
- The passphrase is stretched with Argon2id (64 MiB, 3 passes, 4 lanes, RFC 9106's second recommended setting) and the file is encrypted and authenticated end to end, header included; a wrong passphrase and a damaged file look the same. A file asking for weaker or excessive settings is refused before any work.
- Saving needs your device credential or fingerprint. The file never holds keys, the chat's ratchet, pairing state, settings, view-once or disappearing messages, deleted messages, a previous partner's messages, or Intimacy Mode. Imported messages are never sent to anyone, and your partner's own archive cannot be imported as yours.
- An archive is as strong as its passphrase: a guessable one can be guessed offline by anyone who has the file.

### Not yet
- The sticker library and packs, shared lists and plans, the call log and settings are not in the archive yet; scheduled saving to a folder is not built. Times on real phones are not measured.


## Call quality — Video Calls Start at Their Quality on Wi-Fi (2026-12-24)

### Changed
- **Video calls on Wi-Fi open at the quality they will settle at** (ADR-078, CALL_QUALITY.md section 5), instead of starting blurred and sharpening over several seconds. On mobile data the call starts cautiously as before, and the connection's own congestion control still lowers the rate within moments if the network carries less.

### Not yet measured
- How much sooner calls look sharp has not been measured on real phones; the emulators cannot show it. Two-emulator calls were checked only for harm (they connect, stay encrypted, survive a very slow link and camera flips).
- Choosing the encoder's behaviour by camera (keep detail for faces, keep motion for the back camera) was built, reviewed and withdrawn: the library's settings did not do what was intended, and it needs measurement on real phones first.

## M8 — Watch Together, Stream Mode (2026-12-24)

### Added
- **Watch a film only one of you has** (FR-WATCH-2, ADR-076). Pick a video, then choose "Stream from my phone". Your partner taps Watch on the invitation, and the film plays on both phones in step, with the same controls as before. Nothing is saved on your partner's phone: the part of the film being watched is held in memory and wiped when you stop.
- **Seeking works like a local file.** Your partner's phone asks for exactly the parts it needs, the part being watched first, and drops what a seek made unnecessary.
- **Gentle on the call.** While a call runs, the film is sent no faster than it needs, your call video drops to a lighter quality step, and your voices keep their full share.
- **Honest about slow links.** If the connection is slower than the film needs, your partner sees a note that it may pause to load, and that playing your own copies avoids it.
- **Leaves room for everything else** (ADR-080). Without a call, the film is still sent only as fast as the connection carries it without queuing, so the watch controls and the connection's own checks never wait behind it. On a very slow connection the film waits rather than the session dropping.
- **Rides out short outages** (ADR-081). If the connection drops for a moment and recovers, the film plays on and the phones line up again; the session no longer ends while the connection is being restored. A slow or unsteady phone is followed closely instead of drifting seconds apart.

### Security and privacy
- The film travels end to end encrypted on its own channel of your session, only when both phones support Stream mode. Nothing of it is written to your partner's storage.
- A sender that breaks the rules (a part out of place, a refusal that cannot be true) ends the watch session. A file that changes on the sending phone stops the stream.
- A partner that falls silent still ends the session: within 3 minutes on one connection and 8 minutes across reconnects, however the connection behaves, so repeated outages cannot keep a film (or its in-memory parts) alive. Hardened after security and protocol reviews and re-reviews.

### Not yet measured
- Pacing, outage handling and the in-sync indicator were tested on two emulators only (their connection carries about 1 Mbit/s). On freshly booted emulators everything passed and "Both in sync" showed throughout; on emulators slowed by long uptime, the film's one-way queuing biased the clock estimate (about 350 ms), so the indicator showed only part of the time, though both phones stopped on the same second. Real phones and networks still need measuring.

## M7 — Watch Together, Sync Mode (2026-12-24)

### Added
- **Watch a film together** (FR-WATCH-1, ADR-075). Choose "Watch together" in the conversation's menu and pick a video on your phone. Your partner gets an invitation in the conversation with its name, length and size, and picks their own copy of the same file. Nook checks that both copies are the same file, then counts down 3, 2, 1 and starts on both phones at once. No video is sent: each phone plays its own copy.
- **Either of you controls both.** Play, pause, skip, seek and speed happen on both phones. If both of you act at the same moment, both phones settle on the same choice.
- **Stays in step.** The phones align their clocks over the encrypted connection, and the follower speeds up or slows down by a few percent to stay within tens of milliseconds, seeking only when it is far off. If one phone stalls, both pause and start again together. If the connection drops, the film pauses and waits.
- **A full player with familiar controls.** Tap to show or hide the controls. Double-tap the left or right side to skip 10 seconds. Drag sideways to seek, with a time preview. Drag up or down on the left for brightness and on the right for volume. A lock ignores touches until you unlock it. Fit, fill or stretch the picture, change the speed, and choose the audio track and subtitles for yourself. The scrubber shows your partner's playhead as a small dot, and "Both in sync" tells you when you are together.
- **With a call.** A running call becomes a small pill over the film, with Mute and End one tap away.

### Security and privacy
- Your partner sees only the file's name, size and length, and a fingerprint that proves the copies match. Nothing else about the file leaves your phone.
- The player reads only the file you picked: Nook asks for no storage permission, stops using the access when you stop watching, and its player cannot open network addresses. The player's diagnostics reporting to the system's media metrics service is turned off.
- Hardened after security and protocol reviews: an invitation alone cannot keep a session up or start playback, every waiting step times out, lost messages and stalls are repaired without undoing a newer command, watching pauses on both phones when Nook leaves the screen, and the screen stays on only while the film plays. Watch messages are padded to one size.
- Watch messages ride the call's or chat's encrypted session, and are only exchanged when both phones support them.

## UI redesign, part 1 — Conversation Home, Bubbles and Call Controls (2026-12-24)

### Changed
- **The conversation is home** (ADR-074). With a verified partner, Nook opens straight on your conversation. The header shows the two of you, your partner's presence or "Typing…", voice and video call buttons, and a menu with Our space, Shared photos and files, Settings and the media and disappearing choices.
- **Our space** (the former room) is one tap away: tap your partner's name. It holds the call panel, any restore banner, Shared photos and files and Settings. Until the safety words are confirmed, it stays the home screen, with the "Not verified yet" banner on top.
- **Bubbles that read like a messenger.** Your messages are tinted in your colour, your partner's in the raised surface, and messages from one person within two minutes group together. Each bubble carries its time and, on yours, the delivery ticks: a clock while waiting, one tick once sent, two once delivered, two in your shared colour once read. Days are separated by a date pill. Replies show the quoted message with a coloured bar.
- **Swipe a message right to reply**, with a light haptic tick. TalkBack offers Reply as an action too.
- **Jump to the newest message**: a round button appears when you scroll up, with the count of unread messages.
- **A cleaner composer.** Attach on the left, a rounded field with the sticker button inside, and the microphone on the right, which becomes Send as soon as you type. Replying or editing shows what you are answering, with a close button. The per-message screenshot choice appears as a small chip while you write.
- **Call controls are round icon buttons** on a translucent bar: speaker, camera, flip, microphone, and a larger red End. Low data, Quality and Cover sit as chips above them.
- An original line icon set, drawn in code for Nook. Every icon button has a TalkBack label and a 48 dp target.

### Security
- Nothing about protection changed. Protected messages are never quoted in the reply strip. Secure-window rules, Cover and Lock, and notification rules work as before.

## M6B part 2b — Restore of Photos, Files and Stickers (2026-12-24)

### Added
- **Photos, videos, voice notes, files and stickers come back too** (HISTORY_AND_RESTORE.md section 3, ADR-073). When both phones have this version (capability bit 21), the restore also brings these messages to the new phone. Each one shows where it belongs in the chat, with its blurred preview.
- **You choose when they download.** Nothing is fetched until you tap "Restore" on an item, or "Restore photos and files" on the banner and then confirm. The banner shows how many there are and how much space they need. They come from your partner's phone over the encrypted connection, newest first. Anything new goes first, even mid-download, and nothing restored moves while either phone is in a call.
- **One key per item.** Each restored file is fetched under a key made for that file alone, from a secret that only your partner's phone keeps, sealed in its vault. Every file is checked against its hash before it is kept.
- **Your partner's phone stays in control.** It shows "Your partner's new phone can fetch your photos and files" with a "Stop" button. It shares them for at most 14 days, and never changes its own copies. Sharing ends when your phone has everything, when either of you cancels, or when you unpair. "Stop" stops a file mid-download too. Once it ends, it never starts again for that restore.
- **Nothing lost to a locked phone.** If your partner's phone is locked when your phone asks for a file, it simply asks again later. Cancelling a restore drops the keys of every file not yet downloaded and removes partial downloads.
- A sticker already in your library is restored at once, with nothing to download.
- **Stickers** arrive in your library as offers, sensitive ones still sensitive and capture-protected.

### Known limitations
- A file your partner's phone never downloaded, or deleted, cannot be restored. It shows "Not on your partner's phone any more".
- Files you have not chosen within 14 days are given up. Ask your partner for a new restore to try again.
- Reactions, shared lists, sealed items and the call log are still not restored.
- Both phones need this version. With an older partner phone only text messages are restored, as before.
- The 14-day sharing window and the "restore all" choice are product decisions that need owner and security sign-off (ADR-073).

## M6B part 2a — Partner-Assisted Restore of Messages (2026-12-24)

### Added
- **Help your partner restore** (HISTORY_AND_RESTORE.md section 3, ADR-072). If your partner lost their phone or reinstalled Nook, you can give their new phone your chat history:
  1. On your phone, open Settings, "Help your partner restore". Confirm it is you with your fingerprint, face or screen lock. Your phone then shows a one-time restore code, valid for 30 minutes.
  2. Your partner enters the code on the new phone ("I have an invitation"). The new phone must not be paired with anyone.
  3. You both compare the safety words, ideally on a live video call.
  Nothing moves before the words match. Until then, the old phone stays paired and working. A restore code never works as a pairing code, and a pairing code never works as a restore code.
- **The identity swap.** One minute after the words match, your phone blocks the old phone for good and pairs the new one in its place. The chat history, the time you paired, your shared lists and your vault stay. The chat keeps a permanent line: "Safety code changed: your partner restored their history".
- **The transfer.** Text messages go to the new phone newest first, inside the chat's post-quantum ratchet, in acknowledged pages (capability bit 20). The phones show progress on both sides and offer "Cancel restore". An interrupted restore resumes where it stopped, and nothing is imported twice. Messages are turned around for the new phone: what you received becomes theirs to have sent. Read marks are carried over conservatively.
- **Safety around the swap.**
  - A restore code relabelled as a pairing code in transit, or the reverse, fails before any safety words.
  - The lost phone cannot join its own restore code.
  - When the swap happens, any call, chat session and listening keyed to the lost phone end, and the call mailbox is crypto-shredded.
- **Delete for both on restored messages.** Delete for both, edits and reactions work on restored messages in both directions.

### Known limitations
- Only text messages are restored for now. Photos, videos, voice notes, files, stickers, reactions, shared lists, sealed items and the call log are not; they come in the next parts. The new phone says so.
- View-once, disappearing and deleted messages are never restored.
- Shared lists stop syncing between the two phones after a restore, on both phones, until shared restore exists. Nothing in them is lost.
- There is no scope choice and no security delay yet.
- Restoring needs the helping phone to still be paired with the lost phone. After an unpairing, that history cannot be restored to a new pairing.
- Restored messages older than the restore are not covered by the history checks on the new phone.
- Once you confirm the safety words, the swap happens when the minute is up; you cannot back out during that minute.
- A restore pauses while you are on a call and goes on when the call ends.
- Messages exchanged with the lost phone while the safety words were compared are not restored.
- Tested on emulators only, not on two physical phones.

## M6B part 1 — History Mirror Checks (2026-12-24)

### Added
- **History checks on every connection** (HISTORY_AND_RESTORE.md section 2, ADR-071). Both phones compare compact digests of the chat since they paired. When nothing differs, that is one small message. When something differs, the phones narrow it down to the day and repair it:
  - a message of yours that your partner's phone lost is sent again (a photo or video only while its encrypted file is still on your phone);
  - a message your partner holds, but whose receipt never reached you, is marked Delivered.
  A phone never sends its partner's messages back and never brings a deleted message back. A message you deleted on your phone counts as held, so it is never sent to you again. View-once and disappearing messages, and messages from an earlier pairing, are never compared.
- History checks ride inside the chat's post-quantum ratchet, and only with a partner whose app speaks them (capability bit 19). They carry message identifiers and digests, never content.

### Known limitations
- A lost message is sent again only after it is found missing in two sessions running.
- A deletion that never reached your partner is not repaired by a check.
- A message that only one phone ever held and then lost cannot be repaired by a check. Partner-assisted restore, buddy backup and encrypted export are the next parts of M6B.
- A day with more than 6,400 messages is not compared message by message.
- Checks on a large history are measured in JVM tests only, not on a physical phone.

## M6A — Stickers and Sticker Packs (2026-12-23)

### Added
- **Stickers in chat** (STICKERS.md, ADR-070). A sticker is a WebP image or animation, at most 512 by 512, 300 KB static or 1.5 MB animated, identified by the SHA-256 of its bytes. It shows without a bubble and arrives without a tap. "Pause incoming media" still holds it.
- **Hash first.** A phone that already holds a sticker answers at once and not one byte of it is sent again. The bytes that do arrive must be a WebP whose own description matches the offer, or they are shredded and refused.
- **Making stickers** (FR-STK-1 to 3, 12). The editor offers shapes (free, square, circle, rounded, heart, star), move and scale, eraser, restore, lasso cut-out, a white or coloured outline, text in three bundled fonts, doodles, and bounded undo and redo. GIFs become animated stickers with trim, speed, frame rate, loop, reverse and boomerang, plus a live size estimate. It starts from a chat photo or GIF ("Make sticker" on long press or on the send screen), from the vault viewer, or from the tray's Create (photo or GIF, words, or a drawing). Conversion is one frame at a time in memory and never writes a plaintext file.
- **The tray** (FR-STK-5). Recent, Favorites, every pack, and a local tag search. Animated stickers play within a budget (12 in the tray, 6 in chat), and not at all with reduce motion on.
- **Packs** (FR-STK-4, 6). Save to a pack, or create one when saving, with the last pack chosen for you and duplicates reported. Rename, set a cover, lock, duplicate, merge, move up and down, move or copy several stickers at once, and delete a pack with ten seconds to undo.
- **Six starter packs** (FR-STK-10): Hearts and Kisses, Cuddles, Good Morning and Good Night, Miss You, Typographic Love Notes and Together Apart. That is 92 original drawings, 30 of them animated, drawn on the phone the first time the tray opens. They are read-only; their stickers can be copied into your own packs.
- **Sensitive stickers and locked packs** (FR-STK-9). You can mark a sticker sensitive when you make it, and a sticker your partner sent with screenshot protection arrives sensitive. A sensitive sticker is blurred until tapped, never in Recent, sent with screenshot protection, and confirmed before it goes into an unlocked pack. Protected, view-once and disappearing photos cannot become stickers at all, since a sticker would keep a copy. Locked packs stay out of the tray, search and Recent until a biometric check, and lock again when you leave the app.
- **Compact composer buttons.** Attach and Sticker are sized to their labels, so the message field keeps its width.

### Fixed
- The chat now follows a new message when you are at the newest one, and always after you send; before, a new message could arrive just below the screen.
- **Nothing outside the vault.** Each sticker file is encrypted under its own key in the vault, with no disk cache. Sticker files are crypto-shredded once no pack, favourite or message uses them.

### Known limitations
- Video clips cannot become stickers yet (FR-STK-11), and pack sharing, collaborative packs, background removal, sticker reactions and the storage manager are not built (P1).
- Android 8 shows the first frame of an animated sticker only.
- Packs and stickers are reordered with Move up and Move down, not by dragging.
- The 10 MB, 300-frame GIF acceptance run and animation smoothness have not been measured on a physical phone.

## M6 — Attachments and Vault (2026-12-23)

### Added
- **Photos, videos, voice notes and files in chat** (ADR-068).
  - The offer travels inside the chat ratchet with a tiny blurred thumbnail, and nothing is fetched until the partner taps Download, unless they turned on automatic downloads. "Pause downloads" stops all fetching.
  - The file moves over the transfer channel in 16,000-byte chunks, each sealed with XChaCha20-Poly1305 under a per-file key that rides inside the ratchet. The receiver pulls, so a dropped connection resumes from the first chunk it does not hold, and the whole file is checked against its hash before it enters the vault.
  - Sending needs a verified partner, and the send screen says who it is encrypted for (FR-MEDIA-5).
- **Nook's own camera and voice recorder** (FR-MEDIA-1). Photos stay in memory until they are encrypted into the vault; videos and voice notes are recorded into the private temporary folder and shredded once stored. The system camera app is never used and nothing is written to the gallery.
- **Metadata stripping** (FR-MEDIA-2). JPEG, PNG, WebP and GIF lose location, device and time tags without re-compression, and MP4 and MOV containers lose theirs without re-encoding. HEIF, AVIF and rotated JPEGs are re-encoded, and other files are sent as files with a warning.
- **View-once and disappearing messages** (FR-MEDIA-7). A view-once item is used up the moment it opens, and its file is crypto-shredded on both phones when the viewer goes, however it goes; anything a lock or a crash left behind is shredded at the next unlock. Disappearing messages follow the chat's timer (Off, 1 hour, 1 day, 1 week), and a sweeper wakes at the earliest deadline.
- **Sender-chosen screenshot protection** (FR-MEDIA-19). It is always on for view-once. The receiving phone shows the item only in a secure window, and the send screen says that another camera can still photograph the screen.
- **The vault** (UX_SPEC.md 3.7, ADR-069).
  - Photos, videos, voice notes and files are listed by kind and by sent or received, always blurred until opened. Opening an item needs an authentication within the last 5 minutes.
  - Delete crypto-shreds an item on this phone, one at a time or by long-press selection.
  - Export is off by default and needs a warning, device authentication and the system "save as" screen. Photos, videos and voice notes are stripped again on the way out, and refused if their format is unknown.
- **Cover and lock now** (FR-MEDIA-16). A small Lock tab sits on the edge of every unlocked screen, viewers and the camera included; two taps cover a running call's camera and microphone and lock Nook.
- **Received files at rest.** While a download is unfinished, its key is kept sealed under the vault key, so the database key alone cannot open what has arrived (ADR-069 point 9).
- **Transfers recover by themselves.** A stalled download asks again after 30 seconds, a lost "done" is repeated on later connections, and pausing incoming media also stops a download that is running.
- **Gallery originals** (FR-MEDIA-9). A first-use notice explains that gallery photos may already be in cloud backup and offers Nook's camera instead. After sending a gallery or file item, Nook offers to delete the original through Android's own confirmation.
- **A once-only notice before the first media send** (INTIMATE_MEDIA_PROTECTION.md section 6): what is protected, what is not, and the two habits that matter most.

### Known limitations
- The 500 MB transfer with a forced disconnect was not run; the resume is tested with a 1.6 MB file in JVM tests and a photo between two emulators.
- Disappearing timers count from when a message was written (sender) or arrived (receiver), not from when it was read, so an unread message can disappear unseen.
- A download the partner never answers keeps asking for a short while, then waits for the next connection. Declining while offline is not sent to the partner.
- Videos with any track other than video and sound (GoPro, some iPhone and action-camera files), fragmented MP4 files and files that point to media elsewhere cannot be sent. The coded video and audio streams themselves are not examined.
- Deleting the gallery original depends on the Android version and device, and needs checking on real phones. Multi-select export is not offered.
- A received item's key is in the encrypted database in plain form from the offer's arrival until its download starts. The sender keeps its own copy in the same form until the partner confirms or cancels.
- The shake panic gesture arrives with M10. Two physical phones were not available.

### Changed
- Deleting a message now crypto-shreds its attachment on both phones; a transfer of it still running stops first.
- The chat screen's attachment state lives in its own view model.
- The temporary folder is shredded at every lock and after every unlock.
- During a call, nothing behind the call screen takes a touch or is read by TalkBack. Before this, a tap on the partner's video could open the screen behind it.

### Dependencies
- CameraX 1.7.0 (with camera-video's local MP4 muxer from Media3, full Guava and kotlinx atomicfu), allow-listed after a scan for network APIs (ADR-068). Playback uses the platform MediaPlayer; Media3 playback is not used for attachments.

## M5B — Mailbox Ratchet and Companion Link (2026-12-23)

### Added
- **Calls can ring while Nook is closed.** The Companion Link is a foreground service, off by default, under Settings → Connection → "Ring when Nook is closed". It keeps a small encrypted connection to each public broker.
  - When the partner calls, this phone shows a neutral "Incoming call" notification. It works while the phone is locked, and it disappears when the caller hangs up, the invitation ends or the ring ends in Nook. Opening Nook rings, and answering joins that call through the usual signed, verified, post-quantum handshake.
  - A call whose invitation went out waits until the invitation ends (90 s from its send, the same moment on both phones) and repeats its signaling Hello, so a partner who has to unlock and open Nook first still reaches it. Calling back during that wait connects instead of crossing.
  - A forged invitation cannot start a call without both partners answering, and cannot join one.
- **Mailbox ratchet** (ADR-067). Small asynchronous messages are sealed with one-time keys.
  - Every confirmed session seeds a new generation from its hybrid post-quantum handshake; the sender seals under the newest two, so a partner that missed the newest session still receives.
  - Day seeds come from a puncturable tree: a day's seed is erased once its chain starts, and the floor moves to yesterday by the clock. Stolen state cannot open frames it already opened, or days before yesterday by the phone's clock while the link runs (one narrow exception for a withheld second copy is in ADR-067).
  - The cipher is XChaCha20-Poly1305, with the header authenticated. The header names its generation only by a per-day tag, and topics change with every session and day.
  - Replays are refused. Skipped keys live 5 minutes; a large gap is crossed within a budget instead of locking the mailbox for the day.
  - Every frame is signed by the sender. The receiving side holds only the public key, so even its stolen keys cannot forge an invitation.
  - Forged frames change nothing and cannot spend the receiver's budget. A sustained flood can still crowd genuine frames out.
- **Two mailbox key tiers.** The sending tier's Keystore key needs an unlocked phone. The receiving tier works while the phone is locked, exists only while the link is on, and is erased when the link is turned off. Both hold only mailbox ratchet state and are crypto-shredded when the partner is removed, unverified or replaced; a session that confirmed just before unpairing cannot bring them back.
- **Mailbox wire format** (PROTOCOL.md section 17.1): fixed 377-byte signed frames, 256-byte padded messages, Hello and Cancel kinds, and a freshness window of 2 minutes.
- **Link status in Settings:** whether it runs, connected brokers, the time of the last mailbox message, whole-phone battery use per hour (measured on the phone itself), and a link to the battery settings.

### Known limitations
- The link starts when Nook is opened, not at boot. After a reboot, open Nook once.
- A closed Nook can ring only after one connection with the partner since the link was turned on, which seeds the mailbox.
- Battery cost is measured on the person's own phone. It was not measured on a real phone for this release, because emulators cannot measure it.
- Dismissing the notification does not tell the caller, whose call ends when the invitation does.
- A broker can count how many mailbox messages a day carries (the index is in the clear), and sees each phone's address.
- Frame signatures are classical Ed25519; the mailbox keys themselves come from the post-quantum session.
- On Android 8 (API 26 and 27) the sending tier's key also works while the phone is locked.
- A phone clock far off (a day or more) makes the mailbox fail until the next session.
- Pulses, check-ins, small chat and the other mailbox kinds arrive with their milestones. Chat and shared sync still need both apps open, or a call.

### Changed
- Android 14+ declares the remoteMessaging foreground service type and the full-screen intent permission, both allow-listed.
- The broker fan-out allows 8 subscriptions instead of 4, so room signaling, the mailbox and a send all fit around UTC midnight.

## M5A — Shared Collections Sync (2026-12-23)

### Added
- **Shared collections engine** (core:shared, ADR-066). Lists, countdowns, the planner, packs, the journal and games will all build on it.
  - Both phones can edit while apart. When they meet, they converge to the same state, with fixed rules: a concurrent add and remove keeps the item, and the newest value wins.
  - Changes ride inside the post-quantum chat ratchet. They are sent only to a partner whose version announces support, and stored in the encrypted database.
  - A reconnect sends only what the partner missed.
- **Ordered lists** with fractional position keys: inserting or moving an item rewrites only that item. Long runs of appends keep keys short.
- **Fail-closed sync.** The following stop that collection for the session (PEER_STATE_DIVERGED) instead of being applied:
  - a partner that skips, rewrites or invents operations;
  - a clock that jumps;
  - impossible progress numbers.
  - Malformed input ends the session with a safety notice. A flood is paced, not dropped.
- **Bounded storage.** Shared data is capped at 32 MiB, at 256 stored operations per item, and at 512 collections created by the partner. Superseded writes are compacted once the partner has them.
- **Self-healing sync.** A sync that loses messages (a new ratchet session, a locked database, a stall) starts again from fresh summaries. A one-bit answer flag stops the two phones from restarting each other in a loop.
- **Removing or replacing your partner** also erases everything shared with them, in the same step. A reset during a live session stops that session's sync at once.

### Known limitations
- No feature uses shared collections yet: lists, countdowns and the rest arrive with their milestones.
- Restoring shared state from the partner comes with the restore milestone.
- Sync needs both apps open, or a call, until the mailbox (M5B).

### Changed
- The database moves to schema version 4 (three shared tables). The migration keeps all existing data.

## M5 — Chat and Presence (2026-12-23)

### Added
- **Messages** between the two phones (FR-CHAT-1, 2, 3, 8 and 9).
  - Text with replies, emoji reactions and a typing indicator.
  - Your own messages can be edited, or deleted for both. The partner's phone removes a message if it can; this is stated as best effort.
  - Messages show Waiting, Sent, Delivered (stored on the partner's phone) and Read.
  - Long-press a message for reply, react, copy, edit and delete.
- **Post-quantum chat encryption** (ADR-064).
  - Every chat session starts with PQXDH (X25519 plus ML-KEM-1024) and runs the Signal Double Ratchet with its sparse post-quantum ratchet. This uses libsignal 0.110.0 from Signal's own repository.
  - The partner's chat identity is pinned under the pairing's verification. A change fails closed with a safety notice, and a new pairing starts clean.
  - Everything rides inside the already-encrypted Nook session.
- **Quiet sessions** (ADR-065).
  - While Nook is open on both phones, they connect without ringing so that messages flow. A call replaces the quiet session and carries chat itself.
  - Presence shows Here now, In a call, Connecting or Not in Nook.
- **Outbox.**
  - Messages written while the partner is away wait on this phone ("2 messages waiting for your partner"). They are sent when both phones are next in Nook, and again until the partner's phone confirms it stored them.
  - A repeated message is recognised and applied once.
  - Read receipts are cumulative.
- **Notifications.** They only ever say "New message", and are hidden on a secure lock screen. Settings, Privacy can turn them off. This adds the POST_NOTIFICATIONS permission, asked when chat first opens.
- **Private composer.** The keyboard is asked not to learn from what you type. The composer is never offered to autofill, and Paste is its only menu item.
- **Sender-chosen screenshot protection** for a text message. It keeps the window secure while that message, or a reply quoting it, can be on screen, and such a message cannot be copied (ADR-059).
- **Sharing with your partner** (Settings, COUPLE_FEATURES.md section 4). "Typing and read receipts" and "Online presence" each have their own explained switch. With the first off, neither is ever sent. With presence off, Nook connects only while you have the chat open.
- **Removing or replacing your partner** now also erases the chat encryption state and stops anything queued for them, in the same step. Nothing written before a pairing ever reaches the next partner.
- **Fail-closed chat.** Input that only a broken or hostile phone would send ends the session with a safety notice. This phone then stops joining quiet sessions until you reopen Nook, so the notice stays. A limit of the phone's own, or the chat channel closing during a call, ends chat without a notice, and the call goes on.
- **Audio first.** During a call, chat is paced well below the call's own data rate.
- **Tests.**
  - The chat engine runs two real ratchets end to end: 100 messages with correct states across process death and reconnects, the offline queue, lost receipts, edits, deletions and reactions, a lost session rebuilt, a new pairing, busy channels and fragmented maximum-size messages. Added after review: deleting before delivery, Read never covering an unstored message, pairing scope, poison input, authentication-failure bounds, a changed identity, sharing switches, a stall in the middle of a message and a clock stepping back.
  - Chat frames and messages have a golden byte corpus computed independently from PROTOCOL.md, and the fuzz suite covers newer-minor decoding again.
  - The ratchet has its own tests: sessions, out-of-order messages, duplicates, forward secrecy, post-compromise recovery, pinning, replay of a first message, tampering and bounds.
  - Chat wire codecs have property and fuzz tests.
  - The peer session has tests for quiet sessions: joining without ringing whichever phone announces, calls replacing them, refused media descriptions, forged and replayed chat frames, early frames, back-pressure, epochs, no join after leaving, the abort path and call commands never reaching a quiet session.
  - Added after a second review round:
    - A send the blocked session loop cannot take is Busy, never a half-sent message.
    - A send that throws still gets an answer.
    - No rejoin after a security failure.
    - A backlog meets an offerer that lost its session.
    - Chat opens part-way through a session.
  - Two-emulator end-to-end: a new chat scenario over the real brokers.
    - Both phones show each other "Here now" without ringing.
    - Messages go both ways and Read comes back.
    - No safety notice appears.
    - The message text never reaches the log.
    - The egress gate allows WebRTC's UDP from pairing on (quiet sessions), not only during calls. That includes libwebrtc's connect-only default-route probe.
  - The release run found that R8 renamed classes libsignal's native code looks up by name; core:ratchet now ships keep rules for them.
  - The 500,000-message fixture ran on the emulator; every query is within 1 to 6 ms apart from the windows (77 to 97 ms). See docs/perf/chat-paging.md.

### Changed
- Protocol minor version 1. Older builds ignore the new RoomHello signal.
- Database schema 3, with a tested migration. The message (state) index becomes (state, direction, identifier), and chat queries name their index so the planner cannot fall back to a scan.
- The app now needs core library desugaring (for libsignal), and pins an NDK only to strip native libraries.
  - CI and the release pipeline install that NDK. A release build without it now fails: the first v0.4.0 attempt packaged unstripped libraries (about 430 MB), and the release manifest refused it, so nothing was published.

### Known limitations
- Chat flows only while both phones have Nook open, or during a call. Messages written meanwhile wait on the sender's phone. Delivery while the partner's app is closed needs the Companion Link and mailbox (M5B).
- Photos, videos, voice notes, files, view-once and disappearing messages come with the vault (M6).
- The chat screen loads at most the newest 5,000 messages; older history browsing and search come with M9.
- libsignal is AGPL-3.0-only, and Signal states that its use outside Signal is unsupported (ADR-064). The owner should confirm this choice.
- Not verified on two physical phones. Chat pacing during calls is not yet measured against CALL_QUALITY.md targets.
- Pairing scope uses each phone's wall clock (messages created at or after the pairing time). A clock far off at pairing time could let edits or reactions to the previous partner's messages reach the next one; a pairing generation per message would close this.
- A future protocol minor that adds a value to an existing chat field (a new receipt kind, a new envelope kind) must check the partner's minor first: this build refuses such a value as poison.
- The 500,000-message paging fixture runs on an emulator only on request; its timings are in docs/perf/chat-paging.md.

## M4A — Call Quality (2026-12-23)

### Added
- **Adaptive call quality** (ADR-063).
  - Once a second, the call's own statistics drive the video ladder (1080p down to 180p, then voice only) and the audio bitrate within its profile.
  - Audio is budgeted before video. Quality drops after two bad seconds and rises one step after ten good ones; a step up that fails within two minutes makes the next one wait twice as long, so a borderline link settles instead of flickering.
  - Each step leaves room for the connection to prove the next one, a fresh estimate gets six seconds to ramp up before it can lower anything, and paused video is tried again when nothing better can be measured.
- **Video presets** (Best quality, Balanced, Data saver) and **voice profiles** (Standard, HD voice, High fidelity, Quiet voice, Data saver). Low data keeps video at its smallest size, as before.
- **Hardware-aware codecs.** VP9 when both phones run it in hardware, otherwise VP8. Each phone shares capability bits inside the encrypted session; the result applies from the next call. AV1 is refused like H.264: its frames did not survive end-to-end frame encryption in testing.
- **Network switching.** The calling side restarts the connection as soon as the phone changes network (Wi-Fi to mobile data) instead of waiting for the old path to time out. Restarts are paced (5 s, 10 s, 20 s ... apart) on a flapping network, a restart that cannot be sent never ends the call, and a call whose old path stays up keeps showing as connected.
- **Heat and battery.** A warm phone lowers video a step, and a hot phone keeps it at 360p. 1080p needs hardware video on both phones. A low battery offers Data saver.
- **Locks during a call.** The call holds a low-latency Wi-Fi lock and a CPU wake lock, released on every exit. This adds the WAKE_LOCK permission.
- **Quality Lab.** A panel over the call with live numbers: what is sent and received, round trip, jitter, loss each way, voice repair, freezes, encode and decode times, codecs, path and temperature. It also holds the quality choices and **Test our connection**, which judges ten seconds of the call and suggests settings. Everything stays on the phone, in memory.
- **Tests.**
  - The adaptation controller has unit tests, plus property tests over random networks (no change sooner than the holds; a steady network settles).
  - The statistics reader has a fuzz test and the connection test has its own tests.
  - Opus profile descriptions are tested.
  - Session tests cover adaptation, heat, preset and profile choices, handover restarts (unsendable, lost, make-before-break, flapping), refused settings and codec learning between calls.
  - Instrumented loopback tests on the emulator: VP9 frames decrypt only under the right key, frames stay authentic through every quality step, AV1 is never negotiated, and descriptions carry constant bitrate without silence suppression.
  - Key rules are mutation-checked.

### Changed
- Every voice profile keeps constant bitrate with silence suppression off, Data saver included. Silence gaps would show when someone speaks.
- The partner's description is held to those two rules before this phone's encoder follows it, voice must lead with Opus, and the negotiated voice codec is read back after every description: anything else ends the call closed.

### Known limitations
- The quality targets are not yet measured on real phones, and the objective audio and video metric harness is not built.
- Data saver keeps 20 ms voice packets. Stereo for High fidelity, and the voice bitrate each phone asks to receive, start from the next call.
- How fast quality climbs depends on the WebRTC library's bandwidth estimate, which these rules work around but which only two real phones can measure.
- On a network change only the calling side restarts; the answering side relies on its new addresses reaching the caller.
- When video pauses for lack of bandwidth, the partner sees the last frame until it resumes. A "video paused" indicator is planned.

## M4Q — Post-Quantum Calls (2026-12-23)

### Added
- **Hybrid post-quantum handshake** (ADR-062): every call's keys now come from X25519 and ML-KEM-768 (NIST FIPS 203) together.
  - A recording of a call can't be decrypted later unless both are broken.
  - The handshake is version 2 and never falls back to the classical-only version 1.
  - Digests of the ML-KEM key and ciphertext are signed in the transcript.
  - The partner's encapsulation key gets the FIPS 203 input check before use.
- **End-to-end encryption of every audio and video frame** (ADR-062): AES-GCM, on top of WebRTC's DTLS-SRTP.
  - Keys are per direction, derived from the hybrid handshake and fresh for every call.
  - Every cryptor is enabled before the first offer and never disabled (on hang-up the connection goes first). Until the session's keys are in, frames are encrypted under random placeholder keys nobody else has.
  - A call that cannot encrypt its media never connects. Partner packets that keep arriving and do not authenticate (15 seconds after connecting, or 5 seconds after failing) end the call as a security event, with its own notice; a partner that sends nothing does not. Media that keeps flipping between passing and failing ends it too.
  - Descriptions offering H.264 video are refused; Opus is constant bitrate in both directions; SRTP prefers AES-GCM and encrypts header extensions, so the audio level is not visible on the path.
  - Calls end after 12 hours, before frame IVs could repeat under one key.
- The call screen shows "Post-quantum encrypted" only while the partner's frames are passing authenticated decryption.
- Forbidden-API rules: the WebRTC library's key export, ratchet and shared-key calls, its logging switches, attaching tracks to existing senders, and adding tracks or transceivers anywhere but the connection's setup.
- **Tests:**
  - ML-KEM-768 against NIST's ACVP vectors (key generation, encapsulation, decapsulation with implicit rejection, and the key check);
  - the v2 key schedule against an independent Python implementation;
  - handshake tampering with the ML-KEM key and ciphertext, plus v1 refusal;
  - mirrored and fresh media keys per call, fail-closed key installation (also before Finish), the media deadlines, stale events and the 12-hour limit;
  - the frame-state monitor and the SDP rules as pure JVM tests;
  - FrameEncryptionLoopbackTest (instrumented): two real connections in one process; matching keys decrypt audio both ways and camera video renders, other keys and missing keys are never accepted or rendered, and both descriptions carry the media rules. It found a library crash for track-less senders, now avoided.
  - The new session tests are mutation-checked.

### Changed
- Phones must both run this build to call each other. An older build is told to update, rather than calling without post-quantum protection.
- Video negotiation leaves out H.264, which the library's frame encryption does not handle reliably.
- The responder's signature is checked before the ML-KEM ciphertext is decapsulated.

### Known limitations
- Media frames use AES-128-GCM, because the library derives a 128-bit key. This is NIST post-quantum category 1. AES-256 needs a replacement encryptor and is planned.
- The library build (stream-webrtc-android 1.3.10, libwebrtc M125) has upstream-fixed receiver bugs that an authenticated peer could trigger.
- Pairing is still classical, apart from its out-of-band secret.
- The library keeps the frame keys in native memory until the call is torn down, and does not zero them when freed.
- Not yet measured on physical phones; no RTP capture yet proves the frame layout and IV uniqueness on the wire.

## M4 — Peer Session and Calls (2026-12-23)

### Added
- **Peer session** (ADR-060, core:rtc PeerSessionManager):
  - a SIGMA-style signed Diffie-Hellman handshake on the control channel, bound to the signaling nonce, both DTLS fingerprints, both identities and the pairing secret;
  - mutual key confirmation (Ready), with media gated until it completes;
  - a 12-byte framed XChaCha20-Poly1305 channel layer with per-channel, per-direction keys and replay protection;
  - known-answer vectors frozen in tests and reproduced by an independent script (tools/vectors/session_m4.py).
- **Session state machine**:
  - consent by Hello on both phones;
  - glare resolved by fingerprint order, with one symmetric 30-second timestamp rule on both phones, a bounded Offer re-send, and a return to the phone's own call when an adopted call is withdrawn;
  - a sealed Ping/Pong probe for a new Hello during a call;
  - ICE restart with exponential back-off and jitter, where one outage counts once;
  - bounded queues everywhere and typed failures with security notices;
  - secrets zeroed first on teardown, and the identity keys zeroed as soon as the session is established.
- **Calls** (ADR-061, feature:call):
  - a Call button and an incoming-call card in the room;
  - a full-screen call with Mute, Camera, Flip, Speaker, Low data, Cover and End;
  - the call duration and a Direct/Relayed indicator;
  - a draggable self-view.
- **Call service**: a foreground service (microphone, plus camera when permitted) with a neutral, low-importance notification hidden on the lock screen. Its only action is End call.
- **Settings → Connection**:
  - an optional TURN server, TLS (`turns:`) only, stored only in the encrypted database and written atomically;
  - relay-only mode, which fails a call rather than going direct when the relay can't be used;
  - diagnostics: brokers, signaling counters and the last calls, without addresses.
- **Network**:
  - public STUN servers (Cloudflare, Google, Nextcloud) are on the egress allowlist;
  - TURN joins only when the person saves one;
  - no TCP host candidates, so a call never opens a listening socket;
  - native WebRTC logging is off.
- **Tests**: 66 core:rtc tests (51 session tests, including two-peer, glare in every reviewed interleaving, replay, tamper, oversize, stale ICE generations, overflow, close mid-call and a throwing port; mutation-checked for the review fixes) and 11 feature:call tests (call notices, connection settings and the room listening policy). The E2E runner gains a `call` scenario, and its egress gate allows UDP only inside the call window.

### Changed
- The room no longer says that calls arrive in a later build. It shows the call panel and says honestly that calls work while both phones have Nook open.
- Permissions: RECORD_AUDIO and CAMERA (asked at the first call, never at install), MODIFY_AUDIO_SETTINGS, and the foreground-service permissions, each allow-listed with a reason.
- APKs carry only the arm64-v8a, armeabi-v7a and x86_64 native libraries.
- Every call starts with the camera off; mute, camera and Cover choices carry over to the next call.
- Locking Nook ends an active call (its keys are zeroed with everything else).
- Call video surfaces are marked secure.

### Known limitations
- A phone whose app is closed does not ring. That needs the Companion Link (a later milestone).
- Calls between two physical phones on different networks (NAT types, a real TURN relay, a network switch during a call) still need manual verification.
- The full list is in PROTOCOL.md section 3 and ADR-060.

## Open source, releases and in-app updates (2026-12-21)

From now on, each release's notes are on GitHub Releases, generated from merged pull request titles. This file keeps the milestone history.

### Added
- **Open-source repository** (ADR-056): PN-Projects/Nook_android, licensed under AGPL-3.0-or-later, with an end-user README, docs/RELEASING.md for maintainers, SECURITY.md, CONTRIBUTING.md, code owners, issue and pull request templates, and Dependabot.
- **Versioning** (ADR-056):
  - version.properties holds the major line (0 while pre-1.0); every merge to `main` publishes the next patch, or minor with `semver:minor`.
  - The version code is 10000·major + 100·minor + patch.
  - tools/versioning/version.py implements the policy, the Version guard and its self-tests.
- **CI**: PR title, Version guard and Verify (which runs every module's unit tests). These are the required checks of the "Protect main" ruleset. CI is kept lean: no emulator jobs, one Gradle run per pull request, monthly grouped Dependabot updates. Instrumented and two-emulator tests run locally. The root `unitTest` task runs only the JVM tests.
- **Release pipeline**:
  - a clean-room signed build that refuses to run unsigned;
  - apksigner and aapt2 checks;
  - publishes `Nook-<v>-universal.apk`, `nook-update.txt` and `SHA256SUMS.txt` as the latest release;
  - a manual major-release workflow;
  - immutable `v*` tags;
  - local scripts to create the key (DPAPI-protected) and upload the signing secrets.
- **In-app updates** (ADR-057, core:update), in official builds only:
  - at most one manifest check a day, after a one-time notice, with a switch in Settings and "Check now";
  - HTTPS to three exact GitHub release hosts, with every redirect hop checked and authorised by EgressPolicy (new purpose `Update`);
  - overall deadlines and a free-space check;
  - the APK is verified by size, SHA-256, package, version and signer before install;
  - a signer mismatch is shown as a security event;
  - the system installer asks the person to confirm;
  - the update card stays inside the secure window, after unlock.
- **Release signing** (ADR-056):
  - the key is held only in the `release` environment (main only) and an offline backup;
  - CI runs `verify` and Gradle signs the APK in one job (ADR-058), then checks the signer against the pin;
  - the certificate fingerprint is published with each release and in SECURITY.md;
  - local builds use a separate local key.
- **Error codes**: PLATFORM_UPDATE_CHECK_FAILED (9004), _NO_APK (9005), _VERIFICATION_FAILED (9006), _SIGNER_MISMATCH (9007) and _INSTALL_FAILED (9008).

### Changed
- **Egress allowlist**: `github.com` and `githubusercontent.com` were added, for the updater only. The HTTP-client ban now exempts only core/update's HttpsFetcher.
- **Permission allowlist**: REQUEST_INSTALL_PACKAGES was added.
- **Versions** are no longer set in gradle.properties. Local builds are `0.0.0-local`.
- **.gitattributes** keeps LF in the repository.

### Verification
- 50 unit tests in core:update:
  - the manifest parser, with property tests and a mutation fuzz target;
  - the redirect and host policy;
  - APK verification;
  - the fetcher's network path against scripted connections (redirects, egress, statuses, resume, deadlines, free space);
  - the state machine, including the first-run notice.
- Self-tests of version.py (9) and make_manifest.py (4).

## M3 — Pairing and Verification (2026-12-21)

### Added
- **Invitations** (ADR-044, PROTOCOL.md section 2.5): a 112-byte checksummed invitation and its `NOOK1:` text form (180 base32 characters). Parsing is lenient about surrounding text and strict about the code. Invitations expire after 30 minutes, work once, and are refused when minted too far ahead, made by this phone, or from a blocked identity.
- **Pairing handshake** (ADR-043, PROTOCOL.md section 2.8.1): the invitee commits before it reveals; transcripts TH1 and TH2; a handshake secret from ephemeral and static X25519 plus the pairing secret; Ed25519 signatures; key confirmations; verified tokens; the relationship secret.
- **Safety words:** four words from an original, bundled 256-word list (32 bits), the same on both phones.
- **Mutual verification:** a phone is Verified only when its person tapped "It matches" and the partner's verified token arrived.
- **Retransmission and timeouts:** capped back-off with jitter, a 60-second linger, a 30-minute verification window, and reply rate limits.
- **Pairing state survives the app lock:** one wrapped row in the encrypted database, resumed after unlock, including the linger (ADR-047).
- **Trust and gating** (ADR-045):
  - exactly one partner;
  - PartnerTrust: an Unverified partner gets text chat only, behind the amber banner;
  - identity-change warning, with "Replace partner";
  - "Remove" and "Remove and block" in Settings;
  - at most 16 blocked identities and 16 used invitations.
- **Hardening after review** (ADR-047):
  - join commits atomically, after every check, and stops an earlier pairing only after the commit;
  - aborts carry a proof bound to the sender's role and the reason, over TH2, or TH1 for an inviter still waiting for the PairConfirm;
  - a proven abort during the linger rolls the verification back, so both phones agree;
  - invitation-holder noise is dropped and counted: forged counters, a flooded replay guard, messages the partner's role never sends, and a second PairInit. 8 events end the pairing with an interference notice;
  - the verified token is sent only after the completion is stored;
  - a time-aged duplicate guard whose floor comes from the local clock, and counters that must match their timestamps;
  - a failed discard is retried before anything resumes;
  - aborts are repeated three times, including on cancel and lock;
  - Ed25519 point validation, refusing the 8 small-order points;
  - "Replace partner" no longer blocks the old identity;
  - a newer minor version's unknown types are ignored.
- **UI** (UX_SPEC.md section 3.2, ADR-046):
  - Onboarding: private, identity and lock steps.
  - Pairing screens: invite (QR and text, Share, Copy), join (paste or import an image), compare, verified, failed.
  - Room placeholder with the unverified banner, and Settings.
  - Design-system buttons, the unverified banner, a secure confirm dialog, and SensitiveClipboard (marked sensitive, cleared after 60 seconds and when pairing ends).
  - The app root routes between onboarding, pairing, room and settings.
- **QR:** ZXing core encode and bounded decode (header size check, subsampling, single-flight, 5-second timeout). No camera permission: live scanning is deferred (ADR-046).
- **Storage:** database version 2 adds pairing_session, revoked_identity and used_invitation, with a migration from version 1 (DATA_MODEL.md).
- **Vectors:** tools/vectors/pairing_m3.py independently reproduces TH2, both verified tokens, both abort proofs, the relationship secret, the safety words and the invitation text.
- **Build:** core:signaling ships R8 consumer rules for the MQTT client's optional dependencies; navigation-compose is aligned to 2.10.2.

### Fixed
- The saved pairing-state decoder read the role byte once per candidate role, so an invitee's comparison could not resume after a lock. Found by the linger-resume test; a regression test covers it.

### Security and protocol reviews
- **First M3 security and protocol reviews:** their findings are fixed and recorded in ADR-047:
  - an invitation holder could end an honest comparison with a forged abort;
  - join changed state before every check had passed;
  - the verified token could be sent before the completion was stored;
  - the linger was lost on lock;
  - a high counter could poison the replay window;
  - remove-only was missing, so the two-generals residue could not be recovered without blocking;
  - local faults showed a security warning;
  - assorted documentation drift.
- **Re-reviews (security and protocol): FAIL, on one High.** Holding the invitation, 33 forged far-future counters raised the replay floor above the honest sender, which silently cut one direction and could leave one phone Verified alone. Medium findings and fixes:
  - abort proofs were not bound to the reason (now bound);
  - an inviter's proof-less abort was a "forgery" to a comparing invitee (now a TH1 proof);
  - a different PairInit while comparing was not counted (now counted);
  - "Replace partner" blocked the old partner before the new pairing was authenticated (it now only removes);
  - discard failures were ignored (now retried before resume);
  - a cancel after "It matches" could split the phones (proven aborts now roll back the linger);
  - join cancelled the old pairing before its commit (now after).

- **Third review (security): FAIL, on one High (H-1).** Someone holding the invitation could fill a phone's replay guard and leave one phone Verified while the other failed. Fixes:
  - verified tokens and proven aborts pass a full guard; everything else arriving then is counted;
  - the linger rollback is bound to this handshake's partner, accepts only TH2 proofs, and is retried before anything resumes if it fails;
  - CRYPTO_KEY_UNAVAILABLE is treated as corruption, and an expired row that cannot be read is discarded anyway;
  - a failed discard can no longer delete a newer invitation's row.

  Regression tests cover a flooded guard (checked to fail without the fix) and a failed rollback.

  The cheaper Lows were fixed too: the first abort goes at once and the rest survive a lock; small-order keys are refused; transient unwrap failures keep the row; a pre-comparison discard touches only the row; the state codec zeroes its secrets on every failure; leftover clips are cleared at start; the join field is masked; doc wording. The rest are recorded in R34.

- **Fourth review (security): FAIL, on one High (H-A).** The replay guard keyed on the counter alone, and the counter is in the clear. Someone holding the invitation could race a forged frame with an honest frame's counter, and the honest PairVerified or proven abort was then dropped silently as a replay. Fixes:
  - the guard keys on the counter plus the frame's identity, so only the same frame is a replay (ADR-047 item 5, PROTOCOL.md section 2.8). The first version used the AEAD tag as the identity; the fifth review showed that was unsafe (below);
  - a newer-minor unknown type counts as a security event while the guard is full (L-a);
  - skew pulling that splits a verification and a failed rollback are recorded in R34 (L-b, L-c).

  A cipher-level test races a forged frame with the honest counter ahead of the honest one. The interference test now sends fewer forged aborts than the poison threshold, because forged frames no longer hide behind used counters and every one is counted.

- **Fifth review (security, narrow, on the H-A fix): FAIL, on one High (H-1).** Every holder of the invitation knows the Poly1305 key, so after seeing an honest frame they could make a different frame with the same counter and the same tag that still decrypts, race it ahead, and burn the honest frame's entry. Fixes:
  - the guard identifies a frame by the SHA-256 of all 317 bytes (ADR-047 item 5);
  - a test builds a real same-tag forgery (HChaCha20 and Poly1305 algebra, test-only) and shows the honest frame still opens. It fails with the tag-keyed guard. A second test shows a plain bit flip fails AEAD and records nothing (L-1);
  - wall-clock steps that re-admit an exact replay are recorded in R34 (L-2), and the "replayed PairAbort is rejected" wording now says byte-exact (L-3).

### Fixed by the end-to-end test campaign
- **The app had no INTERNET permission** (ADR-048). Pairing could never reach a broker on a phone; only the JVM tests passed. Found by the two-emulator run, fixed, and guarded by an instrumented test of the exact permission set. Details in TEST_REPORT.md.
- **The release build died on its first broker connection** (ADR-049). R8 renamed Netty members that Netty finds by reflection; a static initializer failed and the app was killed. Fixed with HiveMQ's documented keep rules in core:signaling's consumer rules; verified by pairing two emulators on the minified release build.
- **Netty still logged in release builds.** HiveMqRuntime switched off only the "io.netty" java.util.logging logger, but R8 renames Netty's classes, so their loggers escaped it. Two lines reached logcat in release (a platform notice and a random channel-id seed; no address or secret). The root logger is now switched off.

### Hardening after the test campaign (findings F1 to F9)
- **The invitation field is kept out of autofill** (ADR-050, F1, F5). Compose's semantics autofill ignored the window-level exclusion and sent fill requests to the Play Services and augmented-autofill services. The new NookSecretTextField changes four things:
  - it opts out of autofill per node;
  - its text menu offers only Paste;
  - it masks every character at once;
  - it asks the keyboard not to learn (IME_FLAG_NO_PERSONALIZED_LEARNING).

  A forbidden-API rule bans every other text input and the autofill opt-in APIs outside the design system. Covered by an instrumented test and an on-device autofill check.
- **Faster recovery after an outage, and the waiting screens explain it** (ADR-051, F2, F3). A default-network monitor makes signaling reconnect as soon as a new or newly validated network appears, paced so that no reconnect is lost and a flapping network cannot storm the brokers. A reconnect also clears the back-off earned during the outage. The invite, joining and comparison screens show "Offline" at once, and "Can't reach Nook's connection helpers" after 20 s online without a broker. This adds the ACCESS_NETWORK_STATE permission (normal level; no location).
- **Other apps cannot record Nook's playback** (ADR-055, F4). allowAudioPlaybackCapture is false, enforced by the manifest hardening task and a smoke test.
- **Logging is off from process start** (ADR-055, F9). SignalingRuntime.install() runs in Application.attachBaseContext, before content providers. It removes the java.util.logging handlers and disables Netty's leak detector.
- **Release signing from environment variables only** (ADR-052). The build is unsigned when they are absent and fails when only some are set. There is no debug-key fallback, and the keystore must be outside the repository.
- **Coverage measured** (ADR-053, F7). `./gradlew coverageReport -Pnook.coverage` runs JaCoCo 0.8.16, test-time only, with checksums pinned.
- **End-to-end harness and egress gate** (ADR-054, F6, F8). tools/e2e drives two emulators through every pairing scenario over the real brokers. From installation to the end of the run, it samples the app's sockets about five times a second. It fails on any endpoint other than the brokers' host and port, DNS to any server other than the device's own resolvers, any listening socket or any other UDP socket, and also if it could not watch.
- **Bugs the end-to-end harness found, fixed with regression tests:**
  - "It does not match" never reached the inviter. The handler that stopped the run cancelled its own coroutine, and its next storage call threw before the failure screen was published. The phone stayed on the comparison with its connections closed. Frame and tick handlers now finish under the coordinator's lock. The in-memory test store now suspends like Room, which reproduced the bug on the JVM.
  - A broker could stay refused forever. When a subscription closed while it held the circuit breaker's single half-open trial, the trial was never returned.
  - A network change could be ignored. After a burst of network callbacks the reconnect limiter dropped requests; it now defers them to the next refill, still bounded.

### Known limitations
- No live camera scanning (ADR-046). The inviter's screen keeps the secure flag, so the QR cannot be screenshotted on that phone.
- The two-generals residue (R32) is healed by hand (remove without blocking and pair again) until M4.
- Anyone holding the invitation can stop a pairing before the words appear (R33).
- Two physical phones have not been tested; the two-emulator runs are in TEST_REPORT.md.

## M2 — Protocol Core and Signaling (2026-12-21)

### Added
- **core:protocol** (PROTOCOL.md sections 2.6 to 2.8, ADR-039, ADR-042): total, allocation-safe parsers and encoders for the signaling envelope, every signaling body, and the fixed 317-byte pairing envelope and bodies.
  - Strict UTF-8 and base32, padding buckets with strict unpadding, and constant frame-kind bytes. Message types travel sealed.
- **core:signaling**:
  - **Envelopes:** signed and sealed (ADR-039).
    - A per-day sender tag and a direction-bound seal key, both from the static X25519 secret.
    - A fresh random salt per frame for the seal key and the signature mask. The session nonce, the counter and the message type travel only inside the sealed plaintext; the timestamp is the only clear field that is not constant.
    - A stateless timestamp plausibility check (with its own error code) before any keyed work.
    - An Ed25519 signature masked so that only the partner can verify it.
    - Time-derived counters shared per keyring and checked after decryption, a 128-entry replay window, and a ±120-second window with learned skew.
    - Partner-signed frames that do not decode raise a security event.
  - **Pairing cipher** (ADR-042): direction keys from the pairing secret (at least 128 bits), a sealed type, and freshness plus a replay window after authentication.
  - **Topics:** daily UTC room topics and the pair topic (ADR-040), with one broker connection set per listening day and a 5-minute overlap around midnight.
  - **Fan-out** (ADR-041): multi-broker, with per-subscription connections, a circuit breaker and full-jitter back-off per broker, per-broker rate limits and fair buffer shares, and de-duplication recorded only after delivery.
  - **MQTT 5 transport** (HiveMQ client):
    - TLS 1.3 or 1.2 and forward-secret AEAD suites only, filtered to what the platform supports.
    - HiveMQ's own hostname verification, and EgressPolicy re-checked on every connect.
    - A random client id per connection, no session or retain, QoS 1, and a 120-second expiry.
- **core:common:** CircuitBreaker, and the SIGNALING_AUTHENTICATED_FRAME_INVALID error code.
- **core:testing:** InMemorySignalingHub, with the chaos profiles of TESTING_STRATEGY.md section 3, outages, injection and a published-frame record.
- **Vectors:** tools/vectors/signaling_m2.py, an independent Python implementation (cryptography and PyNaCl). It re-derives the tag, seal key, mask and topics, decrypts the frozen frame and verifies its unmasked signature, and builds a pairing frame that the Kotlin tests must open.
- **Dependencies** (ADR-041), each allow-listed and checked against Maven Central checksums: HiveMQ MQTT client 1.4.2, Netty 4.1.140 (the HTTP codec, proxy and epoll modules are excluded), RxJava 2.2.21, reactive-streams 1.0.4, jctools 4.0.7 and Dagger 2.42.
- **Gates:**
  - New forbidden-API rules ban HttpURLConnection, URL.openConnection, HostnameVerifier, TrustManager and SSLSocketFactory in shipped code, with no module exemption.
  - java.util.logging is allowed only in the file that switches Netty's logger off.
  - New test knobs: `-Pnook.fuzzSeconds`, `-Pnook.fuzzSeed` and `-Pnook.liveBrokers`.

### Security review
- **First M2 review: FAIL.** It raised one High issue, four Medium issues and fourteen Low issues. All are fixed or recorded as accepted:
  - **H1:** the cleartext signature let anyone holding both public keys link frames across days. The signature is now masked (ADR-039 item 3).
  - **M1:** topic rotation on one connection let a broker chain days. Each day now gets its own connections (ADR-040).
  - **M2:** de-duplication before delivery let a malicious broker suppress honest copies. Frames are now recorded after delivery, with fair shares per broker.
  - **M3:** pairing frames had no direction binding or replay protection, and the type was in the clear. Fixed (ADR-042).
  - **M4:** forcing TLS 1.3 would have broken Android 8 and 9. Versions are now filtered to what the platform supports.
  - **Lows:**
    - The custom hostname verifier is removed.
    - Cipher suites are restricted.
    - Egress is checked on every connect.
    - Post-signature failures raise a security event.
    - The counter is shared per keyring.
    - Plaintext buffers are zeroed.
    - The RxJava error handler counts instead of swallowing.
    - The pairing secret must be at least 128 bits.
    - Topic failures are counted.
    - The disconnect listener has a generation guard.
    - Documentation drift is fixed.
    - Known-answer, hostname and state-preservation tests are added.
  - **Accepted residual (L5):** the clear timestamp, documented in ADR-039. (The counter was later sealed, see below.)
  - **Deferred to M4 (L8):** tying the keyring's and topics' lifetimes to app lock.
- **First re-review: PASS, on condition of N-M1 (Medium).**
  - The session nonce was still in the clear, so a call spanning midnight UTC linked the two days' connections.
  - Fixed: a fresh random salt per frame now keys each frame, and the session nonce travels sealed (ADR-039, ADR-040).
  - Its Lows were fixed with it: one clock reading per send; a stateless plausibility check before any keyed work; threat model section 4.4; the forward-secrecy residual (ADR-039, R31); more zeroing; a fuzz mode that seals mutated plaintexts; pairing security events.
- **Second re-review: PASS.**
  - **L1:** after a backward clock step, the clear counter became a sequence that chained frames across days and networks. The counter is now sealed and checked after decryption (ADR-039 item 5).
  - **Other Lows:**
    - The overclaim in threat model section 4.4 is corrected.
    - SIGNALING_TIMESTAMP_IMPLAUSIBLE is a distinct error code.
    - UTF-8 buffers are zeroed.
    - A fuzz mode corrupts the padding.
    - ADR-039 is renumbered; it records the per-frame HKDF deviation and best-effort zeroing.
    - The sealer takes the time as a parameter.
    - ClockSkew validates its bounds.
- **Third review: PASS.** Its Lows were fixed:
  - Unpadding checks before it copies.
  - UTF-8 conversion uses one preallocated buffer, zeroed on every path.
  - Failed frames are remembered by their signed salt, so a broker cannot replay one partner fault into many security events.
  - VerifiedSignal no longer prints the counter.
  - Doc drift is fixed, including rule 5 and the pairing counter rationale (ADR-042: one cipher per invitation).
  - Tests now cover invalid counters at the opener and state preservation after decryption failures.
- **Not met yet: the full pre-release checklist** (threat model section 10). That is expected at M2: most items need M4, later milestones or a device.

### Verified
Final wire format, on 2026-12-21:
- **Verify gate** (`./gradlew verify`): BUILD SUCCESSFUL. It covers debug and release builds, unit tests, lint, Detekt, dependency checksums, the egress allowlist and the forbidden-API rules.
- **Unit tests:** 141 run, 0 failures, 1 skipped (the opt-in live broker test). By module: core:common 27, core:crypto 25, core:designsystem 6, core:protocol 15, core:signaling 45, core:storage 13, feature:lock 10.
- **Known-answer vectors:** tools/vectors/signaling_m2.py prints ALL CHECKS PASSED. Python independently decrypts the frozen frame, verifies its unmasked signature, and confirms that the session nonce and counter never appear in the clear. Kotlin opens a pairing frame that Python built.
- **Fuzz, one hour** (`-Pnook.fuzzSeconds=600`, 6 targets for 10 minutes each), 0 failures:
  - padding 1.08 billion executions;
  - plaintexts 0.56 billion;
  - pairing envelope 1.87 billion;
  - pairing bodies 1.50 billion;
  - envelope 0.65 billion;
  - full opener 2.96 million: 1.59 million reached the stages after the signature, 24,834 accepted.
  
  This run used the final wire format, before the third review's Low fixes, which do not change the format.
- **Fuzz on the final binary:** 60 seconds per target, 0 failures (opener 294,054 executions).
- **Live public brokers** (`-Pnook.liveBrokers=true`, verified TLS):
  - All 3 passed earlier today, with the same transport code.
  - On the final build, broker.hivemq.com and broker.emqx.io passed. test.mosquitto.org:8886 timed out: a raw MQTT CONNECT probe got no reply within 10 seconds on 2 of 3 attempts. That is public test-server availability (R2), which the multi-broker fan-out exists for.
- **Emulator** (Android 16, API 36.1): the debug APK installs, MainActivity resumes, no crashes in logcat.
- **Not verified:**
  - physical devices;
  - Android TLS behaviour on API 26 to 35;
  - whether Conscrypt or Netty share a TLS session cache across per-day connections, which would link them through resumption;
  - broker honouring of no-local and message expiry;
  - a CVE scan of the new dependencies (run OSV-Scanner or OWASP Dependency-Check before release);
  - the R8-minified release build of the MQTT stack, which is not yet injected into the app.

### Open items
- **M4:**
  - Persist the receiver's replay high-water mark.
  - Reject frames whose session nonce is not current.
  - Close the keyring and RoomTopics at app lock.
  - Tear down the session on a signaling security event.
  - Add STUN endpoints to EgressPolicy.
  - Test release minification of the MQTT stack and add keep rules (R8 removes it until the fan-out is injected).
  - Keep one SignalingOpener per keyring lifetime, so the replay window survives session changes.
  - Check that TLS session resumption does not link per-day or per-network broker connections.
- **M3:** one PairingCipher per invitation, never reused (ADR-042).
- **Settings milestone:** the broker override UI (Brokers.validate is its rule).
- Carried from M1: L3, L5 and L7 from the storage re-review, the lock-delay UI, 30-day key rotation (M10), the database-only unlock (M5B), the secure dialog wrapper, and the ADR-011 and ADR-032 release checks.

## M1 — Identity, Crypto, Storage, Lock (2026-12-21)

### Added
- **core:crypto** (ADR-029): Ed25519 and X25519 (low-order points rejected), HKDF-SHA256, XChaCha20-Poly1305 with random nonces, AES-256-GCM-HKDF streaming encryption for vault files (64 KiB segments), SHA-256, and Argon2id with bounded parameters.
  - Every operation returns a typed `Outcome`. Closed, wrong-size or all-zero keys are refused.
  - `SecretBytes` zeroes on close under a read-write lock.
  - Domain-separated, length-prefixed associated data.
- **Android Keystore key wrapping** (ADR-036): AES-256-GCM, StrongBox first, the policy encoded in the alias, the version byte bound into the AD, creation serialized per alias, and the security level reported.
- **Identity keys** wrapped by the Keystore, with a redacted fingerprint type.
- **core:storage**: a SQLCipher database (raw 256-bit key, WAL) with every DATA_MODEL.md M1 entity and DAO, plus an exported schema and a migration harness that runs on encrypted files.
  - Every connection is hardened (foreign keys, secure delete, SQLCipher memory wiping, in-memory temp store, SQLCipher logging off). Each setting is read back, and the connection fails closed if a value does not match.
  - A per-session connection guard refuses any connection opened after lock.
- **Attachment vault**: random file names validated on every access, streaming encryption with atomic writes, per-file keys sealed to the attachment id, and seekable playback.
  - Open streams and channels are revoked at lock.
  - Crypto-shredding delete truncates the WAL (ADR-038).
  - A startup sweeper removes temporary and orphaned files (FR-MEDIA-18).
- **StorageSession**: unlock and lock are serialized and non-cancellable, with leases for in-flight work and a grace period. The database closes before its key is zeroed.
  - Keys are never silently regenerated next to existing data.
- **Wipe** (FR-SEC-7): lock, then destroy all Keystore keys, then delete or shred the database, vault, temp files, key blobs, preferences, caches, `app_*` directories and external app directories, then report residue.
  - The session stays wiped for the rest of the process.
- **feature:lock** (FR-SEC-1, FR-MEDIA-10, ADR-037): starts locked, uses the system prompt with the device-credential fallback, and locks on background after a configurable delay (default Immediately).
  - Background time is measured on the boot-elapsed clock, and content is hidden synchronously on return.
  - A phone without a screen lock is refused.
  - The lock screen is neutral and shows nothing private.
- **Vault streaming benchmark** (docs/perf/vault-streaming.md).
- **Frozen test vectors**: RFC 5869 case 3; label, AD and fingerprint bytes; and a streaming-format vector produced by an independent encoder (tools/vectors/streaming_aes_gcm_hkdf.py).
- **ADRs**: ADR-035 (ordinary indexes), ADR-036 (Keystore policy), ADR-037 (app lock), ADR-038 (crypto-shredding with WAL). DATA_MODEL.md now refers to ADR-035.
- **Release allowlist additions**, each traced to its direct dependency. The new jars were scanned for network APIs: BouncyCastle's network-capable JCA provider is banned by a new checkForbiddenApis rule, and the R8 release dex has no java.net or javax.net.ssl type references.
- **Forbidden-dependency prefixes** moved from build code to config/dependencies/denylist.txt. An empty list fails the build.
- **Permissions**: USE_BIOMETRIC and USE_FINGERPRINT (normal protection level, from androidx.biometric).

### Security review
- The M1 crypto review found two High issues: a SecretBytes race, and a Keystore policy that was ignored for existing keys. Both are fixed, along with all Medium and Low issues.
- The M1 storage review found one High issue: lock and unlock could be cancelled half-way, leaving keys in memory. That is fixed, along with all Medium issues:
  - WAL residue after crypto-shredding;
  - open streams surviving lock;
  - the database reopening with a zeroed key after lock;
  - wipe racing unlock;
  - silent key regeneration;
  - the Argon2 heap limit.
- The Low issues are fixed or documented in ADR-036.
- **Re-review: PASS** for M1 crypto and storage. It raised seven Low findings; four are fixed:
  - L1: new connections are refused before the database closes at lock.
  - L2: the WAL checkpoint runs even when a file shred fails.
  - L4: a missing database next to an existing key or vault is STORAGE_CORRUPT. Before, it opened an empty database and the sweeper then shredded the whole vault.
  - L6: an open that races with lock reports STORAGE_LOCKED.
- The other three are Open items below (L3, L5, L7).

### Verified
- `./gradlew verify` passes. JVM tests: core:crypto 25, core:storage 13, feature:lock 10, plus the existing suites.
- Instrumented tests on an API 36.1 emulator: app 3/3, core:crypto 6/6 (real Keystore), core:storage 17/17 (15 session and vault tests, 2 migration tests). These cover persistence across sessions, stolen-file inspection (no plaintext, no SQLite header), a wrong key failing closed, hardening read-backs, lock waiting for in-flight work, cancelled lock and unlock, reopen after lock refused, WAL truncation after a shred, stream revocation, wipe with no residue and no recreation, a missing database refusing to open (vault kept), and migration validation.
- Manual check on the emulator with a temporary PIN:
  - no screen lock: the app is refused;
  - with a PIN: the prompt opens automatically and the PIN unlocks the app;
  - back from Home: the app is locked again;
  - cancelling the prompt leaves the neutral lock screen.
- **Not verified:**
  - Physical phones, StrongBox hardware, and biometric hardware.
  - API 26 to 29 behaviour, which differs: authenticator classes, and no `unlockedDeviceRequired` before API 28.
  - Vault throughput on ARM phones (the benchmark ran only on the x86_64 emulator).
  - The emulator does not exercise deep-sleep timing.

### Open items
- Lock delay setting UI and the optional "require biometrics to unwrap keys" (settings milestone).
- Wrapping-key rotation after 30 days (M10).
- A database-only unlock for the Companion Link (M5B).
- Compose secure dialog wrapper: no app dialog exists yet; it lands with the first one.
- Re-confirm licences and enable signature verification before release (ADR-011, ADR-032).
- Before M5 message deletion: route every message and attachment delete through one shred-and-checkpoint API, and make the DAO deletes `internal` (re-review L3, ADR-038).
- A vault write still running past the lock grace period can rename its ciphertext into the vault after the wipe report. Its sealing key is already destroyed. Fix: check a revoked flag before the rename and re-check residue (re-review L5).
- A process-wide "wiped" flag in core:crypto, so wrappers outside StorageSession (identity) cannot create new aliases after a wipe (re-review L7).
- **Owner decision on ADR-013:** minimum API 26. Raising it to 30 would remove the weaker API 26 to 29 lock paths.

## M0 security review fixes (2026-12-21)

The independent security review of M0 returned FAIL; all High and Medium findings are fixed:
- Removed the EmojiCompat initializer, which could fetch an emoji font through Play Services (outside the egress allowlist).
- Manifest gate now verifies the contents of the network security config and backup rules, closes the permission and exported-value bypasses, checks URI grants, task affinity and declared permissions, and runs on every assemble and bundle.
- Endpoint scan rewritten (IANA TLD list, IP literals, templates, all shipped source sets and text resources).
- New checkForbiddenApis gate, because Detekt type resolution is inactive on Kotlin 2.4; narrowed Detekt exclusions.
- Release dependency allowlist (config/dependencies/allowlist.txt) plus a wider denylist.
- Release builds end the process on a crash without the platform crash report (dialog and DropBox); R8 strips library log calls. The runtime still logs "FATAL EXCEPTION" with the message before any handler runs (ADR-034).
- Logger identifiers are validated, and addresses can only be logged as an address kind.
- EgressPolicy is total, rejects non-ASCII hosts and returns an AuthorizedEndpoint token.
- Bounded Reconnect retry policy; LRU cache reports replaced values; empty task affinity; secure window applied to every activity through lifecycle callbacks.
- ADR-032 (dependency signatures before release), ADR-033 (security gates beyond Detekt), ADR-034 (residual crash logging).
- After a re-review: the forbidden-API scan now inspects code inside string templates; properties files are parsed with java.util.Properties; punycode TLDs, build-logic sources and more banned APIs (java.util.logging, System.out, DownloadManager, downloadable fonts, Class.forName) are covered; package tasks run the manifest gate; log events are limited to two segments.

Open from the review (Low): NookError.cause stays available to code (never printed); SafeContext integer values rely on review; Compose dialogs need a secure wrapper, which lands with the first dialog in M1.

## M0 — Foundation and Decisions (2026-12-21)

### Added
- Gradle 9.9.4 multi-module build (36 modules: app, 16 core, 18 feature, plus build-logic) per ARCHITECTURE.md, with convention plugins and a version catalog.
- One-command milestone gate `./gradlew verify`: debug and release (R8) builds, unit tests, Android lint (warnings as errors), Detekt with ktlint formatting rules, manifest hardening for debug and release, forbidden-dependency scan, module-boundary check, hard-coded endpoint scan and asset licence check.
- Dependency verification: every resolved artifact pinned by SHA-256 in gradle/verification-metadata.xml; Gradle distribution checksum pinned in the wrapper.
- core:common: typed error taxonomy with stable codes and a redaction-safe context, the `Outcome` result type, a typed redacting logger (no free-form strings), dispatcher, clock and secure-random interfaces, time-sortable identifiers, bounded LRU cache, ring buffer, recent set, interval set, retry with capped full jitter, token bucket, poison counter and the runtime egress policy.
- core:testing fakes: controllable clock, scheduler clock, seeded random source, test dispatchers.
- core:designsystem: UX_SPEC tokens (colors, type, shape, spacing, motion), five themes, twelve partner accents with Oklab "us" blending and WCAG contrast enforcement, the Us motif and the secure window policy.
- core:assets: subset OFL fonts (Source Sans 3, Fraunces, Caveat) with licence texts; original launcher icon; assets/LICENSES.tsv.
- App shell: Hilt application, single secure activity showing an empty themed room screen; release builds log nothing.
- Hardened manifest: no backup or device transfer, no cleartext, system CAs only, only the launcher exported, no permissions; the profile-installer receiver is removed.
- Instrumented smoke test: launch, FLAG_SECURE on the launcher window, and an egress harness asserting zero bytes sent or received while the app starts and idles.
- ADR-011 (versions), ADR-012 (default STUN servers and brokers), ADR-029 (Tink and BouncyCastle instead of a libsodium binding), ADR-030 (target 36, compile 37.1), ADR-031 (JVM modules for pure logic); ADR-013 kept open for the owner.

### Verified
- `./gradlew verify` passes; 28 JVM unit tests pass.
- `:app:connectedDebugAndroidTest` passes (3 tests) on an API 36.1 emulator. Not verified on a physical phone.
