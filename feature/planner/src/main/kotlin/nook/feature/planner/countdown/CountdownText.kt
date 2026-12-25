package nook.feature.planner.countdown

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import nook.core.common.error.ErrorCode
import nook.feature.planner.R
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** "Today", "Tomorrow", "In 3 days", "In 3 days and 5 h", "In 4 h 20 min", "2 days ago": calm, short. */
@Composable
internal fun remainingText(countdown: Countdown, left: Remaining): String {
    val days = left.days.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val exact = countdown.whenever is CountdownWhen.At
    return when (left.phase) {
        Phase.Today -> stringResource(R.string.countdowns_today)
        Phase.Passed -> if (exact && days == 0) {
            stringResource(R.string.countdowns_passed_now)
        } else {
            pluralStringResource(R.plurals.countdowns_days_ago, days, days)
        }
        Phase.Upcoming -> when {
            exact && days == 0 -> stringResource(R.string.countdowns_in_hours_minutes, left.hours, left.minutes)
            exact -> stringResource(
                R.string.countdowns_days_hours,
                pluralStringResource(R.plurals.countdowns_in_days, days, days),
                left.hours,
            )
            days == 1 -> stringResource(R.string.countdowns_tomorrow)
            else -> pluralStringResource(R.plurals.countdowns_in_days, days, days)
        }
    }
}

/**
 * When it is, in this phone's terms: a date, a date and time, or "Every year on 3 March". A moment set with the
 * setter's zone also shows their time there when it differs from here ("8:30 AM in Kolkata").
 */
@Composable
internal fun whenText(countdown: Countdown, left: Remaining, zone: ZoneId): String {
    val locale = currentLocale()
    return when (val whenever = countdown.whenever) {
        is CountdownWhen.At -> {
            val instant = Instant.ofEpochMilli(whenever.epochMillis)
            val here = DATE_TIME.withLocale(locale).format(instant.atZone(zone))
            val theirs = countdown.zone
            if (theirs == null || theirs.rules.getOffset(instant) == zone.rules.getOffset(instant)) {
                here
            } else {
                val there = TIME.withLocale(locale).format(instant.atZone(theirs))
                here + " · " + stringResource(R.string.countdowns_in_zone, there, placeName(theirs))
            }
        }
        is CountdownWhen.OnDay -> DATE.withLocale(locale).format(whenever.date)
        is CountdownWhen.Yearly -> {
            val next = Instant.ofEpochMilli(left.atMillis).atZone(zone).toLocalDate()
            val on = stringResource(R.string.countdowns_every_year, DATE.withLocale(locale).format(next))
            left.years?.let { on + " · " + pluralStringResource(R.plurals.countdowns_years, it, it) } ?: on
        }
    }
}

/** The calm sentence for a failed write (UX_SPEC.md section 6). */
@Composable
internal fun problemText(code: ErrorCode): String = when (code) {
    ErrorCode.STORAGE_LOCKED -> stringResource(R.string.countdowns_problem_locked)
    ErrorCode.PLATFORM_RESOURCE_EXHAUSTED -> stringResource(R.string.countdowns_problem_full)
    ErrorCode.STORAGE_NOT_FOUND -> stringResource(R.string.countdowns_problem_gone)
    else -> stringResource(R.string.countdowns_problem_other)
}

@Composable
internal fun problemText(problem: CountdownProblem): String = when (problem) {
    CountdownProblem.TitleEmpty -> stringResource(R.string.countdowns_problem_title_empty)
    CountdownProblem.TitleTooLong -> stringResource(R.string.countdowns_problem_title_long)
    CountdownProblem.TitleCharacters -> stringResource(R.string.countdowns_problem_title_characters)
    CountdownProblem.DateRange, CountdownProblem.ZoneNotAllowed -> stringResource(R.string.countdowns_problem_date)
}

/** "Asia/Kolkata" reads as "Kolkata"; an offset id reads as itself. */
internal fun placeName(zone: ZoneId): String = zone.id.substringAfterLast('/').replace('_', ' ')

/** The app's current locale, read so that a language change recomposes what depends on it. */
@Composable
internal fun currentLocale(): Locale = LocalConfiguration.current.locales[0] ?: Locale.ROOT

internal fun formatDate(date: LocalDate, locale: Locale): String = DATE.withLocale(locale).format(date)

internal fun formatTime(hour: Int, minute: Int, locale: Locale): String =
    TIME.withLocale(locale).format(LocalTime.of(hour, minute))

private val DATE: DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
private val TIME: DateTimeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
private val DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
