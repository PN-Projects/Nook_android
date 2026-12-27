@file:OptIn(ExperimentalCoroutinesApi::class)

package nook.core.signaling

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SignalingMessage
import nook.core.testing.ChaosProfile
import nook.core.testing.InMemorySignalingHub
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M2 acceptance (ROADMAP.md): two in-process phones exchange signed, sealed signaling through three in-memory
 * brokers under the chaos profiles of TESTING_STRATEGY.md section 3, and replays and forgeries are rejected.
 * Deterministic: seeded randomness and virtual time.
 */
class SignalingIntegrationTest {
    private class Pair(
        val alice: Phone,
        val bob: Phone,
        val hubs: List<InMemorySignalingHub>,
        val received: Map<String, MutableList<VerifiedSignal>>
    )

    private fun TestScope.pair(profile: ChaosProfile, seed: Long = 1): Pair {
        val couple = Couple(seed)
        val clock = SchedulerClock(testScheduler)
        val hubs = List(3) { InMemorySignalingHub(backgroundScope, seed = seed * 10 + it, profile = profile) }
        val alice =
            Phone(
                couple.aliceKeyring(),
                couple.relationship,
                hubs.mapIndexed { i, h -> h.broker("broker-$i") },
                clock,
                SeededRandomSource(seed + 100)
            )
        val bob =
            Phone(
                couple.bobKeyring(),
                couple.relationship,
                hubs.mapIndexed { i, h -> h.broker("broker-$i") },
                clock,
                SeededRandomSource(seed + 200)
            )
        alice.start(backgroundScope)
        bob.start(backgroundScope)
        val received = mapOf("alice" to mutableListOf<VerifiedSignal>(), "bob" to mutableListOf())
        backgroundScope.launch { alice.channel.incoming.collect { received.getValue("alice") += it } }
        backgroundScope.launch { bob.channel.incoming.collect { received.getValue("bob") += it } }
        runCurrent()
        return Pair(alice, bob, hubs, received)
    }

    private fun candidate(index: Int) = SignalingMessage.Candidates(listOf(IceCandidate("0", 0, "candidate:$index")))

    private fun indexOf(signal: VerifiedSignal): Int {
        val message = (signal.signal as DecodedSignal.Message).message as SignalingMessage.Candidates
        return message.candidates[0].line.substringAfter(':').toInt()
    }

    private suspend fun TestScope.exchange(pair: Pair, count: Int) {
        val nonce = SessionNonce.random(SeededRandomSource(count.toLong()))
        repeat(count) { index ->
            assertTrue(pair.alice.channel.send(candidate(index), nonce).isSuccess)
            assertTrue(pair.bob.channel.send(candidate(1000 + index), nonce).isSuccess)
            advanceTimeBy(100)
        }
        advanceTimeBy(5_000)
    }

    private fun assertExactlyOnce(pair: Pair, count: Int, allowedLoss: Int) {
        val atBob = pair.received.getValue("bob").map(::indexOf)
        val atAlice = pair.received.getValue("alice").map(::indexOf)
        assertEquals("no duplicates reach the application", atBob.toSet().size, atBob.size)
        assertEquals("no duplicates reach the application", atAlice.toSet().size, atAlice.size)
        assertTrue(
            "bob got ${atBob.size} of $count",
            atBob.size >= count - allowedLoss && atBob.all { it in 0 until count }
        )
        assertTrue(
            "alice got ${atAlice.size} of $count",
            atAlice.size >= count - allowedLoss && atAlice.all { it in 1000 until 1000 + count }
        )
    }

    @Test
    fun `a refusal recorded for a code read by hand counts as a broker frame's would`() = runTest {
        val pair = pair(ChaosProfile.Normal, seed = 5)
        pair.bob.channel.recordRejected(ErrorCode.SIGNALING_REPLAY_REJECTED)
        pair.bob.channel.recordRejected(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID)
        val stats = pair.bob.channel.stats.value
        assertEquals(1L, stats.rejected[ErrorCode.SIGNALING_REPLAY_REJECTED])
        assertEquals(1L, stats.rejected[ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID])
        // ADR-116 review L-3: a partner-signed code that fails to open is a security event, as on a broker.
        assertEquals(1L, stats.securityEvents)
    }

    @Test
    fun `normal and slow networks deliver everything exactly once`() = runTest {
        listOf(ChaosProfile.Normal, ChaosProfile.Slow).forEachIndexed { i, profile ->
            val pair = pair(profile, seed = 10L + i)
            exchange(pair, count = 30)
            assertExactlyOnce(pair, count = 30, allowedLoss = 0)
        }
    }

    @Test
    fun `loss, jitter, reordering and duplication never duplicate and rarely lose across three brokers`() = runTest {
        listOf(ChaosProfile.Loss5, ChaosProfile.Loss10, ChaosProfile.Messy).forEachIndexed { i, profile ->
            val pair = pair(profile, seed = 20L + i)
            exchange(pair, count = 30)
            // Losing a frame needs all three brokers to drop it (at most 0.1 percent per frame at 10 percent loss).
            assertExactlyOnce(pair, count = 30, allowedLoss = 1)
            assertEquals(0L, pair.bob.channel.stats.value.rejected.values.sum())
        }
    }

    @Test
    fun `replayed and forged frames from a hostile broker never reach the application`() = runTest {
        val pair = pair(ChaosProfile.Normal, seed = 30)
        exchange(pair, count = 5)
        val captured = pair.hubs[0].published.toList()
        assertTrue(captured.isNotEmpty())
        val before = pair.received.getValue("bob").size + pair.received.getValue("alice").size
        // Replays: identical frames are dropped as duplicates or rejected by the counter window.
        captured.forEach { (topic, frame) -> pair.hubs[1].inject(topic, frame) }
        // Forgeries: one flipped byte anywhere in a real frame.
        captured.forEachIndexed { i, (topic, frame) ->
            val at = (i * 37) % frame.size
            val forged = frame.copyOf().also { it[at] = (it[at].toInt() xor 0x40).toByte() }
            pair.hubs[2].inject(topic, forged)
        }
        advanceTimeBy(1_000)
        val after = pair.received.getValue("bob").size + pair.received.getValue("alice").size
        assertEquals(before, after)
        val rejected = pair.bob.channel.stats.value.rejected.values.sum() +
            pair.alice.channel.stats.value.rejected.values.sum()
        assertEquals("every forgery is counted", captured.size.toLong(), rejected)
    }

    @Test
    fun `a 20 second outage of every broker fails fast, then recovers`() = runTest {
        val pair = pair(ChaosProfile.Normal, seed = 40)
        val nonce = SessionNonce.random(SeededRandomSource(1))
        pair.hubs.forEach { it.down = true }
        advanceTimeBy(1_000)
        assertEquals(
            ErrorCode.SIGNALING_ALL_BROKERS_DOWN,
            pair.alice.channel.send(SignalingMessage.Nudge, nonce).code()
        )
        advanceTimeBy(19_000)
        pair.hubs.forEach { it.down = false }
        // Without a network-change signal, the breakers' cool-down bounds recovery (15 s doubling, ADR-041).
        advanceTimeBy(60_000)
        assertTrue(pair.alice.fanout.health.value.all { it.state == BrokerState.Connected })
        exchange(pair, count = 3)
        assertExactlyOnce(pair, count = 3, allowedLoss = 0)
    }

    @Test
    fun `topics rotate across UTC midnight without losing frames`() = runTest {
        val pair = pair(ChaosProfile.Slow, seed = 50)
        val nonce = SessionNonce.random(SeededRandomSource(2))
        // The scheduler clock starts at midnight UTC; move to 30 seconds before the next one.
        advanceTimeBy(UtcDays.MILLIS_PER_DAY - 30_000)
        pair.received.values.forEach { it.clear() }
        repeat(6) { index ->
            pair.alice.channel.send(candidate(index), nonce)
            advanceTimeBy(10_000)
        }
        advanceTimeBy(5_000)
        assertEquals((0 until 6).toList(), pair.received.getValue("bob").map(::indexOf).sorted())
    }
}
