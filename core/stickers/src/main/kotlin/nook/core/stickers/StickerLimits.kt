package nook.core.stickers

import nook.core.protocol.chat.ChatCodec

/**
 * Sticker formats and limits (STICKERS.md section 2 and section 1.4). The bounds a partner's sticker must meet are
 * the wire codec's (ChatCodec), so both ends agree; the converter, the container check and the library use them here.
 */
object StickerLimits {
    /** Both sides of the canvas fit within this many pixels; the original aspect is kept. */
    const val CANVAS = ChatCodec.MAX_STICKER_SIDE

    const val STATIC_TARGET_BYTES = 100 * 1024
    const val STATIC_CAP_BYTES = ChatCodec.MAX_STATIC_STICKER_BYTES
    const val ANIMATED_TARGET_BYTES = 500 * 1024
    const val ANIMATED_CAP_BYTES = ChatCodec.MAX_STICKER_BYTES

    const val MAX_DURATION_MS = ChatCodec.MAX_STICKER_MILLIS
    const val MAX_FPS = 20

    /** The shortest frame a sticker shows: one frame at [MAX_FPS]. */
    const val MIN_FRAME_MS = 1_000 / MAX_FPS
    const val MAX_FRAMES = ChatCodec.MAX_STICKER_FRAMES

    const val MAX_TAGS = ChatCodec.MAX_STICKER_TAGS
    const val MAX_TAG_BYTES = ChatCodec.MAX_STICKER_TAG_BYTES

    const val STICKERS_PER_PACK = 120
    const val MAX_PACKS = 100
    const val MAX_PACK_NAME_CHARS = 40

    /** The small cover thumbnail kept in the encrypted database for lists. */
    const val THUMBNAIL_SIZE = 96
    const val MAX_THUMBNAIL_BYTES = 16 * 1024

    /** The cap that applies to a sticker of this kind. */
    fun capBytes(animated: Boolean): Int = if (animated) ANIMATED_CAP_BYTES else STATIC_CAP_BYTES

    fun targetBytes(animated: Boolean): Int = if (animated) ANIMATED_TARGET_BYTES else STATIC_TARGET_BYTES
}
