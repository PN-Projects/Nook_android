package nook.core.history

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.protocol.history.DayItem
import nook.core.protocol.history.DayRange
import nook.core.protocol.history.HistoryCodec
import nook.core.protocol.history.HistoryMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.shared.SharedSyncPort
import nook.core.storage.db.Direction
import nook.core.storage.db.HistoryDao
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import java.util.concurrent.atomic.AtomicInteger

/** What feature:chat links history checks through: its own type, so injection tells it from shared sync. */
interface HistorySyncPort : SharedSyncPort

/**
 * History mirror checks (HISTORY_AND_RESTORE.md section 2.3, PROTOCOL.md section 16.1, ADR-071), carried by the chat
 * ratchet. On every session the phone of rank 0 opens a check; the two phones compare digests of day ranges, split the
 * ranges that differ until single days remain, and exchange those days' message identifiers. Each phone then repairs
 * only its own side:
 * - its own covered messages the partner does not hold, in two checks running, go back in the outbox (attachments
 *   under a fresh key, only while their file is here);
 * - its own messages the partner holds but this phone never saw acknowledged become Delivered.
 * A phone never sends the partner's messages back and never undoes a deletion: a tombstone counts as held. A message
 * only one phone holds and only its own writer lost cannot be repaired here: that is what partner-assisted restore is
 * for.
 *
 * Checks are best effort: whatever goes wrong (a bound, a full inbox, a closed chat) stops this session's check
 * quietly and the next session starts over. Only a malformed payload, which an honest partner never sends, ends the
 * chat session.
 *
 * Cost: steady state, one digest of the whole coverage, O(days) over cached days. A repair is O(d log n) per differing
 * day of d messages, at most [HistoryLimits.WINDOW] days in flight. Everything per session is bounded by
 * [HistoryLimits], received and sent.
 */
// The engine is the one place history checks live: its protocol steps belong together.
@Suppress("TooManyFunctions")
class HistoryEngine(
    private val store: HistoryStore,
    /** This phone's pairing time with its verified partner; null while locked, unpaired or not verified. */
    private val since: suspend () -> Long?,
    private val random: SecureRandomSource,
    private val clock: NookClock,
    private val scope: CoroutineScope,
    private val logger: NookLogger? = null,
    private val startDelayMillis: Long = HistoryLimits.START_DELAY_MILLIS,
) : HistorySyncPort {
    private sealed interface Event {
        class Up(val link: SharedLink) : Event

        class Down(val epoch: Int) : Event

        class Inbound(val epoch: Int, val payload: ByteArray, val digest: Boolean) : Event

        class Open(val epoch: Int) : Event
    }

    /** One session's check; actor-confined. */
    private class Check(val link: SharedLink) {
        /** Start sent (rank 0) or received (rank 1): nothing else is accepted before. */
        var started = false

        /** Rank 0: the partner's first Digest arrived, so Start is not sent again. */
        var heard = false
        var coverage: Coverage? = null
        var theirSince = 0L
        var digests = 0
        var pages = 0
        var repairs = 0
        var sentMessages = 0
        var sentBytes = 0L
        var stopped = false
        var opener: Job? = null

        /** Pages of the partner's days being collected: the next page expected and the items so far. */
        val collecting = HashMap<Int, Collecting>()

        /** Days this phone listed this session (asked or answered): never listed twice. */
        val listed = HashSet<Int>()

        /** Days this phone asked about and waits for the partner's pages of. At most [HistoryLimits.WINDOW]. */
        val asked = HashSet<Int>()

        /** Single differing days still to ask about, newest first. */
        val waiting = ArrayDeque<Int>()

        /** Days given up on this session (a page out of order): their later pages are ignored. */
        val dropped = HashSet<Int>()

        /** The text just before the oldest message put back in the outbox, told to chat once the check settles. */
        var rewind: String? = null
    }

    private class Collecting(var next: Int = 0, val items: ArrayList<DayItem> = ArrayList())

    /** Room for every bounded inbound message and a few session events (Up, Down, Open). */
    private val events = Channel<Event>(HistoryLimits.INBOX + HistoryLimits.MAX_DIGESTS + EVENT_SLACK)
    private val pagesPending = AtomicInteger(0)

    /** Digests wait in their own, larger bound: an honest narrowing burst never overflows (protocol re-review N2). */
    private val digestsPending = AtomicInteger(0)
    private val digests = HistoryDigests(store)
    private var check: Check? = null
    private var started = false

    /**
     * Own messages a check found missing on the partner's phone once: they are sent again only when a later check
     * finds them missing too, so a message that crossed a page in flight is never sent twice. Actor-confined, bounded.
     */
    private val suspects = LinkedHashSet<String>()

    @Volatile
    private var alive = true

    /**
     * The session whose check was abandoned (its inbox overflowed, or chat says messages may have been lost): the rest
     * of its history messages are dropped.
     */
    @Volatile
    private var abandoned: Int? = null

    /** Starts the actor. Call once. */
    fun start() {
        check(!started) { "Invariant: started once" }
        started = true
        scope.launch {
            try {
                for (event in events) safely { handle(event) }
            } finally {
                alive = false
            }
        }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // ENGINEERING_STANDARDS 2.10: logged by code only; this session's check stops, the next one starts over.
            logger?.debug(TAG, FAULT)
            check?.stopped = true
        }
    }

    // ---- Port (called by feature:chat) ------------------------------------------------------------------------------

    override fun linkUp(link: SharedLink) {
        if (events.trySend(Event.Up(link)).isFailure && alive) link.abort(security = false)
    }

    override fun linkDown(epoch: Int) {
        // Up, Down and Open are a handful per session; the inbound bound keeps room for them in the channel.
        events.trySend(Event.Down(epoch))
    }

    /**
     * Always true: a history check is best effort, so too many waiting messages stop this session's check (the rest
     * of its messages are dropped) instead of ending the chat session.
     */
    override fun receive(epoch: Int, payload: ByteArray): Boolean {
        if (!alive || abandoned == epoch) return true
        // The type byte only picks the bound; the codec still checks everything.
        val digest = payload.firstOrNull() == HistoryCodec.DIGEST_TYPE
        val pending = if (digest) digestsPending else pagesPending
        val bound = if (digest) HistoryLimits.MAX_DIGESTS else HistoryLimits.INBOX
        val admitted = pending.incrementAndGet() <= bound &&
            events.trySend(Event.Inbound(epoch, payload, digest)).isSuccess
        if (!admitted) {
            pending.decrementAndGet()
            abandoned = epoch
        }
        return true
    }

    /** History messages of this session may have been lost: its check could only stall, so it is abandoned. */
    override fun resync(epoch: Int) {
        abandoned = epoch
    }

    // ---- Actor ------------------------------------------------------------------------------------------------------

    private suspend fun handle(event: Event) {
        when (event) {
            is Event.Up -> {
                check?.opener?.cancel()
                val opened = Check(event.link)
                check = opened
                if (event.link.rank == 0) {
                    opened.opener = scope.launch {
                        delay(startDelayMillis)
                        // Storage may be locked or the partner not yet verified: try again a few times.
                        repeat(HistoryLimits.OPEN_ATTEMPTS) {
                            events.send(Event.Open(event.link.epoch))
                            delay(HistoryLimits.OPEN_RETRY_MILLIS)
                        }
                    }
                }
            }
            is Event.Down -> check?.takeIf { it.link.epoch == event.epoch }?.let {
                it.opener?.cancel()
                check = null
            }
            is Event.Open -> current(event.epoch)?.let { open(it) }
            is Event.Inbound -> {
                (if (event.digest) digestsPending else pagesPending).decrementAndGet()
                current(event.epoch)?.let { onInbound(it, event.payload) }
            }
        }
    }

    private fun current(epoch: Int): Check? =
        check?.takeIf { it.link.epoch == epoch && !it.stopped && abandoned != epoch }

    /**
     * Sends Start, again on later attempts until the partner's first Digest arrives: the partner drops a history
     * message that reaches it before this phone's feature bits do (ADR-071 item 1).
     */
    private suspend fun open(current: Check) {
        if (current.heard) return
        val mine = since() ?: return
        if (send(current, HistoryMessage.Start(mine))) current.started = true
    }

    private suspend fun onInbound(current: Check, payload: ByteArray) {
        val message = when (val decoded = HistoryCodec.decode(payload)) {
            is Outcome.Failure -> {
                // Authenticated by the ratchet, yet not a history message: only a broken or hostile peer sends it.
                current.stopped = true
                current.link.abort(security = true)
                return
            }
            is Outcome.Success -> decoded.value
        }
        val mine = since() ?: return
        // A Start sent again while this phone's Digest was on its way: already answered.
        if (message is HistoryMessage.Start && current.started && current.link.rank == 1) return
        if (message is HistoryMessage.Digest && current.link.rank == 0 && !current.heard) {
            current.heard = true
            current.opener?.cancel()
        }
        val coverage = coverageOf(current, mine, message) ?: return stop(current)
        when (message) {
            is HistoryMessage.Start -> onStart(current, mine, coverage)
            is HistoryMessage.Digest -> onDigest(current, mine, message, coverage)
            is HistoryMessage.DayItems -> onDayItems(current, mine, message, coverage)
        }
    }

    /**
     * The check's coverage, fixed by its first message. Null for a message out of turn: a Start anywhere but first on
     * rank 1, anything before the check started, or a pairing time that changed within the session.
     */
    private fun coverageOf(current: Check, mine: Long, message: HistoryMessage): Coverage? {
        val theirs = when (message) {
            is HistoryMessage.Start -> message.since
            is HistoryMessage.Digest -> message.since
            is HistoryMessage.DayItems -> message.since
        }
        if (message is HistoryMessage.Start) {
            if (current.started || current.link.rank != 1) return null
            current.started = true
        } else if (!current.started) {
            return null
        }
        val known = current.coverage
        if (known != null) return known.takeIf { current.theirSince == theirs }
        current.theirSince = theirs
        return Coverage(maxOf(mine, theirs), clock.nowEpochMillis()).also { current.coverage = it }
    }

    /** The opener's pairing time: answer with this phone's digest of the whole coverage. */
    private suspend fun onStart(current: Check, mine: Long, coverage: Coverage) {
        if (!digests.refresh()) return
        val whole = digests.range(coverage.firstDay, coverage.lastDay, coverage) ?: return
        send(current, HistoryMessage.Digest(mine, listOf(whole)))
    }

    /**
     * The partner's digests: equal ranges end there, differing ones are split or, at a single day, queued to be
     * listed. Newest first, so a bound reached cuts off the oldest days.
     */
    private suspend fun onDigest(current: Check, mine: Long, message: HistoryMessage.Digest, coverage: Coverage) {
        if (++current.digests > HistoryLimits.MAX_DIGESTS) return stop(current)
        if (!digests.refresh()) return
        val split = ArrayList<DayRange>()
        for (theirs in message.ranges.asReversed()) {
            // Wholly outside what this phone mirrors: nothing here could repair it.
            if (theirs.to < coverage.firstDay || theirs.from > coverage.lastDay) continue
            val ours = digests.range(theirs.from, theirs.to, coverage) ?: return
            when {
                ours.sameDigest(theirs) -> Unit
                theirs.from == theirs.to -> queue(current, theirs.from)
                else -> for ((from, to) in parts(theirs.from, theirs.to).asReversed()) {
                    split += digests.range(from, to, coverage) ?: return
                }
            }
        }
        for (chunk in split.chunked(HistoryCodec.MAX_RANGES)) {
            if (!send(current, HistoryMessage.Digest(mine, chunk.sortedBy { it.from }))) return
        }
        askNext(current, mine, coverage)
    }

    private fun queue(current: Check, day: Int) {
        if (day in current.listed || day in current.waiting) return
        if (current.waiting.size < HistoryLimits.MAX_WAITING) current.waiting.addLast(day)
    }

    /**
     * Lists the next waiting days, while fewer than [HistoryLimits.WINDOW] wait for the partner's pages. A day too
     * large to compare is skipped. Once nothing waits, the outbox is told where to read again (one rewind per check).
     */
    private suspend fun askNext(current: Check, mine: Long, coverage: Coverage) {
        while (!current.stopped && current.asked.size < HistoryLimits.WINDOW) {
            val day = current.waiting.removeFirstOrNull() ?: break
            if (current.listed.add(day)) {
                when (sendDay(current, mine, day, coverage, answer = true)) {
                    Listed.Sent -> current.asked += day
                    Listed.Skipped -> Unit
                    Listed.Failed -> return
                }
            }
        }
        if (current.asked.isEmpty() && current.waiting.isEmpty() && current.collecting.isEmpty()) tellOutbox(current)
    }

    /** Own messages were put back: chat reads its outbox again from the oldest of them. Once per settled check. */
    private fun tellOutbox(current: Check) {
        val after = current.rewind ?: return
        current.rewind = null
        current.link.outboxChanged(after)
    }

    /** A page of the partner's day; once the last page is in, the day is compared and repaired. */
    private suspend fun onDayItems(
        current: Check,
        mine: Long,
        message: HistoryMessage.DayItems,
        coverage: Coverage,
    ) {
        if (++current.pages > HistoryLimits.MAX_PAGES) return stop(current)
        val day = message.day
        if (day in current.dropped) return
        // Pages this phone never asked for, or a day it already answered: a broken or hostile partner.
        val expected = if (message.answer) day !in current.listed || day in current.asked else day in current.asked
        if (!expected) return stop(current)
        if (day !in current.collecting && current.collecting.size >= HistoryLimits.WINDOW * 2) return stop(current)
        val collecting = current.collecting.getOrPut(day) { Collecting() }
        if (message.page != collecting.next) return dropDay(current, mine, message, coverage)
        collecting.next++
        collecting.items += message.items
        if (message.last) finishDay(current, mine, message, collecting, coverage)
    }

    /** Out of order: this day waits for the next session. The partner's slot is freed by a "not compared". */
    private suspend fun dropDay(current: Check, mine: Long, message: HistoryMessage.DayItems, coverage: Coverage) {
        val day = message.day
        current.collecting.remove(day)
        current.dropped += day
        if (!current.asked.remove(day) && message.answer) {
            current.listed += day
            val skip = HistoryMessage.DayItems(mine, day, 0, true, false, emptyList(), notCovered = true)
            if (!send(current, skip)) return
        }
        askNext(current, mine, coverage)
    }

    /** The last page is in: the partner is answered if it asked, then the day is compared and repaired. */
    private suspend fun finishDay(
        current: Check,
        mine: Long,
        message: HistoryMessage.DayItems,
        collecting: Collecting,
        coverage: Coverage,
    ) {
        val day = message.day
        current.collecting.remove(day)
        val answerThem = message.answer && day !in current.asked
        current.asked -= day
        if (answerThem) {
            current.listed += day
            if (sendDay(current, mine, day, coverage, answer = false) == Listed.Failed) return
        }
        if (!message.notCovered && coverage.covers(day)) repairDay(current, day, collecting.items, coverage)
        askNext(current, mine, coverage)
    }

    private suspend fun repairDay(current: Check, day: Int, theirs: List<DayItem>, coverage: Coverage) {
        val listing = digests.items(day, coverage, HistoryLimits.MAX_DAY_ITEMS) ?: return
        if (!listing.complete) return
        val ours = listing.items
        val inDay = theirs.filter { item ->
            HistoryDays.dayOf(item.id.timeMillis) == day && item.id.timeMillis >= coverage.fromMillis
        }
        val theirIds = inDay.mapTo(HashSet()) { it.id }
        val ourIds = ours.mapTo(HashSet()) { it.id }
        // Too fresh to judge: a message, or its acknowledgement, may be crossing the link while the pages were made.
        val settled = clock.nowEpochMillis() - HistoryLimits.GRACE_MILLIS
        val missing = ArrayList<String>()
        for (item in ours) {
            if (!item.mine) continue
            val id = item.id.text
            when {
                item.id in theirIds -> suspects.remove(id)
                maxOf(item.id.timeMillis, item.deliveredAt ?: 0) >= settled -> Unit
                // Missing in two checks running: sent again. Missing the first time: remembered.
                suspects.remove(id) -> missing += id
                else -> suspect(id)
            }
        }
        // The partner lists as written by this phone what this phone does not count as delivered.
        val claimed = inDay.filter { !it.mine && it.id !in ourIds }.map { it.id.text }
        val budget = HistoryLimits.MAX_REPAIRS - current.repairs
        if (budget <= 0) return stop(current)
        val requeue = missing.take(budget)
        val held = claimed.take(budget - requeue.size)
        val repaired = repair(requeue, held) ?: return
        current.repairs += requeue.size + held.size
        repaired.firstRequeued?.let { first ->
            val after = HistoryDays.justBefore(first)
            current.rewind = current.rewind?.let { minOf(it, after) } ?: after
        }
    }

    private fun suspect(id: String) {
        if (suspects.size >= HistoryLimits.MAX_SUSPECTS) suspects.remove(suspects.first())
        suspects += id
    }

    private class Repaired(val firstRequeued: String?)

    /** One transaction: re-offers, re-queues and marks held. Null while locked. */
    private suspend fun repair(missing: List<String>, claimed: List<String>): Repaired? {
        if (missing.isEmpty() && claimed.isEmpty()) return Repaired(null)
        val now = clock.nowEpochMillis()
        val result = store.transaction { dao ->
            claimed.ifNotEmpty { dao.markHeld(it, now) }
            Repaired(requeue(dao, missing, now))
        }
        return (result as? Outcome.Success)?.value
    }

    /**
     * Own messages to send again; an attachment goes under a fresh transfer key, only while its file is still here.
     * The messages are put back first (the SQL checks the covered rule again), and only those get a new key, so no
     * key is ever minted for a message that is not sent. Returns the oldest one put back, if any.
     */
    private fun requeue(dao: HistoryDao, ids: List<String>, now: Long): String? {
        if (ids.isEmpty()) return null
        val rows = dao.messages(ids).filter {
            it.direction == Direction.Outgoing && !it.deleted && it.kind != MessageKind.System
        }
        val attachments = rows.mapNotNull { it.attachmentId }.ifNotEmpty(dao::sentAttachments).orEmpty()
            .associateBy { it.id }
        val ready = rows.filter { row ->
            val attachmentId = row.attachmentId ?: return@filter true
            attachments[attachmentId]?.vaultFileName != null
        }
        // Only rows moved back to Queued here get a new key: one already queued keeps the key it was offered under.
        val moving = ready.filter { it.state != MessageState.Queued }.map { it.id }
        if (moving.isEmpty() || dao.requeue(moving, now) == 0) return null
        val queued = dao.messages(moving).filter { it.state == MessageState.Queued }
        queued.forEach { row -> row.attachmentId?.let { dao.reoffer(it, random.nextBytes(TRANSFER_KEY_SIZE)) } }
        return queued.minOfOrNull { it.id }
    }

    private enum class Listed { Sent, Skipped, Failed }

    /**
     * This phone's covered messages of [day], in pages. A day it does not cover, or one too large to compare
     * (ADR-071), is not asked about (Skipped); as an answer, it is one empty "not compared" page, so the asker's slot
     * is freed and nothing is repaired from it.
     */
    private suspend fun sendDay(current: Check, mine: Long, day: Int, coverage: Coverage, answer: Boolean): Listed {
        val listing = if (coverage.covers(day)) {
            digests.items(day, coverage, HistoryLimits.MAX_DAY_ITEMS) ?: return Listed.Failed.also { stop(current) }
        } else {
            null
        }
        if (listing == null || !listing.complete) {
            if (answer) return Listed.Skipped
            val skip = HistoryMessage.DayItems(mine, day, 0, true, false, emptyList(), notCovered = true)
            return if (send(current, skip)) Listed.Sent else Listed.Failed
        }
        val pages = listing.items.map { DayItem(it.id, it.mine) }.chunked(HistoryCodec.MAX_PAGE_ITEMS)
            .ifEmpty { listOf(emptyList()) }
        pages.forEachIndexed { index, page ->
            val last = index == pages.lastIndex
            if (!send(current, HistoryMessage.DayItems(mine, day, index, last, answer, page))) return Listed.Failed
        }
        return Listed.Sent
    }

    /**
     * Sends one message within this session's sending budget; a busy chat is waited out a few times, a closed one ends
     * the check.
     */
    private suspend fun send(current: Check, message: HistoryMessage): Boolean {
        if (current.stopped) return false
        val payload = HistoryCodec.encode(message)
        if (++current.sentMessages > HistoryLimits.MAX_SENT ||
            current.sentBytes + payload.size > HistoryLimits.MAX_SENT_BYTES
        ) {
            stop(current)
            return false
        }
        current.sentBytes += payload.size
        repeat(HistoryLimits.SEND_ATTEMPTS) { attempt ->
            when (current.link.send(payload)) {
                LinkSend.Sent -> return true
                LinkSend.Closed -> return false.also { stop(current) }
                LinkSend.Busy -> delay(HistoryLimits.BUSY_WAIT_MILLIS * (attempt + 1))
            }
            if (current.stopped) return false
        }
        stop(current)
        return false
    }

    private fun stop(current: Check) {
        // A bound of this phone's, or a partner out of turn: the check ends quietly; the next session starts over.
        // What was already put back still goes now.
        current.stopped = true
        tellOutbox(current)
    }

    /** Splits [from, to] into at most [HistoryLimits.SPLIT] contiguous parts of nearly equal length. */
    private fun parts(from: Int, to: Int): List<Pair<Int, Int>> {
        val days = to - from + 1
        val count = minOf(HistoryLimits.SPLIT, days)
        return (0 until count).map { i ->
            val start = from + (days.toLong() * i / count).toInt()
            val end = from + (days.toLong() * (i + 1) / count).toInt() - 1
            start to end
        }
    }

    private companion object {
        /** TransferChunks.KEY_SIZE: a fresh XChaCha20-Poly1305 key for an attachment offered again. */
        const val TRANSFER_KEY_SIZE = 32

        /** Up, Down and Open events beyond the inbound bounds: a handful per session. */
        const val EVENT_SLACK = 32

        val TAG = LogTag.of("History")
        val FAULT = LogEvent.of("history.fault")
    }
}

/** Room's IN () with no element is a syntax error, so an empty list never reaches a query. */
private inline fun <T, R> List<T>.ifNotEmpty(block: (List<T>) -> R): R? = if (isEmpty()) null else block(this)

/** Every bound of a history check (ADR-071). */
object HistoryLimits {
    /** Waiting history messages; past it this session's check stops and the rest are dropped. */
    const val INBOX = 64

    /** The opener waits this long after a session starts, so chat's own outbox goes first. */
    const val START_DELAY_MILLIS = 10_000L

    /** While storage is locked or the partner unverified, the opener tries again this often, this many times. */
    const val OPEN_RETRY_MILLIS = 60_000L
    const val OPEN_ATTEMPTS = 10

    /** Digest messages, day pages and repairs received per session. */
    const val MAX_DIGESTS = 256
    const val MAX_PAGES = 1024
    const val MAX_REPAIRS = 2000

    /** Messages and bytes sent per session: 16 MiB at most. */
    const val MAX_SENT = 2048
    const val MAX_SENT_BYTES = 16L * 1024 * 1024

    /** Days this phone waits for the partner's pages of at once, and differing days it queues per session. */
    const val WINDOW = 2
    const val MAX_WAITING = 512

    /** Own messages remembered as missing once (two checks running send them again). */
    const val MAX_SUSPECTS = 2000

    /** A day of more messages is not compared item by item (HistoryCodec.MAX_PAGES full pages). */
    const val MAX_DAY_ITEMS = HistoryCodec.MAX_PAGES * HistoryCodec.MAX_PAGE_ITEMS

    /** A differing range is split into this many parts: about four rounds from ten years down to one day. */
    const val SPLIT = 16

    /** Messages younger than this, or acknowledged more recently, are never sent again: they may be crossing. */
    const val GRACE_MILLIS = 120_000L

    const val SEND_ATTEMPTS = 5
    const val BUSY_WAIT_MILLIS = 500L
}
