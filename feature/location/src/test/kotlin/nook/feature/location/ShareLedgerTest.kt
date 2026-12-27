package nook.feature.location

import nook.core.location.CoarseLevel
import nook.core.location.GeoPoint
import nook.core.location.PrecisionTransform
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.StopReason
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

/** The stop ledger's text and sealed forms, and the HKDF-derived grid (ADR-106 amendments). */
class ShareLedgerTest {
    private fun id(n: Int): LocationId = LocationId.of(ByteArray(LocationId.SIZE) { (n + it + 1).toByte() })!!

    private fun stop(n: Int, reason: StopReason = StopReason.Stopped) = LocationMessage.Stop(id(n), reason)

    private val full = LedgerState(
        live = LiveEntry(id(1), reserved = 512, bootDeadline = 9_000_000, bootWritten = 1_000),
        owed = listOf(OwedStop(stop(2), 1_700_000_000_000), OwedStop(stop(3, StopReason.Expired), 5)),
        refused = listOf(id(4)),
        clears = listOf(OwedClear(TOPIC, setOf("broker-1", "broker-2"), 1_700_000_000_000, 5_000, 10, false, "0f9e")),
        ended = listOf(EndedShare(id(5), 1_700_000_000_000)),
    )

    @Test
    fun theLedgerRoundTripsAndIsRedacted() {
        assertEquals(full, LedgerCodec.decode(LedgerCodec.encode(full)))
        assertEquals(LedgerState(), LedgerCodec.decode(LedgerCodec.encode(LedgerState())))
        assertFalse(full.toString().contains(id(1).hex()))
        assertFalse(full.live.toString().contains("512"))
        assertFalse(full.owed.first().toString().contains(id(2).hex()))
        assertFalse(full.clears.first().toString().contains(TOPIC))
        assertFalse(full.ended.first().toString().contains(id(5).hex()))
    }

    @Test
    fun anyDamageDecodesToNullOrAWellFormedState() {
        val text = LedgerCodec.encode(full)
        val random = Random(7)
        repeat(MUTATIONS) {
            val chars = text.toCharArray()
            chars[random.nextInt(chars.size)] = ALPHABET[random.nextInt(ALPHABET.length)]
            // Total: null, or a value that encodes back to itself (bounded, well formed).
            val decoded = LedgerCodec.decode(String(chars)) ?: return@repeat
            assertEquals(decoded, LedgerCodec.decode(LedgerCodec.encode(decoded)))
        }
        val tooLong = "x".repeat(LedgerCodec.MAX_TEXT + 1)
        val damaged =
            listOf(null, "", "v1|-||", "v2|-|", "v2|zz,1,2,3||", "v2|-|00:1|", "v2|-|0102030405060708:1|", tooLong)
        damaged.forEach { assertNull(it, LedgerCodec.decode(it)) }
        assertNull(LedgerCodec.decode("v2|${id(1).hex()},-1,2,3||"))
    }

    @Test
    fun owedAndRefusedAreBoundedOnePerShareAndLapse() {
        var state = LedgerState()
        repeat(LedgerState.MAX_OWED + 5) { state = state.owing(stop(it), 1_000L + it) }
        assertEquals(LedgerState.MAX_OWED, state.owed.size)
        state = state.owing(stop(LedgerState.MAX_OWED + 4, StopReason.Unavailable), 9_999)
        assertEquals(LedgerState.MAX_OWED, state.owed.size)
        assertEquals(StopReason.Unavailable, state.owed.last().stop.reason)
        repeat(LedgerState.MAX_REFUSED + 3) { state = state.refusing(id(it)) }
        assertEquals(LedgerState.MAX_REFUSED, state.refused.size)
        assertTrue(LedgerCodec.encode(state).length <= LedgerCodec.MAX_TEXT)
        assertEquals(listOf(9_999L), state.lapsed(5_000).owed.map { it.untilMillis })
    }

    @Test
    fun aLoadedLedgerKeepsWhatThisProcessAddedAndDropsWhatItStopped() {
        val memory = LedgerState().owing(stop(9), 77).refusing(id(8))
        val merged = full.merged(memory, stopped = listOf(id(1)))
        assertNull("a share this process stopped never comes back", merged.live)
        assertTrue(merged.owed.any { it.stop.share == id(9) } && merged.owed.any { it.stop.share == id(2) })
        assertEquals(listOf(id(4), id(8)), merged.refused)
    }

    @Test
    fun theSealedFormOpensOnlyWithItsKeyAndHidesTheIds() {
        val wrapper = FakeKeyWrapper()
        val sealed = LedgerSeal.seal(full, wrapper)
        assertNotNull(sealed)
        assertFalse(sealed!!.contains(id(1).hex()))
        assertEquals(LedgerRead.Loaded(full), LedgerSeal.open(sealed, wrapper))
        val other = FakeKeyWrapper(SeededRandomSource(OTHER))
        assertEquals("another key opens nothing", LedgerRead.Damaged, LedgerSeal.open(sealed, other))
        val at = sealed.length - 6
        val tampered = sealed.replaceRange(at, at + 1, if (sealed[at] == 'A') "B" else "A")
        assertEquals(LedgerRead.Damaged, LedgerSeal.open(tampered, wrapper))
        assertEquals(LedgerRead.Damaged, LedgerSeal.open("not base64!", wrapper))
        val nothing = LedgerSeal.open(null, wrapper)
        assertEquals("nothing kept is an empty ledger", LedgerRead.Loaded(LedgerState()), nothing)
        wrapper.unavailable = true
        assertNull("no key to seal with", LedgerSeal.seal(full, wrapper))
    }

    /**
     * Each edge is moved by its own secret amount derived with HKDF: within the band of 0.2 of a cell either way, the
     * same for every walk, and different from pairing to pairing.
     */
    @Test
    fun theGridIsDerivedFromTheSeedAndItsEdgeShiftsVaryByPairing() {
        assertNull(GridSeed.of(ByteArray(GRID_SEED - 1)))
        val level = CoarseLevel.Approximate
        val shifts = (0 until PAIRINGS).map { n ->
            val seed = GridSeed.of(ByteArray(GRID_SEED) { (n * 7 + it).toByte() })!!
            assertEquals("GridSeed(redacted)", seed.toString())
            val shift = edgeShift(seed, level)
            assertEquals("deterministic per pairing", shift, edgeShift(seed, level), 0.0)
            seed.close()
            shift
        }
        shifts.forEach { assertTrue("$it", abs(it) <= PrecisionTransform.MAX_SHIFT_FRACTION * level.cellMeters + STEP) }
        assertTrue("shifts differ between pairings", shifts.max() - shifts.min() >= 0.1 * level.cellMeters)
    }

    /** Walks north from a cell centre in 1 m steps; metres north of the unshifted edge where the cell changed. */
    private fun edgeShift(seed: GridSeed, level: CoarseLevel): Double {
        val firstCell = PrecisionTransform.cellOf(GeoPoint.of(51.5, -0.12), level, seed.key)
        val centre = PrecisionTransform.centre(firstCell, seed.key)
        val edge = centre.latitude + level.cellMeters / METERS_PER_DEGREE / 2
        var metres = 0.0
        while (metres < level.cellMeters) {
            metres += STEP
            val point = GeoPoint.of(centre.latitude + metres / METERS_PER_DEGREE, centre.longitude)
            if (PrecisionTransform.cellOf(point, level, seed.key) != firstCell) {
                return (point.latitude - edge) * METERS_PER_DEGREE
            }
        }
        error("never changed")
    }

    private companion object {
        val TOPIC = "a".repeat(32)
        const val MUTATIONS = 2_000
        const val OTHER = 99L
        const val ALPHABET = "0123456789abcdefv|,:;-xZ"
        const val GRID_SEED = 16
        const val PAIRINGS = 40
        const val STEP = 1.0
        const val METERS_PER_DEGREE = 111_320.0
    }
}
