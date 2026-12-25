package nook.feature.sealed

import nook.core.protocol.chat.MessageId
import nook.core.protocol.sealed.RevealAt
import nook.core.protocol.sealed.SealedLetter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.random.Random

/** The seal and reveal state machine (ADR-089): arrival, reveal, opening, monotonic phases, the clock's say. */
class SealedLedgerTest {
    private val utc: ZoneId = ZoneOffset.UTC

    private fun id(n: Int): MessageId = MessageId.of(START + n, ByteArray(MessageId.SIZE - 6) { n.toByte() })

    private fun received(n: Int, at: Long, text: String = "letter $n") =
        Letter(id(n), SealedLetter(RevealAt.Moment(at), text), received = true)

    @Test
    fun `a letter arrives sealed, without its words, and is pinned`() {
        val result = SealedLedger.evaluate(
            listOf(received(1, START + HOUR)),
            emptyMap(),
            ClockVerdict.Trusted(START),
            utc,
        )
        val letter = result.received.single()
        assertEquals(LetterPhase.Sealed, letter.phase)
        assertNull("no text before it opens", letter.text)
        assertEquals(START + HOUR, letter.dueAt)
        assertEquals(LetterRecord(LetterPhase.Sealed, START + HOUR), result.records[id(1)])
        assertEquals(listOf(START + HOUR), result.upcoming)
        assertEquals(0, result.newlyReady)
        assertTrue(result.changed)
    }

    @Test
    fun `it becomes ready at its instant, not a millisecond before`() {
        val letters = listOf(received(1, START + HOUR))
        val sealed = SealedLedger.evaluate(letters, emptyMap(), ClockVerdict.Trusted(START), utc).records
        val before = SealedLedger.evaluate(letters, sealed, ClockVerdict.Trusted(START + HOUR - 1), utc)
        assertEquals(LetterPhase.Sealed, before.received.single().phase)
        assertFalse(before.changed)
        val at = SealedLedger.evaluate(letters, sealed, ClockVerdict.Trusted(START + HOUR), utc)
        assertEquals(LetterPhase.Ready, at.received.single().phase)
        assertNull("ready still shows no words", at.received.single().text)
        assertEquals(1, at.newlyReady)
        assertTrue(at.upcoming.isEmpty())
    }

    @Test
    fun `nothing opens while the clock is rewound, and an open letter stays open`() {
        val letters = listOf(received(1, START + HOUR), received(2, START + 2 * HOUR))
        val first = SealedLedger.evaluate(letters, emptyMap(), ClockVerdict.Trusted(START + HOUR), utc)
        assertEquals(1, first.newlyReady)
        val rewound = SealedLedger.evaluate(letters, first.records, ClockVerdict.Rewound(DAY), utc)
        // Letter 1 was ready before the rewind: it stays ready. Letter 2 stays sealed.
        assertEquals(LetterPhase.Ready, rewound.received.first { it.id == id(1) }.phase)
        assertEquals(LetterPhase.Sealed, rewound.received.first { it.id == id(2) }.phase)
        assertEquals(0, rewound.newlyReady)
        // Even a verdict far in the future cannot open a letter while rewound; an Ahead verdict opens by real time.
        val ahead = SealedLedger.evaluate(letters, first.records, ClockVerdict.Ahead(START + HOUR + 1, DAY), utc)
        assertEquals(LetterPhase.Sealed, ahead.received.first { it.id == id(2) }.phase)
    }

    @Test
    fun `only a ready letter opens, and then its words show`() {
        val letters = listOf(received(1, START + HOUR, "words"))
        val sealed = SealedLedger.evaluate(letters, emptyMap(), ClockVerdict.Trusted(START), utc).records
        assertNull("a sealed letter cannot be opened", SealedLedger.open(sealed, id(1)))
        assertNull("an unknown letter cannot be opened", SealedLedger.open(sealed, id(9)))
        val ready = SealedLedger.evaluate(letters, sealed, ClockVerdict.Trusted(START + HOUR), utc).records
        val opened = SealedLedger.open(ready, id(1))!!
        assertNull("opening twice changes nothing", SealedLedger.open(opened, id(1)))
        val shown = SealedLedger.evaluate(letters, opened, ClockVerdict.Rewound(DAY), utc).received.single()
        assertEquals(LetterPhase.Opened, shown.phase)
        assertEquals("words", shown.text)
    }

    @Test
    fun `a letter that arrives after its time opens at once (offline at reveal time)`() {
        val result = SealedLedger.evaluate(
            listOf(received(1, START - DAY)),
            emptyMap(),
            ClockVerdict.Trusted(START),
            utc,
        )
        assertEquals(LetterPhase.Ready, result.received.single().phase)
        assertEquals(1, result.newlyReady)
    }

    @Test
    fun `sent letters are listed with their words and never get records`() {
        val sent = Letter(id(1), SealedLetter(RevealAt.Moment(START + HOUR), "mine"), received = false)
        val result = SealedLedger.evaluate(listOf(sent), emptyMap(), ClockVerdict.Trusted(START + DAY), utc)
        assertEquals("mine", result.sent.single().text)
        assertTrue(result.received.isEmpty())
        assertTrue(result.records.isEmpty())
        assertTrue(result.upcoming.isEmpty())
    }

    @Test
    fun `phases never go back and upcoming stays bounded and sorted, whatever the order of passes`() {
        val random = Random(SEED)
        repeat(ROUNDS) {
            val letters = List(random.nextInt(1, 40)) { n -> received(n, START + random.nextLong(0, 10 * DAY)) }
            var records = emptyMap<MessageId, LetterRecord>()
            var now = START
            repeat(PASSES) {
                val verdict = when (random.nextInt(3)) {
                    0 -> ClockVerdict.Rewound(random.nextLong(1, DAY))
                    1 -> ClockVerdict.Ahead(now, random.nextLong(1, DAY))
                    else -> ClockVerdict.Trusted(now)
                }
                val result = SealedLedger.evaluate(letters, records, verdict, utc)
                for ((key, before) in records) {
                    val after = result.records.getValue(key)
                    assertTrue("$before -> $after", after.phase.ordinal >= before.phase.ordinal)
                    assertEquals("the pin never moves", before.pinned, after.pinned)
                }
                assertTrue(result.upcoming.size <= SealedLedger.MAX_UPCOMING)
                assertEquals(result.upcoming.sorted(), result.upcoming)
                result.received.filter { it.phase != LetterPhase.Opened }.forEach { assertNull(it.text) }
                records = result.records
                if (random.nextInt(4) == 0) {
                    records = SealedLedger.open(records, letters.random(random).id) ?: records
                }
                now += random.nextLong(0, DAY)
            }
        }
    }

    private companion object {
        const val START = 1_767_225_600_000L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        const val SEED = 89L
        const val ROUNDS = 200
        const val PASSES = 30
    }
}
