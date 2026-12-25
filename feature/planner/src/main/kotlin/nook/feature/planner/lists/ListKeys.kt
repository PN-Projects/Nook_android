package nook.feature.planner.lists

/**
 * Position-key arithmetic for respacing part of a list (ADR-094 item 4). Keys come from core:shared's fractional
 * position keys (PROTOCOL.md section 12.1); these helpers only choose which keys to ask for.
 */
object ListKeys {
    /**
     * [count] keys, strictly increasing, strictly between [low] and [high] (null: that end), or null when there is
     * no room. Bisection: the middle item takes the key between the bounds, then each half recurses, so keys grow by
     * about log2([count]) halvings beyond the bounds' own length rather than [count] (sequential inserts would).
     * O(count · k) for keys of k characters; recursion depth log2([count]).
     */
    fun spread(low: String?, high: String?, count: Int, between: (String?, String?) -> String?): List<String>? {
        require(count >= 0) { "Invariant: count" }
        val out = arrayOfNulls<String>(count)

        fun fill(from: Int, to: Int, lo: String?, hi: String?): Boolean {
            if (from >= to) return true
            val middle = (from + to) ushr 1
            val key = between(lo, hi) ?: return false
            out[middle] = key
            return fill(from, middle, lo, key) && fill(middle + 1, to, key, hi)
        }

        return if (fill(0, count, low, high)) out.map { checkNotNull(it) } else null
    }

    /**
     * The indices of at most [span] consecutive items of a list of [size], as centred on [index] as the ends allow.
     * O(1).
     */
    fun window(size: Int, index: Int, span: Int): IntRange {
        require(size >= 0 && span > 0) { "Invariant: window" }
        val count = minOf(span, size)
        val start = (index - count / 2).coerceIn(0, size - count)
        return start until start + count
    }
}
