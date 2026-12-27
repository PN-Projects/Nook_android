package nook.feature.planner.story

import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.storage.StorageSession
import nook.core.storage.db.SESSION_LOG_CAP
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.EnumMap

/** One call as the session log kept it: start and end, epoch milliseconds. Nothing else is read. */
data class CallSpan(val start: Long, val end: Long)

/**
 * What this phone knows, locally, about the pairing's firsts (ADR-110 item 7): times only, never content. Null when
 * unknown, or when this phone cannot know it exactly (the call log keeps only the latest calls).
 */
class StoryFacts(val firstMessageAt: Long?, val firstCallAt: Long?, val hundredHoursAt: Long?) {
    override fun toString(): String = "StoryFacts(redacted)"

    companion object {
        val NONE = StoryFacts(null, null, null)
    }
}

/** A milestone offered for the person to accept: its source and day. Never added without a tap. */
data class StorySuggestion(val source: MilestoneSource, val day: LocalDate)

/**
 * Suggested milestones (COUPLE_FEATURES.md D3, ADR-110 item 7), computed on this phone from data it already has and
 * offered, never added, until the person accepts. Pure.
 */
object StorySuggestions {
    /** The hours of calls the "hundredth hour" milestone counts. */
    const val HUNDRED_HOURS_MILLIS = 100L * 60 * 60 * 1000

    /** A single logged call counts at most this long (a clock jump must not make one call last for days). */
    const val MAX_CALL_MILLIS = 24L * 60 * 60 * 1000

    /**
     * The suggestions for [facts], skipping sources already in the story ([taken], on either phone) or dismissed on
     * this phone, as days in [zone]. Oldest first. O(1).
     */
    fun offer(
        facts: StoryFacts,
        taken: Set<MilestoneSource>,
        dismissed: Set<MilestoneSource>,
        zone: ZoneId,
    ): List<StorySuggestion> = listOfNotNull(
        facts.firstMessageAt?.let { StorySuggestion(MilestoneSource.FirstMessage, day(it, zone)) },
        facts.firstCallAt?.let { StorySuggestion(MilestoneSource.FirstCall, day(it, zone)) },
        facts.hundredHoursAt?.let { StorySuggestion(MilestoneSource.HundredCallHours, day(it, zone)) },
    ).filter { it.source !in taken && it.source !in dismissed }.sortedBy { it.day }

    /**
     * When the hundredth hour of calls was reached, from [calls] since the pairing, or null when it was not, or when
     * [complete] is false (some calls since the pairing may have been pruned from the log, so the moment is not
     * known exactly and nothing is suggested). Each call counts its length, at most [MAX_CALL_MILLIS]. O(c log c).
     */
    fun hundredthHour(calls: List<CallSpan>, complete: Boolean): Long? {
        if (!complete) return null
        var total = 0L
        for (call in calls.sortedBy { it.start }) {
            val length = (call.end - call.start).coerceIn(0, MAX_CALL_MILLIS)
            if (total + length >= HUNDRED_HOURS_MILLIS) return call.start + (HUNDRED_HOURS_MILLIS - total)
            total += length
        }
        return null
    }

    /** The day [millis] falls on in [zone]. */
    fun day(millis: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
}

/** Where suggestions read their facts; implemented over the encrypted database, faked in tests. */
fun interface StoryFactsSource {
    suspend fun read(): Outcome<StoryFacts>
}

/**
 * [StoryFactsSource] over the encrypted database. Everything is read since the pairing began (the partner row's
 * pairing time), so a former partner's calls and messages are never suggested:
 * - the first message: one index seek (MessageDao.firstMessageSince), protected kinds skipped;
 * - calls: the session log's start and end times only (no path or reason), at most its cap of 200 rows. The log is
 *   complete only while it holds fewer rows than its cap (it is pruned only above it), so the first call and the
 *   hundredth hour are suggested only then.
 */
class RoomStoryFacts(private val session: StorageSession) : StoryFactsSource {
    override suspend fun read(): Outcome<StoryFacts> = withTimeoutOrNull(READ_TIMEOUT_MILLIS) {
        session.withStorage { storage ->
            val database = storage.database
            val since = database.pairingDao().partnerPairedAt() ?: return@withStorage StoryFacts.NONE
            val logged = database.logDao().sessionLogCount()
            val complete = logged < SESSION_LOG_CAP
            val calls = database.logDao().recentSessionLogs(SESSION_LOG_CAP)
                .filter { it.startAt >= since }
                .mapNotNull { row -> row.endAt?.let { CallSpan(row.startAt, it) } }
            StoryFacts(
                firstMessageAt = database.messageDao().firstMessageSince(since),
                firstCallAt = if (complete) calls.minOfOrNull { it.start } else null,
                hundredHoursAt = StorySuggestions.hundredthHour(calls, complete),
            )
        }
    } ?: failure(ErrorCode.STORAGE_IO)

    private companion object {
        const val READ_TIMEOUT_MILLIS = 10_000L
    }
}

/**
 * One milestone identifier per suggestion source for an editing session (ADR-110 item 6): a double tap, or a retry
 * after a timeout that had in fact committed, re-adds the same identifier, which [StoryStore.add] takes as already
 * done, so an accepted suggestion is never added twice. Bounded by the [MilestoneSource] entries; O(1) per call.
 */
class SuggestionIds(private val newId: () -> MessageId) {
    private val ids = EnumMap<MilestoneSource, MessageId>(MilestoneSource::class.java)

    @Synchronized
    fun of(source: MilestoneSource): MessageId = ids.getOrPut(source, newId)
}
