package nook.feature.planner.countdown

import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * When a countdown happens (COUPLE_FEATURES.md A5 and A6, ADR-088). Three kinds, so that each answers "how long until"
 * the way a person means it:
 * - [At]: one moment, the same instant on both phones wherever they are (a flight, a call, a visit's arrival).
 * - [OnDay]: one calendar day, floating: it begins at midnight wherever each phone is (an all-day date).
 * - [Yearly]: a special date or anniversary, floating like [OnDay], every year. February 29 falls on February 28 in
 *   years without one.
 */
sealed interface CountdownWhen {
    data class At(val epochMillis: Long) : CountdownWhen

    data class OnDay(val date: LocalDate) : CountdownWhen

    /** [sinceYear]: the first year, so "3 years" can be shown; null when the years are not counted. */
    data class Yearly(val month: Int, val day: Int, val sinceYear: Int?) : CountdownWhen
}

/**
 * One countdown or special date both partners edit (FR-LD-4, FR-LD-5). [zone] is the time zone the moment was set
 * in, present only for [CountdownWhen.At] and only when the person who set it chose to show it (CLAUDE.md rule 11:
 * a time zone is a person's state, so it is never sent by default). Personal: never logged or put in notifications.
 */
class Countdown private constructor(val title: String, val whenever: CountdownWhen, val zone: ZoneId?) {

    override fun equals(other: Any?): Boolean =
        other is Countdown && other.title == title && other.whenever == whenever && other.zone == zone

    override fun hashCode(): Int = (title.hashCode() * HASH + whenever.hashCode()) * HASH + (zone?.hashCode() ?: 0)

    override fun toString(): String = "Countdown(redacted)"

    companion object {
        private const val HASH = 31

        /**
         * A checked countdown, or the first problem with the input. [title] is trimmed. O(t) for a title of t
         * characters, which [CountdownLimits.MAX_TITLE_CHARS] bounds.
         */
        fun of(title: String, whenever: CountdownWhen, zone: ZoneId? = null): CountdownCheck {
            val trimmed = title.trim()
            val problem = titleProblem(trimmed) ?: whenProblem(whenever)
                ?: if (zone != null && whenever !is CountdownWhen.At) CountdownProblem.ZoneNotAllowed else null
            return if (problem != null) {
                CountdownCheck.Invalid(problem)
            } else {
                CountdownCheck.Valid(Countdown(trimmed, whenever, zone))
            }
        }

        /** Null when [title] (already trimmed) is acceptable. */
        fun titleProblem(title: String): CountdownProblem? {
            val points = title.codePointCount(0, title.length)
            return when {
                title.isEmpty() -> CountdownProblem.TitleEmpty
                points > CountdownLimits.MAX_TITLE_CHARS -> CountdownProblem.TitleTooLong
                title.toByteArray(Charsets.UTF_8).size > CountdownLimits.MAX_TITLE_BYTES ->
                    CountdownProblem.TitleTooLong
                title.codePoints().anyMatch(::forbidden) -> CountdownProblem.TitleCharacters
                else -> null
            }
        }

        private fun whenProblem(whenever: CountdownWhen): CountdownProblem? = when (whenever) {
            is CountdownWhen.At ->
                if (whenever.epochMillis in MIN_MILLIS..MAX_MILLIS) null else CountdownProblem.DateRange
            is CountdownWhen.OnDay -> if (whenever.date.year in YEARS) null else CountdownProblem.DateRange
            is CountdownWhen.Yearly -> when {
                !validMonthDay(whenever.month, whenever.day) -> CountdownProblem.DateRange
                whenever.sinceYear != null && whenever.sinceYear !in YEARS -> CountdownProblem.DateRange
                whenever.sinceYear != null &&
                    !validDate(whenever.sinceYear, whenever.month, whenever.day) -> CountdownProblem.DateRange
                else -> null
            }
        }

        /** Month and day exist in some year (February 29 included). */
        internal fun validMonthDay(month: Int, day: Int): Boolean = validDate(LEAP_YEAR, month, day)

        private fun validDate(year: Int, month: Int, day: Int): Boolean =
            month in 1..MONTHS && day in 1..LocalDate.of(year, month, 1).lengthOfMonth()

        /** Control characters, bidirectional overrides (they can make a title read differently), lone surrogates. */
        private fun forbidden(point: Int): Boolean = Character.isISOControl(point) || point in BIDI_EMBEDDINGS ||
            point in BIDI_ISOLATES || point == LINE_SEPARATOR || point == PARAGRAPH_SEPARATOR ||
            point in Char.MIN_SURROGATE.code..Char.MAX_SURROGATE.code

        private val YEARS = CountdownLimits.MIN_YEAR..CountdownLimits.MAX_YEAR
        private val MIN_MILLIS = LocalDate.of(CountdownLimits.MIN_YEAR, 1, 1).atStartOfDay(ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        private val MAX_MILLIS = LocalDate.of(CountdownLimits.MAX_YEAR + 1, 1, 1).atStartOfDay(ZoneOffset.UTC)
            .toInstant().toEpochMilli() - 1
        private const val LEAP_YEAR = 2000
        private const val MONTHS = 12
        private val BIDI_EMBEDDINGS = 0x202A..0x202E
        private val BIDI_ISOLATES = 0x2066..0x2069
        private const val LINE_SEPARATOR = 0x2028
        private const val PARAGRAPH_SEPARATOR = 0x2029
    }
}

/** What [Countdown.of] found. */
sealed interface CountdownCheck {
    data class Valid(val countdown: Countdown) : CountdownCheck

    data class Invalid(val problem: CountdownProblem) : CountdownCheck
}

/** Why an input is not a countdown; the editor shows each as calm copy. */
enum class CountdownProblem { TitleEmpty, TitleTooLong, TitleCharacters, DateRange, ZoneNotAllowed }

/** Bounds of countdowns (ENGINEERING_STANDARDS: nothing unbounded). */
object CountdownLimits {
    /** Characters (code points) of a title. */
    const val MAX_TITLE_CHARS = 60

    /** Encoded bytes of a title: [MAX_TITLE_CHARS] code points of at most 4 bytes each. */
    const val MAX_TITLE_BYTES = MAX_TITLE_CHARS * 4

    /**
     * Present countdowns, both phones' together as this phone sees them (unreadable ones included), at which this
     * phone refuses another add with PLATFORM_RESOURCE_EXHAUSTED. Countdowns do not record who set them, so the
     * limit is shared, not per phone.
     */
    const val MAX_COUNTDOWNS = 100

    /**
     * Countdowns shown: both phones may each add up to [MAX_COUNTDOWNS] while apart, so the merged list can be twice
     * as long. Beyond this the rest are not read (the list query is bounded).
     */
    const val MAX_SHOWN = MAX_COUNTDOWNS * 2

    /** Dates outside these years are refused: no countdown needs them, and they bound the time maths. */
    const val MIN_YEAR = 1900
    const val MAX_YEAR = 2200
}
