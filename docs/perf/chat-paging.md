# Chat Paging Fixture (M5)

ROADMAP.md M5 acceptance: a 500,000-message history pages smoothly (DATA_MODEL.md complexity targets).

## What is measured

`core/storage/src/androidTest/kotlin/nook/core/storage/ChatPagingFixtureTest.kt`. The fixture is opt-in, because it writes about 100 MB:

```
adb shell am instrument -w -r -e nook.fixture true -e class nook.core.storage.ChatPagingFixtureTest \
  nook.core.storage.test/androidx.test.runner.AndroidJUnitRunner
```

**The fixture database.**
- 500,000 messages in the SQLCipher-encrypted database, written in 10,000-row transactions.
- Directions alternate. Outgoing rows are Read, except a tail of 1,000 Queued; incoming rows are Delivered.
- There are also reactions and an unread tail.

**What each query is held to.** Every query the chat screen and the chat engine run is timed once at full size. Each must stay within a bound that does not depend on the history size:
- 500 ms for the 200-row window.
- 5,000 ms for the 5,000-row window.
- 250 ms for every other query.

A query over its bound fails the test.

## Results

### Runs: 2026-12-23 (schema 3)

**Environment:**
- Android emulator Medium_Phone_API_36.1 (x86_64, swiftshader).
- Host: Intel Core i7-12650H, Windows 11.
- Debug build of the test APK.

| Query (what calls it) | Run 1 (ms) | Run 2 (ms) | Bound (ms) |
|---|---|---|---|
| Build the fixture (500,000 inserts) | 31,677 | 31,106 | none |
| Newest 200 rows with reactions and replies (chat screen) | 77 | 88 | 500 |
| Newest 5,000 rows (the screen's largest window) | 97 | 96 | 5,000 |
| Keyset cursor at row 4,999 | 1 | 2 | 250 |
| Outbox page of 64 undelivered rows | 3 | 2 | 250 |
| Waiting count ("2 messages waiting") | 3 | 3 | 250 |
| Own changes since a time | 1 | 0 | 250 |
| Newest incoming message | 1 | 1 | 250 |
| Newest own identifier (once per process start) | 0 | 1 | 250 |
| Read receipt applied up to an identifier | 2 | 2 | 250 |
| Unread count after the read marker | 5 | 6 | 250 |
| Own reactions since a time | 1 | 1 | 250 |

## What the runs found

- **The outbox query.** An earlier run, before the queries named their indexes, took 892 ms. At 500,000 rows SQLite's planner chose a scan of the (direction, created, id) index, about 250,000 rows. Schema 3 replaced the (state) index with (state, direction, id), and the chat queries now name their index with INDEXED BY.
- **The newest own identifier.** As a single `MAX(id)` filtered only on direction, it took 223 to 228 ms. That was a scan of every outgoing row, just under its bound and growing with the history. It is now one index seek per message state. A JVM test (`ChatQueryCoverageTest`) checks that the query lists every state.

## Limits of this evidence

- **Emulator only.** These figures come from an emulator on a fast desktop. A mid-range phone's flash and CPU will be slower, so the margins (2 ms against 250 ms) matter more than the absolute values. They have not been measured on a physical phone.
- **One shape of history.** The fixture is a single history with ordinary body lengths and few reactions. Long bodies, many reactions or a large outbox were not measured.
