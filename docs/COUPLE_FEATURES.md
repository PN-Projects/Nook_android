# COUPLE FEATURES — Long-Distance Companion Features

Long-distance couples differ from nearby couples in three ways that drive this whole document: they live in **different time zones and rhythms**, they are often **not online at the same moment**, and they want to feel **close in small daily ways**, not only during long calls. Every feature here must respect the product's privacy rules and the no-backend constraint.

## 1. Design Principles

1. **Asynchronous first.** Anything meaningful must work when only one phone is online. Content is created on one phone, queued, and delivered when both phones next connect. Real-time is a bonus, not a requirement.
2. **Opt-in sharing, granular and reversible.** Nothing about the user's state (clock, sleep window, battery, mood, city, current activity) is shared unless they turned it on. A single "Pause all sharing" switch exists.
3. **No third-party services.** No weather, maps, calendars, music or lyrics services. Anything that needs the internet beyond the couple's channel is out. Live GPS location exists only in the dedicated, consent-based Location feature (LOCATION_SHARING.md); everywhere else location means at most a user-chosen city.
4. **No pressure mechanics by default.** Streaks, scores and "you haven't messaged" nudges are off by default.
5. **Neutral notifications.** Special features may offer personal tones, but notification text stays neutral unless the user chooses otherwise.
6. **Tamper-evident, not tamper-proof, for playful locks.** Time-locked items protect surprise, not secrecy; the real secrecy comes from encryption.
7. **Local and offline.** All content decks, lists and templates ship inside the app.

## 2. Shared State Model

Features that both partners can edit (countdowns, lists, dates, journal, packs, canvas, decks) use the shared collections engine (PROTOCOL.md section 12): each phone holds a full copy, edits are small operations, operations queue offline and merge deterministically on reconnect. Each feature declares its collection type and conflict rule. No feature stores anything on a server.

## 3. Features

Priority marks: P0 required for v1, P1 for v1.1, P2 later.

### A. Time and Togetherness

**A1. Two Skies (P0).** The Room hero shows two small sky scenes side by side: the partner's current local sky and the user's own, drawn procedurally (sun, moon, stars, twilight colors by local time). Under each sky: the local time and day. It requires only the partner's time zone identifier, shared via presence if they enabled "Share my local time" (default on at pairing, with an explicit explanation). *Status (ADR-092): built in feature:together as a card in Our space; the zone travels as the shared collection 0x0401, and "Local time and time zone" is off by default (rule 11), not on at pairing. Skies are an hour-based gradient with sun, crescent and stars; clouds and per-frame animation are not built.*

**A2. Overlap finder (P0).** The user sets a typical wake time and sleep time (local only). If the partner also shares theirs, the app computes the daily windows when both are likely awake and shows "Next time you are both awake: 7:30 pm for 3 hours". If the partner shares nothing, only local time is used. Handles daylight saving and travel (time zone change detected on presence and announced: "Alex's time zone changed to ..."). *Status (ADR-092): built over the next 24 hours in UTC; the partner's window is used only if they share it with their zone (nothing is guessed when they do not), and a zone change while travelling is republished at once. The "zone changed" announcement is not built.*

**A3. Sleep awareness (P1).** An optional status "Probably asleep" next to the partner's name based on their own shared sleep window; a quiet-hours setting suppresses call attempts and gentle pings during the partner's sleep unless the sender confirms.

**A4. "Can you talk?" quick ping (P0).** One tap sends a gentle question with preset answers: Now, In 10 minutes, Later tonight, Can't today. The answer appears as a small card in chat and updates presence ("Free to talk"). Status (ADR-087): built in Our space rather than in chat; the answer shows "Free to talk" only while the answerer shares presence. It arrives when both phones next have a session (no closed-Nook path yet).

**A5. Shared countdown (P0).** One or many countdowns (next visit, flight, wedding, anything) with a title, date and time, optional cover image from the vault, and optional "days, hours" ring animation. Either partner can edit (last writer wins with author tie-break). Home screen displays the next countdown. *Status (ADR-088): built in feature:planner over core:shared (moments, all-day dates, the ring in Our space); the cover image is not built yet. The widget is built (ADR-114): title and days only while Nook is unlocked, the number only in discreet mode, the last number or "Nook" while locked.* A privacy-safe home screen widget (P1) shows only the title and days remaining, with a discreet-mode variant that shows only a number.

**A6. Anniversaries and special dates (P0).** Relationship start date with "days together" counters (days, months, years, total hours), plus any number of special dates (birthdays, first call, first meeting) with advance reminders on both phones and a sealed surprise option (section C). *Status (ADR-088): special dates recur yearly with the February 29 rule and an optional years count; reminders, the days-together counter and surprises are not built yet.*

**A7. Distance (P1).** Each partner optionally picks a home city from a bundled offline city list (GeoNames-style list with proper attribution) or enters coordinates manually. The distance between the two is computed locally and shown as "1,243 km apart" with a "distance saved while together" gimmick. Never GPS and never auto-updated; a "traveling" label is manual. During a planned visit, the countdown can switch to "Distance: 0".

**A8. Together stats (P1).** Local-only statistics: hours on calls, movies watched, messages, stickers sent, longest call, days since last visit. Opt-in to display; computed on-device only; never uploaded.

### B. Presence and Care

**B1. Mood status (P1).** Choose a mood sticker or emoji with an optional short note ("Long day"). Optional, expires in 24 hours or when changed.

**B2. Battery caring (P1).** Optionally share a coarse battery level and charging state with a "low battery" caring nudge ("Alex's phone is at 8 percent"). Off by default.

**B3. Check-ins (P0).** One-tap check-in messages: Arrived safely, Home, Heading to bed, Awake. They appear as compact cards in chat and as a presence line. No location is attached. *Status (ADR-093): built in Our space (Arrived safely, Home, Going to bed, Awake, Leaving now, with an optional one-line note) over the chat ratchet, as cards in the Together panel; not yet in the chat timeline, as a presence line, or in the history mirror.*

**B4. Thinking of you pulse (P0).** A single tap on a heart button sends a gentle pulse: a soft haptic pattern and an animated heart on the partner's screen if the app is open, otherwise queued and shown as a card when they next open or connect. Optional special haptic patterns: heartbeat, kiss, knock, hug. Status (ADR-087): built in Our space, over the chat ratchet, with a fixed bounded haptic table, send and receive rate limits and flood coalescing; while Nook is closed it waits in the sender's outbox until the next session.

**B5. Hold hands (P1).** On a shared screen, both place a finger on a glowing hand shape at the same time; when both are touching, the screen glows warmly and both phones play a synchronized, gentle haptic. Works only when connected. Releasing fades out. Uses the overlay channel.

Status (2026-12-27, ADR-119): built on the call screen as a heart to press and hold (not a separate shared screen): while both hold, both screens glow and beat a gentle lub-dub through the system's touch feedback; it stops the moment either lets go. Presence pings at most 2 Hz on overlay type 3, behind Caps bit 35. JVM tests only.

**B6. Touch canvas (P1).** A live shared canvas where each finger trace appears and fades on both screens (like drawing on a window). A "keep" button saves the final drawing to the vault. Uses the overlay channel and the shared canvas engine.

**B7. Good morning and good night rituals (P1).** A configurable gentle ritual: a one-tap "Good night" that sends a sticker plus optionally dims the app and starts a Sleep call (see F). An optional, off-by-default streak counter shows consecutive days of both partners doing the ritual.

**B8. Gentle reminders (P1).** An optional local reminder to the user: "It has been a while since you talked", configurable interval, never shown to the partner.

### C. Sealed Deliveries

A single mechanism for items that arrive now but reveal later, created by one partner for the other.

**C1. Scheduled reveal (P0).** Write a message, voice note, photo or sticker and choose a reveal date and time in the partner's local time. It transfers to the partner's phone as soon as possible (when connected) and stays sealed in their vault until the reveal instant, showing as a sealed envelope with a countdown. At reveal time the partner's phone shows a soft notification ("Something for you") and opens with an animation.

**C2. Open when... letters (P1).** Letters sealed under emotional labels the partner opens at will: Open when you miss me, Open when you cannot sleep, Open when you are sad, Open when you are angry at me, Open when you need a laugh, Open when you finish an exam. They can be text, voice, photo, video or sticker bundles. Opening records a one-way "opened" card back to the sender.

**C3. Voice alarm (P1).** The partner can send a voice note designated "Wake me up". The receiver chooses to use it as their alarm sound at a time they set. Uses exact alarm scheduling with the necessary permission requested clearly; falls back to the default alarm sound if the voice file is unavailable; volume and snooze respect system settings.

**C4. Anniversary surprises (P1).** Sealed items can be attached to a special date so they open at midnight local time on that date.

**C5. Love coupons (P2).** Redeemable coupons ("one long hug", "movie night of your choice") the partner can create, send, redeem and have acknowledged.

Status (2026-12-25, ADR-089): C1 is built for text letters, carried by the shared collections engine inside the chat ratchet, with the time chosen in the partner's local time (no zone is ever sent), rewind and forward-jump checks, a reveal alarm that survives reboot and the neutral notification. JVM tests only. Photo, voice, sticker and video letters, C2 to C5 and the "peeked early" flag are not built yet.

Tamper-evidence: the reveal uses both wall-clock and monotonic checks; if the system clock appears to have been moved backward or forward to peek, the item stays sealed until a consistent time is confirmed on next connection, and the sender may be informed with a gentle "peeked early" flag. This is a playful lock, not a security boundary, and the UI never claims otherwise.

### D. Shared Spaces

**D1. Shared lists (P0).** Collaborative lists with checkable items, notes and optional due dates. Templates: Bucket list, Places we will visit, Movies to watch together, Things to do when we meet, Gift ideas, Packing list for the visit. Offline editing on both phones with deterministic merge. The movie watchlist links titles to local files later when picked ("Watch now" opens the Watch Together flow with a file picker). *Status (ADR-094): built in feature:planner over core:shared (type 0x0202): lists with checkable, reorderable items and four bundled templates (packing for a visit, groceries, date ideas, films to watch); notes, due dates, the other templates and "Watch now" are not built yet.*

**D2. Date planner and calendar (P0).** A simple calendar of "dates": title, time (shown in both time zones side by side), type (movie night, cook together, dinner, sleep call, workout, study, just talk), optional recurrence, and reminders on both phones through local alarms. The partner accepts or proposes another time; the app finds the next overlap slot. Starting a date from the calendar launches the right Date Mode. *Status (ADR-110): built in feature:planner over core:shared (type 0x0204): dates with seven kinds, the time in both zones (the partner's only while they share local time), weekly recurrence (wall-clock in the saver's zone only when they share it, otherwise exact weeks), accept or suggest another time (an acceptance wins over a concurrent proposal), "Find a time" over the next week from both people's shared sleep hours, local reminders on each phone that survive a reboot, and the matching action when a date is due (Sleep or Private call, Watch together, a call). Monthly recurrence and a duration per date are not built. JVM tests only.*

**D3. Journal and timeline "Our story" (P1).** A shared timeline of milestones (first message, first call, first meeting, first movie watched, anniversaries, trips) with optional photos and notes. Chat and watch milestones can be suggested automatically from local data ("100th hour on calls") for the user to accept. *Status (ADR-110): built in feature:planner (type 0x0205): milestones with a day, a note and a vault photo by reference only (never copied, never view-once, protected or timed media), newest first and paged; "Our first message", "Our first call" and "100 hours on calls" are suggested from local times for the person to add. First meeting, trips, watch milestones and "On this day" are not built. JVM tests only.*

**D4. On this day (P1).** Resurfaces past moments marked as "memories" (not the sensitive vault by default): old countdown goals, journal entries, favorite messages starred by either partner.

**D5. Starred and pinned messages (P1).** Star messages; pin a few to the top of chat ("Our little notes").
Status (ADR-108): built. Pins are shared (at most 20, a pinned bar under the chat header), and protected, view-once and disappearing messages show no text in them; stars stay on this phone (at most 1,000, a Starred page from the chat's menu). Stars do not yet feed "On this day" (D4).

**D6. Shared doodle and notes board (P1).** A freeform board for drawings, photos and notes both can add to; saved in the encrypted store. Status (ADR-115): drawing boards are built (shared collection 0x0206, up to 10 boards of 2,000 strokes, Undo, Clear, Delete); photos and notes on a board are not.

**D7. Photo widget "Latest from [partner]" (P2).** Opt-in widget showing the latest item the partner marks as widget-safe; sensitive items never appear; shown only when the device is unlocked.

### E. Play Together

The full catalog, engine design and requirements for games, dates and challenges are in FUN_ACTIVITIES.md; the items below are the minimum set of the original scope.

All content ships in the app; games use the shared collections engine or the overlay channel.

**E1. Daily question (P0).** A question per day from a bundled deck. Each partner answers privately; answers are revealed to both only after both have answered (a commit-reveal exchange so the second answer cannot be influenced by the first). Offline-friendly: answers can be made at different times. *Status (2026-12-25, ADR-095): built as a card in Our space over shared collection 0x0301. It has a bundled deck of 90 original questions, the same pick on both phones from the pairing and the date, and commit-reveal with pinning and "Could not verify". Today or yesterday can be answered, and history is kept for 60 days. JVM tests only. The other decks and the Play tab are not built yet.*

**E2. Decks (P1).** Themed decks: Daily, Deep talk, Funny, Future plans, Memories, Long-distance, and an optional private adult deck that is off by default and sits behind the vault lock. Decks are plain content files that can be extended later.

**E3. Quick games (P1).** Tic-tac-toe, Connect four, Drawing guess (draw and guess on a shared canvas), Would you rather, Two truths and a lie, How well do you know me (each answers about themselves and about the partner, then compare). Turn-based games work asynchronously.

**E4. Shared challenges (P2).** Weekly mini-challenges ("write three things you loved this week") with sealed reveal.

### F. Date Modes (Presets)

A Date Mode is a bundle of settings applied to a call: screen awake, camera orientation hints, bitrate profile, UI chrome, ambient visuals, and tools. All use existing features; no new transport.

Status (ADR-096): Private call and Sleep call are built, with Movie night reachable from the same mode chooser; a mode is kept on each phone and never sent. Not yet built: Sleep's video thumbnail, end sound, Do Not Disturb awareness and good-night sticker; Private's blurred partner tile; the P1 modes.

| Mode | What it does |
|------|--------------|
| Movie night | Opens the Watch Together start flow; camera bubble on; ducking on; low-light friendly UI |
| Cook together | Keeps screen awake; landscape-friendly; wide framing guide; mute-toggle large; a hands-free voice command to mute or unmute (P2); shared timer; optional shared recipe note from the lists |
| Dinner date | Candle-warm ambient frame around both video tiles; table-setting framing guide; low data; optional soft background music from a local file played for both |
| Sleep call | Dim black UI; audio-first with low bitrate; optional video thumbnail only; auto-end timer; night clock; gentle sound on end; automatic Do Not Disturb awareness and no notifications; a sticker good-night |
| Work or study together | Quiet presence: very low bandwidth video or audio only; shared pomodoro timer with synchronized breaks; "focus" status |
| Workout together | Landscape; large rep timer; shared interval timer; music ducking |
| Walk with me | Rear camera one-way stream with a "walking" stabilization preset and a stop button; no location shared |
| Private call | A privacy bundle: secure window enforced, no snapshots, notifications hidden, cover gesture armed, optional blurred partner tile until tapped. Cannot be recorded because recording is not a feature |

### G. Listen and View Together

**G1. Listen together (P1).** The Watch Together engine plays audio files (music, podcasts, voice memories) in sync mode or stream mode with a minimal "vinyl" UI, shared queue and reactions.
Status (2026-12-27, ADR-118): built with a compact player and a leader's playlist of up to 50 files that either phone can skip through; a queue both edit and reactions in the player are not built.

**G2. Photo viewing together (P1).** Open a photo or a vault album and both screens show the same image with synchronized zoom and pan and a pointer dot showing where the partner is looking. Sensitive items need explicit confirmation to present and require the partner's acceptance first.
Status (2026-12-27, ADR-118): built for up to 30 ordinary photos both phones hold, with the leader's swipe, zoom and pan mirrored and "Follow" or "Look on my own"; the partner always accepts first. View-once, protected and disappearing items can never be presented, so no sensitive-item confirmation exists. The pointer dot is not built.

**G3. Shared background and wallpaper (P1).** Choose a chat or Room background from the vault, applied locally; optionally "set a background for both" sends it to the partner for approval.

### H. Call Extras

**H1. Consented snapshot (P1).** Either partner can propose "Take a photo of us". The partner sees a prompt and accepts, a three-second countdown runs, and a side-by-side image is produced on each phone and saved to the local vault only. Disabled in Private call mode and never available for the partner's video without a fresh acceptance each time. There is no call recording feature, by design.

Status (2026-12-27, ADR-119): built, without the side-by-side composite: after a fresh Accept and the countdown each phone takes one still of its own camera and both are exchanged as protected attachments, kept only in the vault. Never in a Private or Sleep call, while covered or with the camera off. Ask and answer on overlay type 3 behind Caps bit 35, 30-second answer window. JVM tests only.

**H2. Stickers and reactions over video (P1).** Floating reactions and stickers over the call tiles as overlay events.

Status (2026-12-27): reactions are built (ADR-090); stickers over the call are built (ADR-119): overlay type 4 carries only the sticker's identity, the receiver shows it only if it holds it, never sensitive or locked-pack stickers, rate-limited and never kept. JVM tests only.

**H3. Call me when free (P0).** A request that the partner sees as a quiet card and optionally as a neutral notification when connected; it clears when a call starts. *Status (ADR-093): built in Our space; the card's Call starts a voice call; it clears on both phones when a call connects, when taken back, or after 12 hours.*

**H4. Call history and notes (P1).** Local list of calls with duration and optional personal notes ("talked about the visit").

## 4. Sharing Controls (Settings)

A single "Sharing with [partner]" screen lists, each with a toggle, a one-line explanation, and a preview of what the partner sees: Local time and time zone, Sleep window, Mood, Battery, Home city and distance, Activity (in a call, watching), Typing and read receipts, Online presence, Telling the partner when you write while apart (ADR-083), and, only with it and off by default, sending short plain texts themselves to the partner's closed Nook (ADR-086). A master "Pause all sharing" is always reachable, and every change is applied immediately and announced to the partner as a neutral system line ("Alex paused sharing") only if the user chooses to notify. *Status (ADR-092): Pause all sharing, Local time and time zone and Sleep hours are built in Settings; pausing turns every item off at once (presence included) and withdraws the shared sky. Mood, battery, home city and activity rows, the per-row preview and the optional "paused sharing" line are not built.*

## 5. Edge Cases to Handle

- Daylight saving transitions and time zone changes during trips.
- Sealed items whose reveal time passes while the partner is offline; they open on next launch with a graceful "arrived while you were away" treatment.
- Clock rewind detection (section C tamper evidence).
- Conflicting edits to the same list item, countdown or event (last writer wins by the shared clock, deterministic).
- Large lists, long journals and many sealed items stay paginated and indexed.
- A partner revokes sharing while a dependent feature is open: the feature degrades gracefully (hides the partner's data), never crashes.
- Everything keeps working when the partner's app version lacks a feature (capability negotiation hides it).

## 6. Requirement Index

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-LD-1 | Two Skies hero with local times | P0 |
| FR-LD-2 | Overlap finder using optionally shared sleep windows | P0 |
| FR-LD-3 | Can you talk quick ping and presence answers | P0 |
| FR-LD-4 | Shared countdowns | P0 |
| FR-LD-5 | Anniversaries and special dates with reminders | P0 |
| FR-LD-6 | Check-in cards (arrived, home, bed, awake) | P0 |
| FR-LD-7 | Thinking-of-you pulse with haptic patterns | P0 |
| FR-LD-8 | Scheduled reveal sealed deliveries | P0 |
| FR-LD-9 | Shared lists with templates | P0 |
| FR-LD-10 | Date planner with dual time zone and reminders | P0 |
| FR-LD-11 | Daily question with commit-reveal | P0 |
| FR-LD-12 | Call me when free | P0 |
| FR-LD-13 | Granular sharing controls and pause all | P0 |
| FR-LD-14 | Date Modes: Movie night, Cook, Dinner, Sleep call, Study, Workout, Walk with me, Private call | P0 for Movie night, Sleep call and Private call; P1 for the others |
| FR-LD-15 | Open when letters, voice alarm, anniversary surprises | P1 |
| FR-LD-16 | Hold hands and Touch canvas | P1 |
| FR-LD-17 | Mood, battery caring, sleep awareness, distance, together stats | P1 |
| FR-LD-18 | Journal and timeline, On this day, starred and pinned messages | P1 |
| FR-LD-19 | Decks and quick games | P1 |
| FR-LD-20 | Listen together and photo viewing together | P1 |
| FR-LD-21 | Consented snapshot, stickers over video, call notes | P1 |
| FR-LD-22 | Rituals, gentle reminders, widgets, love coupons, challenges | P1 and P2 as marked |
