package nook.core.games

/** One "Would you rather" card: its stable deck identifier and its two options. */
class RatherCard(val id: Int, val category: String, val first: String, val second: String) {
    override fun toString(): String = "RatherCard($id)"
}

/**
 * A validated "Would you rather" deck (ADR-099): a [DeckFormat] deck whose every card text is two options joined by
 * [SEPARATOR], each non-empty and without the separator. Lookups by identifier are O(1).
 */
class RatherDeck private constructor(val cards: List<RatherCard>) {
    private val byId: Map<Int, RatherCard> = cards.associateBy { it.id }

    val size: Int get() = cards.size

    operator fun get(id: Int): RatherCard? = byId[id]

    /**
     * The identifiers of [rounds] distinct cards for a new game, drawn by a [SeededOrder] permutation of the deck
     * seeded by [seed] (the new game's identifier), so the choice is uniform. O(n) for a deck of n cards.
     */
    fun draw(seed: ByteArray, rounds: Int): List<Int> {
        require(rounds in 1..minOf(size, WouldYouRather.MAX_ROUNDS)) { "Invariant: rounds" }
        return SeededOrder.permutation(seed, size).take(rounds).map { cards[it].id }
    }

    companion object {
        /** The bundled deck in core:assets, licensed in assets/LICENSES.tsv. */
        const val ASSET = "decks/would_you_rather.tsv"

        /** Between the two options of a card. */
        const val SEPARATOR = " | "

        /** A deck from [text], or null when the deck or any card is invalid (fail closed). O(n). */
        fun from(text: String): RatherDeck? {
            val deck = (DeckFormat.parse(text) as? DeckParse.Valid)?.deck ?: return null
            if (deck.size > SeededOrder.MAX_SIZE) return null
            val cards = deck.cards.map { card -> split(card) ?: return null }
            return RatherDeck(cards)
        }

        private fun split(card: Card): RatherCard? {
            val parts = card.text.split(SEPARATOR)
            if (parts.size != 2) return null
            val (first, second) = parts
            val clean = first.isNotEmpty() && second.isNotEmpty() && first.trim() == first && second.trim() == second
            return if (clean) RatherCard(card.id, card.category, first, second) else null
        }
    }
}
