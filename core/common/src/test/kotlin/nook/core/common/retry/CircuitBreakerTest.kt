package nook.core.common.retry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class CircuitBreakerTest {
    private val second = 1_000_000_000L

    @Test
    fun `opens after the threshold, allows one trial after cool-down, and doubles on trial failure`() {
        val breaker = CircuitBreaker(failureThreshold = 3, baseCooldown = 15.seconds, maxCooldown = 1.minutes)
        repeat(2) { breaker.onFailure(0) }
        assertTrue(breaker.tryAcquire(0))
        breaker.onFailure(0)
        assertEquals(CircuitBreaker.State.Open, breaker.state(0))
        assertFalse(breaker.tryAcquire(14 * second))
        assertEquals(1 * second, breaker.remainingCooldownNanos(14 * second))

        // Half-open: exactly one trial.
        assertTrue(breaker.tryAcquire(15 * second))
        assertFalse(breaker.tryAcquire(15 * second))
        breaker.onFailure(15 * second)
        // Second opening: 30 s.
        assertFalse(breaker.tryAcquire(44 * second))
        assertTrue(breaker.tryAcquire(45 * second))
        breaker.onFailure(45 * second)
        // Third: 60 s (capped), fourth stays capped.
        assertFalse(breaker.tryAcquire(104 * second))
        assertTrue(breaker.tryAcquire(105 * second))
        breaker.onFailure(105 * second)
        assertEquals(60 * second, breaker.remainingCooldownNanos(105 * second))

        // A successful trial closes and resets everything.
        assertTrue(breaker.tryAcquire(165 * second))
        breaker.onSuccess()
        assertEquals(CircuitBreaker.State.Closed, breaker.state(165 * second))
        repeat(3) { breaker.onFailure(200 * second) }
        assertEquals(15 * second, breaker.remainingCooldownNanos(200 * second))
    }

    @Test
    fun `success between failures resets the consecutive count`() {
        val breaker = CircuitBreaker(failureThreshold = 2)
        breaker.onFailure(0)
        breaker.onSuccess()
        breaker.onFailure(0)
        assertEquals(CircuitBreaker.State.Closed, breaker.state(0))
    }
}
