package nook.feature.planner.countdown

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Where a countdown stands for the person looking at it. */
enum class Phase { Today, Upcoming, Passed }

/**
 * How long until (or since) a countdown, for one phone at one instant (ADR-088).
 *
 * - For [CountdownWhen.At]: exact elapsed time, the same on both phones. [days] are whole 24-hour periods and
 *   [hours] and [minutes] the rest, so a countdown across a daylight-saving change shows the hours that will really
 *   pass. [ring] is how much of the current 24-hour period has gone (0 just after a day ticks off, nearly 1 before
 *   the next).
 * - For floating dates ([CountdownWhen.OnDay], [CountdownWhen.Yearly]): [days] are calendar days in this phone's zone
 *   ("tomorrow" is 1), [hours] and [minutes] are 0, and [ring] is how much of this phone's today has gone, measured
 *   on the real length of the day (23 or 25 hours on a daylight-saving change).
 *
 * [atMillis] is the moment it begins (for a floating date, its midnight in this phone's zone); [years] is the
 * anniversary's count on that occurrence, when its first year is known.
 */
data class Remaining(
    val phase: Phase,
    val days: Long,
    val hours: Int,
    val minutes: Int,
    val ring: Float,
    val atMillis: Long,
    val years: Int? = null,
)

/**
 * Countdown time maths over java.time, from an instant and a zone given by the caller (an injected clock), so every
 * result is reproducible. [remaining] is O(1) per countdown (a zone-rules lookup is a binary search over that zone's
 * bounded transition table); [arrange] is O(n log n) for n countdowns.
 */
object CountdownMath {
    private const val DAY_MILLIS = 86_400_000L
    private const val HOUR_MILLIS = 3_600_000L
    private const val MINUTE_MILLIS = 60_000L

    fun remaining(whenever: CountdownWhen, nowMillis: Long, zone: ZoneId): Remaining = when (whenever) {
        is CountdownWhen.At -> exact(whenever.epochMillis, nowMillis)
        is CountdownWhen.OnDay -> floating(whenever.date, nowMillis, zone, years = null)
        is CountdownWhen.Yearly -> {
            val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
            val next = nextYearly(whenever.month, whenever.day, today)
            floating(next, nowMillis, zone, years = whenever.sinceYear?.let { next.year - it }?.takeIf { it > 0 })
        }
    }

    /**
     * The next occurrence of a yearly date on or after [today]. February 29 falls on February 28 in years without
     * it (the day before March 1, which is how most people keep a leap-day birthday). O(1).
     */
    fun nextYearly(month: Int, day: Int, today: LocalDate): LocalDate {
        val thisYear = occurrence(month, day, today.year)
        return if (thisYear.isBefore(today)) occurrence(month, day, today.year + 1) else thisYear
    }

    /** The date a yearly [month]/[day] falls on in [year]. */
    fun occurrence(month: Int, day: Int, year: Int): LocalDate {
        // Only February 29 can be past its month's end (Countdown.of checks the rest): it becomes February 28.
        val first = LocalDate.of(year, month, 1)
        return first.withDayOfMonth(day.coerceAtMost(first.lengthOfMonth()))
    }

    /**
     * Countdowns in the order a person reads them: today's first, then upcoming by the moment they begin, then passed
     * ones, the most recent first. Ties by [key], so both phones show the same order. O(n log n).
     */
    fun <K : Comparable<K>, T> arrange(
        items: List<T>,
        whenOf: (T) -> CountdownWhen,
        key: (T) -> K,
        nowMillis: Long,
        zone: ZoneId,
    ): List<Pair<T, Remaining>> {
        val measured = items.map { it to remaining(whenOf(it), nowMillis, zone) }
        return measured.sortedWith(
            compareBy<Pair<T, Remaining>> { it.second.phase.ordinal }
                .thenBy { if (it.second.phase == Phase.Passed) -it.second.atMillis else it.second.atMillis }
                .thenBy { key(it.first) },
        )
    }

    private fun exact(target: Long, now: Long): Remaining {
        if (now >= target) {
            return Remaining(Phase.Passed, (now - target) / DAY_MILLIS, 0, 0, 1f, target)
        }
        val left = target - now
        val rest = left % DAY_MILLIS
        return Remaining(
            phase = Phase.Upcoming,
            days = left / DAY_MILLIS,
            hours = (rest / HOUR_MILLIS).toInt(),
            minutes = (rest % HOUR_MILLIS / MINUTE_MILLIS).toInt(),
            ring = 1f - rest.toFloat() / DAY_MILLIS,
            atMillis = target,
        )
    }

    private fun floating(date: LocalDate, now: Long, zone: ZoneId, years: Int?): Remaining {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val days = ChronoUnit.DAYS.between(today, date)
        // atStartOfDay resolves a midnight that a daylight-saving gap skips to the first valid instant.
        val start = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val ring = ((now - start).toFloat() / (end - start).coerceAtLeast(1L)).coerceIn(0f, 1f)
        val at = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val phase = when {
            days == 0L -> Phase.Today
            days > 0L -> Phase.Upcoming
            else -> Phase.Passed
        }
        return Remaining(phase, kotlin.math.abs(days), 0, 0, ring, at, years)
    }
}
