package nook.feature.planner.plans

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import nook.core.common.error.ErrorCode
import nook.core.designsystem.icon.NookIcons
import nook.feature.planner.R
import nook.feature.planner.countdown.placeName
import nook.feature.planner.dates.DateAction
import nook.feature.planner.dates.DateKind
import nook.feature.planner.dates.DateProblem
import nook.feature.planner.dates.DateReminder
import nook.feature.planner.dates.DateStatus
import nook.feature.planner.story.MilestoneSource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** "Fri 12 Dec, 20:00" in [zone], localized. */
internal fun formatAt(millis: Long, zone: ZoneId, locale: Locale): String {
    val at = Instant.ofEpochMilli(millis).atZone(zone)
    return DAY.withLocale(locale).format(at) + ", " + TIME.withLocale(locale).format(at)
}

internal fun formatDay(day: LocalDate, locale: Locale): String = LONG_DAY.withLocale(locale).format(day)

/**
 * The time in both zones side by side (D2): this phone's, then the partner's only while they share their local time
 * and only when it differs. O(1).
 */
@Composable
internal fun bothTimes(millis: Long, mine: ZoneId, partner: ZoneId?, locale: Locale): String {
    val own = formatAt(millis, mine, locale)
    val instant = Instant.ofEpochMilli(millis)
    val theirs = partner?.takeIf { it.rules.getOffset(instant) != mine.rules.getOffset(instant) } ?: return own
    return stringResource(R.string.dates_your_time, own) + " · " +
        stringResource(R.string.dates_in_zone, formatAt(millis, theirs, locale), placeName(theirs))
}

@Composable
internal fun kindText(kind: DateKind): String = stringResource(
    when (kind) {
        DateKind.MovieNight -> R.string.dates_kind_movie
        DateKind.CookTogether -> R.string.dates_kind_cook
        DateKind.Dinner -> R.string.dates_kind_dinner
        DateKind.SleepCall -> R.string.dates_kind_sleep
        DateKind.Workout -> R.string.dates_kind_workout
        DateKind.Study -> R.string.dates_kind_study
        DateKind.JustTalk -> R.string.dates_kind_talk
    },
)

internal fun kindIcon(kind: DateKind): ImageVector = when (kind) {
    DateKind.MovieNight -> NookIcons.Watch
    DateKind.CookTogether -> NookIcons.Smile
    DateKind.Dinner -> NookIcons.Heart
    DateKind.SleepCall -> NookIcons.Moon
    DateKind.Workout -> NookIcons.Timer
    DateKind.Study -> NookIcons.File
    DateKind.JustTalk -> NookIcons.Chat
}

@Composable
internal fun reminderText(reminder: DateReminder): String = stringResource(
    when (reminder) {
        DateReminder.None -> R.string.dates_reminder_none
        DateReminder.AtStart -> R.string.dates_reminder_start
        DateReminder.QuarterHour -> R.string.dates_reminder_quarter
        DateReminder.Hour -> R.string.dates_reminder_hour
        DateReminder.Day -> R.string.dates_reminder_day
    },
)

@Composable
internal fun statusText(status: DateStatus, zone: ZoneId, locale: Locale): String = when (status) {
    DateStatus.Planned -> stringResource(R.string.dates_status_planned)
    DateStatus.NeedsAnswer -> stringResource(R.string.dates_status_needs_answer)
    DateStatus.Waiting -> stringResource(R.string.dates_status_waiting)
    is DateStatus.PartnerProposed ->
        stringResource(R.string.dates_status_partner_proposed, formatAt(status.startMillis, zone, locale))
    is DateStatus.Proposed -> stringResource(R.string.dates_status_proposed, formatAt(status.startMillis, zone, locale))
}

@Composable
internal fun actionText(action: DateAction): String = stringResource(
    when (action) {
        DateAction.SleepCall -> R.string.dates_start_sleep
        DateAction.PrivateCall -> R.string.dates_start_private
        DateAction.WatchTogether -> R.string.dates_start_watch
        DateAction.Call -> R.string.dates_start_call
    },
)

@Composable
internal fun plansProblem(code: ErrorCode): String = when (code) {
    ErrorCode.STORAGE_LOCKED -> stringResource(R.string.plans_problem_locked)
    ErrorCode.PLATFORM_RESOURCE_EXHAUSTED -> stringResource(R.string.plans_problem_full)
    ErrorCode.STORAGE_NOT_FOUND -> stringResource(R.string.plans_problem_gone)
    else -> stringResource(R.string.plans_problem_other)
}

@Composable
internal fun plansProblem(problem: DateProblem): String = when (problem) {
    DateProblem.TitleEmpty -> stringResource(R.string.plans_problem_title_empty)
    DateProblem.TitleTooLong -> stringResource(R.string.plans_problem_title_long)
    DateProblem.TitleCharacters -> stringResource(R.string.plans_problem_title_characters)
    DateProblem.TimeRange, DateProblem.ZoneNotAllowed -> stringResource(R.string.plans_problem_time)
}

/** The title an accepted suggestion gets, in this phone's language. */
@Composable
internal fun suggestionTitle(source: MilestoneSource): String = when (source) {
    MilestoneSource.FirstMessage -> stringResource(R.string.story_first_message)
    MilestoneSource.FirstCall -> stringResource(R.string.story_first_call)
    MilestoneSource.HundredCallHours -> stringResource(R.string.story_hundred_hours)
    MilestoneSource.Person -> ""
}

private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM")
private val LONG_DAY: DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)
private val TIME: DateTimeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
