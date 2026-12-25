package nook.feature.sealed

import nook.core.protocol.chat.MessageId
import java.util.TreeMap

/** Where a received letter is on this phone. Only ever moves forward: Sealed, then Ready, then Opened. */
enum class LetterPhase(internal val code: Char) {
    /** Arrived; shows as a sealed envelope with a countdown. */
    Sealed('S'),

    /** Its time came (on a consistent clock); the envelope can be opened. Stays so even if the clock goes back. */
    Ready('R'),

    /** Opened: the text shows. */
    Opened('O'),
}

/**
 * This phone's own record of one received letter: its [phase], and [pinned], the instant it would have opened in
 * the zone this phone was in when the letter first arrived (see [RevealRule.due]). Local only; never sent.
 */
data class LetterRecord(val phase: LetterPhase, val pinned: Long)

/** Everything sealed letters keep on this phone besides the shared collection: per-letter records and the clock. */
data class SealedLocalState(val records: Map<MessageId, LetterRecord>, val clock: ClockState?) {
    companion object {
        val EMPTY = SealedLocalState(emptyMap(), null)
    }
}

/**
 * Text forms of [SealedLocalState] for two rows of the encrypted settings table (ADR-089). Both parsers are total: a
 * malformed entry is skipped and a malformed clock reads as none, never an exception. Bounded: at most [MAX_RECORDS]
 * records (the oldest letter identifiers go first) and inputs over [MAX_TEXT] characters are ignored. O(n) for n
 * records both ways (plus O(n log n) to order them).
 */
object LocalStateCodec {
    /**
     * Twice the letters the collection may hold. [SealedLedger.evaluate] drops records of deleted letters first, so
     * this bound is only a backstop for stored text and never pushes out a present letter's record.
     */
    const val MAX_RECORDS = 512
    private const val MAX_TEXT = 64 * 1024
    private const val VERSION = "1"
    private const val ENTRY = ','
    private const val FIELD = ':'
    private const val CLOCK_FIELD = ';'
    private const val NONE = "-"
    private const val TRUSTED = "t"
    private const val UNTRUSTED = "u"
    private const val CLOCK_FIELDS = 7
    private val PHASES = LetterPhase.entries.associateBy { it.code }

    /** Keeps the [MAX_RECORDS] newest records by identifier (identifiers sort by creation time). */
    fun bounded(records: Map<MessageId, LetterRecord>): Map<MessageId, LetterRecord> {
        if (records.size <= MAX_RECORDS) return records
        val sorted = TreeMap(records)
        while (sorted.size > MAX_RECORDS) sorted.pollFirstEntry()
        return sorted
    }

    fun encodeRecords(records: Map<MessageId, LetterRecord>): String =
        bounded(records).entries.joinToString(separator = ENTRY.toString(), prefix = VERSION + ENTRY) { (id, record) ->
            "${id.text}$FIELD${record.phase.code}$FIELD${record.pinned}"
        }

    fun decodeRecords(text: String?): Map<MessageId, LetterRecord> {
        if (text == null || text.length > MAX_TEXT) return emptyMap()
        val parts = text.split(ENTRY)
        if (parts.firstOrNull() != VERSION) return emptyMap()
        val out = HashMap<MessageId, LetterRecord>()
        for (part in parts.drop(1)) {
            decodeRecord(part)?.let { (id, record) -> out[id] = record }
        }
        return bounded(out)
    }

    /** One "ID:P:pinned" entry, or null when any field is malformed. O(1) for a bounded entry. */
    private fun decodeRecord(part: String): Pair<MessageId, LetterRecord>? {
        val fields = part.split(FIELD)
        val id = fields.takeIf { it.size == RECORD_FIELDS }?.let { MessageId.parse(it[0]) }
        val phase = fields.getOrNull(1)?.singleOrNull()?.let(PHASES::get)
        val pinned = fields.getOrNull(2)?.toLongOrNull()
        return if (id != null && phase != null && pinned != null) id to LetterRecord(phase, pinned) else null
    }

    fun encodeClock(state: ClockState): String = listOf(
        VERSION,
        state.highWater.toString(),
        state.anchorWall.toString(),
        state.anchorElapsed.toString(),
        state.anchorBoot?.toString() ?: NONE,
        state.heldSinceElapsed?.toString() ?: NONE,
        if (state.anchorTrusted) TRUSTED else UNTRUSTED,
    ).joinToString(CLOCK_FIELD.toString())

    /** The stored clock state, or null (a first reading) when there is none or it does not parse. */
    fun decodeClock(text: String?): ClockState? {
        if (text == null || text.length > MAX_CLOCK_TEXT) return null
        val fields = text.split(CLOCK_FIELD)
        if (fields.size != CLOCK_FIELDS || fields[CLOCK_VERSION] != VERSION) return null
        val highWater = fields[CLOCK_HIGH_WATER].toLongOrNull()
        val anchorWall = fields[CLOCK_ANCHOR_WALL].toLongOrNull()
        val anchorElapsed = fields[CLOCK_ANCHOR_ELAPSED].toLongOrNull()
        val boot = optional(fields[CLOCK_BOOT], String::toIntOrNull)
        val held = optional(fields[CLOCK_HELD], String::toLongOrNull)
        val trusted = when (fields[CLOCK_TRUSTED]) {
            TRUSTED -> true
            UNTRUSTED -> false
            else -> null
        }
        if (highWater == null || anchorWall == null || anchorElapsed == null) return null
        if (boot == null || held == null || trusted == null) return null
        return ClockState(highWater, anchorWall, anchorElapsed, boot.value, held.value, trusted)
    }

    /** A field that may be [NONE]: Present(null) for none, null when malformed. */
    private fun <T : Any> optional(field: String, parse: (String) -> T?): Present<T>? =
        if (field == NONE) Present(null) else parse(field)?.let { Present(it) }

    private class Present<T : Any>(val value: T?)

    private const val RECORD_FIELDS = 3
    private const val CLOCK_VERSION = 0
    private const val CLOCK_HIGH_WATER = 1
    private const val CLOCK_ANCHOR_WALL = 2
    private const val CLOCK_ANCHOR_ELAPSED = 3
    private const val CLOCK_BOOT = 4
    private const val CLOCK_HELD = 5
    private const val CLOCK_TRUSTED = 6
    private const val MAX_CLOCK_TEXT = 256
}
