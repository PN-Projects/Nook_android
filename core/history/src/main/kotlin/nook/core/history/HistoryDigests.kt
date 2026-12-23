package nook.core.history

import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.DayRange
import nook.core.protocol.history.HistoryCodec
import nook.core.storage.db.Direction
import nook.core.storage.db.HISTORY_MAX_DIRTY
import nook.core.storage.db.HistoryDayEntity

/**
 * The day digests one phone computes (HISTORY_AND_RESTORE.md section 2.3, ADR-071). Whole days are cached in
 * history_day and dropped by the dirty marks the message triggers leave; the first day of the pairing is partial (it
 * starts at the later pairing time of the two phones), so it is always computed fresh.
 *
 * Cost: a range over cached days is O(days); a day not cached costs one primary-key range read of its messages,
 * O(m + log n), once until a message of it changes. Bringing the cache up to date is O(dirty marks).
 * Every call runs on the history actor only, so a refresh never interleaves with a computation.
 */
internal class HistoryDigests(private val store: HistoryStore) {
    /** The partial first day's digest, kept until a write lands anywhere (refresh() then drops it). */
    private var firstDay: Pair<String, Digest>? = null

    /** Drops every cached day a write touched since the last call. False while storage is locked. */
    suspend fun refresh(): Boolean {
        while (true) {
            val more = store.transaction { dao ->
                val prefixes = dao.dirty(DIRTY_BATCH)
                if (prefixes.isNotEmpty()) {
                    val days = prefixes.flatMap(HistoryDays::daysOfPrefix).distinct()
                    if (days.isNotEmpty()) dao.forgetDays(days)
                    dao.clearDirty(prefixes)
                    firstDay = null
                }
                prefixes.size == DIRTY_BATCH
            }
            when (more) {
                is Outcome.Failure -> return false
                is Outcome.Success -> if (!more.value) return true
            }
        }
    }

    /**
     * This phone's digest of days [from] to [to] under [coverage]. Days outside the coverage window are empty here:
     * before the pairing nothing is mirrored, and far in the future no honest message lies (never cached either).
     * Null while storage is locked.
     */
    suspend fun range(from: Int, to: Int, coverage: Coverage): DayRange? {
        val digest = Digest()
        val first = maxOf(from, coverage.firstDay)
        val last = minOf(to, coverage.lastDay)
        if (first <= last) {
            if (first == coverage.firstDay) {
                digest.add(partialFirstDay(coverage) ?: return null)
            }
            val cachedFrom = maxOf(first, coverage.firstDay + 1)
            if (cachedFrom <= last) digest.add(cachedDays(cachedFrom, last) ?: return null)
        }
        return digest.range(from, to)
    }

    /**
     * The covered messages of [day] (partial on the first day), oldest first, at most [limit]; null when locked. A day
     * of more than [limit] comes back incomplete (then it is not compared item by item).
     */
    suspend fun items(day: Int, coverage: Coverage, limit: Int): DayListing? {
        if (day < coverage.firstDay || day > coverage.lastDay) return DayListing(emptyList(), complete = true)
        val from = if (day == coverage.firstDay) coverage.fromText else HistoryDays.floorText(HistoryDays.startOf(day))
        val before = HistoryDays.floorText(HistoryDays.startOf(day + 1))
        val out = ArrayList<CoveredItem>()
        var after = ""
        while (out.size <= limit) {
            val page = store.transaction { it.covered(from, after, before, PAGE) }
            val rows = (page as? Outcome.Success)?.value ?: return null
            for (row in rows) {
                val id = MessageId.parse(row.id) ?: continue
                out += CoveredItem(id, row.direction == Direction.Outgoing, row.deliveredAt)
            }
            if (rows.size < PAGE) break
            after = rows.last().id
        }
        return if (out.size <= limit) DayListing(out, complete = true) else DayListing(emptyList(), complete = false)
    }

    private suspend fun partialFirstDay(coverage: Coverage): Digest? {
        firstDay?.takeIf { it.first == coverage.fromText }?.let { return it.second }
        return computeFirstDay(coverage)?.also { firstDay = coverage.fromText to it }
    }

    private suspend fun computeFirstDay(coverage: Coverage): Digest? {
        val day = coverage.firstDay
        val before = HistoryDays.floorText(HistoryDays.startOf(day + 1))
        // An empty first day is an empty digest; only a locked store is null.
        return scan(coverage.fromText, before, day, day)?.let { it[day] ?: Digest() }
    }

    /** Days [from] to [to] from the cache, computing and storing the ones missing (empty days included). */
    private suspend fun cachedDays(from: Int, to: Int): Digest? {
        val cached = (store.transaction { it.days(from, to) } as? Outcome.Success)?.value ?: return null
        val have = cached.associateBy { it.day }
        val missing = (from..to).filterNot(have::containsKey)
        val total = Digest()
        cached.forEach { total.add(Digest(it.count, it.hash)) }
        if (missing.isEmpty()) return total
        // One ordered pass over the span of the missing days, in pages: O(messages in the span).
        val lo = missing.first()
        val hi = missing.last()
        val fromText = HistoryDays.floorText(HistoryDays.startOf(lo))
        val beforeText = HistoryDays.floorText(HistoryDays.startOf(hi + 1))
        val computed = scan(fromText, beforeText, lo, hi) ?: return null
        val rows = missing.map { day ->
            val digest = computed[day] ?: Digest()
            total.add(digest)
            HistoryDayEntity(day, digest.count, digest.hash)
        }
        // While the dirty marks are saturated a write leaves no mark (it drops the cache instead), so a day read
        // before such a write could be stale: nothing is stored then, and the next check computes it again.
        rows.chunked(STORE_BATCH).forEach { chunk ->
            store.transaction { dao -> if (dao.dirtyBound() < HISTORY_MAX_DIRTY) dao.putDays(chunk) }
        }
        return total
    }

    /** Covered messages with identifiers in [fromText, beforeText), digested per day within [lo, hi]. */
    private suspend fun scan(fromText: String, beforeText: String, lo: Int, hi: Int): Map<Int, Digest>? {
        val days = HashMap<Int, Digest>()
        var after = ""
        while (true) {
            val page = store.transaction { it.covered(fromText, after, beforeText, PAGE) }
            val rows = (page as? Outcome.Success)?.value ?: return null
            for (row in rows) {
                val id = MessageId.parse(row.id) ?: continue
                val day = HistoryDays.dayOf(id.timeMillis)
                if (day in lo..hi) days.getOrPut(day) { Digest() }.add(HistoryDays.itemHash(id))
            }
            if (rows.size < PAGE) return days
            after = rows.last().id
        }
    }

    companion object {
        const val PAGE = 2000
        private const val DIRTY_BATCH = 500
        private const val STORE_BATCH = 500
    }
}

/**
 * Which messages a check covers: identifiers from [fromMillis] (the later pairing time of the two phones) up to the
 * end of [lastDay] (tomorrow, by this phone's clock, so a partner clock a little ahead still counts).
 */
internal class Coverage(val fromMillis: Long, nowMillis: Long) {
    val firstDay: Int = HistoryDays.dayOf(fromMillis)
    val lastDay: Int = maxOf(firstDay, minOf(HistoryDays.dayOf(nowMillis) + 1, HistoryCodec.MAX_DAY))

    fun covers(day: Int): Boolean = day in firstDay..lastDay
    val fromText: String = HistoryDays.floorText(fromMillis)
}

/** A day's covered messages; not [complete] when the day holds more than a check compares item by item. */
internal class DayListing(val items: List<CoveredItem>, val complete: Boolean)

/** One covered message: [mine] when this phone wrote it; [deliveredAt] when the partner acknowledged it (own). */
internal class CoveredItem(val id: MessageId, val mine: Boolean, val deliveredAt: Long? = null)
