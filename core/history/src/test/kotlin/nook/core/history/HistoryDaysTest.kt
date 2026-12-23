package nook.core.history

import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Day arithmetic (ADR-071): identifiers, prefixes and days agree, so triggers and digests name the same days. */
class HistoryDaysTest {
    private val random = Random(71)

    @Test
    fun `a prefix names the day of every identifier that starts with it`() {
        repeat(5_000) {
            val time = random.nextLong(0, 4_102_444_800_000L) // Up to the year 2100.
            val id = MessageId.of(time, random.nextBytes(10))
            val days = HistoryDays.daysOfPrefix(id.text.take(HistoryDays.PREFIX_LENGTH))
            assertTrue("$time", HistoryDays.dayOf(time) in days)
            assertTrue(days.size in 1..2)
        }
    }

    @Test
    fun `a prefix spanning midnight names both days`() {
        // Day 20 001: its midnight is not a multiple of the 32 768 ms prefix window (day 20 000 is).
        val midnight = 20_001 * HistoryDays.DAY_MILLIS
        val id = MessageId.of(midnight - 1, ByteArray(10))
        assertEquals(listOf(20_000, 20_001), HistoryDays.daysOfPrefix(id.text.take(HistoryDays.PREFIX_LENGTH)))
    }

    @Test
    fun `text that no identifier starts with names no day`() {
        assertEquals(emptyList<Int>(), HistoryDays.daysOfPrefix("01AR"))
        assertEquals(emptyList<Int>(), HistoryDays.daysOfPrefix("01ARZ3U"))
        assertEquals(emptyList<Int>(), HistoryDays.daysOfPrefix("01ARZ3!"))
    }

    @Test
    fun `day floors bound every identifier of the day as text`() {
        repeat(2_000) {
            val day = random.nextInt(1, 40_000)
            val time = HistoryDays.startOf(day) + random.nextLong(0, HistoryDays.DAY_MILLIS)
            val id = MessageId.of(time, random.nextBytes(10)).text
            assertTrue(HistoryDays.floorText(HistoryDays.startOf(day)) <= id)
            assertTrue(id < HistoryDays.floorText(HistoryDays.startOf(day + 1)))
        }
    }

    @Test
    fun `just before an identifier sorts below it with no identifier in between`() {
        assertEquals("01ARZ3NDEKTSV4RRFFQ69G5FA", HistoryDays.justBefore("01ARZ3NDEKTSV4RRFFQ69G5FA0"))
        assertEquals("01ARZ3NDEKTSV4RRFFQ69G5FAY", HistoryDays.justBefore("01ARZ3NDEKTSV4RRFFQ69G5FAZ"))
        assertEquals("01ARZ3NDEKTSV4RRFFQ69G5FA9", HistoryDays.justBefore("01ARZ3NDEKTSV4RRFFQ69G5FAA"))
        val sorted = List(3_000) { MessageId.of(random.nextLong(0, 1L shl 40), random.nextBytes(10)).text }.sorted()
        sorted.zipWithNext().forEach { (lower, id) ->
            val bound = HistoryDays.justBefore(id)
            assertTrue(bound < id)
            if (lower != id) assertTrue("$lower $bound $id", lower <= bound)
        }
    }

    @Test
    fun `digests combine in any order and item hashes differ`() {
        val ids = List(50) { MessageId.of(1_000L + it, random.nextBytes(10)) }
        val forward = Digest().apply { ids.forEach { add(HistoryDays.itemHash(it)) } }
        val backward = Digest().apply { ids.reversed().forEach { add(HistoryDays.itemHash(it)) } }
        val halves = Digest().apply {
            add(Digest().apply { ids.take(20).forEach { add(HistoryDays.itemHash(it)) } })
            add(Digest().apply { ids.drop(20).forEach { add(HistoryDays.itemHash(it)) } })
        }
        assertTrue(forward.range(0, 0).sameDigest(backward.range(0, 0)))
        assertTrue(forward.range(0, 0).sameDigest(halves.range(0, 0)))
        assertFalse(HistoryDays.itemHash(ids[0]).contentEquals(HistoryDays.itemHash(ids[1])))
        assertEquals(50, forward.count)
    }
}
