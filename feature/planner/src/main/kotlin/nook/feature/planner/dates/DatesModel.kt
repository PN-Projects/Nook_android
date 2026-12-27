package nook.feature.planner.dates

import nook.core.protocol.chat.MessageId
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** What starting a due date opens (ADR-110 item 8); the app maps each to its own feature. */
enum class DateAction { SleepCall, PrivateCall, WatchTogether, Call }

/** The actions a due date of [kind] offers, first the main one. */
fun actionsFor(kind: DateKind): List<DateAction> = when (kind) {
    DateKind.SleepCall -> listOf(DateAction.SleepCall, DateAction.PrivateCall)
    DateKind.MovieNight -> listOf(DateAction.WatchTogether)
    else -> listOf(DateAction.Call)
}

/** One date as the planner shows it now. */
data class DateRow(
    val id: MessageId,
    val date: PlanDate,
    val status: DateStatus,
    /** The occurrence shown: the due one, else the next, else (a passed one-off date) its time. */
    val at: Long,
    val due: Boolean,
    val passed: Boolean,
) {
    override fun toString(): String = "DateRow(redacted)"
}

/** The planner's state. [partnerZone] is set only while the partner shares their local time (rule 11). */
data class DatesUi(
    val rows: List<DateRow> = emptyList(),
    val loaded: Boolean = false,
    val canAdd: Boolean = false,
    val myZone: ZoneId = ZoneId.of("UTC"),
    val partnerZone: ZoneId? = null,
    val finder: FinderState = FinderState.NeedMine,
) {
    override fun toString(): String = "DatesUi(${rows.size})"
}

/** Pure assembly of the rows, so ordering, due and passed are tested on the JVM. */
object DatesModel {
    /**
     * Rows for [entries] at [now]: due and upcoming ones by their shown time (ties by identifier, so both phones
     * agree), then passed one-off dates, most recent first. O(n log n), each row O(1).
     */
    fun rows(entries: List<DateEntry>, now: Long): List<DateRow> {
        val rows = entries.map { entry ->
            val due = DateTimes.dueAt(entry.date, now)
            val at = due ?: DateTimes.nextAtOrAfter(entry.date, now) ?: entry.date.startMillis
            val passed = due == null && DateTimes.nextAtOrAfter(entry.date, now) == null
            DateRow(entry.id, entry.date, entry.status, at, due != null, passed)
        }
        val (passed, ahead) = rows.partition { it.passed }
        return ahead.sortedWith(compareBy<DateRow> { it.at }.thenBy { it.id }) +
            passed.sortedWith(compareByDescending<DateRow> { it.at }.thenBy { it.id })
    }
}

/**
 * The editor's fields as plain values (saved across configuration changes): the day and minute in this phone's
 * zone at the time of editing.
 */
data class DateDraft(
    val kind: DateKind = DateKind.JustTalk,
    val epochDay: Long,
    val minuteOfDay: Int,
    val weekly: Boolean = false,
    val reminder: DateReminder = DateReminder.QuarterHour,
) {
    val day: LocalDate get() = LocalDate.ofEpochDay(epochDay)
    val hour: Int get() = minuteOfDay / MINUTES_PER_HOUR
    val minute: Int get() = minuteOfDay % MINUTES_PER_HOUR

    /**
     * The instant this draft means in [zone]. A wall time in a spring-forward gap moves forward by the gap; one in a
     * fall-back overlap takes the earlier offset (java.time's rules). O(1).
     */
    fun startMillis(zone: ZoneId): Long =
        ZonedDateTime.of(day, LocalTime.of(hour, minute), zone).toInstant().toEpochMilli()

    /** With the time moved to [millis] as seen in [zone]. */
    fun at(millis: Long, zone: ZoneId): DateDraft {
        val local = Instant.ofEpochMilli(millis).atZone(zone)
        return copy(
            epochDay = local.toLocalDate().toEpochDay(),
            minuteOfDay = local.hour * MINUTES_PER_HOUR + local.minute,
        )
    }

    /**
     * The date to save: a new one waits for the partner (round 0); an edit that changes when it happens starts a new
     * round that waits again, and one that does not keeps its state. The anchor zone is this phone's, only for a
     * weekly date and only when [zoneSharingAllowed] ("Local time and time zone" shared and sharing not paused,
     * rule 11); otherwise none, whatever was stored before (ADR-110 item 4). Total.
     */
    fun toDate(title: String, zone: ZoneId, zoneSharingAllowed: Boolean, existing: PlanDate?): DateCheck {
        val start = startMillis(zone)
        val anchor = zone.takeIf { weekly && zoneSharingAllowed }
        val moved = existing == null || existing.startMillis != start || existing.weekly != weekly
        val round = when {
            existing == null -> 0L
            moved -> minOf(existing.round + 1, DateLimits.MAX_ROUND)
            else -> existing.round
        }
        val confirmed = existing != null && !moved && existing.confirmed
        return PlanDate.of(title, kind, start, weekly, reminder, anchor, round, confirmed)
    }

    companion object {
        private const val MINUTES_PER_HOUR = 60

        /** A draft for [existing], or a new one an hour from [now] on the next quarter hour, in [zone]. */
        fun from(existing: PlanDate?, now: Long, zone: ZoneId): DateDraft {
            if (existing != null) {
                return DateDraft(existing.kind, 0, 0, existing.weekly, existing.reminder).at(existing.startMillis, zone)
            }
            val quarter = TimeFinder.STEP_MILLIS
            val start = Math.floorDiv(now + HOUR_MILLIS + quarter - 1, quarter) * quarter
            return DateDraft(epochDay = 0, minuteOfDay = 0).at(start, zone)
        }

        private const val HOUR_MILLIS = 60L * 60 * 1000
    }
}
