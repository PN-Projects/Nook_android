package nook.feature.call.extras

/** One sticker on screen since [bornNanos]. */
data class StickerSprite(val sticker: LiveSticker, val bornNanos: Long)

/**
 * The stickers floating over the call (ADR-119), bounded: at most [MAX_ON_SCREEN], a new one pushing out the oldest,
 * each gone after [LIFETIME_MILLIS]. Main thread only. [add] is O(1); [prune] and [snapshot] touch at most
 * [MAX_ON_SCREEN] items. Never stored: the stage lives as long as the call screen.
 */
class StickerStage {
    private val items = ArrayDeque<StickerSprite>(MAX_ON_SCREEN)

    fun add(sticker: LiveSticker, nowNanos: Long) {
        if (items.size == MAX_ON_SCREEN) items.removeFirst()
        items.addLast(StickerSprite(sticker, nowNanos))
    }

    /** Drops what has lived its time; true when anything went. */
    fun prune(nowNanos: Long): Boolean {
        var removed = false
        while (items.isNotEmpty() && nowNanos - items.first().bornNanos >= LIFETIME_NANOS) {
            items.removeFirst()
            removed = true
        }
        return removed
    }

    fun snapshot(): List<StickerSprite> = items.toList()

    companion object {
        const val MAX_ON_SCREEN = 4
        const val LIFETIME_MILLIS = 2_600L
        private const val LIFETIME_NANOS = LIFETIME_MILLIS * 1_000_000L
    }
}
