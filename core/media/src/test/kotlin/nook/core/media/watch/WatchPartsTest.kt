package nook.core.media.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

/** Clock alignment, drift correction and the file fingerprint (ARCHITECTURE.md section 6.3, PROTOCOL.md 8.1). */
class WatchPartsTest {

    @Test
    fun `clock offset is exact with symmetric delay and the lowest round trip wins`() {
        val clock = ClockSync()
        // Partner clock = local + 7 s. Symmetric 40 ms each way, then a noisy 300 ms exchange.
        assertEquals(7_000_000_000L, clock.add(0, 7_040_000_000L, 7_041_000_000L, 81_000_000L)!!.offsetNanos)
        clock.add(1_000_000_000L, 8_250_000_000L, 8_250_000_000L, 1_300_000_000L)
        val best = clock.best(1_300_000_000L)!!
        assertEquals(80_000_000L, best.roundTripNanos)
        assertEquals(5L - 7_000_000_000L, clock.toLocal(5, 1_300_000_000L))
        assertEquals(5L + 7_000_000_000L, clock.toPartner(5, 1_300_000_000L))
    }

    @Test
    fun `impossible or stale exchanges are not trusted`() {
        val clock = ClockSync()
        assertNull(clock.add(100, 50, 40, 200))
        assertNull(clock.add(100, 0, 0, 50))
        assertNull(clock.add(0, 0, 0, ClockSync.MAX_ROUND_TRIP_NANOS + 1))
        assertNull(clock.best(0))
        clock.add(0, 10, 10, 20)
        assertTrue(clock.best(ClockSync.MAX_AGE_NANOS) != null)
        assertNull(clock.best(ClockSync.MAX_AGE_NANOS + 21))
    }

    @Test
    fun `the window is bounded`() {
        val clock = ClockSync(window = 3)
        clock.add(0, 0, 0, 1)
        repeat(5) { clock.add(10L * (it + 1), 0, 0, 10L * (it + 1) + 50) }
        // The 1 ns sample was evicted: only the last three, all 50 ns, remain.
        assertEquals(50L, clock.best(100)!!.roundTripNanos)
    }

    @Test
    fun `drift holds inside the band, nudges toward the leader and seeks beyond the hard limit`() {
        val drift = DriftController()
        assertEquals(DriftController.Decision.Hold, drift.decide(1_030, 1_000, 0))
        val ahead = drift.decide(1_100, 1_000, 0) as DriftController.Decision.Nudge
        assertTrue(ahead.factor < 1.0 && ahead.factor >= 0.95)
        // Hysteresis: still correcting at 30 ms, stops inside 15 ms.
        assertTrue(drift.decide(1_030, 1_000, 1) is DriftController.Decision.Nudge)
        assertEquals(DriftController.Decision.Hold, drift.decide(1_010, 1_000, 2))
        val behind = drift.decide(900, 1_000, 3) as DriftController.Decision.Nudge
        assertTrue(behind.factor > 1.0 && behind.factor <= 1.05)
        assertEquals(DriftController.Decision.Seek(5_000), drift.decide(4_000, 5_000, 10))
        // Within the cooldown a large gap only nudges.
        assertTrue(drift.decide(4_000, 5_000, 10 + 1_000_000_000L) is DriftController.Decision.Nudge)
        assertTrue(drift.decide(4_000, 5_000, 10 + 2_000_000_000L) is DriftController.Decision.Seek)
    }

    @Test
    fun `a seek aims ahead by the latency it learned and repeated seeks back off`() {
        val second = 1_000_000_000L
        val drift = DriftController()
        assertEquals(DriftController.Decision.Seek(10_000), drift.decide(9_000, 10_000, 0))
        // One second later the seek has landed 400 ms behind the leader: half of that is learned.
        assertTrue(drift.decide(10_600, 11_000, second) is DriftController.Decision.Nudge)
        assertEquals(200L, drift.leadMillis)
        // The next seek, right after the cooldown, aims 200 ms ahead and doubles the cooldown.
        assertEquals(DriftController.Decision.Seek(12_200), drift.decide(11_000, 12_000, 2 * second))
        assertTrue(drift.decide(12_600, 13_000, 3 * second) is DriftController.Decision.Nudge)
        assertEquals(400L, drift.leadMillis)
        assertTrue(drift.decide(13_000, 14_000, 5 * second) is DriftController.Decision.Nudge)
        assertTrue(drift.decide(14_000, 15_000, 6 * second) is DriftController.Decision.Seek)
        // Landing ahead lowers the estimate; it never goes negative or past its bound.
        drift.decide(16_000, 15_000, 7 * second)
        assertEquals(0L, drift.leadMillis)
        // A reset (an explicit seek or pause) restores the base cooldown but keeps what was learned about the phone.
        drift.reset()
        assertTrue(drift.decide(20_000, 21_000, 8 * second) is DriftController.Decision.Seek)
        drift.decide(10_000, 21_000, 9 * second)
        assertEquals(DriftController.MAX_LEAD_MILLIS, drift.leadMillis)
        val far = drift.decide(0, 23_000, 50 * second)
        assertEquals(DriftController.Decision.Seek(23_000 + DriftController.MAX_LEAD_MILLIS), far)
    }

    @Test
    fun `seeks that land keep the base cooldown, so a slow leader is followed`() {
        // ADR-081: the leader plays at half speed. Each seek lands on it, then the gap grows again; the follower must
        // keep seeking every base cooldown rather than backing off to 16 s and drifting seconds apart.
        val second = 1_000_000_000L
        val drift = DriftController()
        var leader = 0L
        var follower = 0L
        var seeks = 0
        var worst = 0L
        for (tick in 1..300) {
            val now = tick * second / 10
            leader += 50 // half speed
            follower += 100
            // Decided on each heartbeat (every 2 seconds), as WatchSession does (protocol review 6).
            if (tick % 20 != 0) continue
            when (drift.decide(follower, leader, now)) {
                is DriftController.Decision.Seek -> {
                    seeks++
                    follower = leader
                }
                else -> Unit
            }
            if (tick > 50) worst = maxOf(worst, kotlin.math.abs(follower - leader))
        }
        assertTrue("about one seek per base cooldown, not backing off: $seeks", seeks >= 10)
        assertTrue("never seconds apart: $worst ms", worst <= 1_500)
    }

    @Test
    fun `a backoff built before the leader slowed is undone by seeks that end ahead`() {
        // Protocol re-review 3: three seeks landed behind (backed off to 8 s), then the leader plays at half speed;
        // decided at heartbeat cadence with arrival jitter.
        val second = 1_000_000_000L
        val drift = DriftController()
        val random = Random(7)
        var now = 0L
        var leader = 0L
        var follower = 1_000L
        var seeks = 0
        var worst = 0L
        while (now < 90 * second) {
            val step = 2 * second + random.nextLong(-100_000_000L, 100_000_000L)
            now += step
            val millis = step / 1_000_000
            leader += if (seeks >= 3) millis / 2 else millis
            follower += millis
            if (now > 40 * second) worst = maxOf(worst, kotlin.math.abs(follower - leader))
            when (val decision = drift.decide(follower, leader, now)) {
                is DriftController.Decision.Seek -> {
                    seeks++
                    follower = decision.positionMillis - if (seeks <= 3) 800 else 0
                }
                else -> Unit
            }
        }
        assertTrue("follows the slow leader again: $worst ms", worst <= 1_500)
    }

    @Test
    fun `seeks that overshoot and undershoot in turn still back off`() {
        // Protocol review 2: an overshoot must not reset the backoff that undershoots built.
        val second = 1_000_000_000L
        val drift = DriftController()
        var now = 0L
        var seeks = 0
        var overshoot = true
        var leader = 0L
        var follower = 1_000L
        while (now < 60 * second) {
            now += second / 10
            leader += 100
            follower += 100
            when (val decision = drift.decide(follower, leader, now)) {
                is DriftController.Decision.Seek -> {
                    seeks++
                    follower = decision.positionMillis + if (overshoot) 800 else -800
                    overshoot = !overshoot
                }
                else -> Unit
            }
        }
        // Without backoff: one seek per 2 s cooldown, about 30.
        assertTrue("backs off: $seeks seeks in a minute", seeks <= 15)
    }

    @Test
    fun `fingerprint is stable, size bound, content sensitive and reads a constant amount`() {
        val random = Random(42)
        val data = random.nextBytes(5_000_000)
        var read = 0L
        val source = RandomRead { offset, buffer, length ->
            val n = minOf(length.toLong(), data.size - offset).toInt()
            if (n <= 0) return@RandomRead -1
            data.copyInto(buffer, 0, offset.toInt(), offset.toInt() + n)
            read += n
            n
        }
        val first = WatchFingerprint.of(data.size.toLong(), source)
        assertEquals(WatchFingerprint.SIZE, first.size)
        assertTrue(read <= 3L * WatchFingerprint.EDGE + WatchFingerprint.SAMPLES * WatchFingerprint.SAMPLE)
        assertArrayEquals(first, WatchFingerprint.of(data.size.toLong(), source))

        val sampled = data.size / (WatchFingerprint.SAMPLES + 1) * 3 + 7
        data[sampled] = (data[sampled] + 1).toByte()
        assertFalse(first.contentEquals(WatchFingerprint.of(data.size.toLong(), source)))
        data[sampled] = (data[sampled] - 1).toByte()
        assertFalse(first.contentEquals(WatchFingerprint.of(data.size.toLong() - 1, source)))
    }

    @Test
    fun `tiny files hash and short reads fail typed`() {
        val tiny = byteArrayOf(1, 2, 3)
        val source = RandomRead { offset, buffer, length ->
            val n = minOf(length.toLong(), tiny.size - offset).toInt()
            tiny.copyInto(buffer, 0, offset.toInt(), offset.toInt() + n)
            n
        }
        assertEquals(WatchFingerprint.SIZE, WatchFingerprint.of(3, source).size)
        val failed = runCatching { WatchFingerprint.of(10, source) }.exceptionOrNull()
        assertTrue(failed is IOException)
    }
}
