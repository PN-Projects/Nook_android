package nook.feature.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The quiet-session hold while a system picker Nook opened is in front (ADR-077 item 4). The hold only keeps a session
 * already wished for: [wished] is read at the moment the picker opens, synchronously, so a session that stopped being
 * wished for an instant earlier is never held (security re-review L-1). It ends on return, on screen-off, when the
 * watch session ends, or after [holdMillis], whichever comes first.
 *
 * Main thread only (every caller is: the watch layer's scope and broadcast receivers run there). O(1) per call.
 */
internal class PickerHold(
    private val scope: CoroutineScope,
    private val holdMillis: Long,
    private val wished: () -> Boolean,
) {
    private val state = MutableStateFlow(false)
    private var timeout: Job? = null

    val picking: StateFlow<Boolean> = state.asStateFlow()

    fun set(active: Boolean) {
        timeout?.cancel()
        timeout = null
        state.value = active && wished()
        if (state.value) {
            timeout = scope.launch {
                delay(holdMillis)
                state.value = false
            }
        }
    }

    /** A watch session's state changed: the hold it wished for ends with it (security review L-2). */
    fun watchingChanged(was: Boolean, now: Boolean) {
        if (was && !now) set(false)
    }

    /** The screen turned off: timers stop while the phone sleeps, so the hold ends (security review M-1). */
    fun screenOff() = set(false)
}
