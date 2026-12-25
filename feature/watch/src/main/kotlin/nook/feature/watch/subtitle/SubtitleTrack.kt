package nook.feature.watch.subtitle

/**
 * Parsed cues, sorted by start then end, ready to answer "what shows now" every frame (ADR-105). Built once per file in
 * O(c) after the parser's sort; [textAt] is O(log c + s) where s, the cues walked back over, is at most [MAX_SCAN].
 * Lives in memory only, for the session that loaded it.
 */
class SubtitleTrack internal constructor(sorted: List<SubtitleCue>) {
    private val starts = LongArray(sorted.size) { sorted[it].startMillis }
    private val ends = LongArray(sorted.size) { sorted[it].endMillis }

    /** ends' running maximum: no cue at or before i is still showing once [maxEnd] at i has passed. */
    private val maxEnd = LongArray(sorted.size).also { max ->
        var running = Long.MIN_VALUE
        for (i in sorted.indices) {
            running = maxOf(running, ends[i])
            max[i] = running
        }
    }
    private val texts = Array(sorted.size) { sorted[it].text }

    val size: Int get() = starts.size

    /**
     * The text shown at media position [positionMillis] with the person's [delayMillis] (positive: subtitles later),
     * or null. Up to [MAX_ACTIVE] overlapping cues show, the most recently started last, one per line block.
     */
    fun textAt(positionMillis: Long, delayMillis: Long): String? {
        val at = positionMillis - delayMillis
        var i = lastStartingAtOrBefore(at)
        val shown = ArrayList<String>(MAX_ACTIVE)
        var scanned = 0
        // Walk back while an earlier cue could still be showing, within the scan and display bounds.
        while (i >= 0 && maxEnd[i] > at && scanned < MAX_SCAN) {
            if (ends[i] > at) shown += texts[i]
            if (shown.size == MAX_ACTIVE) break
            i--
            scanned++
        }
        if (shown.isEmpty()) return null
        shown.reverse()
        return shown.joinToString("\n")
    }

    /** Binary search: the last index whose start is at or before [at], or -1. O(log c). */
    private fun lastStartingAtOrBefore(at: Long): Int {
        var low = 0
        var high = starts.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= at) low = mid + 1 else high = mid
        }
        return low - 1
    }

    override fun toString(): String = "SubtitleTrack(size=$size)"

    companion object {
        const val MAX_ACTIVE = 3
        const val MAX_SCAN = 256
    }
}

/** The subtitle delay of an own file (ADR-105): -5 s to +5 s in 100 ms steps. Positive shows subtitles later. */
object SubtitleDelay {
    const val MIN_MILLIS = -5_000L
    const val MAX_MILLIS = 5_000L
    const val STEP_MILLIS = 100L

    /** One step later ([later]) or earlier, held inside the range and on the step grid. */
    fun step(currentMillis: Long, later: Boolean): Long {
        val snapped = Math.floorDiv(currentMillis, STEP_MILLIS) * STEP_MILLIS
        val next = snapped + if (later) STEP_MILLIS else -STEP_MILLIS
        return next.coerceIn(MIN_MILLIS, MAX_MILLIS)
    }

    /** "+0.3 s", "−1.2 s", "0.0 s". */
    fun label(millis: Long): String {
        val tenths = Math.floorDiv(millis, STEP_MILLIS)
        val sign = when {
            tenths > 0 -> "+"
            tenths < 0 -> "−"
            else -> ""
        }
        val magnitude = kotlin.math.abs(tenths)
        return "$sign${magnitude / TENTHS}.${magnitude % TENTHS} s"
    }

    private const val TENTHS = 10
}
