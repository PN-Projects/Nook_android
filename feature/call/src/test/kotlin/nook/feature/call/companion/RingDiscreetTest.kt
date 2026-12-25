package nook.feature.call.companion

import nook.feature.call.companion.RingDiscreet.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

/** ADR-102 (security review L-2): discreet mode never leaves the ring sounding with nothing on screen. */
class RingDiscreetTest {
    @Test
    fun `a ring shown in the ordinary form is re-posted neutral in place while time is left`() {
        assertEquals(Decision.Repost, decide())
        assertEquals(Decision.Repost, decide(remainingMillis = RingDiscreet.REPOST_MARGIN_MILLIS))
    }

    @Test
    fun `nothing happens with the mode off, no ring, or a ring already neutral`() {
        assertEquals(Decision.None, decide(discreet = false))
        assertEquals(Decision.None, decide(ringing = false))
        assertEquals(Decision.None, decide(shownNeutral = true))
        assertEquals("never a post after the ring ended", Decision.None, decide(ringing = false, stillShown = null))
    }

    @Test
    fun `a ring whose notice is gone ends, so the ringtone never sounds with nothing on screen`() {
        // Security review L2: swiped, tapped, timed out by Android first, a blocked channel, or not listed yet.
        assertEquals(Decision.End, decide(stillShown = false))
        assertEquals(Decision.End, decide(stillShown = false, remainingMillis = 0))
    }

    @Test
    fun `close to its end, with no time left or no answer from Android the ring ends`() {
        // Security review L3: Android may remove it at its timeout before a re-post lands, which would alert afresh.
        assertEquals(Decision.End, decide(remainingMillis = RingDiscreet.REPOST_MARGIN_MILLIS - 1))
        assertEquals(Decision.End, decide(remainingMillis = 0))
        assertEquals(Decision.End, decide(remainingMillis = -5_000))
        assertEquals(Decision.End, decide(stillShown = null))
    }

    @Test
    fun `every combination - a re-post only for a shown ordinary ring with time left, an end otherwise`() {
        val shownValues = listOf(null, false, true)
        val remainingValues = listOf(-1L, 0L, RingDiscreet.REPOST_MARGIN_MILLIS - 1, RingDiscreet.REPOST_MARGIN_MILLIS)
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
            val acts = case.discreet && case.ringing && !case.neutral
            val repost = acts && case.shown == true && case.remaining >= RingDiscreet.REPOST_MARGIN_MILLIS
            val expected = when {
                !acts -> Decision.None
                repost -> Decision.Repost
                else -> Decision.End
            }
            assertEquals(case.toString(), expected, decision)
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
