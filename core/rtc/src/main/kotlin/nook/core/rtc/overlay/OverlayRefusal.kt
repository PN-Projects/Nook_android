package nook.core.rtc.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The one record of which session's overlay this phone refused (ADR-090 item 5, ADR-119 item 3). A malformed or
 * ungated payload of any type, a reaction, an on-screen text (ADR-113) or a call extra, turns the whole overlay off
 * for that session, both ways. [LiveReactions], the channel's only reader, is the only writer; every other user of
 * the overlay (the call extras) reads [refusedEpoch] instead of keeping a copy, so no refusal path can miss a reader.
 * O(1); one value.
 */
class OverlayRefusal {
    private val epoch = MutableStateFlow<Int?>(null)

    /** The session whose overlay was refused, or null. A newer session starts clean (its epoch differs). */
    val refusedEpoch: StateFlow<Int?> = epoch.asStateFlow()

    /** The overlay of session [epoch] is off, in every reader. Called only by [LiveReactions]. */
    internal fun refuse(epoch: Int) {
        this.epoch.value = epoch
    }
}
