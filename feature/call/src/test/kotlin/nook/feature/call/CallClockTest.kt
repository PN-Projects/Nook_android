package nook.feature.call

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-111: the call clock wakes exactly at each whole second of the call. */
class CallClockTest {
    @Test
    fun `whole seconds, never negative`() {
        assertEquals(0, CallClock.elapsedSeconds(0))
        assertEquals(0, CallClock.elapsedSeconds(999))
        assertEquals(1, CallClock.elapsedSeconds(1_000))
        assertEquals(3_661, CallClock.elapsedSeconds(3_661_250))
        assertEquals(0, CallClock.elapsedSeconds(-5_000))
    }

    @Test
    fun `the next wake is the start of the next whole second`() {
        assertEquals(1_000, CallClock.untilNextSecond(0))
        assertEquals(1, CallClock.untilNextSecond(999))
        assertEquals(750, CallClock.untilNextSecond(61_250))
        assertEquals(400, CallClock.untilNextSecond(-400))
        assertEquals(1_000, CallClock.untilNextSecond(-7_000))
    }

    @Test
    fun `waking after the wait always shows the following second`() = runTest {
        checkAll(PropTestConfig(seed = 20_261_227L, iterations = 500), Arb.long(0L..86_400_000L)) { elapsed ->
            val wait = CallClock.untilNextSecond(elapsed)
            assertTrue(wait in 1..1_000)
            assertEquals(CallClock.elapsedSeconds(elapsed) + 1, CallClock.elapsedSeconds(elapsed + wait))
            assertEquals(0, (elapsed + wait) % 1_000)
        }
    }
}
