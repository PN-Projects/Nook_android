package nook.core.storage

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.crypto.SecretBytes
import nook.core.storage.db.DatabaseOpener
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.SqlCipherKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * M5 acceptance: a 500,000-message history pages smoothly (ROADMAP.md M5, DATA_MODEL.md complexity targets). Every
 * query the chat screen and engine run is timed on the encrypted database at full size, and each must stay within a
 * bound that does not depend on the history size. Opt-in, because building the fixture writes about 100 MB:
 *
 *   adb shell am instrument -w -e nook.fixture true -e class nook.core.storage.ChatPagingFixtureTest \
 *     nook.core.storage.test/androidx.test.runner.AndroidJUnitRunner
 *
 * Timings are reported as instrumentation status lines (results in docs/perf/chat-paging.md).
 */
@RunWith(AndroidJUnit4::class)
class ChatPagingFixtureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val key = SqlCipherKey.from(SecretBytes.random(SqlCipherKey.KEY_SIZE, JvmSecureRandomSource()))
    private var database: NookDatabase? = null

    @After
    fun tearDown() {
        database?.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun halfAMillionMessagesPageInBoundedTime() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("nook.fixture") == "true")
        context.deleteDatabase(NAME)
        context.getDatabasePath(NAME).parentFile?.mkdirs() // SQLCipher does not create the directory.
        val db = DatabaseOpener.open(context, key, NAME).also { database = it }
        val results = Bundle()
        results.putString("build_ms", elapsed { fill(db) }.toString())
        val chat = db.chatDao()
        assertEquals(TOTAL.toLong(), chat.count())

        val first = timed(results, "window_200_ms", WINDOW_BOUND_MS) { chat.window(Long.MIN_VALUE, "", 200).first() }
        assertEquals(200, first.size)
        assertTrue("newest first", first.first().message.createdAt >= first.last().message.createdAt)
        val big = timed(results, "window_5000_ms", BIG_WINDOW_BOUND_MS) {
            chat.window(Long.MIN_VALUE, "", MAX_WINDOW).first()
        }
        assertEquals(MAX_WINDOW, big.size)
        timed(results, "cursor_at_4999_ms", QUERY_BOUND_MS) { chat.cursorAt(MAX_WINDOW - 1) }
        val queued = timed(results, "undelivered_64_ms", QUERY_BOUND_MS) { chat.undelivered("", PAGE) }
        assertEquals(PAGE, queued.size)
        val waiting = timed(results, "waiting_count_ms", QUERY_BOUND_MS) { chat.waitingCount().first() }
        assertEquals(QUEUED, waiting)
        timed(results, "changed_since_ms", QUERY_BOUND_MS) { chat.changedSince(0, PAGE) }
        val newest = timed(results, "newest_incoming_ms", QUERY_BOUND_MS) { chat.newestIncomingId(Long.MIN_VALUE) }
        timed(results, "newest_outgoing_ms", QUERY_BOUND_MS) { chat.newestOutgoingId() }
        assertEquals((TOTAL - 1).toString().padStart(ID_LENGTH, '0'), newest)
        timed(results, "read_up_to_ms", QUERY_BOUND_MS) {
            chat.markReadUpTo(checkNotNull(newest), START_MILLIS, Long.MIN_VALUE)
        }
        val unread = timed(results, "unread_after_ms", QUERY_BOUND_MS) {
            chat.unreadAfter(START_MILLIS + TOTAL - UNREAD * 2, "").first()
        }
        assertEquals(UNREAD, unread)
        timed(results, "reactions_since_ms", QUERY_BOUND_MS) { db.reactionDao().mineSince(0, PAGE) }
        instrumentation.sendStatus(0, results)
    }

    /**
     * ADR-082: a large imported history (archived rows) beside a fresh pairing of a few live messages. The chat window
     * and cursor seek the live half of index_message_archived_created_id and the earlier history its archived half, so
     * none of them walks the other's rows.
     */
    @Test
    fun aLargeImportedHistoryDoesNotSlowTheChat() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("nook.fixture") == "true")
        context.deleteDatabase(NAME)
        context.getDatabasePath(NAME).parentFile?.mkdirs()
        val db = DatabaseOpener.open(context, key, NAME).also { database = it }
        val results = Bundle()
        results.putString("build_ms", elapsed { fill(db, total = IMPORTED, archived = true) }.toString())
        fill(db, total = LIVE, archived = false, from = IMPORTED)
        val chat = db.chatDao()
        val window = timed(results, "imported_window_200_ms", WINDOW_BOUND_MS) {
            chat.window(Long.MIN_VALUE, "", 200).first()
        }
        assertEquals(LIVE, window.size)
        timed(results, "imported_cursor_at_199_ms", QUERY_BOUND_MS) { chat.cursorAt(199) }
        val archive = db.archiveDao()
        val earlier = timed(results, "earlier_page_ms", QUERY_BOUND_MS) {
            archive.earlierPage(Long.MAX_VALUE, "~", PAGE)
        }
        assertEquals(PAGE, earlier.size)
        // A cursor in the middle of the imported rows: a row-value range seeks it (protocol re-review), so a deep page
        // costs what the first does.
        val middle = db.openHelper.readableDatabase.query(
            "SELECT created_at, id FROM message WHERE archived = 1 ORDER BY created_at, id " +
                "LIMIT 1 OFFSET ${IMPORTED / 2}",
        ).use {
            it.moveToFirst()
            it.getLong(0) to it.getString(1)
        }
        val deep = timed(results, "earlier_deep_page_ms", QUERY_BOUND_MS) {
            archive.earlierPage(middle.first, middle.second, PAGE)
        }
        assertEquals(PAGE, deep.size)
        timed(results, "newest_outgoing_imported_ms", QUERY_BOUND_MS) { chat.newestOutgoingId() }
        instrumentation.sendStatus(0, results)
    }

    /** 500,000 rows in batches of 10,000 per transaction: alternating directions, a tail of queued messages. */
    private fun fill(db: NookDatabase, total: Int = TOTAL, archived: Boolean = false, from: Int = 0) {
        val writable = db.openHelper.writableDatabase
        val insert = writable.compileStatement(
            "INSERT INTO message (id, direction, kind, body, reply_to, state, failure_code, created_at, sent_at, " +
                "delivered_at, read_at, disappear_after_seconds, disappear_deadline, view_once, view_once_consumed, " +
                "edited, deleted, attachment_id, retry_count, next_attempt_at, capture_protected, edited_at) " +
                "VALUES (?, ?, 'Text', ?, NULL, ?, NULL, ?, ?, NULL, NULL, NULL, NULL, 0, 0, 0, 0, NULL, 0, NULL, " +
                "0, NULL)",
        )
        var index = from
        while (index < from + total) {
            writable.beginTransaction()
            try {
                repeat(minOf(BATCH, from + total - index)) {
                    val outgoing = index % 2 == 0
                    val state = when {
                        archived -> "Read"
                        index >= TOTAL - QUEUED * 2 && outgoing -> "Queued"
                        outgoing -> "Read"
                        else -> "Delivered"
                    }
                    insert.clearBindings()
                    insert.bindString(1, index.toString().padStart(ID_LENGTH, '0'))
                    insert.bindString(2, if (outgoing) "Outgoing" else "Incoming")
                    insert.bindString(3, "fixture message number $index with a body of ordinary length")
                    insert.bindString(4, state)
                    insert.bindLong(5, START_MILLIS + index)
                    insert.bindLong(6, START_MILLIS + index)
                    insert.executeInsert()
                    index++
                }
                if (archived) {
                    // As the importer marks them (ArchiveDao.markArchived), after the insert trigger's epoch.
                    writable.execSQL("UPDATE message SET pairing_epoch = -2, archived = 1 WHERE archived = 0")
                }
                writable.setTransactionSuccessful()
            } finally {
                writable.endTransaction()
            }
        }
    }

    private inline fun <T> timed(results: Bundle, name: String, boundMs: Long, block: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        val value = block()
        val ms = SystemClock.elapsedRealtime() - start
        results.putString(name, ms.toString())
        assertTrue("$name took $ms ms (bound $boundMs)", ms <= boundMs)
        return value
    }

    private inline fun elapsed(block: () -> Unit): Long {
        val start = SystemClock.elapsedRealtime()
        block()
        return SystemClock.elapsedRealtime() - start
    }

    private companion object {
        const val NAME = "chat-paging-fixture.db"
        const val IMPORTED = 300_000
        const val LIVE = 10
        const val TOTAL = 500_000
        const val BATCH = 10_000
        const val QUEUED = 1_000
        const val UNREAD = 500
        const val PAGE = 64
        const val MAX_WINDOW = 5_000
        const val ID_LENGTH = 26
        const val START_MILLIS = 1_700_000_000_000L

        /** Generous for an emulator; a phone is faster. What matters is that none grows with the history. */
        const val WINDOW_BOUND_MS = 500L
        const val BIG_WINDOW_BOUND_MS = 5_000L
        const val QUERY_BOUND_MS = 250L
    }
}
