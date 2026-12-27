package nook.feature.location

import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.SharePrecision
import java.time.Instant
import java.time.ZoneId

/**
 * This phone's own live share as it is persisted (ADR-106 item 8, DATA_MODEL.md LocationShare as built): who, how
 * finely and until when, never where. [startedAtMillis] and [endsAtMillis] are wall-clock instants of this phone; the
 * running share also keeps a boot-clock deadline, so changing the clock never lengthens it. [sequenceReserved] is the
 * highest update sequence that may already have been used: after a process death the share continues above it, so
 * the partner never drops a restored share's updates as old.
 */
data class OwnShare(
    val id: LocationId,
    val precision: SharePrecision,
    val startedAtMillis: Long,
    val endsAtMillis: Long,
    val sequenceReserved: Long,
) {
    override fun toString(): String = "OwnShare($precision, redacted)"
}

/**
 * The text form of [OwnShare] in its setting row: `v1;<id hex>;<precision>;<start>;<end>;<reserved>`. Total: any other
 * text is null, so a damaged row is dropped (the share ends) rather than trusted. O(1).
 */
object OwnShareCodec {
    private const val VERSION = "v1"
    private const val FIELDS = 6
    private const val NUMBERS_FROM = 3

    fun encode(share: OwnShare): String = listOf(
        VERSION,
        share.id.hex(),
        share.precision.id.toString(),
        share.startedAtMillis.toString(),
        share.endsAtMillis.toString(),
        share.sequenceReserved.toString(),
    ).joinToString(";")

    fun decode(text: String?): OwnShare? {
        val parts = text?.takeIf { it.length <= MAX_LENGTH }?.split(';')
        if (parts == null || parts.size != FIELDS || parts[0] != VERSION) return null
        val id = LocationId.parseHex(parts[1])?.takeIf { !it.isZero }
        val precision = parts[2].toIntOrNull()?.let(SharePrecision::fromId)
        val numbers = parts.subList(NUMBERS_FROM, FIELDS).mapNotNull(String::toLongOrNull)
        if (id == null || precision == null || numbers.size != FIELDS - NUMBERS_FROM) return null
        val (start, end, reserved) = numbers
        val sane = start in 0 until end && end - start <= ShareLimits.MAX_SHARE_MILLIS &&
            reserved in 0..LocationCodec.MAX_SEQUENCE
        return if (sane) OwnShare(id, precision, start, end, reserved) else null
    }

    private const val MAX_LENGTH = 128
}

/** The durations of this part (LOCATION_SHARING.md section 2.1, ADR-106 item 9). */
object ShareLimits {
    /** Part 1 stops at 24 hours: longer shares need the daily re-confirmation, which is not built yet. */
    const val MAX_SHARE_MILLIS = 24L * 60 * 60 * 1_000
    const val MIN_SHARE_MILLIS = 60_000L

    /** A request or an unanswered invitation lapses after this. */
    const val REQUEST_LIFETIME_MILLIS = 5L * 60 * 1_000

    /** How long the partner keeps a "Share once" snapshot before wiping it. */
    const val ONCE_VISIBLE_MILLIS = 60L * 60 * 1_000

    /** Updates are reserved in blocks, so the share row is written once per this many updates. */
    const val SEQUENCE_BLOCK = 256L
}

/** The presets of section 2.1 that this part offers. */
enum class DurationPreset(val millis: Long?) {
    Minutes15(15L * 60_000),
    Hour1(60L * 60_000),
    Hours4(4L * 60 * 60_000),
    Hours8(8L * 60 * 60_000),
    Hours24(24L * 60 * 60_000),

    /** Until the next local midnight (at least one minute, at most 24 hours). */
    UntilMidnight(null),
    ;

    /** The share's length when started at [nowMillis] in [zone]. O(1). */
    fun durationMillis(nowMillis: Long, zone: ZoneId): Long = millis ?: untilMidnight(nowMillis, zone)

    companion object {
        fun untilMidnight(nowMillis: Long, zone: ZoneId): Long {
            val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
            val midnight = now.toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            return (midnight - nowMillis).coerceIn(ShareLimits.MIN_SHARE_MILLIS, ShareLimits.MAX_SHARE_MILLIS)
        }

        /** A custom length from the stepper: whole minutes, clamped to this part's range. */
        fun custom(hours: Int, minutes: Int): Long {
            val total = (hours.coerceAtLeast(0) * MINUTES_PER_HOUR + minutes.coerceAtLeast(0)) * MILLIS_PER_MINUTE
            return total.coerceIn(ShareLimits.MIN_SHARE_MILLIS, ShareLimits.MAX_SHARE_MILLIS)
        }

        private const val MINUTES_PER_HOUR = 60L
        private const val MILLIS_PER_MINUTE = 60_000L
    }
}
