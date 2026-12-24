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

    @Test
    fun aQuietSessionNeedsNoLossFigureAndStartsHigher() {
        // ADR-080: a quiet session has no media, so no loss is ever reported; that must not pin the film to the floor.
        val budget = BulkBudget(BulkBudget.Profile.Quiet)
        assertEquals("before any statistics", BulkBudget.QUIET_FLOOR_BPS, budget.bps(0))
        budget.onSample(1_000, loss = null, roundTripMs = 40)
        assertEquals(BulkBudget.QUIET_START_BPS * BulkBudget.QUIET_RAMP_PERCENT / 100, budget.bps(1_000))
        budget.onSample(2_000, loss = null, roundTripMs = null)
        assertEquals("no round trip: the floor", BulkBudget.QUIET_FLOOR_BPS, budget.bps(2_000))
    }

    @Test
    fun aQuietSessionGrowsOnlyOnFreshRoundTrips() {
        val budget = BulkBudget(BulkBudget.Profile.Quiet)
        budget.onSample(1_000, loss = null, roundTripMs = 40)
        val once = budget.bps(1_000)
        // The same consent-check answer read again: the budget stays current but does not grow.
        budget.onSample(2_000, loss = null, roundTripMs = 40, fresh = false)
        budget.onSample(3_000, loss = null, roundTripMs = 40, fresh = false)
        assertEquals(once, budget.bps(3_000))
        budget.onSample(4_000, loss = null, roundTripMs = 40)
        assertEquals(once * BulkBudget.QUIET_RAMP_PERCENT / 100, budget.bps(4_000))
    }

    @Test
    fun aQuietSessionYieldsToQueuingButNotToDistance() {
        val budget = BulkBudget(BulkBudget.Profile.Quiet)
        var now = 0L
        // Between distant continents: a 320 ms base round trip is not congestion and still grows.
        repeat(5) {
            now += 1_000
            budget.onSample(now, loss = null, roundTripMs = 320)
        }
        val grown = budget.bps(now)
        assertTrue(grown > BulkBudget.QUIET_START_BPS)
        // The film fills a queue: 101 ms above the base halves it, and repeated halving stops at the floor.
        now += 1_000
        budget.onSample(now, loss = null, roundTripMs = 320 + BulkBudget.QUIET_QUEUE_TARGET_MS + 1)
        assertEquals(grown / 2, budget.bps(now))
        var reachedFloor = false
        repeat(10) {
            now += 1_000
            budget.onSample(now, loss = null, roundTripMs = 2_000)
            if (budget.bps(now) == BulkBudget.QUIET_FLOOR_BPS) reachedFloor = true
        }
        assertTrue("held at the floor first", reachedFloor)
        // Still queuing at the floor: an uplink slower than the floor; the film waits at the starved rate.
        assertEquals(BulkBudget.QUIET_STARVED_BPS, budget.bps(now))
        now += 1_000
        budget.onSample(now, loss = null, roundTripMs = 320)
        assertEquals(
            "a clear path grows again",
            BulkBudget.QUIET_STARVED_BPS * BulkBudget.QUIET_RAMP_PERCENT / 100,
            budget.bps(now),
        )
    }

    @Test
    fun aQuietSessionBacksOffWhenNoFreshRoundTripArrives() {
        // Protocol review 1: consent answers stuck behind the film's queue are the congestion signal, not "no change".
        val budget = BulkBudget(BulkBudget.Profile.Quiet)
        var now = 0L
        repeat(10) {
            now += 1_000
            budget.onSample(now, loss = null, roundTripMs = 40)
        }
        val peak = budget.bps(now)
        repeat((BulkBudget.FRESH_LIMIT_MILLIS / 1_000).toInt()) {
            now += 1_000
            budget.onSample(now, loss = null, roundTripMs = 40, fresh = false)
        }
        assertEquals("held within the limit", peak, budget.bps(now))
        now += 1_000
        budget.onSample(now, loss = null, roundTripMs = 40, fresh = false)
        assertEquals("halved past it", peak / 2, budget.bps(now))
        repeat(30) {
            now += 1_000
            budget.onSample(now, loss = null, roundTripMs = 40, fresh = false)
        }
        assertEquals("down to the starved rate", BulkBudget.QUIET_STARVED_BPS, budget.bps(now))
    }

    @Test
    fun missingDataNeverRaisesAStarvedBudget() {
        // Re-review N2: no measurement, or statistics that stopped, must never mean sending more.
        val budget = BulkBudget(BulkBudget.Profile.Quiet)
        var now = 0L
        repeat(20) {
            now += 1_000
            budget.onSample(now, loss = null, roundTripMs = 40, fresh = false)
        }
        assertEquals(BulkBudget.QUIET_STARVED_BPS, budget.bps(now))
        now += 1_000
        budget.onSample(now, loss = null, roundTripMs = null)
        assertEquals("a missing round trip", BulkBudget.QUIET_STARVED_BPS, budget.bps(now))
        assertEquals("stopped statistics", BulkBudget.QUIET_STARVED_BPS, budget.bps(now + 10_000))
        // The path back after an outage: the backing off measured the outage, so the budget grows from the floor.
        budget.recovered()
        now += 1_000
        budget.onSample(now, loss = null, roundTripMs = 40)
        assertEquals(BulkBudget.QUIET_FLOOR_BPS * BulkBudget.QUIET_RAMP_PERCENT / 100, budget.bps(now))
    }

    @Test
    fun aNewPathForgetsTheOldBaseRoundTrip() {
        // Protocol review 3: after a move to a longer path, its round trip is its base, not a queue.
        val budget = BulkBudget(BulkBudget.Profile.Quiet)
        var now = 0L
        repeat(5) {
            now += 1_000
            budget.onSample(now, loss = null, roundTripMs = 40)
        }
        val before = budget.bps(now)
        budget.newPath()
        now += 1_000
        budget.onSample(now, loss = null, roundTripMs = 250)
        assertEquals(before * BulkBudget.QUIET_RAMP_PERCENT / 100, budget.bps(now))
    }

    @Test
    fun aCallBudgetIsUnchangedByTheQuietRules() {
        val budget = BulkBudget()
        var now = 0L
        repeat(20) {
            now += 1_000
            budget.onSample(now, loss = 0.0, roundTripMs = 2_000)
        }
        assertEquals("a call's floor is its starved rate", BulkBudget.MIN_BPS, budget.bps(now))
    }
}
