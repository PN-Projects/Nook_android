package nook.feature.chat

import nook.core.storage.db.MessageState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** The conversation's grouping (ADR-074 item 4): runs, tails, date pills and the unread badge. */
class ChatLayoutTest {
    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 12, 24).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun item(
        id: String,
        mine: Boolean,
        at: Long,
        system: Boolean = false,
        state: MessageState = MessageState.Delivered,
    ) = ChatItem(
        id = id,
        mine = mine,
        body = "x",
        deleted = false,
        edited = false,
        state = state,
        timeMillis = at,
        reply = null,
        myReaction = null,
        partnerReaction = null,
        captureProtected = false,
        system = system,
    )

    @Test
    fun `empty list has no shapes`() {
        assertEquals(emptyList<RowShape>(), rowShapes(emptyList(), zone))
    }

    @Test
    fun `one author within two minutes is one run with the tail on the newest`() {
        // Newest first, as the list holds them.
        val items = listOf(
            item("c", mine = true, at = day + 120_000),
            item("b", mine = true, at = day + 60_000),
            item("a", mine = true, at = day),
        )
        val shapes = rowShapes(items, zone)
        assertEquals(listOf(true, false, false), shapes.map { it.tail })
        assertEquals(listOf(false, false, true), shapes.map { it.runTop })
    }

    @Test
    fun `a gap over two minutes, another author or a local line breaks the run`() {
        val items = listOf(
            item("e", mine = false, at = day + 600_000),
            item("d", mine = true, at = day + 500_000),
            item("c", mine = true, at = day + 500_000 - RUN_GAP_MILLIS - 1),
            item("b", mine = true, at = day + 100_000, system = true),
            item("a", mine = true, at = day + 90_000),
        )
        val shapes = rowShapes(items, zone)
        assertEquals(listOf(true, true, true, true, true), shapes.map { it.tail })
        assertEquals(listOf(true, true, true, true, true), shapes.map { it.runTop })
    }

    @Test
    fun `the date pill sits on the oldest row of each day and a new day breaks the run`() {
        val items = listOf(
            item("c", mine = true, at = day + 86_400_000 + 30_000),
            item("b", mine = true, at = day + 86_400_000 - 30_000),
            item("a", mine = true, at = day),
        )
        val shapes = rowShapes(items, zone)
        assertEquals(LocalDate.of(2026, 12, 25), shapes[0].day)
        assertEquals(LocalDate.of(2026, 12, 24), shapes[2].day)
        assertNull(shapes[1].day)
        // b and c are a minute apart but on different days: two runs.
        assertEquals(listOf(true, true, true), shapes.map { it.tail })
        assertEquals(listOf(true, true, true), shapes.map { it.runTop })
    }

    @Test
    fun `unread counts only the partner's messages not yet read`() {
        val items = listOf(
            item("d", mine = false, at = day + 3),
            item("c", mine = false, at = day + 2, state = MessageState.Read),
            item("b", mine = true, at = day + 1),
            item("a", mine = false, at = day, system = true),
        )
        assertEquals(1, unreadCount(items))
    }
}
