# DATA MODEL — Nook

Everything lives in one encrypted database plus encrypted attachment files. This document defines the entities, indexes, and access patterns. Describe schema in code with Room entities, following exactly these fields and indexes. Complexity targets are given for each access pattern.

## 1. Entities

### Partner (exactly one row)
Identity hash, display nickname (local only), partner public signing key, partner public key-agreement key, relationship secret reference, verification state (Unverified, Verified, Revoked), pairing time, last seen time, last known app version.

### LocalIdentity (exactly one row)
Wrapped private key blobs, public keys, creation time, key epoch. Private material never leaves this table in plaintext.

### PairingSession (at most one row, M3)
The unfinished pairing on this phone (ADR-043 item 11): the pairing state, wrapped by the Keystore "identity" key with the pairing-state label as associated data, and its deadline. Written on every state change, deleted when pairing ends. Never holds plaintext secrets.

### RevokedIdentity (at most 16 rows, M3)
Identity hash of a revoked partner and the revocation time (ADR-045 item 4). Indexed on revocation time; when a 17th is added, the oldest is dropped in the same transaction. Joining an invitation from a listed identity is refused (PEER_REVOKED).

### UsedInvitation (at most 16 rows, M3)
Pair topic of an invitation this phone has joined, and the invitation's expiry (ADR-044 item 4). Indexed on expiry; expired rows are pruned and the oldest dropped beyond 16, in the insert transaction. Rejoining a listed invitation is refused (SIGNALING_INVITATION_USED).

### Message
Identifier (time-sortable, primary key), direction (Outgoing, Incoming), kind (Text, Photo, Video, VoiceNote, File, System), body (text or a caption), reply-to identifier, state (Queued, Sending, Sent, Delivered, Read, Failed), failure code, created time, sent time, delivered time, read time, disappear-after seconds, disappear deadline, view-once flag, view-once consumed flag, edited flag, deleted flag, attachment identifier, capture-protected flag (the sender asked for the secure window, ADR-059; schema 3), edited time (the latest edit or deletion wins; a deletion stores its time here too; schema 3).

Indexes: primary key; (created time, identifier) for keyset pagination; (state, direction, identifier) for the outbox, the waiting count and read receipts (schema 3 replaces the schema-2 (state) index with it; state-only queries use its prefix); (disappear deadline) for the expiry sweeper; (edited time) for own changes still to send, and (direction, created time, identifier) for the newest incoming message and the unread count (schema 3); (archived, created time, identifier) for the chat window and the earlier history (schema 9, ADR-082). All are ordinary B-tree indexes, not partial (ADR-035).

Access patterns (M5): the chat window is the newest N rows with both reactions and the replied-to row joined by primary key, O(N + log n) whatever the history size; the screen grows N in steps of 200 up to 5,000. The outbox walks undelivered outgoing rows by identifier after a cursor: three range seeks on (state, direction, identifier) and a sort of at most the queue, O(q log q + log n) per page for a queue of q, never the history. Read receipts move only Delivered rows up to an identifier, O(r + log n). The newest incoming message is one seek on (direction, created time, identifier), O(log n); the newest own identifier (read once per process start) is one seek per message state on (state, direction, identifier), O(s log n). The chat queries name their index (INDEXED BY), so the planner cannot fall back to a scan as the history grows (it chose a 250,000-row scan at 500,000 messages before). Incoming rows stay Delivered; unread is "incoming after the read marker". Measured on the 500,000-message fixture: docs/perf/chat-paging.md.

Settings the chat keeps: `chat.readMarker`, `chat.readMarkerSent`, `chat.changesSentAt` (reset when the partner changes; the change marker is then set to the removal time), `chat.lastChangeAt` (own change times stay increasing across restarts), `chat.notificationsHidden`, `chat.pinsAnnounced` (ADR-108: the partner pins already announced by a line, at most 128 identifiers; a pin removed and made again is not announced again while remembered; cleared with the pairing), `chat.pinLines` (ADR-108 amendment: the hour window of partner pin lines as start and count, at most 3 lines an hour; cleared with the pairing) and `chat.pinsToForget` (ADR-108 amendment: pinned messages the disappearing sweep removed whose pins are still to go, at most 64 identifiers, written in the removal's transaction and cleared once unpinned; cleared with the pairing). Sharing toggles: `share.typingAndRead` and `share.presence` (absent means on). Removing or replacing the partner also erases RatchetRecord and marks every undelivered outgoing message Failed (PEER_REVOKED), in the same transaction.

### StarredMessage (schema 10, ADR-108)
This phone only, never sent, mirrored or restored. Message identifier (primary key, foreign key to Message with ON DELETE CASCADE) and star time. At most 1,000 rows: a new star past that is refused (PLATFORM_RESOURCE_EXHAUSTED). A message deleted for both is unstarred by the chat; a row removed outright takes its star by the cascade. Protected, view-once and disappearing messages, and messages outside the current pairing, are never starred. Stars end with the pairing: resetting the pairing deletes every row (ADR-108 amendment). The Starred page joins it to Message (not deleted, of the current pairing), newest message first.

### CallNote (schema 11, ADR-114)
This phone only, never sent, mirrored, restored, backed up or exported. Identifier (32 random hex characters, primary key), created time, updated time, line identifier (the chat's local "Call note" line, an own System row with body `call.note`; foreign key to Message with ON DELETE CASCADE, unique index), body (at most 2,000 code points). Index (created time, identifier). At most 200 rows: a new note removes the oldest beyond 200 together with their chat lines, in the same transaction. Deleting a note removes its line; removing the line removes the note. An unpairing deletes every note and its line. Access: by primary key while the call runs, by the unique line index from the chat, and the notes without a line (bounded, 20 per pass) after a call; O(log n) each.

### Widget memory (not in the database, ADR-114)
App-private preferences file `nook_widget`: the number the countdown widget last showed and the local day it was true for. Nothing else (no title, date or identifier). Cleared when no countdown is ahead and when the last widget is removed.

### Chat pins (shared collection 0x0203, ADR-108)
Not a table of their own: SharedItem rows of collection type 0x0203, one per pinned message, item identifier = message identifier, value = version and pin time (9 bytes), no position. At most 20 held by this phone's writes (counting only pins whose message this phone holds in the current pairing, ADR-108 amendment 2); at most 64 read, and the newest 20 of the held ones shown. What a pin shows is read from Message by primary key on each phone and never stored with the pin. Only a message of the current pairing (current epoch, created since the pairing or restored, not archived) may be pinned, and a pin naming any other message is ignored on receipt (ADR-108 amendment).

### Doodle boards (shared collection 0x0206, ADR-115)
Not a table of their own: SharedItem rows of collection type 0x0206, one collection per board in ten fixed places (instance all zero but its last byte, 1 to 10). Item type 1 is the board header (identifier all zero, value one byte); item type 2 is one stroke (fresh identifier, value at most 2,048 bytes: style, point count and delta-encoded, quantized points, PROTOCOL.md section 12.5). No position. At most 2,000 strokes and 512 KiB of stroke values held by this phone's own writes per board, at most 4,000 strokes read. Who drew a stroke is the engine's author of its value, never stored in the value. Nothing about a board is kept outside the shared tables; the baked drawing layer is a bitmap in memory only.

### Attachment
Identifier, message identifier, kind, file name stored in vault (random), display name, byte size, MIME type, content hash, wrapped per-file key, thumbnail blob (small), width, height, duration, transfer state (Pending, Transferring, Complete, Failed), bytes transferred (for resume), source (Sent, Received, Restored), saved-to-vault flag, exported flag. Schema 5 (M6, ADR-068) adds: the transfer key (the key the file's chunks are sealed under on the transfer channel; kept only while a transfer may need it, then cleared), the partial file name (an incoming transfer's chunks, still sealed), the accepted flag, and the failure code. The vault file name and wrapped key are null until a received file is complete. The failure code is an ErrorCode stable number when this phone failed the item (for example STORAGE_FULL), or the negative abort reason identifier (PROTOCOL.md section 7; for example declined or cancelled) when either phone ended it on purpose. Indexes: (message identifier); (kind, created time) for the vault; unique vault file name; content hash; (transfer state, source, created time) for the transfers to run.

### Reaction
Message identifier, author (Me or Partner), emoji, time. Unique on (message identifier, author). Index (author, time) finds this phone's reaction changes still to send (schema 3); an empty emoji is a removal, kept so that it can be sent.

### RatchetRecord (M5, schema 3, ADR-064)
Kind (local identity, registration, partner identity, session, pre-key, signed pre-key, Kyber pre-key, counter, binding), identifier, record bytes. Primary key (kind, identifier). libsignal's serialized state, inside the encrypted database only; written in the same transaction as the message a decryption produced. Bounded: at most 8 one-time pre-keys of each kind and 2 signed pre-keys; one session. Erased when the pairing changes.

### Outbox
Not a separate table: the Message table with state Queued, Sending or Sent (outgoing, not deleted) plus a retry count and next-attempt time is the outbox. The (state, direction, identifier) index makes scanning proportional to the queue length plus log n, not to history size (ADR-035).

### WatchProgress
File fingerprint (primary key), display name, last position, duration, last watched time, preferred audio language, preferred subtitle language.
As built (ADR-105): the key column holds `w1.` and the hex HMAC-SHA256, under a non-exportable Keystore key, of the film's size and content fingerprint; the display name and language columns stay empty (no film name is stored) and the duration column is always 0 (a film's exact length would identify it; the offer rule is applied when a position is written). At most 50 rows: each save trims the least recently watched rows in the same transaction (O(cap log cap)); a position not worth offering (under a minute, or in the last three minutes) deletes the row. "Forget watch positions" deletes every row and the key; copies taken earlier keep only positions and watched times that no longer link to a film. The archive (ADR-082) carries the rows as they are (keyed name, position, watched time); another phone cannot recompute their keys, so they are never offered there.

### SubtitleAsset
Fingerprint of the video, language tag, label, encrypted file reference, source (Mine, Partner).

### SessionLog
Start time, end time, end reason code, ICE path type (host, server reflexive, relay), average and worst round-trip time, mode flags. Retention capped at the most recent 200 rows. No addresses stored.

### Setting
Key and value pairs for user preferences. Typed accessors in core:storage. Together (M9A, ADR-087) keeps one row, `together.state`: the pairing epoch it belongs to, a colon, and its state in Base64 (own signals waiting for an Ack, at most 16; own questions the partner stored and has not answered, at most 4; cards, at most 12; the partner's last 64 signal ids; the "Free to talk" window), at most about 5 KiB. The row is pairing-scoped (`TogetherKeys.PAIRING_SCOPED`): unpairing deletes it in the same transaction that advances the pairing epoch, and the Together engine drops its in-memory copy when the partner changes, so a new partner never sees the last one's signals. As a second guard, a value of another pairing epoch reads as empty and is deleted. A restore swap keeps the row, like history (same relationship).

### CrashRecord
Redacted error code, module, time, short stack signature. Capped at 50 rows. Local only.

### StickerPack
Identifier, name, cover sticker hash, origin (Mine, FromPartner, Shared, BuiltIn), kind (Static, Animated, Mixed), locked flag, sort position, created and updated times, sticker count, shared-collection identifier when collaborative.

### Sticker
Content hash (unique per stored file), vault file reference, wrapped file key, format (static or animated), width, height, frame count, duration, byte size, tags (up to three), sensitive flag, source kind (Image, Gif, Video, Text, Drawing, Received, BuiltIn), created time, use count, last used time, favorite flag, thumbnail blob.

### StickerMembership
Pack identifier, sticker hash, position key (fractional ordering), added time. Unique on (pack, sticker hash). A sticker file is shared by reference across packs; the file and key are destroyed when the last membership is removed and the sticker is not a favorite.

Implementation (M6A, schema 6, ADR-070): the pack kind and sticker count are derived from memberships, not stored. Tags live in a StickerTag table (tag, hash; primary key (tag, hash), index (hash)) so the tray's prefix search is a range on the primary key. The Sticker row also holds the vault file identifier its file is bound to (associated data): `sticker-<hex hash>` for a sticker made on this phone, the attachment identifier for one received in chat. Its file name and wrapped key are null while a received sticker has not arrived. A sticker is kept while a pack, a favourite or a chat message (an attachment row of kind Sticker with the same content hash) refers to it, and crypto-shredded once none does. Indexes: primary key (hash); unique vault file name; (last used time) for recents; (favorite, last used time) for favourites; StickerPack (position); StickerMembership (pack, position) and (hash). An attachment row of kind Sticker has no vault file of its own: the bytes are in the Sticker row's file.

### SharedCollection (M5A, ADR-066)
Collection identifier (text, primary key), type, own counter (highest operation this phone wrote), held (the partner's operations held, contiguous from 1), partner seen (the highest `seen` the partner sent), acked (own operations the partner acknowledged), Lamport clock, the partner's highest clock (a partner clock must rise), origin (which phone created the collection: the partner may create at most 512), stored bytes (towards the 32 MiB shared budget), operation count and item count (for the limits).

### SharedOp
Collection identifier, author (relative: 0 this phone, 1 the partner), per-collection counter, seen (causal context), logical clock, kind, target item identifier, item type (Add), value (SetValue, at most 2,048 bytes), position key (SetPosition). Primary key (collection, author, counter): the summary, the resend of missed operations (a range on the key) and duplicate detection all use it. An index on (collection, item) serves recomputation and compaction. This differs from the original (author, counter) key and (collection, clock) index; ADR-066 explains why. Dead operations are compacted away, and the partner must have acknowledged this phone's own dead operations first.

### SharedItem (materialized state)
Collection identifier, item identifier (primary key together), type, value with its clock and author, position key with its clock and author, the newest Add counter and the cleared counter per author, the number of stored operations (at most 256 per item), deleted flag, and a pending-compaction flag. Indexes: (collection, deleted, position, item) for the list order and for the first key after a tied one, (collection, type), and (collection, gc pending, item) so that a compaction pass resumes after the last item it looked at. Updated in the same transaction as the operations it reflects. It can be rebuilt by applying the log in causal order.

Removing or replacing the partner deletes all three tables' rows and the stored rank (`shared.rank`) in the same transaction as the ratchet records.

Planner collections as stored (ADR-110): dates (`0x0204`, at most 500 present dates, both phones' together as this phone sees them, checked when this phone adds one; 1,000 read; each with at most one proposal register) and Our story (`0x0205`, at most 1,000 present moments counted the same way, 2,000 read) are ordinary SharedItem rows; nothing about them lives in another table. Our story's photo is a vault item identifier only: the Attachment row stays where it is and is read, blurred, only while this phone holds it (`AttachmentDao.shareableVaultItem`, one primary-key read that excludes view-once, sender-protected, disappearing and deleted media). Suggestions read the first ordinary message's time since the pairing (`MessageDao.firstMessageSince`, one forward seek on (archived, created time, identifier)) and the session log's start and end times (at most 200 rows). "Not now" choices are one setting row, `story.dismissed` (the pairing's start time and a bit mask). The reminder instants live outside the database in the wrapped preferences file `nook_plan_alarm` (at most 16 times, no text).

### SealedItem
Identifier, direction (ToPartner, FromPartner), kind (Scheduled, OpenWhen, VoiceAlarm, Anniversary), label, reveal instant (UTC) or condition label, payload attachment identifier, state (Sealed, Revealed, Opened), opened time, tamper flag.

Implementation (M9B, text only, ADR-089): sealed letters are items of the singleton shared collection type 0x5E01 in `shared_item`, so the text is stored in the encrypted database on both phones; there is no separate table. Each phone keeps its own view in two settings rows: `sealed.records` (per letter: phase Sealed, Ready or Opened, and the instant pinned at arrival; records of letters no longer in the collection are dropped, at most 512 entries; pairing-scoped, so an unpairing deletes it) and `sealed.clock` (the clock guard: highest wall clock seen, the anchor of wall clock, elapsed realtime and boot count, and the hold start; the phone's own, kept across pairings). A small preferences file (`nook_sealed_alarm`) holds up to 16 upcoming reveal instants without content or identifiers, AES-256-GCM-wrapped under their own no-auth Keystore key, so alarms can be re-armed after a reboot before the database is unlocked. Evaluation is O(n log n) in the number of letters (n at most 256).

### PresenceSnapshot
Partner's last shared presence fields (time zone, sleep window, mood, battery band, city, activity) with the time received. Single row.

Implementation (M9A, ADR-092): the time zone and sleep window are not a row of their own. Each person's share is one item of the singleton shared collection 0x0401 in `shared_item`, at most one per phone (one register per author), stored in the encrypted database on both phones; a withdrawal removes the item and the value with it. This person's own sleep hours are the setting row `skies.sleepHours` (the phone's own, not pairing-scoped); the sharing choices are the setting rows `share.localTime`, `share.sleepWindow` and `share.pausedAll`. O(1) to read and write.

### DeckProgress
Deck identifier, card identifier, my committed answer hash, my answer (sealed until reveal), partner commit hash, revealed answer, state.

Implementation (M9C, daily question only, ADR-095): no table. Each answer is a register of the singleton shared collection type 0x0301 in `shared_item` (commit, then reveal), so both phones hold it in the encrypted database. This phone's openings and pins are in one settings row, `daily.records`: per answered day, the day, card id, own item id, nonce, answer, the partner's pinned item id and commitment, the revealed-here flag and the landed flag (the register was written or seen once, so it is never written again after a removal). It is base64 of a versioned binary layout, at most 64 records, and pairing-scoped. Each phone drops its own days older than 60, from the collection and the row. Evaluation reads the newest 256 items and looks up the records' own and pinned items by primary key, O(n log n) for n ≤ 256 items.

### StatCounter
Local-only counters (call seconds, watch seconds, messages, stickers) keyed by day for the stats feature, retained for a bounded number of days then rolled into monthly totals.

### LocationShare
Share identifier, direction (Mine, Partner), mode, precision, start, expiry, state (Requested, Active, Paused, Ended, Expired), last sequence, last point (kept only while active, wiped at end), reminder markers, confirmation deadline. Retention: ended shares keep only a system-line record without coordinates.

As built (part 1, ADR-106): no table. This phone's own live share is one setting row, `location.ownShare`, holding `v1;<share id hex>;<precision>;<start ms>;<end ms>;<reserved sequence>` (wall-clock start and end, at most 24 hours apart): never a coordinate. It is written when the share starts and on extend and precision changes, and deleted when the share ends (at the next unlock if storage was locked then); a damaged row is dropped and the share ends. Outside the database, a ledger (ADR-106 amendment; app-private preferences `nook_location_ledger`, AES-256-GCM-wrapped under its own no-auth Keystore key `nook.location-ledger`, label `nook/v1/wrap/location-ledger`) holds `v2|<live>|<owed>|<refused>`: the live mark (share id, highest reserved sequence, boot-clock deadline and the boot-clock time it was written; sequences are reserved 256 at a time here, so this works while Nook is locked), at most 8 owed Stops (share id, reason, and the wall-clock end of the share, until which the Stop is sent at every session) and at most 8 partner share ids this phone stopped seeing. A share is offered as interrupted after a process death only when its row and the live mark agree, and runs again only on the person's tap. A failed write erases the file (or destroys its key). No coordinate, no name; unpairing empties it. The partner's share (point, accuracy, trail of at most 64 points, the last 32 ended share ids) and both directions' requests live in memory only and are wiped at the end. Other rows: `location.gridSeed` (16 random bytes as hex, from which HKDF derives the pairing's grid offsets and switching margins for Approximate and City; deleted with the pairing, like `location.ownShare`), and the switches `location.paused`, `location.neverAccept` and `location.ownPosition` ("on" or "off", absent means off). Chat system lines use the codes `location.started`, `location.ended`, `location.partnerStarted`, `location.partnerEnded`, `location.sentOnce`, `location.partnerOnce`, `location.asked` and `location.partnerAsked`: own rows, never sent, no coordinates.

As built (part 2, ADR-117): the own share row's start and end may be up to 7 days apart. The ledger is now `v3|<live>|<owed>|<refused>`, whose live mark adds the share's confirmation deadline on the boot clock and the wall clock (`id,reserved,deadline,written,confirmBoot,confirmWall`); `v2` is still read (no confirmation deadline, as for a share of at most a day). A Find each other share is never written to the row or the live mark. New setting rows: `location.mailbox` ("Keep updating when not connected", "on" or "off", absent means off; this phone's own) and `location.partnerMailbox` (what the partner's last session announced: `0`, `1` for Caps bits 31 and 33, `2` with bit 24 too; pairing-scoped, deleted with the pairing). Mailbox location messages that arrive while storage is locked wait in memory only (at most 4). No coordinate is stored anywhere.

### Place
Name, coordinates, radius, notify-on-arrive and notify-on-leave flags. Local only; never synchronized wholesale.

### SafeWalk
Share reference, destination place or pin, deadline, state, last check-in time, alert state.

### HistoryDigest
Day, message count, identifier rolling hash, attachment count and hash, last verified time.

Implementation (M6B, schema 7, ADR-071): `history_day` (day primary key, count, hash of 16 bytes) caches whole days' digests of covered messages; there are no attachment fields, and no verified time (a check runs on every session). `history_dirty` (prefix primary key: the first 7 characters of a message identifier) is filled by SQLite triggers on `message` and emptied when a check forgets the days it names. Both tables are bounded: at most one row per day since the pairing, and at most 4,096 dirty marks (past that, a write drops the whole day cache instead). `message.pairing_epoch` (integer, default 0) is stamped by an insert trigger from the setting `history.pairing_epoch`, which every unpairing advances; checks cover only the current epoch. A day's messages are read as a primary-key range, O(m + log n), checked by a query-plan test.

### RestoreSession
Role (Source, Requester), token hash, expiry, scope, state, last committed cursor per category, counts, audit identifiers.

Implementation (M6B part 2a, ADR-072): no table and no schema change. The restore state is pairing-scoped settings (`RestoreKeys`), deleted by any unpairing:
- the source's partner identity, cursor (oldest acknowledged identifier), acknowledged count, the read position saved at the swap and the swap time;
- a Cancel owed to the partner;
- the requester's partner identity, planned count and imported count;
- the shared hold.

A mailbox wipe owed after a swap (`restore.mailbox_wipe_owed`) is kept outside the pairing scope until the wipe is done.

Restored media (M6B part 2b, ADR-073), with one index (schema 8):
- **Source grant settings:** the restore secret, sealed under the vault key and bound to the partner, stored hex; the partner it serves; and when it ends (14 days after the swap). They outlive the text restore. MediaDone, Cancel, "Stop", expiry or an unpairing deletes them, and with the secret every restored key.
  A separate mark records the swap time a grant ended for, so it is never opened again for the same restore.
- **Requester settings:** the MediaPlan's item count and bytes, a "MediaDone owed" mark, how many sessions MediaDone was sent in (at most three), and the 14-day horizon after which restored files still to fetch are given up.
- **Attachment rows:** a restored item's row has source Restored, is not accepted until the person chooses, and holds its 32-byte key like a live offer's (sealed under the vault key once its partial file exists). Once fetched it settles as Sent or Received by its message's direction. A given-up row is Failed, not accepted and keyless; its partial file name stays only until the transfer engine shreds the file. Schema 8 adds `index_attachment_restored` (source, accepted, created time, identifier), so the chosen restored files are read newest first as a range, O(log n + k), and `index_attachment_partial` (partial file name), so the given-up partial files to shred are found among the few rows with a partial file, O(log n + p). The source's grant settings are deleted at MediaDone, Cancel, "Stop" or unpairing; past their end they no longer serve anything and are deleted at the source's next session.

Chat decides "this pairing" for receipts, edits, deletions and reactions by the pairing epoch (ADR-072 amendment item 13): a message is of this pairing when its epoch is current and it was created at or after the pairing time, or written after epochs existed (a restore's import).

Archive imports (ADR-082 item 7) set pairing epoch -2 and the archived flag (schema 9, default 0) on the messages they insert (the insert trigger stamps the current epoch; the import moves its own rows in the same transaction). Epochs are 0 or more, so these rows are never of the current pairing: not in history digests, repair, restore or the chat, only in the read-only earlier history. The chat window and its cursor seek the archived = 0 half of the (archived, created time, identifier) index and the earlier history the archived = 1 half, each O(k + log n) however large the other half is. Imported created times are clamped below the current pairing's start (or to the import time when unpaired), so the newest-message and unread queries reach imported rows only past the pairing's first message; the newest own identifier skips them explicitly. Their attachments are Complete with source Sent or Received by direction, so the vault shows them; a sticker's file is the library's, keyed by content hash with file identifier `sticker-<hex>`.

The restore token is the invitation's pairing secret: it lives only in the pairing state and goes with it. The audit lines are `message` rows of kind System, written as own Delivered rows (so they never become the read position sent to the partner), whose body is a stable code (`SystemLines`) the chat screen translates. Capture notices (ADR-101) are also System rows, but they travel. The capturing phone writes an own row, which goes through the outbox like a message (Queued, Sent, then Delivered or Read). The partner's phone stores an incoming Delivered row under the same identifier, and that row can become the read position like any incoming message. Own capture rows are left out of the delivery hold's count and of the waiting count. No System row is ever edited, deleted for both or reacted to; the queries exclude kind System. The chat screen shows restore codes only on own rows. Restorable messages are read newest first as a primary-key range below the cursor, at most 200 rows a page, O(k + s + log n) for k rows read and s non-restorable rows skipped; an import inserts with "ignore" on the identifier, O(log n) per message.

### BuddyBackupHeld (on the partner's phone) and BuddyBackupMine
Held: opaque blob file reference, version, size, received time (content unreadable). Mine: last sent version, recovery check value (not the code), schedule.

### GameSession
Game identifier, type, state, participants, move log reference (shared collection), state hash, started and ended times, result summary.

Implementation (M9F, ADR-099): no table. A game is a header item of the singleton shared collection 0x0302 in `shared_item` (kind, who moves first, parameters, the game it rematches), and each move is another item of that collection naming its game, so both phones hold the log in the encrypted database. State, state hash and result are never stored: they are replayed from the log on each read (core:games `GameReplay`, O(m log m) for m ≤ 128 moves). Participants are the header's author (slot 0) and the partner. This phone's openings for "Would you rather" picks (game, round, nonce, pick, revealed flag) are one settings row, `games.openings`: base64 of a versioned binary layout (version 2), one entry per game for the latest round this phone committed in, at most 32, pairing-scoped. An entry is kept after its reveal, as this phone's record that it revealed (ADR-099 item 6), and dropped once its game's header is gone. At most 8 unfinished and 12 finished games are kept; a read covers at most 4,096 items.

### DeckCard and DeckState
Deck identifier, card identifier, level, text, origin (BuiltIn, Custom, Imported); state per game of seen, answered, committed hashes.

### IntimacyProfile and Intimacy Store
A separate encrypted database file and attachment area under the intimacy key tier: profile (enabled flag, lock policy, levels, safe word label), activities, sealed notes, custom cards, gallery items, boundaries lists (only my own answers; mutual results kept as computed matches), session records. Wrapped key row stored outside, never readable while locked.

Implementation (M9G part 1, ADR-109): no database. The store is one sealed record in `files/intimacy/store.bin` (XChaCha20-Poly1305 under the Intimacy key, label `nook/v1/intimacy/store`, at most 8 KiB, rewritten whole and atomically): version, the X25519 private half of the pair key (32 bytes), the heat level, 24 boundaries answers (Unset, Yes, Maybe, No), the current boundaries run (run id, scalar, 24 round-1 values), the pinned partner run (run id, round-1 hash, the reply it pinned for this phone's run, void flag) and up to 64 opened note identifiers. The Intimacy key's only copy is `files/intimacy/key.bin`, wrapped under the Keystore alias `intimacy` that needs fresh user authentication (15 s window); nothing outside feature:intimacy has a path, class or query for either file. Shared state (activity, stances, boundaries rounds, notes, invitations and replies) lives in the shared collections 0x0601 to 0x0605 in `shared_item` and `shared_op`, every value but the public key sealed under the pair key (PROTOCOL.md section 12.5). Turning the mode off destroys the Keystore key, then overwrites and deletes both files. Not built yet: custom cards, gallery items, session records, lock policy and safe word.

### Mailbox records (M5B, ADR-067; not in the database)
Two Keystore-wrapped files in the no-backup key directory, each a version byte and a mailbox ratchet state (MailboxStateCodec; at most about 44 KiB):

- **Sending** (`mailbox-send.key`, key needs an unlocked device): up to two sending generations, each with its topic and tag keys, its day tree (at most 33 nodes) and its day chain. Rewritten atomically after every send and seeding; never held in memory beyond one operation.
- **Early inbox** (ADR-086; only while "Receive short messages while Nook is closed" is on): the box (`early-inbox.key`, appendable while the phone is locked) holds an X25519 public key, a tag key and at most 64 sealed messages, each named by a 16-byte keyed hash of its id (at most about 50 KiB). The keys record (`early-keys.key`, readable only while the device is unlocked) holds the private key and the 32-byte pairing binding. Both are shredded once the chat took every message.
- **Receiving** (`mailbox-receive.key`, readable while the phone is locked; only while the Companion Link is on): up to two receiving generations, each with its topic and tag keys, its day tree (at most 129 nodes with punctured days), at most two day chains (three transiently) and at most 256 skipped keys with their expiry. Rewritten atomically after every accepted frame and whenever the clock moves its floors.

Both are crypto-shredded when the partner is removed or unverified and on wipe; the receiving one also when the link is turned off. A record that can never open again or does not decode is deleted, and the next session reseeds it.

## 2. Access Patterns and Complexity Targets

| Pattern | Approach | Target |
|---------|----------|--------|
| Load the latest page of chat | Keyset pagination on (created time, identifier) descending | O(page size + log n) |
| Load older page | Same index with a cursor | O(page size + log n) |
| Insert message | Single indexed insert | O(log n) |
| Duplicate detection on receive | Unique constraint on the identifier, checked in the transaction that stores the message (ADR-065 item 4); signaling frames keep the bounded in-memory set | O(log n) |
| Outbox scan | Index on state (ADR-035) | O(log n + q) where q is queue size |
| Expiry sweep | Index on disappear deadline, ordered (ADR-035) | O(k + log n) where k is expired items |
| Vault grid | Index on (kind, created time), keyset on (created time, identifier), complete items only, joined to the message for view-once, deleted and capture protection (ADR-069); a sent-or-received filter can scan past rows of the other source | O(page size + log n), O(page size + skipped + log n) with the filter |
| Transfers to run | Index on (transfer state, source, created time), accepted incoming items ordered by kind priority | O(log n + k) for k waiting items, k bounded per call |
| Message search (local full-text, P2) | FTS index on body | O(log n + matches) |
| Resume position lookup | Primary key | O(log n) |
| Pinned bar (ADR-108) | Shared items of 0x0203 (at most 64), then Message by primary key for at most 20 | O(64 log n) |
| Starred page (ADR-108) | starred_message joined to Message by primary key, ordered by created time | O(s log s) for s ≤ 1,000 stars |
| Jump to a pinned or starred message | Count of newer messages on the (archived, created time, identifier) index, capped at 5,000 | O(min(k, 5,000) + log n) |
| Sticker lookup by hash (dedupe) | Unique index on hash | O(log n) |
| Open a pack | Index on (pack, position key) with lazy decoding | O(page size + log n) |
| Sticker tag search | Prefix index on tags | O(log n + matches) |
| Missing shared operations on connect | Primary key range (collection, author, counter) | O(d + c) for d missed operations and c collections |
| Shared list render | Index on (collection, deleted, position key, item) | O(page size + log n) |
| Dates list and reminder plan (ADR-110) | One bounded read of the dates collection; rows O(n log n); reminder plan O(n · 16 log 16) | n at most 1,000 |
| Our story page (ADR-110) | One bounded read, sorted by (day, identifier) descending; a page ends at a key found by binary search | O(n log n) per change, O(log n + page) per page |
| Our story suggestion facts | First message: seek on (archived, created time, identifier); calls: session log, at most 200 rows | O(log n + k) and O(200) |
| Doodle board open (ADR-115) | Same index, at most 4,001 items; strokes decoded once and reused while their bytes stay the same | O(n + log N) per read, O(new strokes) to draw |
| Doodle boards overview (ADR-115) | Same index, one item of each of the ten places | O(10 log N) |
| Apply one shared operation | Primary keys and the (collection, item) index | O(log n + k) for k operations of that item (k at most 256) |
| Shared compaction pass | Index on (collection, gc pending, item), resuming after a cursor | O(64 log n) a pass; an item waiting for an Ack is visited once per Ack or summary |
| Shared storage budget and partner quota | Sum over shared_collection.bytes; count where origin is the partner | O(c) per accepted batch, c at most 1,024 |
| History day digest compare | Index on day | O(days) steady state, O(differences) repair |
| Restore page read | Keyset on message identifier descending | O(page size + log n) |
| Game move replay | Ordered log by sequence | O(moves) on repair only |
| Active location shares | Index on state (ADR-035) | O(log n + active shares) |
| Sealed items due for reveal | Index on reveal instant, ordered scan | O(k + log n) |
| Pairing gate checks (revoked identity, used invitation) | Primary key on a table capped at 16 rows | O(1) |
| Partner trust check before any feature acts | In-memory status refreshed on unlock and after pairing changes (ADR-045 item 2) | O(1) |

## 3. Retention and Cleanup

- Disappearing messages are removed by a sweeper that runs at start, on every session, and when the earliest deadline comes: one timer armed at the next deadline, capped at one hour so wall-clock changes are noticed (ADR-068). View-once items are crypto-shredded when consumed. Deleting a message also crypto-shreds its attachment, on both phones (ADR-069).
- Deleting an attachment (crypto-shredding) removes the row holding the wrapped key and thumbnail first, then checkpoints and truncates the write-ahead log so no old page with that row stays, then overwrites the file once with random bytes and deletes it. The startup sweeper shreds temporary files, vault files no row names, and partial files no row names.
- The sweeper processes in bounded batches so a large expiry set never blocks.
- SessionLog and CrashRecord are pruned by count on insert.

## 4. Migration Policy

Schema 3 (M5) adds RatchetRecord, the message capture-protected flag and edited time, the message (edited time), (direction, created time, identifier) and (state, direction, identifier) indexes (the last replacing (state)) and the reaction (author, time) index, in one migration from schema 2.

Schema 4 (M5A) adds the shared collection tables (ADR-066). Schema 5 (M6) rebuilds the attachment table with the transfer columns above (vault file name and wrapped key become nullable) and adds the transfer index (ADR-068). Schema 6 (M6A) adds StickerPack, Sticker, StickerMembership and StickerTag (ADR-070); the message and attachment kinds gain Sticker. Schema 10 (ADR-108) adds StarredMessage (`starred_message`) and nothing else; its migration test builds schema 9 with representative data and checks the chat, the foreign key refusal and the cascade.

Schema 11 (M9D, ADR-114) adds the CallNote table and its two indexes; no row changes.

Every schema change increments the version, ships an explicit migration, and is covered by a migration test that opens a database built at each previous version with representative data. Destructive fallback migration is forbidden.

## 5. Integrity

- Foreign keys enforced.
- Message and Attachment writes in a single transaction.
- On startup an integrity check reconciles attachment rows with files on disk: orphan files are removed; rows pointing to missing files are marked Failed.
