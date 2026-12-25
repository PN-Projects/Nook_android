package nook.feature.play.daily

import nook.core.games.DeckFormat
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId

/**
 * What "a day" means for the daily question (ADR-095 item 3).
 *
 * - A day is a calendar date (proleptic Gregorian), carried as its epoch day number (1970-01-01 is 0).
 * - The day a phone calls *today* is the date of its wall clock in its current time zone, read afresh at every
 *   evaluation, so travelling moves "today" with the phone.
 * - The question of a date depends only on the pairing and the date ([DailyDeck.questionFor]), never on a zone, so
 *   both phones show the same question for the same date.
 * - A person may answer the date that is today or yesterday on their phone ([answerable]). Partners' local dates
 *   differ by at most one most of the time, and by two for two hours a day between the extremes (UTC+14 and UTC-12
 *   are 26 hours apart). This one-day grace gives every date a window of at least 22 hours in which both can answer
 *   it, and a late-night answer after midnight still counts.
 * - Answers are kept for [KEEP_DAYS] days before today. Then each phone removes its own; a partner's older ones are
 *   only hidden, so a phone with a wrong clock never deletes the other's live answers (ADR-095 item 5).
 */
object DailyCalendar {
    /** 2020-01-01: no answer is dated earlier. */
    const val FIRST_DAY = 18_262

    /** 2200-01-01: no answer is dated later. */
    const val LAST_DAY = 84_006

    /** Days of history kept before today. */
    const val KEEP_DAYS = 60

    /** A partner's date may be up to two ahead of this phone's (UTC+14 against UTC-12). */
    const val AHEAD_DAYS = 2

    fun inRange(day: Int): Boolean = day in FIRST_DAY..LAST_DAY

    /** This phone's date at [epochMillis] in [zone], or null when the wall clock is outside the supported range. */
    fun today(epochMillis: Long, zone: ZoneId): Int? = try {
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate().toEpochDay()
            .takeIf { it in FIRST_DAY..LAST_DAY }?.toInt()
    } catch (_: DateTimeException) {
        null
    }

    /** True when this phone may answer [day] while its date is [today]. */
    fun answerable(day: Int, today: Int): Boolean = day == today || day == today - 1

    /** True while [day] is still kept (history) or may legitimately come from a partner a date ahead. */
    fun kept(day: Int, today: Int): Boolean = day >= today - KEEP_DAYS && day <= today + AHEAD_DAYS

    /** True when [day] is old enough for its author's phone to remove it (and for any phone to hide it). */
    fun expired(day: Int, today: Int): Boolean = day < today - KEEP_DAYS
}

/** The outcome of checking an answer as typed. */
sealed interface AnswerCheck {
    /** [text] is the trimmed answer that will be committed. */
    data class Valid(val text: String) : AnswerCheck {
        override fun toString(): String = "Valid(redacted)"
    }

    data object Empty : AnswerCheck

    data object TooLong : AnswerCheck

    data object Characters : AnswerCheck
}

/**
 * Rules for an answer (ADR-095 item 6): trimmed, 1 to [MAX_CHARS] characters (code points) and at most [MAX_LINES]
 * lines; line breaks are allowed, other control characters, direction overrides and isolates, line and paragraph
 * separators and lone surrogates are not. Received reveals must obey the same rules or they are not shown. O(n).
 */
object DailyAnswer {
    const val MAX_CHARS = 280
    const val MAX_BYTES = MAX_CHARS * 4
    const val MAX_LINES = 10
    private const val NEWLINE = '\n'.code

    fun check(input: String): AnswerCheck {
        val text = input.trim()
        return when {
            text.isEmpty() -> AnswerCheck.Empty
            !characters(text) -> AnswerCheck.Characters
            text.codePointCount(0, text.length) > MAX_CHARS -> AnswerCheck.TooLong
            text.count { it == '\n' } >= MAX_LINES -> AnswerCheck.TooLong
            else -> AnswerCheck.Valid(text)
        }
    }

    /** True when [text] is exactly an answer [check] accepts unchanged (what a received reveal must be). */
    fun isCanonical(text: String): Boolean = (check(text) as? AnswerCheck.Valid)?.text == text

    private fun characters(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                Character.isHighSurrogate(c) -> {
                    if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return false
                    i++
                }
                Character.isLowSurrogate(c) -> return false
                c.code != NEWLINE && DeckFormat.forbidden(c.code) -> return false
            }
            i++
        }
        return true
    }
}
