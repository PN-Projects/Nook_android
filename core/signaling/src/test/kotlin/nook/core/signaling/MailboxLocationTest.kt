@file:OptIn(ExperimentalCoroutinesApi::class)

package nook.core.signaling

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.signaling.mailbox.MAX_OWED_RETAINED
import nook.core.signaling.mailbox.Mailbox
import nook.core.signaling.mailbox.MailboxVault
import nook.core.signaling.mailbox.RetainedDebt
import nook.core.testing.FakeClock
import nook.core.testing.InMemorySignalingHub
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Location over the mailbox (ADR-117, PROTOCOL.md section 17.1, LOCATION_SHARING.md acceptance test 4): the latest
 * update retained on the broker reaches a partner who listens later, the retained message is cleared at the end, every
 * frame has one size and its own ratchet key, and a retained update minutes old is still opened.
 */
class MailboxLocationTest {
    private val seed = SecretBytes.random(32, SeededRandomSource(19))

    private class MemoryVault : MailboxVault {
        var blob: ByteArray? = null
        var failLoads: ErrorCode? = null

        override suspend fun load(): Outcome<SecretBytes?> {
            failLoads?.let { return failure(it) }
            return Outcome.Success(blob?.let(SecretBytes::copyOf))
        }

        override suspend fun save(record: SecretBytes): Outcome<Unit> {
            blob = record.read { it.copyOf() }
            return Outcome.Unit
        }

        override suspend fun wipe(): Outcome<Unit> {
            blob = null
            return Outcome.Unit
        }
    }

    private inner class Phone(val fanout: BrokerFanout, val initiator: Boolean) {
        val sendVault = MemoryVault()
        val receiveVault = MemoryVault()
        val ringing = MutableStateFlow(true)
        lateinit var box: Mailbox
    }

    private fun TestScope.clock() = SchedulerClock(testScheduler, START)

    private fun TestScope.phone(hub: InMemorySignalingHub, randomSeed: Long, initiator: Boolean): Phone =
        phone(listOf(hub), randomSeed, initiator)

    /** A phone whose fan-out uses every hub in [hubs] as its own broker. */
    private fun TestScope.phone(hubs: List<InMemorySignalingHub>, randomSeed: Long, initiator: Boolean): Phone {
        val brokers = if (hubs.size == 1) {
            listOf(hubs.single().broker("broker"))
        } else {
            hubs.mapIndexed { index, hub -> hub.broker("broker-${index + 1}") }
        }
        val fanout = BrokerFanout(brokers, clock(), SeededRandomSource(randomSeed)).also { it.start(backgroundScope) }
        return Phone(fanout, initiator).also { restart(it, randomSeed + 10) }
    }

    private fun TestScope.restart(phone: Phone, randomSeed: Long, clock: NookClock = clock()) {
        phone.box = Mailbox(
            phone.sendVault,
            phone.receiveVault,
            phone.ringing,
            phone.fanout,
            clock,
            SeededRandomSource(randomSeed),
            backgroundScope,
        )
        runCurrent()
    }

    private fun TestScope.inbox(phone: Phone): MutableList<MailboxMessage> {
        val got = mutableListOf<MailboxMessage>()
        backgroundScope.launch { phone.box.inbox().collect { got += it } }
        runCurrent()
        return got
    }

    private suspend fun TestScope.pair(hub: InMemorySignalingHub): Pair<Phone, Phone> = pair(listOf(hub))

    private suspend fun TestScope.pair(hubs: List<InMemorySignalingHub>): Pair<Phone, Phone> {
        val alice = phone(hubs, 1, initiator = true)
        val bob = phone(hubs, 2, initiator = false)
        alice.box.adopt(GENERATION, seed, true, alice.box.epoch()).value()
        bob.box.adopt(GENERATION, seed, false, bob.box.epoch()).value()
        return alice to bob
    }

    private fun TestScope.location(ageMillis: Long = 0, sequence: Long = 1): MailboxMessage.Location {
        val update = LocationMessage.Update(
            share = LocationId.of(ByteArray(LocationId.SIZE) { 7 })!!,
            sequence = sequence,
            mode = ShareMode.Live,
            precision = SharePrecision.Approximate,
            remainingMillis = 3_600_000,
            ageMillis = 0,
            windowSeconds = 180,
            latitudeE7 = 515_000_000,
            longitudeE7 = -1_000_000,
            accuracyMeters = 594,
            lowBattery = false,
        )
        val payload = (LocationCodec.encode(update) as Outcome.Success).value
        return MailboxMessage.Location(clock().nowEpochMillis() - ageMillis, payload)
    }

    @Test
    fun `the latest update is retained and reaches a partner who listens later`() = runTest {
        val hub = InMemorySignalingHub(backgroundScope)
        val (alice, bob) = pair(hub)
        alice.box.send(location(sequence = 1), retainSeconds = 3_600).value()
        val latest = location(sequence = 2)
        alice.box.send(latest, retainSeconds = 3_600).value()
        runCurrent()
        assertEquals("one retained message per topic: the latest", 1, hub.retained().size)
        // Bob's Nook was closed; its link starts now and gets only the latest, as "Last seen".
        val got = inbox(bob)
        runCurrent()
        assertEquals(listOf<MailboxMessage>(latest), got)
    }

    @Test
    fun `a retained update minutes old is still opened, never one from the future`() = runTest {
        val hub = InMemorySignalingHub(backgroundScope)
        val (alice, bob) = pair(hub)
        val got = inbox(bob)
        val fourMinutes = location(ageMillis = 4 * 60_000L, sequence = 1)
        alice.box.send(fourMinutes, retainSeconds = 3_600).value()
        runCurrent()
        assertEquals(listOf<MailboxMessage>(fourMinutes), got)
        alice.box.send(location(ageMillis = -10 * 60_000L, sequence = 2), retainSeconds = 3_600).value()
        alice.box.send(location(ageMillis = 25 * 60 * 60_000L, sequence = 3), retainSeconds = 3_600).value()
        runCurrent()
        assertEquals("a far-future and a day-old update are refused", 1, got.size)
        // Other kinds keep the two-minute window.
        alice.box.send(MailboxMessage.Nudge(clock().nowEpochMillis() - 4 * 60_000L)).value()
        runCurrent()
        assertEquals(1, got.size)
    }

    @Test
    fun `stopping clears the retained message so a later listener gets nothing`() = runTest {
        val hub = InMemorySignalingHub(backgroundScope)
        val (alice, bob) = pair(hub)
        alice.box.send(location(), retainSeconds = 3_600).value()
        runCurrent()
        assertFalse(hub.retained().isEmpty())
        alice.box.clearRetained().value()
        runCurrent()
        assertTrue("nothing is left on the broker", hub.retained().isEmpty())
        val got = inbox(bob)
        runCurrent()
        assertTrue(got.isEmpty())
    }

    @Test
    fun `a new process clears today's retained message from the sending topics`() = runTest {
        val hub = InMemorySignalingHub(backgroundScope)
        val (alice, _) = pair(hub)
        alice.box.send(location(), retainSeconds = 3_600).value()
        runCurrent()
        // The process died: the engine does not remember the topic, but today's sending topics are derived again.
        restart(alice, 33)
        alice.box.clearRetained().value()
        runCurrent()
        assertTrue(hub.retained().isEmpty())
    }

    @Test
    fun `every location frame has one size and its own key`() = runTest {
        val hub = InMemorySignalingHub(backgroundScope)
        val (alice, bob) = pair(hub)
        val got = inbox(bob)
        val same = location()
        alice.box.send(same, retainSeconds = 3_600).value()
        alice.box.send(MailboxMessage.Location(same.sentAt + 1, same.payload), retainSeconds = 3_600).value()
        runCurrent()
        val frames = hub.published.map { it.second }
        assertEquals(2, frames.size)
        frames.forEach { assertEquals(MailboxCodec.FRAME_SIZE, it.size) }
        val headers = frames.map { MailboxCodec.decodeFrame(it).value().header }
        assertEquals("a fresh ratchet index per update", listOf(0L, 1L), headers.map { it.index })
        val sealed = frames.map { MailboxCodec.decodeFrame(it).value().sealed }
        assertNotEquals(sealed[0].toList(), sealed[1].toList())
        assertFalse("the payload never appears in the clear", frames[0].containsRun(same.payload.copyOf(32)))
        assertEquals(2, got.size)
        // A frame replayed after it was opened (and the retained copy handed to a new listener) is refused.
        restart(bob, 44)
        val again = inbox(bob)
        hub.inject(hub.published.first().first, frames[0])
        runCurrent()
        assertTrue(again.isEmpty())
        assertTrue(bob.box.health.value.refused >= 1)
        assertArrayEquals(same.payload, (got[0] as MailboxMessage.Location).payload)
    }

    @Test
    fun `only a location message can be retained, and a broker without retention still delivers`() = runTest {
        val hub = InMemorySignalingHub(backgroundScope)
        hub.retainSupported = false
        val (alice, bob) = pair(hub)
        val refused = runCatching { alice.box.send(MailboxMessage.Nudge(0), retainSeconds = 60) }
        assertTrue(refused.exceptionOrNull() is IllegalArgumentException)
        val got = inbox(bob)
        alice.box.send(location(), retainSeconds = 3_600).value()
        runCurrent()
        assertEquals(1, got.size)
        assertTrue(hub.retained().isEmpty())
        alice.box.clearRetained().value()
    }

    @Test
    fun `a clear is complete only once every broker that kept the update took it`() = runTest {
        val one = InMemorySignalingHub(backgroundScope, seed = 3)
        val two = InMemorySignalingHub(backgroundScope, seed = 4)
        val (alice, bob) = pair(listOf(one, two))
        alice.box.send(location(), retainSeconds = 3_600).value()
        runCurrent()
        assertFalse(one.retained().isEmpty())
        assertFalse(two.retained().isEmpty())
        // The second broker is down when the share ends: the first takes the clear, the second still holds the update.
        two.down = true
        runCurrent()
        assertTrue("one broker's clear is not a clear", alice.box.clearRetained() is Outcome.Failure)
        assertTrue(one.retained().isEmpty())
        assertFalse(two.retained().isEmpty())
        // The broker comes back: the clear owed to it is sent again, and only then is it complete.
        two.down = false
        alice.fanout.reconnectNow()
        assertTrue(alice.box.clearRetained() is Outcome.Success)
        runCurrent()
        assertTrue("nothing is retained anywhere", one.retained().isEmpty() && two.retained().isEmpty())
        val got = inbox(bob)
        runCurrent()
        assertTrue(got.isEmpty())
    }

    @Test
    fun `a broker that keeps nothing never counts as a clear`() = runTest {
        val plain = InMemorySignalingHub(backgroundScope, seed = 3).apply { retainSupported = false }
        val keeping = InMemorySignalingHub(backgroundScope, seed = 4)
        val (alice, _) = pair(listOf(plain, keeping))
        alice.box.send(location(), retainSeconds = 3_600).value()
        runCurrent()
        assertFalse(keeping.retained().isEmpty())
        keeping.down = true
        runCurrent()
        assertTrue(alice.box.clearRetained() is Outcome.Failure)
        keeping.down = false
        alice.fanout.reconnectNow()
        alice.box.clearRetained().value()
        runCurrent()
        assertTrue(keeping.retained().isEmpty())
    }

    @Test
    fun `a broker that was not connected for the retained send is not waited for`() = runTest {
        val one = InMemorySignalingHub(backgroundScope, seed = 3)
        val two = InMemorySignalingHub(backgroundScope, seed = 4)
        val (alice, _) = pair(listOf(one, two))
        // Today's topics are known clean first, so only what the send itself used is owed.
        alice.box.clearRetained().value()
        two.down = true
        runCurrent()
        alice.box.send(location(), retainSeconds = 3_600).value()
        runCurrent()
        assertTrue(two.retained().isEmpty())
        alice.box.clearRetained().value()
        runCurrent()
        assertTrue(one.retained().isEmpty())
    }

    /**
     * Security re-review M1: what is owed a clear is handed to its owner before a retained send and after a clear, and
     * a new process owes it again from there, even when today's topics cannot be derived (the sending tier is locked,
     * or the update was retained on an earlier UTC day).
     */
    @Test
    fun `a clear owed by an earlier process is owed again from what its owner kept`() = runTest {
        val one = InMemorySignalingHub(backgroundScope, seed = 3)
        val two = InMemorySignalingHub(backgroundScope, seed = 4)
        val (alice, _) = pair(listOf(one, two))
        var kept: List<RetainedDebt> = emptyList()
        alice.box.send(location(), retainSeconds = 3_600) { debts ->
            kept = debts
            true
        }.value()
        runCurrent()
        assertEquals("every configured broker, first", setOf("broker-1", "broker-2"), kept.single().brokers)
        assertTrue(kept.single().leftMillis in 3_000_000L..3_600_000L)
        two.down = true
        runCurrent()
        assertTrue(alice.box.clearRetained() is Outcome.Failure)
        val owed = alice.box.retainedDebts()
        assertEquals(setOf("broker-2"), owed.single().brokers)
        assertFalse(owed.toString().contains(owed.single().topic))

        // The process dies; the new one cannot derive today's topics (the sending tier needs an unlocked device).
        restart(alice, 51)
        alice.sendVault.failLoads = ErrorCode.CRYPTO_USER_AUTHENTICATION_REQUIRED
        two.down = false
        alice.fanout.reconnectNow()
        assertTrue("knowing nothing, it clears nothing", alice.box.clearRetained() is Outcome.Success)
        runCurrent()
        assertFalse(two.retained().isEmpty())
        alice.box.oweAgain(owed + RetainedDebt("not a topic", setOf("broker-2"), 1_000, false))
        assertEquals(1, alice.box.retainedDebts().size)
        assertTrue(alice.box.clearRetained() is Outcome.Success)
        runCurrent()
        assertTrue("nothing is retained anywhere", one.retained().isEmpty() && two.retained().isEmpty())
        assertTrue(alice.box.retainedDebts().isEmpty())
    }

    /** M1: a retained send whose clear its owner could not keep is refused before anything leaves. */
    @Test
    fun `nothing is retained when its owner cannot keep the clear`() = runTest {
        val hub = InMemorySignalingHub(backgroundScope)
        val (alice, _) = pair(hub)
        val refused = alice.box.send(location(), retainSeconds = 3_600) { false }
        assertEquals(ErrorCode.STORAGE_IO, (refused as Outcome.Failure).error.code)
        runCurrent()
        assertTrue(hub.published.isEmpty())
        assertTrue(hub.retained().isEmpty())
        assertTrue(alice.box.retainedDebts().isEmpty())
    }

    /** Security re-review L1: a wall clock moved forward never gives up a clear still owed. */
    @Test
    fun `a wall clock moved forward never forgets an owed clear`() = runTest {
        val one = InMemorySignalingHub(backgroundScope, seed = 3)
        val two = InMemorySignalingHub(backgroundScope, seed = 4)
        val (alice, _) = pair(listOf(one, two))
        val shifted = ShiftedClock(this)
        restart(alice, 52, shifted)
        alice.box.send(location(), retainSeconds = 3_600).value()
        runCurrent()
        two.down = true
        runCurrent()
        assertTrue(alice.box.clearRetained() is Outcome.Failure)
        val topic = alice.box.retainedDebts().single().topic
        // Two days on by the wall clock, a minute by the boot clock: the broker's own expiry has not passed.
        shifted.shift = 2 * DAY
        assertTrue(alice.box.clearRetained() is Outcome.Failure)
        assertTrue("still owed", alice.box.retainedDebts().any { it.topic == topic })
        two.down = false
        alice.fanout.reconnectNow()
        assertTrue(alice.box.clearRetained() is Outcome.Success)
        runCurrent()
        assertTrue(two.retained().isEmpty())
    }

    /** L1: topics still owed are never forgotten to make room; the retained send that needs the room is refused. */
    @Test
    fun `room is never made by forgetting a topic still owed`() = runTest {
        val one = InMemorySignalingHub(backgroundScope, seed = 3)
        val two = InMemorySignalingHub(backgroundScope, seed = 4)
        val (alice, _) = pair(listOf(one, two))
        two.down = true
        runCurrent()
        val set = alice.fanout.brokerSet
        val earlier = (0 until OWED_TOPICS).map { n -> RetainedDebt(topicText(n), setOf("broker-2"), HOUR, false, set) }
        alice.box.oweAgain(earlier)
        assertEquals(OWED_TOPICS, alice.box.retainedDebts().size)
        val full = alice.box.send(location(), retainSeconds = 3_600)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, (full as Outcome.Failure).error.code)
        runCurrent()
        val still = alice.box.retainedDebts().map { it.topic }.toSet()
        assertEquals("every one still owed", earlier.map { it.topic }.toSet(), still)
        assertTrue("nothing was retained", one.retained().isEmpty())
        // The broker comes back: the old topics are cleared, and the send then has room.
        two.down = false
        alice.fanout.reconnectNow()
        assertTrue(alice.box.clearRetained() is Outcome.Success)
        alice.box.send(location(), retainSeconds = 3_600).value()
        runCurrent()
        assertFalse(one.retained().isEmpty())
    }

    /**
     * Security re-review N3: broker ids are positional, so a clear kept under another broker list is owed by every
     * configured broker, not by whichever host "broker-2" names now.
     */
    @Test
    fun `a clear kept under another broker list is owed by every configured broker`() = runTest {
        val one = InMemorySignalingHub(backgroundScope, seed = 3)
        val two = InMemorySignalingHub(backgroundScope, seed = 4)
        val (alice, _) = pair(listOf(one, two))
        val topic = topicText(1)
        alice.box.oweAgain(listOf(RetainedDebt(topic, setOf("broker-2"), HOUR, false, "another list")))
        assertEquals(setOf("broker-1", "broker-2"), alice.box.retainedDebts().single().brokers)
        alice.box.oweAgain(listOf(RetainedDebt(topicText(2), setOf("broker-2"), HOUR, false, alice.fanout.brokerSet)))
        assertEquals(setOf("broker-2"), alice.box.retainedDebts().single { it.topic == topicText(2) }.brokers)
        assertTrue(alice.box.retainedDebts().all { it.brokerSet == alice.fanout.brokerSet })
    }

    @Test
    fun `the broker list fingerprint follows the endpoints, never naming them`() = runTest {
        val hub = InMemorySignalingHub(backgroundScope)
        fun fanout(vararg endpoints: String) = BrokerFanout(
            endpoints.mapIndexed { index, endpoint ->
                Broker("broker-${index + 1}", endpoint) { hub.transport("broker-${index + 1}") }
            },
            clock(),
            SeededRandomSource(1),
        )
        val first = fanout("a.example:8883", "b.example:8883").brokerSet
        assertEquals(first, fanout("a.example:8883", "b.example:8883").brokerSet)
        assertNotEquals("same ids, another host", first, fanout("a.example:8883", "c.example:8883").brokerSet)
        assertNotEquals("the same hosts, reordered", first, fanout("b.example:8883", "a.example:8883").brokerSet)
        assertEquals(32, first.length)
        assertFalse(first.contains("example"))
        assertEquals("Broker(broker-1)", Broker("broker-1", "a.example:8883") { hub.transport("x") }.toString())
    }

    /** The test scheduler's time, with a wall clock that can be moved on its own. */
    private class ShiftedClock(private val scope: TestScope) : NookClock {
        var shift = 0L

        override fun nowEpochMillis(): Long = START + scope.testScheduler.currentTime + shift

        override fun monotonicNanos(): Long = scope.testScheduler.currentTime * NANOS_PER_MILLI

        override fun bootElapsedMillis(): Long = scope.testScheduler.currentTime
    }

    private fun topicText(n: Int): String = "c".repeat(31) + "abcdefghijklmnopqrstuvwxyz234567"[n]

    private fun ByteArray.containsRun(run: ByteArray): Boolean =
        (0..size - run.size).any { start -> run.indices.all { this[start + it] == run[it] } }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private companion object {
        const val OWED_TOPICS = MAX_OWED_RETAINED
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        const val NANOS_PER_MILLI = 1_000_000L
        const val GENERATION = 7L
        const val START = FakeClock.DEFAULT_START_MILLIS
    }
}
