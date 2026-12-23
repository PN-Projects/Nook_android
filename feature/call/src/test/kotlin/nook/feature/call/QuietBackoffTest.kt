package nook.feature.call

import nook.feature.call.QuietBackoff.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/** ADR-065: when the next quiet session is announced; never a tight loop, whatever the partner or path does. */
class QuietBackoffTest {

    @Test
    fun aSessionThatConnectedIsRetriedSoon() {
        assertEquals(QuietBackoff.RECONNECT, QuietBackoff.next(Outcome.Connected, failures = 0, 0))
    }

    @Test
    fun failuresDoubleUpToTheCap() {
        val delays = (1..10).map { QuietBackoff.next(Outcome.Failed, failures = it, 0) }
        assertEquals(6.seconds, delays[0])
        assertEquals(12.seconds, delays[1])
        assertTrue(delays.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(delays.all { it <= QuietBackoff.MAX_BACKOFF })
        assertEquals(QuietBackoff.MAX_BACKOFF, delays.last())
        assertEquals(QuietBackoff.MAX_BACKOFF, QuietBackoff.next(Outcome.Failed, Int.MAX_VALUE, 0))
        assertEquals(QuietBackoff.RECONNECT, QuietBackoff.next(Outcome.Failed, -1, 0))
    }

    @Test
    fun anUnansweredAnnouncementWaitsNinetyToOneHundredTwentySeconds() {
        // Protocol review M5: an announcement nobody answered is not a failure and never backs off below 90 s.
        val shortest = QuietBackoff.next(Outcome.Unanswered, failures = 7, jitterMillis = -5)
        val longest = QuietBackoff.next(Outcome.Unanswered, 0, Int.MAX_VALUE)
        assertEquals(90.seconds, shortest)
        assertEquals(120.seconds, longest)
    }
}
