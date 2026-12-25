package nook.feature.together

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure Together rules (ADR-087): send-side merging, bounds, receive-side flood coalescing and de-duplication. */
class TogetherBookTest {
    private var next = 0

    private fun id(): MessageId = testId(NOW, next++)

    @Test
    fun `taps on a pulse that has not left join it, and stop joining once it left`() {
        val book = TogetherBook()
        assertFalse(book.mergePulse(PulsePattern.Kiss, NOW))
        book.addPulse(PulsePattern.Kiss, NOW, id())
        repeat(4) { assertTrue(book.mergePulse(PulsePattern.Kiss, NOW + it)) }
        // Another pattern is its own message.
        assertFalse(book.mergePulse(PulsePattern.Hug, NOW))
        assertEquals(1, book.waiting)
        assertEquals(5, (book.outbox.single().message as TogetherMessage.Pulse).count)

        book.left(listOf(book.outbox.single().id))
        assertFalse("never merged into once handed to a link", book.mergePulse(PulsePattern.Kiss, NOW))
    }

    @Test
    fun `a merged pulse stops growing at the wire's count bound`() {
        val book = TogetherBook()
        book.addPulse(PulsePattern.Tap, NOW, id())
        repeat(TogetherCodec.MAX_COUNT - 1) { assertTrue(book.mergePulse(PulsePattern.Tap, NOW)) }
        assertFalse(book.mergePulse(PulsePattern.Tap, NOW))
        assertEquals(TogetherCodec.MAX_COUNT, (book.outbox.single().message as TogetherMessage.Pulse).count)
    }

    @Test
    fun `the outbox is bounded`() {
        val book = TogetherBook()
        repeat(TogetherLimits.MAX_OUTBOX) {
            assertTrue(book.addPulse(PulsePattern.Tap, NOW, id()) is Outcome.Success)
        }
        val over = book.addPulse(PulsePattern.Tap, NOW, id())
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, (over as Outcome.Failure).error.code)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, (book.addAsk(NOW, id()) as Outcome.Failure).error.code)
        assertEquals(TogetherLimits.MAX_OUTBOX, book.waiting)
    }

    @Test
    fun `a flood of pulses becomes one card with a bounded count`() {
        val book = TogetherBook()
        var stored = 0
        var merged = 0
        repeat(FLOOD) { index ->
            val applied = book.receive(pulse(id(), count = TogetherCodec.MAX_COUNT), NOW + index)
            applied as Applied.Stored
            if (applied.merged) merged++ else stored++
        }
        assertEquals(1, stored)
        assertEquals(FLOOD - 1, merged)
        val card = book.cards.single() as TogetherCard.Pulse
        assertEquals(TogetherLimits.MAX_CARD_COUNT, card.count)
    }

    @Test
    fun `pulses far apart make their own cards, and cards are bounded`() {
        val book = TogetherBook()
        repeat(TogetherLimits.MAX_CARDS + 5) { index ->
            book.receive(pulse(id()), NOW + index * (TogetherLimits.COALESCE_MILLIS + 1))
        }
        assertEquals(TogetherLimits.MAX_CARDS, book.cards.size)
    }

    @Test
    fun `a signal seen before is a duplicate, and the seen set is bounded`() {
        val book = TogetherBook()
        val first = id()
        assertTrue(book.receive(pulse(first), NOW) is Applied.Stored)
        assertEquals(Applied.Duplicate, book.receive(pulse(first), NOW + 1))
        repeat(TogetherLimits.MAX_SEEN * 2) { book.receive(TogetherMessage.TalkAsk(id(), NOW), NOW) }
        assertEquals(TogetherLimits.MAX_SEEN, book.seen.size)
    }

    @Test
    fun `an answer removes the question and waits for the link`() {
        val book = TogetherBook()
        val question = id()
        book.receive(TogetherMessage.TalkAsk(question, NOW), NOW)
        val newer = id()
        book.receive(TogetherMessage.TalkAsk(newer, NOW), NOW)
        assertEquals("only the newest question shows", newer, book.cards.single().id)
        val stale = book.queueReply(question, TalkAnswer.Now, freeToTalk = true, NOW, id())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (stale as Outcome.Failure).error.code)
        assertTrue(book.queueReply(newer, TalkAnswer.LaterTonight, freeToTalk = true, NOW, id()) is Outcome.Success)
        assertTrue(book.cards.isEmpty())
        val reply = book.outbox.single().message as TogetherMessage.TalkReply
        assertFalse("Later tonight never says free to talk", reply.freeToTalk)
    }

    @Test
    fun `free to talk shows only when the partner shared it`() {
        val book = TogetherBook()
        val first = id()
        book.addAsk(NOW, first)
        assertTrue(book.asking)
        book.receive(TogetherMessage.TalkReply(id(), first, NOW, TalkAnswer.Now, freeToTalk = false), NOW)
        assertNull(book.free)
        assertFalse("answered", book.asking)
        val second = id()
        book.addAsk(NOW, second)
        book.receive(TogetherMessage.Ack(listOf(second)), NOW)
        book.receive(TogetherMessage.TalkReply(id(), second, NOW, TalkAnswer.InTenMinutes, freeToTalk = true), NOW)
        val free = book.free!!
        assertFalse(free.covers(NOW))
        assertTrue(free.covers(NOW + TogetherLimits.SOON_MILLIS))
        assertFalse(free.covers(NOW + TogetherLimits.SOON_MILLIS + TogetherLimits.FREE_SPAN_MILLIS))
        assertEquals("one answer card at a time", 1, book.cards.size)
    }

    @Test
    fun `an ack removes only the named signals`() {
        val book = TogetherBook()
        val a = id()
        val b = id()
        book.addPulse(PulsePattern.Tap, NOW, a)
        book.addAsk(NOW, b)
        assertEquals(Applied.Acknowledged(1), book.receive(TogetherMessage.Ack(listOf(a, id())), NOW))
        assertEquals(listOf(b), book.outbox.map { it.id })
        book.receive(TogetherMessage.Ack(listOf(b)), NOW)
        assertTrue("the stored question stays open until answered", book.asking)
    }

    @Test
    fun `an answer to no open question shows no card and no free window`() {
        val book = TogetherBook()
        val stray = TogetherMessage.TalkReply(id(), id(), NOW, TalkAnswer.Now, freeToTalk = true)
        assertEquals(Applied.Ignored, book.receive(stray, NOW))
        assertTrue(book.cards.isEmpty())
        assertNull(book.free)
        val asked = id()
        book.addAsk(NOW, asked)
        book.receive(TogetherMessage.Ack(listOf(asked)), NOW)
        assertEquals(listOf(asked), book.asked)
        val answer = TogetherMessage.TalkReply(id(), asked, NOW, TalkAnswer.Now, freeToTalk = true)
        assertTrue(book.receive(answer, NOW) is Applied.Stored)
        assertTrue(book.asked.isEmpty())
        val again = TogetherMessage.TalkReply(id(), asked, NOW, TalkAnswer.Now, freeToTalk = true)
        assertEquals("an answered question takes no second answer", Applied.Ignored, book.receive(again, NOW))
    }

    @Test
    fun `open questions are bounded`() {
        val book = TogetherBook()
        repeat(TogetherLimits.MAX_OPEN_ASKS * 2) {
            val ask = id()
            book.addAsk(NOW, ask)
            book.receive(TogetherMessage.Ack(listOf(ask)), NOW)
        }
        assertEquals(TogetherLimits.MAX_OPEN_ASKS, book.asked.size)
    }

    @Test
    fun `dismissing the partner's answer ends free to talk, other cards leave it`() {
        val book = TogetherBook()
        val asked = id()
        book.addAsk(NOW, asked)
        val reply = TogetherMessage.TalkReply(id(), asked, NOW, TalkAnswer.Now, freeToTalk = true)
        book.receive(reply, NOW)
        book.receive(pulse(id()), NOW)
        assertTrue(book.dismiss(book.cards.last().id))
        assertTrue("a pulse card is not the answer", book.free != null)
        assertTrue(book.dismiss(reply.id))
        assertNull(book.free)
    }

    @Test
    fun `withdrawing free to talk clears it from every waiting answer and keeps their ids`() {
        val book = TogetherBook()
        val question = id()
        book.receive(TogetherMessage.TalkAsk(question, NOW), NOW)
        book.queueReply(question, TalkAnswer.Now, freeToTalk = true, NOW, id())
        book.left(book.outbox.map { it.id })
        val before = book.outbox.single()
        assertTrue(book.withdrawFree())
        val after = book.outbox.single()
        assertEquals(before.id, after.id)
        assertTrue(after.left)
        assertFalse((after.message as TogetherMessage.TalkReply).freeToTalk)
        assertFalse("nothing left to withdraw", book.withdrawFree())
    }

    @Test
    fun `partner times are clamped to the past week and never the future`() {
        val book = TogetherBook()
        book.receive(pulse(id(), sentAt = NOW + 1_000_000), NOW)
        assertEquals(NOW, book.cards.single().atMillis)
        book.receive(TogetherMessage.TalkAsk(id(), 0), NOW)
        assertEquals(NOW - TogetherLimits.MAX_AGE_MILLIS, book.cards.last().atMillis)
    }

    private fun pulse(id: MessageId, count: Int = 1, sentAt: Long = NOW) =
        TogetherMessage.Pulse(id, sentAt, PulsePattern.Heartbeat, count)

    private companion object {
        const val NOW = 1_767_268_800_000L
        const val FLOOD = 1_000
    }
}
