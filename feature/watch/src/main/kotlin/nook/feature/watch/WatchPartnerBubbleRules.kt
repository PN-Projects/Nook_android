package nook.feature.watch

import androidx.compose.runtime.Immutable

/**
 * The running call as the film's partner bubble needs it (ADR-113), mapped by the app from feature:call so this feature
 * never imports it. [partnerVideo]: connected with the partner's camera on; [covered]: this phone's call is covered
 * (FR-CALL-4); [privateCall]: a Private call (ADR-096), placed, joined or running.
 */
@Immutable
data class WatchCallVideo(val partnerVideo: Boolean, val covered: Boolean, val privateCall: Boolean)

/**
 * When the partner's bubble shows over the film (ADR-113): a pure function of its inputs, unit-tested. Never while the
 * call is covered, during a Private call, in picture in picture, without the partner's video, or after the person
 * swiped it away; this phone's own camera is never shown. O(1).
 */
internal object PartnerBubbleRules {
    fun shown(call: WatchCallVideo?, pictureInPicture: Boolean, hidden: Boolean): Boolean =
        !hidden && offered(call, pictureInPicture)

    /** The controls' "Show your partner's video" button: only when the bubble could show and the person hid it. */
    fun reopenOffered(call: WatchCallVideo?, pictureInPicture: Boolean, hidden: Boolean): Boolean =
        hidden && offered(call, pictureInPicture)

    private fun offered(call: WatchCallVideo?, pictureInPicture: Boolean): Boolean =
        call != null && call.partnerVideo && !call.covered && !call.privateCall && !pictureInPicture
}
