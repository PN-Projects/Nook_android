package nook.core.common.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide "post no notifications now" (ADR-096 amendment, M9D acceptance "Private call hides notifications").
 *
 * A Private call holds one [hold] handle while it runs; every notifier in a feature (chat, sealed letters and any
 * later one) reads [quiet] just before posting and posts nothing while it is true. It lives in core:common so
 * feature:call never imports another feature, and no feature has to know why the phone is quiet.
 *
 * Fail closed: a handle that is never closed keeps the phone quiet (a missed message notice, never a shown one).
 * Counted, so two holders never lift each other's quiet; each handle's close is idempotent. O(1) per operation,
 * thread-safe, one Int of state.
 */
object NotificationQuiet {
    private val quietState = MutableStateFlow(false)
    private var holders = 0

    /** True while at least one handle is open: notifiers must post nothing. */
    val quiet: StateFlow<Boolean> = quietState.asStateFlow()

    /** Quiets notifications until the returned handle is closed. */
    @Synchronized
    fun hold(): AutoCloseable {
        holders++
        quietState.value = true
        return Handle()
    }

    /** Open handles; for tests. */
    val openHolds: Int @Synchronized get() = holders

    @Synchronized
    private fun release() {
        holders = (holders - 1).coerceAtLeast(0)
        quietState.value = holders > 0
    }

    private class Handle : AutoCloseable {
        private var closed = false

        override fun close() {
            // The old value: only the first close releases.
            val wasClosed = synchronized(this) { closed.also { closed = true } }
            if (!wasClosed) release()
        }
    }
}
