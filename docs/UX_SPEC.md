# UX SPECIFICATION — Nook

Design intent: an intimate, calm, premium space for two people. It works like the messengers people already know (ADR-074: the conversation is home, calls are in its header, bubbles carry their time and ticks), but it looks like Nook, not like any of them, and not like a Material default. It should feel like a dimly lit room: warm, quiet, confident, with motion that is soft and purposeful. Avoid stock gradients, avoid emoji-heavy chrome, avoid anything that reads as templated or machine-generated.

Note: COUPLE_UI_AND_ASSETS.md extends this specification with the couple identity system, themes, couple components and the full asset catalog and takes precedence for visual identity decisions. STICKERS.md and COUPLE_FEATURES.md define the screens for those features.

## 1. Visual Language

### 1.1 Palette (dark first; a light theme is P2)

| Role | Hex | Use |
|------|-----|-----|
| Ink (background) | #120F14 | App background |
| Surface | #1A161D | Cards, sheets |
| Surface raised | #231E27 | Elevated panels, composer |
| Hairline | #2E2833 | Dividers, outlines |
| Text primary | #F1EBF2 | Body and titles |
| Text secondary | #A99FAE | Captions, metadata |
| Ember (primary accent) | #E8795C | Primary actions, my bubbles accent |
| Rose (secondary accent) | #D95C8A | Reactions, hearts, partner accent |
| Moss (success) | #6FB08A | Verified, connected |
| Amber (warning) | #E3B04B | Degraded link, unverified |
| Danger | #E0534F | Destructive, cover, wipe |

Contrast: every text pair must meet AA; verify with an automated contrast test over the token table.

Derived tokens (ADR-085):
- **On accent**: black or white, whichever contrasts more with my accent. It is used for text and icons on accent fills (switch thumbs, badges, avatars).
- **On media**: #F4F1EC, for text and icons over photos, video and the player.
- **Scrim**: black at 56 percent, behind sheets and menus, and under media controls.

Every Material colour role is mapped onto these tokens, so no Material component (menus, dialogs, switches, progress) shows Material's baseline palette.

### 1.2 Typography

Bundled fonts only (no downloads): a humanist sans for UI and a soft serif for display moments (room title, countdown, empty states). Type scale on a 4 dp baseline; respect system font scaling up to 200 percent without clipping.

### 1.3 Shape and Motion

- Corner radii: 20 dp for sheets and cards, 14 dp for inputs, full pill for chips and bubbles.
- Structure (ADR-085), messenger conventions with no third-party branding:
  - **Screen header**: 64 dp. Back, a one-line title with an optional subtitle, then trailing actions.
  - **Lists**: grouped rows on one rounded surface with a small accent section header above, and an optional caption footer.
  - **Rows**: at least 56 dp (72 dp with a second line), a 40 dp tonal icon circle, and a trailing chevron, switch or value. The whole row is the touch target, and a switch row is one TalkBack switch.
  - **Banners**: tonal cards with a status-coloured icon and edge; the text stays at AA.
  - **Badges**: pills at least 20 dp tall.
  - **Progress**: a 48 dp ring for media transfers, eased over 250 ms.
  - **Empty states**: the couple motif, a serif headline and a caption, never a bare line of text.
- Elevation expressed through surface tone, not drop shadows.
- Motion: 180 to 260 ms ease-out for most transitions; reaction animations 1.2 to 2 seconds with slight randomness; reduce-motion setting disables flourishes.
- Haptics: light tick on send, double tick on delivered partner reaction, soft pulse on partner kiss; all configurable.

## 2. Navigation Map

Lock Screen → Conversation (home, ADR-074). Its header holds the partner's avatar (the Us motif), name and presence line, a voice call and a video call button, and an overflow (Watch together, Shared photos and files, Settings). A tap on the name opens **Our space**: the Two Skies hero, connection quality, the next countdown (section 3.10), Watch together, Shared photos and files (the vault), Settings and any restore banner. Back returns to the conversation. Call and Watch are full-screen modes over everything. Pairing flows live under onboarding and Settings. An unpaired or unverified phone opens Our space, with pairing or verification as its main action.

## 3. Screens

### 3.1 Onboarding
Short, three steps: what stays private and what does not (plain language including IP address exposure and the screenshot limit); create identity; set app lock. No account creation anywhere.

### 3.2 Pair
Two paths: "Invite my partner" and "I have an invitation". The invite screen shows the QR, a copy-link action, an expiry countdown and a plain explanation to send it through any messenger. The join screen offers import from an image (the QR saved from the messenger) and paste; scanning with the camera is deferred (ADR-046). After connecting, the verification screen shows the Short Authentication String in large type with the instruction to read it aloud and confirm; the buttons are "It matches" and "It does not match" (the latter aborts and explains what to do). Unverified state is visible everywhere as an amber banner.

**Connection notice (ADR-051).** While the invite, joining and comparison screens wait on the network, one notice card explains a long wait:
- "Offline. Pairing continues when your phone is back online." appears at once when the phone has no network.
- "Can't reach Nook's connection helpers yet. Nook keeps trying. If this lasts, try Wi-Fi instead of mobile data, or the other way round." appears after 20 seconds online without any helper connection.
- The notice is announced politely to screen readers and disappears as soon as the cause does. It never ends the pairing.

**Secret fields (ADR-050).** The invitation field, and every future field that holds a secret, comes from the design system. It is masked at once and kept from autofill services: it never starts an autofill session, and its text menu offers only Paste. It asks the keyboard not to learn what is typed.

**Restore (M6B part 2a, ADR-072).**
- **Helping (the phone that kept the history).** Settings shows "Help your partner restore" with a one-line hint, only while the partner is Verified. It asks first, as a danger dialog: "Give your history to a new phone?", saying it is a full copy of the private chat, to do it only together or on a video call, and that the old phone will be blocked for good. Then the device credential or biometric prompt. The invite screen titles the code "Restore code for your partner's new phone", shows the warning "This will give the new phone a full copy of your private history.", and asks for the safety words on a live video call.
- **Restoring (the new phone).** The pair home page hints where to get a restore code. A restore code goes into "I have an invitation"; the joining screen reads "Restoring from your partner".
- **Progress.** While a restore runs, a banner at the top of the chat shows progress on both phones ("Sent 120 of 3,400 messages" or "Restored 120 of 3,400 messages. The newest come first.") with "Cancel restore". The new phone's banner also says what is not restored yet and what is never restored.
- **Chat lines.** The chat shows centred, quiet lines that cannot be replied to or reacted to: "Safety code changed: your partner restored their history" (permanent, on the helping phone), "History restored" and "Restore cancelled".

### 3.3 Our space (formerly Room)
Reached from the conversation header (ADR-074). A calm hero area: partner nickname, presence line (Offline, Online, In a call, Watching), connection quality, and one dominant Connect button that becomes Join when the partner is already waiting. Beneath: quick actions Start Call, Watch Together, Send Something. A small banner shows queued outgoing messages count. A diagnostics entry lives in Settings, not here. Once the partner is verified, a "Sealed letters" row (envelope icon) opens section 3.10 (ADR-089).

**Two Skies (M9A, ADR-092, COUPLE_UI_AND_ASSETS.md section 1.4).** With a verified partner, a card under the Us motif and above the call panel shows two skies side by side, 148 dp high: "You" and "Your partner", each with its local time (headline type, the phone's 12 or 24 hour choice), the weekday, and under the partner's the difference ("5 h 30 min ahead", "2 h behind", "Same time as you"). Each sky is a vertical gradient from the Two Skies palette for its local minute (night, dawn, day and dusk stops blended every minute, no network), with the sun by day and a crescent and five fixed stars by night; text is light ink at AA on every minute's sky. The clocks change on the minute boundary. Without the partner's shared zone their half is a quiet surface: "Time zone not shared" and "Their sky shows here if they choose to share their local time." Under the skies, one line: "Good time to talk now, until 9:30 pm your time", "Good time to talk: 7:00 – 9:30 pm your time", "No time in the next day when you are both usually awake.", or what is missing ("Set your usual sleep hours…", "Good times to talk show here if your partner shares their sleep hours."). Then "Your sleep hours" with Set or Change, which opens a dialog (secure flag inherited) with "Asleep from" and "Awake at", a time picker for each, Save (refused while equal), Clear and Cancel; it says the hours stay on this phone unless shared. A last quiet line says when the partner does not see this person's sky (local time not shared) or that sharing is paused. Each sky is one TalkBack element ("Your partner's sky: 2:12 pm, Thursday, 5 h 30 min behind"). Under reduce motion the sky changes colour without a fade.

**Thinking of you and Can you talk? (M9A, ADR-087).** Under the call panel, with a verified partner only, one card holds a 64 dp heart and a "Can you talk?" button. Tapping the heart sends a heart pulse; holding it opens a row of patterns (Heart, Heartbeat, Kiss, Knock, Hug) and choosing one sends it. One quiet line under them says what just happened: "Your partner sent a pulse" (announced politely), "Free to talk" in the success colour while the partner's shared window is open, "On its way. It arrives when you are both in Nook." while something waits, or a calm limit line ("That is a lot at once. Try again in a moment."). The cards follow, newest first: "Your partner is thinking of you (3 times)" with the pattern and when, the partner's answer ("Your partner can talk in 10 minutes"), each with Dismiss, and the partner's question with the four answers (Now, In 10 minutes, Later tonight, Can't today). A pulse arriving while the card is on screen makes the heart beat once (none with reduce motion) and plays a soft haptic; with Nook in the background only the neutral "New message" notification shows, at most once a minute.

**Check-ins and Call me when free (M9A, ADR-093).** Under the heart row, two buttons: "Check in" and "Call me when free". "Check in" opens a one-line optional note ("Add a note (optional)", 80 characters, no personalised keyboard learning) and the five kinds as buttons (Arrived safely, Home, Going to bed, Awake, Leaving now); one tap on a kind sends it and closes the chooser ("Not now" closes it without sending). While this person's request lasts, "Call me when free" reads "Take back", with the caption "You asked your partner to call when they are free. It lasts 12 hours, and ends when you talk." The partner sees cards among the others: a check-in ("Your partner is home", the note on its own line, and when) with Dismiss, and "Your partner would love a call when you are free" with Call (a voice call, asking for the microphone like the header's button) and Dismiss; it disappears when a call connects, when it is taken back, or after 12 hours. Arrivals are announced politely ("Your partner checked in"), with no haptic or animation. If the partner's Nook is too old to receive check-ins, the status line says "Check-ins reach your partner once their Nook is updated."

### 3.4 Call
Full-screen partner video with own preview as a draggable bubble that starts in the top end corner, stays on screen while dragged and settles in the nearest corner when let go (ADR-085). Over the partner's video the status pill and controls fade after four quiet seconds and a tap on the video brings them back; they never hide while covered, with the Quality Lab open, without partner video, or while TalkBack (touch exploration) is on, and the Cover chip never hides (FR-CALL-4: one tap). Controls are round icon buttons on a translucent bar at the bottom (each labelled for TalkBack): mute, camera, flip, speaker route, end (red, larger); cover stays the separate unmistakable tab. A voice call shows the partner's avatar large over the blended background, with the duration under the name. Cover is large and unmistakable. Low-data toggle in the overflow. Quality indicator is subtle (three bars). Landscape supported. While in a call, a pill at top shows duration and connection path (Direct or Relayed). **Live reactions (ADR-090):** while the partner's phone can show them, a round reactions button (a smile) sits at the end, above the chips; it opens the reactions tray above it (the six reactions of section 3.5, each a 48 dp target labelled for TalkBack, "Send a heart" and so on; press and hold, or TalkBack's second action "Send several", sends five in a row). The button and the tray belong to the controls: they fade with them, and the tray closes when they hide. Reactions float up from the bottom over the video and under the controls and take no touches.

**Call modes (ADR-096).** The one-tap Voice and Video buttons stay. "More ways to call" (a quiet button under Our space's Call button, and the long press or TalkBack second action of either header call button) opens a list dialog, "How do you want to call?": Voice call, Video call, Private video call, Sleep call and Movie night, each a 72 dp row with an icon and one line saying what it does. Movie night opens the Watch Together start (3.5).
- **Private.** A small "Private" chip with a lock beside the status pill (TalkBack: "Private call: no screenshots or screen recording on this phone until the call ends."). The secure flag holds for the whole call. An ordinary call shows a "Make private" chip among low data and quality; it is one-way until the call ends. Live reactions stay.
- **Sleep.** Its own near-black screen: "Sleep call" at the top in dim text, a large dim clock in the phone's 12 or 24 hour format, the call status, "End the call" with five selectable chips (No timer, In 30 min, In 1 h, In 2 h, In the morning) and "Ends in 1 h 05 min" when one is set, "The screen can turn off. Your call goes on.", then Speaker (64 dp), Mute and End (88 dp). The screen is not kept on, its brightness is turned right down while it shows, and on the earpiece the proximity sensor turns it off. Nothing moves; no reactions float here.

### 3.5 Watch Together

As built in M7 (ADR-075): "Watch together" in the conversation's menu opens the system picker; the partner's invitation card appears under the conversation header with "Choose my copy" and "Not now"; Sync mode only until M8; a running call shows as a pill (Mute, End) over the player. Player gestures follow ADR-074 item 5.

**Start flow:** Choose file (system picker) → App inspects file (name, duration, audio languages, subtitles) → Choose mode (Stream from my phone, or We both have this file; the app recommends Sync if the file is large relative to measured uplink) → Partner receives a clear invitation card showing the title and mode → Both press Ready → Countdown 3-2-1.

**Player screen (landscape primary):**
- Video fills the screen; controls auto-hide after 3 seconds and return on tap.
- Top bar: title, connection quality, audio/subtitle button, overflow.
- Center cluster: play/pause, 10-second skip back and forward; scrubber with buffered range and the partner's playhead shown as a small rose marker.
- Bottom row: mic mute, camera bubble toggle, reaction tray, text-on-screen compose, volume mix slider.
- **Reactions:** a tray of six reactions (heart, kiss, laugh, fire, tear, blush) plus a custom favorite. Tap sends one; press and hold sends a stream. They float up from the bottom with gentle wobble, partner reactions in rose, mine in ember. The receiver gets a haptic.
  - As built (ADR-090): the reactions button sits in the top bar before the tracks button, shown only while the partner's phone can show reactions; the tray opens just under the top bar at the end, clear of the centre transport buttons in either orientation, and closes when the controls fade or the screen is locked. The custom favourite is not built yet. At most 12 reactions show at once (the oldest leaves first); each lives 1.2 to 2 seconds. Mine and the partner's sit on a soft halo in my accent and the partner's. A partner's reaction ticks the haptics lightly (at most every 250 ms) and TalkBack says it politely ("Your partner sent a heart", at most every 2 seconds). With reduce motion on (Nook's setting or the system's animations off) a reaction appears in place and fades, without rising, wobbling or popping. Reactions are live only: never stored, never in the chat history, never in a notification; a reaction sent while the partner is not looking is simply missed.
- **On-screen text:** tap the chat bubble icon, a single-line field slides up over the video (secure keyboard flags apply), send puts the text as a pill near the lower third on both screens for six seconds.
- **Partner bubble:** a draggable circular or rounded-rectangle live video; double-tap to enlarge; hide with a swipe.
- **Tracks sheet:** two tabs, Audio and Subtitles, listing languages with human names; selection is local; a "Match [partner]" action sends the hint.
- **Sync indicators:** small, unobtrusive state chips: "Waiting for [partner]…", "Syncing…", "Both in sync".
- **Errors:** link too slow banner with an offer to switch to Sync mode, or to lower the host cap.

### 3.6 Chat
Conversation view (ADR-074). Header: back to Our space is not needed (the conversation is home); the avatar and name open Our space; voice and video call buttons; overflow. List: date pills between days; bubbles tailed on the last of a run, runs grouped by author within two minutes; time and my delivery ticks inside the bubble at the bottom right; a jump-to-newest button with the unread count when scrolled up; swipe a bubble right to reply. While the list moves (and for a second after) the day of the oldest message on screen floats at the top as a date pill. Reactions show as a small pill overlapping the bubble's lower edge on its author's side (TalkBack speaks them with the time). A reply's quote is tappable ("Show the original message"): the list scrolls to the original when it is loaded and lights its row briefly. Bubbles are at most 78 percent of the window's width, capped at 320 dp (ADR-085). Composer: attach (photo picker, Nook's camera, voice note, document), a growing filled text field with the sticker button inside it, and on the right the microphone when the field is empty or send once there is text. Voice notes (ADR-091): hold the microphone to record and release to send; slide left to cancel; slide up to lock and record hands-free, with Cancel and Send; a pulsing red dot (steady with reduced motion) and the elapsed time replace the field while recording; a tap too short to record shows "Hold the microphone to record, then let go to send"; TalkBack's activate and the attach menu start a hands-free recording. a reply or edit strip above it with the quoted text (never a protected message's) and a close button; the per-message screenshot chip shows whenever a new message can be written or recorded; while a voice note records, "Encrypted for [partner], who you verified" shows above the strip, with the best-effort caption when the note is protected. A view-once voice note from the partner keeps the "tap to view" tile and opens in the viewer. The disappearing timer and media choices live in the header's overflow. Bubbles are tonal, not saturated. Attachments appear as blurred thumbnails until accepted or opened. A voice note that is on this phone plays inline (ADR-091): a 48 dp play and pause button, waveform bars that fill with progress (tap or drag to seek; a slider for TalkBack), the elapsed or total time, and a 1x / 1.5x / 2x speed chip while it is loaded. One note plays at a time, and it pauses when the screen pauses, a call starts, or Nook locks or is covered. A protected note asks for a fresh lock first, like the viewer. The viewer is full screen on black with a close button at the top start; photos zoom with a pinch (up to 5x) or a double tap (2.5x at the tapped point, again to return), pan within their edges while zoomed, and a swipe down at normal size closes the viewer while the backdrop fades (ADR-085). View-once appears as a sealed card with a single tap to open and an immediate countdown. Tap or long-press a message for reply, react, copy, edit and delete; TalkBack offers Reply as an action. The actions open as a card (ADR-085): the six quick reactions in a pill row on top (the one already chosen sits in a filled circle; tapping it removes it), then each action with its icon, delete last in the danger colour. A visible "Waiting for [partner]" status shows when messages are queued.

### 3.7 Vault
Grid of photos and videos with filters (Sent, Received, Videos, Voice). Multi-select for secure delete or export. Opening a view-once or sender-protected item secures the window (other items follow the screenshot setting, ADR-059); opening any item requires the lock to be fresh within the configured window. The vault never appears in the system gallery.

### 3.8 Settings
Layout (ADR-085): a top bar with Back and the title (no Back button at the bottom), then grouped row lists: Partner (status, helping a restore, removing the partner as a danger-coloured row), Privacy, Sharing, App updates, Connection.
"Sharing with your partner" (COUPLE_FEATURES.md section 4, ADR-092) starts with **Pause all sharing** (off by default): on, every shared item stops at once (presence included), the rows under it keep showing the person's own choices, greyed out and not changeable, so the person sees what turning the pause off shares again, and the local time and sleep hours are taken off the partner's phone at the next connection; its explanation says that countdowns saved with "Show my time zone" keep the zone until they are edited, and that the switches that are on start sharing again when it is turned off. Then **Local time and time zone** and **Sleep hours** (both off by default, each with a short explanation; sleep hours are sent only with the local time; the local time's explanation says that turning it off takes the zone off the partner's phone at the next connection but that countdowns saved with "Show my time zone" keep it until edited; both say that removing the partner turns them off, ADR-092 item 10), followed by typing and read receipts, online presence, write alerts and early texts.
Sections: Privacy and Security (lock, "Allow screenshots and screen recording" (ADR-059), notifications, discreet mode, panic gesture, pause incoming media); Connection (STUN, TURN, brokers, relay-only mode, "Ring when Nook is closed" (the Companion Link, ADR-067: off by default; while it is on and on Android 9 or later, "Receive short messages while Nook is closed" (ADR-086, off by default; when a kept message says more waits, the conversation shows the quiet notice "More from your partner arrives when both phones are online" until the next session) says that the partner must also turn on sending, that short texts then wait on the phone sealed so that they cannot be read back while the phone is locked, though they skip Nook's own lock, until Nook is next opened, that the partner learns it is off only at the next connection, which messages never come this way, and that turning it off erases what waits; turning it on asks for notifications; it shows whether it runs, connected brokers, the time of the last mailbox message, whole-phone battery use per hour and a link to the battery settings; turning it off erases its receiving keys, and turning it on takes effect after the next call or chat with the partner; the conversation shows a one-time compact banner under its header that offers it, says what it costs in one line with the full explanation (including that the partner's phone is told alerts are on) behind Details, and offers Turn on and Not now, where Not now hides it for good; it hides while the keyboard is open and while a restore banner shows, and the banners and notices under the conversation's header together take at most 40 percent of the window and scroll beyond it, ADR-083, ADR-085), health checks, diagnostics); Calls and Watch (default controller policy, ducking, default bitrate cap); Appearance (reduce motion, text size); Backup; Partner (verification status, revoke, re-pair); Danger zone (wipe this phone). The signature fingerprint and the app version are shown at the bottom.

### 3.9 Lock Screen
Neutral, minimal, biometric prompt with device credential fallback; no partner name or last message shown.

### 3.10 Countdowns and special dates (ADR-088)
Our space shows a **Next countdown** card under the call panel while the partner is verified: the countdown ring (days in serif type in the centre, the part of today gone as an arc in the couple's blended gradient with a small heart at its end), "Next countdown", the title, how long ("Tomorrow", "In 12 days", "In 3 days and 5 h", "In 4 h 20 min") and when. With nothing ahead it is a quiet row, "Countdowns: Add a date to look forward to". The whole card opens **Countdowns**.

Countdowns: a top bar with Back, the title and New; rows of rounded cards, each with a small ring, the title, how long and when, ordered today first, then upcoming by when they begin, then a "Passed" section (most recent first); a footer saying the list is shared and that the later of two changes made apart is kept. Empty, it shows the couple motif, "Something to look forward to" and "Add a countdown". A tap on a row edits it.

The editor replaces the list (Back returns): Title; "Every year" (birthdays and anniversaries, with the February 29 rule stated) and then "Count the years", or "All day" ("Starts at midnight wherever each of you is"); Date and Time rows that open the system-styled pickers in secure dialogs; for a moment only, "Show my time zone", off by default, whose line says that it shares the person's time zone with this countdown; Save; and Delete (danger style, confirmed: "It goes from both phones the next time they connect"). Problems show as a calm banner at the top ("Give it a title.", "Unlock Nook to change countdowns.", "Your partner removed this countdown."). The ring's arc eases in, and is drawn at once with reduce motion.

### 3.11 Sealed Letters (ADR-089, COUPLE_FEATURES.md C1)
Reached from Our space. The top bar has back and a pencil ("Write a sealed letter").
- **For you.** Each letter is a card with the envelope: a card-coloured body, a flap in the couple's blended accent and a wax seal in the partner's accent, drawn from tokens. A sealed letter shows "A sealed letter" and a countdown ("Opens in 2 days, 4 hours"). The countdown ticks every second in the last hour and every 30 seconds before. A sealed letter never shows its words. When its time comes it reads "Ready to open" with an Open button. Opening folds the flap up and breaks the seal in about 0.8 seconds (no animation under reduce motion), then the card shows the words in the handwritten letter face with "Sealed until …" and a delete action ("Delete from both phones", confirmed).
- **From you.** Each letter you sent shows its words (two lines), "Opens …" or "Opens …, their time", and Take back (confirmed: "It goes from your phone now and from theirs the next time you are both online. If its time comes before then, they may read it."). Once its time may have come anywhere (a moment: that instant; a local time: when it comes in UTC+14; five minutes early to allow for clocks), the action reads "Delete from both phones" (confirmed: "… Its time may have come, so they may already have read it."): the sender's phone never learns whether a letter was opened, so it never promises they did not see it.
- **Notices.** A rewound clock shows "Your phone's clock went back. Sealed letters wait until the time looks right again." A clock moved ahead shows "Your phone's clock moved ahead. Sealed letters open at their real time." Both are informational banners, never alarms.
- **Empty state.** The motif, "Nothing sealed yet", "Write something now that opens later, at a time you choose.", and Write a letter.
- **Writing (a page, not a window).**
  - The letter field (no keyboard learning, no autofill).
  - An "Opens" group: the day (today to five years ahead), the time, and "In their time zone", on by default: "Opens at this time wherever they are." Off: "Opens at this exact moment, by your clock, for both of you."
  - One honest line: "It goes to their phone the next time you are both online and stays sealed there until then. A gentle lock, not a safe: their phone holds the letter."
  - Seal it.
  - The day and time pickers are dialogs that inherit the window's secure flag. Problems (too long, time passed, too many waiting) show as a calm banner with OK.
- **Notification at reveal.** "Something for you", with no text, name or count. It is private on a secure lock screen and never shown while Nook is in front or when notifications are hidden.

### 3.12 Shared Lists (ADR-094, COUPLE_FEATURES.md D1)
Reached from Our space ("Lists: Packing, groceries and plans you both can change") while the partner is verified.
- **Lists.** A top bar with Back, "Lists" and New. One row per list with its name and "3 of 12 done" (or "No items yet"), in the order they were made; a footer says lists are on both phones and that changes made apart arrive when both are next online. Empty: the couple motif, "Lists for the two of you", a line naming the kinds of list, and "Start a list".
- **New list (a page).** A Name field (Done creates), "Create list", and "Or start from a template": Packing for a visit, Groceries, Date ideas, Films to watch, each with a one-line hint. A template's items are copied into the new list; the footer says templates are part of Nook and the copy can be changed freely. At 32 lists the page says calmly that there is no room for more.
- **A list.** The top bar shows the name, "3 of 12 done", and an options button (Rename, Delete list; deleting is confirmed: "It is deleted from both phones, with everything in it."). Each item is a row at least 56 dp tall: a check box drawn from tokens (an outlined rounded square, filled with the couple accent and a check when done), the text (struck through and secondary when done), and an options button (Change, Move up, Move down, Remove). A tap toggles the check; a long press opens the options; TalkBack reads a checkbox with its text and state and offers the same options as actions. The field to add an item is pinned at the bottom above the keyboard: Done or the send button adds the item and keeps the keyboard open. Change puts the item's text in that field with a check to save and a cross to stop. Empty: "Nothing here yet. Add the first item below." A list longer than this phone shows ends with "Showing the first 1,000 items of this list." At 500 items the field says the list is full.
- **Problems** show as a calm banner with OK: "That text cannot be used…", "There is no room for more here…", "Your partner just removed this.", "Unlock Nook to change your lists." A list deleted on the other phone while open returns to the overview.
- Items move into place with the medium motion; with reduce motion they appear in place.

### 3.13 Daily Question (ADR-095, COUPLE_FEATURES.md E1)
A card in Our space, under the next countdown, while the partner is verified.
- **Header.** The chat icon and "Daily question" in the couple accent, with "Today" or "Yesterday" on the right.
- **The question,** in title type.
- **Unanswered.** If the partner has answered: "Your partner has answered. Your turn." Then the answer field (no keyboard learning, no autofill, at most 280 characters), one line, "Your partner sees it only once they have answered too.", and Answer (enabled only for a valid answer, disabled while saving).
- **Answered.** "You" and the answer, then "Waiting for your partner" (clock icon). Once both have answered: "Both answered. Opening when their answer arrives." (lock icon), then a full-width "Both answered — tap to reveal".
- **Revealed.** Two tiles side by side: "You" in the person's accent and "Your partner" in the partner's accent, each with its answer. They fade in over the long motion duration, or appear at once with reduce motion. An answer that failed verification reads "Could not verify", with "Their answer did not match what they first sent, so it is not shown." If this phone lost its own check (for example after a restore), the tile also reads "Could not verify", but with "Your answer's check is not on this phone, so theirs cannot be shown.": the partner did nothing wrong. If the partner's phone answered a different card (another deck edition): "They answered: …".
- **Yesterday.** "Yesterday's question is still open" appears when the partner answered yesterday's question and this person has not. It switches the card to yesterday, and "Back to today" returns.
- **Earlier.** Past days, most recent first: the date, the question (two lines), and both answers, "Tap to reveal", "Waiting for your partner", "Both answered", "Your partner answered" or "Not answered". Five rows show, and "Show all" lists the rest (at most 60 days).
- **Problems** show as one calm line in the danger colour, with Dismiss: "This question is closed now.", "You have already answered this one.", "That did not go through. Please try again in a moment."
- Every control is at least 48 dp. Headings are marked for TalkBack. No notification is posted for the daily question.

## 4. State and Feedback Principles

- Every asynchronous action has four visible states: idle, working, success, failure.
- Failures name what happened and what to do, never expose internal codes except in an expandable details area.
- Connection states use the same vocabulary everywhere: Offline, Connecting, Connected, Weak connection, Reconnecting.
- Empty states are warm and short, written in a human voice.

## 5. Accessibility

TalkBack labels for every control including the reaction tray; focus order logical; all gestures have button alternatives; captions for partner reactions available as announcements; 48 dp minimum touch targets; color is never the only signal; reduce-motion respected; large text tested at 200 percent.

## 6. Copy Tone

Plain, gentle, direct. Honest about limits. No cutesy exclamation marks, no corporate language. Examples of correct voice: "Waiting for Alex to come online", "This film is heavier than your connection can carry. Try Sync mode, or ask Alex to lower the stream quality."
