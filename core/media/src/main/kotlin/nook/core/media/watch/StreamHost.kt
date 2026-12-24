package nook.core.media.watch

import nook.core.protocol.watch.StreamCodec
import nook.core.protocol.watch.StreamMessage
import nook.core.protocol.watch.StreamPriority
import nook.core.protocol.watch.StreamRefusal
import nook.core.protocol.watch.WatchId
import java.io.Closeable
import java.io.IOException

/** The host's film, read at any offset (a positional file channel in the app). */
interface StreamSource : Closeable {
    /** The file's size now: a change from the proposed size means the file was replaced. */
    @Throws(IOException::class)
    fun size(): Long

    /** Fills [length] bytes of [target] from [offset]; throws when the file cannot be read. */
    @Throws(IOException::class)
    fun readFully(offset: Long, target: ByteArray, length: Int)
}

/**
 * The host's range server for one Stream mode session (PROTOCOL.md section 8, ADR-076). It queues the guest's
 * requests by priority and hands out Data chunks one at a time through [next], paced by a token bucket at
 * [rateBytesPerSecond] (twice the film's average bitrate by default), so the film's bytes never take the call's
 * share of the link (rule 16).
 *
 * - Urgent before Normal before Background; within one priority, first come first served. A chunk at a time, so an
 *   Urgent request waits for at most one chunk of another.
 * - Cancel is O(1) (a map removal); the queues skip removed requests lazily and are compacted when they grow past
 *   twice their bound, so a flood of request and cancel pairs never grows memory.
 * - At most [MAX_QUEUED] requests are held; beyond that the guest is told Throttled (an advisory).
 * - A failed read or a file whose size changed ends serving: every request is then refused as Unavailable.
 *
 * Thread-safe (every method locks this object). O(1) amortized per call apart from the chunk read.
 */
class StreamHost(
    private val session: WatchId,
    private val source: StreamSource,
    private val fileSize: Long,
    private val rateBytesPerSecond: Long,
    private val burstBytes: Long = BURST_BYTES,
) : Closeable {
    private class Pending(val request: Long, val offset: Long, val length: Int, val priority: StreamPriority) {
        var sent = 0
    }

    private val pending = HashMap<Long, Pending>()
    private val queues = Array(StreamPriority.entries.size) { ArrayDeque<Long>() }
    private var tokens = burstBytes
    private var tokensAt: Long? = null
    private var unavailable = false
    private var closed = false

    /** The session (link) the queued requests came on: a newer one starts afresh, an older one is ignored. */
    var epoch: Int = Int.MIN_VALUE
        @Synchronized get
        private set

    /** True once the file could not be read: the watch session should end as this phone's file lost. */
    val lost: Boolean @Synchronized get() = unavailable

    /**
     * A guest message that came on link [onEpoch]; returns what to send back at once (refusals). Messages for another
     * watch session or an older link are ignored; the first message of a newer link drops what the old one asked.
     */
    @Synchronized
    fun receive(message: StreamMessage, onEpoch: Int): List<StreamMessage> {
        if (closed || message.id != session || onEpoch < epoch) return emptyList()
        if (onEpoch > epoch) {
            reset()
            epoch = onEpoch
        }
        return when (message) {
            is StreamMessage.Request -> onRequest(message)
            is StreamMessage.Cancel -> {
                pending.remove(message.request)
                compactIfNeeded()
                emptyList()
            }
            // Host-bound messages only; a guest never sends these, and they change nothing here.
            is StreamMessage.Data, is StreamMessage.Refused -> emptyList()
        }
    }

    private fun onRequest(message: StreamMessage.Request): List<StreamMessage> {
        val refusal = when {
            unavailable -> StreamRefusal.Unavailable
            message.offset >= fileSize -> StreamRefusal.OutOfBounds
            message.request in pending -> return emptyList() // A repeat: already queued, served once.
            pending.size >= MAX_QUEUED -> StreamRefusal.Throttled
            else -> null
        }
        if (refusal != null) return listOf(StreamMessage.Refused(session, message.request, refusal))
        val length = minOf(message.length.toLong(), fileSize - message.offset).toInt()
        pending[message.request] = Pending(message.request, message.offset, length, message.priority)
        queues[message.priority.ordinal].addLast(message.request)
        return emptyList()
    }

    /**
     * The next chunk to send at [nowNanos], or null when there is nothing to send or the bucket is empty (then
     * [waitNanos] says how long). A read failure refuses every request: those refusals come out of here one by one.
     */
    @Synchronized
    fun next(nowNanos: Long): StreamMessage? {
        if (closed) return null
        refill(nowNanos)
        val head = head() ?: return null
        if (unavailable) {
            pending.remove(head.request)
            return StreamMessage.Refused(session, head.request, StreamRefusal.Unavailable)
        }
        val size = minOf(StreamCodec.MAX_CHUNK, head.length - head.sent)
        if (tokens < size) return null
        val bytes = ByteArray(size)
        try {
            if (source.size() != fileSize) throw IOException("replaced")
            source.readFully(head.offset + head.sent, bytes, size)
        } catch (_: IOException) {
            bytes.fill(0)
            unavailable = true
            pending.remove(head.request)
            return StreamMessage.Refused(session, head.request, StreamRefusal.Unavailable)
        }
        tokens -= size
        val at = head.sent
        head.sent += size
        val last = head.sent == head.length
        if (last) pending.remove(head.request)
        // The message keeps its own copy; this one is zeroed so the film is not left on the heap (review L1).
        return StreamMessage.Data(session, head.request, at, last, bytes).also { bytes.fill(0) }
    }

    /** How long until [next] could send, at [nowNanos]: 0 when it can now, null when nothing is queued. */
    @Synchronized
    fun waitNanos(nowNanos: Long): Long? {
        refill(nowNanos)
        val head = head() ?: return null
        val size = minOf(StreamCodec.MAX_CHUNK, head.length - head.sent)
        if (unavailable || tokens >= size) return 0
        return (size - tokens) * NANOS_PER_SECOND / rateBytesPerSecond + 1
    }

    /** Requests queued or half sent. */
    val queued: Int @Synchronized get() = pending.size

    /** The link went away: the guest asks again on the next one, under new request numbers. */
    @Synchronized
    fun reset() {
        pending.clear()
        queues.forEach(ArrayDeque<Long>::clear)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        reset()
        runCatching { source.close() }
    }

    /** The first live request of the most urgent non-empty queue; removed entries are dropped on the way. */
    private fun head(): Pending? {
        for (queue in queues) {
            while (queue.isNotEmpty()) {
                val entry = pending[queue.first()]
                if (entry != null) return entry
                queue.removeFirst()
            }
        }
        return null
    }

    /** O(1). At most one second is credited at once (the burst fills faster), so the product never overflows. */
    private fun refill(nowNanos: Long) {
        val last = tokensAt
        if (last == null || nowNanos < last) {
            tokensAt = nowNanos
            return
        }
        val elapsed = minOf(nowNanos - last, NANOS_PER_SECOND)
        val earned = elapsed * rateBytesPerSecond / NANOS_PER_SECOND
        if (earned == 0L) return
        tokens = minOf(burstBytes, tokens + earned)
        // Only the time the earned bytes took is spent, so slow refills are never rounded away.
        tokensAt = if (tokens == burstBytes || elapsed == NANOS_PER_SECOND) {
            nowNanos
        } else {
            last + earned * NANOS_PER_SECOND / rateBytesPerSecond
        }
    }

    private fun compactIfNeeded() {
        val held = queues.sumOf { it.size }
        if (held <= 2 * MAX_QUEUED) return
        queues.forEach { queue -> queue.retainAll { it in pending } }
    }

    override fun toString(): String = "StreamHost(queued=${pending.size}, lost=$unavailable)"

    companion object {
        /** Requests held at once: four times the guest's window. */
        const val MAX_QUEUED = 32

        /** One full block. */
        const val BURST_BYTES = StreamCodec.MAX_RANGE.toLong()

        /**
         * Floor and ceiling of the pacing rate: 2 Mbit/s to 64 Mbit/s. The floor is low so that a light film on a
         * slow link never takes more than it needs (protocol review H3); during a call the session's adaptive budget
         * paces below this anyway (CALL_QUALITY.md section 4.4).
         */
        const val MIN_RATE = 256L shl 10
        const val MAX_RATE = 8L shl 20

        /** Without a known duration: 16 Mbit/s. */
        const val DEFAULT_RATE = 2L shl 20

        private const val NANOS_PER_SECOND = 1_000_000_000L
        private const val MILLIS_PER_SECOND = 1_000L

        /**
         * Twice the film's average rate, within [MIN_RATE] and [MAX_RATE]: enough to build the guest's read-ahead
         * faster than playback drains it, never the whole link.
         */
        fun rateFor(sizeBytes: Long, durationMillis: Long): Long {
            if (durationMillis <= 0 || sizeBytes <= 0) return DEFAULT_RATE
            val average = sizeBytes / durationMillis * MILLIS_PER_SECOND +
                sizeBytes % durationMillis * MILLIS_PER_SECOND / durationMillis
            return (average * 2).coerceIn(MIN_RATE, MAX_RATE)
        }
    }
}
