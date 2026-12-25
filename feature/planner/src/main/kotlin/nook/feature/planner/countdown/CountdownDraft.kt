package nook.feature.planner.countdown

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * What the editor holds while the person types (ADR-088): plain values, so it survives configuration changes and is
 * tested without a screen. [shareZone] is off unless the person turns it on for this countdown (CLAUDE.md rule 11):
 * only then does [toCountdown] attach this phone's zone, and only to a moment ([CountdownWhen.At]).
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
     */
    fun toCountdown(title: String, zone: ZoneId): CountdownCheck {
        val whenever = when {
            yearly -> CountdownWhen.Yearly(date.monthValue, date.dayOfMonth, if (countYears) date.year else null)
            allDay -> CountdownWhen.OnDay(date)
            else -> CountdownWhen.At(
                date.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli(),
            )
        }
        return Countdown.of(title, whenever, if (isMoment && shareZone) zone else null)
    }

    companion object {
        private const val MINUTES_PER_HOUR = 60
        private const val DEFAULT_MINUTE_OF_DAY = 20 * MINUTES_PER_HOUR

        /**
         * A draft for [existing], seen from this phone ([zone] at [nowMillis]), or a new one: tomorrow, all day. The
         * zone switch starts on only when the countdown already carries this phone's own zone.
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
                        shareZone = existing.zone == zone,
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
