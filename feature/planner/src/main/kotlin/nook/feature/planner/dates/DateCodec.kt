package nook.feature.planner.dates

import nook.core.shared.ValueCodec
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.DateTimeException
import java.time.ZoneId

/**
 * A date's value register bytes (ADR-110, PROTOCOL.md section 12.5). Big-endian, nothing may follow:
 *
 * | Field | Size |
 * |-------|------|
 * | version | u8, 1 |
 * | kind | u8, [DateKind.code] |
 * | flags | u8: bit 0 weekly, bit 1 a zone follows the title (weekly only), bit 2 confirmed; other bits zero |
 * | reminder | u8, [DateReminder.code] |
 * | round | u32 |
 * | start | epoch milliseconds (i64) |
 * | title length, title | u8 1 to 240, strict UTF-8 checked as [PlanText.problem] does, already trimmed |
 * | zone length, zone | u8 1 to 64, then an ASCII region id (only with bit 1) |
 *
 * [decode] is total: anything else (a newer version, an unknown kind or reminder, a broken value) gives null and the
 * date is skipped. A zone this phone's time zone database does not know is dropped, not the date: the first time is
 * absolute, and the weekly repeat then falls back to exact weeks. O(n) for n bytes, at most [MAX_BYTES].
 */
object DateCodec : ValueCodec<PlanDate> {
    const val VERSION = 1
    private const val FLAG_WEEKLY = 1
    private const val FLAG_ZONE = 2
    private const val FLAG_CONFIRMED = 4
    private const val KNOWN_FLAGS = FLAG_WEEKLY or FLAG_ZONE or FLAG_CONFIRMED
    const val MAX_ZONE_BYTES = 64
    private const val HEADER = 4 + Int.SIZE_BYTES + Long.SIZE_BYTES

    /** The largest encoding: header, round, start, title and zone. */
    const val MAX_BYTES = HEADER + 1 + DateLimits.MAX_TITLE_BYTES + 1 + MAX_ZONE_BYTES

    override fun encode(value: PlanDate): ByteArray {
        val title = value.title.toByteArray(Charsets.UTF_8)
        // A zone id the decoder would refuse is left out rather than making the whole value unreadable.
        val zone = value.zone?.id?.takeIf { value.weekly && WireText.zoneId(it) }?.toByteArray(Charsets.US_ASCII)
        var flags = 0
        if (value.weekly) flags = flags or FLAG_WEEKLY
        if (zone != null) flags = flags or FLAG_ZONE
        if (value.confirmed) flags = flags or FLAG_CONFIRMED
        val buffer = ByteBuffer.allocate(MAX_BYTES)
        buffer.put(VERSION.toByte())
        buffer.put(value.kind.code.toByte())
        buffer.put(flags.toByte())
        buffer.put(value.reminder.code.toByte())
        buffer.putInt(value.round.toInt())
        buffer.putLong(value.startMillis)
        buffer.put(title.size.toByte())
        buffer.put(title)
        if (zone != null) {
            buffer.put(zone.size.toByte())
            buffer.put(zone)
        }
        return buffer.array().copyOf(buffer.position())
    }

    override fun decode(bytes: ByteArray): PlanDate? {
        if (bytes.size !in HEADER + 2..MAX_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes)
        val version = buffer.get().toInt() and U8
        val kind = DateKind.of(buffer.get().toInt() and U8)
        val flags = buffer.get().toInt() and U8
        val reminder = DateReminder.of(buffer.get().toInt() and U8)
        val round = buffer.getInt().toLong() and U32
        val start = buffer.getLong()
        if (version != VERSION || flags and KNOWN_FLAGS.inv() != 0) return null
        if (kind == null || reminder == null) return null
        val weekly = flags and FLAG_WEEKLY != 0
        val zoned = flags and FLAG_ZONE != 0
        if (zoned && !weekly) return null
        val (title, zoneText) = texts(buffer, zoned) ?: return null
        val zone = zoneText?.let(::knownZone)
        val checked = PlanDate.of(title, kind, start, weekly, reminder, zone, round, flags and FLAG_CONFIRMED != 0)
        return (checked as? DateCheck.Valid)?.date
    }

    /** The title and (when [zoned]) the zone text, every remaining byte consumed; null when anything is off. */
    private fun texts(buffer: ByteBuffer, zoned: Boolean): Pair<String, String?>? {
        val title = WireText.read(buffer, DateLimits.MAX_TITLE_BYTES, wide = false)
            ?.takeIf { it == it.trim() && PlanText.problem(it, DateLimits.MAX_TITLE_CHARS, multiline = false) == null }
            ?: return null
        val zoneText = if (zoned) WireText.zone(buffer, MAX_ZONE_BYTES) ?: return null else null
        return if (buffer.hasRemaining()) null else title to zoneText
    }

    private fun knownZone(id: String): ZoneId? = try {
        ZoneId.of(id)
    } catch (_: DateTimeException) {
        null
    }

    private const val U8 = 0xFF
    private const val U32 = 0xFFFF_FFFFL
}

/**
 * A proposal register's bytes (ADR-110 item 2): version (u8, 1), the round it answers (u32), the proposed start
 * (epoch milliseconds, i64). Exactly 13 bytes; anything else decodes to null. O(1).
 */
object ProposalCodec : ValueCodec<DateProposal> {
    const val VERSION = 1
    const val SIZE = 1 + Int.SIZE_BYTES + Long.SIZE_BYTES

    override fun encode(value: DateProposal): ByteArray = ByteBuffer.allocate(SIZE)
        .put(VERSION.toByte())
        .putInt(value.round.toInt())
        .putLong(value.startMillis)
        .array()

    override fun decode(bytes: ByteArray): DateProposal? {
        if (bytes.size != SIZE) return null
        val buffer = ByteBuffer.wrap(bytes)
        if ((buffer.get().toInt() and U8) != VERSION) return null
        val round = buffer.getInt().toLong() and U32
        val start = buffer.getLong()
        return if (start in DateLimits.MIN_MILLIS..DateLimits.MAX_MILLIS) DateProposal(round, start) else null
    }

    private const val U8 = 0xFF
    private const val U32 = 0xFFFF_FFFFL
}

/** Length-prefixed strict UTF-8 and zone ids for the planner's codecs. All reads are total. */
internal object WireText {
    /** A u8 (or, when [wide], u16) length and 1 to [max] bytes of strict UTF-8, or null. O(n). */
    fun read(buffer: ByteBuffer, max: Int, wide: Boolean): String? {
        val prefix = if (wide) Short.SIZE_BYTES else 1
        if (buffer.remaining() < prefix) return null
        val length = if (wide) buffer.getShort().toInt() and U16 else buffer.get().toInt() and U8
        if (length !in 1..max || buffer.remaining() < length) return null
        val raw = ByteArray(length).also { buffer.get(it) }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** A u8-length zone id in the characters region and offset ids use, or null. */
    fun zone(buffer: ByteBuffer, max: Int): String? = read(buffer, max, wide = false)?.takeIf(::zoneId)

    /** Region ids ("Asia/Kolkata") and offset ids ("UTC+05:30"): 1 to 64 ASCII characters. */
    fun zoneId(id: String): Boolean = id.length in 1..DateCodec.MAX_ZONE_BYTES && id.all { it in ZONE_CHARS }

    private const val U8 = 0xFF
    private const val U16 = 0xFFFF
    private val ZONE_CHARS: Set<Char> = (('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('/', '_', '-', '+', ':')).toSet()
}
