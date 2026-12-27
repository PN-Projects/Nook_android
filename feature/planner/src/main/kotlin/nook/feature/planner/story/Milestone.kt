package nook.feature.planner.story

import nook.core.protocol.chat.MessageId
import nook.feature.planner.dates.DateProblem
import nook.feature.planner.dates.PlanText
import java.time.LocalDate

/**
 * Where a milestone came from (ADR-110 item 7). The [code]s are wire values and stable forever. A suggested source is
 * set only when the person accepted that suggestion, so neither phone offers it again.
 */
enum class MilestoneSource(val code: Int) {
    Person(0),
    FirstMessage(1),
    FirstCall(2),
    HundredCallHours(3),
    ;

    companion object {
        fun of(code: Int): MilestoneSource? = entries.firstOrNull { it.code == code }
    }
}

/**
 * One milestone of "Our story" (COUPLE_FEATURES.md D3, FR-LD-18, ADR-110). [day] is a calendar day, floating like an
 * all-day countdown. [photo] is a vault item's identifier only (its attachment identifier, which both phones share):
 * the media never leaves the vault, nothing is copied, and each phone shows it only while its own vault holds it
 * (INTIMATE_MEDIA_PROTECTION.md). Personal: never logged or put in notifications.
 */
class Milestone private constructor(
    val title: String,
    val day: LocalDate,
    val note: String?,
    val photo: MessageId?,
    val source: MilestoneSource,
) {
    override fun equals(other: Any?): Boolean = other is Milestone && other.title == title && other.day == day &&
        other.note == note && other.photo == photo && other.source == source

    override fun hashCode(): Int {
        var hash = title.hashCode()
        hash = HASH * hash + day.hashCode()
        hash = HASH * hash + (note?.hashCode() ?: 0)
        hash = HASH * hash + (photo?.hashCode() ?: 0)
        return HASH * hash + source.hashCode()
    }

    override fun toString(): String = "Milestone(redacted)"

    companion object {
        private const val HASH = 31

        /** A checked milestone or the first problem. [title] and [note] are trimmed; a blank note is none. O(t). */
        fun of(
            title: String,
            day: LocalDate,
            note: String? = null,
            photo: MessageId? = null,
            source: MilestoneSource = MilestoneSource.Person,
        ): MilestoneCheck {
            val trimmed = title.trim()
            val trimmedNote = note?.trim()?.takeIf { it.isNotEmpty() }
            val problem = PlanText.problem(trimmed, StoryLimits.MAX_TITLE_CHARS, multiline = false)
                ?: trimmedNote?.let { PlanText.problem(it, StoryLimits.MAX_NOTE_CHARS, multiline = true) }
                ?: if (day.year !in StoryLimits.MIN_YEAR..StoryLimits.MAX_YEAR) DateProblem.TimeRange else null
            return if (problem != null) {
                MilestoneCheck.Invalid(problem)
            } else {
                MilestoneCheck.Valid(Milestone(trimmed, day, trimmedNote, photo, source))
            }
        }
    }
}

sealed interface MilestoneCheck {
    data class Valid(val milestone: Milestone) : MilestoneCheck

    data class Invalid(val problem: DateProblem) : MilestoneCheck
}

/** Bounds of Our story (ENGINEERING_STANDARDS: nothing unbounded; ADR-110 item 6). */
object StoryLimits {
    const val MAX_TITLE_CHARS = 60
    const val MAX_NOTE_CHARS = 280

    /** Present milestones, both phones' together, at which this phone refuses another add. */
    const val MAX_ITEMS = 1_000

    /** Both phones may each add up to [MAX_ITEMS] while apart, so up to twice that is read. */
    const val MAX_SHOWN = MAX_ITEMS * 2

    /** Milestones one page of the timeline shows; more load as the person scrolls. */
    const val PAGE_SIZE = 30

    const val MIN_YEAR = 1900
    const val MAX_YEAR = 2200
}
