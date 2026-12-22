package nook.core.rtc.quality

/**
 * The last [capacity] quality samples, oldest first (CALL_QUALITY.md section 6: the live panel and a short replay).
 * A fixed array: memory never grows with call length. Add is O(1); [snapshot] is O(capacity). Not thread-safe: the
 * session owns it on its single dispatcher.
 */
class QualityRing(val capacity: Int = DEFAULT_CAPACITY) {
    init {
        require(capacity in 1..MAX_CAPACITY) { "capacity out of range" }
    }

    private val slots = arrayOfNulls<QualitySample>(capacity)
    private var next = 0
    private var count = 0

    val size: Int get() = count

    fun add(sample: QualitySample) {
        slots[next] = sample
        next = (next + 1) % capacity
        if (count < capacity) count++
    }

    /** The most recent sample, or null when empty. O(1). */
    fun latest(): QualitySample? = if (count == 0) null else slots[(next - 1 + capacity) % capacity]

    /** All samples held, oldest first. */
    fun snapshot(): List<QualitySample> {
        val start = (next - count + capacity) % capacity
        return List(count) { index -> checkNotNull(slots[(start + index) % capacity]) }
    }

    fun clear() {
        slots.fill(null)
        next = 0
        count = 0
    }

    companion object {
        /** One minute at one sample per second. */
        const val DEFAULT_CAPACITY = 60
        const val MAX_CAPACITY = 3_600
    }
}
