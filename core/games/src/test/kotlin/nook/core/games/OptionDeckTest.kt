package nook.core.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The two bundled ADR-120 decks (rule 14) and their schema: both shipped decks validate with four clean, distinct
 * options per card and unique identifiers, malformed cards fail the whole deck closed, and a draw is distinct, the
 * same for the same game on two phones, and starts a valid game.
 */
class OptionDeckTest {
    private fun shipped(asset: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return File(requireNotNull(dir) { "repository root" }, "core/assets/src/main/assets/$asset")
            .readText(Charsets.UTF_8)
    }

    private val knowMe = requireNotNull(OptionDeck.from(shipped(OptionDeck.KNOW_ME)))
    private val wavelength = requireNotNull(OptionDeck.from(shipped(OptionDeck.WAVELENGTH)))

    @Test
    fun `the shipped decks validate with varied cards`() {
        listOf(knowMe to KNOW_ME_CATEGORIES, wavelength to WAVELENGTH_CATEGORIES).forEach { (deck, categories) ->
            assertTrue(deck.size >= MIN_CARDS)
            assertEquals(deck.size, deck.cards.map { it.id }.toSet().size)
            assertEquals(categories, deck.cards.map { it.category }.toSet())
            deck.cards.forEach { card ->
                assertEquals(PickRounds.OPTIONS, card.options.size)
                assertEquals(PickRounds.OPTIONS, card.options.toSet().size)
                assertTrue((card.options + card.prompt).all(DeckFormat::safeText))
            }
        }
    }

    @Test
    fun `cards without exactly four clean distinct options are refused`() {
        assertNotNull(OptionDeck.from("1\tus\tPrompt | A | B | C | D"))
        assertNull(OptionDeck.from("1\tus\tPrompt | A | B | C"))
        assertNull(OptionDeck.from("1\tus\tPrompt | A | B | C | D | E"))
        assertNull(OptionDeck.from("1\tus\tPrompt | A | B | C | A"))
        assertNull(OptionDeck.from("1\tus\tPrompt | A |  B | C | D"))
        assertNull(OptionDeck.from("1\tus\t | A | B | C | D"))
        // One bad card fails the whole deck (fail closed).
        assertNull(OptionDeck.from("1\tus\tPrompt | A | B | C | D\n2\tus\tPrompt | A"))
    }

    @Test
    fun `a draw is distinct, deterministic and starts a valid game`() {
        val seed = ByteArray(16) { (it * 3).toByte() }
        listOf(knowMe to KnowMe, wavelength to Wavelength).forEach { (deck, module) ->
            val drawn = deck.draw(seed, PickRounds.ROUNDS)
            assertEquals(PickRounds.ROUNDS, drawn.toSet().size)
            assertEquals(drawn, deck.draw(seed, PickRounds.ROUNDS))
            assertTrue(drawn.all { deck[it] != null })
            assertNotNull(module.initial(setupOf(params = module.params(drawn))))
        }
        assertTrue(runCatching { knowMe.draw(seed, PickRounds.MAX_ROUNDS + 1) }.isFailure)
    }

    private companion object {
        const val MIN_CARDS = 40
        val KNOW_ME_CATEGORIES = setOf("everyday", "tastes", "us", "dreams", "me")
        val WAVELENGTH_CATEGORIES = setOf("cosy", "nature", "food", "travel", "us", "emoji")
    }
}
