package nook.feature.planner.countdown

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * What the editor holds while the person types (ADR-088): plain values, so it survives configuration changes and is
 * tested without a screen. [shareZone] starts off in every editing session, for a new countdown and an edit alike,
 * and is on only once the person turns it on in this session (CLAUDE.md rule 11): only then does [toCountdown] attach
 * this phone's zone, and only to a moment ([CountdownWhen.At]). It never starts from the stored zone or from this
 * phone's zone, so whether a zone survives an edit says nothing about where the editor is.
 */
data class CountdownDraft(
    val yearly: Boolean,
    val allDay: Boolean,
    val countYears: Boolean,
    val shareZone: Boolean,
    val epochDay: Long,
    val minuteOfDay: Int,
) {
    val date: LocalDate get() = LocalDate.ofEpochDay(epochDay)

    val hour: Int get() = minuteOfDay / MINUTES_PER_HOUR

    val minute: Int get() = minuteOfDay % MINUTES_PER_HOUR

    /** True when the zone switch means anything: a moment, not a floating date. */
    val isMoment: Boolean get() = !yearly && !allDay

    /**
     * The countdown this draft describes, with [title], in this phone's [zone]. A local time that a daylight-saving
     * gap skips moves forward by the gap's length, and one an overlap repeats takes the earlier offset (java.time's
     * rules for ZonedDateTime.of).
     *
     * [zoneSharingAllowed] is the hook for the person's global sharing controls (COUPLE_FEATURES.md "Sharing with
     * [partner]": the "Local time and time zone" toggle and "Pause all sharing", not built yet, ADR-088 item 4): when
     * false, no zone is attached whatever [shareZone] says. Until those controls exist the editor passes true.
     */
    fun toCountdown(title: String, zone: ZoneId, zoneSharingAllowed: Boolean = true): CountdownCheck {
        val whenever = when {
            yearly -> CountdownWhen.Yearly(date.monthValue, date.dayOfMonth, if (countYears) date.year else null)
            allDay -> CountdownWhen.OnDay(date)
            else -> CountdownWhen.At(
                date.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli(),
            )
        }
        return Countdown.of(title, whenever, if (isMoment && shareZone && zoneSharingAllowed) zone else null)
    }

    companion object {
        private const val MINUTES_PER_HOUR = 60
        private const val DEFAULT_MINUTE_OF_DAY = 20 * MINUTES_PER_HOUR

        /**
         * A draft for [existing], seen from this phone ([zone] at [nowMillis]), or a new one: tomorrow, all day. The
         * zone switch always starts off (ADR-088 item 4): countdowns do not record who set them, so a stored zone
         * equal to this phone's may be the partner's, and starting from it would share this person's zone without
         * their choice. An edit therefore drops a stored zone unless the person turns the switch on again.
         */
        fun from(existing: Countdown?, nowMillis: Long, zone: ZoneId): CountdownDraft {
            val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
            val fresh = CountdownDraft(
                yearly = false,
                allDay = true,
                countYears = false,
                shareZone = false,
                epochDay = today.plusDays(1).toEpochDay(),
                minuteOfDay = DEFAULT_MINUTE_OF_DAY,
            )
            return when (val whenever = existing?.whenever) {
                null -> fresh
                is CountdownWhen.At -> {
                    val local = Instant.ofEpochMilli(whenever.epochMillis).atZone(zone)
                    fresh.copy(
                        allDay = false,
                        epochDay = local.toLocalDate().toEpochDay(),
                        minuteOfDay = local.hour * MINUTES_PER_HOUR + local.minute,
                    )
                }
                is CountdownWhen.OnDay -> fresh.copy(epochDay = whenever.date.toEpochDay())
                is CountdownWhen.Yearly -> fresh.copy(
                    yearly = true,
                    countYears = whenever.sinceYear != null,
                    epochDay = CountdownMath.occurrence(
                        whenever.month,
                        whenever.day,
                        whenever.sinceYear ?: leapAware(whenever, today.year),
                    ).toEpochDay(),
                )
            }
        }

        /** A year in which the yearly date exists as set, so February 29 is not turned into the 28th on editing. */
        private fun leapAware(yearly: CountdownWhen.Yearly, year: Int): Int {
            var candidate = year
            while (CountdownMath.occurrence(yearly.month, yearly.day, candidate).dayOfMonth != yearly.day) candidate++
            return candidate
        }
    }
}
