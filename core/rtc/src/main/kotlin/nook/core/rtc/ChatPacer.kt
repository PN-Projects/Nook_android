package nook.core.rtc

/**
 * A token bucket for chat during calls (CLAUDE.md rule 16: audio before video before data). WebRTC on Android does
 * not expose data channel priority, so chat is paced instead: at most [RATE_BYTES_PER_SECOND] on average with bursts
 * of [BURST_BYTES], far below a call's own bitrate, so a large outbox never queues ahead of the media. A frame that
 * does not fit is refused (the caller sees Busy and retries), so a refusal never burns a channel counter. O(1); used
 * on the session loop only, so it needs no locking.
 */
class ChatPacer(
    private var rateBytesPerSecond: Long = RATE_BYTES_PER_SECOND,
    private val burstBytes: Long = BURST_BYTES,
) {
    private var tokens = burstBytes
    private var lastMillis: Long? = null

    /** A new average rate from now on (the stream's budget follows the call, ADR-076); the burst is unchanged. */
    fun setRate(bytesPerSecond: Long) {
        require(bytesPerSecond > 0) { "Invariant: a pacing rate is positive" }
        rateBytesPerSecond = bytesPerSecond
    }

    /** Takes [bytes] from the bucket at [nowMillis] (monotonic); false leaves the bucket as it was. */
    fun take(bytes: Int, nowMillis: Long): Boolean {
        val last = lastMillis
        if (last != null && nowMillis > last) {
            tokens = minOf(burstBytes, tokens + (nowMillis - last) * rateBytesPerSecond / MILLIS_PER_SECOND)
        }
        if (last == null || nowMillis > last) lastMillis = nowMillis
        if (bytes > tokens) return false
        tokens -= bytes
        return true
    }

    companion object {
        /** 256 kbit/s: a few hundred typical messages a second, a fraction of a video call. */
        const val RATE_BYTES_PER_SECOND = 32L * 1024
        const val BURST_BYTES = 16L * 1024
        private const val MILLIS_PER_SECOND = 1000L
    }
}
