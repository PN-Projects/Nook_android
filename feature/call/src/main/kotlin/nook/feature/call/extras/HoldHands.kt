package nook.feature.call.extras

/** Hold hands as the call screen draws it (ADR-119): who holds, and whether both do (then the glow and heartbeat). */
data class HoldView(val mine: Boolean = false, val partner: Boolean = false) {
    val joined: Boolean get() = mine && partner
}

/**
 * Hold hands (ADR-119, COUPLE_FEATURES.md B5), pure. While a finger is on the heart this phone sends a presence
 * ping at most every [PING_MILLIS] (2 Hz); the partner counts as holding while its last ping is at most
 * [PARTNER_TIMEOUT_MILLIS] old and no release came after it. Both holding is "joined".
 *
 * Stops at once: lifting the finger ends "joined" here in the same event, and sends a release that ends it on the
 * partner's phone as it arrives; a lost release (the overlay is lossy) ends it there within the timeout. Not
 * thread-safe; O(1) per event and memory O(1).
 */
class HoldHands {
    private var mine = false
    private var partnerHolding = false
    private var partnerSeenNanos = 0L
    private var lastPingNanos: Long? = null

    fun view(nowNanos: Long): HoldView = HoldView(mine, partnerHolds(nowNanos))

    /** The finger went down: true when a ping should go now. */
    fun press(nowNanos: Long): Boolean {
        mine = true
        return pingDue(nowNanos)
    }

    /** The finger lifted: true when a release should go (it was holding). */
    fun release(): Boolean {
        val was = mine
        mine = false
        lastPingNanos = null
        return was
    }

    /** While holding, true at most every [PING_MILLIS]; records the ping as sent. */
    fun pingDue(nowNanos: Long): Boolean {
        if (!mine) return false
        val last = lastPingNanos
        if (last != null && nowNanos - last < PING_NANOS) return false
        lastPingNanos = nowNanos
        return true
    }

    /** The partner's ping or release. */
    fun partner(holding: Boolean, nowNanos: Long) {
        partnerHolding = holding
        partnerSeenNanos = nowNanos
    }

    /** The call or the overlay went away: nobody holds anything. */
    fun reset() {
        mine = false
        partnerHolding = false
        lastPingNanos = null
    }

    private fun partnerHolds(nowNanos: Long): Boolean =
        partnerHolding && nowNanos - partnerSeenNanos <= PARTNER_TIMEOUT_NANOS

    companion object {
        /** 2 Hz, the bound ADR-119 sets. */
        const val PING_MILLIS = 500L

        /** Two pings and a little: one lost ping never breaks the hold, a lost release ends it within this. */
        const val PARTNER_TIMEOUT_MILLIS = 1_200L
        private const val PING_NANOS = PING_MILLIS * 1_000_000L
        private const val PARTNER_TIMEOUT_NANOS = PARTNER_TIMEOUT_MILLIS * 1_000_000L
    }
}
