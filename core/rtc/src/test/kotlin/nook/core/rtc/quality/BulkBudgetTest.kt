package nook.core.rtc.quality

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The film's share of a call (ADR-076, rule 16): a background flow that fails toward its floor. */
class BulkBudgetTest {
    private fun healthy(budget: BulkBudget, from: Long, seconds: Int, rtt: Int = 40): Long {
        var now = from
        repeat(seconds) {
            now += 1_000
            budget.onSample(now, loss = 0.0, roundTripMs = rtt)
        }
        return now
    }

    @Test
    fun startsAtTheFloorAndGrowsWhileThePathIsHealthy() {
        val budget = BulkBudget()
        assertEquals("before any statistics", BulkBudget.MIN_BPS, budget.bps(0))
        val now = healthy(budget, 0, seconds = 1)
        assertEquals(BulkBudget.MIN_BPS * 125 / 100, budget.bps(now))
        val later = healthy(budget, now, seconds = 60)
        assertEquals("capped", BulkBudget.MAX_BPS, budget.bps(later))
    }

    @Test
    fun missingMeasuresLossOrALongRoundTripDropToTheFloor() {
        val budget = BulkBudget()
        var now = healthy(budget, 0, seconds = 30)
        assertTrue(budget.bps(now) > BulkBudget.MIN_BPS)
        now += 1_000
        budget.onSample(now, loss = null, roundTripMs = 40)
        assertEquals(BulkBudget.MIN_BPS, budget.bps(now))
        now = healthy(budget, now, seconds = 20)
        now += 1_000
        budget.onSample(now, loss = 0.0, roundTripMs = null)
        assertEquals(BulkBudget.MIN_BPS, budget.bps(now))
        now = healthy(budget, now, seconds = 20)
        now += 1_000
        budget.onSample(now, loss = 0.06, roundTripMs = 40)
        assertEquals(BulkBudget.MIN_BPS, budget.bps(now))
        now = healthy(budget, now, seconds = 20)
        now += 1_000
        budget.onSample(now, loss = 0.0, roundTripMs = BulkBudget.RTT_LIMIT_MS + 1)
        assertEquals(BulkBudget.MIN_BPS, budget.bps(now))
    }

    @Test
    fun queuingDelayHalvesTheBudget() {
        val budget = BulkBudget()
        var now = healthy(budget, 0, seconds = 30, rtt = 60)
        val before = budget.bps(now)
        now += 1_000
        budget.onSample(now, loss = 0.0, roundTripMs = 60 + BulkBudget.QUEUE_TARGET_MS + 1)
        assertEquals(before / 2, budget.bps(now))
        // Within the target above the base: it grows again.
        now += 1_000
        budget.onSample(now, loss = 0.0, roundTripMs = 60 + BulkBudget.QUEUE_TARGET_MS)
        assertEquals(before / 2 * 125 / 100, budget.bps(now))
    }

    @Test
    fun statisticsThatStopLeaveOnlyTheFloor() {
        val budget = BulkBudget()
        val now = healthy(budget, 0, seconds = 30)
        assertTrue(budget.bps(now + BulkBudget.STALE_MILLIS) > BulkBudget.MIN_BPS)
        assertEquals(BulkBudget.MIN_BPS, budget.bps(now + BulkBudget.STALE_MILLIS + 1))
        assertEquals("a clock that went back", BulkBudget.MIN_BPS, budget.bps(now - 1))
    }
}
