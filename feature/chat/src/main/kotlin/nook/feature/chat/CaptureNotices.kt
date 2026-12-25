package nook.feature.chat

import kotlinx.coroutines.flow.Flow
import nook.core.common.platform.NookClock
import nook.core.common.ratelimit.TokenBucket
import nook.core.designsystem.secure.ScreenCaptureKind
import nook.core.protocol.chat.CaptureKind

/**
 * Turns this phone's capture events ([nook.core.designsystem.secure.CaptureWatch], ADR-101, FR-MEDIA-11) into chat
 * notices for the partner, rate limited: [BURST] at once, then one every [REFILL_SECONDS] seconds. Over the limit a
 * capture is shown to this person only (the banner) and nothing is queued, so a burst of screenshots is never an
 * unbounded queue. The chat engine also keeps at most one notice of each kind waiting for the partner. Events are
 * collected by one coroutine, so the bucket has one owner. O(1) per event.
 */
class CaptureNotices(private val clock: NookClock, private val note: suspend (CaptureKind) -> Unit) {
    private val bucket = TokenBucket(1.0 / REFILL_SECONDS, BURST, clock.monotonicNanos())

    /** One capture: true when it was handed to the chat. */
    suspend fun on(kind: ScreenCaptureKind): Boolean {
        if (!bucket.tryAcquire(clock.monotonicNanos())) return false
        note(kind.toWire())
        return true
    }

    /** Follows [events] for as long as the caller's scope lives. */
    suspend fun follow(events: Flow<ScreenCaptureKind>) {
        events.collect { on(it) }
    }

    companion object {
        const val BURST = 3
        const val REFILL_SECONDS = 60.0

        fun ScreenCaptureKind.toWire(): CaptureKind = when (this) {
            ScreenCaptureKind.Screenshot -> CaptureKind.Screenshot
            ScreenCaptureKind.Recording -> CaptureKind.Recording
        }
    }
}
