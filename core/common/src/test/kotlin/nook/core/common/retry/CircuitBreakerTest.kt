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
    fun `an abandoned trial is released without counting a failure, and only by its holder`() {
        val breaker = CircuitBreaker(failureThreshold = 1, baseCooldown = 15.seconds, maxCooldown = 1.minutes)
        breaker.onFailure(0)
        assertEquals(CircuitBreaker.Permit.Refused, breaker.acquire(14 * second))
        val trialA = breaker.acquire(15 * second) as CircuitBreaker.Permit.Trial
        assertEquals(CircuitBreaker.Permit.Refused, breaker.acquire(15 * second))
        // The trial's caller was cancelled: the next caller gets the trial, and the cool-down did not grow.
        breaker.abandonTrial(trialA)
        assertEquals(CircuitBreaker.State.HalfOpen, breaker.state(15 * second))
        val trialB = breaker.acquire(15 * second) as CircuitBreaker.Permit.Trial
        // A stale permit cannot release the newer trial (security review M1).
        breaker.abandonTrial(trialA)
        assertEquals(CircuitBreaker.Permit.Refused, breaker.acquire(15 * second))
        breaker.onFailure(15 * second)
        assertEquals(30 * second, breaker.remainingCooldownNanos(15 * second))
        // A trial that already reported cannot be abandoned afterwards.
        breaker.abandonTrial(trialB)
        assertEquals(CircuitBreaker.Permit.Refused, breaker.acquire(44 * second))
        // Reset while a trial is out, then a new trial: the old holder's late abandon changes nothing.
        val trialC = breaker.acquire(45 * second) as CircuitBreaker.Permit.Trial
        breaker.reset()
        breaker.onFailure(50 * second)
        val trialD = breaker.acquire(65 * second) as CircuitBreaker.Permit.Trial
        breaker.abandonTrial(trialC)
        assertEquals(CircuitBreaker.Permit.Refused, breaker.acquire(65 * second))
        breaker.abandonTrial(trialD)
        assertTrue(breaker.acquire(65 * second) is CircuitBreaker.Permit.Trial)
        // Closed: ordinary calls.
        breaker.reset()
        assertEquals(CircuitBreaker.Permit.Call, breaker.acquire(70 * second))
        assertEquals(CircuitBreaker.State.Closed, breaker.state(70 * second))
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
