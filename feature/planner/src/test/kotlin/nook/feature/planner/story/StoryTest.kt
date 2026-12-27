package nook.feature.planner.story

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.shared.Entry
import nook.feature.planner.dates.PlanPhone
import nook.feature.planner.dates.PlanWire
import nook.feature.planner.dates.settlePlans
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random

/**
 * Our story (ADR-110): the codec, pagination by key, suggestions computed locally, and convergence between two
 * phones over random interleavings.
 */
class StoryTest {
    private fun moment(title: String, day: LocalDate, note: String? = null, photo: MessageId? = null) =
        (Milestone.of(title, day, note, photo) as MilestoneCheck.Valid).milestone

    private fun id(n: Int): MessageId = MessageId.of(1_800_000_000_000L + n, ByteArray(10) { n.toByte() })

    @Test
    fun `codec golden bytes and round trips`() {
        val bytes = StoryCodec.encode(moment("Hi", LocalDate.of(2026, 2, 14), note = "a\nb"))
        val expected = byteArrayOf(1, 1, 0, 0x07, 0xEA.toByte(), 2, 14, 2, 'H'.code.toByte(), 'i'.code.toByte()) +
            byteArrayOf(0, 3, 'a'.code.toByte(), '\n'.code.toByte(), 'b'.code.toByte())
        assertArrayEquals(expected, bytes)
        val random = Random(3)
        repeat(500) {
            val value = moment(
                title = "M" + "ü".repeat(random.nextInt(0, 59)),
                day = LocalDate.of(random.nextInt(1900, 2201), random.nextInt(1, 13), random.nextInt(1, 29)),
                note = if (random.nextBoolean()) "n" + "x\n".repeat(random.nextInt(0, 100)) + "y" else null,
                photo = if (random.nextBoolean()) id(random.nextInt(100)) else null,
            )
            assertEquals(value, StoryCodec.decode(StoryCodec.encode(value)))
        }
    }

    @Test
    fun `decoding is total`() {
        val random = Random(4)
        val good = StoryCodec.encode(moment("Trip", LocalDate.of(2026, 7, 1), note = "Rome", photo = id(1)))
        for (length in 0 until good.size) assertNull(StoryCodec.decode(good.copyOf(length)))
        repeat(5_000) {
            val mutated = good.copyOf()
            mutated[random.nextInt(mutated.size)] = random.nextInt(256).toByte()
            StoryCodec.decode(mutated)
            StoryCodec.decode(random.nextBytes(random.nextInt(0, StoryCodec.MAX_BYTES + 8)))
        }
        assertNull(StoryCodec.decode(good + byteArrayOf(0)))
        assertTrue(StoryCodec.MAX_BYTES <= nook.core.protocol.shared.SharedCodec.MAX_VALUE)
    }

    @Test
    fun `pages end at a key, so additions above never shift what is loaded`() {
        val base = LocalDate.of(2026, 1, 1)
        val entries = (0 until 75).map { Entry(id(it), moment("m$it", base.plusDays(it.toLong()))) }
        var sorted = StoryPages.sorted(entries)
        val first = StoryPages.shown(sorted, null, size = 30)
        assertEquals(30, first.entries.size)
        assertTrue(first.more)
        assertEquals("m74", first.entries.first().value.title)
        val cursor = StoryPages.nextCursor(sorted, first, size = 30)!!
        val second = StoryPages.shown(sorted, cursor, size = 30)
        assertEquals(60, second.entries.size)
        assertEquals("m15", second.entries.last().value.title)
        // A newer moment arrives: everything loaded stays loaded, and the end is still m15.
        sorted = StoryPages.sorted(entries + Entry(id(99), moment("new", base.plusDays(200))))
        val after = StoryPages.shown(sorted, cursor, size = 30)
        assertEquals(61, after.entries.size)
        assertEquals("new", after.entries.first().value.title)
        assertEquals("m15", after.entries.last().value.title)
        val third = StoryPages.shown(sorted, StoryPages.nextCursor(sorted, after, size = 30), size = 30)
        assertEquals(76, third.entries.size)
        assertFalse(third.more)
        assertNull(StoryPages.nextCursor(sorted, third, size = 30))
    }

    @Test
    fun `same-day moments are ordered by identifier on both phones`() {
        val day = LocalDate.of(2026, 5, 5)
        val entries = (0 until 5).map { Entry(id(it), moment("m$it", day)) }
        assertEquals(
            listOf("m4", "m3", "m2", "m1", "m0"),
            StoryPages.sorted(entries.shuffled(Random(1))).map {
                it.value.title
            }
        )
    }

    @Test
    fun `the hundredth hour is found only from a complete log`() {
        val hour = 3_600_000L
        val calls = (0 until 60).map { CallSpan(it * 10 * hour, it * 10 * hour + 2 * hour) }
        // 50 calls of 2 hours reach 100 hours at the end of the 50th call.
        assertEquals(49 * 10 * hour + 2 * hour, StorySuggestions.hundredthHour(calls.shuffled(Random(2)), true))
        assertNull(StorySuggestions.hundredthHour(calls, complete = false))
        assertNull(StorySuggestions.hundredthHour(calls.take(10), complete = true))
        // One call with a broken clock counts at most a day.
        assertNull(StorySuggestions.hundredthHour(listOf(CallSpan(0, 1_000 * hour)), complete = true))
    }

    @Test
    fun `suggestions skip what is in the story on either phone or dismissed here`() {
        val zone = ZoneId.of("Asia/Kolkata")
        val facts = StoryFacts(firstMessageAt = 1_700_000_000_000L, firstCallAt = 1_700_100_000_000L, null)
        val all = StorySuggestions.offer(facts, emptySet(), emptySet(), zone)
        assertEquals(listOf(MilestoneSource.FirstMessage, MilestoneSource.FirstCall), all.map { it.source })
        assertEquals(LocalDate.of(2023, 11, 15), all.first().day)
        assertEquals(
            listOf(MilestoneSource.FirstCall),
            StorySuggestions.offer(facts, setOf(MilestoneSource.FirstMessage), emptySet(), zone).map { it.source },
        )
        assertTrue(StorySuggestions.offer(facts, emptySet(), MilestoneSource.entries.toSet(), zone).isEmpty())
        assertTrue(StorySuggestions.offer(StoryFacts.NONE, emptySet(), emptySet(), zone).isEmpty())
    }

    @Test
    fun `dismissals belong to one pairing and decode totally`() {
        val value = RoomStoryDismissals.encode(setOf(MilestoneSource.FirstCall), pairedAt = 42)
        assertEquals(setOf(MilestoneSource.FirstCall), RoomStoryDismissals.decode(value, 42))
        assertTrue(RoomStoryDismissals.decode(value, 43).isEmpty())
        assertTrue(RoomStoryDismissals.decode("garbage", 42).isEmpty())
        assertTrue(RoomStoryDismissals.decode("42:1", 42).isEmpty()) // Person is never "dismissed"
        assertTrue(RoomStoryDismissals.decode(null, 42).isEmpty())
    }

    private fun TestScope.phones(seed: Long): Triple<PlanPhone, PlanPhone, PlanWire> {
        val a = PlanPhone(rank = 0, test = this, seed = seed)
        val b = PlanPhone(rank = 1, test = this, seed = seed + 1)
        return Triple(a, b, PlanWire(a, b, Random(seed)))
    }

    @Test
    fun `an accepted suggestion is in the story on both phones, so neither offers it again`() = runTest {
        val (a, b, wire) = phones(7)
        wire.connect()
        val first = (
            Milestone.of("Our first call", LocalDate.of(2026, 1, 2), source = MilestoneSource.FirstCall)
                as MilestoneCheck.Valid
            ).milestone
        assertTrue(a.story.add(a.story.newId(), first).isSuccess)
        settlePlans()
        assertEquals(setOf(MilestoneSource.FirstCall), b.story.listing.first().taken)
    }

    @Test
    fun `accepting a suggestion twice (a double tap or a retry) adds it once`() = runTest {
        val (a, b, wire) = phones(9)
        wire.connect()
        val ids = SuggestionIds(a.story::newId)
        assertEquals(ids.of(MilestoneSource.FirstCall), ids.of(MilestoneSource.FirstCall))
        assertTrue(ids.of(MilestoneSource.FirstCall) != ids.of(MilestoneSource.FirstMessage))
        val first = (
            Milestone.of("Our first call", LocalDate.of(2026, 1, 2), source = MilestoneSource.FirstCall)
                as MilestoneCheck.Valid
            ).milestone
        assertTrue(a.story.add(ids.of(MilestoneSource.FirstCall), first).isSuccess)
        assertTrue(a.story.add(ids.of(MilestoneSource.FirstCall), first).isSuccess)
        settlePlans()
        assertEquals(1, a.story.listing.first().entries.size)
        assertEquals(1, b.story.listing.first().entries.size)
    }

    @Test
    fun `this phone refuses its own add at the bound`() = runTest {
        val (a, _, _) = phones(8)
        repeat(StoryLimits.MAX_ITEMS) { a.story.add(a.story.newId(), moment("m", LocalDate.of(2026, 1, 1))) }
        val refused = a.story.add(a.story.newId(), moment("m", LocalDate.of(2026, 1, 1)))
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, (refused as Outcome.Failure).error.code)
    }

    @Test
    fun `random offline edits on both phones always converge`() = runTest {
        repeat(10) { round ->
            val random = Random(100L + round)
            val (a, b, wire) = phones(100L + round)
            repeat(4) {
                wire.connect(duplicate = random.nextInt(0, 4), reorder = random.nextInt(0, 4))
                settlePlans()
                wire.disconnect()
                repeat(random.nextInt(1, 8)) {
                    val phone = if (random.nextBoolean()) a else b
                    val pick = phone.story.listing.first().entries.randomOrNull(random)
                    val day = LocalDate.of(2026, 1, 1).plusDays(random.nextLong(0, 365))
                    when (if (pick == null) 0 else random.nextInt(3)) {
                        0 -> phone.story.add(phone.story.newId(), moment("m${random.nextInt(50)}", day))
                        1 -> pick?.let { phone.story.update(it.id, moment("e${random.nextInt(50)}", day, note = "n")) }
                        else -> pick?.let { phone.story.remove(it.id) }
                    }
                }
            }
            wire.connect()
            settlePlans()
            assertEquals("round $round", a.shownStory(), b.shownStory())
            assertTrue(wire.aborts.isEmpty())
        }
    }
}
