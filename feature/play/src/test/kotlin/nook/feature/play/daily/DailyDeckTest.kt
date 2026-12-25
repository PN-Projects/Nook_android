package nook.feature.play.daily

import nook.core.games.DeckFormat
import nook.core.games.DeckParse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shipped deck and the daily pick (ADR-095 item 2): the deck validates and has edition 1, the pick is frozen
 * (known answers from an independent Python reference, tools/vectors/games_m9c.py), the same on two phones, every
 * question once per cycle, and never the same question two days running.
 */
class DailyDeckTest {
    private val seed = PlayPhone.PAIR_SEED

    @Test
    fun `the shipped deck validates with at least 60 varied questions`() {
        val deck = (DeckFormat.parse(ShippedDeck.text) as DeckParse.Valid).deck
        assertTrue(deck.size >= 60)
        assertEquals(DailyDeck.EDITION_SIZE, (1..DailyDeck.EDITION_SIZE).count { deck[it] != null })
        val categories = deck.cards.map { it.category }.toSet()
        assertEquals(setOf("fun", "deep", "memories", "future", "values", "long-distance"), categories)
        assertEquals(deck.size, deck.cards.map { it.text }.toSet().size)
    }

    @Test
    fun `the pick is frozen`() {
        val days = listOf(20_812, 20_813, 20_814, 20_899, 20_900, 18_262)
        assertEquals(listOf(70, 42, 18, 8, 9, 86), days.map { ShippedDeck.deck.questionFor(seed, it).id })
        val other = ByteArray(32) { it.toByte() }
        assertEquals(listOf(23, 74, 34, 74, 52, 14), days.map { ShippedDeck.deck.questionFor(other, it).id })
    }

    @Test
    fun `both phones pick the same question without talking`() {
        val a = requireNotNull(DailyDeck.from(ShippedDeck.text))
        val b = requireNotNull(DailyDeck.from(ShippedDeck.text))
        for (day in DailyCalendar.FIRST_DAY until DailyCalendar.FIRST_DAY + 3 * DailyDeck.EDITION_SIZE) {
            assertEquals(a.questionFor(seed, day).id, b.questionFor(seed.copyOf(), day).id)
        }
    }

    @Test
    fun `every question comes once per cycle`() {
        val n = DailyDeck.EDITION_SIZE
        val start = (DailyCalendar.FIRST_DAY / n + 1) * n
        repeat(3) { cycle ->
            val ids = (0 until n).map { ShippedDeck.deck.questionFor(seed, start + cycle * n + it).id }
            assertEquals((1..n).toSet(), ids.toSet())
        }
    }

    @Test
    fun `no question shows two days running, across cycle boundaries too`() {
        // Cycle 208 (from day 18,720) would begin with the question that ended cycle 207 (card 29): it is swapped.
        assertEquals(29, ShippedDeck.deck.questionFor(seed, 18_719).id)
        assertEquals(33, ShippedDeck.deck.questionFor(seed, 18_720).id)
        assertEquals(29, ShippedDeck.deck.questionFor(seed, 18_721).id)
        var previous = ShippedDeck.deck.questionFor(seed, DailyCalendar.FIRST_DAY).id
        for (day in DailyCalendar.FIRST_DAY + 1..DailyCalendar.FIRST_DAY + 4000) {
            val id = ShippedDeck.deck.questionFor(seed, day).id
            assertNotEquals(previous, id)
            previous = id
        }
    }

    @Test
    fun `a deck without edition 1 is refused`() {
        assertNull(DailyDeck.from("1\tfun\tOnly one question"))
        assertNull(DailyDeck.from("not a deck"))
    }
}
