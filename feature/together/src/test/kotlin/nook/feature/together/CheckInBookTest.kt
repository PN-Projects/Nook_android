package nook.feature.together

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.together.CheckInKind
import nook.core.protocol.together.TogetherMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure rules of check-ins and "call me when you're free" (ADR-093): bounds, replacement, withdrawal and expiry. */
class CheckInBookTest {
    private var next = 0

    private fun id(): MessageId = testId(NOW, next++)

    @Test
    fun `waiting check-ins are bounded apart from the outbox`() {
        val book = TogetherBook()
        repeat(TogetherLimits.MAX_WAITING_CHECK_INS) {
            assertTrue(book.addCheckIn(CheckInKind.Home, "", NOW, id()) is Outcome.Success)
        }
        val over = book.addCheckIn(CheckInKind.Awake, "", NOW, id())
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, (over as Outcome.Failure).error.code)
        assertTrue("room stays for other signals", book.addAsk(NOW, id()) is Outcome.Success)
    }

    @Test
    fun `only the newest check-in cards are kept, and a duplicate shows once`() {
        val book = TogetherBook()
        val first = TogetherMessage.CheckIn(id(), NOW, CheckInKind.LeavingNow, "train")
        assertTrue(book.receive(first, NOW) is Applied.Stored)
        assertEquals(Applied.Duplicate, book.receive(first, NOW))
        repeat(TogetherLimits.MAX_CHECK_IN_CARDS) {
            book.receive(TogetherMessage.CheckIn(id(), NOW + it, CheckInKind.Home, ""), NOW + it)
        }
        val cards = book.cards.filterIsInstance<TogetherCard.CheckIn>()
        assertEquals(TogetherLimits.MAX_CHECK_IN_CARDS, cards.size)
        assertFalse("the oldest went first", cards.any { it.id == first.id })
        assertEquals("CheckIn", cards.first().toString())
    }

    @Test
    fun `a request that never left is replaced or taken back without a word on the wire`() {
        val book = TogetherBook()
        val first = id()
        book.setCallMe(NOW, first)
        val second = id()
        book.setCallMe(NOW + 1, second)
        assertEquals(listOf(second), book.outbox.map { it.id })
        assertEquals(second, book.calling?.id)
        assertTrue(book.endCallMe(NOW + 2, id(), tellPartner = true))
        assertTrue("nothing left: the partner never heard of it", book.outbox.isEmpty())
        assertNull(book.calling)
        assertFalse(book.endCallMe(NOW + 3, id(), tellPartner = true))
    }

    @Test
    fun `asking again before it left restamps the same request`() {
        val book = TogetherBook()
        val request = id()
        book.setCallMe(NOW, request)
        assertTrue(book.refreshCallMe(NOW + MINUTE))
        assertEquals(NOW + MINUTE, book.calling?.setAtMillis)
        assertEquals(NOW + MINUTE, (book.outbox.single().message as TogetherMessage.CallMe).sentAtMillis)
        book.left(listOf(request))
        assertFalse("never restamped once it left", book.refreshCallMe(NOW + 2 * MINUTE))
    }

    @Test
    fun `taking back a request the partner holds tells the partner`() {
        val book = TogetherBook()
        val request = id()
        book.setCallMe(NOW, request)
        book.receive(TogetherMessage.Ack(listOf(request)), NOW)
        assertTrue(book.outbox.isEmpty())
        val done = id()
        book.endCallMe(NOW + 1, done, tellPartner = true)
        val sent = book.outbox.single().message as TogetherMessage.CallMeDone
        assertEquals(request, sent.request)
        assertEquals(done, sent.id)
    }

    @Test
    fun `a call ends a request the partner holds quietly, and one in flight with a withdrawal`() {
        val held = TogetherBook()
        val request = id()
        held.setCallMe(NOW, request)
        held.receive(TogetherMessage.Ack(listOf(request)), NOW)
        assertTrue(held.callConnected(NOW, id()))
        assertNull(held.calling)
        assertTrue("both phones see the call: nothing to send", held.outbox.isEmpty())

        val flying = TogetherBook()
        val sent = id()
        flying.setCallMe(NOW, sent)
        flying.left(listOf(sent))
        flying.callConnected(NOW, id())
        assertEquals(sent, (flying.outbox.single().message as TogetherMessage.CallMeDone).request)
    }

    @Test
    fun `the partner's request shows until withdrawn, a call, or twelve hours`() {
        val book = TogetherBook()
        val request = TogetherMessage.CallMe(id(), NOW)
        assertTrue(book.receive(request, NOW) is Applied.Stored)
        assertEquals(Applied.Ignored, book.receive(TogetherMessage.CallMeDone(id(), id(), NOW), NOW))
        assertEquals(1, book.cards.size)
        assertEquals(Applied.Withdrawn, book.receive(TogetherMessage.CallMeDone(id(), request.id, NOW), NOW))
        assertTrue(book.cards.isEmpty())

        book.receive(TogetherMessage.CallMe(id(), NOW), NOW)
        assertTrue(book.callConnected(NOW + 1, id()))
        assertTrue(book.cards.isEmpty())

        book.receive(TogetherMessage.CallMe(id(), NOW), NOW)
        assertFalse(book.expire(NOW + TogetherLimits.CALL_ME_SPAN_MILLIS - 1))
        assertTrue(book.expire(NOW + TogetherLimits.CALL_ME_SPAN_MILLIS))
        assertTrue(book.cards.isEmpty())
    }

    @Test
    fun `a newer request replaces the partner's older one, and a stale one shows nothing`() {
        val book = TogetherBook()
        book.receive(TogetherMessage.CallMe(id(), NOW), NOW)
        val newer = TogetherMessage.CallMe(id(), NOW + 1)
        book.receive(newer, NOW + 1)
        assertEquals(newer.id, book.cards.single().id)
        val stale = TogetherMessage.CallMe(id(), NOW - TogetherLimits.CALL_ME_SPAN_MILLIS - 1)
        assertEquals(Applied.Ignored, book.receive(stale, NOW))
        assertEquals(newer.id, book.cards.single().id)
    }

    @Test
    fun `an own request expires after twelve hours, with its message if it never left`() {
        val book = TogetherBook()
        book.setCallMe(NOW, id())
        assertTrue(book.calling!!.active(NOW + TogetherLimits.CALL_ME_SPAN_MILLIS - 1))
        assertTrue(book.expire(NOW + TogetherLimits.CALL_ME_SPAN_MILLIS))
        assertNull(book.calling)
        assertTrue(book.outbox.isEmpty())
    }

    private companion object {
        const val NOW = 1_767_268_800_000L
        const val MINUTE = 60_000L
    }
}
