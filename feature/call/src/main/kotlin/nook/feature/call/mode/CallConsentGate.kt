package nook.feature.call.mode

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Holds an outside consent decision over the running call (ADR-121): the app wires Intimacy Mode's consent bar to it,
 * so feature:call never imports another feature.
 *
 * - **Veil** (a Pause): while any [holdVeil] handle is open, this phone's camera is off and refused
 *   (CallCoordinator.setCamera ignores "on"), and the partner's video is not drawn on this phone, whatever the
 *   partner's phone sends. Both phones hold it when either pauses, so both cameras are off and neither picture shows.
 * - **Unrecorded:** while any [holdUnrecorded] handle is open, the call keeps no session-log row (decided at the call's
 *   start and again at its end: either one keeps it out) and no call note is offered (Private calls never offer one).
 *
 * Fail closed: a handle never closed keeps the veil (no picture, never a shown one) or keeps the call unrecorded.
 * Counted, so two holders never lift each other's hold; each close is idempotent. O(1) per operation, thread-safe.
 */
@Singleton
class CallConsentGate @Inject constructor() {
    private val veilState = MutableStateFlow(false)
    private var veils = 0
    private var unrecordedHolds = 0

    /** True while at least one veil handle is open: cameras off, the partner's video not drawn. */
    val veiled: StateFlow<Boolean> = veilState.asStateFlow()

    /** True while at least one unrecorded handle is open. */
    val unrecorded: Boolean @Synchronized get() = unrecordedHolds > 0

    /** Veils the call until the returned handle is closed. */
    @Synchronized
    fun holdVeil(): AutoCloseable {
        veils++
        veilState.value = true
        return Handle { releaseVeil() }
    }

    /** Keeps the call out of the session log until the returned handle is closed. */
    @Synchronized
    fun holdUnrecorded(): AutoCloseable {
        unrecordedHolds++
        return Handle { releaseUnrecorded() }
    }

    @Synchronized
    private fun releaseVeil() {
        veils = (veils - 1).coerceAtLeast(0)
        veilState.value = veils > 0
    }

    @Synchronized
    private fun releaseUnrecorded() {
        unrecordedHolds = (unrecordedHolds - 1).coerceAtLeast(0)
    }

    private class Handle(private val release: () -> Unit) : AutoCloseable {
        private var closed = false

        override fun close() {
            val wasClosed = synchronized(this) { closed.also { closed = true } }
            if (!wasClosed) release()
        }
    }
}
