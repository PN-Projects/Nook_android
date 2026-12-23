package nook.core.storage

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import nook.core.storage.db.HISTORY_COVERED_SELECT
import nook.core.storage.db.HISTORY_MAX_DIRTY
import nook.core.storage.db.HistoryDayEntity
import nook.core.storage.db.HistoryKeys
import nook.core.storage.db.NookDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The history queries and triggers on a real SQLite (M6B, ADR-071): messages belong to the pairing they arrived in,
 * whatever their identifier's time says; a tombstone stays covered; repairs check the covered rule again; every
 * covering change marks its prefix dirty, within a bound; and the covered read is a primary-key range.
 */
@RunWith(AndroidJUnit4::class)
class HistoryDaoTest {
    private lateinit var database: NookDatabase
    private val dao get() = database.historyDao()
    private val db: SupportSQLiteDatabase get() = database.openHelper.writableDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            NookDatabase::class.java,
        ).allowMainThreadQueries().addCallback(NookDatabase.CALLBACK).build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun anUnpairingEndsEveryEarlierMessagesCoverage() {
        insert("01K00000000000000000000001", direction = "Incoming")
        assertEquals(listOf("01K00000000000000000000001"), covered())
        dao.putDays(listOf(HistoryDayEntity(1, 1, ByteArray(16))))
        runBlocking { database.pairingDao().resetPairingData(now = 5) }
        // Kept, but of the pairing that ended: never compared again, and the cached digests went with it.
        assertEquals(emptyList<String>(), covered())
        assertEquals(emptyList<HistoryDayEntity>(), dao.days(0, 10))
        // An identifier older than the kept one (a clock that ran ahead before) still belongs to the new pairing.
        insert("01J00000000000000000000001", direction = "Incoming")
        assertEquals(listOf("01J00000000000000000000001"), covered())
        assertEquals(1L, epochOf("01J00000000000000000000001"))
    }

    @Test
    fun tombstonesStayCoveredAndRepairsCheckTheRuleAgain() {
        insert("01K00000000000000000000001", state = "Delivered", deleted = true)
        insert("01K00000000000000000000002", state = "Sent")
        insert("01K00000000000000000000003", state = "Failed")
        insert("01K00000000000000000000004", state = "Sent", viewOnce = true)
        insert("01K00000000000000000000005", state = "Delivered")
        assertEquals(listOf("01K00000000000000000000001", "01K00000000000000000000005"), covered())
        // A deletion is never undone, and a message no check covers is never put back.
        assertEquals(0, dao.requeue(listOf("01K00000000000000000000001", "01K00000000000000000000004"), 9))
        assertEquals(1, dao.requeue(listOf("01K00000000000000000000005"), 9))
        // Held by the partner: only an own, live, covered-kind message still waiting.
        val ids = (1..4).map { "01K0000000000000000000000$it" }
        assertEquals(1, dao.markHeld(ids, 9))
        assertEquals("Delivered", stateOf("01K00000000000000000000002"))
        assertEquals("Failed", stateOf("01K00000000000000000000003"))
        assertEquals("Sent", stateOf("01K00000000000000000000004"))
    }

    @Test
    fun messagesKeptFromBeforeEpochsAreComparedButNeverRepaired() {
        insert("01K00000000000000000000001", state = "Delivered")
        insert("01K00000000000000000000002", state = "Sent")
        db.execSQL("INSERT INTO setting (`key`, value) VALUES ('${HistoryKeys.LEGACY_ROWID}', '2')")
        insert("01K00000000000000000000003", state = "Delivered")
        // Still compared, so both phones' digests agree.
        assertEquals(listOf("01K00000000000000000000001", "01K00000000000000000000003"), covered())
        assertEquals(0, dao.requeue(listOf("01K00000000000000000000001"), 9))
        assertEquals(0, dao.markHeld(listOf("01K00000000000000000000002"), 9))
        assertEquals(1, dao.requeue(listOf("01K00000000000000000000003"), 9))
        // A key is minted only for an attachment whose message was just put back.
        assertEquals(0, dao.reoffer("no-such-attachment", ByteArray(32)))
    }

    @Test
    fun everyCoveringChangeMarksItsPrefix() {
        insert("01K00000000000000000000001")
        db.execSQL("DELETE FROM history_dirty")
        val changes = listOf(
            "state = 'Read'",
            "view_once = 1",
            "disappear_after_seconds = 60",
            "kind = 'System'",
        )
        changes.forEach { change ->
            db.execSQL("UPDATE message SET $change WHERE id = '01K00000000000000000000001'")
            assertEquals(change, listOf("01K0000"), dao.dirty(10))
            db.execSQL("DELETE FROM history_dirty")
        }
        db.execSQL("UPDATE message SET body = 'edited', deleted = 1 WHERE id = '01K00000000000000000000001'")
        assertEquals(emptyList<String>(), dao.dirty(10))
    }

    @Test
    fun dirtyMarksAreBoundedByDroppingTheWholeCache() {
        dao.putDays(listOf(HistoryDayEntity(1, 1, ByteArray(16))))
        db.beginTransaction()
        try {
            repeat(HISTORY_MAX_DIRTY + 5) { n -> insert(prefixId(n)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        assertEquals(HISTORY_MAX_DIRTY, count("SELECT COUNT(*) FROM history_dirty"))
        assertEquals(0, count("SELECT COUNT(*) FROM history_day"))
    }

    @Test
    fun theCoveredReadIsAPrimaryKeyRange() {
        val statement = HISTORY_COVERED_SELECT.replace(":from", "'A'").replace(":after", "''")
            .replace(":before", "'Z'").replace(":limit", "10")
        val plan = db.query("EXPLAIN QUERY PLAN $statement")
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(3)) } }
        assertTrue(plan.toString(), plan.any { "sqlite_autoindex_message_1" in it && "SEARCH" in it })
        assertTrue(plan.toString(), plan.none { "SCAN message" in it })
    }

    private fun covered(): List<String> = dao.covered("", "", "Z", 100).map { it.id }

    private fun insert(
        id: String,
        direction: String = "Outgoing",
        state: String = "Delivered",
        deleted: Boolean = false,
        viewOnce: Boolean = false,
    ) = db.execSQL(
        "INSERT INTO message (id, direction, kind, body, reply_to, state, failure_code, created_at, sent_at, " +
            "delivered_at, read_at, disappear_after_seconds, disappear_deadline, view_once, view_once_consumed, " +
            "edited, deleted, attachment_id, retry_count, next_attempt_at, capture_protected, edited_at) VALUES " +
            "('$id', '$direction', 'Text', 'b', NULL, '$state', NULL, 5, NULL, NULL, NULL, NULL, NULL, " +
            "${if (viewOnce) 1 else 0}, 0, 0, ${if (deleted) 1 else 0}, NULL, 0, NULL, 0, NULL)",
    )

    /** A distinct seven-character prefix for every [n]. */
    private fun prefixId(n: Int): String {
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        var rest = n
        val prefix = CharArray(PREFIX) { alphabet[0] }
        for (i in PREFIX - 1 downTo 0) {
            prefix[i] = alphabet[rest % alphabet.length]
            rest /= alphabet.length
        }
        return String(prefix) + "0".repeat(ID_LENGTH - PREFIX)
    }

    private fun stateOf(id: String): String =
        db.query("SELECT state FROM message WHERE id = '$id'").use {
            it.moveToFirst()
            it.getString(0)
        }

    private fun epochOf(id: String): Long =
        db.query("SELECT pairing_epoch FROM message WHERE id = '$id'").use {
            it.moveToFirst()
            it.getLong(0)
        }

    private fun count(sql: String): Int = db.query(sql).use {
        it.moveToFirst()
        it.getInt(0)
    }

    private companion object {
        const val PREFIX = 7
        const val ID_LENGTH = 26
    }
}
