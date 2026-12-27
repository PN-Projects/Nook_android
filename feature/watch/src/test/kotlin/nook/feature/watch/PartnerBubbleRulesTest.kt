package nook.feature.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-113: the partner's bubble shows only in a plain, uncovered video call on the full screen, until swiped away. */
class PartnerBubbleRulesTest {
    private val video = WatchCallVideo(partnerVideo = true, covered = false, privateCall = false)

    @Test
    fun itShowsDuringAPlainVideoCall() {
        assertTrue(PartnerBubbleRules.shown(video, pictureInPicture = false, hidden = false))
        assertFalse(PartnerBubbleRules.reopenOffered(video, pictureInPicture = false, hidden = false))
    }

    @Test
    fun itNeverShowsWithoutACallOrThePartnersVideo() {
        assertFalse(PartnerBubbleRules.shown(null, pictureInPicture = false, hidden = false))
        assertFalse(
            PartnerBubbleRules.shown(video.copy(partnerVideo = false), pictureInPicture = false, hidden = false)
        )
    }

    @Test
    fun itNeverShowsWhileCoveredPrivateOrInPictureInPicture() {
        assertFalse(PartnerBubbleRules.shown(video.copy(covered = true), pictureInPicture = false, hidden = false))
        assertFalse(PartnerBubbleRules.shown(video.copy(privateCall = true), pictureInPicture = false, hidden = false))
        assertFalse(PartnerBubbleRules.shown(video, pictureInPicture = true, hidden = false))
        // Nor is it offered back in those states: the controls' button would show something that cannot show.
        assertFalse(
            PartnerBubbleRules.reopenOffered(video.copy(covered = true), pictureInPicture = false, hidden = true)
        )
        assertFalse(PartnerBubbleRules.reopenOffered(video.copy(privateCall = true), false, hidden = true))
        assertFalse(PartnerBubbleRules.reopenOffered(video, pictureInPicture = true, hidden = true))
    }

    @Test
    fun aSwipeHidesItAndTheControlsOfferItBack() {
        assertFalse(PartnerBubbleRules.shown(video, pictureInPicture = false, hidden = true))
        assertTrue(PartnerBubbleRules.reopenOffered(video, pictureInPicture = false, hidden = true))
    }

    /** Exhaustive over all 64 combinations: shown exactly when every condition allows it. */
    @Test
    fun theRuleIsExactlyTheConjunction() {
        var shownCount = 0
        for (bits in 0 until COMBINATIONS) {
            val flag = { bit: Int -> bits and (1 shl bit) != 0 }
            val call = flag(0)
            val state = if (call) WatchCallVideo(flag(1), flag(2), flag(3)) else null
            val pip = flag(4)
            val hidden = flag(5)
            val expected = call && flag(1) && !flag(2) && !flag(3) && !pip && !hidden
            val shown = PartnerBubbleRules.shown(state, pip, hidden)
            assertEquals("combination $bits", expected, shown)
            assertFalse("never both", shown && PartnerBubbleRules.reopenOffered(state, pip, hidden))
            if (shown) shownCount++
        }
        assertEquals(1, shownCount)
    }

    private companion object {
        const val COMBINATIONS = 64
    }
}
