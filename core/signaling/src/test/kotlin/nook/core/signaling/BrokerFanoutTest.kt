@file:OptIn(ExperimentalCoroutinesApi::class)

package nook.core.signaling

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.text.Base32
import nook.core.testing.InMemorySignalingHub
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrokerFanoutTest {
    private val topicA = topic(1)
    private val topicB = topic(2)
    private val topicC = topic(3)

    private class Rig(val hubs: List<InMemorySignalingHub>, val sender: BrokerFanout, val receiver: BrokerFanout)

    private fun topic(seed: Int) = Topic.parse(Base32.encode(ByteArray(20) { (seed * 31 + it).toByte() }))!!

    private fun TestScope.rig(brokers: Int = 3, receiverConfig: FanoutConfig = FanoutConfig()): Rig {
        val clock = SchedulerClock(testScheduler)
        val hubs = List(brokers) { InMemorySignalingHub(backgroundScope, seed = it.toLong()) }
        val sender = BrokerFanout(hubs.mapIndexed { i, hub -> hub.broker("broker-$i") }, clock, SeededRandomSource(1))
        val receiver = BrokerFanout(
            hubs.mapIndexed { i, hub -> hub.broker("broker-$i") },
            clock,
            SeededRandomSource(2),
            receiverConfig,
        )
        sender.start(backgroundScope)
        receiver.start(backgroundScope)
        return Rig(hubs, sender, receiver)
    }

    private fun TestScope.collect(subscription: BrokerFanout.Subscription): MutableList<InboundFrame> {
        val got = mutableListOf<InboundFrame>()
        backgroundScope.launch { subscription.frames.collect { got += it } }
        return got
    }

    @Test
    fun `a frame published to every broker is delivered once, and only to matching subscriptions`() = runTest {
        val rig = rig()
        val outbound = rig.sender.subscribe(setOf(topicC)).value()
        val gotA = collect(rig.receiver.subscribe(setOf(topicA)).value())
        val gotB = collect(rig.receiver.subscribe(setOf(topicB)).value())
        runCurrent()
        assertTrue(rig.sender.health.value.all { it.state == BrokerState.Connected })
        outbound.publish(topicA, byteArrayOf(1, 2, 3)).value()
        runCurrent()
        assertEquals(1, gotA.size)
        assertEquals(0, gotB.size)
        assertEquals(3, rig.sender.health.value.sumOf { it.published })
        assertEquals(2, rig.receiver.health.value.sumOf { it.duplicates })
    }

    @Test
    fun `each subscription has its own connections, which never change topics`() = runTest {
        val rig = rig(brokers = 1)
        val first = rig.receiver.subscribe(setOf(topicA)).value()
        val second = rig.receiver.subscribe(setOf(topicB, topicC)).value()
        runCurrent()
        val sets = rig.hubs[0].liveTopicSets().toSet()
        assertEquals("no connection holds topics of two subscriptions", setOf(first.topics, second.topics), sets)
        first.close()
        runCurrent()
        assertEquals(listOf(second.topics), rig.hubs[0].liveTopicSets())
        val third = rig.receiver.subscribe(setOf(topicA)).value()
        runCurrent()
        assertEquals("a new subscription opens a new connection", 3, rig.hubs[0].connectionsOpened)
        assertEquals(2, rig.hubs[0].liveTopicSets().size)
        third.close()
    }

    @Test
    fun `a down broker is cooled down by the breaker while the others carry traffic, and recovers`() = runTest {
        val rig = rig()
        val outbound = rig.sender.subscribe(setOf(topicC)).value()
        val got = collect(rig.receiver.subscribe(setOf(topicA)).value())
        runCurrent()
        rig.hubs[0].down = true
        advanceTimeBy(5_000)
        assertTrue(rig.sender.health.value[0].state in setOf(BrokerState.Backoff, BrokerState.CircuitOpen))
        outbound.publish(topicA, byteArrayOf(9)).value()
        runCurrent()
        assertEquals(1, got.size)
        assertEquals(BrokerState.CircuitOpen, rig.sender.health.value[0].state)

        rig.hubs[0].down = false
        rig.sender.reconnectNow()
        rig.receiver.reconnectNow()
        runCurrent()
        assertEquals(BrokerState.Connected, rig.sender.health.value[0].state)
        assertEquals(BrokerState.Connected, rig.receiver.health.value[0].state)
    }

    @Test
    fun `a reconnect request resets back-off earned during an outage (security review M3)`() = runTest {
        val rig = rig(brokers = 1)
        rig.receiver.subscribe(setOf(topicA)).value()
        runCurrent()
        rig.hubs[0].down = true
        // Ten minutes down: the back-off and breaker have escalated to their caps.
        advanceTimeBy(600_000)
        // The phone joins a new network, but the broker answers only a second later.
        rig.receiver.reconnectNow()
        runCurrent()
        advanceTimeBy(1_000)
        rig.hubs[0].down = false
        // Without the reset the next try would follow the outage's back-off (up to a minute, or the breaker's
        // five-minute cap). With it, the worst case is the breaker's base cool-down after three fast failures.
        advanceTimeBy(BASE_COOLDOWN_MILLIS + 2_000)
        assertEquals(BrokerState.Connected, rig.receiver.health.value[0].state)
    }

    @Test
    fun `a subscription closed during the breaker's trial does not leave the broker refused for the others (E2E)`() =
        runTest {
            val hub = InMemorySignalingHub(backgroundScope, seed = 0)
            var hang = false
            val fanout = BrokerFanout(
                listOf(
                    Broker("broker-0") {
                        val inner = hub.transport("broker-0")
                        object : SignalingTransport by inner {
                            override suspend fun connect() = if (hang) awaitCancellation() else inner.connect()
                        }
                    },
                ),
                SchedulerClock(testScheduler),
                SeededRandomSource(3),
            )
            fanout.start(backgroundScope)
            val first = fanout.subscribe(setOf(topicA)).value()
            runCurrent()
            hub.down = true
            // Three fast failures open the breaker.
            advanceTimeBy(5_000)
            assertEquals(BrokerState.CircuitOpen, fanout.health.value[0].state)
            // The broker is back, but the half-open trial taken by the first subscription hangs in its connect.
            hub.down = false
            hang = true
            advanceTimeBy(BASE_COOLDOWN_MILLIS + 1_000)
            val second = fanout.subscribe(setOf(topicB)).value()
            runCurrent()
            // The first subscription closes mid-trial (a cancelled invitation's publisher finishing).
            first.close()
            hang = false
            advanceTimeBy(2_000)
            assertEquals(BrokerState.Connected, fanout.health.value[0].state)
            assertEquals(BrokerState.Connected, second.stateOf(0))
        }

    @Test
    fun `with every broker down publishing fails fast with a typed error`() = runTest {
        val rig = rig(brokers = 2)
        val outbound = rig.sender.subscribe(setOf(topicC)).value()
        runCurrent()
        rig.hubs.forEach { it.down = true }
        runCurrent()
        assertEquals(ErrorCode.SIGNALING_ALL_BROKERS_DOWN, outbound.publish(topicA, byteArrayOf(1)).code())
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            outbound.publish(topicA, ByteArray(SignalingEnvelope.MAX_FRAME_SIZE + 1)).code(),
        )
    }

    @Test
    fun `floods are rate limited per broker and oversize frames are dropped`() = runTest {
        val rig = rig(brokers = 1)
        val got = collect(rig.receiver.subscribe(setOf(topicA)).value())
        runCurrent()
        repeat(200) { rig.hubs[0].inject(topicA, byteArrayOf((it shr 8).toByte(), it.toByte())) }
        rig.hubs[0].inject(topicA, ByteArray(SignalingEnvelope.MAX_FRAME_SIZE + 1))
        runCurrent()
        val health = rig.receiver.health.value[0]
        // The transport buffer keeps the newest 64 frames; the token bucket then admits its burst of 50 and drops the
        // rest (no virtual time passes, so nothing refills). The oversize frame is dropped before any work.
        assertEquals(50, got.size)
        assertEquals(50L, health.received)
        assertTrue(health.dropped >= 14)
    }

    @Test
    fun `a copy dropped while the consumer stalls never suppresses a later copy from another broker`() = runTest {
        // Capacity 3 over 3 brokers: each broker may hold one undelivered frame.
        val rig = rig(receiverConfig = FanoutConfig(subscriptionCapacity = 3))
        val subscription = rig.receiver.subscribe(setOf(topicA)).value()
        runCurrent()
        val first = byteArrayOf(1)
        val second = byteArrayOf(2)
        rig.hubs[0].inject(topicA, first)
        rig.hubs[0].inject(topicA, second) // broker 0's share is full: dropped, and not remembered
        rig.hubs[1].inject(topicA, second) // so the copy from broker 1 is delivered
        rig.hubs[2].inject(topicA, second) // and the one from broker 2 is a duplicate
        runCurrent()
        val health = rig.receiver.health.value
        assertEquals(1L, health[0].dropped)
        assertEquals(1L, health[2].duplicates)
        val got = collect(subscription)
        runCurrent()
        assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), got.map { it.payload.toList() })
    }

    @Test
    fun `one flooding broker cannot crowd out frames from the others`() = runTest {
        val rig = rig(brokers = 2)
        val subscription = rig.receiver.subscribe(setOf(topicA)).value()
        runCurrent()
        repeat(40) { rig.hubs[0].inject(topicA, byteArrayOf(0x55, it.toByte())) }
        rig.hubs[1].inject(topicA, byteArrayOf(0x7A))
        runCurrent()
        assertEquals("broker 0 holds at most its share of 32", 8L, rig.receiver.health.value[0].dropped)
        val got = collect(subscription)
        runCurrent()
        assertTrue(got.any { it.payload.contentEquals(byteArrayOf(0x7A)) })
        assertEquals(33, got.size)
    }

    @Test
    fun `subscriptions and topics are bounded`() = runTest {
        val rig = rig(brokers = 1)
        val subs = List(FanoutConfig().maxSubscriptions) { rig.receiver.subscribe(setOf(topic(10 + it))).value() }
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, rig.receiver.subscribe(setOf(topicA)).code())
        subs.last().close()
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, rig.receiver.subscribe(emptySet()).code())
        val many = (0 until 5).map { topic(40 + it) }.toSet()
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, rig.receiver.subscribe(many).code())
        assertTrue(rig.receiver.subscribe(setOf(topicA)).isSuccess)
        rig.receiver.stop()
        assertTrue(rig.receiver.health.value.all { it.state == BrokerState.Stopped })
        assertEquals(emptyList<InboundFrame>(), subs[0].frames.toList())
        assertEquals(ErrorCode.SIGNALING_ALL_BROKERS_DOWN, rig.receiver.subscribe(setOf(topicB)).code())
    }

    private companion object {
        const val BASE_COOLDOWN_MILLIS = 15_000L
    }
}
