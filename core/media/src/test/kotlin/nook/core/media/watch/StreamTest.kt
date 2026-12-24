package nook.core.media.watch

import nook.core.protocol.watch.StreamCodec
import nook.core.protocol.watch.StreamMessage
import nook.core.protocol.watch.StreamPriority
import nook.core.protocol.watch.StreamRefusal
import nook.core.protocol.watch.WatchId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Stream mode's host and guest (PROTOCOL.md section 8, ADR-076), alone and linked by an in-memory pipe. */
class StreamTest {
    private val id = WatchId(ByteArray(WatchId.SIZE) { 7 })
    private val other = WatchId(ByteArray(WatchId.SIZE) { 9 })
    private val unlimited = 1L shl 40

    private class Film(val bytes: ByteArray) : StreamSource {
        var replaced = false
        var broken = false
        var reads = 0

        override fun size(): Long = if (replaced) bytes.size + 1L else bytes.size.toLong()

        override fun readFully(offset: Long, target: ByteArray, length: Int) {
            if (broken) throw IOException("gone")
            reads++
            System.arraycopy(bytes, offset.toInt(), target, 0, length)
        }

        override fun close() = Unit
    }

    private fun film(size: Int) = Film(Random(size).nextBytes(size))

    private fun drain(host: StreamHost, now: Long = 0): List<StreamMessage> = generateSequence {
        host.next(
            now
        )
    }.toList()

    // ---- Host -------------------------------------------------------------------------------------------------------

    @Test
    fun `host serves a range as ordered chunks and clips it at the end of the file`() {
        val file = film(300_000)
        val host = StreamHost(id, file, 300_000, unlimited, burstBytes = unlimited)
        assertTrue(host.receive(StreamMessage.Request(id, 4, 262_144, 262_144, StreamPriority.Normal), 0).isEmpty())
        val chunks = drain(host).map { it as StreamMessage.Data }
        assertEquals(3, chunks.size)
        assertEquals(listOf(0, 16_000, 32_000), chunks.map { it.at })
        assertEquals(listOf(false, false, true), chunks.map { it.last })
        val joined = chunks.fold(ByteArray(0)) { all, chunk -> all + chunk.bytes }
        assertArrayEquals(file.bytes.copyOfRange(262_144, 300_000), joined)
        assertEquals(0, host.queued)
    }

    @Test
    fun `urgent ranges overtake read-ahead within one chunk`() {
        val host = StreamHost(id, film(1_000_000), 1_000_000, unlimited, burstBytes = unlimited)
        host.receive(StreamMessage.Request(id, 1, 0, 262_144, StreamPriority.Background), 0)
        host.receive(StreamMessage.Request(id, 2, 262_144, 262_144, StreamPriority.Normal), 0)
        assertEquals(2L, (host.next(0) as StreamMessage.Data).request)
        host.receive(StreamMessage.Request(id, 3, 524_288, 32_000, StreamPriority.Urgent), 0)
        val order = drain(host).map { (it as StreamMessage.Data).request }
        assertEquals(listOf(3L, 3L), order.take(2))
        assertEquals(2L, order[2])
        assertEquals(1L, order.last())
    }

    @Test
    fun `cancel drops a half sent range and a cancel flood keeps the queues bounded`() {
        val host = StreamHost(id, film(1_000_000), 1_000_000, unlimited, burstBytes = unlimited)
        host.receive(StreamMessage.Request(id, 1, 0, 262_144, StreamPriority.Normal), 0)
        host.next(0)
        host.receive(StreamMessage.Cancel(id, 1), 0)
        assertNull(host.next(0))
        repeat(100_000) { n ->
            host.receive(StreamMessage.Request(id, 10L + n, 0, 1, StreamPriority.Urgent), 0)
            host.receive(StreamMessage.Cancel(id, 10L + n), 0)
        }
        assertEquals(0, host.queued)
        assertNull(host.next(0))
    }

    @Test
    fun `too many ranges are throttled and ranges outside the file refused`() {
        val host = StreamHost(id, film(1_000), 1_000, unlimited, burstBytes = unlimited)
        repeat(StreamHost.MAX_QUEUED) { n ->
            assertTrue(host.receive(StreamMessage.Request(id, n.toLong(), 0, 10, StreamPriority.Normal), 0).isEmpty())
        }
        val extra = host.receive(StreamMessage.Request(id, 99, 0, 10, StreamPriority.Urgent), 0).single()
        assertEquals(StreamMessage.Refused(id, 99, StreamRefusal.Throttled), extra)
        val outside = host.receive(StreamMessage.Request(id, 100, 1_000, 10, StreamPriority.Urgent), 0).single()
        assertEquals(StreamRefusal.OutOfBounds, (outside as StreamMessage.Refused).reason)
        // A repeat of a queued number is served once; another session's messages change nothing.
        assertTrue(host.receive(StreamMessage.Request(id, 0, 0, 10, StreamPriority.Normal), 0).isEmpty())
        assertTrue(host.receive(StreamMessage.Request(other, 500, 0, 10, StreamPriority.Normal), 0).isEmpty())
        assertEquals(StreamHost.MAX_QUEUED, host.queued)
    }

    @Test
    fun `pacing holds the film to its rate`() {
        val rate = 1L shl 20
        val host = StreamHost(id, film(4_000_000), 4_000_000, rate)
        repeat(15) { n ->
            host.receive(StreamMessage.Request(id, n.toLong(), n * 262_144L, 262_144, StreamPriority.Normal), 0)
        }
        var sent = 0L
        var now = 0L
        while (now <= 2_000_000_000L) {
            while (true) {
                val chunk = host.next(now) as? StreamMessage.Data ?: break
                sent += chunk.bytes.size
            }
            val wait = host.waitNanos(now)
            assertTrue(wait == null || wait > 0)
            now += 10_000_000L
        }
        // Two seconds at 1 MiB/s plus the initial burst of one block, never more.
        assertTrue("sent $sent", sent <= 2 * rate + StreamHost.BURST_BYTES)
        assertTrue("sent $sent", sent >= 2 * rate - StreamCodec.MAX_CHUNK)
    }

    @Test
    fun `a replaced or unreadable file refuses everything as unavailable`() {
        val file = film(600_000)
        val host = StreamHost(id, file, 600_000, unlimited, burstBytes = unlimited)
        host.receive(StreamMessage.Request(id, 1, 0, 100_000, StreamPriority.Normal), 0)
        host.receive(StreamMessage.Request(id, 2, 100_000, 100_000, StreamPriority.Normal), 0)
        host.next(0)
        file.replaced = true
        val refusals = drain(host)
        assertEquals(
            listOf(StreamRefusal.Unavailable, StreamRefusal.Unavailable),
            refusals.map { (it as StreamMessage.Refused).reason },
        )
        assertTrue(host.lost)
        val later = host.receive(StreamMessage.Request(id, 3, 0, 10, StreamPriority.Urgent), 0).single()
        assertEquals(StreamRefusal.Unavailable, (later as StreamMessage.Refused).reason)

        val broken = film(10_000).also { it.broken = true }
        val failing = StreamHost(id, broken, 10_000, unlimited, burstBytes = unlimited)
        failing.receive(StreamMessage.Request(id, 1, 0, 10, StreamPriority.Normal), 0)
        assertEquals(StreamRefusal.Unavailable, (failing.next(0) as StreamMessage.Refused).reason)
    }

    @Test
    fun `a newer link starts afresh and an older link is ignored`() {
        val host = StreamHost(id, film(1_000_000), 1_000_000, unlimited, burstBytes = unlimited)
        host.receive(StreamMessage.Request(id, 1, 0, 100_000, StreamPriority.Normal), 3)
        assertEquals(1, host.queued)
        // Asked on link 4 before this phone noticed the change: the old link's request goes, the new one stays.
        host.receive(StreamMessage.Request(id, 1, 0, 50_000, StreamPriority.Urgent), 4)
        assertEquals(1, host.queued)
        assertEquals(4, host.epoch)
        host.receive(StreamMessage.Request(id, 2, 0, 10, StreamPriority.Urgent), 3)
        assertEquals("a late request from the old link is ignored", 1, host.queued)
        val sent = drain(host).sumOf { (it as StreamMessage.Data).bytes.size }
        assertEquals(50_000, sent)
    }

    @Test
    fun `the pacing rate follows the film's bitrate within bounds`() {
        // 0.5 GB over 2 hours is about 69 kB/s: twice that is under the floor of 256 KiB/s; 2 GB gives about 556 kB/s.
        assertEquals(StreamHost.MIN_RATE, StreamHost.rateFor(500_000_000, 7_200_000))
        assertEquals(555_554L, StreamHost.rateFor(2_000_000_000, 7_200_000))
        // 20 GB over 1 hour is about 5.6 MB/s: twice that is over the ceiling.
        assertEquals(StreamHost.MAX_RATE, StreamHost.rateFor(20_000_000_000, 3_600_000))
        assertEquals(4_000_000L, StreamHost.rateFor(6_000_000_000, 3_000_000))
        assertEquals(StreamHost.DEFAULT_RATE, StreamHost.rateFor(1_000, 0))
    }

    // ---- Guest alone ------------------------------------------------------------------------------------------------

    private class Outbox : (StreamMessage) -> Boolean {
        val sent = ArrayList<StreamMessage>()
        var accept = true

        override fun invoke(message: StreamMessage): Boolean {
            if (!accept) return false
            synchronized(sent) { sent += message }
            return true
        }

        fun requests() = synchronized(sent) { sent.filterIsInstance<StreamMessage.Request>() }
    }

    @Test
    fun `chunks out of place, ranges refused inside the file and requests to the guest are broken`() {
        var now = 0L
        val out = Outbox()
        val client = StreamClient(id, 1_000_000, 0, { now }, out)
        client.tick(now)
        // Nothing asked yet: unknown numbers are dropped quietly.
        assertEquals(StreamVerdict.Fine, client.receive(StreamMessage.Data(id, 5, 0, true, ByteArray(1))))
        startReadInBackground(client, 0)
        val first = awaitRequest(out, 0)
        val skipped = StreamMessage.Data(id, first.request, 16_000, false, ByteArray(10))
        assertEquals(StreamVerdict.Broken, client.receive(skipped))
        val early = StreamMessage.Data(id, first.request, 0, true, ByteArray(10))
        assertEquals(StreamVerdict.Broken, client.receive(early))
        assertEquals(
            StreamVerdict.Broken,
            client.receive(StreamMessage.Refused(id, first.request, StreamRefusal.OutOfBounds)),
        )
        assertEquals(StreamVerdict.Broken, client.receive(StreamMessage.Cancel(id, 1)))
        // A refusal of a number never asked changes nothing, even "unavailable" (security review L4).
        assertEquals(
            StreamVerdict.Fine,
            client.receive(StreamMessage.Refused(id, 999_999, StreamRefusal.Unavailable)),
        )
        assertEquals(StreamVerdict.Fine, client.receive(StreamMessage.Cancel(other, 1)))
        client.close()
        now++
    }

    @Test
    fun `a host that lost its file stops the player with a clear error`() {
        val out = Outbox()
        val client = StreamClient(id, 1_000_000, 0, System::nanoTime, out)
        val error = AtomicBoolean(false)
        val reader = Thread {
            try {
                client.read(0, ByteArray(10), 0, 10)
            } catch (_: StreamClosedException) {
                error.set(true)
            }
        }.apply { start() }
        val request = awaitRequest(out, 0)
        assertEquals(
            StreamVerdict.HostLost,
            client.receive(StreamMessage.Refused(id, request.request, StreamRefusal.Unavailable)),
        )
        reader.join(5_000)
        assertTrue(error.get())
    }

    @Test
    fun `an interrupted read returns at once`() {
        val client = StreamClient(id, 1_000_000, 0, System::nanoTime, Outbox())
        val interrupted = AtomicBoolean(false)
        val reader = Thread {
            try {
                client.read(0, ByteArray(10), 0, 10)
            } catch (_: InterruptedIOException) {
                interrupted.set(true)
            }
        }.apply { start() }
        Thread.sleep(100)
        reader.interrupt()
        reader.join(2_000)
        assertFalse(reader.isAlive)
        assertTrue(interrupted.get())
    }

    @Test
    fun `requests wait while apart and are asked afresh on the next link`() {
        var now = 0L
        val out = Outbox()
        val client = StreamClient(id, 3_000_000, 0, { now }, out)
        startReadInBackground(client, 0)
        val first = awaitRequest(out, 0)
        client.linkLost()
        val before = out.requests().size
        client.tick(now)
        assertEquals("nothing is asked while apart", before, out.requests().size)
        client.linkBack()
        val again = out.requests().drop(before)
        assertTrue(again.isNotEmpty())
        assertTrue("new numbers", again.all { it.request > first.request })
        assertTrue(again.any { it.offset == 0L && it.priority == StreamPriority.Urgent })
        // A late chunk under an old number is dropped.
        assertEquals(StreamVerdict.Fine, client.receive(StreamMessage.Data(id, first.request, 0, false, ByteArray(5))))
        client.close()
    }

    @Test
    fun `a request without progress is asked again, and one that could not be queued is retried`() {
        var now = 0L
        val out = Outbox()
        val client = StreamClient(id, 1_000_000, 0, { now }, out)
        out.accept = false
        startReadInBackground(client, 0)
        Thread.sleep(150)
        assertTrue(out.requests().isEmpty())
        out.accept = true
        client.tick(now)
        val first = awaitRequest(out, 0)
        now += StreamClient.REQUEST_TIMEOUT_NANOS + 1
        client.tick(now)
        val cancel = synchronized(out.sent) { out.sent.filterIsInstance<StreamMessage.Cancel>() }
        assertTrue(cancel.any { it.request == first.request })
        assertTrue(out.requests().any { it.offset == 0L && it.request > first.request })
        client.close()
    }

    @Test
    fun `a read-ahead block the player comes to wait on is asked again as urgent`() {
        val now = 0L
        val out = Outbox()
        val block = StreamClient.BLOCK.toLong()
        val client = StreamClient(id, block * 6, 0, { now }, out)
        startReadInBackground(client, 0)
        val ahead = awaitRequest(out, block * 2)
        assertEquals(StreamPriority.Normal, ahead.priority)
        // The player seeks to block 2 before any of it arrived (protocol review M7).
        startReadInBackground(client, block * 2)
        var urgent: StreamMessage.Request? = null
        repeat(200) {
            urgent = out.requests().lastOrNull { it.offset == block * 2 && it.priority == StreamPriority.Urgent }
            if (urgent != null) return@repeat
            Thread.sleep(10)
        }
        assertTrue("asked again as urgent", checkNotNull(urgent).request > ahead.request)
        val cancels = synchronized(out.sent) { out.sent.filterIsInstance<StreamMessage.Cancel>() }
        assertTrue(cancels.any { it.request == ahead.request })
        client.close()
    }

    @Test
    fun `a queued request is not stuck while the stream as a whole moves`() {
        var now = 0L
        val out = Outbox()
        val block = StreamClient.BLOCK.toLong()
        val client = StreamClient(id, block * 4, 0, { now }, out)
        startReadInBackground(client, 0)
        val waiting = awaitRequest(out, 0)
        val served = awaitRequest(out, block)
        // The host serves block 1 slowly; block 0 waits its turn (protocol review M4).
        now += StreamClient.REQUEST_TIMEOUT_NANOS - 1
        assertEquals(
            StreamVerdict.Fine,
            client.receive(StreamMessage.Data(id, served.request, 0, false, ByteArray(10)))
        )
        now += StreamClient.REQUEST_TIMEOUT_NANOS - 1
        client.tick(now)
        fun cancelled() = synchronized(out.sent) { out.sent.filterIsInstance<StreamMessage.Cancel>() }
        assertTrue("still waiting, not asked again", cancelled().none { it.request == waiting.request })
        now += 2
        client.tick(now)
        assertTrue("nothing moved for the whole timeout", cancelled().any { it.request == waiting.request })
        client.close()
    }

    @Test
    fun `bad read arguments are an IO error, never a crash`() {
        val client = StreamClient(id, 1_000, 0, { 0L }, Outbox())
        try {
            client.read(0, ByteArray(4), 2, 4)
            fail("expected an IOException")
        } catch (_: IOException) {
            // The player's contract (review L11).
        }
        client.close()
    }

    @Test
    fun `a link that delivers nothing while asked is reported too slow`() {
        var now = 0L
        val out = Outbox()
        // 100 MB over 100 s: the film needs 1 MB/s.
        val client = StreamClient(id, 100_000_000, 100_000, { now }, out)
        startReadInBackground(client, 0)
        awaitRequest(out, 0)
        var fed = 0
        fun feed(seconds: Int, bytesPerSecond: Int) {
            repeat(seconds * 10) {
                now += 100_000_000L
                val wanted = out.requests().filter { it.request.toInt() >= 0 }
                val target = wanted.firstOrNull { it.offset > 0 } ?: wanted.first()
                val chunk = bytesPerSecond / 10
                val at = fed % target.length
                if (at + chunk < target.length) {
                    client.receive(StreamMessage.Data(id, target.request, at, false, ByteArray(chunk)))
                    fed += chunk
                }
                client.tick(now)
            }
        }
        feed(seconds = 15, bytesPerSecond = 0)
        assertTrue("nothing arrives for 15 s", client.tooSlow)
        client.close()
    }

    // ---- Guest and host linked -----------------------------------------------------------------------------------

    /** The two ends joined by a pump thread: every message crosses, the host paced only by its rate. */
    private class Pipe(film: Film, size: Long, rate: Long, capacity: Long = StreamClient.CACHE_BYTES) {
        private val id = WatchId(ByteArray(WatchId.SIZE) { 7 })
        private val toHost = ConcurrentLinkedQueue<StreamMessage>()
        val host = StreamHost(id, film, size, rate, burstBytes = minOf(rate, 1L shl 30))
        val requests = AtomicInteger()
        val cancels = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val broken = AtomicBoolean(false)
        val client = StreamClient(id, size, 0, System::nanoTime, { message ->
            if (message is StreamMessage.Request) requests.incrementAndGet()
            if (message is StreamMessage.Cancel) cancels.incrementAndGet()
            toHost.add(message)
        }, capacity)
        private val running = AtomicBoolean(true)
        private val pump = Thread {
            while (running.get()) {
                var busy = false
                while (true) {
                    val message = toHost.poll() ?: break
                    host.receive(message, 0).forEach { if (client.receive(it) != StreamVerdict.Fine) broken.set(true) }
                    busy = true
                }
                maxInFlight.accumulateAndGet(client.inFlight, ::maxOf)
                val reply = host.next(System.nanoTime())
                if (reply != null) {
                    if (client.receive(reply) != StreamVerdict.Fine) broken.set(true)
                    busy = true
                }
                if (!busy) Thread.sleep(1)
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun stop() {
            running.set(false)
            pump.join(2_000)
            client.close()
        }
    }

    @Test
    fun `the guest reads the whole film exactly, byte for byte`() {
        val film = film(3 * StreamClient.BLOCK + 12_345)
        val pipe = Pipe(film, film.bytes.size.toLong(), unlimited)
        val copy = ByteArray(film.bytes.size)
        var position = 0
        while (position < copy.size) {
            val count = pipe.client.read(position.toLong(), copy, position, minOf(70_000, copy.size - position))
            assertTrue(count > 0)
            position += count
        }
        assertEquals(StreamClient.END_OF_INPUT, pipe.client.read(copy.size.toLong(), ByteArray(1), 0, 1))
        assertArrayEquals(film.bytes, copy)
        assertFalse(pipe.broken.get())
        pipe.stop()
    }

    @Test
    fun `a seek storm stays bounded and every read is right`() {
        val film = film(40 * StreamClient.BLOCK)
        val pipe = Pipe(film, film.bytes.size.toLong(), unlimited, capacity = 16L * StreamClient.BLOCK)
        val random = Random(42)
        repeat(200) {
            val position = random.nextLong(film.bytes.size.toLong())
            val buffer = ByteArray(4_096)
            val count = pipe.client.read(position, buffer, 0, buffer.size)
            assertTrue(count > 0)
            assertArrayEquals(film.bytes.copyOfRange(position.toInt(), position.toInt() + count), buffer.copyOf(count))
        }
        assertTrue("in flight ${pipe.maxInFlight.get()}", pipe.maxInFlight.get() <= StreamClient.MAX_IN_FLIGHT + 1)
        assertTrue("cache ${pipe.client.cachedBlocks}", pipe.client.cachedBlocks <= 16)
        assertTrue("seeks cancel what is no longer wanted", pipe.cancels.get() > 0)
        assertTrue("host queue ${pipe.host.queued}", pipe.host.queued <= StreamHost.MAX_QUEUED)
        assertFalse(pipe.broken.get())
        pipe.stop()
    }

    @Test
    fun `a closed guest wakes its reader and holds nothing`() {
        val film = film(2 * StreamClient.BLOCK)
        val pipe = Pipe(film, film.bytes.size.toLong(), unlimited)
        pipe.client.read(0, ByteArray(10), 0, 10)
        assertTrue(pipe.client.cachedBlocks > 0)
        pipe.stop()
        assertEquals(0, pipe.client.cachedBlocks)
        try {
            pipe.client.read(0, ByteArray(10), 0, 10)
            fail("read after close")
        } catch (_: StreamClosedException) {
            // Expected.
        }
    }

    // ---- Helpers ----------------------------------------------------------------------------------------------------

    private fun startReadInBackground(client: StreamClient, position: Long) {
        Thread {
            runCatching { client.read(position, ByteArray(10), 0, 10) }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun awaitRequest(out: Outbox, offset: Long): StreamMessage.Request {
        repeat(200) {
            out.requests().lastOrNull { it.offset == offset }?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("no request for $offset")
    }
}
