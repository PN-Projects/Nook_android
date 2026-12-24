package nook.core.history

import kotlinx.coroutines.test.TestScope
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.RestoreDao
import nook.core.storage.db.RestoreRow
import nook.core.storage.db.SettingEntity
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import java.util.TreeMap

/** The restore DAO in memory, with the same rules as the SQL (RESTORABLE, insert-or-ignore). */
class FakeRestoreDao : RestoreDao {
    val settings = HashMap<String, String>()
    val messages = TreeMap<String, MessageEntity>()

    /** Identifiers kept from an earlier pairing (their epoch is not the current one). */
    val earlierEpoch = HashSet<String>()
    var partner: String? = null
    private var rowids = 0L

    fun put(message: MessageEntity) {
        messages[message.id] = message
    }

    fun restorableRows(): List<MessageEntity> = messages.values.filter(::restorable)

    private fun restorable(m: MessageEntity) = m.id !in earlierEpoch && m.kind == MessageKind.Text && !m.deleted &&
        !m.viewOnce && m.disappearAfterSeconds == null && m.attachmentId == null && m.body != null &&
        (m.direction == Direction.Incoming || m.state == MessageState.Delivered || m.state == MessageState.Read)

    override fun setting(key: String): String? = settings[key]

    override fun putSetting(setting: SettingEntity) {
        settings[setting.key] = setting.value
    }

    override fun deleteSettings(keys: List<String>) {
        keys.forEach(settings::remove)
    }

    override fun verifiedPartner(): String? = partner

    /** When this phone paired; restored items must be older. */
    var pairedAt = Long.MAX_VALUE

    override fun partnerPairedAt(): Long? = partner?.let { pairedAt }

    override fun restorableCount(): Long = messages.values.count(::restorable).toLong()

    override fun restorable(before: String, limit: Int): List<RestoreRow> =
        messages.headMap(before, false).descendingMap().values.asSequence().filter(::restorable).take(limit).map {
            RestoreRow(
                it.id, it.direction, it.state, it.body!!, it.replyTo, it.createdAt, it.readAt, it.edited,
                it.editedAt, it.captureProtected,
            )
        }.toList()

    override fun importMessages(rows: List<MessageEntity>): List<Long> = rows.map { row ->
        if (row.id in messages) {
            -1L
        } else {
            messages[row.id] = row
            ++rowids
        }
    }

    override fun insertMessage(row: MessageEntity) {
        check(row.id !in messages) { "UNIQUE constraint failed" }
        messages[row.id] = row
    }
}

class FakeRestoreStore(val dao: FakeRestoreDao = FakeRestoreDao()) : RestoreStore {
    var locked = false

    override suspend fun <T> transaction(block: (RestoreDao) -> T): Outcome<T> =
        if (locked) failure(ErrorCode.STORAGE_LOCKED) else Outcome.Success(block(dao))
}

/** One phone of a restore: its store and engine. */
class RestorePhone(val name: String, test: TestScope, seed: Long) {
    val store = FakeRestoreStore()
    val dao get() = store.dao
    val clock = SchedulerClock(test.testScheduler)
    val engine = RestoreEngine(store, SeededRandomSource(seed), clock, test.backgroundScope, startDelayMillis = 0)
        .also { it.start() }

    /** The System lines this phone holds, by code. */
    fun lines(): List<String> = dao.messages.values.filter { it.kind == MessageKind.System }.mapNotNull { it.body }
}

/** The chat ratchet between two phones as restore sees it: ordered and reliable within a session. */
class RestoreWire(private val a: RestorePhone, private val b: RestorePhone) {
    private var epochs = 0
    val aborts = mutableListOf<Boolean>()

    /** Messages this returns true for are traced but never delivered (a frame lost in flight). */
    var lose: (String, RestoreMessage) -> Boolean = { _, _ -> false }

    /** Called after each delivered message; may disconnect (an interruption at that point). */
    var after: (String, RestoreMessage) -> Unit = { _, _ -> }
    val trace = mutableListOf<String>()

    /** The phones whose restore asked chat to flush its changes now. */
    val nudges = mutableListOf<String>()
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

    fun inject(to: RestorePhone, payload: ByteArray): Boolean = to.engine.receive(live!!, payload)

    /** Chat tells [at] that restore messages of this session may have been lost. */
    fun resync(at: RestorePhone) = at.engine.resync(live!!)

    private inner class End(
        override val epoch: Int,
        private val from: RestorePhone,
        private val to: RestorePhone,
        override val rank: Int,
    ) : SharedLink {
        override suspend fun send(payload: ByteArray): LinkSend {
            if (live != epoch) return LinkSend.Closed
            val decoded = RestoreCodec.decode(payload)
            val message = (decoded as? Outcome.Success)?.value
            trace += "${from.name}:${message?.let(::describe) ?: "Refused"}"
            if (message != null && lose(from.name, message)) return LinkSend.Sent
            to.engine.receive(epoch, payload)
            message?.let { after(from.name, it) }
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) {
            aborts += security
            disconnect()
        }

        override fun flushNow() {
            nudges += from.name
        }
    }

    private fun describe(message: RestoreMessage): String = when (message) {
        is RestoreMessage.Plan -> "Plan"
        is RestoreMessage.Page -> "Page${message.seq}"
        is RestoreMessage.Ack -> "Ack${message.seq}"
        is RestoreMessage.Done -> "Done"
        RestoreMessage.Cancel -> "Cancel"
    }
}
