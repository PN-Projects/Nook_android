package nook.feature.location

import nook.core.protocol.location.LocationId
import nook.core.protocol.location.SharePrecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Random

class OwnShareTest {
    private val id = LocationId.of(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))!!
    private val share = OwnShare(id, SharePrecision.Approximate, 1_000L, 1_000L + HOUR, 256L)

    @Test
    fun theRowRoundTripsAndHoldsNoPosition() {
        val text = OwnShareCodec.encode(share)
        assertEquals("v1;0102030405060708;2;1000;3601000;256", text)
        assertEquals(share, OwnShareCodec.decode(text))
        assertFalse(share.toString().contains("0102"))
    }

    @Test
    fun anyDamagedRowIsDroppedNeverTrusted() {
        val good = OwnShareCodec.encode(share)
        listOf(
            null,
            "",
            "v2;0102030405060708;2;1000;3601000;256",
            "v1;0000000000000000;2;1000;3601000;256",
            "v1;0102030405060708;9;1000;3601000;256",
            "v1;0102030405060708;2;5000;1000;256",
            "v1;0102030405060708;2;0;${ShareLimits.MAX_SHARE_MILLIS + 1};256",
            "v1;0102030405060708;2;1000;3601000;-1",
            "v1;0102030405060708;2;1000;3601000",
            good + ";1",
            "x".repeat(200),
        ).forEach { assertNull(it, OwnShareCodec.decode(it)) }
        val random = Random(3)
        repeat(2_000) {
            val chars = good.toCharArray()
            chars[random.nextInt(chars.size)] = ";v0123456789abx-".random(kotlin.random.Random(random.nextLong()))
            val decoded = OwnShareCodec.decode(String(chars))
            assertTrue(
                decoded == null || decoded.endsAtMillis - decoded.startedAtMillis <= ShareLimits.MAX_SHARE_MILLIS
            )
        }
    }

    @Test
    fun presetsAndCustomDurationsStayWithinThisPart() {
        val zone = ZoneId.of("Europe/Paris")
        val evening = LocalDateTime.of(2026, 12, 25, 22, 30).atZone(zone).toInstant().toEpochMilli()
        assertEquals(90 * MINUTE, DurationPreset.UntilMidnight.durationMillis(evening, zone))
        assertEquals(HOUR, DurationPreset.Hour1.durationMillis(evening, zone))
        assertEquals(24 * HOUR, DurationPreset.Hours24.durationMillis(evening, zone))
        assertEquals(ShareLimits.MAX_SHARE_MILLIS, DurationPreset.Days7.durationMillis(evening, zone))
        val justBefore = LocalDateTime.of(2026, 12, 25, 23, 59, 50).atZone(zone).toInstant().toEpochMilli()
        assertEquals(ShareLimits.MIN_SHARE_MILLIS, DurationPreset.UntilMidnight.durationMillis(justBefore, zone))
        assertEquals(2 * HOUR + 15 * MINUTE, DurationPreset.custom(2, 15))
        assertEquals(99 * HOUR, DurationPreset.custom(99, 0))
        assertEquals(ShareLimits.MAX_SHARE_MILLIS, DurationPreset.custom(999, 0))
        assertEquals(ShareLimits.MIN_SHARE_MILLIS, DurationPreset.custom(-1, -5))
        DurationPreset.entries.forEach {
            assertTrue(it.durationMillis(evening, zone) in ShareLimits.MIN_SHARE_MILLIS..ShareLimits.MAX_SHARE_MILLIS)
        }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
