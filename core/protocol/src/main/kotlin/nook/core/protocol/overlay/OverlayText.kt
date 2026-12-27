package nook.core.protocol.overlay

import nook.core.protocol.text.StrictUtf8

/**
 * The text of an on-screen line over a film (PROTOCOL.md section 9.2, ADR-113): one calm line of at most [MAX_BYTES]
 * bytes of UTF-8. Refused characters, on the wire and on screen alike:
 * - control characters (no line breaks, tabs, escapes);
 * - every invisible format character (Unicode Cf) except the joiners U+200C and U+200D: this covers the direction
 *   controls that could disguise or reorder what is shown (U+202A to U+202E, U+2066 to U+2069, U+200E, U+200F,
 *   U+061C), zero-width spaces and word joiners, U+FEFF, the interlinear annotation marks and the tag characters
 *   U+E0000 to U+E007F (which could hide text a screen reader still speaks);
 * - line and paragraph separators (a second line) and unpaired surrogates (no UTF-8 form);
 * - a run of more than [MAX_MARKS] combining marks (Mn, Me) in a row, so marks cannot stack far above or below the
 *   line, after the spirit of the stream-safe limit of Unicode UAX #15.
 *
 * Text must also show something: at least one character that is not whitespace, a format character or a letter that
 * draws nothing (U+3164, U+115F, U+1160, U+FFA0, U+2800). Joiners and variation selectors stay, so emoji sequences
 * survive (tagged flags such as England's lose their tags and show as a black flag). Every function is O(length) in
 * time and space.
 */
object OverlayText {
    /** The wire's bound, in bytes of UTF-8 (a length byte carries it). */
    const val MAX_BYTES = 120

    /** A run of combining marks longer than this is refused (isText) or cut (fit). */
    const val MAX_MARKS = 4

    /**
     * True for text the codec sends and accepts: something visible, no refused character, no run of more than
     * [MAX_MARKS] combining marks, 1 to [MAX_BYTES] bytes.
     */
    fun isText(text: String): Boolean {
        if (text.isEmpty() || text.length > MAX_BYTES) return false
        var bytes = 0
        var marks = 0
        var visible = false
        var i = 0
        while (i < text.length) {
            val point = text.codePointAt(i)
            if (refused(point)) return false
            marks = if (isMark(point)) marks + 1 else 0
            if (marks > MAX_MARKS) return false
            visible = visible || shows(point)
            bytes += utf8Size(point)
            i += Character.charCount(point)
        }
        return visible && bytes <= MAX_BYTES
    }

    /** UTF-8 size of [text], counting an unpaired surrogate as the 3 bytes a lenient encoder would use. O(length). */
    fun utf8Bytes(text: CharSequence): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val point = Character.codePointAt(text, i)
            bytes += utf8Size(point)
            i += Character.charCount(point)
        }
        return bytes
    }

    /**
     * What the person typed, made into text [isText] accepts: refused characters and combining marks beyond
     * [MAX_MARKS] in a row dropped, the ends trimmed, then cut at a character boundary to [MAX_BYTES] bytes. Empty when
     * nothing visible is left (nothing is sent then).
     */
    fun fit(typed: String): String {
        val clean = typed.trim()
        val out = StringBuilder(minOf(clean.length, MAX_BYTES))
        var bytes = 0
        var marks = 0
        var visible = false
        var i = 0
        var full = false
        while (i < clean.length && !full) {
            val point = clean.codePointAt(i)
            i += Character.charCount(point)
            val mark = isMark(point)
            if (!refused(point) && !(mark && marks >= MAX_MARKS)) {
                val size = utf8Size(point)
                full = bytes + size > MAX_BYTES
                if (!full) {
                    out.appendCodePoint(point)
                    bytes += size
                    marks = if (mark) marks + 1 else 0
                    visible = visible || shows(point)
                }
            }
        }
        return if (visible) out.toString().trim() else ""
    }

    /** The strict UTF-8 of text [isText] accepts, else null. */
    internal fun encode(text: String): ByteArray? = if (isText(text)) StrictUtf8.encode(text) else null

    /** O(1). Every format character but the two joiners, controls, separators and unpaired surrogates. */
    private fun refused(point: Int): Boolean {
        val type = Character.getType(point)
        return Character.isISOControl(point) || type in REFUSED_TYPES ||
            (type == Character.FORMAT.toInt() && point != ZWNJ && point != ZWJ)
    }

    private fun isMark(point: Int): Boolean {
        val type = Character.getType(point)
        return type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt()
    }

    /** O(1): draws something (not whitespace, not a format character, not a letter that renders blank). */
    private fun shows(point: Int): Boolean = !Character.isWhitespace(point) && !Character.isSpaceChar(point) &&
        Character.getType(point) != Character.FORMAT.toInt() && point !in BLANK_LETTERS

    private fun utf8Size(point: Int): Int = when {
        point < UTF8_ONE -> 1
        point < UTF8_TWO -> 2
        point < UTF8_THREE -> THREE_BYTES
        else -> FOUR_BYTES
    }

    private const val ZWNJ = 0x200C
    private const val ZWJ = 0x200D
    private val BLANK_LETTERS = setOf(0x3164, 0x115F, 0x1160, 0xFFA0, 0x2800)
    private val REFUSED_TYPES = setOf(
        Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(),
        Character.SURROGATE.toInt(),
    )
    private const val THREE_BYTES = 3
    private const val FOUR_BYTES = 4
    private const val UTF8_ONE = 0x80
    private const val UTF8_TWO = 0x800
    private const val UTF8_THREE = 0x10000
}
