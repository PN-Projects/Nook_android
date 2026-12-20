package nook.core.common

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.collections.LruCache
import nook.core.common.egress.EgressEndpoint
import nook.core.common.egress.EgressPolicy
import nook.core.common.egress.EgressPurpose
import nook.core.common.error.ErrorCode
import nook.core.common.error.SafeValue
import nook.core.common.error.toError
import nook.core.common.id.TimeSortableId
import nook.core.common.log.AddressKind
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogTag
import nook.core.common.log.Redact
import nook.core.common.log.formatLogLine
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.ratelimit.PoisonCounter
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.common.result.getOrNull
import nook.core.common.retry.RetryPolicy
import nook.core.common.retry.retrying
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CommonUtilitiesTest {

    private val config = PropTestConfig(seed = 7_777L, iterations = 500)

    @Test
    fun `time sortable id round trips through text and bytes`() = runTest {
        checkAll(config, Arb.long(0L, (1L shl 48) - 1), Arb.long(), Arb.long()) { millis, a, b ->
            val id = TimeSortableId((millis shl 16) or (a and 0xFFFF), b)
            assertEquals(Outcome.Success(id), TimeSortableId.parse(id.toString()))
            assertEquals(Outcome.Success(id), TimeSortableId.fromBytes(id.toBytes()))
            assertEquals(millis, id.epochMillis)
        }
    }

    @Test
    fun `time sortable id text order matches creation order`() = runTest {
        checkAll(config, Arb.long(0L, (1L shl 47)), Arb.long(1L, 1_000_000L)) { first, gap ->
            val early = TimeSortableId(first shl 16, -1L)
            val late = TimeSortableId((first + gap) shl 16, 0L)
            assertTrue(early < late)
            assertTrue(early.toString() < late.toString())
        }
    }

    @Test
    fun `time sortable id parser is total`() = runTest {
        checkAll(config, Arb.string(0..40)) { text ->
            // Must return a value or a typed error, never throw.
            val parsed = TimeSortableId.parse(text)
            if (parsed is Outcome.Failure) assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, parsed.error.code)
        }
        assertTrue(TimeSortableId.parse("8" + "0".repeat(25)) is Outcome.Failure) // above 128 bits
        assertTrue(TimeSortableId.fromBytes(ByteArray(15)) is Outcome.Failure)
    }

    @Test
    fun `retry uses capped full jitter and stops on non retryable errors`() = runTest {
        val clock = ManualClock()
        val sleeps = mutableListOf<Duration>()
        val policy = RetryPolicy(
            maxAttempts = 5,
            initialDelay = 100.milliseconds,
            maxDelay = 300.milliseconds,
            maxElapsed = 60.seconds
        )
        var calls = 0
        val result = retrying(
            policy,
            clock,
            MaxRandom,
            sleep = {
                sleeps += it
                clock.nanos += it.inWholeNanoseconds
            }
        ) {
            calls++
            Outcome.Failure(ErrorCode.NETWORK_TIMEOUT.toError())
        }
        assertEquals(5, calls)
        // MaxRandom always picks the top of the jitter window: 100, 200, 300 (capped), 300.
        assertEquals(listOf(100, 200, 300, 300).map { it.milliseconds }, sleeps)
        val error = (result as Outcome.Failure).error
        assertEquals(SafeValue.IntValue(5), error.context["attempts"])

        calls = 0
        retrying(policy, clock, MaxRandom, sleep = {}) {
            calls++
            Outcome.Failure(ErrorCode.SIGNALING_SIGNATURE_INVALID.toError())
        }
        assertEquals("non-retryable errors are never retried", 1, calls)
    }

    @Test
    fun `retry respects the elapsed time budget`() = runTest {
        val clock = ManualClock()
        val policy = RetryPolicy(
            maxAttempts = 100,
            initialDelay = 1.seconds,
            maxDelay = 1.seconds,
            maxElapsed = 3.seconds
        )
        var calls = 0
        retrying(policy, clock, MaxRandom, sleep = { clock.nanos += it.inWholeNanoseconds }) {
            calls++
            Outcome.Failure(ErrorCode.NETWORK_UNAVAILABLE.toError())
        }
        assertEquals(4, calls)
    }

    @Test
    fun `egress policy allows only configured endpoints for their purpose`() {
        val policy = EgressPolicy(setOf(EgressEndpoint("Broker.HiveMQ.com.", 8883, EgressPurpose.Broker)))
        assertTrue(policy.authorize("broker.hivemq.com", 8883, EgressPurpose.Broker).isSuccess)
        assertFalse(policy.authorize("broker.hivemq.com", 1883, EgressPurpose.Broker).isSuccess)
        assertFalse(policy.authorize("broker.hivemq.com", 8883, EgressPurpose.Stun).isSuccess)
        val denied = policy.authorize("tracker.example.com", 443, EgressPurpose.Broker)
        assertEquals(ErrorCode.NETWORK_EGRESS_DENIED, (denied as Outcome.Failure).error.code)
        assertEquals(3L, policy.denied)
        policy.update(emptySet())
        assertFalse(policy.authorize("broker.hivemq.com", 8883, EgressPurpose.Broker).isSuccess)
    }

    @Test
    fun `egress authorization is total and returns the checked endpoint`() = runTest {
        val policy = EgressPolicy(setOf(EgressEndpoint("broker.emqx.io", 8883, EgressPurpose.Broker)))
        val granted = policy.authorize(" BROKER.emqx.IO. ", 8883, EgressPurpose.Broker).getOrNull()
        assertEquals("broker.emqx.io", granted?.host)
        assertEquals(8883, granted?.port)
        // Invalid ports and non-ASCII look-alike hosts are denied, never thrown.
        listOf(0, -1, 65_536, Int.MIN_VALUE, Int.MAX_VALUE).forEach { port ->
            assertFalse(policy.authorize("broker.emqx.io", port, EgressPurpose.Broker).isSuccess)
        }
        assertFalse(policy.authorize("broker.emqx.\u0131o", 8883, EgressPurpose.Broker).isSuccess)
        assertFalse(policy.authorize("", 8883, EgressPurpose.Broker).isSuccess)
        checkAll(PropTestConfig(seed = 11), Arb.string(0, 300), Arb.int()) { host, port ->
            policy.authorize(host, port, EgressPurpose.Broker)
        }
    }

    @Test
    fun `lru cache reports replaced values so owners can zero them`() {
        val evicted = mutableListOf<String>()
        val cache = LruCache<String, String>(maxWeight = 4, onEvict = { _, value -> evicted += value })
        cache.put("k", "old")
        cache.put("k", "new")
        assertEquals(listOf("old"), evicted)
        assertEquals("new", cache["k"])
    }

    @Test
    fun `token bucket enforces burst and sustained rate`() {
        val bucket = TokenBucket(ratePerSecond = 8.0, burst = 20, startNanos = 0)
        val burst = (1..30).count { bucket.tryAcquire(0) }
        assertEquals(20, burst)
        val afterOneSecond = (1..30).count { bucket.tryAcquire(1_000_000_000L) }
        assertEquals(8, afterOneSecond)
        assertFalse("time going backwards grants nothing", bucket.tryAcquire(0))
    }

    @Test
    fun `poison counter trips only within the window`() {
        val counter = PoisonCounter(threshold = 3, windowNanos = 1_000)
        assertFalse(counter.strike(0))
        assertFalse(counter.strike(10))
        assertTrue(counter.strike(20))
        assertFalse("window resets", counter.strike(5_000))
    }

    @Test
    fun `redaction never reveals any part of an address`() {
        assertEquals(AddressKind.Ipv4, Redact.addressKind("203.0.113.7:3478"))
        assertEquals(AddressKind.Ipv6, Redact.addressKind("2001:db8::1"))
        assertEquals(AddressKind.Hostname, Redact.addressKind("relay.example.net"))
        val line = formatLogLine(LogEvent.of("ice.candidate"), listOf(LogField.address("remote", "10.0.0.1")))
        assertEquals("ice.candidate remote=Ipv4", line)
    }

    @Test
    fun `log identifiers that could carry content are replaced`() = runTest {
        assertEquals(LogEvent.INVALID, LogEvent.of("peer 10.0.0.1 said hi").name)
        assertEquals(LogEvent.INVALID, LogEvent.of("ip.10.0.0.1").name)
        assertEquals(LogEvent.INVALID, LogEvent.of("peer.broker.hivemq.com").name)
        assertEquals(LogTag.INVALID, LogTag.of("tag with spaces").name)
        assertEquals("ok.event invalidKey=1", formatLogLine(LogEvent.of("ok.event"), listOf(LogField.Number("a b", 1))))
        checkAll(PropTestConfig(seed = 7), Arb.string(0, 64)) { raw ->
            val event = LogEvent.of(raw).name
            assertTrue(event == LogEvent.INVALID || event == raw)
            assertFalse(Regex("""\d+\.\d+\.\d+\.\d+""").containsMatchIn(event))
        }
    }

    private class ManualClock : NookClock {
        var nanos = 0L
        override fun nowEpochMillis(): Long = nanos / 1_000_000
        override fun monotonicNanos(): Long = nanos
        override fun bootElapsedMillis(): Long = nanos / 1_000_000
    }

    /** Always returns the maximum value in range so jitter is observable. */
    private object MaxRandom : SecureRandomSource {
        override fun nextBytes(size: Int) = ByteArray(size)
        override fun fill(target: ByteArray) = Unit
        override fun nextLong(): Long = Long.MAX_VALUE
        override fun nextLong(bound: Long): Long = bound - 1
    }
}
