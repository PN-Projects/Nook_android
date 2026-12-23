package nook.core.stickers

import java.text.Normalizer
import java.util.Locale

/**
 * Sticker tags (STICKERS.md section 1.3): up to three emoji or keywords per sticker, used only for local search.
 * Normalized so search is predictable: NFC, lower case, no control or format characters, no spaces, at most
 * [StickerLimits.MAX_TAG_BYTES] bytes of UTF-8 (cut at a code point boundary).
 */
object StickerTags {
    /** U+10FFFF: every tag starting with a prefix sorts before prefix + this (SQLite compares UTF-8 bytes). */
    const val UPPER_BOUND = "\uDBFF\uDFFF"

    /** At most three distinct normalized tags, in the order given. */
    fun normalize(tags: List<String>): List<String> =
        tags.asSequence().mapNotNull(::normalizeOne).distinct().take(StickerLimits.MAX_TAGS).toList()

    fun normalizeOne(raw: String): String? {
        val text = Normalizer.normalize(raw.take(MAX_INPUT_CHARS), Normalizer.Form.NFC).lowercase(Locale.ROOT)
        val out = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < text.length && bytes < StickerLimits.MAX_TAG_BYTES) {
            val code = text.codePointAt(i)
            i += Character.charCount(code)
            val size = if (keep(code)) utf8Size(code) else 0
            if (bytes + size > StickerLimits.MAX_TAG_BYTES) break
            if (size > 0) out.appendCodePoint(code)
            bytes += size
        }
        return out.toString().takeIf { it.isNotEmpty() }
    }

    private fun keep(code: Int): Boolean = when (Character.getType(code).toByte()) {
        Character.CONTROL, Character.FORMAT, Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR,
        Character.PARAGRAPH_SEPARATOR, Character.UNASSIGNED, Character.SURROGATE, Character.PRIVATE_USE,
        -> code == ZERO_WIDTH_JOINER || code == VARIATION_SELECTOR
        else -> true
    }

    // UTF-8 lengths by code point range (RFC 3629 section 3): 1 byte below U+0080, 2 below U+0800, 3 below U+10000.
    @Suppress("MagicNumber")
    private fun utf8Size(code: Int): Int = when {
        code < 0x80 -> 1
        code < 0x800 -> 2
        code < 0x10000 -> 3
        else -> 4
    }

    // Emoji sequences need these two format characters (a family, a heart in colour); every other one is dropped.
    private const val ZERO_WIDTH_JOINER = 0x200D
    private const val VARIATION_SELECTOR = 0xFE0F
    private const val MAX_INPUT_CHARS = 256
}
