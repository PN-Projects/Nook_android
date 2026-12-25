package nook.core.protocol.skies

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * When a person usually sleeps, as wall-clock minutes of their own day (0 to 1439): from [sleepMinute] until
 * [wakeMinute]. A window that crosses midnight (23:00 to 07:00) has `sleepMinute > wakeMinute`. The two are never
 * equal: "never sleeps" and "always asleep" are not windows.
 */
data class SleepWindow(val sleepMinute: Int, val wakeMinute: Int) {
    /** True when both ends are minutes of a day and differ. */
    val isValid: Boolean
        get() = sleepMinute in 0 until MINUTES_PER_DAY && wakeMinute in 0 until MINUTES_PER_DAY &&
            sleepMinute != wakeMinute

    companion object {
        const val MINUTES_PER_DAY = 1440
    }
}

/**
 * What one person shares about their sky (ADR-092, COUPLE_FEATURES.md A1 and A2): their time zone identifier and,
 * only together with it, their usual sleep window. Each field is present only while its own sharing toggle is on, so
 * a toggle that is off leaves no trace in the bytes (CLAUDE.md rule 11). Personal: never printed.
 */
class SkyShare(val zone: String?, val sleep: SleepWindow?) {
    override fun equals(other: Any?): Boolean = other is SkyShare && other.zone == zone && other.sleep == sleep

    override fun hashCode(): Int = 31 * zone.hashCode() + sleep.hashCode()

    override fun toString(): String = "SkyShare(redacted)"
}

/**
 * The value register of one person's sky share (PROTOCOL.md section 12.5, ADR-092). It travels inside
 * shared-collection operations, which ride the chat ratchet (rule 19), and is stored in the encrypted database on
 * both phones.
 *
 * Layout, big-endian: version (u8, 1), flags (u8: bit 0 zone, bit 1 sleep window; bit 0 always set, every other bit
 * clear), zone length (u8, 1 to [MAX_ZONE_BYTES]) and zone identifier (ASCII letters, digits and `/ _ + - :`,
 * starting with a letter), then with bit 1 the sleep minute and the wake minute (u16 each, 0 to 1439, different).
 * Nothing may follow. At most [MAX_SIZE] bytes.
 *
 * A sleep window is never sent without the zone: wall-clock minutes mean nothing without the zone they are read in,
 * and sending them in UTC instead would hint at the zone the person chose not to share (ADR-092 item 3).
 *
 * Total: [decode] yields a share or a typed error for any input and never throws. O(n) in the value's size.
 */
object SkyCodec {
    /** The skies collection's registered type (PROTOCOL.md section 12.5); stable forever. */
    const val COLLECTION_TYPE = 0x0401

    /** The one item type of the collection: one person's share (one register per author). */
    const val ITEM_SHARE = 1

    const val VERSION = 1
    const val FLAG_ZONE = 0x01
    const val FLAG_SLEEP = 0x02
    private const val KNOWN_FLAGS = FLAG_ZONE or FLAG_SLEEP

    /** Version, flags and the zone length. */
    private const val HEADER = 3

    /** The longest IANA identifiers are about 30 characters; 64 leaves room and bounds the value. */
    const val MAX_ZONE_BYTES = 64
    const val MAX_SIZE = 1 + 1 + 1 + MAX_ZONE_BYTES + 2 * Short.SIZE_BYTES

    /**
     * The value bytes of [share], or null when it cannot be sent: nothing to share, a sleep window without a zone, an
     * invalid window, or a zone identifier outside the allowed form. O(n).
     */
    fun encode(share: SkyShare): ByteArray? {
        val zone = share.zone ?: return null
        if (!isZoneId(zone)) return null
        val sleep = share.sleep
        if (sleep != null && !sleep.isValid) return null
        val zoneBytes = zone.toByteArray(Charsets.US_ASCII)
        val size = HEADER + zoneBytes.size + if (sleep != null) 2 * Short.SIZE_BYTES else 0
        val writer = WireWriter(size)
            .u8(VERSION)
            .u8(if (sleep != null) FLAG_ZONE or FLAG_SLEEP else FLAG_ZONE)
            .u8(zoneBytes.size)
            .bytes(zoneBytes)
        if (sleep != null) writer.u16(sleep.sleepMinute).u16(sleep.wakeMinute)
        return writer.toByteArray()
    }

    /**
     * The share in [bytes]. PROTOCOL_OVERSIZE over [MAX_SIZE]; PROTOCOL_UNSUPPORTED_VERSION for another version;
     * PROTOCOL_INVALID_FIELD for unknown or missing flags, a bad zone identifier or an invalid window;
     * PROTOCOL_TRUNCATED and PROTOCOL_TRAILING_BYTES for a short or long value.
     */
    fun decode(bytes: ByteArray): Outcome<SkyShare> {
        if (bytes.size > MAX_SIZE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            if (reader.u8() != VERSION) throw WireException(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION)
            val flags = reader.u8()
            valid((flags and KNOWN_FLAGS.inv()) == 0 && (flags and FLAG_ZONE) != 0)
            val zone = String(reader.bytes(reader.u8(), 1, MAX_ZONE_BYTES), Charsets.ISO_8859_1)
            valid(isZoneId(zone))
            val sleep = if ((flags and FLAG_SLEEP) != 0) SleepWindow(reader.u16(), reader.u16()) else null
            valid(sleep == null || sleep.isValid)
            SkyShare(zone, sleep)
        }
    }

    private fun valid(condition: Boolean) {
        if (!condition) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
    }

    /** The identifier form this codec carries: 1 to [MAX_ZONE_BYTES] ASCII characters, a letter first. O(n). */
    fun isZoneId(zone: String): Boolean = zone.length in 1..MAX_ZONE_BYTES && zone[0].isAsciiLetter() &&
        zone.all { it.isAsciiLetter() || it in '0'..'9' || it in ZONE_PUNCTUATION }

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

    private const val ZONE_PUNCTUATION = "/_+-:"
}
