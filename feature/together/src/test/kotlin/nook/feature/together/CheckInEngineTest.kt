package nook.feature.together

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.protocol.together.CheckInKind
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Check-ins and "call me when you're free" between two engines (ADR-093): delivery, the neutral notice, the send rate
 * limit, the feature gate that keeps new types from a partner whose build predates them, and the call request's
 * lifecycle (set, seen, called, taken back, expired).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CheckInEngineTest {
    private fun TestScope.world(): World = World(this).also { runCurrent() }

    /**
     * A partner on ADR-087's build: it never announces features, acknowledges what it can read, and would end the
     * session on any message type above 4 (recorded in [refused]).
     */
    private class OlderPartner(override val epoch: Int) : SharedLink {
        override val rank: Int = 0
        lateinit var to: TogetherEngine
        val types = mutableListOf<Int>()
        var refused = false

        override suspend fun send(payload: ByteArray): LinkSend {
            val type = payload[0].toInt()
            types += type
            if (type !in 1..TogetherCodec.BASE_TYPES) {
                refused = true
                return LinkSend.Closed
            }
            val message = (TogetherCodec.decode(payload) as Outcome.Success).value
            message.signalId?.let { id -> to.receive(epoch, encode(TogetherMessage.Ack(listOf(id)))) }
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) = Unit
    }

    @Test
    fun `a check-in arrives with its note, is acknowledged, and plays no haptic`() = runTest {
        val world = world()
        world.connect()
        assertEquals(SendResult.Queued, world.a.send { checkIn(CheckInKind.Arrived, "  Landed, tired\n ") })
        runCurrent()
        val card = world.b.engine.ui.value.cards.single() as TogetherCard.CheckIn
        assertEquals(CheckInKind.Arrived, card.kind)
        assertEquals("fitted to one line", "Landed, tired", card.note)
        assertTrue(world.b.effects.haptics.isEmpty())
        assertEquals(0, world.a.engine.ui.value.waiting)
        assertEquals(listOf(TogetherCodec.OWN_FEATURES), world.ab.features.map { it.bits })
    }

    @Test
    fun `away from Nook a check-in leaves one neutral notice`() = runTest {
        val world = world()
        world.connect()
        world.b.inFront = false
        world.a.send { checkIn(CheckInKind.Home) }
        world.a.send { callMeWhenFree() }
        runCurrent()
        assertEquals("at most one notice a minute, never what it was", 1, world.b.effects.notices)
        assertEquals(2, world.b.engine.ui.value.cards.size)
    }

    @Test
    fun `check-ins are rate limited and recover with time`() = runTest {
        val world = world()
        world.connect()
        repeat(TogetherEngine.CHECK_IN_BURST) {
            assertEquals(SendResult.Queued, world.a.send { checkIn(CheckInKind.Awake) })
        }
        assertEquals(SendResult.Slow, world.a.send { checkIn(CheckInKind.Awake) })
        advanceTimeBy((TogetherEngine.CHECK_IN_REFILL_SECONDS * MILLIS_PER_SECOND).toLong() + 1)
        assertEquals(SendResult.Queued, world.a.send { checkIn(CheckInKind.Awake) })
    }

    @Test
    fun `while apart check-ins wait, bounded`() = runTest {
        val world = world()
        repeat(TogetherLimits.MAX_WAITING_CHECK_INS) { world.a.send { checkIn(CheckInKind.GoingToBed) } }
        advanceTimeBy((TogetherEngine.CHECK_IN_REFILL_SECONDS * MILLIS_PER_SECOND).toLong() + 1)
        assertEquals(SendResult.Full, world.a.send { checkIn(CheckInKind.GoingToBed) })
        world.connect()
        runCurrent()
        assertEquals(TogetherLimits.MAX_CHECK_IN_CARDS, world.b.engine.ui.value.cards.size)
        assertEquals(0, world.a.engine.ui.value.waiting)
    }

    @Test
    fun `an older partner is never sent a check-in, and gets it once it announces the feature`() = runTest {
        val world = world()
        val older = OlderPartner(1).also { it.to = world.a.engine }
        world.a.engine.linkUp(older)
        runCurrent()
        // The older partner speaks first, with something it knows; then a pulse and a check-in are tapped.
        world.a.engine.receive(1, encode(TogetherMessage.Pulse(testId(START, 1), START, PulsePattern.Tap, 1)))
        runCurrent()
        assertEquals(SendResult.Queued, world.a.send { pulse(PulsePattern.Hug) })
        assertEquals(SendResult.Queued, world.a.send { checkIn(CheckInKind.Home) })
        assertEquals(SendResult.Queued, world.a.send { callMeWhenFree() })
        runCurrent()
        assertFalse("nothing it cannot read was sent", older.refused)
        assertTrue(older.types.all { it in 1..TogetherCodec.BASE_TYPES })
        assertTrue("Features read as an Ack there", older.types.first() == ACK_TYPE)
        assertEquals("the check-in and the request wait", 2, world.a.engine.ui.value.waiting)
        assertTrue(world.a.engine.ui.value.partnerNeedsUpdate)

        // The partner updates: a new session where it announces the feature first.
        world.a.engine.linkDown(1)
        world.connect()
        runCurrent()
        assertEquals(0, world.a.engine.ui.value.waiting)
        assertFalse(world.a.engine.ui.value.partnerNeedsUpdate)
        assertTrue(world.b.engine.ui.value.cards.any { it is TogetherCard.CheckIn })
        assertTrue(world.b.engine.ui.value.cards.any { it is TogetherCard.CallMe })
    }

    @Test
    fun `features are sent first on every link and never acknowledged`() = runTest {
        val world = world()
        world.a.send { checkIn(CheckInKind.Awake) }
        world.connect()
        runCurrent()
        val first = TogetherCodec.decode(world.ab.raw.first()) as Outcome.Success
        assertTrue(first.value is TogetherMessage.Features)
        assertTrue("the Ack names only the check-in", world.ba.sent.single() is TogetherMessage.Ack)
    }

    @Test
    fun `call me when free is seen, then cleared on both phones when a call connects`() = runTest {
        val world = world()
        world.connect()
        assertEquals(SendResult.Queued, world.a.send { callMeWhenFree() })
        runCurrent()
        assertTrue(world.a.engine.ui.value.calling!!.active(START))
        val card = world.b.engine.ui.value.cards.single() as TogetherCard.CallMe
        assertEquals(START + TogetherLimits.CALL_ME_SPAN_MILLIS, card.untilMillis)
        // B taps Call; the app starts it, and both phones see it connect.
        world.a.inCall.value = true
        world.b.inCall.value = true
        runCurrent()
        assertNull(world.a.engine.ui.value.calling)
        assertTrue(world.b.engine.ui.value.cards.isEmpty())
        assertTrue("the partner held it: nothing more to send", world.ab.sent.none { it is TogetherMessage.CallMeDone })
    }

    @Test
    fun `taking a request back clears the partner's card`() = runTest {
        val world = world()
        world.connect()
        world.a.send { callMeWhenFree() }
        runCurrent()
        assertEquals(1, world.b.engine.ui.value.cards.size)
        assertEquals(SendResult.Queued, world.a.send { clearCallMe() })
        runCurrent()
        assertNull(world.a.engine.ui.value.calling)
        assertTrue(world.b.engine.ui.value.cards.isEmpty())
        assertEquals(0, world.a.engine.ui.value.waiting)
    }

    @Test
    fun `asking again while apart, then taking it back, clears the card the partner holds`() = runTest {
        // Review finding, path (a).
        val world = world()
        world.connect()
        world.a.send { callMeWhenFree() }
        runCurrent()
        assertTrue(world.b.engine.ui.value.cards.single() is TogetherCard.CallMe)
        world.disconnect()
        assertEquals(SendResult.Queued, world.a.send { callMeWhenFree() })
        assertEquals(SendResult.Queued, world.a.send { clearCallMe() })
        world.connect()
        runCurrent()
        assertTrue(world.ab.sent.none { it is TogetherMessage.CallMe })
        assertTrue(world.ab.sent.any { it is TogetherMessage.CallMeDone })
        assertTrue("the take-back holds on the partner's phone", world.b.engine.ui.value.cards.isEmpty())
        assertEquals(0, world.a.engine.ui.value.waiting)
    }

    @Test
    fun `a request in flight, replaced and taken back, never shows on the partner's phone`() = runTest {
        // Review finding, path (b): the partner's storage is locked, so A leaves but is not acknowledged.
        val world = world()
        world.connect()
        world.b.unlocked.value = false
        runCurrent()
        world.a.send { callMeWhenFree() }
        runCurrent()
        assertEquals(1, world.ab.sent.count { it is TogetherMessage.CallMe })
        world.disconnect()
        world.b.unlocked.value = true
        runCurrent()
        world.a.send { callMeWhenFree() }
        world.a.send { clearCallMe() }
        world.connect()
        runCurrent()
        assertTrue("neither request goes again", world.ab.sent.none { it is TogetherMessage.CallMe })
        assertTrue(world.b.engine.ui.value.cards.isEmpty())
        assertEquals(0, world.a.engine.ui.value.waiting)
    }

    @Test
    fun `a take-back that cannot fit its withdrawal says Full and keeps the request`() = runTest {
        val book = TogetherBook()
        val request = testId(START, 1)
        book.setCallMe(START, request)
        book.left(listOf(request))
        book.receive(TogetherMessage.Ack(listOf(request)), START)
        repeat(TogetherLimits.MAX_OUTBOX) { book.addAsk(START, testId(START, 2 + it)) }
        val store = MemoryStore().also { it.bytes = TogetherStateCodec.encode(book) }
        val phone = Phone(this, 3, store)
        runCurrent()
        assertEquals(SendResult.Full, phone.send { clearCallMe() })
        assertEquals(request, phone.engine.ui.value.calling?.id)
        assertEquals(TogetherLimits.MAX_OUTBOX, phone.engine.ui.value.waiting)
    }

    @Test
    fun `a request taken back while apart never leaves the phone`() = runTest {
        val world = world()
        world.a.send { callMeWhenFree() }
        world.a.send { clearCallMe() }
        world.connect()
        runCurrent()
        assertTrue(world.ab.sent.isEmpty())
        assertTrue(world.b.engine.ui.value.cards.isEmpty())
    }

    @Test
    fun `a request expires on both phones after twelve hours`() = runTest {
        val world = world()
        world.connect()
        world.a.send { callMeWhenFree() }
        runCurrent()
        advanceTimeBy(TogetherLimits.CALL_ME_SPAN_MILLIS)
        // Any event lets each engine drop what ran out; the panel also hides it by its own clock.
        world.a.engine.dismiss(testId(START, 99))
        world.b.engine.dismiss(testId(START, 99))
        runCurrent()
        assertNull(world.a.engine.ui.value.calling)
        assertTrue(world.b.engine.ui.value.cards.isEmpty())
    }

    @Test
    fun `setting a request is rate limited, taking it back never is`() = runTest {
        val world = world()
        world.connect()
        repeat(TogetherEngine.CALL_ME_BURST) {
            assertEquals(SendResult.Queued, world.a.send { callMeWhenFree() })
            runCurrent()
        }
        assertEquals(SendResult.Slow, world.a.send { callMeWhenFree() })
        assertEquals(SendResult.Queued, world.a.send { clearCallMe() })
        assertEquals(SendResult.Unavailable, world.a.send { clearCallMe() })
    }

    private companion object {
        const val START = HARNESS_START
        const val MILLIS_PER_SECOND = 1_000
        const val ACK_TYPE = 4
    }
}

private fun encode(message: TogetherMessage): ByteArray = (TogetherCodec.encode(message) as Outcome.Success).value
