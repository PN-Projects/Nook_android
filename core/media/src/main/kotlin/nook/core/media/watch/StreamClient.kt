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

    /** The host broke the protocol (a chunk out of place, a range refused that was inside the file): end the session. */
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
 *   release) at once. A block the player waits on is asked Urgent; the next [READ_AHEAD_BLOCKS] are asked Normal,
 *   at most [MAX_IN_FLIGHT] at a time. A read far from the requests in flight (a seek) cancels them.
 * - A request is asked once; one that makes no progress for [REQUEST_TIMEOUT_NANOS] is asked again under a new
 *   number. When the link goes, requests wait; when it returns, each is asked again from its start.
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
    private class Inflight(val block: Long, val priority: StreamPriority, val buffer: ByteArray, var progressAt: Long) {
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
        require(position >= 0 && offset >= 0 && length > 0 && offset + length <= target.size)
        val block = position / BLOCK
        try {
            lock.lockInterruptibly()
            try {
                while (true) {
                    if (lost) throw StreamClosedException("host file lost")
                    if (closed) throw StreamClosedException("closed")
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

    /** A message from the host. */
    fun receive(message: StreamMessage): StreamVerdict = lock.withLock {
        if (closed || message.id != session) return StreamVerdict.Fine
        val verdict = when (message) {
            is StreamMessage.Data -> onData(message)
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
        val waiting = inflight.values.toList()
        inflight.clear()
        byBlock.clear()
        val now = nanos()
        waiting.forEach { entry -> reissue(entry, now) }
        changed.signalAll()
    }

    /** Periodic upkeep at [nowNanos]: resends, timeouts and the throughput window. O(in flight). */
    fun tick(nowNanos: Long) = lock.withLock {
        if (closed) return@withLock
        account(nowNanos, bytes = 0)
        if (!linked) return@withLock
        val stuck = inflight.entries.filter { it.value.sent && nowNanos - it.value.progressAt > REQUEST_TIMEOUT_NANOS }
        stuck.forEach { (request, entry) ->
            inflight.remove(request)
            byBlock.remove(entry.block)
            if (linked) send(StreamMessage.Cancel(session, request))
            entry.received = 0
            reissue(entry, nowNanos)
        }
        inflight.entries.filter { !it.value.sent }.forEach { (request, entry) ->
            entry.sent = send(StreamMessage.Request(session, request, entry.block * BLOCK, entry.buffer.size, entry.priority))
        }
        judgeSpeed()
    }

    /** Blocks held, for tests and the diagnostics count. */
    val cachedBlocks: Int get() = lock.withLock { cache.size }

    val inFlight: Int get() = lock.withLock { inflight.size }

    override fun close() = lock.withLock {
        if (closed) return@withLock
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
        if (block !in byBlock) ask(block, StreamPriority.Urgent)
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
            closed = true
            return
        }
        val request = nextRequest++
        entry.progressAt = now
        entry.sent = false
        inflight[request] = entry
        byBlock[entry.block] = request
        if (linked) {
            entry.sent = send(StreamMessage.Request(session, request, entry.block * BLOCK, entry.buffer.size, entry.priority))
        }
    }

    private fun onData(message: StreamMessage.Data): StreamVerdict {
        // A request cancelled or asked again: its late chunks are expected and dropped.
        val entry = inflight[message.request] ?: return StreamVerdict.Fine
        val end = message.at + message.bytes.size
        val inPlace = message.at == entry.received && end <= entry.buffer.size
        if (!inPlace || message.last != (end == entry.buffer.size)) return StreamVerdict.Broken
        System.arraycopy(message.bytes, 0, entry.buffer, message.at, message.bytes.size)
        entry.received = end
        val now = nanos()
        entry.progressAt = now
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
            if (last != null && now > last && linked && inflight.isNotEmpty()) slotBusy[slot] += now - last
            lastTick = now
        }
    }

    private fun judgeSpeed() {
        if (needed <= 0) return
        val busy = slotBusy.sum()
        if (busy < MIN_BUSY_NANOS) return
        val rate = slotBytes.sum() * NANOS_PER_SECOND / busy
        tooSlow = if (tooSlow) rate < needed * RECOVER_PERCENT / PERCENT else rate < needed
    }

    companion object {
        const val BLOCK = StreamCodec.MAX_RANGE
        const val READ_AHEAD_BLOCKS = 8
        const val MAX_IN_FLIGHT = 8

        /** 64 MiB of blocks (ARCHITECTURE.md section 6.2). */
        const val CACHE_BYTES = 64L shl 20
        const val END_OF_INPUT = -1
        const val WINDOW_SECONDS = 20
        const val REQUEST_TIMEOUT_NANOS = 15_000_000_000L
        private const val MIN_BLOCKS = 16
        private const val MIN_BUSY_NANOS = 10_000_000_000L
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
