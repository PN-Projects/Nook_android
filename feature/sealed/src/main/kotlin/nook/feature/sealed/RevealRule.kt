package nook.feature.sealed

import nook.core.protocol.sealed.RevealAt
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * When a letter opens on this phone (ADR-089). A [RevealAt.Moment] is the same instant everywhere. A
 * [RevealAt.LocalMinute] is a wall-clock time read in this phone's zone: "Dec 31, 23:59 their time" opens at 23:59
 * wherever the receiver is. A time that does not exist in the zone (a daylight-saving gap) moves forward by the gap; a
 * time that exists twice (the hour repeated in autumn) opens at the first. O(1).
 */
object RevealRule {
    fun instant(at: RevealAt, zone: ZoneId): Long = when (at) {
        is RevealAt.Moment -> at.epochMillis
        is RevealAt.LocalMinute -> localMinuteDate(at.minute).atZone(zone).toInstant().toEpochMilli()
    }

    /**
     * When a letter that first arrived when it would have opened at [pinned] opens now, in [zone]: never before
     * [pinned]. Changing the phone's time zone east after a letter arrived could otherwise open it up to a day early;
     * travelling west still opens it at the later local time.
     */
    fun due(at: RevealAt, zone: ZoneId, pinned: Long): Long = maxOf(pinned, instant(at, zone))

    /**
     * The earliest instant [at] can open on any phone: a moment itself; a local minute where it comes first, in the
     * farthest east zone on Earth (UTC+14). The sender uses it to tell whether the partner may already have read a
     * letter (security review M2). O(1).
     */
    fun earliest(at: RevealAt): Long = when (at) {
        is RevealAt.Moment -> at.epochMillis
        is RevealAt.LocalMinute -> at.minute * MILLIS_PER_MINUTE - EAST_MILLIS
    }

    /** The local date and time of a [RevealAt.LocalMinute], for display. */
    fun localMinuteDate(minute: Long): LocalDateTime =
        LocalDateTime.ofEpochSecond(minute * SECONDS_PER_MINUTE, 0, ZoneOffset.UTC)

    /** The [RevealAt.LocalMinute] of a local date and time (seconds dropped). */
    fun localMinuteOf(date: LocalDateTime): Long = date.toEpochSecond(ZoneOffset.UTC) / SECONDS_PER_MINUTE

    private const val SECONDS_PER_MINUTE = 60L
    private const val MILLIS_PER_MINUTE = 60_000L

    /** UTC+14, the widest offset east. */
    private const val EAST_MILLIS = 14L * 60 * 60 * 1000
}
