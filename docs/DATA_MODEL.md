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
Identifier (time-sortable, primary key), direction (Outgoing, Incoming), kind (Text, Photo, Video, VoiceNote, File, System), body (text or a caption), reply-to identifier, state (Queued, Sending, Sent, Delivered, Read, Failed), failure code, created time, sent time, delivered time, read time, disappear-after seconds, disappear deadline, view-once flag, view-once consumed flag, edited flag, deleted flag, attachment identifier.

Indexes: primary key; (created time, identifier) for keyset pagination; (state) for outbox scanning; (disappear deadline) for the expiry sweeper (ordinary B-tree indexes, not partial: ADR-035).

### Attachment
Identifier, message identifier, kind, file name stored in vault (random), display name, byte size, MIME type, content hash, wrapped per-file key, thumbnail blob (small), width, height, duration, transfer state (Pending, Transferring, Complete, Failed), bytes transferred (for resume), source (Sent, Received), saved-to-vault flag, exported flag.

### Reaction
Message identifier, author (Me or Partner), emoji, time. Unique on (message identifier, author).

### Outbox
Not a separate table: the Message table with state Queued or Sending plus a retry count and next-attempt time is the outbox. An index on state makes scanning proportional to the queue length plus log n, not to history size (ADR-035).

### WatchProgress
File fingerprint (primary key), display name, last position, duration, last watched time, preferred audio language, preferred subtitle language.

### SubtitleAsset
Fingerprint of the video, language tag, label, encrypted file reference, source (Mine, Partner).

### SessionLog
Start time, end time, end reason code, ICE path type (host, server reflexive, relay), average and worst round-trip time, mode flags. Retention capped at the most recent 200 rows. No addresses stored.

### Setting
Key and value pairs for user preferences. Typed accessors in core:storage.

### CrashRecord
Redacted error code, module, time, short stack signature. Capped at 50 rows. Local only.

### StickerPack
Identifier, name, cover sticker hash, origin (Mine, FromPartner, Shared, BuiltIn), kind (Static, Animated, Mixed), locked flag, sort position, created and updated times, sticker count, shared-collection identifier when collaborative.

### Sticker
Content hash (unique per stored file), vault file reference, wrapped file key, format (static or animated), width, height, frame count, duration, byte size, tags (up to three), sensitive flag, source kind (Image, Gif, Video, Text, Drawing, Received, BuiltIn), created time, use count, last used time, favorite flag, thumbnail blob.

### StickerMembership
Pack identifier, sticker hash, position key (fractional ordering), added time. Unique on (pack, sticker hash). A sticker file is shared by reference across packs; the file and key are destroyed when the last membership is removed and the sticker is not a favorite.

### SharedOp
Collection identifier, author, per-author counter, logical clock, kind, target item identifier, sealed payload, acknowledged flag. Primary key (author, counter); index on (collection, logical clock).

### SharedItem (materialized state)
Collection identifier, item identifier, type, current payload, last logical clock, author, deleted flag, position key. Index on (collection, position key) and (collection, type). Materialization is derived from operations and can be rebuilt.

### SealedItem
Identifier, direction (ToPartner, FromPartner), kind (Scheduled, OpenWhen, VoiceAlarm, Anniversary), label, reveal instant (UTC) or condition label, payload attachment identifier, state (Sealed, Revealed, Opened), opened time, tamper flag.

### PresenceSnapshot
Partner's last shared presence fields (time zone, sleep window, mood, battery band, city, activity) with the time received. Single row.

### DeckProgress
Deck identifier, card identifier, my committed answer hash, my answer (sealed until reveal), partner commit hash, revealed answer, state.

### StatCounter
Local-only counters (call seconds, watch seconds, messages, stickers) keyed by day for the stats feature, retained for a bounded number of days then rolled into monthly totals.

### LocationShare
Share identifier, direction (Mine, Partner), mode, precision, start, expiry, state (Requested, Active, Paused, Ended, Expired), last sequence, last point (kept only while active, wiped at end), reminder markers, confirmation deadline. Retention: ended shares keep only a system-line record without coordinates.

### Place
Name, coordinates, radius, notify-on-arrive and notify-on-leave flags. Local only; never synchronized wholesale.

### SafeWalk
Share reference, destination place or pin, deadline, state, last check-in time, alert state.

### HistoryDigest
Day, message count, identifier rolling hash, attachment count and hash, last verified time.

### RestoreSession
Role (Source, Requester), token hash, expiry, scope, state, last committed cursor per category, counts, audit identifiers.

### BuddyBackupHeld (on the partner's phone) and BuddyBackupMine
Held: opaque blob file reference, version, size, received time (content unreadable). Mine: last sent version, recovery check value (not the code), schedule.

### GameSession
Game identifier, type, state, participants, move log reference (shared collection), state hash, started and ended times, result summary.

### DeckCard and DeckState
Deck identifier, card identifier, level, text, origin (BuiltIn, Custom, Imported); state per game of seen, answered, committed hashes.

### IntimacyProfile and Intimacy Store
A separate encrypted database file and attachment area under the intimacy key tier: profile (enabled flag, lock policy, levels, safe word label), activities, sealed notes, custom cards, gallery items, boundaries lists (only my own answers; mutual results kept as computed matches), session records. Wrapped key row stored outside, never readable while locked.

## 2. Access Patterns and Complexity Targets

| Pattern | Approach | Target |
|---------|----------|--------|
| Load the latest page of chat | Keyset pagination on (created time, identifier) descending | O(page size + log n) |
| Load older page | Same index with a cursor | O(page size + log n) |
| Insert message | Single indexed insert | O(log n) |
| Duplicate detection on receive | In-memory bounded recent-identifier set, then unique constraint | O(1) expected, O(log n) worst |
| Outbox scan | Index on state (ADR-035) | O(log n + q) where q is queue size |
| Expiry sweep | Index on disappear deadline, ordered (ADR-035) | O(k + log n) where k is expired items |
| Vault grid | Index on (kind, created time) with keyset paging and thumbnail blobs only | O(page size + log n) |
| Message search (local full-text, P2) | FTS index on body | O(log n + matches) |
| Resume position lookup | Primary key | O(log n) |
| Sticker lookup by hash (dedupe) | Unique index on hash | O(log n) |
| Open a pack | Index on (pack, position key) with lazy decoding | O(page size + log n) |
| Sticker tag search | Prefix index on tags | O(log n + matches) |
| Missing shared operations on connect | Index on (author, counter) range | O(d) for d missed operations |
| Shared list render | Index on (collection, position key) | O(page size + log n) |
| History day digest compare | Index on day | O(days) steady state, O(differences) repair |
| Restore page read | Keyset on message identifier descending | O(page size + log n) |
| Game move replay | Ordered log by sequence | O(moves) on repair only |
| Active location shares | Index on state (ADR-035) | O(log n + active shares) |
| Sealed items due for reveal | Index on reveal instant, ordered scan | O(k + log n) |
| Pairing gate checks (revoked identity, used invitation) | Primary key on a table capped at 16 rows | O(1) |
| Partner trust check before any feature acts | In-memory status refreshed on unlock and after pairing changes (ADR-045 item 2) | O(1) |

## 3. Retention and Cleanup

- Disappearing messages and view-once content are removed by a sweeper that runs on app foreground, on connect, and on a coarse timer while the service is active. Deleting an attachment overwrites the file content once with random bytes, then deletes the file, then removes the wrapped key row.
- The sweeper processes in bounded batches so a large expiry set never blocks.
- SessionLog and CrashRecord are pruned by count on insert.

## 4. Migration Policy

Every schema change increments the version, ships an explicit migration, and is covered by a migration test that opens a database built at each previous version with representative data. Destructive fallback migration is forbidden.

## 5. Integrity

- Foreign keys enforced.
- Message and Attachment writes in a single transaction.
- On startup an integrity check reconciles attachment rows with files on disk: orphan files are removed; rows pointing to missing files are marked Failed.
