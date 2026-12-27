# LOCATION SHARING AND SAFETY — Live Location, Find Each Other, Safe Walk, SOS

Live location is one of the most sensitive features in a relationship app. It must be explicit, mutual in visibility, time-boxed by default, instantly stoppable, and never silent. It travels only between the two phones, end-to-end encrypted, with no location server.

## 1. Principles

1. **Consent every time.** Sharing starts only by the sharer's own deliberate action, or by accepting a request from the partner. There is no hidden or background-by-default mode.
2. **Always visible to the sharer.** While sharing, a persistent notification and an in-app banner state who can see the location and when it ends. A one-tap Stop is always present.
3. **Time-boxed.** Every share has an end. Open-ended sharing requires periodic re-confirmation.
4. **Least precision necessary.** The sharer chooses precision.
5. **No history by default.** The receiver keeps only the latest point and a short in-memory trail; nothing is written to disk unless the user opts into trip logging.
6. **No third parties.** Only the couple's channel is used. Maps are drawn from bundled and user-imported data, never from an online tile service during sharing.
7. **Honest about reliability.** Safety features depend on phones being online and on the partner's phone listening; the app says so.

## 2. Sharing Modes

| Mode | Behavior |
|------|----------|
| Share live location | Continuous updates for a chosen duration |
| Share once | A single snapshot ("Here I am") with accuracy and time |
| Request location | Asks the partner; they accept (choosing duration and precision) or decline |
| Find each other | Close-range guidance when meeting: bearing arrow, distance, haptic warmer or colder, both sides sharing at high frequency for a short window |
| Safe walk | Share until arrival at a chosen place, with check-in prompts and a non-arrival alert |
| SOS | Hold a button for three seconds to send an urgent alert with a location burst |

### 2.1 Durations
Presets: 15 minutes, 1 hour, 4 hours, 8 hours, Until midnight, 24 hours, and Custom (hours and minutes, or a specific end date and time). Maximum single share: 7 days; shares longer than 24 hours show a reminder in the notification every 12 hours and require a re-confirmation tap every 24 hours or the share ends. "Until I stop" is offered only for trips and still requires the daily confirmation. The remaining time is displayed on both phones. The sharer can extend or end at any time.

### 2.2 Precision
Exact (full available accuracy), Approximate (location fuzzed within about 500 meters and stable so it does not jitter), City only. The partner sees the chosen precision label. Precision can be changed mid-share.

### 2.3 Extras the sharer may toggle per share
Speed and direction, battery level, altitude. All off by default except direction when Find each other is active.

## 3. Transport and Reliability

Two delivery paths, same sealed payload:

1. **Live path:** when the peer session is connected, updates go over a dedicated location data channel configured for latest-wins delivery (ordered, no retransmissions, sequence numbers), at 1 to 5 second intervals depending on movement.
2. **Mailbox path:** when no peer session exists, updates are sealed and published through the rendezvous brokers to the partner's room subtopic, at an adaptive low rate (30 to 60 seconds while moving, 3 to 5 minutes when stationary), with the latest update retained on the broker where supported so the partner sees "Last seen 4 minutes ago" when they open the app. Retained updates are cleared when the share ends. Brokers see ciphertext, size and timing, and the sender's network address (section 15 states what that and the retained messages reveal).

Mailbox payloads use the **mailbox ratchet** (SECURITY_AND_THREAT_MODEL.md section 12) so each update has its own key and a past key cannot decrypt future updates.

Every update carries: share identifier, sequence, timestamp, expiry, precision label, coordinates at the chosen precision, accuracy, optional extras. Receivers drop updates past expiry, out-of-order older sequences, and anything from a share the partner did not start or accept. Expiry is enforced on both phones independently; neither can extend the other's share without a visible action.

## 4. Sender Behavior

- Foreground service of the location type with the persistent notification; started while the user is looking at the app so that the platform's background-start rules are satisfied. The app uses the platform location manager directly, not any proprietary location library.
- Request permissions step by step with explanations: precise foreground location first; background location only if the user chooses "Keep sharing when the app is closed" and only after explaining why.
- Adaptive sampling by speed and motion state; stop sampling when stationary beyond a threshold and resume on movement; reduce frequency under low battery (below 15 percent) and tell both partners; resume normal on charging.
- Smooth jitter: simple filtering to avoid teleporting dots; never claim accuracy better than the platform reports.
- Handles the sensor being turned off: partner sees "Location turned off on Alex's phone" within one missed-update window.
- All state is persisted so a process death restores the share until its expiry.

## 5. Receiver Experience

- Share status card in the Room and chat, and a Location screen.
- Map: a bundled coarse world map (countries, regions, major roads and cities) always available offline, plus optional detailed regions the user imports as offline map files. Region download, if offered, is a user-initiated exception to the egress allowlist, off by default, uses a host the user chooses, and is never active during sharing. Without detailed data the screen falls back to a clean radar-style view with distance and bearing.
- Shows: partner marker with accuracy circle, freshness ("12 seconds ago"), speed and direction if shared, battery if shared, distance and straight-line bearing from the user, and a bounded trail of the last points held in memory.
- No navigation is offered inside the app; an "Open in another maps app" action is available only on explicit tap and passes coordinates to the system (the user is warned that the other app will see them).
- When the share expires or is stopped, the screen shows the final status, then wipes the stored last-known point and trail.

## 6. Places and Arrival Alerts (P1)

Saved places (Home, Work, Gym, Hotel, Airport and custom) are stored locally on each phone with a radius. The sharer can opt in per place to send "Arrived" and "Left" cards to the partner; geofence evaluation happens on the sharer's phone only. Place names shared are only what the sharer chooses to label. The partner never receives the full list of saved places.

## 7. Safe Walk (P1)

1. The sharer picks a destination (saved place or dropped pin) and an expected arrival time, or a deadline.
2. Live sharing starts at chosen precision until arrival.
3. On arrival within the radius, the app sends "Arrived safely" and ends the share.
4. Periodic check-in prompts: "Are you okay?" with a countdown; if the sharer does not respond, the partner is alerted.
5. **Non-arrival alert:** if the deadline passes without arrival, or updates stop for more than a threshold while the share is active, the partner's phone shows a prominent alert with the last known position and time, and a one-tap call.
6. Alerts can be received only if the partner's phone is listening (see section 9).

## 8. SOS (P1)

A deliberately hard-to-trigger control (hold three seconds, with a haptic ramp and a cancel countdown) sends an urgent alert with a high-frequency location burst for ten minutes. The sharer's phone also offers to dial the local emergency number with one tap. The app states clearly that it is not a replacement for emergency services and that delivery depends on connectivity.

## 9. Companion Link (always-listening mode, optional, recommended for safety)

Without a server there is no push channel, so alerts and calls can reach a closed app only if the phone maintains a light connection. **Companion Link** is a foreground service that keeps a low-power subscription to the partner's sealed mailbox topic with long keep-alive intervals. It enables: ringing for incoming calls, SOS and non-arrival alerts, pulses, and "can you talk" pings. Costs and limits: some battery use (measured and displayed in the app), vendor battery managers may kill it (guidance and detection included), and public broker outages break it (multiple brokers in parallel). The app never pretends this is guaranteed delivery.

## 10. Privacy and Anti-Abuse Protections

- No silent start, no hidden indicator, no "stealth" option, no way for one partner to enable sharing on the other's phone.
- Both partners can see on one screen whether any sharing is active in either direction.
- Sharing sessions and requests appear as system lines in the chat history without coordinates.
- Coordinates are never written to logs, crash records, diagnostics or notifications.
- Stopping is immediate and final: the sender stops sampling and clears retained broker data; the receiver deletes its copy.
- Settings offer "Pause location features" and "Never accept location requests".
- Trip logging (P2) is opt-in per share and stores a local, encrypted path in the journal.
- Wipe and revoke flows end all shares.

## 11. Data Model Additions
See DATA_MODEL.md: LocationShare (direction, share identifier, mode, precision, start, expiry, state, last sequence, last point, reminders), Place (name, coordinates, radius, notify flags), SafeWalk (share reference, destination, deadline, state).

## 12. Requirements

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-LOC-1 | Share live location with presets and custom durations up to seven days, with extension and instant stop | P0 |
| FR-LOC-2 | Precision choices (exact, approximate, city) | P0 |
| FR-LOC-3 | Request location from partner with accept and duration choice | P0 |
| FR-LOC-4 | Share once snapshot | P0 |
| FR-LOC-5 | Live path plus mailbox path with sealed, ratcheted updates and freshness display | P0 |
| FR-LOC-6 | Persistent sharer notification and visible status on both phones; daily re-confirmation for long shares | P0 |
| FR-LOC-7 | Bundled coarse offline map, radar fallback, optional imported detailed regions | P0 coarse and radar, P1 imported regions |
| FR-LOC-8 | Find each other mode | P1 |
| FR-LOC-9 | Places and arrival alerts | P1 |
| FR-LOC-10 | Safe walk with non-arrival alert | P1 |
| FR-LOC-11 | SOS with location burst | P1 |
| FR-LOC-12 | Companion Link always-listening mode with battery reporting | P0 (it also enables call ringing) |
| FR-LOC-13 | Trip logging to the journal | P2 |

## 13. Acceptance Tests

1. A 1-hour share ends exactly on time on both phones, with no further data transmitted afterwards (traffic capture) and the receiver's stored point wiped.
2. Share survives process death and reboot until expiry; ends cleanly if the user denies permission mid-share.
3. Approximate precision never exposes the exact coordinate in any payload (inspect decrypted test payloads).
4. Mailbox path delivers a "last seen" update to a partner who opens the app later; retained data cleared at share end.
5. Replayed or old-sequence updates are ignored; updates from a non-active share are rejected.
6. Non-arrival alert fires on the partner phone within the configured window when the sharer's phone goes offline mid-walk (with Companion Link on).
7. Coordinates appear nowhere in logs, crash records, notifications or diagnostics.
8. Battery below 15 percent reduces sampling and informs both partners.

## 14. As Built (Part 1, M9E, ADR-106)

What part 1 builds, and what it leaves for later. Where this section and the sections above differ, this one describes the code; the sections above remain the target.

**Built.**
- **Share live location** with presets 15 minutes, 1 hour, 4 hours, 8 hours, 24 hours and Until midnight, or a custom length in 15-minute steps; at most 24 hours from the start, extend included (no daily re-confirmation yet, so nothing longer is offered). Extend and one-tap Stop at any time.
- **Precision** per share and changeable mid-share: Exact, Approximate (600 m cells) and City only (16 km cells). A phone that allows Nook only approximate location never shares Exact. The guarantee, precisely (ADR-106 amendments 1 and 2, backed by property tests in `PrecisionTransformTest`):
  - **A stateless partition with secret edges.** The cell a place falls in depends only on the place and the pairing's key, never on what came before, so a running share and a new one put the same place in the same cell. The grid's position comes from HKDF over the pairing's 16-byte seed and is not secret from the partner (shared points reveal where cell centres lie). Each edge between two neighbouring cells is then moved by its own secret amount, up to 0.2 of a cell either way (120 m for Approximate), also from HKDF over the seed, one shift per edge whichever way it is crossed.
  - **Bounded.** The shared point is the centre of the person's cell: never more than 594 m from the true point for Approximate (15.8 km for City). That bound is the accuracy sent, and the copy says "within about 600 m" ("about 16 km").
  - **Stable.** Every update from within one cell is the identical point, so repeating or averaging updates tells the partner nothing more. The grid is kept per pairing, not per share, so many shares from one place give the same point.
  - **What a change of area shows, honestly.** When the shared point changes, the partner learns that the person crossed that cell's edge. They do not know where that edge lies, only that it is within a 0.4-cell band (240 m for Approximate), until they have watched it crossed or stood on: an edge the person crosses or stands near often can be learned, edge by edge. Someone standing right on an edge can be shown alternating between two cells. Before a change is shown, the previous cell stays shown for a fresh random 0 to 3 sampling windows (0 to 90 seconds for Approximate), as long as that keeps the bound, so the moment of the change says less about the moment of the crossing. Over a long straight trip at a steady speed, many changes together can still narrow the path. The copy says: "Your partner can see when you move into another area, a little after you do. If you stay right at the edge of an area, it can switch back and forth."
  - **No motion tells.** Approximate and City use one fixed interval (30 seconds and 5 minutes) whether the person is still or moving, so the update rate and the announced window say nothing about motion; their fix age is always 0.
- **Share once** (a single snapshot the partner keeps for one hour) and **Request** (the partner accepts, choosing duration and precision, or declines). Share once shows no notification: the Location screen in front is its indicator, and leaving that screen stops the reading at once.
- **Sampling** through the platform location manager only (GPS and network providers; never Play Services): 1 second when fast, 2 seconds walking, 5 seconds otherwise; 15 seconds after 2 minutes stationary and 60 seconds after 10; exactly 30 seconds for Approximate and 5 minutes for City, whatever the motion; below 15 percent battery (not charging) four times slower, at least 10 seconds, and both phones show it. Jitter smoothing never reports better accuracy than the platform.
- **The indicator.** A foreground service of type location, started only from a visible Nook screen, with a persistent notification: "Sharing your location with your partner", "Until 18:30", and a Stop action. Positions are read only while that notification is verified on screen and a session with a partner that speaks location exists. "Verified" means checked, every second and before every update: notifications are on for Nook, the location channel is not blocked, and the notification is among Nook's active ones; starting the service is not enough. A share does not start or resume, and a running share ends (Stop, reason Unavailable), when no notification can be shown, and the Location screen says why. From Android 14 the notification can be swiped away: it is then posted again at once (its delete intent, and the check every second), and nothing is read or sent until it shows again; the share is not ended by a swipe (Stop ends it). Discreet mode never hides it: the title becomes "Location sharing is on", hidden on the lock screen. An in-app banner shows on Our space and in the conversation on both phones while any share runs, with Stop for one's own share.
- **The receiver.** A status card on Our space and a Location screen: a radar (this phone at the centre; the partner at their distance and bearing, with their accuracy circle and the in-memory trail of up to 64 points), the precision and accuracy, freshness ("Updated 12 seconds ago"), and "Location turned off on your partner's phone, or it is out of reach" after one missed window plus 10 seconds. The radar needs "Use my position for distance" (off by default; read on this phone only while the screen is open, never sent); without it the screen says why it cannot show distance. "Open in another maps app" only on an explicit tap, after a warning that the other app will see the location. No map tiles and no network.
- **Ending.** At the end time both phones end the share independently; the sharer sends Stop, and the receiver wipes the point and the trail and shows the final status. Both deadlines are checked against the boot clock (which counts deep sleep) every second, on every fix and before every update, so a timer that paused in deep sleep never lets a share outlive its end, nothing is sent after it, and an ended share cannot be extended back to life. "Stop seeing" on the receiver wipes its copy at once and ends the share on the sharer's phone.
- **Stops are final and delivered.** Stopping writes to a small ledger outside the database (app-private preferences, AES-256-GCM under its own no-auth Keystore key, `nook_location_ledger`), which works while Nook is locked: the share's live mark is removed and its Stop is owed, before anything else. If that write fails, the ledger is erased (the file deleted, or if that fails its key destroyed), so an older live mark can never survive a stop, and the process also remembers the stopped share and refuses it. A ledger that cannot be read just now is never taken as empty and never written over (a new share is refused until it can be read), except by a stop, which erases it; one that can never be opened (tampered with, or its key gone) is erased and taken as empty. Every owed Stop, the sharer's and the viewer's "Stop seeing" alike, is retried within the session while the channel refuses it (1 second, doubling to 32 seconds), and sent again at every new session until the share's own end, kept across a process death; a viewer also remembers the shares it stopped seeing and refuses them. A Stop from the viewer also ends a share that is interrupted, or still only marked because storage is locked. At most 8 owed Stops and 8 refused shares are kept. If a Stop never arrives, the receiver still wipes at its own deadline.
- **Persistence and interruption.** Only the own share's identity, precision, start, end and first reserved sequence are written (an encrypted setting row), and the ledger holds the live mark (share id, the highest reserved sequence and the boot-clock deadline), the owed Stops and the refused ids. Sequences are reserved 256 at a time in the ledger, so a share keeps sending while Nook is locked; if a reservation cannot be recorded, nothing more is sent. **A share is never resumed by itself after Nook's process ends** (ADR-106 amendment 2): at the next unlock it shows as "Your location sharing was interrupted. Resume sharing?" with Resume and Stop, on Our space, in the conversation and on the Location screen. Nothing is read or sent until the person taps Resume, which goes through the same checks and the same notification as a new share; Stop ends it for good; with no answer it ends at its time. If Android records that the person stopped Nook (force stop in Settings, or the Task Manager stop, Android 11 and later), the share ends outright and its Stop is owed. The time left is the smallest of the wall-clock remainder, the share's own length and, within the same boot, the boot-clock deadline (so moving the wall clock back does not lengthen it; across a reboot with the clock moved back it can, up to the 24-hour cap). No coordinate is ever written, logged or put in a notification or chat line.
- **Switches** on the Location screen: "Pause location features" (ends the own share, declines requests; the partner's share can still be seen), "Never accept location requests", "Use my position for distance". "Pause all sharing" pauses location too.
- **Chat lines** without coordinates: started, ended, shared once, asked, on each phone's own history only.

**Not built in part 1.**
- The mailbox path (FR-LOC-5, acceptance test 4): updates arrive only while both phones are connected, and the screen says so.
- Shares longer than 24 hours, the 12-hour reminders and the daily re-confirmation; "Until I stop".
- Speed, direction, battery level and altitude extras; Find each other; Places; Safe walk; SOS; trip logging; maps (coarse world map and imported regions).
- Background location ("Keep sharing when the app is closed"): never requested. A share whose process died samples again only once Nook is opened.

**Security review fixes (ADR-106 amendment), covered in `LocationReviewTest`, `ShareLedgerTest` and `PrecisionTransformTest`:** a share stopped while Nook is locked never resumes after a process death, even when the ledger cannot be written; nothing is read or sent without a verified notification (restore with notifications off, a channel blocked mid-share, a notification swiped away); deadlines hold through deep sleep on both phones; owed Stops are retried with backoff and kept across a process death; sequences are reserved while locked; a moved wall clock does not lengthen a resumed share; and the precision guarantee above.

**Security re-review fixes (ADR-106 amendment 2), covered in the same tests:** a failed ledger write that keeps the old file is erased so the stop holds; no automatic resume after a process death (the interrupted card), and a force-stopped share ends; the stateless partition with secret edge shifts and the random crossing hold; a viewer's Stop ends an interrupted or only-marked share; refused shares are checked on every update; an unreadable ledger is retried, never overwritten; one fixed interval for coarse shares; owed Stops resent each session until the share's end; nothing is read past a share's deadline, and Share once stops reading when the screen leaves.

**Acceptance tests covered in JVM tests:** 1 (ends on time on both phones, nothing sent afterwards, the receiver wipes), 2 (survives process death until expiry, ends cleanly on a revoked permission), 3 (Approximate and City never carry the exact point), 5 (replayed, older and ended updates are ignored), 7 (no coordinate in logs, rows, lines, state text or the notification's inputs) and 8 (low battery slows sampling and both phones show it). Not verified on emulators or real phones.

## 15. As Built (Part 2, M9E, ADR-117)

What part 2 adds to section 14; everything section 14 guarantees still holds (a verified indicator, the sealed share ledger, no automatic resume, the stateless precision partition, boot-clock deadlines, no coordinates in logs or notifications). Where this section and sections 1 to 13 differ, this one describes the code.

**Built.**
- **The mailbox path (FR-LOC-5, acceptance test 4).** While the phones have no session, this phone's own share goes to the partner's mailbox, sealed with the **mailbox ratchet** (a one-time key per update, never a static key) as mailbox kind 14, Location: one padded 64-byte location payload (a Live update or a Stop, nothing else) inside the mailbox's fixed 256-byte plaintext and 377-byte frame, so every location frame a broker sees has one size. Brokers never see a position, but they do see: the sending phone's network address on every publish (like any internet service), which gives its approximate location (ISP or city level) and shows when it changes network; when each update goes and how often (with Exact, the rate shows moving or still); and, because only location is ever published with the MQTT retain flag, which mailbox frames are location updates and, from the retained Stop and the empty retained clear, exactly when a share ends. The switch's copy says this plainly (CLAUDE.md rule 20).
  - **Only when all hold:** the share runs with its verified notification; no session at all (a session whose location channel was closed for misuse, or whose Caps have not arrived yet, pauses the share: it is never moved to the brokers while the phones are connected); this phone's switch **"Keep updating when not connected"** is on (off by default: the timing of a share reaching public brokers is something to choose, CLAUDE.md rule 11); the partner's last session announced Caps bits 31 and 33 (it speaks it) and 24 (its Companion Link was on, so something listens); and this phone is unlocked, checked before every send (its lock screen shows or it is locked: nothing goes; unknown counts as locked), on top of the mailbox's sending key, which needs an unlocked device on Android 9 and later (ADR-067; on Android 8 the engine's own check is the only control). While locked nothing goes, not even the mailbox Stop; the partner sees the last update and its age.
  - **Rate.** Exact: every 30 seconds in a vehicle, 60 seconds otherwise while moving, 3 minutes after 2 minutes still, 5 minutes after 10. Approximate every 3 minutes and City every 5 minutes, fixed whatever the motion (no still-or-moving tell). Low battery four times slower, as on the live path. After 512 Exact updates in a UTC day, every 5 minutes for the rest of the day, so location never crowds out call invitations on the mailbox chain.
  - **The latest update is retained** on each broker that supports MQTT retained messages, with the broker's own expiry set to the share's time left: a broker drops it by itself at the end at the latest. At every end (Stop, the end time, a missed confirmation, unavailable, the switch turned off, an interrupted share that ends) the Stop is first published as the **retained message in place of the update** (with no session, the switch on and the phone unlocked), kept as long as the update it replaces could be, so a broker that misses the clear hands out a Stop, never a stale position; then it is **cleared** with an empty retained message. **Clearing is per broker:** for each topic, every broker a retained message was sent to (less any that said it keeps no retained messages) must take the clear before the topic counts as clear, so one broker's clear never stands for another's and a broker that keeps nothing never counts. A broker that was down keeps the clear owed, retried (5 seconds doubling to 5 minutes) until it comes back and takes it or the message's own expiry has passed (25 hours at most). **Owed clears survive a process death** (ADR-117 amendment 2): before every retained send, the topics it may leave a message on (as brokers see them; never a key) and every configured broker are written to the sealed location ledger, or the send does not go; after every clear the ledger keeps only what is still owed; and every start of Nook's process owes those again (the location engine is created at start, off the main thread, with no screen needed), whatever day they are from and even while the phone is locked, besides today's topics on every broker. The ledger and the mailbox keep the same number of owed topics (8) and replace, never merge or truncate, each other's lists; a retained send that would need more is refused. A clear kept under another broker list (the list was edited, and broker ids are positions in it) is owed by every configured broker. A Stop whose retained copy cannot be kept for a clear still goes once, not retained. An owed clear is given up only by the boot clock within a boot (a wall clock moved forward never forgets one), after a reboot by the wall clock, at most 25 hours on; it is never forgotten to make room (a retained send waits instead). An update already on its way when the share ends is waited for, so the Stop and the clear always come after it, and no update of an ended share is sent afterwards. The foreground service is not kept running for the clear (its notification would say a share runs); the ledger and each broker's own expiry cover a process that ends.
  - **The receiver** gets mailbox messages through its Companion Link (which must be on: "Ring when Nook is closed"), up to a day old, and keeps the same rules as the live path: only from a partner whose last session announced bit 33; dropped when its time left ran out before it arrived (measured from its send time), when its sequence is not above the last one, or when its share ended or was refused here. Shares that ended here (a Stop by either path, expiry, "Stop seeing", or a new share replacing it) are kept in the ledger (the last 8, at most 8 days), so a late or withheld mailbox update for one is refused after a restart too. It is shown with its age: **"Last seen 4 minutes ago"**. Messages that arrive while storage is locked wait in memory (at most 4) until the pairing can be checked. A session takes over at once, with higher sequences.
- **Shares up to 7 days (section 2.1).** Presets 3 days and 7 days, custom up to 7 days, extend up to 7 days from the start. A share runs at most a day past its start or its last **confirmation**: from 12 hours after either, the notification's text becomes "Reminder: still sharing. Open the app and tap Keep sharing by 18:30, or it ends then." with **Open to keep sharing** beside Stop, which only opens Nook behind its lock (and the phone's); the confirmation itself is the banner's or the Location screen's **Keep sharing**. Confirming adds a day of sharing, so it is refused while Nook is locked or the phone is locked (nobody holding a locked phone extends a share from its lock screen), and counts only while the notification is verified on screen and once the ledger holds the new deadline. Stop needs none of this, as it only reduces sharing. Missed, the share ends at that deadline with Stop (Expired), and the screen says why. The deadline is on the boot clock and in the ledger, so a restart never resets it; **resuming an interrupted share is not a confirmation**. The partner is told the confirmation deadline as the share's end until each confirmation moves it on, so its copy is wiped then even if the Stop is lost.
- **Find each other (FR-LOC-8).** One person asks; nothing is shared until the other agrees with a tap. Each phone then shares **Exact** for at most **15 minutes**, every second (every 2 on low battery), over the live path only, with its own persistent notification. The screen shows an arrow towards the partner (drawn from north, with an N mark: Nook has no compass reading), the distance, and "Getting closer" or "Getting farther" with a haptic for each change of 5 m or more; no haptic and no arrow animation with reduce motion. Either Stop, either end, a dropped connection, or a notification that cannot be shown **ends it for both**: each phone stops its own Find share and asks the other to stop theirs. A Find update from any share that was not agreed is refused; an unanswered invitation lapses after 2 minutes; "Never accept location requests" and the pause decline it. A Find share never resumes after a process death. It cannot run beside a live share.

**Not built in part 2.** Speed, direction, battery and altitude extras; the coarse world map and imported regions; places; Safe walk (acceptance test 6); SOS; trip logging; "Until I stop"; a compass-relative arrow; a separate, audible reminder notification.

**Acceptance tests covered in JVM tests:** 4 (a "last seen" update from the retained latest reaches a partner who opens the app four minutes later, and the retained data is cleared at the end and at expiry, on every broker: with two brokers and one down during the clear, the clear stays owed until that broker comes back and takes it, also across a process death and on another UTC day (the ledger names it); a broker without retention never counts as a clear; a Companion Link that opens the retained message before the location engine runs keeps it for the engine), plus part 1's 1, 2, 3, 5, 7 and 8, now also on the mailbox path where they apply (the receiver's drops, no coordinate in the notification's reminder). Not verified on emulators, real phones or the real public brokers.
