package nook.feature.call.companion

import nook.core.designsystem.secure.DiscreetNotice

/**
 * What the Companion ring does when discreet mode turns on (ADR-102, security review L-2). Its owner, CompanionService,
 * re-posts it in the neutral form in place. Discreet mode withdraws it only when no living owner holds it (a ring left
 * over from a process that died, security review L1); otherwise a cancel from the app would not fire the delete intent
 * and the ringtone would go on with nothing on screen and no Silence action. Pure, O(1).
 */
internal object RingDiscreet {
    /**
     * Below this much time left the ring is ended instead of re-posted (security review L3): Android may remove it at
     * its own timeout in the meantime, and a post after that would be a fresh alert (heads-up, full-screen screen).
     */
    const val REPOST_MARGIN_MILLIS = 2_000L

    enum class Decision {
        /** Nothing to do: the mode is off, no ring, or it is already neutral. */
        None,

        /** Post the ring again in place, neutral, with the same Silence action and full-screen intent rules. */
        Repost,

        /** End the ring: ringtone and notification together, so it never sounds with nothing on screen. */
        End,
    }

    /**
     * [ringing]: a ring is under way and its owner posted its notification. [shownNeutral]: it was built neutral.
     * [stillShown]: whether Android still shows it; false once it is gone (swiped, tapped, timed out, a blocked
     * channel, or a post not listed yet), null when Android could not say. [remainingMillis]: what is left of the
     * invitation.
     */
    fun decide(
        discreet: Boolean,
        ringing: Boolean,
        shownNeutral: Boolean,
        stillShown: Boolean?,
        remainingMillis: Long,
    ): Decision = when {
        !DiscreetNotice.ownerReposts(discreet, ringing, shownNeutral) -> Decision.None
        // Gone, or unknown: posting it again could be a fresh alert, and leaving it would let the ringtone sound with
        // nothing on screen (security review L2). End it; that never posts, and only stops this source's ringtone.
        stillShown != true -> Decision.End
        // Too close to its end to replace safely (security review L3).
        remainingMillis < REPOST_MARGIN_MILLIS -> Decision.End
        else -> Decision.Repost
    }
}
