package nook.feature.intimacy.cards

import nook.feature.intimacy.wire.CardWire
import nook.feature.intimacy.wire.CustomCard
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.Utf8

/** Why a deck file was refused, with the 1-based line where it was found (0 for the whole file). */
internal enum class ImportProblem {
    /** More than [DeckImport.MAX_BYTES] bytes. */
    TooLarge,

    /** Not valid UTF-8. */
    NotText,

    /** A line without exactly two or three tab-separated columns. */
    Columns,

    /** A level that is none of romantic, flirty, sensual or spicy. */
    Level,

    /**
     * A card the deck itself marks graphic or explicit, by its level or its tags: Nook's levels stop at Spicy and its
     * content rules keep anything marked graphic out (INTIMACY_MODE.md principle 6, FR-INT-5). The whole deck is
     * refused, so nothing of such a deck is ever kept.
     */
    GraphicFlagged,

    /** Card text that breaks the card rules (empty, untrimmed, too long, control or direction characters). */
    Text,

    /** Tags that are not 1 to 64 characters of a-z, 0-9, '-' and ','. */
    Tags,

    /** More than [DeckImport.MAX_CARDS] cards. */
    TooManyCards,

    /** No card at all. */
    Empty,
}

/** The result of [DeckImport.parse]: the cards, or the first problem found. */
internal sealed interface DeckImportResult {
    class Valid(val cards: List<CustomCard>) : DeckImportResult {
        override fun toString(): String = "Valid(${cards.size}, redacted)"
    }

    data class Invalid(val problem: ImportProblem, val line: Int) : DeckImportResult
}

/**
 * A local deck file of the couple's own cards (INTIMACY_MODE.md section 3.4, FR-INT-9, ADR-121 item 3). Read from a
 * file the person picked, in memory, never copied, never uploaded.
 *
 * Format: UTF-8 text (a leading byte-order mark is ignored), one card per line, `level<TAB>text` or
 * `level<TAB>text<TAB>tags`. Lines that are blank or start with `#` are comments; `\r\n` line ends are accepted.
 * - level: `romantic`, `flirty`, `sensual` or `spicy` (case is ignored).
 * - text: the card rules of core:games (1 to 300 characters, trimmed, no control, direction or separator characters).
 * - tags: optional (empty means none), comma-separated, 1 to 64 characters of `a-z`, `0-9`, `-` and `,`.
 *
 * Content rule: a deck that marks any card graphic, as its level ([GRAPHIC_WORDS]) or among its tags, is refused
 * whole ([ImportProblem.GraphicFlagged]). That is the only content check: the text of a card is the couple's own and
 * is never read for meaning, judged or sent anywhere (INTIMACY_MODE.md section 3.2).
 *
 * Total: any bytes give a [DeckImportResult], never an exception. Bounded: [MAX_BYTES] bytes and [MAX_CARDS] cards;
 * duplicate cards (same level and text) are kept once. O(n) in the input length.
 */
internal object DeckImport {
    const val MAX_BYTES = 64 * 1024
    const val MAX_CARDS = 200
    private const val MAX_TAGS = 64
    private const val MIN_COLUMNS = 2
    private const val MAX_COLUMNS = 3
    private const val BOM = '\uFEFF'

    /** Levels or tags that mark a card graphic: such a deck is not imported. */
    val GRAPHIC_WORDS: Set<String> = setOf("graphic", "explicit", "nsfw", "xxx", "porn", "x-rated", "hardcore")

    fun parse(bytes: ByteArray): DeckImportResult {
        if (bytes.size > MAX_BYTES) return DeckImportResult.Invalid(ImportProblem.TooLarge, 0)
        val text = Utf8.strict(bytes) ?: return DeckImportResult.Invalid(ImportProblem.NotText, 0)
        return parseText(text.removePrefix(BOM.toString()))
    }

    @Suppress("ReturnCount") // A total parser: each bound is its own refusal.
    private fun parseText(text: String): DeckImportResult {
        val cards = LinkedHashMap<Pair<HeatLevel, String>, CustomCard>()
        var number = 0
        for (raw in text.splitToSequence('\n')) {
            number++
            val line = raw.removeSuffix("\r")
            if (line.isBlank() || line.startsWith("#")) continue
            val cells = line.split('\t')
            if (cells.size !in MIN_COLUMNS..MAX_COLUMNS) return DeckImportResult.Invalid(ImportProblem.Columns, number)
            val levelCell = cells[0].trim().lowercase()
            if (levelCell in GRAPHIC_WORDS) return DeckImportResult.Invalid(ImportProblem.GraphicFlagged, number)
            val tags = cells.getOrNull(2)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (tags != null && !validTags(tags)) return DeckImportResult.Invalid(ImportProblem.Tags, number)
            if (graphic(tags)) return DeckImportResult.Invalid(ImportProblem.GraphicFlagged, number)
            val level = HeatLevel.ofCategory(levelCell) ?: return DeckImportResult.Invalid(ImportProblem.Level, number)
            val body = cells[1]
            if (!CardWire.validText(body)) return DeckImportResult.Invalid(ImportProblem.Text, number)
            if (cards.size == MAX_CARDS && (level to body) !in cards) {
                return DeckImportResult.Invalid(ImportProblem.TooManyCards, number)
            }
            cards.getOrPut(level to body) { CustomCard(level, body) }
        }
        return if (cards.isEmpty()) {
            DeckImportResult.Invalid(ImportProblem.Empty, 0)
        } else {
            DeckImportResult.Valid(cards.values.toList())
        }
    }

    private fun graphic(tags: String?): Boolean = tags?.split(',')?.any { it in GRAPHIC_WORDS } == true

    private fun validTags(tags: String): Boolean =
        tags.length in 1..MAX_TAGS && tags.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == ',' }
}
