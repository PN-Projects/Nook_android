package nook.feature.play.daily

import nook.core.common.result.Outcome
import nook.core.games.CommitReveal
import nook.core.protocol.chat.MessageId
import nook.core.protocol.text.StrictUtf8
import nook.core.storage.StorageSession
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.SharedSettingKeys
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.util.Base64

/**
 * What this phone alone knows about one day it answered (ADR-095 item 4), never shared as such:
 * - [item]: the identifier of this phone's answer register;
 * - [nonce] and [answer]: the opening of its commitment, the secret half of commit-reveal;
 * - [partnerItem] and [partnerCommitment]: the partner's commitment as first seen, pinned before this phone reveals,
 *   so a partner who later changes their answer is caught ("Could not verify");
 * - [opened]: the person tapped to reveal the answers on this phone;
 * - [landed]: the register was written to the collection (or seen there) at least once. A landed register that later
 *   goes missing was removed on purpose and is never written again (ADR-095 item 5), so the two phones can never
 *   undo each other's writes in a loop.
 */
class DailyRecord(
    val day: Int,
    val question: Int,
    val item: MessageId,
    nonce: ByteArray,
    val answer: String,
    val partnerItem: MessageId? = null,
    partnerCommitment: ByteArray? = null,
    val opened: Boolean = false,
    val landed: Boolean = false,
) {
    val nonce: ByteArray = nonce.copyOf()
    val partnerCommitment: ByteArray? = partnerCommitment?.copyOf()

    val pinned: Boolean get() = partnerItem != null && partnerCommitment != null

    fun pin(item: MessageId, commitment: ByteArray): DailyRecord =
        DailyRecord(day, question, this.item, nonce, answer, item, commitment, opened, landed)

    fun open(): DailyRecord =
        DailyRecord(day, question, item, nonce, answer, partnerItem, partnerCommitment, true, landed)

    fun land(): DailyRecord =
        DailyRecord(day, question, item, nonce, answer, partnerItem, partnerCommitment, opened, true)

    override fun toString(): String = "DailyRecord(redacted)"
}

/** Where [DailyRecord]s are kept. STORAGE_LOCKED while storage is locked. */
interface DailyLocalStore {
    suspend fun load(): Outcome<List<DailyRecord>>

    suspend fun save(records: List<DailyRecord>): Outcome<Unit>
}

/**
 * One row of the encrypted settings table (SQLCipher, like every chat message), pairing-scoped
 * ([SharedSettingKeys.DAILY_RECORDS]): an unpairing deletes it. One primary-key read to load, one upsert to save.
 */
class RoomDailyLocalStore(private val session: StorageSession) : DailyLocalStore {
    override suspend fun load(): Outcome<List<DailyRecord>> = session.withStorage { storage ->
        DailyRecordCodec.decode(storage.database.settingDao().get(SharedSettingKeys.DAILY_RECORDS))
    }

    override suspend fun save(records: List<DailyRecord>): Outcome<Unit> = session.withStorage { storage ->
        val row = SettingEntity(SharedSettingKeys.DAILY_RECORDS, DailyRecordCodec.encode(records))
        storage.database.settingDao().put(row)
    }
}

/**
 * The records row: base64 of version 1, a count (u8, at most [MAX_RECORDS]), then per record day (i32), question
 * (u16), item (16), nonce (32), answer length (u16) and strict UTF-8 answer, flags (u8: bit 0 pinned, bit 1 opened,
 * bit 2 landed),
 * and when pinned the partner's item (16) and commitment (32). [decode] is total: a missing or broken row gives no
 * records (the days then show as answered elsewhere, never wrongly). O(n) in the row length.
 */
object DailyRecordCodec {
    const val MAX_RECORDS = DailyCalendar.KEEP_DAYS + 4
    private const val VERSION = 1
    private const val FLAG_PINNED = 1
    private const val FLAG_OPENED = 2
    private const val FLAG_LANDED = 4
    private const val FLAGS = FLAG_PINNED or FLAG_OPENED or FLAG_LANDED
    private const val U8 = 0xFF
    private const val U16 = 0xFFFF
    private const val FIXED = Int.SIZE_BYTES + Short.SIZE_BYTES + MessageId.SIZE + CommitReveal.NONCE_SIZE +
        Short.SIZE_BYTES + 1
    private const val PIN = MessageId.SIZE + CommitReveal.SIZE

    fun encode(records: List<DailyRecord>): String {
        val kept = records.sortedByDescending { it.day }.take(MAX_RECORDS)
        val answers = kept.map { requireNotNull(StrictUtf8.encode(it.answer)) }
        val size = 2 + kept.indices.sumOf { FIXED + answers[it].size + if (kept[it].pinned) PIN else 0 }
        val buffer = ByteBuffer.allocate(size)
        buffer.put(VERSION.toByte())
        buffer.put(kept.size.toByte())
        kept.forEachIndexed { i, record ->
            buffer.putInt(record.day)
            buffer.putShort(record.question.toShort())
            buffer.put(record.item.bytes)
            buffer.put(record.nonce)
            buffer.putShort(answers[i].size.toShort())
            buffer.put(answers[i])
            val flags = (if (record.pinned) FLAG_PINNED else 0) or (if (record.opened) FLAG_OPENED else 0) or
                (if (record.landed) FLAG_LANDED else 0)
            buffer.put(flags.toByte())
            if (record.pinned) {
                buffer.put(requireNotNull(record.partnerItem).bytes)
                buffer.put(requireNotNull(record.partnerCommitment))
            }
        }
        return Base64.getEncoder().encodeToString(buffer.array())
    }

    fun decode(text: String?): List<DailyRecord> {
        if (text == null) return emptyList()
        val bytes = try {
            Base64.getDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        return try {
            read(ByteBuffer.wrap(bytes)) ?: emptyList()
        } catch (_: BufferUnderflowException) {
            emptyList()
        }
    }

    private fun read(buffer: ByteBuffer): List<DailyRecord>? {
        if ((buffer.get().toInt() and U8) != VERSION) return null
        val count = buffer.get().toInt() and U8
        if (count > MAX_RECORDS) return null
        val records = ArrayList<DailyRecord>(count)
        repeat(count) { records += record(buffer) ?: return null }
        return records.takeIf { !buffer.hasRemaining() }
    }

    private fun record(buffer: ByteBuffer): DailyRecord? {
        val day = buffer.getInt()
        val question = buffer.getShort().toInt() and U16
        val item = MessageId.fromBytes(ByteArray(MessageId.SIZE).also { buffer.get(it) })
        val nonce = ByteArray(CommitReveal.NONCE_SIZE).also { buffer.get(it) }
        val length = buffer.getShort().toInt() and U16
        if (length > DailyAnswer.MAX_BYTES) return null
        val answer = StrictUtf8.decode(ByteArray(length).also { buffer.get(it) })?.takeIf(DailyAnswer::isCanonical)
        val flags = buffer.get().toInt() and U8
        val pin = if (flags and FLAG_PINNED != 0) {
            MessageId.fromBytes(ByteArray(MessageId.SIZE).also { buffer.get(it) }) to
                ByteArray(CommitReveal.SIZE).also { buffer.get(it) }
        } else {
            null
        }
        if (item == null || answer == null) return null
        val valid = DailyCalendar.inRange(day) && question >= 1 && flags and FLAGS.inv() == 0
        val opened = flags and FLAG_OPENED != 0
        val landed = flags and FLAG_LANDED != 0
        if (!valid) return null
        return DailyRecord(day, question, item, nonce, answer, pin?.first, pin?.second, opened, landed)
    }
}
