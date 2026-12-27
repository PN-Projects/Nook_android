package nook.feature.chat

import app.cash.turbine.test
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.TransferState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * ADR-111: rows are values (equal when every shown field is equal), and a new window keeps the instance of every row
 * that did not change, so Compose skips its bubble and nothing remembered against it is lost.
 */
class RowReuseTest {
    private val config = PropTestConfig(seed = 20_261_227L, iterations = 300)

    private fun attachment(thumbnail: ByteArray? = byteArrayOf(1, 2, 3), done: Long = 0) = AttachmentView(
        kind = MessageKind.Photo,
        state = TransferState.Transferring,
        size = 100,
        done = done,
        thumbnail = thumbnail,
        accepted = true,
        failure = null,
        name = null,
        ref = null,
        viewOnce = false,
        consumed = false,
    )

    private fun item(
        id: String,
        body: String? = "hi",
        state: MessageState = MessageState.Sent,
        attachment: AttachmentView? = null,
    ) = ChatItem(
        id = id,
        mine = true,
        body = body,
        deleted = false,
        edited = false,
        state = state,
        timeMillis = 1,
        reply = ReplyPreview(body = "quoted", mine = false, deleted = false, captureProtected = false, id = "q"),
        myReaction = null,
        partnerReaction = null,
        captureProtected = false,
        attachment = attachment,
    )

    @Test
    fun `rows built twice from the same values are equal, and any shown change makes them differ`() {
        assertEquals(item("a", attachment = attachment()), item("a", attachment = attachment()))
        assertEquals(item("a").hashCode(), item("a").hashCode())
        assertNotEquals(item("a"), item("a", state = MessageState.Read))
        assertNotEquals(item("a"), item("a", body = "edited"))
        // A thumbnail is compared by content, a transfer by its progress.
        assertNotEquals(attachment(), attachment(thumbnail = byteArrayOf(1, 2, 4)))
        assertNotEquals(attachment(), attachment(thumbnail = null))
        assertNotEquals(attachment(), attachment(done = 50))
    }

    @Test
    fun `an unchanged window is the previous list itself`() {
        val previous = listOf(item("a"), item("b"))
        val next = listOf(item("a"), item("b"))
        assertSame(previous, next.reuseUnchanged(previous))
    }

    @Test
    fun `a new message keeps every older row's instance and adds only itself`() {
        val previous = listOf(item("b"), item("a"))
        val next = listOf(item("c"), item("b"), item("a")).reuseUnchanged(previous)
        assertEquals(3, next.size)
        assertSame(previous[0], next[1])
        assertSame(previous[1], next[2])
    }

    @Test
    fun `a changed row is the new instance and its neighbours are kept`() {
        val previous = listOf(item("b"), item("a"))
        val read = item("b", state = MessageState.Read)
        val next = listOf(read, item("a")).reuseUnchanged(previous)
        assertSame(read, next[0])
        assertNotSame(previous[0], next[0])
        assertSame(previous[1], next[1])
    }

    @Test
    fun `reuse never changes the window, only which equal instance stands for each row`() = runTest {
        checkAll(config, Arb.long()) { seed ->
            val random = Random(seed)
            val previous = (0 until random.nextInt(0, 30)).map { item("m$it", body = "v${random.nextInt(3)}") }
            val next = (0 until random.nextInt(0, 30))
                .map { item("m${random.nextInt(40)}", body = "v${random.nextInt(3)}") }
                .distinctBy { it.id }
            val shared = next.reuseUnchanged(previous)
            assertEquals(next, shared)
            val byId = previous.associateBy { it.id }
            shared.forEach { row ->
                val old = byId[row.id]
                if (old != null && old == row) assertSame(old, row)
            }
        }
    }

    @Test
    fun `a transfer step keeps the decoded thumbnail's array, and a receipt keeps the whole attachment`() {
        val previous = listOf(item("a", attachment = attachment(done = 10)), item("b", attachment = attachment()))
        // Built from storage again: new arrays with the same bytes; "a" moved on, "b" only got a receipt.
        val next = listOf(
            item("a", attachment = attachment(done = 20)),
            item("b", state = MessageState.Read, attachment = attachment()),
        ).reuseUnchanged(previous)
        assertNotSame(previous[0], next[0])
        assertEquals(20L, next[0].attachment?.done)
        assertSame(previous[0].attachment?.thumbnail, next[0].attachment?.thumbnail)
        assertSame(previous[1].attachment, next[1].attachment)
        assertEquals(MessageState.Read, next[1].state)
    }

    @Test
    fun `a changed picture is never carried forward`() {
        val previous = listOf(item("a", attachment = attachment(thumbnail = byteArrayOf(1))))
        val next = listOf(item("a", attachment = attachment(thumbnail = byteArrayOf(2)))).reuseUnchanged(previous)
        assertTrue(next[0].attachment?.thumbnail.contentEquals(byteArrayOf(2)))
        assertNotSame(previous[0].attachment?.thumbnail, next[0].attachment?.thumbnail)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `returning to the conversation never shows an empty window between two windows`() = runTest {
        // Like storage: every collection reads the window again and builds new, equal rows.
        val stored = MutableStateFlow(listOf(item("b"), item("a")))
        val windows = ReusedWindows<ChatItem> { rows, previous -> rows.reuseUnchanged(previous) }
        val items = stored
            .map { rows -> windows.next(rows.map { it.copy() }) }
            .stateIn(backgroundScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), emptyList())

        var first = emptyList<ChatItem>()
        items.test {
            assertEquals(emptyList<ChatItem>(), awaitItem())
            first = awaitItem()
            assertEquals(2, first.size)
        }
        // Away from the conversation for longer than the sharing grace: the upstream stops.
        advanceTimeBy(STOP_AFTER_MILLIS + 1_000)
        runCurrent()
        items.test {
            assertSame(first, awaitItem())
            // The upstream restarts and reads the same window again: no empty list, no new list.
            runCurrent()
            expectNoEvents()
            stored.value = listOf(item("c"), item("b"), item("a"))
            val next = awaitItem()
            assertEquals(3, next.size)
            // Rows survive the restart as the same instances.
            assertSame(first[0], next[1])
            assertSame(first[1], next[2])
        }
    }

    private companion object {
        const val STOP_AFTER_MILLIS = 5_000L
    }
}
