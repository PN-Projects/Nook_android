package nook.feature.play.daily

import nook.core.games.Card
import nook.core.games.Deck
import nook.core.games.DeckFormat
import nook.core.games.DeckParse
import nook.core.games.SeededOrder

/**
 * The bundled daily question deck and the pick both phones agree on without talking (ADR-095 item 2).
 *
 * The pool is edition 1: cards 1 to [EDITION_SIZE] of `decks/daily_questions.tsv` in core:assets. For a date d and the
 * pairing seed s, with n = [EDITION_SIZE], cycle c = floor(d / n) and position p = d mod n, the question is
 * `pool[order(c)[p]]`, where `order(c)` is [SeededOrder.permutation] of `s || c` (c as a big-endian i64). So every
 * question comes once per n days, in an order that is the couple's own. If a cycle would begin with the question that
 * ended the previous one, its first two positions are swapped, so no question shows two days running.
 *
 * A later edition must keep these rules for the dates it shares with older builds or the phones would disagree; it
 * needs an ADR. The value on the wire carries the card id, so a mismatch is still shown honestly.
 *
 * Cost: O(n) for a cycle's order, kept for the last [CACHED_CYCLES] cycles, then O(1) per date; O(n) space.
 */
class DailyDeck private constructor(val deck: Deck) {
    private val pool: List<Card> = (1..EDITION_SIZE).map { requireNotNull(deck[it]) }
    private val orders = object : LinkedHashMap<String, IntArray>(CACHED_CYCLES, LOAD, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IntArray>?): Boolean =
            size > CACHED_CYCLES
    }

    /** The card for [day] under [seed]. */
    fun questionFor(seed: ByteArray, day: Int): Card {
        val n = pool.size
        val cycle = Math.floorDiv(day.toLong(), n.toLong())
        val position = Math.floorMod(day.toLong(), n.toLong()).toInt()
        return pool[orderOf(seed, cycle)[position]]
    }

    /** Card text by identifier, for a partner's answer to a question from another edition. */
    operator fun get(id: Int): Card? = deck[id]

    @Synchronized
    private fun orderOf(seed: ByteArray, cycle: Long): IntArray {
        val key = seed.joinToString("") { "%02x".format(it) } + ":" + cycle
        orders[key]?.let { return it }
        val order = raw(seed, cycle)
        val previousLast = raw(seed, cycle - 1).last()
        if (order[0] == previousLast) {
            order[0] = order[1].also { order[1] = order[0] }
        }
        orders[key] = order
        return order
    }

    private fun raw(seed: ByteArray, cycle: Long): IntArray {
        val input = seed.copyOf(seed.size + Long.SIZE_BYTES)
        for (i in 0 until Long.SIZE_BYTES) {
            input[seed.size + i] = (cycle ushr ((Long.SIZE_BYTES - 1 - i) * Byte.SIZE_BITS)).toByte()
        }
        return SeededOrder.permutation(input, pool.size)
    }

    companion object {
        /** Cards in edition 1 of the deck; frozen (ADR-095). */
        const val EDITION_SIZE = 90

        /** The asset path inside the app. */
        const val ASSET = "decks/daily_questions.tsv"

        private const val CACHED_CYCLES = 4
        private const val LOAD = 0.75f

        /** The deck from its text, or null when it does not parse or lacks any edition 1 card (fail closed). */
        fun from(text: String): DailyDeck? {
            val deck = (DeckFormat.parse(text) as? DeckParse.Valid)?.deck ?: return null
            return if ((1..EDITION_SIZE).all { deck[it] != null }) DailyDeck(deck) else null
        }
    }
}
