package nook.feature.call.companion

import nook.feature.call.companion.RingDiscreet.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

/** ADR-102 (security review L-2): discreet mode never leaves the ring sounding with nothing on screen. */
class RingDiscreetTest {
    @Test
    fun `a ring shown in the ordinary form is re-posted neutral in place while time is left`() {
        assertEquals(Decision.Repost, decide())
        assertEquals(Decision.Repost, decide(remainingMillis = 1))
    }

    @Test
    fun `nothing happens with the mode off, no ring, or a ring already neutral`() {
        assertEquals(Decision.None, decide(discreet = false))
        assertEquals(Decision.None, decide(ringing = false))
        assertEquals(Decision.None, decide(shownNeutral = true))
        assertEquals("never a post after the ring ended", Decision.None, decide(ringing = false, stillShown = null))
    }

    @Test
    fun `a ring the person already put away is not brought back`() {
        assertEquals(Decision.None, decide(stillShown = false))
        assertEquals(Decision.None, decide(stillShown = false, remainingMillis = 0))
    }

    @Test
    fun `with no time left or no answer from Android the ring ends, ringtone and notice together`() {
        assertEquals(Decision.End, decide(remainingMillis = 0))
        assertEquals(Decision.End, decide(remainingMillis = -5_000))
        assertEquals(Decision.End, decide(stillShown = null))
    }

    @Test
    fun `every combination - a re-post or an end only for an ordinary ring under way with the mode on`() {
        val shownValues = listOf(null, false, true)
        val remainingValues = listOf(-1L, 0L, 1L, 90_000L)
        // Every combination, enumerated by index: 2 * 2 * 2 * 3 * 4 cases.
        val cases = (0 until 2 * 2 * 2 * 3 * 4).map { index ->
            Case(
                discreet = (index and 1) == 1,
                ringing = ((index shr 1) and 1) == 1,
                neutral = ((index shr 2) and 1) == 1,
                shown = shownValues[index / 8 % 3],
                remaining = remainingValues[index / 24],
            )
        }.toSet()
        assertEquals(2 * 2 * 2 * 3 * 4, cases.size)
        cases.forEach { case ->
            val decision = decide(case.discreet, case.ringing, case.neutral, case.shown, case.remaining)
            val acts = case.discreet && case.ringing && !case.neutral && case.shown != false
            assertEquals(case.toString(), acts, decision != Decision.None)
            val repostAllowed = case.shown == true && case.remaining > 0
            if (decision == Decision.Repost) assertEquals(case.toString(), true, repostAllowed)
        }
    }

    private data class Case(
        val discreet: Boolean,
        val ringing: Boolean,
        val neutral: Boolean,
        val shown: Boolean?,
        val remaining: Long,
    )

    private fun decide(
        discreet: Boolean = true,
        ringing: Boolean = true,
        shownNeutral: Boolean = false,
        stillShown: Boolean? = true,
        remainingMillis: Long = 45_000,
    ) = RingDiscreet.decide(discreet, ringing, shownNeutral, stillShown, remainingMillis)
}
