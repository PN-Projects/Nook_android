package nook.feature.planner.countdown

import nook.core.shared.ValueCodec
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId

/**
 * A countdown's value register bytes (ADR-088, PROTOCOL.md section 12.5). Big-endian, nothing may follow:
 *
 * | Field | Size |
 * |-------|------|
 * | version | u8, 1 |
 * | kind | u8: 1 At, 2 OnDay, 3 Yearly |
 * | flags | u8: bit 0 a zone follows the title (At only); other bits zero |
 * | title length | u8, 1 to 240 |
 * | title | strict UTF-8, checked as [Countdown.titleProblem] does |
 * | zone length, zone | u8 1 to 64, then ASCII region id (only with bit 0) |
 * | At | epoch milliseconds (i64) |
 * | OnDay | year (u16), month (u8), day (u8) |
 * | Yearly | month (u8), day (u8), first year (u16, 0 when the years are not counted) |
 *
 * [decode] is total: anything else (a newer version, a broken value) gives null, and the item is skipped. A zone this
 * phone's time zone database does not know is dropped rather than the countdown: the moment itself is absolute.
 * O(n) for n bytes, at most [MAX_BYTES].
 */
object CountdownCodec : ValueCodec<Countdown> {
    const val VERSION = 1
    private const val KIND_AT = 1
    private const val KIND_ON_DAY = 2
    private const val KIND_YEARLY = 3
    private const val FLAG_ZONE = 1
    const val MAX_ZONE_BYTES = 64
    private const val HEADER = 4
    private const val U8 = 0xFF
    private const val U16 = 0xFFFF

    /** The largest encoding: header, title, zone and the longest kind body (8 bytes). */
    const val MAX_BYTES = HEADER + CountdownLimits.MAX_TITLE_BYTES + 1 + MAX_ZONE_BYTES + Long.SIZE_BYTES

    override fun encode(value: Countdown): ByteArray {
        val title = value.title.toByteArray(Charsets.UTF_8)
        // A zone id the decoder would refuse is left out rather than making the whole value unreadable.
        val zone = value.zone?.id?.takeIf(::encodableZone)?.toByteArray(Charsets.US_ASCII)
        val buffer = ByteBuffer.allocate(MAX_BYTES)
        buffer.put(VERSION.toByte())
        buffer.put(kindOf(value.whenever).toByte())
        buffer.put((if (zone != null) FLAG_ZONE else 0).toByte())
        buffer.put(title.size.toByte())
        buffer.put(title)
        if (zone != null) {
            buffer.put(zone.size.toByte())
            buffer.put(zone)
        }
        when (val whenever = value.whenever) {
            is CountdownWhen.At -> buffer.putLong(whenever.epochMillis)
            is CountdownWhen.OnDay -> {
                buffer.putShort(whenever.date.year.toShort())
                buffer.put(whenever.date.monthValue.toByte())
                buffer.put(whenever.date.dayOfMonth.toByte())
            }
            is CountdownWhen.Yearly -> {
                buffer.put(whenever.month.toByte())
                buffer.put(whenever.day.toByte())
                buffer.putShort((whenever.sinceYear ?: 0).toShort())
            }
        }
        return buffer.array().copyOf(buffer.position())
    }

    override fun decode(bytes: ByteArray): Countdown? {
        if (bytes.size !in HEADER..MAX_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes)
        val version = buffer.get().toInt() and U8
        val kind = buffer.get().toInt() and U8
        val flags = buffer.get().toInt() and U8
        if (version != VERSION || flags and FLAG_ZONE.inv() != 0) return null
        val fields = fields(buffer, kind, zoned = flags and FLAG_ZONE != 0) ?: return null
        val zone = fields.zone?.let(::knownZone)
        return (Countdown.of(fields.title, fields.whenever, zone) as? CountdownCheck.Valid)?.countdown
    }

    private class Fields(val title: String, val zone: String?, val whenever: CountdownWhen)

    /** Everything after the header, all of it consumed; a title must already be in its trimmed form. */
    private fun fields(buffer: ByteBuffer, kind: Int, zoned: Boolean): Fields? {
        val title = text(buffer, CountdownLimits.MAX_TITLE_BYTES)
            ?.takeIf { Countdown.titleProblem(it) == null && it == it.trim() } ?: return null
        val zone = if (zoned) zoneText(buffer) ?: return null else null
        val whenever = body(kind, buffer) ?: return null
        val consistent = !buffer.hasRemaining() && (zone == null || whenever is CountdownWhen.At)
        return if (consistent) Fields(title, zone, whenever) else null
    }

    private fun kindOf(whenever: CountdownWhen): Int = when (whenever) {
        is CountdownWhen.At -> KIND_AT
        is CountdownWhen.OnDay -> KIND_ON_DAY
        is CountdownWhen.Yearly -> KIND_YEARLY
    }

    private fun body(kind: Int, buffer: ByteBuffer): CountdownWhen? = when (kind) {
        KIND_AT -> if (buffer.remaining() >= Long.SIZE_BYTES) CountdownWhen.At(buffer.getLong()) else null
        KIND_ON_DAY -> if (buffer.remaining() >= ON_DAY_BYTES) {
            val year = buffer.getShort().toInt() and U16
            val month = buffer.get().toInt() and U8
            val day = buffer.get().toInt() and U8
            date(year, month, day)?.let(CountdownWhen::OnDay)
        } else {
            null
        }
        KIND_YEARLY -> if (buffer.remaining() >= YEARLY_BYTES) {
            val month = buffer.get().toInt() and U8
            val day = buffer.get().toInt() and U8
            val since = buffer.getShort().toInt() and U16
            CountdownWhen.Yearly(month, day, since.takeIf { it != 0 })
        } else {
            null
        }
        else -> null
    }

    private fun date(year: Int, month: Int, day: Int): LocalDate? = try {
        LocalDate.of(year, month, day)
    } catch (_: DateTimeException) {
        null
    }

    /** A u8-length strict UTF-8 string of 1 to [max] bytes, or null. */
    private fun text(buffer: ByteBuffer, max: Int): String? {
        if (!buffer.hasRemaining()) return null
        val length = buffer.get().toInt() and U8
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

    /** A zone id in the characters region ids use; whether this phone knows it is decided by [knownZone]. */
    private fun zoneText(buffer: ByteBuffer): String? = text(buffer, MAX_ZONE_BYTES)?.takeIf(::encodableZone)

    /** Region ids ("Asia/Kolkata") and offset ids ("UTC+05:30"): 1 to [MAX_ZONE_BYTES] ASCII characters. */
    internal fun encodableZone(id: String): Boolean = id.length in 1..MAX_ZONE_BYTES && id.all { it in ZONE_CHARS }

    private fun knownZone(id: String): ZoneId? = try {
        ZoneId.of(id)
    } catch (_: DateTimeException) {
        null
    }

    private const val ON_DAY_BYTES = 4
    private const val YEARLY_BYTES = 4
    private val ZONE_CHARS: Set<Char> = (('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('/', '_', '-', '+', ':')).toSet()
}
