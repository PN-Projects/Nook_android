package nook.core.protocol.shared

/**
 * Fractional position keys for ordered lists (PROTOCOL.md section 12.1). A key is a base-62 fraction written with
 * the digits `0-9A-Za-z` (ASCII order is numeric order, so the database sorts keys with plain text comparison). A
 * valid key is 1 to [MAX_LENGTH] digits and never ends in `0`: then a key strictly between any two different keys, and
 * before or after any key, always exists, so an insert or move rewrites one item and never the list.
 *
 * Between two keys the result is their midpoint plus two random digits when they fit. At an open end (append or
 * prepend, the common case) the neighbour's key is stepped by a random amount in its last digit, so a long run of
 * appends keeps keys short: when a width is used up the key doubles its width, so the room grows geometrically
 * (tens of thousands of appends stay under 16 digits) instead of the one digit per few appends that halving toward
 * the end would cost. Equal keys (both phones appending at the same spot at the same time: one chance in 61) are
 * ordered by item identifier.
 */
object PositionKeys {
    const val MAX_LENGTH = 64
    private const val DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val BASE = 62
    private const val JITTER_DIGITS = 2
    private const val MIN_WIDTH = 2
    private const val MAX_STEP = BASE - 1
    private val VALUES = IntArray(128) { -1 }.also { table -> DIGITS.forEachIndexed { i, c -> table[c.code] = i } }

    fun isValid(key: String): Boolean =
        key.length in 1..MAX_LENGTH && key.last() != DIGITS[0] &&
            key.all { it.code < VALUES.size && VALUES[it.code] >= 0 }

    /**
     * A key strictly after [before] and strictly before [after] (null: open end), or null when they are not in order
     * or the result would be longer than [MAX_LENGTH] (repeated inserts at one spot; the caller reports a limit).
     * [random] gives a value in 0 until its argument. O(length).
     */
    fun between(before: String?, after: String?, random: (Int) -> Int): String? {
        require(before == null || isValid(before)) { "Invariant: valid key" }
        require(after == null || isValid(after)) { "Invariant: valid key" }
        if (before != null && after != null && before >= after) return null
        if (before == null && after != null) return step(after, up = false, random)
        if (before != null && after == null) return step(before, up = true, random)
        val middle = midpoint(before.orEmpty(), after) ?: return null
        val jitter = buildString {
            append(middle)
            repeat(JITTER_DIGITS) { append(DIGITS[random(BASE - 1).coerceIn(0, BASE - 2) + 1]) }
        }
        val jittered = jitter.takeIf { it.length <= MAX_LENGTH && (after == null || it < after) }
        return (jittered ?: middle).takeIf { it.length <= MAX_LENGTH }
    }

    /**
     * [key] stepped up (or down) by 1 to [MAX_STEP] in the last digit of its value at width max([MIN_WIDTH], length),
     * skipping values that end in `0`.
     * When that leaves the width, the key keeps its value (up; down: one less) and gains as many digits again, which
     * hold the step: the result is still strictly on the right side of [key] and never ends in `0`. O(length).
     */
    private fun step(key: String, up: Boolean, random: (Int) -> Int): String? {
        val width = maxOf(key.length, MIN_WIDTH)
        val digits = IntArray(width) { if (it < key.length) digit(key[it]) else 0 }
        val amount = random(MAX_STEP).coerceIn(0, MAX_STEP - 1) + 1
        val stepped = digits.copyOf()
        // A step that ends in `0` takes one more, so the key keeps its width: trimming it would shrink the room left.
        val fits = add(stepped, if (up) amount else -amount) &&
            (stepped.last() != 0 || add(stepped, if (up) 1 else -1)) && stepped.any { it != 0 }
        if (fits) return trimmed(stepped)
        if (width * 2 > MAX_LENGTH) return null
        val prefix = digits.copyOf()
        val suffix = IntArray(width)
        if (up) {
            add(suffix, amount)
        } else {
            add(prefix, -1)
            suffix.fill(BASE - 1)
            add(suffix, 1 - amount)
        }
        return trimmed(prefix + suffix)
    }

    /** Adds [amount] (|amount| < [BASE]) to the base-62 number [digits] in place; false on overflow or underflow. */
    private fun add(digits: IntArray, amount: Int): Boolean {
        var carry = amount
        var index = digits.size - 1
        while (carry != 0 && index >= 0) {
            val sum = digits[index] + carry
            digits[index] = Math.floorMod(sum, BASE)
            carry = Math.floorDiv(sum, BASE)
            index--
        }
        return carry == 0
    }

    private fun trimmed(digits: IntArray): String {
        var end = digits.size
        while (end > 0 && digits[end - 1] == 0) end--
        return String(CharArray(end) { DIGITS[digits[it]] })
    }

    /** The first key of an empty list. */
    fun first(random: (Int) -> Int): String = checkNotNull(between(null, null, random))

    /**
     * Midpoint of the fractions 0.[low] and 0.[high] (null: 1), low < high. Iterative so that its depth is bounded by
     * the key length. The result never ends in `0` and is strictly between the two.
     */
    private fun midpoint(low: String, high: String?): String? {
        val out = StringBuilder()
        var a = low
        var b = high
        while (out.length <= MAX_LENGTH) {
            if (b != null) {
                // Common prefix (low padded with zeros) is kept as it is.
                var n = 0
                while (n < b.length && a.getOrElse(n) { DIGITS[0] } == b[n]) n++
                if (n > 0) {
                    out.append(b, 0, n)
                    a = if (n < a.length) a.substring(n) else ""
                    b = b.substring(n)
                    continue
                }
            }
            val da = if (a.isEmpty()) 0 else digit(a[0])
            val db = if (b == null || b.isEmpty()) BASE else digit(b[0])
            if (db - da > 1) return out.append(DIGITS[(da + db) / 2]).toString()
            if (b != null && b.length > 1) return out.append(b[0]).toString()
            out.append(DIGITS[da])
            a = if (a.length > 1) a.substring(1) else ""
            b = null
        }
        return null
    }

    private fun digit(c: Char): Int = VALUES[c.code]
}
