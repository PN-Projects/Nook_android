package nook.core.common.platform

import kotlinx.coroutines.flow.StateFlow

/**
 * Whether the phone has a default network that claims internet access (ADR-051). Read-only and coarse on purpose:
 * no network type, name, address or identifier leaves the implementation, so nothing here can locate or fingerprint
 * the person. `true` does not promise that any helper is reachable; it only lets the UI tell "you're offline" apart
 * from "the helpers cannot be reached".
 */
interface NetworkStatus {
    val online: StateFlow<Boolean>
}

/**
 * Decides when a default-network event is worth a signaling reconnect (ADR-051), as a pure state machine so it is
 * tested on the JVM: when the default network is a different one, or when the same network has just become
 * validated (the old back-off was earned on a network that did not work yet). Pacing is [ReconnectLimiter]'s job.
 *
 * O(1) per event; holds two values. Not thread-safe by itself: the Android monitor serializes events.
 */
class NetworkChangeGate {
    private var current: Long? = null
    private var validated = false

    /** True while a default network with internet capability is known. */
    val online: Boolean get() = current != null

    /** The default network [handle] now reports these capabilities; true when signaling should reconnect. */
    fun onCapabilities(handle: Long, hasInternet: Boolean, isValidated: Boolean): Boolean {
        if (!hasInternet) {
            if (current == handle) clear()
            return false
        }
        val changed = current != handle
        val becameValidated = !changed && isValidated && !validated
        current = handle
        validated = isValidated
        return changed || becameValidated
    }

    /** The network [handle] was lost. Only the current default network going away makes the phone offline. */
    fun onLost(handle: Long) {
        if (current == handle) clear()
    }

    private fun clear() {
        current = null
        validated = false
    }
}

/**
 * Paces reconnect requests (ADR-051, security review M3) so that none is lost and a flapping network cannot storm
 * the public brokers:
 * - requests closer than [minIntervalNanos] are not dropped but deferred to the end of the interval, and requests
 *   that arrive while one is pending join it (trailing edge);
 * - a token bucket of [burst] reconnects, refilled one per [refillNanos], bounds the long-run rate. When it is empty
 *   the request is deferred to the next refill, never dropped, so the last change of a burst gets its reconnect.
 *
 * O(1) per request. Not thread-safe by itself.
 */
class ReconnectLimiter(
    private val minIntervalNanos: Long = DEFAULT_MIN_INTERVAL_NANOS,
    private val burst: Int = DEFAULT_BURST,
    private val refillNanos: Long = DEFAULT_REFILL_NANOS,
) {
    private var tokens = burst
    private var refilledAt: Long? = null
    private var nextAllowed: Long? = null
    private var pendingAt: Long? = null

    init {
        require(minIntervalNanos >= 0 && burst > 0 && refillNanos > 0) { "Invariant: invalid limiter settings" }
    }

    /**
     * A reconnect is wanted at [nowNanos]. Returns how many nanoseconds from now to run it (0 = now), or null when one
     * is already pending and covers this request. A request is never dropped: with the budget spent it is deferred
     * to the next refill, so the last network change of a burst always gets its reconnect (E2E finding).
     */
    fun request(nowNanos: Long): Long? {
        refill(nowNanos)
        pendingAt?.let { at -> if (at > nowNanos) return null else pendingAt = null }
        val earliest = nextAllowed?.let { maxOf(it, nowNanos) } ?: nowNanos
        val at = if (tokens > 0) {
            tokens -= 1
            earliest
        } else {
            // Spend the token that the next refill earns: it is counted from then on, so the rate stays bounded.
            val tokenAt = checkNotNull(refilledAt) { "Invariant: refill ran" } + refillNanos
            refilledAt = tokenAt
            maxOf(earliest, tokenAt)
        }
        nextAllowed = at + minIntervalNanos
        if (at > nowNanos) pendingAt = at
        return at - nowNanos
    }

    private fun refill(now: Long) {
        val since = refilledAt ?: run {
            refilledAt = now
            return
        }
        val earned = (now - since) / refillNanos
        if (earned > 0) {
            tokens = minOf(burst.toLong(), tokens + earned).toInt()
            refilledAt = since + earned * refillNanos
        }
        if (tokens == burst) refilledAt = now
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_NANOS: Long = 2_000_000_000L
        const val DEFAULT_BURST: Int = 3
        const val DEFAULT_REFILL_NANOS: Long = 20_000_000_000L
    }
}
