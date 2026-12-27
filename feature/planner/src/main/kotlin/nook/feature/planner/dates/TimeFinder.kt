package nook.feature.planner.dates

import kotlinx.coroutines.flow.Flow
import nook.core.protocol.skies.SleepWindow
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** One person for "Find a time": their zone and usual sleep hours in their own wall-clock time. */
class Hours(val zone: ZoneId, val sleep: SleepWindow) {
    override fun toString(): String = "Hours(redacted)"
}

/** A free span in epoch milliseconds, [start] inclusive, [end] exclusive. */
data class Span(val start: Long, val end: Long) {
    val length: Long get() = end - start
}

/**
 * "Find a time" (COUPLE_FEATURES.md D2, ADR-110 item 5): the next time in the coming week when both people are usually
 * awake for at least the date's length, from each one's sleep hours read in their own zone. Local and pure: nothing
 * is guessed for a person whose hours are not known, and nothing leaves the phone.
 *
 * Each night is placed on the real calendar of its own zone (start at the sleep time on a date, end at the wake time
 * on the same date or the next when it crosses midnight). java.time resolves gaps (moved forward) and overlaps
 * (earlier offset), so a night over a daylight-saving change is an hour shorter or longer in UTC, as each person lives
 * it. Nights are merged and complemented into awake spans; the two sorted lists are intersected by a linear merge.
 *
 * Cost: O(d) for a horizon of d days: each person has at most d + 2 nights and d + 3 awake spans, the merge is
 * linear, and the first fitting span is found in one pass. With the 7-day horizon that is a constant.
 */
object TimeFinder {
    const val HORIZON_DAYS = 7L
    const val DAY_MILLIS = 24L * 60 * 60 * 1000

    /** Suggestions start on a quarter hour. */
    const val STEP_MILLIS = 15L * 60 * 1000

    /** The time a suggested date needs both awake. */
    const val DEFAULT_LENGTH_MILLIS = 60L * 60 * 1000

    /**
     * The first start at or after [now] (rounded up to a quarter hour) with [length] of both awake, within the
     * horizon, or null when the week has none.
     */
    fun next(now: Long, me: Hours, partner: Hours, length: Long = DEFAULT_LENGTH_MILLIS): Long? {
        val from = roundUp(now)
        val until = from + HORIZON_DAYS * DAY_MILLIS
        for (span in intersect(awake(from, until, me), awake(from, until, partner))) {
            val start = roundUp(span.start)
            if (span.end - start >= length) return start
        }
        return null
    }

    /** Times from [from] to [until] when [person] is usually awake, earliest first. O(d). */
    fun awake(from: Long, until: Long, person: Hours): List<Span> {
        val awake = ArrayList<Span>()
        var cursor = from
        for (night in nights(from, until, person)) {
            if (night.start > cursor) awake += Span(cursor, night.start)
            if (night.end > cursor) cursor = night.end
        }
        if (cursor < until) awake += Span(cursor, until)
        return awake
    }

    /** The parts in both sorted, disjoint lists: a linear merge, O(a + b). */
    fun intersect(a: List<Span>, b: List<Span>): List<Span> {
        val result = ArrayList<Span>(a.size + b.size)
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            val start = maxOf(a[i].start, b[j].start)
            val end = minOf(a[i].end, b[j].end)
            if (start < end) result += Span(start, end)
            if (a[i].end <= b[j].end) i++ else j++
        }
        return result
    }

    private fun nights(from: Long, until: Long, person: Hours): List<Span> {
        val zone = person.zone
        val window = person.sleep
        val sleepAt = LocalTime.of(window.sleepMinute / MINUTES_PER_HOUR, window.sleepMinute % MINUTES_PER_HOUR)
        val wakeAt = LocalTime.of(window.wakeMinute / MINUTES_PER_HOUR, window.wakeMinute % MINUTES_PER_HOUR)
        val crosses = window.sleepMinute > window.wakeMinute
        val first = Instant.ofEpochMilli(from).atZone(zone).toLocalDate().minusDays(1)
        val last = Instant.ofEpochMilli(until).atZone(zone).toLocalDate()
        val nights = ArrayList<Span>()
        var date = first
        while (date <= last) {
            val start = ZonedDateTime.of(date, sleepAt, zone).toInstant().toEpochMilli()
            val end = ZonedDateTime.of(if (crosses) date.plusDays(1) else date, wakeAt, zone).toInstant().toEpochMilli()
            val clippedStart = maxOf(start, from)
            val clippedEnd = minOf(end, until)
            if (clippedStart < clippedEnd) nights += Span(clippedStart, clippedEnd)
            date = date.plusDays(1)
        }
        nights.sortBy { it.start }
        val merged = ArrayList<Span>(nights.size)
        for (span in nights) {
            val previous = merged.lastOrNull()
            if (previous != null && span.start <= previous.end) {
                merged[merged.size - 1] = Span(previous.start, maxOf(previous.end, span.end))
            } else {
                merged += span
            }
        }
        return merged
    }

    private fun roundUp(millis: Long): Long = Math.floorDiv(millis + STEP_MILLIS - 1, STEP_MILLIS) * STEP_MILLIS

    private const val MINUTES_PER_HOUR = 60
}

/**
 * What "Find a time" can do now (ADR-110 item 5). It needs both people's sleep hours, which each person shares only
 * with their local time (ADR-092): otherwise it is off and says what is missing.
 */
sealed interface FinderState {
    /** This person has not set or does not share their sleep hours (and local time). */
    data object NeedMine : FinderState

    /** The partner does not share their local time and sleep hours. */
    data object NeedPartner : FinderState

    data class Ready(val me: Hours, val partner: Hours) : FinderState
}

/**
 * Both people's hours as this phone knows them, from the Two Skies sharing (ADR-092) through the app. [mySleep] is
 * set only while this person shares local time and sleep hours, and [partnerZone] and [partnerSleep] only while the
 * partner shares them; nothing here is sent anywhere.
 */
class CoupleHours(
    val myZone: ZoneId,
    val mySleep: SleepWindow?,
    val partnerZone: ZoneId?,
    val partnerSleep: SleepWindow?,
) {
    val finder: FinderState
        get() = when {
            mySleep == null -> FinderState.NeedMine
            partnerZone == null || partnerSleep == null -> FinderState.NeedPartner
            else -> FinderState.Ready(Hours(myZone, mySleep), Hours(partnerZone, partnerSleep))
        }

    override fun toString(): String = "CoupleHours(redacted)"
}

/** Where the planner learns both people's hours; the app bridges it from Two Skies (features never import features). */
fun interface CoupleHoursSource {
    fun hours(): Flow<CoupleHours>
}
