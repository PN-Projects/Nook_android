package nook.core.storage

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.TransferState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The vault grid query on a real SQLite (M6, UX_SPEC.md 3.7): only complete items with a file, never view-once or
 * deleted messages, newest first, keyset pages that neither skip nor repeat rows that share a time, the sent or
 * received filter, and the capture-protection flag carried from the message.
 */
@RunWith(AndroidJUnit4::class)
class VaultDaoTest {
    private lateinit var database: NookDatabase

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
    fun onlyCompleteVisibleItemsAppearNewestFirst() = runBlocking {
        put("p1", at = 10)
        put("p2", at = 30, protectedBySender = true)
        put("p3", at = 20, state = TransferState.Transferring)
        put("p4", at = 40, viewOnce = true)
        put("p5", at = 50, deleted = true)
        put("p6", at = 60, file = false)
        put("v1", at = 70, kind = MessageKind.Video)

        val rows = database.attachmentDao().vaultPage(MessageKind.Photo, null, Long.MAX_VALUE, "", PAGE)
        assertEquals(listOf("p2", "p1"), rows.map { it.attachment.id })
        assertTrue("the sender's protection request reaches the viewer", rows.first().captureProtected)
    }

    @Test
    fun keysetPagesNeitherSkipNorRepeatItemsThatShareATime() = runBlocking {
        val ids = (1..7).map { "s$it" }
        ids.forEach { put(it, at = 100) }
        put("older", at = 50)

        val seen = ArrayList<String>()
        var createdAt = Long.MAX_VALUE
        var id = ""
        do {
            val page = database.attachmentDao().vaultPage(MessageKind.Photo, null, createdAt, id, 3)
            seen += page.map { it.attachment.id }
            page.lastOrNull()?.attachment?.let {
                createdAt = it.createdAt
                id = it.id
            }
        } while (page.size == 3)

        assertEquals(ids.sortedDescending() + "older", seen)
    }

    @Test
    fun theSentAndReceivedFilterSplitsTheVault() = runBlocking {
        put("mine", at = 1, source = AttachmentSource.Sent)
        put("theirs", at = 2, source = AttachmentSource.Received)
        val dao = database.attachmentDao()
        assertEquals(
            listOf("mine"),
            dao.vaultPage(MessageKind.Photo, AttachmentSource.Sent, Long.MAX_VALUE, "", PAGE).map { it.attachment.id },
        )
        assertEquals(
            listOf("theirs"),
            dao.vaultPage(MessageKind.Photo, AttachmentSource.Received, Long.MAX_VALUE, "", PAGE)
                .map { it.attachment.id },
        )
        assertEquals(1, dao.markExported("mine"))
        assertTrue(checkNotNull(dao.byId("mine")).exported)
    }

    @Test
    fun theUnlockSweepFindsOnlyConsumedViewOnceItemsInBoundedPages() = runBlocking {
        put("plain", at = 1)
        put("waiting", at = 2, viewOnce = true)
        (1..5).forEach { put("seen$it", at = 10L + it, viewOnce = true, consumed = true) }
        val dao = database.attachmentDao()
        assertEquals((1..5).map { "seen$it" }.toSet(), dao.consumedViewOnce(PAGE).toSet())
        assertEquals("a page never exceeds its limit", 2, dao.consumedViewOnce(2).size)
    }

    // A test fixture: one switch per thing the query filters on.
    @Suppress("LongParameterList")
    private suspend fun put(
        id: String,
        at: Long,
        kind: MessageKind = MessageKind.Photo,
        state: TransferState = TransferState.Complete,
        source: AttachmentSource = AttachmentSource.Received,
        viewOnce: Boolean = false,
        consumed: Boolean = false,
        deleted: Boolean = false,
        file: Boolean = true,
        protectedBySender: Boolean = false,
    ) {
        database.messageDao().insert(
            MessageEntity(
                id = "m-$id", direction = Direction.Incoming, kind = kind, body = null, replyTo = null,
                state = MessageState.Delivered, failureCode = null, createdAt = at, sentAt = null, deliveredAt = null,
                readAt = null, disappearAfterSeconds = null, disappearDeadline = null, viewOnce = viewOnce,
                viewOnceConsumed = consumed, edited = false, deleted = deleted, attachmentId = id, retryCount = 0,
                nextAttemptAt = null, captureProtected = protectedBySender || viewOnce,
            ),
        )
        database.attachmentDao().insert(
            AttachmentEntity(
                id = id, messageId = "m-$id", kind = kind, vaultFileName = if (file) "f-$id" else null,
                displayName = null, byteSize = 1, mimeType = "image/jpeg", contentHash = ByteArray(32),
                wrappedFileKey = if (file) ByteArray(1) else null, thumbnail = null, width = null, height = null,
                durationMs = null, transferState = state, bytesTransferred = 1, source = source,
                savedToVault = true, exported = false, createdAt = at,
            ),
        )
    }

    private companion object {
        const val PAGE = 50
    }
}
