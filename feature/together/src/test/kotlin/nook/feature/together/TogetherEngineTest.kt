package nook.feature.together

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two Together engines over a fake chat link (ADR-087): delivery and acknowledgment, queueing while apart, the send
 * rate limit, receive-side flood control, the sharing rule for "Free to talk" (CLAUDE.md rule 11), locked storage,
 * process death and poison input.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TogetherEngineTest {

    private class MemoryStore : TogetherStore {
        var bytes: ByteArray? = null
        var broken = false

        override suspend fun load(): Outcome<ByteArray?> =
            if (broken) failure(ErrorCode.STORAGE_LOCKED) else Outcome.Success(bytes?.copyOf())

        override suspend fun save(state: ByteArray): Outcome<Unit> {
            if (broken) return failure(ErrorCode.STORAGE_LOCKED)
            bytes = state.copyOf()
            return Outcome.Success(Unit)
        }
    }

    private class Effects : TogetherEffects {
        val haptics = mutableListOf<PulsePattern>()
        var notices = 0

        override fun haptic(pattern: PulsePattern) {
            haptics += pattern
        }

        override fun away() {
            notices++
        }
    }

    /** One direction of the chat pipe: what one phone sends reaches [to] while [open]. */
    private class Link(override val epoch: Int, override val rank: Int) : SharedLink {
        lateinit var to: TogetherEngine
        var open = true
        val sent = mutableListOf<TogetherMessage>()
        var aborted: Boolean? = null

        override suspend fun send(payload: ByteArray): LinkSend {
            if (!open) return LinkSend.Closed
            sent += (TogetherCodec.decode(payload) as Outcome.Success).value
            to.receive(epoch, payload)
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) {
            aborted = security
        }
    }

    private inner class Phone(val test: TestScope, seed: Long, val store: MemoryStore = MemoryStore()) {
        val unlocked = MutableStateFlow(true)
        val pairing = MutableStateFlow<String?>("partner")
        var presence = false
        var inFront = true
        val effects = Effects()
        val engine = TogetherEngine(
            store = store,
            random = SeededRandomSource(seed),
            clock = SchedulerClock(test.testScheduler, START),
            scope = test.backgroundScope,
            unlocked = unlocked,
            pairing = pairing,
            presenceShared = { presence },
            foreground = { inFront },
            effects = effects,
        ).also { it.start() }

        fun send(action: suspend TogetherEngine.() -> SendResult): SendResult {
            var result: SendResult? = null
            test.backgroundScope.launch { result = engine.action() }
            test.runCurrent()
            return checkNotNull(result)
        }
    }

    private inner class World(val test: TestScope) {
        val a = Phone(test, 1)
        val b = Phone(test, 2)
        var epoch = 0
        lateinit var ab: Link
        lateinit var ba: Link

        fun connect() {
            epoch++
            ab = Link(epoch, 0).also { it.to = b.engine }
            ba = Link(epoch, 1).also { it.to = a.engine }
            a.engine.linkUp(ab)
            b.engine.linkUp(ba)
            test.runCurrent()
        }

        fun disconnect() {
            ab.open = false
            ba.open = false
            a.engine.linkDown(epoch)
            b.engine.linkDown(epoch)
            test.runCurrent()
        }
    }

    private fun TestScope.world(): World = World(this).also { runCurrent() }

    @Test
    fun `a pulse arrives, plays its haptic, and is acknowledged`() = runTest {
        val world = world()
        world.connect()
        assertEquals(SendResult.Queued, world.a.send { pulse(PulsePattern.Heartbeat) })
        runCurrent()
        val card = world.b.engine.ui.value.cards.single() as TogetherCard.Pulse
        assertEquals(PulsePattern.Heartbeat, card.pattern)
        assertEquals(listOf(PulsePattern.Heartbeat), world.b.effects.haptics)
        assertEquals(0, world.b.effects.notices)
        assertEquals("acknowledged once stored", 0, world.a.engine.ui.value.waiting)
        assertTrue(world.ba.sent.single() is TogetherMessage.Ack)
    }

    @Test
    fun `while Nook is not in front a pulse leaves a card and one neutral notice, no haptic`() = runTest {
        val world = world()
        world.connect()
        world.b.inFront = false
        repeat(3) { world.a.send { pulse(PulsePattern.Tap) } }
        runCurrent()
        assertTrue(world.b.effects.haptics.isEmpty())
        assertEquals("at most one notice a minute", 1, world.b.effects.notices)
        assertEquals(3, (world.b.engine.ui.value.cards.single() as TogetherCard.Pulse).count)
    }

    @Test
    fun `taps while apart travel as one message and arrive on the next session`() = runTest {
        val world = world()
        repeat(TAPS) { assertEquals(SendResult.Queued, world.a.send { pulse(PulsePattern.Kiss) }) }
        assertEquals(1, world.a.engine.ui.value.waiting)
        world.connect()
        runCurrent()
        val pulse = world.ab.sent.single() as TogetherMessage.Pulse
        assertEquals(TAPS, pulse.count)
        assertEquals(TAPS, (world.b.engine.ui.value.cards.single() as TogetherCard.Pulse).count)
        assertEquals(0, world.a.engine.ui.value.waiting)
    }

    @Test
    fun `sending is rate limited and recovers with time`() = runTest {
        val world = world()
        world.connect()
        repeat(TogetherEngine.PULSE_BURST) { assertEquals(SendResult.Queued, world.a.send { pulse(PulsePattern.Tap) }) }
        assertEquals(SendResult.Slow, world.a.send { pulse(PulsePattern.Tap) })
        assertEquals(TogetherEngine.PULSE_BURST, world.ab.sent.size)
        advanceTimeBy((TogetherEngine.PULSE_REFILL_SECONDS * MILLIS_PER_SECOND).toLong() + 1)
        assertEquals(SendResult.Queued, world.a.send { pulse(PulsePattern.Tap) })
    }

    @Test
    fun `a flood from a partner is bounded in cards, haptics and acknowledgments`() = runTest {
        val world = world()
        world.connect()
        repeat(FLOOD) { index ->
            val pulse = TogetherMessage.Pulse(testId(START, index), START, PulsePattern.Knock, TogetherCodec.MAX_COUNT)
            world.a.engine.receive(world.epoch, (TogetherCodec.encode(pulse) as Outcome.Success).value)
            if (index % BATCH == 0) runCurrent()
        }
        runCurrent()
        assertEquals(1, world.a.engine.ui.value.cards.size)
        assertTrue(world.a.effects.haptics.size <= TogetherEngine.LIVE_BURST)
        val acks = world.ab.sent.count { it is TogetherMessage.Ack }
        assertTrue("acknowledged only what was kept: $acks", acks <= TogetherEngine.INBOUND_BURST)
        assertNull("a flood of well-formed signals is paced, not a security failure", world.ab.aborted)
    }

    @Test
    fun `free to talk is never sent while presence sharing is off`() = runTest {
        val world = world()
        world.connect()
        world.a.send { askToTalk() }
        runCurrent()
        val question = world.b.engine.ui.value.cards.single()
        world.b.presence = false
        assertEquals(SendResult.Queued, world.b.send { answer(question.id, TalkAnswer.Now) })
        runCurrent()
        val reply = world.ba.sent.filterIsInstance<TogetherMessage.TalkReply>().single()
        assertFalse("the flag never leaves the phone", reply.freeToTalk)
        assertNull(world.a.engine.ui.value.free)
        assertEquals(TalkAnswer.Now, (world.a.engine.ui.value.cards.single() as TogetherCard.Reply).answer)
        assertFalse(world.a.engine.ui.value.asking)
    }

    @Test
    fun `free to talk shows when the partner shares presence`() = runTest {
        val world = world()
        world.connect()
        world.a.send { askToTalk() }
        runCurrent()
        world.b.presence = true
        world.b.send { answer(world.b.engine.ui.value.cards.single().id, TalkAnswer.Now) }
        runCurrent()
        assertTrue(world.ba.sent.filterIsInstance<TogetherMessage.TalkReply>().single().freeToTalk)
        val free = world.a.engine.ui.value.free!!
        assertTrue(free.covers(START + 1))
    }

    @Test
    fun `an answer queued while sharing presence loses free to talk once sharing is off`() = runTest {
        val world = world()
        world.connect()
        world.a.send { askToTalk() }
        runCurrent()
        val question = world.b.engine.ui.value.cards.single()
        world.disconnect()
        world.b.presence = true
        assertEquals(SendResult.Queued, world.b.send { answer(question.id, TalkAnswer.Now) })
        val kept = TogetherStateCodec.decode(world.b.store.bytes!!)!!
        assertTrue((kept.outbox.single().message as TogetherMessage.TalkReply).freeToTalk)
        world.b.presence = false
        world.connect()
        runCurrent()
        val reply = world.ba.sent.filterIsInstance<TogetherMessage.TalkReply>().single()
        assertFalse("sharing is off when it leaves: the flag never goes", reply.freeToTalk)
        assertNull(world.a.engine.ui.value.free)
        assertEquals(TalkAnswer.Now, (world.a.engine.ui.value.cards.single() as TogetherCard.Reply).answer)
    }

    @Test
    fun `an answer to no open question is acknowledged and shows nothing`() = runTest {
        val world = world()
        world.connect()
        val stray = TogetherMessage.TalkReply(testId(START, 1), testId(START, 2), START, TalkAnswer.Now, true)
        world.a.engine.receive(world.epoch, (TogetherCodec.encode(stray) as Outcome.Success).value)
        runCurrent()
        assertTrue(world.a.engine.ui.value.cards.isEmpty())
        assertNull(world.a.engine.ui.value.free)
        assertEquals(listOf(stray.id), (world.ab.sent.single() as TogetherMessage.Ack).ids)
    }

    @Test
    fun `dismissing the partner's answer ends its free to talk`() = runTest {
        val world = world()
        world.connect()
        world.a.send { askToTalk() }
        runCurrent()
        world.b.presence = true
        world.b.send { answer(world.b.engine.ui.value.cards.single().id, TalkAnswer.Now) }
        runCurrent()
        val card = world.a.engine.ui.value.cards.single()
        assertTrue(world.a.engine.ui.value.free != null)
        world.a.engine.dismiss(card.id)
        runCurrent()
        assertNull(world.a.engine.ui.value.free)
        assertTrue(world.a.engine.ui.value.cards.isEmpty())
    }

    @Test
    fun `a pairing change drops a former partner's cards from memory at once`() = runTest {
        val world = world()
        world.connect()
        world.a.send { pulse(PulsePattern.Hug) }
        runCurrent()
        assertEquals(1, world.b.engine.ui.value.cards.size)
        world.disconnect()
        // Unpairing deleted the row in the same transaction; the engine still holds the old state in memory.
        world.b.store.bytes = null
        world.b.pairing.value = "next partner"
        runCurrent()
        assertTrue(world.b.engine.ui.value.ready)
        assertTrue("nothing of the former partner shows", world.b.engine.ui.value.cards.isEmpty())
    }

    @Test
    fun `taps faster than the actor drains are refused, never queued without bound`() = runTest {
        val world = world()
        val results = mutableListOf<SendResult>()
        repeat(TAPS * 3) { backgroundScope.launch { results += world.a.engine.pulse(PulsePattern.Tap) } }
        runCurrent()
        assertEquals(TAPS * 3, results.size)
        assertEquals(TogetherEngine.LOCAL_SLOTS, results.count { it == SendResult.Queued })
        assertEquals(TAPS * 3 - TogetherEngine.LOCAL_SLOTS, results.count { it == SendResult.Slow })
        assertEquals("the refused taps never reached the outbox", 1, world.a.engine.ui.value.waiting)
    }

    @Test
    fun `answering a question that is gone is refused`() = runTest {
        val world = world()
        assertEquals(SendResult.Unavailable, world.b.send { answer(testId(START, 9), TalkAnswer.Now) })
    }

    @Test
    fun `a locked phone keeps and acknowledges nothing, and receives it again after unlocking`() = runTest {
        val world = world()
        world.b.unlocked.value = false
        runCurrent()
        world.connect()
        world.a.send { pulse(PulsePattern.Hug) }
        runCurrent()
        assertFalse(world.b.engine.ui.value.ready)
        assertEquals(1, world.a.engine.ui.value.waiting)
        assertTrue(world.ba.sent.isEmpty())

        world.b.unlocked.value = true
        runCurrent()
        world.a.engine.resync(world.epoch)
        runCurrent()
        assertEquals(PulsePattern.Hug, (world.b.engine.ui.value.cards.single() as TogetherCard.Pulse).pattern)
        assertEquals(0, world.a.engine.ui.value.waiting)
    }

    @Test
    fun `a signal kept before the process died is sent after it restarts`() = runTest {
        val store = MemoryStore()
        val first = Phone(this, 1, store)
        runCurrent()
        first.send { askToTalk() }
        val world = world()
        val again = Phone(this, 3, store)
        runCurrent()
        assertEquals(1, again.engine.ui.value.waiting)
        val link = Link(1, 0).also { it.to = world.b.engine }
        world.b.engine.linkUp(Link(1, 1).also { it.to = again.engine })
        again.engine.linkUp(link)
        runCurrent()
        assertTrue(link.sent.single() is TogetherMessage.TalkAsk)
        assertTrue(world.b.engine.ui.value.cards.single() is TogetherCard.Ask)
        assertEquals(0, again.engine.ui.value.waiting)
    }

    @Test
    fun `nothing written for a former partner goes to the next one`() = runTest {
        val world = world()
        world.a.send { pulse(PulsePattern.Kiss) }
        assertEquals(1, world.a.engine.ui.value.waiting)
        // Unpairing and pairing again: the store reads as empty for the new pairing epoch.
        world.a.store.bytes = null
        world.connect()
        runCurrent()
        assertTrue(world.ab.sent.isEmpty())
        assertEquals(0, world.a.engine.ui.value.waiting)
    }

    @Test
    fun `a duplicate is acknowledged again and shown once`() = runTest {
        val world = world()
        world.connect()
        val pulse = TogetherMessage.Pulse(testId(START, 1), START, PulsePattern.Tap, 1)
        val bytes = (TogetherCodec.encode(pulse) as Outcome.Success).value
        world.b.engine.receive(world.epoch, bytes)
        world.b.engine.receive(world.epoch, bytes)
        runCurrent()
        assertEquals(1, (world.b.engine.ui.value.cards.single() as TogetherCard.Pulse).count)
        assertEquals(2, world.ba.sent.count { it is TogetherMessage.Ack })
    }

    @Test
    fun `a payload that does not decode ends the session as a security failure`() = runTest {
        val world = world()
        world.connect()
        world.b.engine.receive(world.epoch, byteArrayOf(UNKNOWN_TYPE))
        runCurrent()
        assertEquals(true, world.ba.aborted)
        assertTrue(world.b.engine.ui.value.cards.isEmpty())
    }

    @Test
    fun `a storage failure keeps nothing it could not write and acknowledges nothing`() = runTest {
        val world = world()
        world.connect()
        world.b.store.broken = true
        world.a.send { pulse(PulsePattern.Tap) }
        runCurrent()
        assertTrue(world.ba.sent.isEmpty())
        assertEquals(1, world.a.engine.ui.value.waiting)
    }

    @Test
    fun `the inbox bound refuses a sender ignoring it, without blocking`() = runTest {
        val world = world()
        world.connect()
        val bytes = (TogetherCodec.encode(TogetherMessage.TalkAsk(testId(START, 1), START)) as Outcome.Success).value
        val admitted = (0 until TogetherEngine.INBOX * 2).count { world.b.engine.receive(world.epoch, bytes) }
        assertEquals(TogetherEngine.INBOX, admitted)
        runCurrent()
    }

    private companion object {
        const val START = 1_767_268_800_000L
        const val TAPS = 7
        const val FLOOD = 1_000
        const val BATCH = 16
        const val MILLIS_PER_SECOND = 1_000
        const val UNKNOWN_TYPE: Byte = 9
    }
}
