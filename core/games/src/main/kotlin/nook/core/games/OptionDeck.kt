package nook.core.games

/** One card with a prompt and exactly [PickRounds.OPTIONS] options, by its stable deck identifier. */
class OptionCard(val id: Int, val category: String, val prompt: String, val options: List<String>) {
    override fun toString(): String = "OptionCard($id)"
}

/**
 * A validated deck of prompt-and-options cards (ADR-120), for "How well do you know me" ([KNOW_ME]) and "On the same
 * wavelength" ([WAVELENGTH]): a [DeckFormat] deck whose every card text is a prompt and exactly
 * [PickRounds.OPTIONS] options joined by [SEPARATOR], each non-empty, trimmed and distinct within the card. Lookups by
 * identifier are O(1).
 */
class OptionDeck private constructor(val cards: List<OptionCard>) {
    private val byId: Map<Int, OptionCard> = cards.associateBy { it.id }

    val size: Int get() = cards.size

    operator fun get(id: Int): OptionCard? = byId[id]

    /**
     * The identifiers of [rounds] distinct cards for a new game, drawn by a [SeededOrder] permutation of the deck
     * seeded by [seed] (the new game's identifier), so the choice is uniform. O(n) for a deck of n cards.
     */
    fun draw(seed: ByteArray, rounds: Int): List<Int> {
        require(rounds in 1..minOf(size, PickRounds.MAX_ROUNDS)) { "Invariant: rounds" }
        return SeededOrder.permutation(seed, size).take(rounds).map { cards[it].id }
    }

    override fun toString(): String = "OptionDeck($size)"

    companion object {
        /** The bundled "How well do you know me" deck in core:assets, licensed in assets/LICENSES.tsv. */
        const val KNOW_ME = "decks/know_me.tsv"

        /** The bundled "On the same wavelength" deck in core:assets, licensed in assets/LICENSES.tsv. */
        const val WAVELENGTH = "decks/wavelength.tsv"

        /** Between the prompt and each option. */
        const val SEPARATOR = " | "

        /** A deck from [text], or null when the deck or any card is invalid (fail closed). O(n). */
        fun from(text: String): OptionDeck? {
            val deck = (DeckFormat.parse(text) as? DeckParse.Valid)?.deck ?: return null
            if (deck.size > SeededOrder.MAX_SIZE) return null
            val cards = deck.cards.map { card -> split(card) ?: return null }
            return OptionDeck(cards)
        }

        private fun split(card: Card): OptionCard? {
            val parts = card.text.split(SEPARATOR)
            if (parts.size != 1 + PickRounds.OPTIONS) return null
            val clean = parts.all { it.isNotEmpty() && it.trim() == it }
            val options = parts.drop(1)
            if (!clean || options.toSet().size != options.size) return null
            return OptionCard(card.id, card.category, parts[0], options)
        }
    }
}
