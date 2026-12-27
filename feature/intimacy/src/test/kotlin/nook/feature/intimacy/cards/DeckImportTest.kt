package nook.feature.intimacy.cards

import nook.feature.intimacy.wire.CardWire
import nook.feature.intimacy.wire.HeatLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The local deck import (ADR-121 item 3): the format, the bounds, the content rule (a deck that marks a card graphic or
 * explicit is refused whole, while card text is never read for meaning), and totality: random bytes, random text and
 * random mutations of a valid deck always give a result, never an exception, and every card of a valid result keeps
 * the card rules.
 */
class DeckImportTest {
    private fun parse(text: String): DeckImportResult = DeckImport.parse(text.toByteArray(Charsets.UTF_8))

    @Test
    fun `a deck parses with comments, a byte-order mark, CRLF and optional tags`() {
        val text = "\uFEFF# Our deck\r\nromantic\tWhat made you smile today?\r\n\r\n" +
            "Spicy\tWhat would you whisper to me right now?\tlate,us\nflirty\tYour best first-date line?\t\n"
        val result = parse(text) as DeckImportResult.Valid
        assertEquals(
            listOf(HeatLevel.Romantic, HeatLevel.Spicy, HeatLevel.Flirty),
            result.cards.map { it.level },
        )
        assertEquals("What would you whisper to me right now?", result.cards[1].text)
    }

    @Test
    fun `a deck marked graphic or explicit is refused whole, by level or by tag`() {
        for (word in DeckImport.GRAPHIC_WORDS) {
            assertEquals(
                DeckImportResult.Invalid(ImportProblem.GraphicFlagged, 2),
                parse("romantic\tHello\n$word\tAnything\n"),
            )
            assertEquals(
                DeckImportResult.Invalid(ImportProblem.GraphicFlagged, 2),
                parse("romantic\tHello\nspicy\tAnything\tus,$word\n"),
            )
        }
        assertEquals(DeckImportResult.Invalid(ImportProblem.GraphicFlagged, 1), parse("EXPLICIT\tAnything"))
    }

    @Test
    fun `the text of a card is never judged`() {
        // Words in the couple's own text are theirs: only the deck's own labels can refuse it.
        val result = parse("spicy\tA graphic novel we both love?\nsensual\tExplicitly tell me one wish")
        assertTrue(result is DeckImportResult.Valid)
    }

    @Test
    fun `each malformed line is refused with its number`() {
        assertEquals(DeckImportResult.Invalid(ImportProblem.Columns, 1), parse("romantic"))
        assertEquals(DeckImportResult.Invalid(ImportProblem.Columns, 1), parse("romantic\ta\tb\tc"))
        assertEquals(DeckImportResult.Invalid(ImportProblem.Level, 2), parse("romantic\tok\nwild\tno"))
        assertEquals(DeckImportResult.Invalid(ImportProblem.Text, 1), parse("romantic\t padded "))
        assertEquals(DeckImportResult.Invalid(ImportProblem.Text, 1), parse("romantic\t"))
        assertEquals(DeckImportResult.Invalid(ImportProblem.Text, 1), parse("romantic\tbad\u202Edirection"))
        assertEquals(DeckImportResult.Invalid(ImportProblem.Text, 1), parse("romantic\t" + "a".repeat(301)))
        assertEquals(DeckImportResult.Invalid(ImportProblem.Tags, 1), parse("romantic\tok\tNot Valid!"))
        assertEquals(DeckImportResult.Invalid(ImportProblem.Empty, 0), parse("# only a comment\n\n"))
        assertEquals(
            DeckImportResult.Invalid(ImportProblem.NotText, 0),
            DeckImport.parse(byteArrayOf(0x72, 0xC3.toByte(), 0x28)),
        )
    }

    @Test
    fun `bounds - size, card count and duplicates`() {
        assertEquals(
            DeckImportResult.Invalid(ImportProblem.TooLarge, 0),
            DeckImport.parse(ByteArray(DeckImport.MAX_BYTES + 1) { 'a'.code.toByte() }),
        )
        val full = (1..DeckImport.MAX_CARDS).joinToString("\n") { "flirty\tCard $it" }
        assertEquals(DeckImport.MAX_CARDS, (parse(full) as DeckImportResult.Valid).cards.size)
        assertEquals(
            DeckImportResult.Invalid(ImportProblem.TooManyCards, DeckImport.MAX_CARDS + 1),
            parse("$full\nflirty\tOne more"),
        )
        // A duplicate is kept once and does not count against the bound.
        assertEquals(DeckImport.MAX_CARDS, (parse("$full\nflirty\tCard 1") as DeckImportResult.Valid).cards.size)
    }

    @Test
    fun `fuzz - random bytes, random text and mutated decks always give a result`() {
        val random = Random(121)
        val seed = "romantic\tWhat made you smile?\nflirty\tFirst-date line?\tus\nspicy\tA wish for tonight?\n"
            .toByteArray(Charsets.UTF_8)
        val alphabet = "\t\n\r #abcdefgromanticflirtyspicysensualexplicit,-\u202E\uFEFF é😀"
        repeat(RUNS) { run ->
            val input = when (run % 3) {
                0 -> random.nextBytes(random.nextInt(0, 2048))
                1 -> String(CharArray(random.nextInt(0, 400)) { alphabet[random.nextInt(alphabet.length)] })
                    .toByteArray(Charsets.UTF_8)
                else -> seed.copyOf().also { bytes ->
                    repeat(random.nextInt(1, 6)) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
                }
            }
            when (val result = DeckImport.parse(input)) {
                is DeckImportResult.Valid -> {
                    assertTrue(result.cards.size in 1..DeckImport.MAX_CARDS)
                    assertTrue(result.cards.all { CardWire.validText(it.text) })
                }
                is DeckImportResult.Invalid -> assertTrue(result.line >= 0)
            }
        }
    }

    private companion object {
        const val RUNS = 6_000
    }
}
