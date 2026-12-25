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
 * What the pinned bar and list read: the [shown] pins, newest pin first (at most [PinLimits.MAX_PINS]), and
 * [present], every present item read (unreadable ones too), which is what pinning checks against the bound.
 */
class PinListing(val shown: List<Pin>, val present: Int) {
    val canPin: Boolean get() = present < PinLimits.MAX_PINS

    /** The partner's pins, for the "[Partner] pinned a message" lines. */
    val partnerPins: List<String> get() = shown.filter { it.byPartner }.map { it.messageId }

    companion object {
        val EMPTY = PinListing(emptyList(), 0)

        /**
         * The newest [PinLimits.MAX_PINS] of [items] by pin time, then message identifier (both descending): the same
         * on both phones once they hold the same items. O(n log n) for n ≤ [PinLimits.READ].
         */
        fun of(items: List<CollectionItem>): PinListing {
            val pins = items.asSequence()
                .filter { it.type == PinCollections.ITEM_PIN }
                .map { Pin(it.id.text, PinCodec.decode(it.value) ?: 0L, it.valueByPartner) }
                .sortedWith(compareByDescending<Pin> { it.pinnedAtMillis }.thenByDescending { it.messageId })
                .take(PinLimits.MAX_PINS)
                .toList()
            return PinListing(pins, items.size)
        }
    }
}

/**
 * Which of the partner's pins this phone has announced with a chat line (ADR-108 item 5). The record is a list of
 * message identifiers, newest last, at most [MAX_REMEMBERED]; it only grows (then drops its oldest), so a moment in
 * which the pins read as empty (storage locking) never makes old pins look new.
 */
object PinAnnouncer {
    /** Lines written at once: a partner pinning many messages apart shows a few lines, not a wall. */
    const val MAX_LINES = 3
    const val MAX_REMEMBERED = 128
    private const val SEPARATOR = ','

    class Next(val lines: Int, val remembered: List<String>)

    /** Total: anything but well-formed identifiers is dropped. O(r) for the record's r characters, bounded. */
    fun decode(text: String?): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        return text.takeLast(MAX_REMEMBERED * (MessageId.TEXT_LENGTH + 1))
            .split(SEPARATOR)
            .filter { MessageId.parse(it)?.text == it }
            .takeLast(MAX_REMEMBERED)
    }

    fun encode(ids: List<String>): String = ids.joinToString(SEPARATOR.toString())

    /** The lines to write and the new record. O(r + p) for r remembered and p pins (p bounded by [PinLimits.READ]). */
    fun next(before: List<String>, partnerPins: List<String>): Next {
        val known = before.toHashSet()
        val fresh = partnerPins.asSequence()
            .take(PinLimits.READ)
            .filter { MessageId.parse(it)?.text == it && it !in known }
            .distinct()
            .toList()
        if (fresh.isEmpty()) return Next(0, before)
        return Next(minOf(fresh.size, MAX_LINES), (before + fresh).takeLast(MAX_REMEMBERED))
    }
}
