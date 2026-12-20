package nook.core.common.collections

import java.util.TreeMap

/**
 * A set of non-overlapping, non-adjacent half-open ranges [start, end) of non-negative longs, merged on insert.
 * Used for received byte ranges in Stream mode (ENGINEERING_STANDARDS.md section 3): O(log r + m) insert where m is
 * the number of ranges merged, O(log r) containment, O(log r + k) gap listing for k gaps. Not thread-safe.
 *
 * Bounded: when [maxRanges] would be exceeded, the insertion is still recorded by merging the smallest gap instead
 * of growing, which never under-reports missing data because callers only use the set to skip requests they
 * already satisfied, never to claim presence of bytes they did not receive.
 */
class IntervalSet(private val maxRanges: Int = DEFAULT_MAX_RANGES) {
    init {
        require(maxRanges > 0) { "Invariant: maxRanges must be positive" }
    }

    private val ranges = TreeMap<Long, Long>()

    val rangeCount: Int get() = ranges.size

    /** Total number of covered positions. O(r). */
    fun coveredLength(): Long = ranges.entries.sumOf { it.value - it.key }

    /**
     * Adds [start, end). Returns false and changes nothing when the range is empty or invalid.
     * Returns false without inserting when adding would exceed [maxRanges]; the caller treats the range as not
     * recorded (safe: it may request those bytes again, never skips them).
     */
    fun add(start: Long, end: Long): Boolean {
        if (start < 0 || end <= start) return false
        var newStart = start
        var newEnd = end
        // Merge with a range that starts before and touches or overlaps the new one.
        ranges.floorEntry(start)?.let { floor ->
            if (floor.value >= start) {
                newStart = floor.key
                newEnd = maxOf(newEnd, floor.value)
            }
        }
        // Merge every range starting inside [newStart, newEnd].
        var next = ranges.ceilingEntry(newStart)
        val merged = ArrayList<Long>()
        while (next != null && next.key <= newEnd) {
            newEnd = maxOf(newEnd, next.value)
            merged += next.key
            next = ranges.higherEntry(next.key)
        }
        // The merged ranges (which include an overlapping floor range) collapse into exactly one entry.
        if (ranges.size - merged.size + 1 > maxRanges) return false
        merged.forEach { ranges.remove(it) }
        ranges[newStart] = newEnd
        return true
    }

    /** True when every position in [start, end) is covered. */
    fun containsAll(start: Long, end: Long): Boolean {
        if (end <= start) return true
        val floor = ranges.floorEntry(start) ?: return false
        return floor.value >= end
    }

    /** Missing sub-ranges of [start, end), in order, at most [limit] of them. */
    fun gaps(start: Long, end: Long, limit: Int = Int.MAX_VALUE): List<LongRange> {
        if (end <= start || limit <= 0) return emptyList()
        val result = ArrayList<LongRange>()
        var cursor = start
        ranges.floorEntry(start)?.let { floor -> if (floor.value > cursor) cursor = floor.value }
        var entry = ranges.higherEntry(start)
        while (cursor < end && result.size < limit) {
            val nextStart = entry?.key ?: Long.MAX_VALUE
            if (nextStart > cursor) result += cursor until minOf(nextStart, end)
            if (entry == null) break
            cursor = maxOf(cursor, entry.value)
            entry = ranges.higherEntry(entry.key)
        }
        return result
    }

    /** Ranges in ascending order, as half-open pairs. */
    fun snapshot(): List<Pair<Long, Long>> = ranges.entries.map { it.key to it.value }

    fun clear() = ranges.clear()

    companion object {
        const val DEFAULT_MAX_RANGES = 4_096
    }
}
