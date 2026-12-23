package nook.core.protocol.history

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * History mirror checks (PROTOCOL.md section 16, ADR-071), carried as the payload of a History chat message (type 12)
 * inside the chat ratchet. Days are whole UTC days since the Unix epoch, taken from the time inside each message's
 * identifier, so both phones put every message on the same day whatever their clocks say now.
 */
sealed interface HistoryMessage {
    /** The opening of a check: the sender's pairing time, so both phones cover the same messages. */
    class Start(val since: Long) : HistoryMessage {
        override fun equals(other: Any?): Boolean = other is Start && other.since == since
        override fun hashCode(): Int = since.hashCode()
        override fun toString(): String = "Start"
    }

    /** The sender's digest of each range, under coverage from the later of both pairing times. */
    class Digest(val since: Long, val ranges: List<DayRange>) : HistoryMessage {
        override fun equals(other: Any?): Boolean = other is Digest && other.since == since && other.ranges == ranges
        override fun hashCode(): Int = 31 * since.hashCode() + ranges.hashCode()
        override fun toString(): String = "Digest(ranges=${ranges.size})"
    }

    /**
     * One page of the messages the sender holds on [day]. [answer]: the receiver sends its own pages back once the
     * last page arrived. [notCovered] ("not compared" on the wire): the sender does not compare that day (outside its
     * coverage, too large, or dropped this session), so nothing may be repaired from this answer; such a page is the
     * only, last and empty one. Identifiers are not
     * content, but they are still never printed.
     */
    class DayItems(
        val since: Long,
        val day: Int,
        val page: Int,
        val last: Boolean,
        val answer: Boolean,
        val items: List<DayItem>,
        val notCovered: Boolean = false,
    ) : HistoryMessage {
        override fun equals(other: Any?): Boolean = other is DayItems && other.since == since && other.day == day &&
            other.page == page && other.last == last && other.answer == answer && other.items == items &&
            other.notCovered == notCovered

        override fun hashCode(): Int = listOf(since, day, page, last, answer, items, notCovered).hashCode()
        override fun toString(): String = "DayItems(page=$page, items=${items.size})"
    }
}

/** Days [from] to [to] (inclusive) hold [count] covered messages whose item hashes XOR to [hash]. */
class DayRange(val from: Int, val to: Int, val count: Long, hash: ByteArray) {
    private val raw = hash.copyOf()
    val hash: ByteArray get() = raw.copyOf()

    init {
        require(from in 0..to && to <= HistoryCodec.MAX_DAY) { "Invariant: day range" }
        require(count in 0..HistoryCodec.MAX_COUNT) { "Invariant: day count" }
        require(raw.size == HistoryCodec.HASH_SIZE) { "Invariant: digest size" }
    }

    fun sameDigest(other: DayRange): Boolean = count == other.count && raw.contentEquals(other.raw)

    override fun equals(other: Any?): Boolean = other is DayRange && other.from == from && other.to == to &&
        sameDigest(other)

    override fun hashCode(): Int = (31 * from + to) * 31 + raw.contentHashCode()
    override fun toString(): String = "DayRange(days=${to - from + 1}, count=$count)"
}

/** A message the sender holds: [mine] is true when the sender of the page wrote it. */
class DayItem(val id: MessageId, val mine: Boolean) {
    override fun equals(other: Any?): Boolean = other is DayItem && other.id == id && other.mine == mine
    override fun hashCode(): Int = 31 * id.hashCode() + mine.hashCode()
    override fun toString(): String = "DayItem"
}

/** Total codec for [HistoryMessage]: any input yields a message or a typed error (rule 6). */
object HistoryCodec {
    /** The largest encoded message: it must fit one History chat message (ChatCodec.MAX_SHARED_BYTES). */
    const val MAX_MESSAGE = 8000
    const val HASH_SIZE = 16
    const val MAX_RANGES = 32

    /** Items per page: 400 × 17 bytes stays under [MAX_MESSAGE] with its header. */
    const val MAX_PAGE_ITEMS = 400

    /** Pages per day: a day of more than 6,400 messages is not compared item by item (ADR-071). */
    const val MAX_PAGES = 16

    /** Day 100,000 is in the year 2243: no honest identifier lies beyond it. */
    const val MAX_DAY = 100_000
    const val MAX_COUNT = 0x7FFF_FFFFL

    /** The first byte of an encoded Digest, so a receiver can bound digests apart from pages before decoding. */
    const val DIGEST_TYPE: Byte = 2

    /** Pairing times are milliseconds within the 48 bits a message identifier holds. */
    const val MAX_SINCE = (1L shl 48) - 1

    private const val START = 1
    private const val DIGEST = DIGEST_TYPE.toInt()
    private const val DAY_ITEMS = 3
    private const val LAST = 1
    private const val ANSWER = 2
    private const val NOT_COVERED = 4
    private const val MINE = 1
    private const val RANGE_SIZE = 4 + 4 + 4 + HASH_SIZE
    private const val ITEM_SIZE = MessageId.SIZE + 1
    private const val DIGEST_HEADER = 1 + 8 + 1
    private const val ITEMS_HEADER = 1 + 8 + 4 + 1 + 1 + 2
    private const val START_SIZE = 1 + 8

    fun encode(message: HistoryMessage): ByteArray {
        val bytes = when (message) {
            is HistoryMessage.Start -> WireWriter(START_SIZE).u8(START).i64(checkSince(message.since)).toByteArray()
            is HistoryMessage.Digest -> {
                require(message.ranges.size in 1..MAX_RANGES) { "Invariant: range count" }
                require(message.ranges.zipWithNext().all { (a, b) -> a.to < b.from }) { "Invariant: ranges in order" }
                val writer = WireWriter(DIGEST_HEADER + message.ranges.size * RANGE_SIZE)
                    .u8(DIGEST).i64(checkSince(message.since)).u8(message.ranges.size)
                message.ranges.forEach { writer.u32(it.from.toLong()).u32(it.to.toLong()).u32(it.count).bytes(it.hash) }
                writer.toByteArray()
            }
            is HistoryMessage.DayItems -> {
                require(message.items.size <= MAX_PAGE_ITEMS) { "Invariant: page size" }
                require(message.page in 0 until MAX_PAGES && message.day in 0..MAX_DAY) { "Invariant: page" }
                require(message.last || message.page < MAX_PAGES - 1) { "Invariant: the last page is last" }
                require(message.items.mapTo(HashSet()) { it.id }.size == message.items.size) { "Invariant: distinct" }
                require(!message.notCovered || (message.last && message.page == 0 && message.items.isEmpty())) {
                    "Invariant: not covered is one empty page"
                }
                val flags = (if (message.last) LAST else 0) or (if (message.answer) ANSWER else 0) or
                    (if (message.notCovered) NOT_COVERED else 0)
                val writer = WireWriter(ITEMS_HEADER + message.items.size * ITEM_SIZE)
                    .u8(DAY_ITEMS).i64(checkSince(message.since)).u32(message.day.toLong()).u8(message.page)
                    .u8(flags).u16(message.items.size)
                message.items.forEach { writer.bytes(it.id.bytes).u8(if (it.mine) MINE else 0) }
                writer.toByteArray()
            }
        }
        require(bytes.size <= MAX_MESSAGE) { "Invariant: history message size" }
        return bytes
    }

    fun decode(bytes: ByteArray): Outcome<HistoryMessage> {
        if (bytes.size > MAX_MESSAGE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            when (reader.u8()) {
                START -> HistoryMessage.Start(reader.since())
                DIGEST -> readDigest(reader)
                DAY_ITEMS -> readItems(reader)
                else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            }
        }
    }

    private fun readDigest(reader: WireReader): HistoryMessage.Digest {
        val since = reader.since()
        val count = reader.u8()
        if (count !in 1..MAX_RANGES) throw fieldError()
        var previous = -1
        val ranges = List(count) {
            val from = reader.day()
            val to = reader.day()
            val total = reader.u32()
            // Sorted and disjoint: a day is compared at most once per message.
            if (from <= previous || from > to || total > MAX_COUNT) throw fieldError()
            previous = to
            DayRange(from, to, total, reader.fixed(HASH_SIZE))
        }
        return HistoryMessage.Digest(since, ranges)
    }

    @Suppress("ThrowsCount") // A total parser: each bound is its own typed refusal.
    private fun readItems(reader: WireReader): HistoryMessage.DayItems {
        val since = reader.since()
        val day = reader.day()
        val page = reader.u8()
        if (page >= MAX_PAGES) throw fieldError()
        val flags = reader.u8()
        if (flags and (LAST or ANSWER or NOT_COVERED).inv() != 0) throw fieldError()
        val last = flags and LAST != 0
        // Page 15 can only be the last one, so a day never waits for a page that cannot come.
        if (!last && page == MAX_PAGES - 1) throw fieldError()
        val count = reader.u16()
        if (count > MAX_PAGE_ITEMS) throw fieldError()
        val notCovered = flags and NOT_COVERED != 0
        // "Not covered" is one empty last page.
        val onePage = last && page == 0
        if (notCovered && !(onePage && count == 0)) throw fieldError()
        val items = List(count) {
            val id = MessageId.fromBytes(reader.fixed(MessageId.SIZE)) ?: throw fieldError()
            val mark = reader.u8()
            if (mark and MINE.inv() != 0) throw fieldError()
            DayItem(id, mark == MINE)
        }
        if (items.map { it.id }.toSet().size != items.size) throw fieldError()
        return HistoryMessage.DayItems(since, day, page, last, flags and ANSWER != 0, items, notCovered)
    }

    private fun WireReader.since(): Long = i64().also { if (it !in 0..MAX_SINCE) throw fieldError() }

    private fun WireReader.day(): Int {
        val value = u32()
        if (value > MAX_DAY) throw fieldError()
        return value.toInt()
    }

    private fun checkSince(since: Long): Long = since.also { require(it in 0..MAX_SINCE) { "Invariant: since" } }

    private fun fieldError() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
