package nook.core.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bundled "Would you rather" deck (ADR-099, rule 14): it validates, every card has two clean options, identifiers
 * are unique, and a draw gives distinct cards, the same for the same game on two phones.
 */
class RatherDeckTest {
    private val deck = requireNotNull(RatherDeck.from(ShippedRatherDeck.text))

    @Test
    fun `the shipped deck validates with varied cards`() {
        assertTrue(deck.size >= 50)
        assertEquals(deck.size, deck.cards.map { it.id }.toSet().size)
        val categories = deck.cards.map { it.category }.toSet()
        assertEquals(setOf("fun", "cozy", "food", "travel", "future", "long-distance"), categories)
        deck.cards.forEach { card ->
            assertTrue(card.first.isNotBlank() && card.second.isNotBlank() && card.first != card.second)
            assertTrue(DeckFormat.safeText(card.first) && DeckFormat.safeText(card.second))
        }
    }

    @Test
    fun `cards without exactly two options are refused`() {
        assertNull(RatherDeck.from("1\tfun\tOnly one option"))
        assertNull(RatherDeck.from("1\tfun\tA | B | C"))
        assertNull(RatherDeck.from("1\tfun\tA |  B"))
        assertNull(RatherDeck.from("1\tfun\t | B"))
        assertNotNull(RatherDeck.from("1\tfun\tA | B"))
    }

    @Test
    fun `a draw is distinct, deterministic and fits a game`() {
        val seed = ByteArray(16) { it.toByte() }
        val drawn = deck.draw(seed, WouldYouRather.ROUNDS)
        assertEquals(WouldYouRather.ROUNDS, drawn.toSet().size)
        assertEquals(drawn, requireNotNull(RatherDeck.from(ShippedRatherDeck.text)).draw(seed, WouldYouRather.ROUNDS))
        assertTrue(drawn.all { deck[it] != null })
        assertNotNull(WouldYouRather.initial(setupOf(params = WouldYouRather.params(drawn))))
    }
}
