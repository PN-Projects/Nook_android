package nook.core.common.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkChangeGateTest {
    @Test
    fun `the first network reconnects, and becoming validated reconnects once more`() {
        val gate = NetworkChangeGate()
        assertFalse(gate.online)
        assertTrue(gate.onCapabilities(1, hasInternet = true, isValidated = false))
        assertTrue(gate.online)
        assertFalse(gate.onCapabilities(1, hasInternet = true, isValidated = false))
        assertTrue(gate.onCapabilities(1, hasInternet = true, isValidated = true))
        // Already validated: capability noise does not reconnect.
        assertFalse(gate.onCapabilities(1, hasInternet = true, isValidated = true))
    }

    @Test
    fun `switching networks reconnects`() {
        val gate = NetworkChangeGate()
        assertTrue(gate.onCapabilities(1, hasInternet = true, isValidated = true))
        assertTrue(gate.onCapabilities(2, hasInternet = true, isValidated = true))
        assertTrue(gate.onCapabilities(1, hasInternet = true, isValidated = true))
    }

    @Test
    fun `losing the current network goes offline, losing an old one does not`() {
        val gate = NetworkChangeGate()
        gate.onCapabilities(1, hasInternet = true, isValidated = true)
        gate.onCapabilities(2, hasInternet = true, isValidated = true)
        gate.onLost(1)
        assertTrue(gate.online)
        gate.onLost(2)
        assertFalse(gate.online)
        // Back on the same network after an outage counts as a change.
        assertTrue(gate.onCapabilities(2, hasInternet = true, isValidated = true))
    }

    @Test
    fun `a default network without internet capability is no network`() {
        val gate = NetworkChangeGate()
        assertFalse(gate.onCapabilities(1, hasInternet = false, isValidated = false))
        assertFalse(gate.online)
        gate.onCapabilities(1, hasInternet = true, isValidated = true)
        gate.onCapabilities(1, hasInternet = false, isValidated = false)
        assertFalse(gate.online)
    }
}

class ReconnectLimiterTest {
    private val second = 1_000_000_000L

    @Test
    fun `a request inside the interval is deferred to its end, not dropped (unvalidated then validated)`() {
        val limiter = ReconnectLimiter(minIntervalNanos = 2 * second, burst = 3, refillNanos = 20 * second)
        assertEquals(0L, limiter.request(0))
        // Wi-Fi validates half a second later: the reconnect runs at 2 s instead of being lost (review M3).
        assertEquals(3 * second / 2, limiter.request(second / 2))
        // Further requests while one is pending join it.
        assertNull(limiter.request(second))
        // After the pending one ran, a new request is paced from it.
        assertEquals(2 * second, limiter.request(2 * second))
    }

    @Test
    fun `a flapping network gets at most the burst, then one reconnect per refill period`() {
        val limiter = ReconnectLimiter(minIntervalNanos = 2 * second, burst = 3, refillNanos = 20 * second)
        var scheduled = 0
        var now = 0L
        val runs = mutableListOf<Long>()
        // A network that flaps every 2 s for two minutes.
        while (now <= 120 * second) {
            limiter.request(now)?.let { runs += now + it }
            scheduled = runs.size
            now += 2 * second
        }
        // 3 at once, then one per 20 s over the remaining two minutes: never a storm, and runs never bunch up.
        assertTrue("scheduled $scheduled", scheduled in 3..10)
        assertTrue(runs.zipWithNext().all { (a, b) -> b - a >= 2 * second })
    }

    @Test
    fun `with the budget spent a request waits for the next refill instead of being dropped, and recovers`() {
        val limiter = ReconnectLimiter(minIntervalNanos = 0, burst = 2, refillNanos = 10 * second)
        assertEquals(0L, limiter.request(0))
        assertEquals(0L, limiter.request(0))
        // Spent: deferred to the refill at 10 s; later requests join it.
        assertEquals(10 * second - 1, limiter.request(1))
        assertNull(limiter.request(5 * second))
        // The refill's token went to that request: the next one waits for the following refill.
        assertEquals(10 * second, limiter.request(10 * second))
        assertNull(limiter.request(19 * second))
        // A quiet minute refills the whole burst.
        assertEquals(0L, limiter.request(80 * second))
        assertEquals(0L, limiter.request(80 * second))
    }
}
