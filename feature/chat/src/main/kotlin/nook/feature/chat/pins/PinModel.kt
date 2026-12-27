package nook.feature.chat.pins

import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.shared.CollectionItem
import nook.core.shared.SharedType

/**
 * The chat pins' shared collection (ADR-108, PROTOCOL.md section 12.5). The identifier is stable forever. A phone that
 * does not list type 0x0203 in its summary is never sent its operations, so an older partner simply does not see pins
 * until it updates, and the other collections keep syncing.
 */
object PinCollections {
    /** Chat pins: one singleton collection per pairing. */
    const val PINS = 0x0203

    /** The one item type: a pin. The item identifier is the pinned message's identifier; frozen at {1}. */
    const val ITEM_PIN = 1

    val pins: CollectionId = CollectionId.singleton(PINS)

    val pinType: SharedType = SharedType(PINS, setOf(ITEM_PIN))
}

/** Bounds of pins (ENGINEERING_STANDARDS: nothing unbounded). */
object PinLimits {
    /** Pins present, both phones' together, beyond which this phone refuses to pin (ADR-108 item 3). */
    const val MAX_PINS = 20

    /**
     * Items read: both phones may each reach [MAX_PINS] while apart, so honest use stays below this; anything a
     * partner adds beyond it is never read, and only the newest [MAX_PINS] are shown.
     */
    const val READ = 64

    /** A local write waits at most this long for the lock and storage (STORAGE_IO after). */
    const val WRITE_TIMEOUT_MILLIS = 10_000L

    /** Reports of messages gone waiting for their pins and stars to go (ADR-108 amendment, review L1). */
    const val GONE_QUEUE = 16

    /** Tries to unpin what the disappearing sweep noted before waiting for the next change or an unlock. */
    const val FORGET_ATTEMPTS = 5

    /** The first wait between those tries; each next one doubles (1, 2, 4, 8 and 16 seconds). */
    const val FORGET_BACKOFF_MILLIS = 1_000L
}

/**
 * A pin's value (PROTOCOL.md section 12.5): version (u8, 1), then the time it was pinned (i64, big-endian, epoch
 * milliseconds, 0 or more). Exactly [SIZE] bytes; nothing else, never any of the message (both phones hold it). The
 * decoder is total: anything else gives null, and the pin is then shown by its message alone (ordered as oldest).
 */
object PinCodec {
    const val VERSION = 1
    const val SIZE = 9
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFFL
    private const val TIME_BYTES = 8

    fun encode(pinnedAtMillis: Long): ByteArray {
        require(pinnedAtMillis >= 0) { "Invariant: pin time" }
        val out = ByteArray(SIZE)
        out[0] = VERSION.toByte()
        for (index in 0 until TIME_BYTES) {
            out[1 + index] = (pinnedAtMillis ushr (BYTE_BITS * (TIME_BYTES - 1 - index))).toByte()
        }
        return out
    }

    /** O(1). */
    fun decode(bytes: ByteArray?): Long? {
        if (bytes == null || bytes.size != SIZE || bytes[0].toInt() != VERSION) return null
        var value = 0L
        for (index in 1 until SIZE) value = (value shl BYTE_BITS) or (bytes[index].toLong() and BYTE_MASK)
        return value.takeIf { it >= 0 }
    }
}

/** One pin as this phone shows it: the message, when it was pinned (0 when unreadable) and who pinned it last. */
class Pin(val messageId: String, val pinnedAtMillis: Long, val byPartner: Boolean) {
    override fun toString(): String = "Pin($byPartner)"
}

/**
 * Every pin read ([ordered], newest pin first, at most [PinLimits.READ]) and [present], every present item read
 * (unreadable ones too). What this phone shows and counts against its bound are the pins of messages it holds in the
 * current pairing, worked out with the messages ([PinnedRow.of], [PinStore.pin]); [shown] is the newest
 * [PinLimits.MAX_PINS] of all of them, the same on both phones once they hold the same items.
 */
class PinListing(val ordered: List<Pin>, val present: Int) {
    val shown: List<Pin> get() = ordered.take(PinLimits.MAX_PINS)

    /** The partner's pins, for the "[Partner] pinned a message" lines. */
    val partnerPins: List<String> get() = ordered.filter { it.byPartner }.map { it.messageId }

    companion object {
        val EMPTY = PinListing(emptyList(), 0)

        /**
         * [items] by pin time, then message identifier (both descending): the same on both phones once they hold the
         * same items. O(n log n) for n ≤ [PinLimits.READ].
         */
        fun of(items: List<CollectionItem>): PinListing {
            val pins = items.asSequence()
                .filter { it.type == PinCollections.ITEM_PIN }
                .map { Pin(it.id.text, PinCodec.decode(it.value) ?: 0L, it.valueByPartner) }
                .sortedWith(compareByDescending<Pin> { it.pinnedAtMillis }.thenByDescending { it.messageId })
                .take(PinLimits.READ)
                .toList()
            return PinListing(pins, items.size)
        }
    }
}

/**
 * Which of the partner's pins this phone has announced with a chat line (ADR-108 item 7 and its amendment). The record
 * is a list of message identifiers, newest last, at most [MAX_REMEMBERED]; it only grows (then drops its oldest), so a
 * moment in which the pins read as empty (storage locking) never makes old pins look new, and a pin removed and made
 * again is not announced again while it is remembered. Lines are bounded twice: at most [MAX_LINES] at once, and at
 * most [MAX_LINES] in one [WINDOW_MILLIS] window ([PinLineWindow]), so a partner pinning and unpinning messages over
 * and over cannot grow this phone's message table (security review L2). Only pins of messages this phone holds in the
 * current pairing are offered at all (the chat engine checks again in its transaction).
 */
object PinAnnouncer {
    /** Lines written at once, and in one window: a partner pinning many messages shows a few lines, not a wall. */
    const val MAX_LINES = 3
    const val MAX_REMEMBERED = 128

    /** The window [MAX_LINES] lines are counted in: one hour. */
    const val WINDOW_MILLIS = 3_600_000L
    private const val SEPARATOR = ','

    class Next(val lines: Int, val remembered: List<String>)

    /** Total: anything but well-formed identifiers is dropped. O(r) for the record's r characters, bounded. */
    fun decode(text: String?): List<String> = IdRecord.decode(text, MAX_REMEMBERED)

    fun encode(ids: List<String>): String = ids.joinToString(SEPARATOR.toString())

    /**
     * The lines to write (at most [budget], and at most [MAX_LINES]) and the new record. Every fresh pin is
     * remembered, written as a line or not, so it is never announced later. O(r + p) for r remembered and p pins (p
     * bounded by [PinLimits.READ]).
     */
    fun next(before: List<String>, partnerPins: List<String>, budget: Int = MAX_LINES): Next {
        val known = before.toHashSet()
        val fresh = partnerPins.asSequence()
            .take(PinLimits.READ)
            .filter { MessageId.parse(it)?.text == it && it !in known }
            .distinct()
            .toList()
        if (fresh.isEmpty()) return Next(0, before)
        val lines = minOf(fresh.size, MAX_LINES, budget.coerceAtLeast(0))
        return Next(lines, (before + fresh).takeLast(MAX_REMEMBERED))
    }
}

/**
 * The hour window of partner pin lines (setting `chat.pinLines`, `start,count`), pure and total: anything unreadable,
 * a window that ended, or one that starts in the future (the clock moved back) starts a new window at [now].
 */
class PinLineWindow private constructor(val start: Long, val count: Int) {
    /** Lines still allowed in this window. */
    val budget: Int get() = (PinAnnouncer.MAX_LINES - count).coerceAtLeast(0)

    fun plus(lines: Int): PinLineWindow = PinLineWindow(start, (count + lines).coerceAtMost(PinAnnouncer.MAX_LINES))

    fun encode(): String = "$start,$count"

    companion object {
        private const val MAX_TEXT = 40

        /** O(1): the text is bounded before it is read. */
        fun at(text: String?, now: Long): PinLineWindow {
            val parts = text?.takeIf { it.length <= MAX_TEXT }?.split(',')?.takeIf { it.size == 2 }
            val start = parts?.get(0)?.toLongOrNull() ?: return PinLineWindow(now, 0)
            val count = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return PinLineWindow(now, 0)
            val open = start <= now && now - start < PinAnnouncer.WINDOW_MILLIS
            return if (open) PinLineWindow(start, count.coerceAtMost(PinAnnouncer.MAX_LINES)) else PinLineWindow(now, 0)
        }
    }
}

/**
 * The pinned messages removed when their disappearing time came whose pins this phone has still to remove (setting
 * `chat.pinsToForget`, ADR-108 amendment, review L1): written by the disappearing sweep in the transaction that removes
 * the row, drained by [PinKeeper] once the unpin went through. Only pinned messages are noted, so honest use stays far
 * below [MAX]; past it the oldest is dropped. Pure and total.
 */
object PinForget {
    /** As many as pins are read. */
    const val MAX = PinLimits.READ

    fun decode(text: String?): List<String> = IdRecord.decode(text, MAX)

    /** The record with [id] added (once), at most [MAX], newest last. O(r). */
    fun add(text: String?, id: String): String {
        val before = decode(text)
        if (MessageId.parse(id)?.text != id || id in before) return PinAnnouncer.encode(before)
        return PinAnnouncer.encode((before + id).takeLast(MAX))
    }

    /** The record without [ids]; null when nothing is left. O(r + k). */
    fun drop(text: String?, ids: Collection<String>): String? {
        val gone = ids.toHashSet()
        return decode(text).filter { it !in gone }.takeIf { it.isNotEmpty() }?.let(PinAnnouncer::encode)
    }
}

/** A comma-separated record of message identifiers, read totally: at most [max], each well formed. */
private object IdRecord {
    fun decode(text: String?, max: Int): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        return text.takeLast(max * (MessageId.TEXT_LENGTH + 1))
            .split(',')
            .filter { MessageId.parse(it)?.text == it }
            .takeLast(max)
    }
}
