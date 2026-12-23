package nook.core.stickers.convert

/**
 * Fits an encoding under a byte budget with a bounded binary search on quality (STICKERS.md section 3): the highest
 * quality whose result is at most [target] bytes, found in at most [maxPasses] encodes (O(log q)). When no quality
 * reaches the target, the smallest result within [cap] is kept; when none is within the cap, the caller steps the
 * canvas down and fits again (or gives up and says why).
 *
 * [encode] returns the result for a quality, or null when that quality already passed the cap (an animated encode
 * stops as soon as it does, so a hopeless pass costs only the frames before it).
 */
class SizeFitter(
    private val target: Int,
    private val cap: Int,
    private val maxPasses: Int,
    private val minQuality: Int = MIN_QUALITY,
    private val maxQuality: Int = MAX_QUALITY,
    private val firstQuality: Int = FIRST_QUALITY,
) {
    init {
        require(target in 1..cap) { "Invariant: target within cap" }
        require(maxPasses >= 1) { "Invariant: at least one pass" }
        require(firstQuality in minQuality..maxQuality) { "Invariant: first quality in range" }
    }

    /** The chosen result, or null when no quality fits the cap. Exactly the passes it needs, at most [maxPasses]. */
    suspend fun <T : Any> fit(encode: suspend (quality: Int) -> T?, size: (T) -> Int): T? {
        var best: T? = null
        var bestFits = false
        var low = minQuality
        var high = maxQuality
        var quality = firstQuality
        repeat(maxPasses) {
            val result = encode(quality)
            val bytes = result?.let(size) ?: Int.MAX_VALUE
            if (result != null && bytes <= target) {
                // Within the target: the search only moves up from here, so this is the best quality yet.
                best = result
                bestFits = true
                low = quality + 1
            } else {
                // Nothing met the target yet: keep the smallest result within the cap.
                val smaller = bytes < (best?.let(size) ?: Int.MAX_VALUE)
                if (!bestFits && bytes <= cap && smaller) best = result
                high = quality - 1
            }
            // The first pass met the target: good enough without searching upwards (saves encodes).
            if (bestFits && quality == firstQuality) return best
            if (low > high) return best
            quality = (low + high) ushr 1
        }
        return best
    }

    companion object {
        const val MIN_QUALITY = 10
        const val MAX_QUALITY = 95
        const val FIRST_QUALITY = 80
    }
}
