package nook.feature.chat.voice

/**
 * The hold-to-record microphone as a pure state machine (ADR-091), so every path is tested without a finger:
 *
 * - press → [Holding] (recording starts);
 * - slide left past [cancelPx] → [Done] Cancel; slide up past [lockPx] → [Locked] (hands-free);
 * - release while holding → Send, or TooShort under [minMillis] (an accidental tap; the hint shows);
 * - while locked, Send or Cancel buttons finish it; a release does nothing;
 * - anything hiding the screen (lock, cover, leaving) → Cancel from any live state.
 *
 * Offsets are in pixels from the press point: negative x is left, negative y is up. O(1) per event.
 */
class VoiceGesture(
    private val cancelPx: Float,
    private val lockPx: Float,
    private val minMillis: Long = MIN_MILLIS,
) {
    sealed interface State {
        /** Nothing recording. */
        data object Idle : State

        /** The finger is down and recording; [dragX] drives the "slide to cancel" hint. */
        data class Holding(val startedAt: Long, val dragX: Float, val dragY: Float) : State

        /** Hands-free: recording goes on after the finger lifts. */
        data class Locked(val startedAt: Long) : State

        /** Finished; the caller acts on [result] and calls [reset]. */
        data class Done(val result: Result) : State
    }

    enum class Result { Send, Cancel, TooShort }

    var state: State = State.Idle
        private set

    /** The finger went down on the microphone. Ignored unless idle. */
    fun press(now: Long): State = moveTo(if (state == State.Idle) State.Holding(now, 0f, 0f) else state)

    /** Hands-free from the start (the attach menu, or TalkBack's activate action). Ignored unless idle. */
    fun startLocked(now: Long): State = moveTo(if (state == State.Idle) State.Locked(now) else state)

    fun drag(dx: Float, dy: Float): State {
        val holding = state as? State.Holding ?: return state
        return moveTo(
            when {
                dx <= -cancelPx -> State.Done(Result.Cancel)
                dy <= -lockPx -> State.Locked(holding.startedAt)
                else -> holding.copy(dragX = dx.coerceAtMost(0f), dragY = dy.coerceAtMost(0f))
            },
        )
    }

    fun release(now: Long): State {
        val holding = state as? State.Holding ?: return state
        return moveTo(State.Done(if (now - holding.startedAt < minMillis) Result.TooShort else Result.Send))
    }

    /** The Send button of the hands-free bar. */
    fun send(now: Long): State {
        val locked = state as? State.Locked ?: return state
        return moveTo(State.Done(if (now - locked.startedAt < minMillis) Result.TooShort else Result.Send))
    }

    /** The Cancel button, or the screen going away. */
    fun cancel(): State = moveTo(
        if (state is State.Holding || state is State.Locked) State.Done(Result.Cancel) else state
    )

    fun reset(): State = moveTo(State.Idle)

    /** Elapsed recording time, or 0 when not recording. */
    fun elapsed(now: Long): Long = when (val current = state) {
        is State.Holding -> (now - current.startedAt).coerceAtLeast(0)
        is State.Locked -> (now - current.startedAt).coerceAtLeast(0)
        else -> 0
    }

    private fun moveTo(next: State): State {
        state = next
        return next
    }

    companion object {
        /** Shorter than this is a tap, not a note. */
        const val MIN_MILLIS = 600L
    }
}
