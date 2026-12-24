package nook.core.media.watch

import nook.core.protocol.watch.StreamCodec
import nook.core.protocol.watch.StreamMessage
import nook.core.protocol.watch.StreamPriority
import nook.core.protocol.watch.StreamRefusal
import nook.core.protocol.watch.WatchId
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What one host message meant to the guest. */
enum class StreamVerdict {
    Fine,

    /**
     * The host broke the protocol (a chunk out of place, a range refused that was inside the file): end the session.
     */
    Broken,

    /** The host can no longer read its file: end the session as the partner's file lost. */
    HostLost,
}

/** The host's file cannot be read any more, or the stream was closed: the player stops with this. */
class StreamClosedException(message: String) : IOException(message)

/**
 * The guest's side of Stream mode (PROTOCOL.md section 8, ARCHITECTURE.md section 6.2, ADR-076): the player's reads
 * become range requests for fixed blocks of [BLOCK] bytes, kept in a bounded LRU cache in memory only.
 *
 * - [read] blocks the player's loading thread until its block arrives, in slices, and answers an interrupt (a seek or
 *   release) at once. A block the player waits on is asked Urgent (a Normal request for it that has not started is
 *   asked again as Urgent); the next [READ_AHEAD_BLOCKS] are asked Normal, so at most [MAX_IN_FLIGHT] Normal plus
 *   one Urgent are in flight. A read far from the requests in flight (a seek) cancels them.
 * - A request is asked once. The host serves one request at a time, so a request is stuck only when the whole stream
 *   made no progress for [REQUEST_TIMEOUT_NANOS]; then it is asked again under a new number. When the link goes,
 *   requests wait; when it returns, each is asked again from its start, the Urgent one first, then in file order.
 * - Every chunk must continue its request exactly, inside the proposed file: anything else is [StreamVerdict.Broken].
 * - [tooSlow]: over the last [WINDOW_SECONDS] seconds, the bytes received per second of waiting stayed under the
 *   film's average bitrate (with hysteresis), so the person can be told the film is too heavy for this link.
 * - Nothing is written to storage. [close] zeroes every byte held.
 *
 * Thread-safe: one lock; [send] is called under it and must not block. Memory: at most [capacityBytes] of cached
 * blocks plus the blocks in flight. O(1) per chunk, O(in flight) per read that misses.
 */
@Suppress("TooManyFunctions")
class StreamClient(
    private val session: WatchId,
    val size: Long,
    durationMillis: Long,
    private val nanos: () -> Long,
    /** Queues a message for the host without blocking; false when it could not be queued (tried again on [tick]). */
    private val send: (StreamMessage) -> Boolean,
    capacityBytes: Long = CACHE_BYTES,
) : Closeable {
    private class Inflight(val block: Long, var priority: StreamPriority, val buffer: ByteArray, var progressAt: Long) {
        var received = 0
        var sent = false
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val blockCount = (size + BLOCK - 1) / BLOCK
    private val maxBlocks = (capacityBytes / BLOCK).coerceAtLeast(MIN_BLOCKS.toLong()).toInt()
    private val cache = LinkedHashMap<Long, ByteArray>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private val inflight = HashMap<Long, Inflight>()
    private val byBlock = HashMap<Long, Long>()
    private var nextRequest = 0L
    private var linked = true
    private var closed = false
    private var lost = false
    private var throttledUntil = Long.MIN_VALUE

    /** When any chunk was last accepted (protocol review M4): queued requests wait behind served ones, not stall. */
    private var dataAt = Long.MIN_VALUE

    /** Bytes per second the film needs on average; 0 when unknown (then it is never called too slow). */
    private val needed = if (durationMillis > 0) size * MILLIS_PER_SECOND / durationMillis else 0
    private val slotBytes = LongArray(WINDOW_SECONDS)
    private val slotBusy = LongArray(WINDOW_SECONDS)
    private var slotOf = Long.MIN_VALUE
    private var lastTick: Long? = null

    @Volatile
    var tooSlow: Boolean = false
        private set

    /**
     * Up to [length] bytes of the file at [position] into [target]: at least one, or -1 at the end of the file.
     * Blocks until they arrive; throws [InterruptedIOException] when interrupted and [StreamClosedException] when the
     * stream ended.
     */
    @Throws(IOException::class)
    fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= size) return END_OF_INPUT
        // The player's contract is IOException, never a crash (review L11).
        val inTarget = offset >= 0 && length >= 0 && offset <= target.size - length
        if (position < 0 || !inTarget) throw IOException("bad read")
        val block = position / BLOCK
        try {
            lock.lockInterruptibly()
            try {
                while (true) {
                    checkOpen()
                    val data = cache[block]
                    if (data != null) {
                        val within = (position - block * BLOCK).toInt()
                        val count = minOf(length, data.size - within)
                        System.arraycopy(data, within, target, offset, count)
                        readAhead(block + 1)
                        return count
                    }
                    want(block)
                    changed.await(WAIT_SLICE_MILLIS, TimeUnit.MILLISECONDS)
                }
            } finally {
                lock.unlock()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("interrupted")
        }
    }

    /** Under the lock: a read ends here once the stream is over. */
    private fun checkOpen() {
        if (lost) throw StreamClosedException("host file lost")
        if (closed) throw StreamClosedException("closed")
    }

    /** A message from the host. */
    fun receive(message: StreamMessage): StreamVerdict = lock.withLock {
        if (closed || message.id != session) {
            (message as? StreamMessage.Data)?.bytes?.fill(0)
            return StreamVerdict.Fine
        }
        val verdict = when (message) {
            is StreamMessage.Data -> onData(message).also { message.bytes.fill(0) }
            is StreamMessage.Refused -> onRefused(message)
            // Guest-bound traffic only: a host that asks this phone for ranges is confused or hostile.
            is StreamMessage.Request, is StreamMessage.Cancel -> StreamVerdict.Broken
        }
        if (verdict != StreamVerdict.Fine) changed.signalAll()
        verdict
    }

    /** The session's link went away: requests wait for the next one. */
    fun linkLost() = lock.withLock {
        linked = false
        inflight.values.forEach { entry ->
            entry.sent = false
            entry.received = 0
        }
    }

    /** A new link: every waiting request is asked again from its start, under a new number. */
    fun linkBack() = lock.withLock {
        linked = true
        // The block the player waits on first, then the rest in file order (protocol review M7).
        val waiting = inflight.values.sortedWith(compareBy({ it.priority.ordinal }, { it.block }))
        inflight.clear()
        byBlock.clear()
        val now = nanos()
        dataAt = now
        waiting.forEach { entry -> reissue(entry, now) }
        changed.signalAll()
    }

    /** Periodic upkeep at [nowNanos]: resends, timeouts and the throughput window. O(in flight). */
    fun tick(nowNanos: Long) = lock.withLock {
        if (closed) return@withLock
        account(nowNanos, bytes = 0)
        if (!linked) return@withLock
        val stuck = inflight.entries.filter {
            it.value.sent && nowNanos - maxOf(it.value.progressAt, dataAt) > REQUEST_TIMEOUT_NANOS
        }
        stuck.forEach { (request, entry) ->
            inflight.remove(request)
            byBlock.remove(entry.block)
            if (linked) send(StreamMessage.Cancel(session, request))
            entry.received = 0
            reissue(entry, nowNanos)
        }
        inflight.entries.filter { !it.value.sent }.forEach { (request, entry) ->
            entry.sent = send(asking(request, entry))
        }
        judgeSpeed()
    }

    /** Blocks held, for tests and the diagnostics count. */
    val cachedBlocks: Int get() = lock.withLock { cache.size }

    val inFlight: Int get() = lock.withLock { inflight.size }

    /** The host said its file can no longer be read. */
    val hostLost: Boolean get() = lock.withLock { lost }

    override fun close() = lock.withLock { wipe() }

    /** Ends the stream: every byte held is zeroed and every reader wakes. Idempotent. */
    private fun wipe() {
        closed = true
        cache.values.forEach { it.fill(0) }
        cache.clear()
        inflight.values.forEach { it.buffer.fill(0) }
        inflight.clear()
        byBlock.clear()
        changed.signalAll()
    }

    override fun toString(): String = "StreamClient(cached=${cache.size}, inFlight=${inflight.size})"

    // ---- Under the lock -------------------------------------------------------------------------------------------

    private fun want(block: Long) {
        // A seek: what is in flight far from the reader is no longer wanted, and makes room for what is.
        val stale = inflight.entries.filter { (_, entry) ->
            entry.block != block && (entry.block < block || entry.block > block + READ_AHEAD_BLOCKS)
        }
        stale.forEach { (request, entry) ->
            inflight.remove(request)
            byBlock.remove(entry.block)
            entry.buffer.fill(0)
            if (entry.sent && linked) send(StreamMessage.Cancel(session, request))
        }
        val asked = byBlock[block]
        val entry = asked?.let(inflight::get)
        when {
            asked == null || entry == null -> ask(block, StreamPriority.Urgent)
            // Read ahead but not started: the host would serve it after every other Normal block (protocol review M7).
            entry.priority != StreamPriority.Urgent && entry.received == 0 -> {
                inflight.remove(asked)
                byBlock.remove(block)
                if (entry.sent && linked) send(StreamMessage.Cancel(session, asked))
                entry.priority = StreamPriority.Urgent
                reissue(entry, nanos())
            }
        }
        readAhead(block + 1)
    }

    private fun readAhead(from: Long) {
        if (!linked || nanos() < throttledUntil) return
        val end = minOf(blockCount, from + READ_AHEAD_BLOCKS)
        var block = from
        while (block < end && inflight.size < MAX_IN_FLIGHT) {
            if (block !in cache && block !in byBlock) ask(block, StreamPriority.Normal)
            block++
        }
    }

    private fun ask(block: Long, priority: StreamPriority) {
        val length = minOf(BLOCK.toLong(), size - block * BLOCK).toInt()
        reissue(Inflight(block, priority, ByteArray(length), nanos()), nanos())
    }

    /** Numbers [entry] afresh and asks for it when linked. A stream that ran out of numbers is over. */
    private fun reissue(entry: Inflight, now: Long) {
        if (nextRequest > StreamCodec.MAX_REQUEST) {
            entry.buffer.fill(0)
            wipe()
            return
        }
        val request = nextRequest++
        entry.progressAt = now
        // Asked afresh from its start: anything that arrived for an earlier number is overwritten (review L5).
        entry.received = 0
        entry.sent = false
        inflight[request] = entry
        byBlock[entry.block] = request
        if (linked) entry.sent = send(asking(request, entry))
    }

    private fun asking(request: Long, entry: Inflight) =
        StreamMessage.Request(session, request, entry.block * BLOCK, entry.buffer.size, entry.priority)

    private fun onData(message: StreamMessage.Data): StreamVerdict {
        // A request cancelled, asked again, or not yet asked on this link: its chunks are stale and dropped.
        val entry = inflight[message.request]?.takeIf { it.sent } ?: return StreamVerdict.Fine
        val end = message.at + message.bytes.size
        val inPlace = message.at == entry.received && end <= entry.buffer.size
        if (!inPlace || message.last != (end == entry.buffer.size)) return StreamVerdict.Broken
        System.arraycopy(message.bytes, 0, entry.buffer, message.at, message.bytes.size)
        message.bytes.fill(0) // The film is held once, in the cache (review L1).
        entry.received = end
        val now = nanos()
        entry.progressAt = now
        dataAt = now
        account(now, message.bytes.size.toLong())
        if (message.last) {
            inflight.remove(message.request)
            byBlock.remove(entry.block)
            store(entry.block, entry.buffer)
            changed.signalAll()
        }
        return StreamVerdict.Fine
    }

    private fun onRefused(message: StreamMessage.Refused): StreamVerdict {
        // Only about a request in flight: a refusal of a number never asked changes nothing (review L4).
        if (inflight[message.request]?.sent != true) return StreamVerdict.Fine
        if (message.reason == StreamRefusal.Unavailable) {
            lost = true
            return StreamVerdict.HostLost
        }
        val entry = inflight.remove(message.request) ?: return StreamVerdict.Fine
        byBlock.remove(entry.block)
        entry.buffer.fill(0)
        return when (message.reason) {
            // Every block asked lies inside the proposed file.
            StreamRefusal.OutOfBounds -> StreamVerdict.Broken
            else -> {
                throttledUntil = nanos() + THROTTLE_PAUSE_NANOS
                StreamVerdict.Fine
            }
        }
    }

    private fun store(block: Long, data: ByteArray) {
        cache[block] = data
        while (cache.size > maxBlocks) {
            val eldest = cache.entries.iterator().next()
            eldest.value.fill(0)
            cache.remove(eldest.key)
        }
    }

    /** Adds [bytes] and the waiting time since the last call to the one-second slot of [now]. O(1) amortized. */
    private fun account(now: Long, bytes: Long) {
        val second = now / NANOS_PER_SECOND
        if (second != slotOf) {
            val gap = if (slotOf == Long.MIN_VALUE) WINDOW_SECONDS.toLong() else (second - slotOf).coerceAtLeast(0)
            for (i in 1..minOf(gap, WINDOW_SECONDS.toLong())) {
                val slot = ((slotOf + i) % WINDOW_SECONDS + WINDOW_SECONDS).toInt() % WINDOW_SECONDS
                slotBytes[slot] = 0
                slotBusy[slot] = 0
            }
            slotOf = second
        }
        val slot = (second % WINDOW_SECONDS).toInt()
        slotBytes[slot] += bytes
        val last = lastTick
        if (bytes == 0L) {
            // A long gap between ticks (a paused process) is not counted as time spent waiting (review L5).
            val waiting = linked && inflight.isNotEmpty()
            if (last != null && now > last && waiting) {
                slotBusy[slot] += minOf(now - last, MAX_TICK_GAP_NANOS)
            }
            lastTick = now
        }
    }

    private fun judgeSpeed() {
        if (needed <= 0) return
        val busy = slotBusy.sum()
        // Hardly any waiting in the window: the link keeps up, whatever was said before (review L5).
        if (busy < MIN_BUSY_NANOS) {
            tooSlow = false
            return
        }
        val rate = slotBytes.sum() * NANOS_PER_SECOND / busy
        tooSlow = if (tooSlow) rate < needed * RECOVER_PERCENT / PERCENT else rate < needed
    }

    companion object {
        const val BLOCK = StreamCodec.MAX_RANGE
        const val READ_AHEAD_BLOCKS = 8
        const val MAX_IN_FLIGHT = 8

        /**
         * 16 MiB of blocks: the player keeps its own buffer ahead, so this cache serves re-reads (headers, indexes,
         * short seeks back). Below ARCHITECTURE.md's 64 MiB default to keep the guest well inside a small phone's
         * heap (security review M2, ADR-076).
         */
        const val CACHE_BYTES = 16L shl 20
        const val END_OF_INPUT = -1
        const val WINDOW_SECONDS = 20
        const val REQUEST_TIMEOUT_NANOS = 15_000_000_000L
        private const val MIN_BLOCKS = 16
        private const val MIN_BUSY_NANOS = 10_000_000_000L
        private const val MAX_TICK_GAP_NANOS = 500_000_000L
        private const val THROTTLE_PAUSE_NANOS = 1_000_000_000L
        private const val WAIT_SLICE_MILLIS = 250L
        private const val NANOS_PER_SECOND = 1_000_000_000L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val RECOVER_PERCENT = 130L
        private const val PERCENT = 100L
        private const val INITIAL_CAPACITY = 64
        private const val LOAD_FACTOR = 0.75f
    }
}
