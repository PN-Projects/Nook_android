package nook.core.storage

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import nook.core.storage.db.CallNoteEntity
import nook.core.storage.db.CallNoteLimits
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.SystemLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The call note queries on a real SQLite (ADR-114): the bound keeps the newest [CallNoteLimits.MAX_NOTES] notes and
 * takes the chat lines of older ones with them; deleting a line deletes its note; the line delete touches only
 * call-note lines (never a message); linking happens once; and an unpairing removes every note and line.
 */
@RunWith(AndroidJUnit4::class)
class CallNoteDaoTest {
    private lateinit var database: NookDatabase
    private val dao get() = database.callNoteDao()

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            NookDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun theBoundKeepsTheNewestNotesAndTakesOlderLinesWithThem() {
        val total = CallNoteLimits.MAX_NOTES + 5
        repeat(total) { index ->
            val line = "line-%04d".format(index)
            message(line, SystemLines.CALL_NOTE)
            dao.insert(CallNoteEntity("note-%04d".format(index), index.toLong(), index.toLong(), null, "text"))
            assertEquals(1, dao.link("note-%04d".format(index), line))
        }
        dao.deleteOldLines(CallNoteLimits.MAX_NOTES)
        dao.deleteOld(CallNoteLimits.MAX_NOTES)
        assertEquals(CallNoteLimits.MAX_NOTES, dao.count())
        assertNull("the oldest note went", dao.note("note-0000"))
        assertNotNull("the newest note stays", dao.note("note-%04d".format(total - 1)))
        runBlocking {
            assertNull("its line went too", database.messageDao().byId("line-0000"))
            assertNotNull(database.messageDao().byId("line-%04d".format(total - 1)))
        }
    }

    @Test
    fun deletingALineDeletesItsNoteAndNeverAMessage() {
        message("line", SystemLines.CALL_NOTE)
        message("text", "hello", kind = MessageKind.Text)
        dao.insert(CallNoteEntity("note", 1, 1, null, "text"))
        assertEquals(1, dao.link("note", "line"))
        assertEquals("linked once only", 0, dao.link("note", "line"))
        assertEquals(0, dao.deleteLine("text"))
        assertEquals(1, dao.deleteLine("line"))
        assertNull(dao.note("note"))
        runBlocking { assertNotNull(database.messageDao().byId("text")) }
    }

    @Test
    fun unlinkedNotesAreListedOldestFirstAndBounded() {
        dao.insert(CallNoteEntity("b", 2, 2, null, "x"))
        dao.insert(CallNoteEntity("a", 1, 1, null, "x"))
        dao.insert(CallNoteEntity("c", 3, 3, null, "x"))
        assertEquals(listOf("a", "b"), dao.unlinked(2))
    }

    @Test
    fun anUnpairingRemovesEveryNoteAndLine() = runBlocking {
        message("line", SystemLines.CALL_NOTE)
        dao.insert(CallNoteEntity("linked", 1, 1, null, "x"))
        dao.link("linked", "line")
        dao.insert(CallNoteEntity("open", 2, 2, null, "x"))
        database.pairingDao().deleteCallNoteLines()
        database.pairingDao().deleteCallNotes()
        assertEquals(0, dao.count())
        assertNull(database.messageDao().byId("line"))
        assertTrue(dao.unlinked(10).isEmpty())
    }

    private fun message(id: String, body: String, kind: MessageKind = MessageKind.System) = runBlocking {
        database.messageDao().insert(
            MessageEntity(
                id = id, direction = Direction.Outgoing, kind = kind, body = body, replyTo = null,
                state = MessageState.Delivered, failureCode = null, createdAt = 1, sentAt = null, deliveredAt = 1,
                readAt = null, disappearAfterSeconds = null, disappearDeadline = null, viewOnce = false,
                viewOnceConsumed = false, edited = false, deleted = false, attachmentId = null, retryCount = 0,
                nextAttemptAt = null,
            ),
        )
    }
}
