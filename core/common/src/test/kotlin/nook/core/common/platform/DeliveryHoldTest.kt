package nook.core.common.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeliveryHoldTest {
    private class Harness(scope: TestScope, var unlocked: Boolean = true) {
        var owed = false

        /** Moves on every probe unless [stalled]. */
        var stalled = false
        var progress = 0L
        var probes = 0
        private val clock = object : NookClock {
            override fun nowEpochMillis(): Long = scope.testScheduler.currentTime

            override fun monotonicNanos(): Long = scope.testScheduler.currentTime * NANOS

            override fun bootElapsedMillis(): Long = scope.testScheduler.currentTime
        }
        val hold = DeliveryHold(
            probe = {
                probes++
                if (!stalled) progress++
                Delivery(owed, progress)
            },
            clock = clock,
            scope = scope.backgroundScope,
            unlocked = { unlocked },
        )

        /** Leaves with something owed, and the keep-alive service confirms. */
        fun leaveDelivering(scope: TestScope) {
            owed = true
            hold.left()
            scope.runCurrent()
            hold.promoted()
        }
    }

    @Test
    fun `leaving holds at once and ends at the first probe when nothing is owed`() = runTest {
        val h = Harness(this)
        h.hold.left()
        assertTrue("held synchronously, before anything reads it", h.hold.holding.value)
        runCurrent()
        assertFalse(h.hold.holding.value)
        assertFalse("no service for a hold that found nothing", h.hold.delivering.value)
        assertEquals(1, h.probes)
    }

    @Test
    fun `no hold starts while storage is locked`() = runTest {
        val h = Harness(this, unlocked = false)
        h.owed = true
        h.hold.left()
        assertFalse(h.hold.holding.value)
        runCurrent()
        assertEquals(0, h.probes)
    }

    @Test
    fun `a hold lasts while delivery moves and ends after it settles`() = runTest {
        val h = Harness(this)
        h.leaveDelivering(this)
        assertTrue(h.hold.delivering.value)
        advanceTimeBy(30_000)
        assertTrue(h.hold.holding.value)
        h.owed = false
        advanceTimeBy(DeliveryHold.SETTLE_MILLIS - 1)
        assertTrue("a gap between two items does not end it", h.hold.holding.value)
        h.owed = true
        advanceTimeBy(DeliveryHold.SETTLE_MILLIS * 2)
        assertTrue(h.hold.holding.value)
        h.owed = false
        advanceTimeBy(DeliveryHold.SETTLE_MILLIS + DeliveryHold.PROBE_MILLIS)
        assertFalse(h.hold.holding.value)
        assertFalse(h.hold.delivering.value)
    }

    @Test
    fun `a hold whose delivery stops moving ends after the stall bound`() = runTest {
        val h = Harness(this)
        h.leaveDelivering(this)
        advanceTimeBy(20_000)
        h.stalled = true
        advanceTimeBy(DeliveryHold.STALL_MILLIS - DeliveryHold.PROBE_MILLIS)
        assertTrue(h.hold.holding.value)
        advanceTimeBy(DeliveryHold.PROBE_MILLIS * 2)
        assertFalse("an unacknowledging partner cannot stretch it", h.hold.holding.value)
    }

    @Test
    fun `a hold never outlasts the grace however much moves`() = runTest {
        val h = Harness(this)
        h.leaveDelivering(this)
        advanceTimeBy(DeliveryHold.GRACE_MILLIS - 1)
        assertTrue(h.hold.holding.value)
        advanceTimeBy(2)
        runCurrent()
        assertFalse(h.hold.holding.value)
        assertTrue(h.probes <= DeliveryHold.GRACE_MILLIS / DeliveryHold.PROBE_MILLIS + 1)
    }

    @Test
    fun `without the service's confirmation the hold ends, and at screen off`() = runTest {
        val h = Harness(this)
        h.owed = true
        h.hold.left()
        advanceTimeBy(DeliveryHold.PROMOTE_MILLIS - DeliveryHold.PROBE_MILLIS)
        assertTrue(h.hold.holding.value)
        advanceTimeBy(DeliveryHold.PROBE_MILLIS * 2)
        assertFalse("fails closed when Android refuses the service", h.hold.holding.value)

        h.hold.left()
        runCurrent()
        h.hold.screenOff()
        assertFalse("a sleeping phone runs no timer", h.hold.holding.value)

        h.leaveDelivering(this)
        h.hold.screenOff()
        assertTrue("a confirmed hold keeps the processor awake", h.hold.holding.value)
    }

    @Test
    fun `returning or an explicit end stops a hold at once`() = runTest {
        val h = Harness(this)
        h.leaveDelivering(this)
        advanceTimeBy(5_000)
        h.hold.returned()
        assertFalse(h.hold.holding.value)
        h.leaveDelivering(this)
        advanceTimeBy(5_000)
        h.hold.end()
        assertFalse(h.hold.holding.value)
        val probes = h.probes
        advanceTimeBy(10_000)
        assertEquals("no probe after the end", probes, h.probes)
    }

    @Test
    fun `leaving again keeps the running hold's deadline`() = runTest {
        val h = Harness(this)
        h.leaveDelivering(this)
        advanceTimeBy(DeliveryHold.GRACE_MILLIS / 2)
        h.hold.left()
        advanceTimeBy(DeliveryHold.GRACE_MILLIS / 2 + 1)
        runCurrent()
        assertFalse(h.hold.holding.value)
    }

    @Test
    fun `an old hold's end never ends a newer one`() = runTest {
        val h = Harness(this)
        h.leaveDelivering(this)
        advanceTimeBy(1_000)
        h.hold.returned()
        h.leaveDelivering(this)
        advanceTimeBy(DeliveryHold.GRACE_MILLIS - 2_000)
        assertTrue(h.hold.holding.value)
    }

    @Test
    fun `a failing probe counts as nothing owed`() = runTest {
        val hold = DeliveryHold(
            probe = { error("storage locked") },
            clock = object : NookClock {
                override fun nowEpochMillis(): Long = testScheduler.currentTime

                override fun monotonicNanos(): Long = testScheduler.currentTime * NANOS

                override fun bootElapsedMillis(): Long = testScheduler.currentTime
            },
            scope = backgroundScope,
            unlocked = { true },
        )
        hold.left()
        runCurrent()
        assertFalse(hold.holding.value)
    }

    private companion object {
        const val NANOS = 1_000_000L
    }

    /** Protocol review M2: a stop while the first probe runs never leaves the hold marked delivering. */
    @Test
    fun `a stop during the first probe never marks the ended hold delivering`() = runTest {
        val answer = CompletableDeferred<Delivery>()
        val hold = DeliveryHold(
            probe = { answer.await() },
            clock = object : NookClock {
                override fun nowEpochMillis(): Long = testScheduler.currentTime

                override fun monotonicNanos(): Long = testScheduler.currentTime * NANOS

                override fun bootElapsedMillis(): Long = testScheduler.currentTime
            },
            scope = backgroundScope,
            unlocked = { true },
        )
        hold.left()
        runCurrent()
        hold.returned()
        answer.complete(Delivery(owed = true, progress = 1))
        runCurrent()
        assertFalse(hold.delivering.value)
        assertFalse(hold.holding.value)
    }

    /** Security review round 3, M2: the power button pressed inside Nook turns the screen off before Nook leaves. */
    @Test
    fun `no hold starts while the screen is off`() = runTest {
        var probes = 0
        val hold = DeliveryHold(
            probe = {
                probes++
                Delivery(owed = true, progress = probes.toLong())
            },
            clock = testClock(),
            scope = backgroundScope,
            unlocked = { true },
            interactive = { false },
        )
        hold.left()
        runCurrent()
        assertFalse(hold.holding.value)
        assertEquals(0, probes)
    }

    /** Protocol review round 3, M2: a cancellation that is not the hold's own never leaves it held. */
    @Test
    fun `a probe that throws a foreign cancellation ends the hold`() = runTest {
        val hold = DeliveryHold(
            probe = { throw kotlinx.coroutines.CancellationException("foreign") },
            clock = testClock(),
            scope = backgroundScope,
            unlocked = { true },
        )
        hold.left()
        runCurrent()
        assertFalse(hold.holding.value)
        assertFalse(hold.delivering.value)
    }

    private fun TestScope.testClock() = object : NookClock {
        override fun nowEpochMillis(): Long = testScheduler.currentTime

        override fun monotonicNanos(): Long = testScheduler.currentTime * NANOS

        override fun bootElapsedMillis(): Long = testScheduler.currentTime
    }
}
