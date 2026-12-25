# HISTORY PRESERVATION AND PARTNER-ASSISTED RESTORE

Requirement from the owner: the entire chat history lives only on the two phones. Each phone keeps a complete copy of everything that was sent or received. If one partner deletes the app or loses the phone, they can get the full history back from the other partner's phone. Everything is preserved except items sent as view-once.

## 1. What Is Preserved

Each phone is a full mirror of the shared history. Preserved on both phones:

| Item | Preserved | Notes |
|------|-----------|-------|
| Text messages, replies, reactions, edits | Yes | Includes the edit history marker |
| Photos, videos, voice notes, files | Yes | Original bytes with metadata already stripped on send |
| Stickers and GIFs sent or received | Yes | Including animated stickers; sticker identities by hash |
| Sticker packs that were shared or collaborative | Yes | Through the shared collections engine |
| Shared collections (lists, countdowns, anniversaries, planner, journal, boards, game results) | Yes | Full state restored from the partner's operation log |
| Sealed deliveries | Yes | Unrevealed items stay sealed; revealed items stay revealed |
| Location sharing events (without coordinates) | Yes | System lines only |
| Call log entries | Yes | Time, duration, type |
| Check-ins, pulses, answered daily questions | Yes | |

Not preserved, by design:

1. **View-once items** after they are opened; they are destroyed on both phones by definition. Unopened view-once items are not mirrored for restore.
2. **Disappearing messages** whose timer has expired.
3. Items **deleted for both** (tombstoned).
4. Anything that only ever existed on one phone: unsent drafts, private sticker packs never shared, vault items never sent, app settings, lock configuration, saved places, intimate-mode private content that was never shared. These need the buddy backup or an encrypted export (sections 5 and 6).

"Delete for me" only hides an item on that phone; the partner's mirror still has it, so a restore brings it back unless it was also deleted for both. The UI states this before the first "Delete for me".

## 2. Mirror Integrity Requirements

1. Every message and attachment is stored on both phones before it is shown as Delivered. A message is Delivered only after the partner's phone has persisted it.
2. Attachments are complete on both phones. When a partner declines or pauses an incoming media offer, the attachment is recorded as "not downloaded" and restore skips it until accepted; the sender's copy stays authoritative.
3. History completeness check on every connection: both phones exchange a compact per-day digest (counts and rolling hashes of message identifiers and attachment hashes). Mismatched days trigger a bounded repair exchange. This is O(days) in steady state and O(differences) on repair. As built (M6B, ADR-071): digests cover ranges of days, not attachment hashes (a paused or declined download is not an error); a differing day is compared identifier by identifier, and each phone repairs only its own side by sending its own messages again or confirming them, never the partner's. Only messages of the current pairing are compared, and a message deleted on one phone still counts as held there, so "Delete" never makes the partner send it again. PROTOCOL.md section 16.1 has the wire format.
4. Message identifiers are time-sortable and globally unique; merging is idempotent.
5. Retention of tombstones and receipts follows the shared collections rules, except that a chat tombstone is kept while its pairing is current: history checks count it as held (ADR-071 item 4), and dropping it would make the partner send the deleted content again.

## 3. Partner-Assisted Restore Flow

Scenario: Asha deleted the app (or got a new phone). Rohan's phone still has the history.

1. **Fresh install.** Asha's new app creates a new identity and chooses "I am restoring my relationship".
2. **Re-pair with a restore request.** She enters or scans a new invitation generated on Rohan's phone from Settings, "Help [partner] restore". The invitation carries a one-time restore token, an expiry (default 30 minutes), and Rohan's explicit, authenticated action: Rohan's phone requires biometric or device credential to create it.
3. **Strong verification.** The Short Authentication String is mandatory and the app strongly recommends confirming over a live video call so each partner sees the other. Rohan's phone also shows a plain warning: "This will give the new phone a full copy of your private history."
4. **Identity replacement.** Once verified, Rohan's phone marks Asha's old identity as Revoked and her new identity as the partner. The old identity can never again open a session. Rohan sees "Safety code changed because Asha restored her history" in the chat as a permanent system line.
5. **Scope choice on Rohan's phone.** Everything (default), Chat only, or Choose (date range, include or exclude media, include stickers and collections).
6. **Optional security delay.** In Settings Rohan can require a waiting period (none by default, up to 24 hours) between approving and the transfer starting, with notifications on his phone, so an unauthorized request can be cancelled. A "Cancel restore" button is always available.
7. **Transfer.** Over the sealed session, in dependency order: partner profile and avatar, shared collections state, sticker identities and packs, messages newest first in pages (so the recent conversation is usable within seconds while older history streams in), then attachments in the same order, resumable and hash-verified. The new phone imports each item idempotently under its own new keys and shows progress ("Restored 12,480 of 31,902 messages").
8. **Direction transformation.** The source phone converts its view: its Incoming items become the new phone's Outgoing, its Outgoing become Incoming, and read states are recomputed conservatively.
9. **Completion.** Both phones record "History restored" in the chat. The restore token is destroyed. The new phone is then fully normal.

Interrupted restores resume from the last committed page; the new phone never shows partially imported items as complete; bad hashes cause a retry of that item, never silent corruption.

**As built for messages (M6B part 2a, ADR-072).** Steps 2, 3, 4, 7 (messages only), 8 and 9 are built:
- **Starting.** The new phone has no separate "I am restoring" choice: it chooses "I have an invitation" and enters the restore code. A restore code starts with `NOOKR1:` and never parses as a pairing code. The pair screen hints at it.
- **The new phone.** It must have no partner at all. Its import only adds messages it does not already hold, so an install that kept older messages is merged, never replaced.
- **Rohan's phone.** It keeps Asha's old identity paired and working until the safety words matched and the 60-second linger ended; only then does one transaction swap the identities. The chat line is stored as a stable code and shown in each reader's language.
- **The transfer** is text messages of the current pairing, newest first, in pages inside the chat ratchet. There are no per-item hashes: the ratchet authenticates every message.
- **Not built in this part:** the scope choice (step 5), the security delay (step 6), and the restore of shared collections, sealed items and the call log. Part 2c (below) builds all of them except the call log. Before part 2c, shared collections stayed held (not synced) on both phones after a restore, so nothing was lost.
PROTOCOL.md section 16.2 has the wire format.

**As built for attachments and stickers (M6B part 2b, ADR-073).** Step 7's attachments, with these differences from the text above:
- **Order.** The messages come first, as pages. Each photo, video, voice note, file and sticker message arrives with a description of its file and, when Rohan's phone holds that file, a key made for that file alone. The files themselves come afterwards, newest first, and never during a call.
- **Asha chooses.** Nothing is fetched until Asha taps "Restore" on an item or "Restore photos and files" on the banner, which shows how many there are and how much space they need (FR-MEDIA-6 holds for restored media too).
- **What cannot come.** A file Rohan's phone never fetched, or deleted, shows "Not on your partner's phone any more" at once.
- **Rohan's phone serves the files for at most 14 days.** It serves them only to Asha's new phone, never changes its own copies, and shows "Your partner's new phone can fetch your photos and files" with a "Stop" button. The grant also ends when Asha's phone has everything, when either phone cancels, or when the phones unpair.
- **Hashes.** Every fetched file is checked against the hash in its description before it is kept, exactly as a live offer is (PROTOCOL.md section 7).
PROTOCOL.md section 16.3 has the wire format.

**As built for shared collections, scope and delay (M6B part 2c, ADR-103).** Steps 5, 6 and the shared collections of step 7 are built, with these differences from the text above:
- **Both phones need this version** (capability bit 29). With an older partner, the restore runs as before and shared collections stay held on both phones.
- **Order.** Shared collections come after the messages, not before them. Every collection of a registered type is sent as a snapshot of its compacted state: its counters, its items, then the operations it still keeps. Each author is turned round, and counters and clocks are kept, so live sync continues from the same point. Pages are acknowledged and resumable, and a page applied twice changes nothing. Edits the lost phone made that never reached Rohan's phone are lost with it.
- **The shared hold.** It ends on both phones only after the Done handshake of a completed collection phase. Asha's phone says whether it released its hold, and Rohan's phone releases its own only then, so the two never differ. A cancelled or failed restore keeps it, and so does a scope without collections or an import that could not take a record. Nothing is lost: Rohan's phone keeps everything. While a phone holds, shared features save nothing, except that Rohan can still withdraw what he shares on his own phone: turning off Local time or Sleep hours during the restore withdraws his Two Skies share, and the new phone never receives the old one (ADR-103 amendments B and C). If Asha's phone keeps its hold (an import that could not take a record, or a cancelled restore), it also drops the Two Skies shares it imported, so nothing Rohan withdrew later stays there; they come again with a later restore.
- **Sealed letters** keep their seal: a letter's value and its reveal time come with the collection, and a letter Rohan received is one Asha sent. Each phone's own record of letters (and of daily answers) does not travel.
- **Scope (step 5).** It is chosen on the banner ("Change what to give") until the restore starts sending: in practice while the security delay runs, or before the phones connect. It is fixed before the first message goes and stored with the cursor, so a resumed restore keeps it. A change confirmed after that is not applied, and the banner says so. Rohan's phone serves restored files only within the scope, also after the messages are done. Messages in the chosen dates (days on Rohan's phone) always go, and Asha's banner says when her partner chose part of the history. Leaving shared collections out keeps them paused on both phones until a later restore gives them.
- **Security delay (step 6).** None by default, or 1, 4 or 24 hours, counted from when Rohan's phone first sees the restore (right after the identity swap). The wait is counted in real time: moving the clock forward does not shorten it, and a reboot loses the time since Nook last looked rather than adding any. A restart or a later change of the setting never moves it, and a shorter setting counts only after the previous delay has passed. Rohan's phone names the start time on its banner and in a notification without content, both with "Cancel restore". Cancel pressed while Nook is locked is kept: nothing is sent, the notification says "Cancelling the restore", and the restore ends at the next unlock.
- **The call log** is not restored. Nook keeps no shared call history; each phone has only its own connection diagnostics.
- **Sticker packs and the partner profile** of step 7 are not restored yet.
PROTOCOL.md section 16.4 has the wire format.

## 4. Security of Restore (threat handling)

| Threat | Control |
|--------|---------|
| Someone steals the invitation | One-time, short expiry, bound to Rohan's biometric action, and useless without Rohan seeing and verifying the SAS on a live call |
| Attacker who holds Asha's unlocked old phone | The old phone's app remains locked; restore is initiated from Rohan's side, never from the requester |
| Attacker impersonates Asha | SAS mismatch aborts; security delay allows cancellation; permanent chat line records the identity change |
| Brokers or relays | They see only ciphertext; the restore session is the normal sealed peer session |
| Rohan's phone compromised | Out of scope: it already holds the full history |
| Accidental restore overwriting data | A restore always imports into an empty install; for a non-empty install it offers merge only, never replace |

The partner who helps cannot be forced by the other: there is no "restore without approval" path.

## 5. Buddy Backup (opt-in) for Phone-Only Data

To cover data that exists only on one phone, each phone can periodically send the other an **opaque encrypted backup blob**:

- Contents (user chooses): settings, saved places, private sticker packs, drafts, intimate-mode preferences, and optionally vault items never sent to the partner (with a size cap).
- Encrypted under a key derived from a **recovery code** (a long generated code shown once; no passphrase option, ADR-104 amendment) with a memory-hard key derivation. The partner's phone stores the blob but can never read it.
- Restore: after re-pairing with the partner, the blob is returned, only to a phone that proves the recovery code, and decrypted using it.
- Limits: if the owner loses the recovery code, the blob is useless; the app says so plainly. Size is capped and shown to the partner as an opaque storage amount they can see and delete.
- Versioned, authenticated, replaced atomically, with the previous version retained until the new one verifies.

As built (M6B, ADR-104): Settings, Backup and archive has "Backup on your partner's phone", off by default. Turning it on takes a fresh device credential or biometric check, then a choice of what it carries (settings, the sticker library, or both), then a recovery code shown once on a capture-protected screen: 26 Crockford base32 symbols (130 bits) and 2 check symbols, read in seven groups of four, typed back once to confirm, never stored or logged. The recovery code is the only way to open it: a chosen passphrase was removed before release (ADR-104 amendment, security re-review M4), because the partner's phone holds the copy and its person is the one most likely to guess a chosen phrase, offline and without limit. The key is Argon2id with the archive's parameters (64 MiB, 3 passes, 4 lanes) over a random salt in the blob's 50-byte header (magic `NOOKBUDY`, version, content version, secret kind 1, the recovery code); the body is the archive's AES-256-GCM-HKDF stream (ADR-082) bound to that header. The owner's phone keeps only the derived key, sealed under its vault key and bound to the header, so later refreshes need no code, and the return check: SHA-256 of a return token derived from the key with HKDF (`nook/v1/buddy/return-token`), which every Keep offer carries. Content version 1 carries allow-listed settings that are not secrets ("0"/"1" media and notice choices; never keys, ratchet, pairing, lock, sharing or location state) and the private sticker library (the person's own packs, packs from the partner, favourites, their memberships and tags, and the sticker files, each checked against its hash). **Drafts do not exist in this build, and vault items, saved places and Intimacy Mode preferences are not in version 1;** the screen says vault items are not included. One cap, 64 MiB (`BuddyCodec.MAX_BLOB_BYTES`), bounds the blob on both phones. A new blob is built at most once a day and only when its content changed (or at once when the person changes what it carries); when something the blob carries leaves the sticker library, the owner's blob is shredded at once and a new one is built and offered at the next session, while the partner's copy keeps the older one until the new one replaces it; only on an established session with a partner that announced Caps bit 30, never during a call. It is offered with chat type 16 and moves on the transfer channel (PROTOCOL.md section 16.5), hash-verified and resumable. The partner's phone stores it in its own vault as opaque bytes under its own file key, never holds a key that opens it, keeps one blob per partner with the offer's return check and the blob's 50-byte header copied verbatim (neither opens it), refuses anything over the cap or that does not fit, and keeps the previous blob until a new one is whole and its SHA-256 matches, then swaps them in one transaction. Settings there shows "Your partner's backup on this phone" with its size and Delete; deleting tells the owner, whose phone then offers nothing until its person sends it again. Turning the backup off tells the partner's phone to delete its copy (at the next session if apart). Removing the partner deletes the kept blob and all buddy state on that phone, and first, while the phones are connected, tells the partner's phone to delete this phone's backup (waiting at most a few seconds) and stops receiving on the spot, and no connection that comes up before the partner is gone offers, receives or asks for a blob; a blob that finishes arriving once its pairing is gone is shredded, never stored. A rolled-back verification deletes the same pairing-bound state. A kept blob whose owner has not connected for 90 days is shredded, and so is a half-received one whether or not a whole one is kept, so after a breakup or a "Remove and block" the copy on the other phone ends within 90 days of the last session even if the phones never connect again; the removal dialog says so. A kept blob from a pairing that was replaced is never overwritten by the new pairing's backup while it waits for "Give it back", nor deleted by the new partner's "turned off" message. A re-pairing that keeps the same relationship (a restore swap keeps the pairing time) lets the owner's new phone ask for its blob; a blob from a pairing that was replaced is kept for 30 days and returned only after the keeping person taps "Give it back". Either way it goes only to someone who proves the recovery code (ADR-104 amendment, security re-review M5): the new phone's person types the code, the key is derived against the header the keeping phone described in Have, and the Fetch carries the return token; the keeping phone returns the blob only when SHA-256 of the token equals the stored check (constant time, at most 4 wrong tokens answered a session), so a backup given back by mistake reaches no one without the code, and the check gives the keeping phone no guessing shortcut it did not already have with the ciphertext. A request the keeping phone can no longer answer (it has nothing, or deleted the copy) forgets the sealed key the typed code made. A wrong code is refused and nothing is fetched ("Your partner's phone did not accept that code. Check what you wrote and try again."). Once the blob has arrived it opens without typing the code again (the derived key waits sealed under the new phone's vault key): pass one reads and checks the whole blob and writes nothing, pass two merges settings this phone never set, stickers it lacks and packs it does not have, never replacing newer local data; a blob that is damaged or not the one described changes nothing. A lost code means the backup cannot be opened or brought back by anyone, and the screen says so. A type 16 payload that does not decode ends the session as a security failure.

## 6. Encrypted Export and Auto-Backup to a User-Chosen Folder

For the case where both phones are lost: the user can export the entire encrypted archive (history plus phone-only data) to a file protected by a passphrase, and optionally schedule automatic exports to a folder they choose through the system file picker. The user may point it at any storage they trust (including their own cloud drive folder); the file is useless without the passphrase. The app warns that cloud-synced folders keep copies outside the two phones. Import is validated completely before any data is replaced.

As built (ADR-082): Settings, Backup and archive saves an archive to a file the person creates with the system picker, after the passphrase (at least 12 characters, entered twice) and a fresh device credential or biometric check. The file is a 49-byte header (magic `NOOKARCH`, version 1, Argon2id at 64 MiB, 3 passes, 4 lanes, random salt) and one AES-256-GCM-HKDF streaming body (64 KiB segments) under the Argon2id key, both bound to the header; its plaintext is a sequence of typed records (Manifest, Message, Reaction, Attachment, file Chunks, Watch, End). It carries text and media messages of the current pairing and earlier imports, reactions, media files this phone holds (a sticker as its message's file), and watch progress. It never carries keys, ratchet or pairing state, settings, view-once, disappearing or deleted items, system lines, earlier partners' messages or Intimacy Mode data; the sticker library, shared collections and the call log are not in content version 1. Import checks the whole file first (authentication, every record, sizes, hashes, counts) without writing anything, shows its date and counts, and only after the person confirms reads it again, pinned to the same header and length, and merges it: nothing on the phone is replaced. Imported messages stay apart from the current chat in a read-only Earlier history (pairing epoch -2): they are never compared, repaired, restored to a partner or sent. An archive exported by the current partner's phone is refused. Scheduled export to a chosen folder (P1) is not built yet.

## 7. Requirements

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-HIST-1 | Full mirrored history on both phones with delivery only after the partner persisted the item | P0 |
| FR-HIST-2 | Daily digest verification and repair | P0 |
| FR-HIST-3 | Partner-assisted restore with biometric-gated invitation, mandatory SAS, scope choice, identity replacement and permanent audit line | P0 |
| FR-HIST-4 | Newest-first paged streaming restore with resumable attachments | P0 |
| FR-HIST-5 | Restore of shared collections, stickers, sealed items and call log | P0 |
| FR-HIST-6 | Optional security delay and cancel | P1 |
| FR-HIST-7 | Buddy backup with recovery code | P1 |
| FR-HIST-8 | Encrypted export, import and scheduled export to a chosen folder | P1 (export and import P0) |
| FR-HIST-9 | Exclusion rules (view-once, expired disappearing, deleted for both) | P0 |
| FR-HIST-10 | Clear disclosure of what cannot be restored | P0 |

## 8. Acceptance Tests

1. Wipe phone A after 10,000 messages and 500 attachments (including 20 animated stickers and a 500 MB video). Restore from phone B: all items present with correct directions, hashes and timestamps, except planted view-once items.
2. Interrupt the restore at random points ten times; it resumes and ends identical.
3. A wrong SAS aborts and leaves no data on the requester.
4. Revoked old identity cannot connect.
5. Restoring into a non-empty install merges without duplicates.
6. Shared lists and countdowns converge to the partner's state; sealed unrevealed items remain sealed.
7. Restore time to first usable screen (latest 200 messages) under 15 seconds on a healthy link.
8. Buddy backup restore without the recovery code fails safely.
9. Storage scan after restore shows no plaintext outside the vault.
