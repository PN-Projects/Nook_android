package nook.feature.planner.widget

import nook.core.shared.Entry
import nook.feature.planner.countdown.Countdown
import nook.feature.planner.countdown.CountdownMath
import nook.feature.planner.countdown.Phase
import java.time.Instant
import java.time.ZoneId

/**
 * What the widget may know of the next countdown (ADR-114): its title and the whole days left. Nothing else of the
 * countdown, nothing of the partner, the chat, the vault, places or Intimacy Mode ever reaches the widget. Personal:
 * never logged; [toString] is redacted.
 */
class NextUp(val title: String, val days: Long) {
    override fun toString(): String = "NextUp(redacted)"
}

/**
 * The only thing the widget keeps outside the encrypted database (ADR-114): the number it last showed and the local
 * day ([onEpochDay]) that number was true for. A number only: never a title, a date or an identifier.
 */
data class LastDays(val days: Long, val onEpochDay: Long)

/** What the home screen widget shows (ADR-114). */
sealed interface WidgetFace {
    /** "Nook": no countdown ahead, or nothing known while Nook is locked. */
    data object Brand : WidgetFace

    /** A number only: discreet mode (ADR-098), or the last number while Nook is locked. */
    data class Days(val days: Long) : WidgetFace

    /** The next countdown's title and the days left: only while Nook shows content and discreet mode is off. */
    class Titled(val title: String, val days: Long) : WidgetFace {
        override fun equals(other: Any?): Boolean = other is Titled && other.title == title && other.days == days

        override fun hashCode(): Int = title.hashCode() * HASH + days.hashCode()

        override fun toString(): String = "Titled(redacted)"
    }
}

private const val HASH = 31

/**
 * The widget's content rules (ADR-114), pure and total so each is tested on its own. O(1), except [next], which is
 * O(n log n) for n ≤ CountdownLimits.MAX_SHOWN countdowns (one arrangement, as Our space does).
 */
object WidgetRules {
    /** Days beyond this show as this: they bound the widget's text width (274 years; no countdown needs more). */
    const val MAX_DAYS = 99_999L

    /**
     * The next countdown to look forward to (today's or upcoming, the order of Our space), or null. Its days are those
     * Our space shows: whole 24-hour periods for a moment, calendar days for a date.
     */
    fun next(countdowns: List<Entry<Countdown>>, nowMillis: Long, zone: ZoneId): NextUp? =
        CountdownMath.arrange(countdowns, { it.value.whenever }, { it.id }, nowMillis, zone)
            .firstOrNull { (_, left) -> left.phase != Phase.Passed }
            ?.let { (entry, left) ->
                NextUp(entry.value.title, if (left.phase == Phase.Today) 0 else left.days.coerceIn(0, MAX_DAYS))
            }

    /**
     * What the widget shows, in this order (fail closed):
     * - [shown] false (Nook locked, veiled, or its countdowns not read yet): the last number, counted down by the days
     *   since it was true, or [WidgetFace.Brand]; [next] is ignored, so nothing read before the lock can leak through;
     * - no countdown ahead: [WidgetFace.Brand];
     * - [discreet]: the number only;
     * - otherwise the title and the number.
     */
    fun face(shown: Boolean, discreet: Boolean, next: NextUp?, last: LastDays?, todayEpochDay: Long): WidgetFace =
        when {
            !shown -> last?.let { remembered(it, todayEpochDay) }?.let { WidgetFace.Days(it) } ?: WidgetFace.Brand
            next == null -> WidgetFace.Brand
            discreet -> WidgetFace.Days(next.days)
            else -> WidgetFace.Titled(next.title, next.days)
        }

    /** What to keep after reading the countdowns on [todayEpochDay]: the number only, or nothing when none is ahead. */
    fun memory(next: NextUp?, todayEpochDay: Long): LastDays? = next?.let { LastDays(it.days, todayEpochDay) }

    /**
     * The kept number on [todayEpochDay]: counted down by the whole days since it was kept (a clock set back counts as
     * none), or null once the date it counted to has passed. For a moment (whole 24-hour periods) this can be a day
     * off near the time of day; it is corrected at the next unlock.
     */
    fun remembered(last: LastDays, todayEpochDay: Long): Long? {
        if (last.days !in 0..MAX_DAYS) return null
        val elapsed = (todayEpochDay - last.onEpochDay).coerceAtLeast(0)
        return (last.days - elapsed).takeIf { it >= 0 }
    }

    /** The local calendar day of [nowMillis] in [zone], as days since 1970-01-01. O(1). */
    fun epochDay(nowMillis: Long, zone: ZoneId): Long = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        .toEpochDay()

    /** The next local midnight after [nowMillis] in [zone] (a daylight-saving gap resolves forward). O(1). */
    fun nextMidnight(nowMillis: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
            .toEpochMilli()
}

/** The words the widget may use, from string resources: none is built from personal data. */
interface WidgetLabels {
    /** "Nook". */
    val brand: String

    /** "Today". */
    val today: String

    /** [days] as a plain number in the person's locale. */
    fun number(days: Long): String

    /** "12 days to go", with [days] ≥ 1. */
    fun daysToGo(days: Long): String
}

/** The widget's text: a large line, an optional small line, and what TalkBack reads. */
data class WidgetLines(val large: String, val small: String?, val description: String) {
    override fun toString(): String = "WidgetLines(redacted)"
}

/** Turns a face into words (ADR-114). Pure, O(1): the only personal text that can appear is a Titled face's title. */
object WidgetText {
    fun lines(face: WidgetFace, labels: WidgetLabels): WidgetLines = when (face) {
        WidgetFace.Brand -> WidgetLines(labels.brand, null, labels.brand)
        is WidgetFace.Days -> labels.number(face.days).let { WidgetLines(it, null, it) }
        is WidgetFace.Titled -> {
            val left = if (face.days <= 0) labels.today else labels.daysToGo(face.days)
            WidgetLines(face.title, left, "${face.title}, $left")
        }
    }
}
