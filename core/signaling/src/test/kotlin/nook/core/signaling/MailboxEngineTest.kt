@file:OptIn(ExperimentalCoroutinesApi::class)

package nook.core.signaling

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
import nook.core.crypto.SecretBytes
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxFrame
import nook.core.protocol.mailbox.MailboxHeader
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.signaling.mailbox.Mailbox
import nook.core.signaling.mailbox.MailboxVault
import nook.core.testing.FakeClock
import nook.core.testing.InMemorySignalingHub
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The mailbox engine over in-memory brokers (ADR-067): delivery, replays, freshness, the two key tiers, survival across
 * restarts, failed saves, unreadable and corrupt records, the wipe epoch, ringing turned off, floods of junk and of
 * forged far indices, a partner that missed a generation, uninterrupted listening, and the subscription budget around
 * UTC midnight.
 */
class MailboxEngineTest {
    private val seed = SecretBytes.random(32, SeededRandomSource(9))
    private val newer = SecretBytes.random(32, SeededRandomSource(10))

    /** A vault in memory; [failSaves] fails every save as a full disk would, [failLoads] every load. */
    private class MemoryVault : MailboxVault {
        var blob: ByteArray? = null
        var failSaves = false
        var failLoads: ErrorCode? = null
        var wipes = 0

        override suspend fun load(): Outcome<SecretBytes?> {
            failLoads?.let { return failure(it) }
            return Outcome.Success(blob?.let(SecretBytes::copyOf))
        }

        override suspend fun save(record: SecretBytes): Outcome<Unit> {
            if (failSaves) return failure(ErrorCode.STORAGE_IO)
            blob = record.read { it.copyOf() }
            return Outcome.Unit
        }

        override suspend fun wipe(): Outcome<Unit> {
            blob = null
            wipes++
            return Outcome.Unit
        }
    }

    /** One phone: its two tiers, whether it rings when closed, its fan-out and engine. */
    private inner class Phone(val fanout: BrokerFanout, val initiator: Boolean) {
        val sendVault = MemoryVault()
        val receiveVault = MemoryVault()
        val ringing = MutableStateFlow(true)
        lateinit var box: Mailbox

        suspend fun adopt(generation: Long = GENERATION, from: SecretBytes = seed): Outcome<Unit> =
            box.adopt(generation, from, initiator, box.epoch())
    }

    private inner class Rig(val hub: InMemorySignalingHub, val alice: Phone, val bob: Phone)

    private fun TestScope.clock(start: Long) = SchedulerClock(testScheduler, start)

    private fun TestScope.fanout(hub: InMemorySignalingHub, randomSeed: Long, start: Long): BrokerFanout =
        BrokerFanout(listOf(hub.broker("broker")), clock(start), SeededRandomSource(randomSeed))
            .also { it.start(backgroundScope) }

    /** A new engine (a restarted process) over [phone]'s tiers. */
    private fun TestScope.restart(phone: Phone, randomSeed: Long, start: Long = START) {
        phone.box = Mailbox(
            phone.sendVault,
            phone.receiveVault,
            phone.ringing,
            phone.fanout,
            clock(start),
            SeededRandomSource(randomSeed),
            backgroundScope,
        )
        runCurrent()
    }

    private suspend fun TestScope.rig(seeded: Boolean = true, start: Long = START): Rig {
        val hub = InMemorySignalingHub(backgroundScope)
        val alice = Phone(fanout(hub, 1, start), initiator = true).also { restart(it, 3, start) }
        val bob = Phone(fanout(hub, 2, start), initiator = false).also { restart(it, 4, start) }
        if (seeded) {
            alice.adopt().value()
            bob.adopt().value()
        }
        return Rig(hub, alice, bob)
    }

    private fun TestScope.inbox(phone: Phone): MutableList<MailboxMessage> {
        val got = mutableListOf<MailboxMessage>()
        backgroundScope.launch { phone.box.inbox().collect { got += it } }
        runCurrent()
        return got
    }

    private fun TestScope.hello(ageMillis: Long = 0, start: Long = START): MailboxMessage.Hello =
        MailboxMessage.Hello(clock(start).nowEpochMillis() - ageMillis, ByteArray(16) { 5 })

    /** Publishes raw bytes on [topic] as a third party would. */
    private fun TestScope.publish(rig: Rig, topic: Topic, payload: ByteArray) {
        rig.hub.inject(topic, payload)
        runCurrent()
    }

    @Test
    fun `an invitation reaches the partner once and a replay is refused`() = runTest {
        val rig = rig()
        val got = inbox(rig.bob)
        val hello = hello()
        rig.alice.box.send(hello).value()
        runCurrent()
        assertEquals(listOf<MailboxMessage>(hello), got)
        assertNotNull(rig.bob.box.health.value.lastFrameAt)
        // The fan-out drops a repeat on one subscription; a restarted engine (new subscription) must refuse it.
        val (topic, sent) = rig.hub.published.last()
        restart(rig.bob, 9)
        val again = inbox(rig.bob)
        publish(rig, topic, sent)
        assertTrue("a replayed frame is not delivered again", again.isEmpty())
        assertEquals(1L, rig.bob.box.health.value.refused)
    }

    @Test
    fun `stale messages are refused`() = runTest {
        val rig = rig()
        val got = inbox(rig.bob)
        rig.alice.box.send(hello(ageMillis = 3 * 60_000L)).value()
        runCurrent()
        assertTrue(got.isEmpty())
        rig.alice.box.send(hello()).value()
        runCurrent()
        assertEquals(1, got.size)
    }

    @Test
    fun `nothing is sent or heard before a session seeded the mailbox`() = runTest {
        val rig = rig(seeded = false)
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, rig.alice.box.send(hello()).code())
        assertTrue(rig.hub.published.isEmpty())
        assertFalse(rig.bob.box.health.value.seeded)
    }

    @Test
    fun `the two directions live in separate tiers`() = runTest {
        val rig = rig()
        assertNotNull(rig.alice.sendVault.blob)
        assertNotNull(rig.alice.receiveVault.blob)
        // A locked phone cannot read its sending tier: nothing is sent and nothing is overwritten.
        val stored = rig.alice.sendVault.blob
        rig.alice.sendVault.failLoads = ErrorCode.CRYPTO_USER_AUTHENTICATION_REQUIRED
        assertEquals(ErrorCode.CRYPTO_USER_AUTHENTICATION_REQUIRED, rig.alice.box.send(hello()).code())
        assertEquals(ErrorCode.CRYPTO_USER_AUTHENTICATION_REQUIRED, rig.alice.adopt(GENERATION + 1, newer).code())
        assertTrue(stored.contentEquals(rig.alice.sendVault.blob))
        assertTrue(rig.hub.published.isEmpty())
        // Receiving still works while the sending tier is locked.
        val got = inbox(rig.alice)
        rig.bob.box.send(hello()).value()
        runCurrent()
        assertEquals(1, got.size)
    }

    @Test
    fun `state survives restarts and a key is never used twice`() = runTest {
        val rig = rig()
        rig.alice.box.send(hello()).value()
        // Both processes die; new engines read the tiers.
        restart(rig.alice, 5)
        restart(rig.bob, 7)
        val got = inbox(rig.bob)
        val second = hello()
        rig.alice.box.send(second).value()
        runCurrent()
        assertEquals(listOf<MailboxMessage>(second), got)
        val frames = rig.hub.published.map { MailboxCodec.decodeFrame(it.second).value().header }
        assertEquals(listOf(0L, 1L), frames.map { it.index })
    }

    @Test
    fun `a frame whose state cannot be saved is not delivered and not kept`() = runTest {
        val rig = rig()
        val got = inbox(rig.bob)
        rig.bob.receiveVault.failSaves = true
        rig.alice.box.send(hello()).value()
        runCurrent()
        assertTrue(got.isEmpty())
        rig.bob.receiveVault.failSaves = false
        // The broker delivers it again after a reconnect (a new subscription).
        val (topic, sent) = rig.hub.published.last()
        restart(rig.bob, 9)
        val again = inbox(rig.bob)
        publish(rig, topic, sent)
        assertEquals("the unsaved frame opens once saving works again", 1, again.size)
    }

    @Test
    fun `a flood of junk or forged far indices does not keep an invitation out`() = runTest {
        val rig = rig()
        val got = inbox(rig.bob)
        rig.alice.box.send(hello()).value()
        runCurrent()
        val (topic, genuine) = rig.hub.published.last()
        val header = MailboxCodec.decodeFrame(genuine).value().header
        val random = Random(1)
        repeat(FLOOD) {
            // Junk under no known tag, then a real tag with a far index (the costly fast-forward, budgeted).
            publish(rig, topic, random.nextBytes(MailboxCodec.FRAME_SIZE))
            val far = MailboxHeader(header.tag, header.day, header.index + 500 + it)
            val sealed = random.nextBytes(MailboxCodec.SEALED_SIZE)
            val unsigned = MailboxFrame(far, sealed, ByteArray(MailboxCodec.SIGNATURE_SIZE))
            publish(rig, topic, MailboxCodec.encodeFrame(unsigned))
        }
        val after = hello()
        rig.alice.box.send(after).value()
        runCurrent()
        assertEquals(after, got.last())
        // The fan-out's per-broker rate limit drops part of the flood first; the rest is refused, none delivered.
        assertEquals(2, got.size)
        assertTrue(rig.bob.box.health.value.refused in 1..2L * FLOOD)
    }

    @Test
    fun `a corrupt record is shredded and reads as none`() = runTest {
        val rig = rig(seeded = false)
        rig.alice.sendVault.blob = ByteArray(40) { 1 }
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, rig.alice.box.send(hello()).code())
        assertNull(rig.alice.sendVault.blob)
        assertEquals(1, rig.alice.sendVault.wipes)
    }

    @Test
    fun `a wipe forgets both tiers and refuses a seeding captured before it`() = runTest {
        val rig = rig()
        val epoch = rig.alice.box.epoch()
        rig.alice.box.wipe().value()
        assertNull(rig.alice.sendVault.blob)
        assertNull(rig.alice.receiveVault.blob)
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, rig.alice.box.send(hello()).code())
        // A session that confirmed before the wipe cannot bring the mailbox back.
        assertEquals(ErrorCode.STORAGE_WIPED, rig.alice.box.adopt(GENERATION + 1, newer, true, epoch).code())
        assertNull(rig.alice.sendVault.blob)
        // A session after it can.
        rig.alice.adopt(GENERATION + 1, newer).value()
        assertNotNull(rig.alice.sendVault.blob)
    }

    @Test
    fun `turning ringing off shreds the receiving tier and stops seeding it`() = runTest {
        val rig = rig()
        val got = inbox(rig.bob)
        rig.bob.ringing.value = false
        runCurrent()
        assertNull(rig.bob.receiveVault.blob)
        assertFalse(rig.bob.box.health.value.seeded)
        rig.alice.box.send(hello()).value()
        runCurrent()
        assertTrue(got.isEmpty())
        rig.bob.adopt(GENERATION + 1, newer).value()
        assertNull("no receiving tier while ringing is off", rig.bob.receiveVault.blob)
        assertNotNull("sending still works", rig.bob.sendVault.blob)
        // On again: invitations arrive after the next session.
        rig.bob.ringing.value = true
        runCurrent()
        rig.alice.adopt(GENERATION + 1, newer).value()
        rig.bob.adopt(GENERATION + 1, newer).value()
        runCurrent()
        rig.alice.box.send(hello()).value()
        runCurrent()
        assertEquals(1, got.size)
    }

    @Test
    fun `a partner that missed the newest session still rings once`() = runTest {
        val rig = rig()
        val got = inbox(rig.bob)
        rig.alice.adopt(GENERATION + 1, newer).value()
        val first = hello()
        rig.alice.box.send(first).value()
        runCurrent()
        assertEquals(listOf<MailboxMessage>(first), got)
        assertEquals("one frame per held generation", 2, rig.hub.published.size)
        // Once Bob holds the newer generation too, the newest frame opens (closing the older generation) and the
        // message still arrives once; so does a Cancel, end to end.
        rig.bob.adopt(GENERATION + 1, newer).value()
        runCurrent()
        val second = MailboxMessage.Nudge(clock(START).nowEpochMillis())
        rig.alice.box.send(second).value()
        runCurrent()
        val cancel = MailboxMessage.Cancel(clock(START).nowEpochMillis(), ByteArray(16) { 5 })
        rig.alice.box.send(cancel).value()
        runCurrent()
        assertEquals(listOf(first, second, cancel), got)
        // The Nudge's older copy is refused (its generation just closed); the inbox then stops listening there, so
        // the Cancel's older copy never even arrives.
        assertEquals(1L, rig.bob.box.health.value.refused)
    }

    @Test
    fun `re-adopting a held generation does not interrupt listening`() = runTest {
        val rig = rig()
        val got = inbox(rig.bob)
        val subscriptions = rig.hub.connectionsOpened
        rig.bob.adopt().value()
        runCurrent()
        assertEquals("no resubscription", subscriptions, rig.hub.connectionsOpened)
        rig.alice.box.send(hello()).value()
        runCurrent()
        assertEquals(1, got.size)
    }

    @Test
    fun `a broker outage fails a send in bounded time and delivery resumes after it`() = runTest {
        val rig = rig()
        val got = inbox(rig.bob)
        rig.hub.down = true
        val started = testScheduler.currentTime
        assertEquals(ErrorCode.SIGNALING_ALL_BROKERS_DOWN, rig.alice.box.send(hello()).code())
        assertTrue("bounded by the publish timeout", testScheduler.currentTime - started <= 16_000)
        rig.hub.down = false
        advanceTimeBy(2 * 60_000L) // The fan-out reconnects with back-off.
        runCurrent()
        val after = hello()
        rig.alice.box.send(after).value()
        runCurrent()
        assertEquals("the failed send's key is skipped, the next frame opens", listOf<MailboxMessage>(after), got)
    }

    /**
     * Protocol review H1: three minutes before UTC midnight each phone listens on two days, room signaling holds two
     * subscriptions, and a send must still find room on the default fan-out.
     */
    @Test
    fun `around midnight the default subscription budget fits room signaling, the inbox and a send`() = runTest {
        val beforeMidnight = (UtcDays.dayOf(START) + 1) * UtcDays.MILLIS_PER_DAY - 3 * 60_000L
        val rig = rig(start = beforeMidnight)
        val got = inbox(rig.bob)
        inbox(rig.alice)
        // Room signaling's two days on each phone.
        listOf(rig.alice, rig.bob).forEach { phone -> repeat(2) { day -> roomTopic(phone.fanout, day) } }
        runCurrent()
        val hello = hello(start = beforeMidnight)
        rig.alice.box.send(hello).value()
        runCurrent()
        assertEquals(listOf<MailboxMessage>(hello), got)
        // And without a running inbox (the link off), a short-lived subscription still fits.
        val quiet = Phone(fanout(rig.hub, 11, beforeMidnight), initiator = true)
        restart(quiet, 12, beforeMidnight)
        quiet.ringing.value = false
        quiet.adopt().value()
        repeat(2) { day -> roomTopic(quiet.fanout, day) }
        assertTrue(quiet.box.send(hello(start = beforeMidnight)) is Outcome.Success)
    }

    /** Stands in for one of room signaling's day subscriptions. */
    private fun roomTopic(fanout: BrokerFanout, day: Int) {
        fanout.subscribe(setOf(Topic.fromDerived(ByteArray(20) { day.toByte() }))).value()
    }

    private fun <T> Outcome<T>.value(): T = (this as? Outcome.Success)?.value
        ?: error("expected success, got ${(this as Outcome.Failure).error.code}")

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private companion object {
        const val GENERATION = 7L
        const val FLOOD = 40
        const val START = FakeClock.DEFAULT_START_MILLIS
    }
}
