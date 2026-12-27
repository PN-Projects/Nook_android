package nook.feature.planner.dates

import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * What a date is for (COUPLE_FEATURES.md D2). The [code]s are wire values and stable forever (PROTOCOL.md section
 * 12.5); a newer phone's kind this phone does not know makes the date unreadable here (skipped, never shown wrong).
 */
enum class DateKind(val code: Int) {
    MovieNight(1),
    CookTogether(2),
    Dinner(3),
    SleepCall(4),
    Workout(5),
    Study(6),
    JustTalk(7),
    ;

    companion object {
        fun of(code: Int): DateKind? = entries.firstOrNull { it.code == code }
    }
}

/** How long before a date each phone reminds its person, with stable wire [code]s. */
enum class DateReminder(val code: Int, val minutesBefore: Long?) {
    None(0, null),
    AtStart(1, 0),
    QuarterHour(2, 15),
    Hour(3, 60),
    Day(4, 24L * 60),
    ;

    companion object {
        fun of(code: Int): DateReminder? = entries.firstOrNull { it.code == code }
    }
}

/**
 * One planned date both partners see and edit (FR-LD-10, ADR-110). Personal: never logged or put in notifications.
 *
 * - [startMillis]: the first (or only) time, an absolute instant: the same moment on both phones.
 * - [weekly]: it repeats every week. With [zone] it keeps its wall-clock time in that zone across daylight-saving
 *   changes; without one it repeats every 7 × 24 hours exactly (ADR-110 item 4).
 * - [zone]: present only on a weekly date, and only when the person who last saved it shares their local time
 *   (CLAUDE.md rule 11, ADR-092): then the partner already sees that zone in Two Skies, so the date adds nothing.
 * - [round] and [confirmed]: the accept-or-propose state (ADR-110 item 2). [round] grows whenever the time changes or
 *   the date is accepted; a proposal counts only while it names the current round, so an acceptance concurrent with
 *   a proposal wins.
 */
class PlanDate private constructor(
    val title: String,
    val kind: DateKind,
    val startMillis: Long,
    val weekly: Boolean,
    val reminder: DateReminder,
    val zone: ZoneId?,
    val round: Long,
    val confirmed: Boolean,
) {
    /**
     * The same date with another time: a new round that waits for the partner again. Every write re-decides the
     * anchor zone (ADR-110 item 4): [anchor] is this phone's zone when the sharing controls allow it now, else null;
     * the stored zone is never carried over, so a phone that stopped sharing never sends it again (rule 11).
     */
    fun movedTo(startMillis: Long, anchor: ZoneId?): PlanDate =
        PlanDate(title, kind, startMillis, weekly, reminder, anchor.takeIf { weekly }, nextRound(), confirmed = false)

    /** Accepted at [startMillis] (its own time, or a proposal's): a new round, confirmed. [anchor] as [movedTo]. */
    fun acceptedAt(startMillis: Long, anchor: ZoneId?): PlanDate =
        PlanDate(title, kind, startMillis, weekly, reminder, anchor.takeIf { weekly }, nextRound(), confirmed = true)

    /** The same date with another anchor zone (the saver's, or none): see [zone]. */
    fun withZone(zone: ZoneId?): PlanDate =
        PlanDate(title, kind, startMillis, weekly, reminder, zone.takeIf { weekly }, round, confirmed)

    private fun nextRound(): Long = if (round >= DateLimits.MAX_ROUND) DateLimits.MAX_ROUND else round + 1

    override fun equals(other: Any?): Boolean = other is PlanDate && other.title == title && other.kind == kind &&
        other.startMillis == startMillis && other.weekly == weekly && other.reminder == reminder &&
        other.zone == zone && other.round == round && other.confirmed == confirmed

    override fun hashCode(): Int {
        var hash = title.hashCode()
        hash = HASH * hash + kind.hashCode()
        hash = HASH * hash + startMillis.hashCode()
        hash = HASH * hash + weekly.hashCode()
        hash = HASH * hash + reminder.hashCode()
        hash = HASH * hash + (zone?.hashCode() ?: 0)
        hash = HASH * hash + round.hashCode()
        return HASH * hash + confirmed.hashCode()
    }

    override fun toString(): String = "PlanDate(redacted)"

    companion object {
        private const val HASH = 31

        /** A checked date, or the first problem with the input. [title] is trimmed. O(t) for a title of t chars. */
        // Every field of a date is one parameter; a builder would only hide the same list.
        @Suppress("LongParameterList")
        fun of(
            title: String,
            kind: DateKind,
            startMillis: Long,
            weekly: Boolean = false,
            reminder: DateReminder = DateReminder.QuarterHour,
            zone: ZoneId? = null,
            round: Long = 0,
            confirmed: Boolean = false,
        ): DateCheck {
            val trimmed = title.trim()
            val problem = PlanText.problem(trimmed, DateLimits.MAX_TITLE_CHARS, multiline = false)
                ?: when {
                    startMillis !in DateLimits.MIN_MILLIS..DateLimits.MAX_MILLIS -> DateProblem.TimeRange
                    zone != null && !weekly -> DateProblem.ZoneNotAllowed
                    round !in 0..DateLimits.MAX_ROUND -> DateProblem.TimeRange
                    else -> null
                }
            return if (problem != null) {
                DateCheck.Invalid(problem)
            } else {
                DateCheck.Valid(PlanDate(trimmed, kind, startMillis, weekly, reminder, zone, round, confirmed))
            }
        }
    }
}

/** What [PlanDate.of] found. */
sealed interface DateCheck {
    data class Valid(val date: PlanDate) : DateCheck

    data class Invalid(val problem: DateProblem) : DateCheck
}

/** Why an input is not a date (or a milestone); each is shown as calm copy. */
enum class DateProblem { TitleEmpty, TitleTooLong, TitleCharacters, TimeRange, ZoneNotAllowed }

/** Bounds of dates (ENGINEERING_STANDARDS: nothing unbounded; ADR-110 item 6). */
object DateLimits {
    const val MAX_TITLE_CHARS = 60

    /** Encoded bytes of a title: [MAX_TITLE_CHARS] code points of at most 4 bytes each. */
    const val MAX_TITLE_BYTES = MAX_TITLE_CHARS * 4

    /**
     * Present dates, both phones' together as this phone sees them (unreadable ones included), at which this phone
     * refuses another add with PLATFORM_RESOURCE_EXHAUSTED.
     */
    const val MAX_DATES = 500

    /** Both phones may each add up to [MAX_DATES] while apart, so up to twice that is read and shown. */
    const val MAX_SHOWN = MAX_DATES * 2

    /** Items read from the collection: every shown date and its proposal register. */
    const val MAX_ITEMS_READ = MAX_SHOWN * 2

    /** The round counter is a u32 on the wire; it stops growing there (four billion changes of one date). */
    const val MAX_ROUND = 0xFFFF_FFFFL

    const val MIN_YEAR = 2000
    const val MAX_YEAR = 2200

    val MIN_MILLIS: Long = LocalDate.of(MIN_YEAR, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val MAX_MILLIS: Long =
        LocalDate.of(MAX_YEAR + 1, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() - 1
}

/** Text checks shared by dates and milestones. */
internal object PlanText {
    /**
     * Null when [text] (already trimmed) is acceptable: 1 to [maxChars] code points, at most 4 bytes each, without
     * control characters (a line feed only when [multiline]), direction overrides or isolates, line or paragraph
     * separators, or lone surrogates (they can make text read differently than it is). O(t).
     */
    fun problem(text: String, maxChars: Int, multiline: Boolean): DateProblem? {
        val points = text.codePointCount(0, text.length)
        return when {
            text.isEmpty() -> DateProblem.TitleEmpty
            points > maxChars -> DateProblem.TitleTooLong
            text.toByteArray(Charsets.UTF_8).size > maxChars * MAX_BYTES_PER_POINT -> DateProblem.TitleTooLong
            text.codePoints().anyMatch { forbidden(it, multiline) } -> DateProblem.TitleCharacters
            else -> null
        }
    }

    private fun forbidden(point: Int, multiline: Boolean): Boolean =
        (Character.isISOControl(point) && !(multiline && point == LINE_FEED)) || point in BIDI_EMBEDDINGS ||
            point in BIDI_ISOLATES || point == LINE_SEPARATOR || point == PARAGRAPH_SEPARATOR ||
            point in Char.MIN_SURROGATE.code..Char.MAX_SURROGATE.code

    const val MAX_BYTES_PER_POINT = 4
    private const val LINE_FEED = 0x0A
    private val BIDI_EMBEDDINGS = 0x202A..0x202E
    private val BIDI_ISOLATES = 0x2066..0x2069
    private const val LINE_SEPARATOR = 0x2028
    private const val PARAGRAPH_SEPARATOR = 0x2029
}

/** Another time proposed for a date (ADR-110 item 2): valid only for the date's [round] it answers. */
data class DateProposal(val round: Long, val startMillis: Long) {
    override fun toString(): String = "DateProposal(redacted)"
}
