package nook.core.games

/** One card of a content deck: a stable identifier, a category and its text. */
data class Card(val id: Int, val category: String, val text: String)

/** A validated deck: cards in file order with unique identifiers. Lookups by identifier are O(1). */
class Deck private constructor(val cards: List<Card>) {
    private val byId: Map<Int, Card> = cards.associateBy { it.id }

    operator fun get(id: Int): Card? = byId[id]

    val size: Int get() = cards.size

    companion object {
        internal fun of(cards: List<Card>): Deck = Deck(cards)
    }
}

/** Why a deck was refused, with the 1-based line where it was found (0 for the whole file). */
enum class DeckProblem { TooLarge, Columns, Identifier, Duplicate, Category, Text, Empty, TooManyCards }

/** The result of [DeckFormat.parse]: a deck, or the first problem found. */
sealed interface DeckParse {
    data class Valid(val deck: Deck) : DeckParse

    data class Invalid(val problem: DeckProblem, val line: Int) : DeckParse
}

/**
 * The content deck schema (FUN_ACTIVITIES.md section 1: "decks are plain data files with a schema", ADR-095). A deck is
 * UTF-8 text, one card per line: `id<TAB>category<TAB>text`. Lines that are empty or start with `#` are comments.
 *
 * - id: decimal 1 to 65535, no sign or leading zero, unique in the deck; stable forever, since phones refer to cards
 *   by it.
 * - category: 1 to 24 characters of `a-z` and `-`.
 * - text: 1 to [MAX_TEXT] characters (code points), trimmed, with no control characters (tabs included), direction
 *   overrides or isolates, line or paragraph separators, or lone surrogates.
 *
 * The parser is total: any input gives a [DeckParse], never an exception. Bounds: [MAX_CHARS] characters of input and
 * [MAX_CARDS] cards. Cost: O(n) in the input length.
 */
object DeckFormat {
    const val MAX_CHARS = 512 * 1024
    const val MAX_CARDS = 2000
    const val MAX_TEXT = 300
    const val MAX_ID = 0xFFFF
    private const val MAX_CATEGORY = 24
    private const val MAX_ID_DIGITS = 5
    private const val COLUMNS = 3

    fun parse(text: String): DeckParse {
        if (text.length > MAX_CHARS) return DeckParse.Invalid(DeckProblem.TooLarge, 0)
        val cards = ArrayList<Card>()
        val seen = HashSet<Int>()
        var number = 0
        for (raw in text.lineSequence()) {
            number++
            val line = raw.removeSuffix("\r")
            if (line.isBlank() || line.startsWith("#")) continue
            val cells = line.split('\t')
            val card = card(cells) ?: return DeckParse.Invalid(problem(cells), number)
            if (!seen.add(card.id)) return DeckParse.Invalid(DeckProblem.Duplicate, number)
            if (cards.size == MAX_CARDS) return DeckParse.Invalid(DeckProblem.TooManyCards, number)
            cards += card
        }
        return if (cards.isEmpty()) DeckParse.Invalid(DeckProblem.Empty, 0) else DeckParse.Valid(Deck.of(cards))
    }

    /** True when [text] is acceptable card text (also used for answers' character rules). */
    fun safeText(text: String): Boolean = text.isNotEmpty() && text.trim() == text && validCodePoints(text)

    private fun card(cells: List<String>): Card? {
        if (cells.size != COLUMNS) return null
        val id = identifier(cells[0]) ?: return null
        val category = cells[1].takeIf(::validCategory) ?: return null
        val body = cells[2]
        return if (safeText(body) && body.codePointCount(0, body.length) <= MAX_TEXT) Card(id, category, body) else null
    }

    private fun problem(cells: List<String>): DeckProblem = when {
        cells.size != COLUMNS -> DeckProblem.Columns
        identifier(cells[0]) == null -> DeckProblem.Identifier
        !validCategory(cells[1]) -> DeckProblem.Category
        else -> DeckProblem.Text
    }

    private fun identifier(cell: String): Int? {
        val digitsOnly = cell.isNotEmpty() && cell.length <= MAX_ID_DIGITS && cell.all { it in '0'..'9' }
        if (!digitsOnly || cell.startsWith("0")) return null
        return cell.toInt().takeIf { it in 1..MAX_ID }
    }

    private fun validCategory(cell: String): Boolean =
        cell.length in 1..MAX_CATEGORY && cell.all { it in 'a'..'z' || it == '-' }

    private fun validCodePoints(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return false
                i += 2
                continue
            }
            if (Character.isLowSurrogate(c) || forbidden(c.code)) return false
            i++
        }
        return true
    }

    /** Controls, direction embeddings and overrides, isolates, and line and paragraph separators. */
    fun forbidden(point: Int): Boolean = Character.isISOControl(point) || point in BIDI_EMBEDDINGS ||
        point in BIDI_ISOLATES || point == LINE_SEPARATOR || point == PARAGRAPH_SEPARATOR

    private val BIDI_EMBEDDINGS = 0x202A..0x202E
    private val BIDI_ISOLATES = 0x2066..0x2069
    private const val LINE_SEPARATOR = 0x2028
    private const val PARAGRAPH_SEPARATOR = 0x2029
}
