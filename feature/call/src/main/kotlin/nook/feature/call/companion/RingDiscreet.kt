package nook.feature.call.companion

import nook.core.designsystem.secure.DiscreetNotice

/**
 * What the Companion ring does when discreet mode turns on (ADR-102, security review L-2). Its owner, CompanionService,
 * re-posts it in the neutral form in place; discreet mode itself never withdraws it, since a cancel from the app does
 * not fire the delete intent and the ringtone would go on with nothing on screen and no Silence action. Pure, O(1).
 */
internal object RingDiscreet {
    enum class Decision {
        /** Nothing to do: the mode is off, no ring, already neutral, or its notification is already gone. */
        None,

        /** Post the ring again in place, neutral, with the same Silence action and full-screen intent rules. */
        Repost,

        /** End the ring: ringtone and notification together, so it never sounds with nothing on screen. */
        End,
    }

    /**
     * [ringing]: a ring is under way and its owner posted its notification. [shownNeutral]: it was built neutral.
     * [stillShown]: whether Android still shows it (false once swiped, which silenced it, or tapped, which opened
     * Nook), null when Android could not say. [remainingMillis]: what is left of the invitation.
     */
    fun decide(
        discreet: Boolean,
        ringing: Boolean,
        shownNeutral: Boolean,
        stillShown: Boolean?,
        remainingMillis: Long,
    ): Decision = when {
        !DiscreetNotice.ownerReposts(discreet, ringing, shownNeutral) -> Decision.None
        // Gone already: posting it again would bring back, as a fresh alert, what the person put away.
        stillShown == false -> Decision.None
        // Unknown, or no time left to show it for: end it rather than leave it in the ordinary form (fail closed).
        stillShown == null || remainingMillis <= 0 -> Decision.End
        else -> Decision.Repost
    }
}
