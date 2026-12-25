package nook.feature.together

import nook.core.protocol.together.CheckInKind
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import nook.core.protocol.together.TogetherMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The kept state reads back exactly, and anything torn or foreign reads as "no state", never a crash. */
class TogetherStateCodecTest {
    private var next = 0

    private fun full(): TogetherBook {
        val book = TogetherBook()
        repeat(TogetherLimits.MAX_OUTBOX - 4) { book.addPulse(PulsePattern.entries[it % 5], NOW, testId(NOW, next++)) }
        val answered = testId(NOW, next++)
        book.addAsk(NOW, answered)
        book.receive(TogetherMessage.Ack(listOf(answered)), NOW)
        repeat(TogetherLimits.MAX_OPEN_ASKS) { book.addAsk(NOW, testId(NOW, next++)) }
        book.receive(TogetherMessage.Ack(book.outbox.takeLast(TogetherLimits.MAX_OPEN_ASKS - 1).map { it.id }), NOW)
        book.left(listOf(book.outbox.first().id))
        repeat(TogetherLimits.MAX_CARDS) { index ->
            book.receive(
                TogetherMessage.Pulse(testId(NOW, next++), NOW, PulsePattern.Kiss, 2),
                NOW + index * (TogetherLimits.COALESCE_MILLIS + 1),
            )
        }
        book.receive(TogetherMessage.TalkAsk(testId(NOW, next++), NOW), NOW)
        book.receive(TogetherMessage.TalkReply(testId(NOW, next++), answered, NOW, TalkAnswer.Now, true), NOW)
        repeat(TogetherLimits.MAX_SEEN) { book.receive(TogetherMessage.Ack(listOf(testId(NOW, next++))), NOW) }
        return book
    }

    @Test
    fun `a full state round trips`() {
        val book = full()
        val bytes = TogetherStateCodec.encode(book)
        val back = TogetherStateCodec.decode(bytes)!!
        assertEquals(book.cards, back.cards)
        assertEquals(book.seen, back.seen)
        assertEquals(book.free, back.free)
        assertEquals(book.asking, back.asking)
        assertEquals(TogetherLimits.MAX_OPEN_ASKS - 1, book.asked.size)
        assertEquals(book.asked, back.asked)
        assertTrue("the answer opened its window", back.free != null)
        assertEquals(book.outbox.map { it.message }, back.outbox.map { it.message })
        assertEquals(book.outbox.map { it.left }, back.outbox.map { it.left })
        assertTrue("stays small", bytes.size < MAX_EXPECTED_BYTES)
    }

    @Test
    fun `check-ins, call requests and the own request round trip`() {
        val book = TogetherBook()
        val sent = testId(NOW, next++)
        book.setCallMe(NOW, sent)
        book.left(listOf(sent))
        book.addCheckIn(CheckInKind.LeavingNow, "On the 18:40 \u2665", NOW, testId(NOW, next++))
        book.receive(TogetherMessage.CheckIn(testId(NOW, next++), NOW, CheckInKind.Home, "Home \uD83C\uDFE0"), NOW)
        book.receive(TogetherMessage.CheckIn(testId(NOW, next++), NOW, CheckInKind.Awake, ""), NOW)
        book.receive(TogetherMessage.CallMe(testId(NOW, next++), NOW), NOW)
        val back = TogetherStateCodec.decode(TogetherStateCodec.encode(book))!!
        assertEquals(book.cards, back.cards)
        assertEquals("Home \uD83C\uDFE0", (back.cards.first() as TogetherCard.CheckIn).note)
        assertEquals(book.calling, back.calling)
        assertTrue(back.partnerMayHold)
        assertEquals(book.outbox.map { it.message }, back.outbox.map { it.message })
        assertFalse(TogetherStateCodec.decode(TogetherStateCodec.encode(TogetherBook()))!!.partnerMayHold)
    }

    @Test
    fun `a state kept before check-ins still reads, and cannot claim a request`() {
        // Version 2 (ADR-087): no flags, then four empty lists.
        assertNotNull(TogetherStateCodec.decode(byteArrayOf(2, 0, 0, 0, 0, 0)))
        assertNull("the request flag did not exist then", TogetherStateCodec.decode(byteArrayOf(2, 4, 0, 0, 0, 0)))
        assertNull("nor the hold flag", TogetherStateCodec.decode(byteArrayOf(2, 8, 0, 0, 0, 0)))
        assertNull("version 1 was never released", TogetherStateCodec.decode(byteArrayOf(1, 0, 0, 0, 0, 0)))
    }

    @Test
    fun `an empty state round trips`() {
        val back = TogetherStateCodec.decode(TogetherStateCodec.encode(TogetherBook()))!!
        assertTrue(back.cards.isEmpty() && back.outbox.isEmpty() && back.seen.isEmpty())
    }

    @Test
    fun `truncated, extended and mutated states never crash`() {
        val bytes = TogetherStateCodec.encode(full())
        for (length in 0 until bytes.size) assertNull(TogetherStateCodec.decode(bytes.copyOf(length)))
        assertNull(TogetherStateCodec.decode(bytes + 0))
        assertNull(TogetherStateCodec.decode(ByteArray(0)))
        val random = Random(SEED)
        repeat(MUTATIONS) {
            val mutated = bytes.copyOf()
            repeat(1 + random.nextInt(3)) { mutated[random.nextInt(mutated.size)] = random.nextInt().toByte() }
            // A value or null: both are fine, an exception is not.
            TogetherStateCodec.decode(mutated)
        }
        repeat(MUTATIONS) { TogetherStateCodec.decode(random.nextBytes(random.nextInt(0, 4_000))) }
    }

    private companion object {
        const val NOW = 1_767_268_800_000L
        const val MAX_EXPECTED_BYTES = 4_096
        const val SEED = 87L
        const val MUTATIONS = 5_000
    }
}
