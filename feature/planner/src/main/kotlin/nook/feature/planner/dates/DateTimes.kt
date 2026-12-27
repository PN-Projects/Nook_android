package nook.feature.planner.dates

import java.time.Instant
import java.time.ZonedDateTime

/**
 * When a date happens (ADR-110 items 3 and 4). A one-off date happens once, at its start. A weekly one happens every
 * week from its start:
 * - with an anchor zone, at the same wall-clock time in that zone each week (java.time's rules: a time in a
 *   spring-forward gap moves forward by the gap, one in a fall-back overlap keeps the earlier offset), so the instant
 *   moves by the zone's daylight-saving change;
 * - without one, every 7 × 24 hours exactly, so it never moves in UTC (for someone whose own zone changes to summer
 *   time it then shows an hour later on their clock; the editor says so).
 *
 * Everything is O(1): the week index is computed from the elapsed milliseconds and corrected by at most one step
 * (a daylight-saving change moves an occurrence by hours, never by a week).
 */
object DateTimes {
    const val WEEK_MILLIS = 7L * 24 * 60 * 60 * 1000

    /** A due date can be started from this long before its time... */
    const val EARLY_MILLIS = 15L * 60 * 1000

    /** ...until this long after it. */
    const val LATE_MILLIS = 3L * 60 * 60 * 1000

    /** The [index]th occurrence (0 is the start), or null past the date range. */
    fun occurrence(date: PlanDate, index: Long): Long? {
        if (index < 0) return null
        if (index == 0L) return date.startMillis
        if (!date.weekly || index > MAX_WEEKS) return null
        val zone = date.zone
        val at = if (zone == null) {
            date.startMillis + index * WEEK_MILLIS
        } else {
            ZonedDateTime.ofInstant(Instant.ofEpochMilli(date.startMillis), zone).plusWeeks(index).toInstant()
                .toEpochMilli()
        }
        return at.takeIf { it <= DateLimits.MAX_MILLIS }
    }

    /** The first occurrence at or after [from], or null when there is none (a one-off date already passed). */
    fun nextAtOrAfter(date: PlanDate, from: Long): Long? {
        if (date.startMillis >= from) return date.startMillis
        if (!date.weekly) return null
        val estimate = Math.floorDiv(from - date.startMillis, WEEK_MILLIS)
        // The estimate is right or one too low (or high, by a daylight-saving shift): check its neighbours in order.
        for (index in (estimate - 1).coerceAtLeast(0)..estimate + 1) {
            val at = occurrence(date, index) ?: return null
            if (at >= from) return at
        }
        return occurrence(date, estimate + 2)
    }

    /**
     * The occurrence a person would start at [now]: the one whose window ([EARLY_MILLIS] before to [LATE_MILLIS]
     * after) holds [now], or null when none does.
     */
    fun dueAt(date: PlanDate, now: Long): Long? =
        nextAtOrAfter(date, now - LATE_MILLIS)?.takeIf { now >= it - EARLY_MILLIS }

    /**
     * The occurrence to show: the due one if any, else the next one, else (a past one-off date) its start. Never
     * null, so a passed date still shows when it was.
     */
    fun shown(date: PlanDate, now: Long): Long = dueAt(date, now) ?: nextAtOrAfter(date, now) ?: date.startMillis

    /**
     * Reminder instants after [now] for [date], soonest first, at most [max]: each occurrence's time less the
     * reminder's lead. O(max).
     */
    fun reminders(date: PlanDate, now: Long, max: Int): List<Long> {
        val lead = date.reminder.minutesBefore ?: return emptyList()
        val leadMillis = lead * MINUTE_MILLIS
        val wanted = (if (date.weekly) max else minOf(max, 1)).coerceAtLeast(0)
        val result = ArrayList<Long>(wanted)
        var at = nextAtOrAfter(date, now + leadMillis + 1)
        while (at != null && result.size < wanted) {
            result += at - leadMillis
            at = nextAtOrAfter(date, at + 1)
        }
        return result
    }

    /** About 200 years of weeks: past the date range, so a week index never overflows the maths. */
    private const val MAX_WEEKS = 200L * 53
    private const val MINUTE_MILLIS = 60_000L
}
