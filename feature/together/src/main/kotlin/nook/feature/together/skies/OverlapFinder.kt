package nook.feature.together.skies

import nook.core.protocol.skies.SleepWindow
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** A span of time in UTC, [start] inclusive, [end] exclusive; always non-empty. */
data class TimeSpan(val start: Instant, val end: Instant) {
    init {
        require(start < end) { "Invariant: non-empty span" }
    }

    val duration: Duration get() = Duration.between(start, end)
}

/** One person for the overlap finder: their time zone and their usual sleep window in their own wall-clock time. */
class Sleeper(val zone: ZoneId, val sleep: SleepWindow)

/**
 * The overlap finder (COUPLE_FEATURES.md A2, FR-LD-2, ADR-092): when both people are usually awake in the next
 * [HORIZON], in UTC, from each one's sleep window read in their own zone. No network and no guessing: a person whose
 * window is unknown is not assumed to keep any hours.
 *
 * Daylight saving and midnight are handled by placing each night on the real calendar: a night starts on a local
 * date at the sleep time and ends at the wake time on the same date, or the next one when the window crosses
 * midnight. Local times are resolved by java.time's rules: a time inside a spring-forward gap moves forward by the
 * gap, and one inside a fall-back overlap takes the earlier offset. So a night over a spring-forward change is an hour
 * shorter in UTC and one over a fall-back change an hour longer, which is what each person lives through.
 *
 * Cost: O(1). The 24-hour horizon touches at most three local dates per zone, so each person has at most four nights
 * to place and at most five awake spans; intersecting two sorted lists of at most five spans is a linear merge.
 */
object OverlapFinder {
    /** How far ahead windows are looked for. */
    val HORIZON: Duration = Duration.ofHours(24)

    /** Windows shorter than this are not offered as "a good time to talk". */
    val MIN_WINDOW: Duration = Duration.ofMinutes(15)

    /** Times in the next [HORIZON] from [now] when both are usually awake, earliest first, at least [MIN_WINDOW]. */
    fun overlap(now: Instant, me: Sleeper, partner: Sleeper): List<TimeSpan> =
        intersect(awake(now, me), awake(now, partner)).filter { it.duration >= MIN_WINDOW }

    /** Times in the next [HORIZON] from [now] when [person] is usually awake, earliest first. */
    fun awake(now: Instant, person: Sleeper): List<TimeSpan> {
        val end = now.plus(HORIZON)
        val awake = ArrayList<TimeSpan>(MAX_SPANS)
        var cursor = now
        for (night in nights(now, end, person)) {
            if (night.start > cursor) awake += TimeSpan(cursor, night.start)
            if (night.end > cursor) cursor = night.end
        }
        if (cursor < end) awake += TimeSpan(cursor, end)
        return awake
    }

    /** The parts of both sorted, disjoint lists that are in both: a linear merge, O(a + b). */
    fun intersect(a: List<TimeSpan>, b: List<TimeSpan>): List<TimeSpan> {
        val result = ArrayList<TimeSpan>(a.size + b.size)
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            val start = maxOf(a[i].start, b[j].start)
            val end = minOf(a[i].end, b[j].end)
            if (start < end) result += TimeSpan(start, end)
            if (a[i].end <= b[j].end) i++ else j++
        }
        return result
    }

    /**
     * [person]'s nights that touch [from] to [until], clipped to it, sorted and merged. Nights are placed on every
     * local date from the day before [from] (a night that began yesterday may still run) to the date of [until].
     */
    private fun nights(from: Instant, until: Instant, person: Sleeper): List<TimeSpan> {
        val zone = person.zone
        val window = person.sleep
        val sleepAt = LocalTime.of(window.sleepMinute / MINUTES_PER_HOUR, window.sleepMinute % MINUTES_PER_HOUR)
        val wakeAt = LocalTime.of(window.wakeMinute / MINUTES_PER_HOUR, window.wakeMinute % MINUTES_PER_HOUR)
        val crossesMidnight = window.sleepMinute > window.wakeMinute
        val first = from.atZone(zone).toLocalDate().minusDays(1)
        val last = until.atZone(zone).toLocalDate()
        val nights = ArrayList<TimeSpan>(MAX_SPANS)
        var date = first
        while (date <= last) {
            val start = ZonedDateTime.of(date, sleepAt, zone).toInstant()
            val endDate = if (crossesMidnight) date.plusDays(1) else date
            val end = ZonedDateTime.of(endDate, wakeAt, zone).toInstant()
            // A window whose ends both fall in one spring-forward gap can come out empty: no night that day.
            val clippedStart = maxOf(start, from)
            val clippedEnd = minOf(end, until)
            if (clippedStart < clippedEnd) nights += TimeSpan(clippedStart, clippedEnd)
            date = date.plusDays(1)
        }
        return merge(nights)
    }

    private fun merge(spans: List<TimeSpan>): List<TimeSpan> {
        val sorted = spans.sortedBy { it.start }
        val merged = ArrayList<TimeSpan>(sorted.size)
        for (span in sorted) {
            val last = merged.lastOrNull()
            if (last != null && span.start <= last.end) {
                merged[merged.size - 1] = TimeSpan(last.start, maxOf(last.end, span.end))
            } else {
                merged += span
            }
        }
        return merged
    }

    private const val MINUTES_PER_HOUR = 60
    private const val MAX_SPANS = 5
}
