package nook.feature.planner.dates

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import kotlin.random.Random

/** The date and proposal value bytes (ADR-110, PROTOCOL.md section 12.5): golden bytes, round trips, totality. */
class DateCodecTest {
    private fun date(
        title: String = "Film",
        kind: DateKind = DateKind.MovieNight,
        start: Long = START,
        weekly: Boolean = false,
        zone: ZoneId? = null,
        round: Long = 0,
        confirmed: Boolean = false,
    ) = (PlanDate.of(title, kind, start, weekly, DateReminder.QuarterHour, zone, round, confirmed) as DateCheck.Valid)
        .date

    @Test
    fun `golden bytes`() {
        val bytes = DateCodec.encode(date(weekly = true, zone = ZoneId.of("UTC"), round = 2, confirmed = true))
        val expected = byteArrayOf(
            1, 1, 7, 2, // version, kind movie night, flags weekly + zone + confirmed, reminder 15 minutes
            0, 0, 0, 2, // round
            0, 0, 1, 0x8b.toByte(), 0xcf.toByte(), 0xe5.toByte(), 0x68, 0, // start, 1,700,000,000,000 ms
            4, 'F'.code.toByte(), 'i'.code.toByte(), 'l'.code.toByte(), 'm'.code.toByte(),
            3, 'U'.code.toByte(), 'T'.code.toByte(), 'C'.code.toByte(),
        )
        assertArrayEquals(expected, bytes)
        assertEquals(date(weekly = true, zone = ZoneId.of("UTC"), round = 2, confirmed = true), DateCodec.decode(bytes))
        assertArrayEquals(
            byteArrayOf(1, 0, 0, 0, 3, 0, 0, 1, 0x8b.toByte(), 0xcf.toByte(), 0xe5.toByte(), 0x68, 0),
            ProposalCodec.encode(DateProposal(3, START)),
        )
    }

    @Test
    fun `round trip over random dates`() {
        val random = Random(1)
        val zones = listOf(null, ZoneId.of("Asia/Kolkata"), ZoneId.of("America/New_York"))
        repeat(1_000) {
            val weekly = random.nextBoolean()
            val value = date(
                title = "T" + "é".repeat(random.nextInt(0, 59)),
                kind = DateKind.entries.random(random),
                start = random.nextLong(DateLimits.MIN_MILLIS, DateLimits.MAX_MILLIS),
                weekly = weekly,
                zone = if (weekly) zones.random(random) else null,
                round = random.nextLong(0, DateLimits.MAX_ROUND + 1),
                confirmed = random.nextBoolean(),
            )
            assertEquals(value, DateCodec.decode(DateCodec.encode(value)))
            val proposal = DateProposal(random.nextLong(0, DateLimits.MAX_ROUND + 1), value.startMillis)
            assertEquals(proposal, ProposalCodec.decode(ProposalCodec.encode(proposal)))
        }
    }

    @Test
    fun `decoding is total on truncations, mutations and random bytes`() {
        val random = Random(2)
        val good = DateCodec.encode(date(weekly = true, zone = ZoneId.of("Europe/London")))
        for (length in 0 until good.size) DateCodec.decode(good.copyOf(length))
        repeat(5_000) {
            val mutated = good.copyOf()
            mutated[random.nextInt(mutated.size)] = random.nextInt(256).toByte()
            DateCodec.decode(mutated)
            DateCodec.decode(random.nextBytes(random.nextInt(0, DateCodec.MAX_BYTES + 8)))
            ProposalCodec.decode(random.nextBytes(random.nextInt(0, 20)))
        }
    }

    @Test
    fun `refused shapes`() {
        val good = DateCodec.encode(date())
        assertNull(DateCodec.decode(good.copyOf().also { it[0] = 2 })) // a newer version
        assertNull(DateCodec.decode(good.copyOf().also { it[1] = 99 })) // an unknown kind
        assertNull(DateCodec.decode(good.copyOf().also { it[2] = 2 })) // a zone flag without weekly
        assertNull(DateCodec.decode(good.copyOf().also { it[3] = 9 })) // an unknown reminder
        assertNull(DateCodec.decode(good + byteArrayOf(0))) // trailing bytes
        assertTrue(PlanDate.of(" ", DateKind.Dinner, START) is DateCheck.Invalid)
        assertTrue(PlanDate.of("A\u202Eb", DateKind.Dinner, START) is DateCheck.Invalid)
        assertTrue(PlanDate.of("ok", DateKind.Dinner, 0) is DateCheck.Invalid)
        val zoned = PlanDate.of("ok", DateKind.Dinner, START, weekly = false, zone = ZoneId.of("UTC"))
        assertTrue(zoned is DateCheck.Invalid)
    }

    @Test
    fun `an unknown zone is dropped, not the date`() {
        val bytes = DateCodec.encode(date(weekly = true, zone = ZoneId.of("UTC")))
        // "UTC" becomes "QTC": well-formed, but not a zone this phone knows.
        val unknown = bytes.copyOf()
        unknown[unknown.size - 3] = 'Q'.code.toByte()
        val decoded = DateCodec.decode(unknown)
        assertEquals("Film", decoded?.title)
        assertNull(decoded?.zone)
    }

    private companion object {
        const val START = 1_700_000_000_000L
    }
}
