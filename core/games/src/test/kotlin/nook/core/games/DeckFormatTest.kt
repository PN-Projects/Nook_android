package nook.core.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The deck schema (FR-FUN-3, ADR-095): valid decks, every refusal with its line, and totality on random input. */
class DeckFormatTest {
    private fun valid(text: String): Deck = (DeckFormat.parse(text) as DeckParse.Valid).deck

    private fun invalid(text: String): DeckParse.Invalid = DeckFormat.parse(text) as DeckParse.Invalid

    @Test
    fun `a deck with comments and blank lines parses in order`() {
        val deck = valid("# heading\n\n1\tfun\tWhat made you smile?\r\n7\tlong-distance\tWhat do you miss?\n")
        assertEquals(listOf(1, 7), deck.cards.map { it.id })
        assertEquals("long-distance", deck[7]!!.category)
        assertEquals("What made you smile?", deck[1]!!.text)
        assertEquals(null, deck[2])
    }

    @Test
    fun `refusals name the problem and line`() {
        assertEquals(DeckParse.Invalid(DeckProblem.Columns, 2), invalid("1\tfun\tOk\n2\tfun"))
        assertEquals(DeckProblem.Identifier, invalid("0\tfun\tNo zero").problem)
        assertEquals(DeckProblem.Identifier, invalid("01\tfun\tNo leading zero").problem)
        assertEquals(DeckProblem.Identifier, invalid("65536\tfun\tToo big").problem)
        assertEquals(DeckProblem.Identifier, invalid("-1\tfun\tSigned").problem)
        assertEquals(DeckProblem.Duplicate, invalid("1\tfun\tA\n1\tfun\tB").problem)
        assertEquals(DeckProblem.Category, invalid("1\tFun\tUpper case").problem)
        assertEquals(DeckProblem.Text, invalid("1\tfun\t padded ").problem)
        assertEquals(DeckProblem.Text, invalid("1\tfun\tbidi \u202E trick").problem)
        assertEquals(DeckProblem.Text, invalid("1\tfun\t" + "x".repeat(DeckFormat.MAX_TEXT + 1)).problem)
        assertEquals(DeckProblem.Text, invalid("1\tfun\tlone \uD800 surrogate").problem)
        assertEquals(DeckParse.Invalid(DeckProblem.Empty, 0), invalid("# nothing\n"))
        assertEquals(DeckParse.Invalid(DeckProblem.TooLarge, 0), invalid("#".repeat(DeckFormat.MAX_CHARS + 1)))
    }

    @Test
    fun `the card count is bounded`() {
        val lines = (1..DeckFormat.MAX_CARDS + 1).joinToString("\n") { "$it\tfun\tQ$it" }
        assertEquals(DeckProblem.TooManyCards, invalid(lines).problem)
    }

    @Test
    fun `surrogate pairs are fine`() {
        assertEquals("Pick an emoji \uD83D\uDE00", valid("1\tfun\tPick an emoji \uD83D\uDE00")[1]!!.text)
    }

    @Test
    fun `fuzz - random input always gives a result`() {
        val random = Random(SEED)
        val alphabet = "0123456789\t\n\r#abc-\u202E\uD800 xyz"
        repeat(RUNS) {
            val text =
                buildString { repeat(random.nextInt(0, 200)) { append(alphabet[random.nextInt(alphabet.length)]) } }
            val result = DeckFormat.parse(text)
            assertTrue(result is DeckParse.Valid || result is DeckParse.Invalid)
        }
    }

    private companion object {
        const val SEED = 95
        const val RUNS = 2000
    }
}
