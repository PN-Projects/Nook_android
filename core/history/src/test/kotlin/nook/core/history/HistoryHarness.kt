package nook.core.history

import kotlinx.coroutines.test.TestScope
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.HistoryCodec
import nook.core.protocol.history.HistoryMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.storage.db.Direction
import nook.core.storage.db.HistoryAttachmentRow
import nook.core.storage.db.HistoryDao
import nook.core.storage.db.HistoryDayEntity
import nook.core.storage.db.HistoryIdRow
import nook.core.storage.db.HistoryMessageRow
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import java.util.TreeMap

/** One message as the history queries see it. */
data class FakeMessage(
    val id: String,
    val direction: Direction,
    val state: MessageState,
    val kind: MessageKind = MessageKind.Text,
    val deleted: Boolean = false,
    val viewOnce: Boolean = false,
    val disappearAfterSeconds: Int? = null,
    val attachmentId: String? = null,
    val deliveredAt: Long? = null,
    /** The pairing epoch the insert trigger stamps; [FakeHistoryDao.epoch] unless set. */
    val epoch: Long? = null,
)

/** One attachment row (source Sent unless [received]); a sticker's [vaultFileName] is the library's file. */
data class FakeAttachment(
    val id: String,
    val kind: MessageKind,
    val vaultFileName: String?,
    val received: Boolean = false,
    val pending: Boolean = false,
    val key: ByteArray? = null,
)

/**
 * The history queries over memory, with the message triggers emulated: every write marks its identifier's prefix
 * dirty, as the SQLite triggers do (MigrationTest checks the real ones).
 */
class FakeHistoryDao : HistoryDao {
    val messages = TreeMap<String, FakeMessage>()
    val attachments = HashMap<String, FakeAttachment>()
    val dayRows = TreeMap<Int, HistoryDayEntity>()
    val dirtyPrefixes = sortedSetOf<String>()
    var coveredReads = 0

    /** The current pairing epoch, as the setting table holds it. */
    var epoch = 0L

    fun put(message: FakeMessage) {
        messages[message.id] = message.copy(epoch = message.epoch ?: epoch)
        dirtyPrefixes += message.id.take(HistoryDays.PREFIX_LENGTH)
    }

    fun remove(id: String) {
        messages.remove(id)
        dirtyPrefixes += id.take(HistoryDays.PREFIX_LENGTH)
    }

    private fun update(id: String, change: (FakeMessage) -> FakeMessage) {
        val before = messages[id] ?: return
        val after = change(before)
        messages[id] = after
        val covering = before.state != after.state || before.epoch != after.epoch
        if (covering) dirtyPrefixes += id.take(HistoryDays.PREFIX_LENGTH)
    }

    /** HistoryEntities' COVERED: deleted messages stay covered (a tombstone is held). */
    private fun covered(message: FakeMessage) = message.epoch == epoch && message.kind != MessageKind.System &&
        !message.viewOnce && message.disappearAfterSeconds == null &&
        (message.direction == Direction.Incoming || message.state in setOf(MessageState.Delivered, MessageState.Read))

    override fun dirty(limit: Int): List<String> = dirtyPrefixes.take(limit)

    override fun clearDirty(prefixes: List<String>) {
        dirtyPrefixes.removeAll(prefixes.toSet())
    }

    override fun forgetDays(days: List<Int>) {
        days.forEach(dayRows::remove)
    }

    override fun days(from: Int, to: Int): List<HistoryDayEntity> = dayRows.subMap(from, true, to, true).values.toList()

    override fun putDays(rows: List<HistoryDayEntity>) {
        rows.forEach { dayRows[it.day] = it }
    }

    override fun covered(from: String, after: String, before: String, limit: Int): List<HistoryIdRow> {
        coveredReads++
        return messages.subMap(maxOf(from, after), true, before, false).values.asSequence()
            .filter { it.id >= from && it.id > after && covered(it) }
            .take(limit)
            .map { HistoryIdRow(it.id, it.direction, it.deliveredAt) }
            .toList()
    }

    override fun messages(ids: List<String>): List<HistoryMessageRow> = ids.mapNotNull(messages::get).map {
        HistoryMessageRow(it.id, it.direction, it.kind, it.state, it.deleted, it.attachmentId)
    }

    override fun sentAttachments(ids: List<String>): List<HistoryAttachmentRow> =
        ids.mapNotNull(attachments::get).filterNot { it.received }.map {
            HistoryAttachmentRow(it.id, it.kind, it.vaultFileName)
        }

    override fun requeue(ids: List<String>, now: Long): Int = ids.count { id ->
        val message = messages[id]?.takeIf { it.direction == Direction.Outgoing && !it.deleted && covered(it) }
            ?: return@count false
        update(id) { message.copy(state = MessageState.Queued, deliveredAt = null) }
        true
    }

    override fun dirtyBound(): Int = dirtyPrefixes.size

    override fun reoffer(id: String, key: ByteArray): Int {
        val queued = messages.values.any { it.attachmentId == id && it.state == MessageState.Queued && !it.deleted }
        val attachment = attachments[id]?.takeIf { !it.received && queued } ?: return 0
        attachments[id] = attachment.copy(pending = true, key = key.copyOf())
        return 1
    }

    override fun markHeld(ids: List<String>, now: Long): Int = ids.count { id ->
        val waiting = setOf(MessageState.Queued, MessageState.Sending, MessageState.Sent)
        val message = messages[id]?.takeIf {
            it.direction == Direction.Outgoing && it.state in waiting && it.epoch == epoch &&
                it.kind != MessageKind.System && !it.viewOnce && it.disappearAfterSeconds == null
        } ?: return@count false
        update(id) { message.copy(state = MessageState.Delivered, deliveredAt = now) }
        true
    }
}

class FakeHistoryStore(val dao: FakeHistoryDao = FakeHistoryDao()) : HistoryStore {
    var locked = false

    override suspend fun <T> transaction(block: (HistoryDao) -> T): Outcome<T> =
        if (locked) failure(ErrorCode.STORAGE_LOCKED) else Outcome.Success(block(dao))
}

/** One phone: its messages, its engine and its pairing time. */
class HistoryPhone(val name: String, val rank: Int, test: TestScope, var since: Long?, seed: Long) {
    val store = FakeHistoryStore()
    val dao get() = store.dao
    val clock = SchedulerClock(test.testScheduler)
    val engine = HistoryEngine(
        store,
        { since },
        SeededRandomSource(seed),
        clock,
        test.backgroundScope,
        startDelayMillis = 0,
    ).also { it.start() }
}

/** The chat ratchet between two phones as history checks see it: ordered and reliable within a session. */
class HistoryWire(private val a: HistoryPhone, private val b: HistoryPhone) {
    private var epochs = 0
    val sent = intArrayOf(0, 0)
    val aborts = mutableListOf<Boolean>()
    val outboxChanges = intArrayOf(0, 0)
    val rewinds = mutableListOf<String>()

    /** Messages this returns true for are counted and traced but never delivered (a frame lost in flight). */
    var lose: (String, HistoryMessage) -> Boolean = { _, _ -> false }
    val trace = mutableListOf<String>()
    private var live: Int? = null

    fun connect() {
        val epoch = ++epochs
        live = epoch
        a.engine.linkUp(End(epoch, a, b, 0))
        b.engine.linkUp(End(epoch, b, a, 1))
    }

    fun disconnect() {
        val epoch = live ?: return
        live = null
        a.engine.linkDown(epoch)
        b.engine.linkDown(epoch)
    }

    /** Sends a raw payload from [from]'s side, as a hostile or broken partner would. */
    fun inject(to: HistoryPhone, payload: ByteArray): Boolean = to.engine.receive(live!!, payload)

    /** Chat says this session's port messages may have been lost. */
    fun resync(at: HistoryPhone) = at.engine.resync(live!!)

    private inner class End(
        override val epoch: Int,
        private val from: HistoryPhone,
        private val to: HistoryPhone,
        private val direction: Int,
    ) : SharedLink {
        override val rank: Int get() = from.rank

        override suspend fun send(payload: ByteArray): LinkSend {
            if (live != epoch) return LinkSend.Closed
            sent[direction]++
            val decoded = HistoryCodec.decode(payload)
            when (decoded) {
                is Outcome.Success -> trace += "${from.name}:${describe(decoded.value)}"
                is Outcome.Failure -> trace += "${from.name}:Refused(${decoded.error.code})"
            }
            if (decoded is Outcome.Success && lose(from.name, decoded.value)) return LinkSend.Sent
            if (!to.engine.receive(epoch, payload)) aborts += false
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) {
            aborts += security
            disconnect()
        }

        override fun outboxChanged(after: String) {
            outboxChanges[direction]++
            rewinds += after
        }
    }

    private fun describe(message: HistoryMessage): String = when (message) {
        is HistoryMessage.Start -> "Start"
        is HistoryMessage.Digest -> "Digest${message.ranges.size}"
        is HistoryMessage.DayItems ->
            if (message.notCovered) "Day-" else "Day${if (message.answer) "?" else ""}${message.items.size}"
    }
}

/** Identifiers at a given time, with a counter in the random part so they are distinct and readable in tests. */
class Ids {
    private var next = 0

    fun at(millis: Long): String {
        val random = ByteArray(10)
        val n = next++
        random[8] = (n shr 8).toByte()
        random[9] = n.toByte()
        return MessageId.of(millis, random).text
    }
}
