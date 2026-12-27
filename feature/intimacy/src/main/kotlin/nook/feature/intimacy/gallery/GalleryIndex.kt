package nook.feature.intimacy.gallery

import nook.feature.intimacy.wire.ByteReader
import nook.feature.intimacy.wire.ByteWriter
import nook.feature.intimacy.wire.GalleryWire

/** Where one photo of the Just us gallery stands (ADR-121 item 2). */
internal enum class GalleryState(val code: Int) {
    /** This person's photo, kept here only. */
    Kept(0),

    /** This person's photo, on its way to the partner's phone. */
    Sending(1),

    /** This person's photo; the partner's phone answered that it stored it (a stored receipt). */
    Sent(2),

    /** The partner's photo, stored here under this phone's own Intimacy key after this person accepted it. */
    Received(3),

    /**
     * This person's photo, kept here only: the partner declined it, or its pieces left the shared tables without a
     * stored receipt (the partner stopped sharing, or their phone found it broken).
     */
    NotDelivered(4),
    ;

    val mine: Boolean get() = this != Received

    companion object {
        fun of(code: Int): GalleryState? = entries.firstOrNull { it.code == code }
    }
}

/**
 * One photo: its identifier, its own random key (crypto-shredding: removing the key from the sealed index makes the
 * file unreadable), its size and state. [key] is owned by the index and zeroed by [wipe].
 */
internal class GalleryEntry(id: ByteArray, val key: ByteArray, val size: Int, val state: GalleryState) {
    val id: ByteArray = id.copyOf()

    init {
        require(id.size == GalleryWire.ID_SIZE && key.size == GalleryIndex.KEY_SIZE) { "Invariant: entry sizes" }
        require(size in 1..GalleryWire.MAX_PHOTO_BYTES) { "Invariant: entry size" }
    }

    fun with(state: GalleryState): GalleryEntry = GalleryEntry(id, key, size, state)

    fun wipe() = key.fill(0)

    override fun toString(): String = "GalleryEntry(redacted)"
}

/**
 * The gallery's index, sealed under the Intimacy key in its own file: at most [MAX_ITEMS] photos, newest last. Not a
 * database: no other module has a class, a path or a query for it (ADR-121 item 2).
 */
internal class GalleryIndex(val entries: List<GalleryEntry>) {
    init {
        require(entries.size <= MAX_ITEMS) { "Invariant: gallery size" }
    }

    fun find(id: ByteArray): GalleryEntry? = entries.firstOrNull { it.id.contentEquals(id) }

    val full: Boolean get() = entries.size >= MAX_ITEMS

    /** Zeroes every item key this index holds (on lock). */
    fun wipe() = entries.forEach(GalleryEntry::wipe)

    override fun toString(): String = "GalleryIndex(${entries.size}, redacted)"

    companion object {
        const val MAX_ITEMS = 48
        const val KEY_SIZE = 32
        val EMPTY = GalleryIndex(emptyList())
    }
}

/**
 * The index's bytes: `version (1) || count (u8) || count × (id (16) || key (32) || size (u32) || state (u8))`, nothing
 * after. Total: [decode] gives an index or null for anything it cannot read, never an exception. Bounded: at most
 * [MAX_SIZE] bytes. O(n).
 */
internal object GalleryIndexCodec {
    private const val VERSION = 1
    private const val ENTRY = GalleryWire.ID_SIZE + GalleryIndex.KEY_SIZE + 4 + 1
    const val MAX_SIZE = 2 + GalleryIndex.MAX_ITEMS * ENTRY

    fun encode(index: GalleryIndex): ByteArray = ByteWriter().apply {
        u8(VERSION)
        u8(index.entries.size)
        index.entries.forEach { entry ->
            bytes(entry.id)
            bytes(entry.key)
            u32(entry.size)
            u8(entry.state.code)
        }
    }.toByteArray()

    @Suppress("ReturnCount") // A total parser: each bound is its own refusal.
    fun decode(bytes: ByteArray): GalleryIndex? {
        if (bytes.size > MAX_SIZE) return null
        val reader = ByteReader(bytes)
        if (reader.u8() != VERSION) return null
        val count = reader.u8() ?: return null
        if (count > GalleryIndex.MAX_ITEMS) return null
        val entries = ArrayList<GalleryEntry>(count)
        repeat(count) {
            val id = reader.bytes(GalleryWire.ID_SIZE) ?: return null
            val key = reader.bytes(GalleryIndex.KEY_SIZE) ?: return null
            val size = reader.u32() ?: return null
            val state = reader.u8()?.let(GalleryState::of) ?: return null
            if (size !in 1..GalleryWire.MAX_PHOTO_BYTES.toLong()) return null
            if (entries.any { it.id.contentEquals(id) }) return null
            entries += GalleryEntry(id, key, size.toInt(), state)
        }
        return if (reader.atEnd) GalleryIndex(entries) else null
    }
}
