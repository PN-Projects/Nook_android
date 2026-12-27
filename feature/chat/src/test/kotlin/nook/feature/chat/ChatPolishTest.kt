package nook.feature.chat

import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.filter
import io.kotest.property.arbitrary.float
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.storage.db.MessageState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-122: the "New messages" divider, swipe to reply's feel and the jump button's badge. */
class ChatPolishTest {

    private fun item(id: String, mine: Boolean, state: MessageState = MessageState.Delivered, system: Boolean = false) =
        ChatItem(
            id = id,
            mine = mine,
            body = "x",
            deleted = false,
            edited = false,
            state = state,
            timeMillis = 0L,
            reply = null,
            myReaction = null,
            partnerReaction = null,
            captureProtected = false,
            system = system,
        )

    // Newest first, as the list holds them.
    private val opened = listOf(
        item("e", mine = false),
        item("d", mine = false),
        item("c", mine = true, state = MessageState.Read),
        item("b", mine = false, state = MessageState.Read),
        item("a", mine = false, state = MessageState.Read),
    )

    @Test
    fun `the divider sits above the oldest unread partner message of the first window`() {
        val divider = UnreadDivider().step(opened, away = false)
        assertEquals("d", divider.anchor)
        assertTrue(divider.seeded)
    }

    @Test
    fun `my own unread-looking rows and local lines never place the divider`() {
        val items = listOf(
            item("c", mine = true, state = MessageState.Sent),
            item("b", mine = false, system = true),
            item("a", mine = false, state = MessageState.Read),
        )
        assertNull(UnreadDivider().step(items, away = false).anchor)
        assertNull(UnreadDivider.oldestUnreadId(emptyList()))
    }

    @Test
    fun `reading the messages does not move the divider`() {
        val divider = UnreadDivider().step(opened, away = false)
        val read = opened.map { it.copy(state = MessageState.Read) }
        assertEquals("d", divider.step(read, away = false).anchor)
    }

    @Test
    fun `an empty window changes nothing and does not seed`() {
        val start = UnreadDivider()
        assertSame(start, start.step(emptyList(), away = false))
    }

    @Test
    fun `sending a message clears the divider`() {
        val divider = UnreadDivider().step(opened, away = false)
        val sent = listOf(item("f", mine = true, state = MessageState.Sending)) + opened
        assertNull(divider.step(sent, away = false).anchor)
    }

    @Test
    fun `new partner messages while scrolled away set the divider when there is none`() {
        val read = opened.map { it.copy(state = MessageState.Read) }
        val seeded = UnreadDivider().step(read, away = false)
        assertNull(seeded.anchor)
        val arrived = listOf(item("g", mine = false), item("f", mine = false)) + read
        assertEquals("f", seeded.step(arrived, away = true).anchor)
        // At the newest message the new ones are read at once, so no divider is needed.
        assertNull(seeded.step(arrived, away = false).anchor)
    }

    @Test
    fun `a divider already shown stays put when more arrive`() {
        val divider = UnreadDivider().step(opened, away = false)
        val arrived = listOf(item("f", mine = false)) + opened
        assertEquals("d", divider.step(arrived, away = true).anchor)
    }

    @Test
    fun `the swipe follows the finger to the reply point, then resists, within its limit`() {
        assertEquals(0f, SwipeFeel.resist(-10f, trigger = 56f, limit = 80f), 0f)
        assertEquals(30f, SwipeFeel.resist(30f, trigger = 56f, limit = 80f), 0f)
        assertEquals(56f, SwipeFeel.resist(56f, trigger = 56f, limit = 80f), 0f)
        assertEquals(56f + 10f * SwipeFeel.RESISTANCE, SwipeFeel.resist(66f, trigger = 56f, limit = 80f), 1e-4f)
        assertEquals(80f, SwipeFeel.resist(10_000f, trigger = 56f, limit = 80f), 0f)
        assertEquals(0f, SwipeFeel.resist(Float.NaN, trigger = 56f, limit = 80f), 0f)
    }

    @Test
    fun `the swipe is monotone and bounded for any travel`() = runTest {
        // Finite travel (NaN, which the generator also offers, resists to 0: see the example test above).
        val travel = Arb.float(-1e6f, 1e6f).filter { !it.isNaN() }
        checkAll(travel, travel) { a, b ->
            val (low, high) = if (a <= b) a to b else b to a
            val resistedLow = SwipeFeel.resist(low, TRIGGER, LIMIT)
            val resistedHigh = SwipeFeel.resist(high, TRIGGER, LIMIT)
            assertTrue(resistedLow <= resistedHigh)
            assertTrue(resistedHigh in 0f..LIMIT)
        }
    }

    @Test
    fun `the pull mirrors in right-to-left layouts`() = runTest {
        checkAll(Arb.float(-1e3f, 1e3f), Arb.boolean()) { delta, rtl ->
            val towards = SwipeFeel.towardsReply(delta, rtl)
            assertEquals(if (rtl) -delta else delta, towards, 0f)
        }
    }

    @Test
    fun `the jump badge counts up to 99, then says 99+`() {
        assertNull(jumpBadgeText(0))
        assertNull(jumpBadgeText(-3))
        assertEquals("1", jumpBadgeText(1))
        assertEquals("99", jumpBadgeText(MAX_JUMP_BADGE))
        assertEquals("99+", jumpBadgeText(MAX_JUMP_BADGE + 1))
    }

    private companion object {
        const val TRIGGER = 56f
        const val LIMIT = 80f
    }
}
