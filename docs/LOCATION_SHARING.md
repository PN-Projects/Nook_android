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
2. **Mailbox path:** when no peer session exists, updates are sealed and published through the rendezvous brokers to the partner's room subtopic, at an adaptive low rate (30 to 60 seconds while moving, 3 to 5 minutes when stationary), with the latest update retained on the broker where supported so the partner sees "Last seen 4 minutes ago" when they open the app. Retained updates are cleared when the share ends. Brokers see only ciphertext, size and timing.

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
