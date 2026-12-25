package nook.feature.watch.subtitle

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** One subtitle: shown from [startMillis] until just before [endMillis] (media time), as plain text lines. */
class SubtitleCue(val startMillis: Long, val endMillis: Long, val text: String) {
    // The person's own file: its words stay out of every log line.
    override fun toString(): String = "SubtitleCue($startMillis..$endMillis, redacted)"
}

/** Why a subtitle file was refused (ADR-105). Each maps to one calm sentence on screen. */
enum class SubtitleProblem { Unreadable, Empty, TooLarge, NotText, LineTooLong, TooManyCues, NoCues }

/** What reading a subtitle file gave: a track, or a typed refusal. Never an exception. */
sealed interface SubtitleResult {
    /** [skipped] counts blocks that looked like subtitles but had no valid timing line. */
    class Parsed(val track: SubtitleTrack, val skipped: Int) : SubtitleResult

    data class Refused(val problem: SubtitleProblem) : SubtitleResult
}

/**
 * Decodes a subtitle file's bytes (ADR-105): a UTF-8 byte order mark is dropped; UTF-16 with a byte order mark is
 * read as such; otherwise strict UTF-8, and any invalid UTF-8 means the whole file is read as ISO-8859-1 (the usual
 * encoding of older SRT files), so every input decodes. O(n).
 */
internal object SubtitleText {
    fun decode(bytes: ByteArray): String = when {
        bytes.startsWith(UTF8_BOM) -> utf8OrLatin1(bytes, UTF8_BOM.size)
        bytes.startsWith(UTF16LE_BOM) ->
            String(bytes, UTF16LE_BOM.size, bytes.size - UTF16LE_BOM.size, StandardCharsets.UTF_16LE)
        bytes.startsWith(UTF16BE_BOM) ->
            String(bytes, UTF16BE_BOM.size, bytes.size - UTF16BE_BOM.size, StandardCharsets.UTF_16BE)
        else -> utf8OrLatin1(bytes, 0)
    }

    private fun utf8OrLatin1(bytes: ByteArray, offset: Int): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, offset, bytes.size - offset, StandardCharsets.ISO_8859_1)
        }
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val UTF16LE_BOM = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
    private val UTF16BE_BOM = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
}

/**
 * A total, bounded parser for SubRip (SRT) and WebVTT subtitle files (ADR-105). Any input gives a [SubtitleResult]:
 * a track or a typed refusal, never an exception. Bounds: [MAX_BYTES] of input (the caller reads through a bounded
 * stream), lines of at most [MAX_LINE_CHARS], at most [MAX_CUES] cues, at most [MAX_CUE_LINES] lines and
 * [MAX_CUE_CHARS] characters shown per cue, timestamps up to 99:59:59.999 with minutes and seconds below 60 and an
 * end after the start. Blocks without a valid timing line are skipped and counted; WebVTT NOTE, STYLE and REGION
 * blocks are ignored. Styling (tags such as `<i>`, `<c.x>`, `<v Name>`, `{\an8}`) is removed and the common entities
 * are decoded: the text is shown plain. Time O(n + c log c) for n characters and c cues; space O(n).
 */
object SubtitleParser {
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_LINE_CHARS = 2_000
    const val MAX_CUES = 10_000
    const val MAX_CUE_LINES = 4
    const val MAX_CUE_CHARS = 400

    /** Decodes and parses a whole file's bytes (at most [MAX_BYTES]). */
    fun parse(bytes: ByteArray): SubtitleResult {
        if (bytes.isEmpty()) return SubtitleResult.Refused(SubtitleProblem.Empty)
        if (bytes.size > MAX_BYTES) return SubtitleResult.Refused(SubtitleProblem.TooLarge)
        val text = SubtitleText.decode(bytes)
        // A NUL never appears in a text subtitle file: this is a binary file (a video, an image) picked by mistake.
        if (text.indexOf('\u0000') >= 0) return SubtitleResult.Refused(SubtitleProblem.NotText)
        return parseText(text)
    }

    /** Parses decoded text. */
    fun parseText(text: String): SubtitleResult {
        if (text.isBlank()) return SubtitleResult.Refused(SubtitleProblem.Empty)
        return Run(text).parse()
    }

    /** One parse: the line reader, the block being collected and the cues so far. */
    private class Run(text: String) {
        private val lines = LineReader(text)
        private val block = ArrayList<String>(MAX_BLOCK_LINES)
        private val cues = ArrayList<SubtitleCue>()
        private var skipped = 0
        private var vtt = false

        fun parse(): SubtitleResult {
            header()
            while (true) {
                val line = lines.next() ?: break
                if (line.isBlank()) {
                    if (!flush()) return SubtitleResult.Refused(SubtitleProblem.TooManyCues)
                } else if (block.size < MAX_BLOCK_LINES) {
                    // Lines past the bound belong to an over-long cue whose shown text is bounded anyway.
                    block += line
                }
            }
            if (lines.overflow) return SubtitleResult.Refused(SubtitleProblem.LineTooLong)
            if (!flush()) return SubtitleResult.Refused(SubtitleProblem.TooManyCues)
            if (cues.isEmpty()) return SubtitleResult.Refused(SubtitleProblem.NoCues)
            cues.sortWith(compareBy<SubtitleCue>({ it.startMillis }, { it.endMillis }))
            return SubtitleResult.Parsed(SubtitleTrack(cues), skipped)
        }

        /**
         * Reads a WebVTT header if there is one, up to its first blank line (metadata, never cues); anything else is
         * SRT, and its first line starts the first block.
         */
        private fun header() {
            var first = lines.next()
            while (first != null && first.isBlank()) first = lines.next()
            if (first == null) return
            vtt = first.startsWith(WEBVTT) && (first.length == WEBVTT.length || first[WEBVTT.length].isWhitespace())
            if (!vtt) {
                block += first
                return
            }
            var line = lines.next()
            while (line != null && line.isNotBlank()) line = lines.next()
        }

        /** Turns the collected block into a cue. False once the cue bound is reached. */
        private fun flush(): Boolean {
            if (block.isEmpty()) return true
            try {
                if (vtt && ignoredVttBlock(block[0])) return true
                val timing = when {
                    block[0].contains(ARROW) -> 0
                    block.size > 1 && block[1].contains(ARROW) -> 1
                    else -> -1
                }
                val span = if (timing >= 0) SubtitleTimes.span(block[timing]) else null
                if (span == null) {
                    skipped++
                    return true
                }
                val text = cueText(block.subList(timing + 1, block.size)) ?: return true
                if (cues.size >= MAX_CUES) return false
                cues += SubtitleCue(span.first, span.second, text)
                return true
            } finally {
                block.clear()
            }
        }

        private fun ignoredVttBlock(first: String): Boolean = IGNORED_VTT.any { word ->
            first.startsWith(word) && (first.length == word.length || first[word.length].isWhitespace())
        }

        private fun cueText(raw: List<String>): String? {
            val shown = raw.asSequence().map(SubtitleMarkup::plain).filter { it.isNotEmpty() }.take(MAX_CUE_LINES)
                .joinToString("\n")
            if (shown.isEmpty()) return null
            if (shown.length <= MAX_CUE_CHARS) return shown
            // Never split a surrogate pair at the cut.
            val cut = if (Character.isHighSurrogate(shown[MAX_CUE_CHARS - 1])) MAX_CUE_CHARS - 1 else MAX_CUE_CHARS
            return shown.substring(0, cut)
        }
    }

    /** Splits text into lines at CR, LF or CRLF without ever allocating a line longer than the bound. O(n). */
    private class LineReader(private val text: String) {
        private var at = 0

        /** A line longer than [MAX_LINE_CHARS] was met: reading stopped there. */
        var overflow = false
            private set

        /** The next line, or null at the end or at an over-long line ([overflow]). */
        fun next(): String? {
            if (overflow || at >= text.length) return null
            var end = at
            while (end < text.length && text[end] != '\n' && text[end] != '\r') {
                end++
                if (end - at > MAX_LINE_CHARS) {
                    overflow = true
                    return null
                }
            }
            val line = text.substring(at, end)
            at = when {
                end + 1 < text.length && text[end] == '\r' && text[end + 1] == '\n' -> end + 2
                else -> end + 1
            }
            return line
        }
    }

    private const val WEBVTT = "WEBVTT"
    private const val ARROW = "-->"
    private val IGNORED_VTT = listOf("NOTE", "STYLE", "REGION")

    /** Index or identifier, timing, and the shown lines, with one line to spare. */
    private const val MAX_BLOCK_LINES = MAX_CUE_LINES + 3
}

/** Timing lines and timestamps, validated (ADR-105). */
internal object SubtitleTimes {
    /** `start --> end [settings]` in milliseconds; null when a side is not a valid timestamp or end <= start. */
    fun span(line: String): Pair<Long, Long>? {
        val arrow = line.indexOf("-->")
        if (arrow < 0) return null
        val start = timestamp(line.substring(0, arrow).trim()) ?: return null
        // WebVTT cue settings and SRT coordinates follow the end time after whitespace.
        val right = line.substring(arrow + ARROW_LENGTH).trim()
        val endToken = right.takeWhile { !it.isWhitespace() }
        val end = timestamp(endToken) ?: return null
        return if (end > start) start to end else null
    }

    /**
     * `[H]H:MM:SS,mmm` (SRT) or `[[H]H:]MM:SS.mmm` (WebVTT); either decimal separator is accepted in both. Hours at
     * most 99, minutes and seconds below 60, exactly three digits of milliseconds.
     */
    fun timestamp(token: String): Long? {
        val separator = token.indexOfLast { it == ',' || it == '.' }
        if (separator < 0) return null
        val millis = digits(token.substring(separator + 1), MILLIS_DIGITS, MILLIS_DIGITS)
        val parts = token.substring(0, separator).split(':')
        if (millis == null || parts.size !in MIN_FIELDS..MAX_FIELDS) return null
        val fields = parts.mapNotNull { digits(it, 1, MAX_FIELD_DIGITS) }
        if (fields.size != parts.size) return null
        val hours = if (fields.size == MAX_FIELDS) fields.first() else 0L
        val minutes = fields[fields.lastIndex - 1]
        val seconds = fields.last()
        if (minutes >= SIXTY || seconds >= SIXTY) return null
        return ((hours * SIXTY + minutes) * SIXTY + seconds) * MILLIS_PER_SECOND + millis
    }

    private fun digits(text: String, min: Int, max: Int): Long? {
        if (text.length !in min..max || text.any { it !in '0'..'9' }) return null
        return text.toLong()
    }

    private const val ARROW_LENGTH = 3
    private const val MILLIS_DIGITS = 3
    private const val MAX_FIELD_DIGITS = 2
    private const val MIN_FIELDS = 2
    private const val MAX_FIELDS = 3
    private const val SIXTY = 60L
    private const val MILLIS_PER_SECOND = 1_000L
}

/**
 * Turns one line of subtitle markup into plain text (ADR-105): tags (`<i>`, `</b>`, `<c.yellow>`, `<v Ann>`,
 * `<00:01.500>`) and ASS overrides (`{\an8}`) are removed, the common named and numeric entities decoded, control
 * characters dropped and tabs made spaces. A `<` or `{` that does not open markup is kept. O(n) with a constant
 * look-ahead of [MAX_MARKUP] characters.
 */
internal object SubtitleMarkup {
    fun plain(line: String): String {
        val out = StringBuilder(line.length)
        var at = 0
        while (at < line.length) {
            val c = line[at]
            val skip = when (c) {
                '<' -> markupEnd(line, at, '>') { it.isLetter() || it == '/' || it.isDigit() }
                '{' -> markupEnd(line, at, '}') { it == '\\' }
                '&' -> entity(line, at, out)
                else -> -1
            }
            if (skip >= 0) {
                at = skip
                continue
            }
            when {
                c == '\t' -> out.append(' ')
                Character.getType(c) == Character.CONTROL.toInt() -> Unit
                else -> out.append(c)
            }
            at++
        }
        return out.toString().trim()
    }

    /** The index after the markup that starts at [at], or -1 when this is not markup. */
    private inline fun markupEnd(line: String, at: Int, close: Char, opens: (Char) -> Boolean): Int {
        if (at + 1 >= line.length || !opens(line[at + 1])) return -1
        val limit = minOf(line.length, at + MAX_MARKUP)
        for (i in at + 1 until limit) if (line[i] == close) return i + 1
        return -1
    }

    /** Appends the entity at [at] and returns the index after it, or -1 when it is not one Nook decodes. */
    private fun entity(line: String, at: Int, out: StringBuilder): Int {
        val limit = minOf(line.length, at + MAX_ENTITY)
        var semi = -1
        for (i in at + 1 until limit) {
            if (line[i] == ';') {
                semi = i
                break
            }
        }
        if (semi < 0) return -1
        val name = line.substring(at + 1, semi)
        val point = NAMED[name] ?: numeric(name) ?: return -1
        if (point != 0) out.appendCodePoint(point)
        return semi + 1
    }

    /** `#123` or `#x1F600` as a code point that may be shown; 0 for one that is dropped; null if not numeric. */
    private fun numeric(name: String): Int? {
        if (!name.startsWith('#') || name.length < 2) return null
        val hex = name[1] == 'x' || name[1] == 'X'
        val digits = name.substring(if (hex) 2 else 1)
        if (digits.isEmpty() || digits.length > MAX_DIGITS) return null
        val point = digits.toIntOrNull(if (hex) HEX else DECIMAL) ?: return null
        val showable = point in 1..Character.MAX_CODE_POINT && Character.getType(point) != Character.CONTROL.toInt() &&
            Character.getType(point) != Character.SURROGATE.toInt()
        return if (showable) point else 0
    }

    private const val MAX_MARKUP = 64
    private const val MAX_ENTITY = 10
    private const val MAX_DIGITS = 7
    private const val HEX = 16
    private const val DECIMAL = 10
    private val NAMED = mapOf(
        "amp" to '&'.code,
        "lt" to '<'.code,
        "gt" to '>'.code,
        "quot" to '"'.code,
        "apos" to '\''.code,
        "nbsp" to '\u00A0'.code,
        "lrm" to '\u200E'.code,
        "rlm" to '\u200F'.code,
    )
}
