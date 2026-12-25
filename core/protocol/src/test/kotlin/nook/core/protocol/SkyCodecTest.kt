package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.skies.SkyCodec
import nook.core.protocol.skies.SkyShare
import nook.core.protocol.skies.SleepWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import kotlin.random.Random

/**
 * The sky share value (ADR-092, PROTOCOL.md section 12.5): golden bytes, a round-trip property, the rule-11 shape
 * (nothing of an absent field in the bytes), and a total parser over truncated, mutated, oversize and random input.
 */
class SkyCodecTest {
    private val night = SleepWindow(sleepMinute = 23 * 60, wakeMinute = 7 * 60)

    @Test
    fun `the layout matches PROTOCOL section 12_5`() {
        val zoneOnly = SkyCodec.encode(SkyShare("Asia/Kolkata", null))!!
        assertEquals("0101" + "0c" + "417369612f4b6f6c6b617461", zoneOnly.hex())
        val both = SkyCodec.encode(SkyShare("UTC", night))!!
        assertEquals("0103" + "03" + "555443" + "0564" + "01a4", both.hex())
        assertEquals(SkyShare("UTC", night), SkyCodec.decode(both).value())
    }

    @Test
    fun `an absent field leaves nothing in the bytes and a window never goes without a zone`() {
        val zoneOnly = SkyCodec.encode(SkyShare("Europe/London", null))!!
        assertEquals(3 + "Europe/London".length, zoneOnly.size)
        assertEquals(SkyCodec.FLAG_ZONE, zoneOnly[1].toInt())
        assertNull("nothing to share", SkyCodec.encode(SkyShare(null, null)))
        assertNull("a window alone would hint at the zone", SkyCodec.encode(SkyShare(null, night)))
    }

    @Test
    fun `every share of a real zone round-trips exactly`() = runTest {
        val zones = ZoneId.getAvailableZoneIds().filter { SkyCodec.isZoneId(it) }.sorted()
        assertTrue(zones.size > 400)
        checkAll(
            PropTestConfig(iterations = 1000),
            Arb.element(zones),
            Arb.boolean(),
            Arb.int(0 until SleepWindow.MINUTES_PER_DAY),
            Arb.int(0 until SleepWindow.MINUTES_PER_DAY),
        ) { zone, withSleep, sleep, wake ->
            val window = if (withSleep) SleepWindow(sleep, wake) else null
            val share = SkyShare(zone, window)
            val bytes = SkyCodec.encode(share)
            if (window != null && !window.isValid) {
                assertNull(bytes)
            } else {
                assertNotNull(bytes)
                assertTrue(bytes!!.size <= SkyCodec.MAX_SIZE)
                assertEquals(share, SkyCodec.decode(bytes).value())
            }
        }
    }

    @Test
    fun `bounds are enforced on both sides`() {
        val longest = "A".repeat(SkyCodec.MAX_ZONE_BYTES)
        assertEquals(SkyCodec.MAX_SIZE, SkyCodec.encode(SkyShare(longest, night))!!.size)
        assertTrue("fits one shared value", SkyCodec.MAX_SIZE <= 2048)
        assertNull(SkyCodec.encode(SkyShare("A".repeat(SkyCodec.MAX_ZONE_BYTES + 1), null)))
        assertNull(SkyCodec.encode(SkyShare("", null)))
        assertNull(SkyCodec.encode(SkyShare("1Zone", null)))
        assertNull(SkyCodec.encode(SkyShare("Europe/Lon don", null)))
        assertNull(SkyCodec.encode(SkyShare("Europe/Zürich", null)))
        assertNull(SkyCodec.encode(SkyShare("UTC", SleepWindow(60, 60))))
        assertNull(SkyCodec.encode(SkyShare("UTC", SleepWindow(-1, 60))))
        assertNull(SkyCodec.encode(SkyShare("UTC", SleepWindow(60, SleepWindow.MINUTES_PER_DAY))))
        assertNotNull(SkyCodec.encode(SkyShare("GMT+05:30", null)))
    }

    @Test
    fun `malformed values are refused with typed errors`() {
        val good = SkyCodec.encode(SkyShare("UTC", night))!!
        fun with(index: Int, value: Int) = good.copyOf().also { it[index] = value.toByte() }
        // The wake minute set to the sleep minute (0x0564).
        val equal = with(8, 0x05).also { it[9] = 0x64 }
        val cases = mapOf(
            "empty" to (ByteArray(0) to ErrorCode.PROTOCOL_TRUNCATED),
            "version 2" to (with(0, 2) to ErrorCode.PROTOCOL_UNSUPPORTED_VERSION),
            "no flags" to (with(1, 0) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "sleep without zone" to (with(1, 2) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "unknown flag" to (with(1, 7) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "zero length zone" to (with(2, 0) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "zone too long" to (with(2, SkyCodec.MAX_ZONE_BYTES + 1) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "zone starts with a digit" to (with(3, '1'.code) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "zone has a space" to (with(4, ' '.code) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "zone has a high byte" to (with(4, 0xC3) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "sleep minute past the day" to (with(6, 0x06) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "equal minutes" to (equal to ErrorCode.PROTOCOL_INVALID_FIELD),
            "window cut" to (good.copyOf(good.size - 1) to ErrorCode.PROTOCOL_TRUNCATED),
            "trailing byte" to (good + 0 to ErrorCode.PROTOCOL_TRAILING_BYTES),
            "oversize" to (ByteArray(SkyCodec.MAX_SIZE + 1) to ErrorCode.PROTOCOL_OVERSIZE),
        )
        cases.forEach { (name, case) ->
            val (bytes, code) = case
            assertEquals(name, code, (SkyCodec.decode(bytes) as? Outcome.Failure)?.error?.code)
        }
    }

    @Test
    fun `every truncation of a valid value is refused`() {
        val good = SkyCodec.encode(SkyShare("America/New_York", night))!!
        for (size in 0 until good.size) {
            assertTrue("prefix $size", SkyCodec.decode(good.copyOf(size)) is Outcome.Failure)
        }
    }

    @Test
    fun `mutated and random input never throws and fails only with protocol errors`() {
        val random = Random(SEED)
        val corpus = listOf(
            SkyCodec.encode(SkyShare("UTC", null))!!,
            SkyCodec.encode(SkyShare("Australia/Sydney", night))!!,
            SkyCodec.encode(SkyShare("A".repeat(SkyCodec.MAX_ZONE_BYTES), SleepWindow(0, 1439)))!!,
        )
        repeat(ITERATIONS) { round ->
            val input = if (round % 4 == 0) {
                random.nextBytes(random.nextInt(0, SkyCodec.MAX_SIZE + 16))
            } else {
                mutate(corpus[round % corpus.size], random)
            }
            val outcome = try {
                SkyCodec.decode(input)
            } catch (thrown: Throwable) {
                throw AssertionError("decode threw on ${input.size} bytes (round $round)", thrown)
            }
            if (outcome is Outcome.Failure) {
                assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
            } else {
                // Whatever decodes encodes back to the same bytes: one encoding per share.
                assertTrue(SkyCodec.encode(outcome.value())!!.contentEquals(input))
            }
        }
    }

    @Test
    fun `shares never print their zone`() {
        assertFalse(SkyShare("Asia/Kolkata", night).toString().contains("Kolkata"))
    }

    private fun mutate(seed: ByteArray, random: Random): ByteArray {
        var data = seed.copyOf()
        repeat(random.nextInt(1, 4)) {
            data = when (random.nextInt(3)) {
                0 -> data.also { if (it.isNotEmpty()) it[random.nextInt(it.size)] = random.nextInt(256).toByte() }
                1 -> data.copyOf(random.nextInt(0, data.size + 1))
                else -> data + random.nextBytes(random.nextInt(1, 8))
            }
        }
        return data
    }

    private fun Outcome<SkyShare>.value(): SkyShare = (this as Outcome.Success).value

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private companion object {
        const val SEED = 92L
        const val ITERATIONS = 20_000
    }
}
