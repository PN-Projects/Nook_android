package nook.feature.planner.countdown

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.orNull
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** The countdown value codec (ADR-088): golden bytes, round trip, totality under fuzzing, canonical form. */
class CountdownCodecTest {
    private val config = PropTestConfig(seed = 20_261_225L, iterations = 500)

    private fun valid(title: String, whenever: CountdownWhen, zone: ZoneId? = null): Countdown =
        (Countdown.of(title, whenever, zone) as CountdownCheck.Valid).countdown

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `golden bytes for each kind`() {
        assertArrayEquals(
            bytes(1, 2, 0, 5, 'V'.code, 'i'.code, 's'.code, 'i'.code, 't'.code, 0x07, 0xEB, 3, 3),
            CountdownCodec.encode(valid("Visit", CountdownWhen.OnDay(LocalDate.of(2027, 3, 3)))),
        )
        assertArrayEquals(
            bytes(1, 3, 0, 2, 'U'.code, 's'.code, 2, 29, 0x07, 0xE4),
            CountdownCodec.encode(valid("Us", CountdownWhen.Yearly(2, 29, 2020))),
        )
        val zone = "Asia/Kolkata".map { it.code }.toIntArray()
        assertArrayEquals(
            bytes(1, 1, 1, 3, 'F'.code, 'l'.code, 'y'.code, zone.size, *zone, 0, 0, 1, 0xA3, 0x18, 0x5C, 0x50, 0),
            CountdownCodec.encode(valid("Fly", CountdownWhen.At(MOMENT), ZoneId.of("Asia/Kolkata"))),
        )
        // Without the zone the flag is clear and the zone bytes are absent.
        assertArrayEquals(
            bytes(1, 1, 0, 3, 'F'.code, 'l'.code, 'y'.code, 0, 0, 1, 0xA3, 0x18, 0x5C, 0x50, 0),
            CountdownCodec.encode(valid("Fly", CountdownWhen.At(MOMENT))),
        )
    }

    @Test
    fun `every countdown survives a round trip`() = runTest {
        checkAll(config, countdowns) { countdown ->
            val encoded = CountdownCodec.encode(countdown)
            assertTrue(encoded.size <= CountdownCodec.MAX_BYTES)
            assertEquals(countdown, CountdownCodec.decode(encoded))
        }
    }

    @Test
    fun `decode is total and canonical on random and mutated bytes`() = runTest {
        checkAll(config, Arb.byteArray(Arb.int(0..CountdownCodec.MAX_BYTES + 8), Arb.byte())) { raw ->
            CountdownCodec.decode(raw)?.let { assertCanonical(raw, it) }
        }
        var decoded = 0
        checkAll(config, countdowns, Arb.int(0..1000), Arb.byte()) { countdown, at, value ->
            val mutated = CountdownCodec.encode(countdown)
            mutated[at % mutated.size] = value
            CountdownCodec.decode(mutated)?.let {
                decoded++
                assertCanonical(mutated, it)
            }
        }
        assertTrue("not vacuous: $decoded", decoded > 0)
    }

    /**
     * A decoded value is exactly what the bytes say: it round-trips, and without a zone (whose id the time zone
     * database may spell differently, or drop when unknown) re-encoding gives the very same bytes.
     */
    private fun assertCanonical(raw: ByteArray, decoded: Countdown) {
        assertEquals(decoded, CountdownCodec.decode(CountdownCodec.encode(decoded)))
        if (raw[2].toInt() == 0) assertArrayEquals(raw, CountdownCodec.encode(decoded))
    }

    @Test
    fun `truncated, extended and unknown values are refused`() = runTest {
        checkAll(PropTestConfig(seed = 3L, iterations = 100), countdowns) { countdown ->
            val encoded = CountdownCodec.encode(countdown)
            for (length in 0 until encoded.size) assertNull(CountdownCodec.decode(encoded.copyOf(length)))
            assertNull(CountdownCodec.decode(encoded + 0))
            assertNull(CountdownCodec.decode(encoded.copyOf().also { it[0] = 2 }))
            assertNull(CountdownCodec.decode(encoded.copyOf().also { it[1] = 9 }))
            assertNull(CountdownCodec.decode(encoded.copyOf().also { it[2] = (it[2].toInt() or 2).toByte() }))
        }
    }

    @Test
    fun `invalid fields inside well-formed bytes are refused`() {
        // February 30, an empty title, a title with a control character, a zone on a floating date.
        assertNull(CountdownCodec.decode(bytes(1, 2, 0, 1, 'a'.code, 0x07, 0xEB, 2, 30)))
        assertNull(CountdownCodec.decode(bytes(1, 2, 0, 0, 0x07, 0xEB, 3, 3)))
        assertNull(CountdownCodec.decode(bytes(1, 2, 0, 1, 0x0A, 0x07, 0xEB, 3, 3)))
        assertNull(CountdownCodec.decode(bytes(1, 2, 1, 1, 'a'.code, 3, 'U'.code, 'T'.code, 'C'.code, 7, 0xEB, 3, 3)))
        // A title with surrounding spaces is not canonical, and malformed UTF-8 is not a title.
        assertNull(CountdownCodec.decode(bytes(1, 2, 0, 2, ' '.code, 'a'.code, 0x07, 0xEB, 3, 3)))
        assertNull(CountdownCodec.decode(bytes(1, 2, 0, 2, 0xC3, 0x28, 0x07, 0xEB, 3, 3)))
        // A year outside 1900 to 2200.
        assertNull(CountdownCodec.decode(bytes(1, 2, 0, 1, 'a'.code, 0x07, 0x6B, 3, 3)))
    }

    @Test
    fun `a zone this phone does not know is dropped, not the countdown`() {
        val unknown = "Mars/Olympus".map { it.code }.toIntArray()
        val decoded = CountdownCodec.decode(
            bytes(1, 1, 1, 1, 'a'.code, unknown.size, *unknown, 0, 0, 1, 0xA3, 0x18, 0x5C, 0x50, 0),
        )
        assertEquals(valid("a", CountdownWhen.At(MOMENT)), decoded)
    }

    @Test
    fun `the time zone is never in the bytes unless its switch is on (rule 11)`() {
        val kolkata = ZoneId.of("Asia/Kolkata")
        val now = MOMENT
        val draft = CountdownDraft.from(null, now, kolkata).copy(allDay = false)
        val off = (draft.toCountdown("Call", kolkata) as CountdownCheck.Valid).countdown
        assertNull(off.zone)
        val offBytes = CountdownCodec.encode(off)
        assertEquals(0, offBytes[2].toInt())
        assertFalse(contains(offBytes, kolkata.id.toByteArray(Charsets.US_ASCII)))
        assertFalse(contains(offBytes, "Kolkata".toByteArray(Charsets.US_ASCII)))
        val on = (draft.copy(shareZone = true).toCountdown("Call", kolkata) as CountdownCheck.Valid).countdown
        assertTrue(contains(CountdownCodec.encode(on), kolkata.id.toByteArray(Charsets.US_ASCII)))
        // A floating date never carries a zone, even with the switch on.
        val allDay = draft.copy(allDay = true, shareZone = true).toCountdown("Day", kolkata)
        assertNull((allDay as CountdownCheck.Valid).countdown.zone)
        val yearly = draft.copy(yearly = true, shareZone = true).toCountdown("Day", kolkata)
        assertNull((yearly as CountdownCheck.Valid).countdown.zone)
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { start -> needle.indices.all { haystack[start + it] == needle[it] } }

    private companion object {
        /** 2027-01-15T08:00:00Z. */
        const val MOMENT = 1_800_000_000_000L

        /** Whole pieces only (never half an emoji), as long as the title stays within its bounds. */
        val titles: Arb<String> = Arb.list(
            Arb.element("a", "Z", "7", " ", "é", "ß", "東", "😀", "👩‍❤️‍👨", "-", "."),
            1..40,
        ).map { pieces ->
            pieces.fold("") { title, piece ->
                val longer = title + piece
                if (Countdown.titleProblem(longer.trim()) == null || longer.isBlank()) longer else title
            }.trim().ifEmpty { "x" }
        }

        val zones: Arb<ZoneId?> = Arb.element(
            ZoneId.of("Asia/Kolkata"),
            ZoneId.of("Pacific/Auckland"),
            ZoneId.of("America/New_York"),
            ZoneId.of("UTC"),
            ZoneId.of("UTC+05:30"),
        ).orNull()

        val whens: Arb<CountdownWhen> = Arb.choice(
            Arb.long(-2_208_988_800_000L..7_258_118_399_999L).map { CountdownWhen.At(it) },
            Arb.long(LocalDate.of(1900, 1, 1).toEpochDay()..LocalDate.of(2200, 12, 31).toEpochDay())
                .map { CountdownWhen.OnDay(LocalDate.ofEpochDay(it)) },
            Arb.bind(Arb.int(1..12), Arb.int(1..31), Arb.int(1900..2200).orNull()) { month, day, since ->
                val length = LocalDate.of(2000, month, 1).lengthOfMonth()
                val fixedDay = day.coerceAtMost(length)
                val sinceOk = since?.takeIf { LocalDate.of(it, month, 1).lengthOfMonth() >= fixedDay }
                CountdownWhen.Yearly(month, fixedDay, sinceOk)
            },
        )

        val countdowns: Arb<Countdown> = Arb.bind(titles, whens, zones) { title, whenever, zone ->
            valid(title, whenever, zone.takeIf { whenever is CountdownWhen.At })
        }

        private fun valid(title: String, whenever: CountdownWhen, zone: ZoneId?): Countdown =
            (Countdown.of(title, whenever, zone) as CountdownCheck.Valid).countdown
    }
}
