package nook.core.media

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import java.util.Collections
import java.util.IdentityHashMap

/**
 * A least-recently-used map keyed by object identity, holding at most [capacity] entries (ADR-111). Identity, not
 * content: a key equal in content but not the same object is a miss, so a stale value can never be returned for
 * changed bytes, and no hash of the content is ever computed or kept.
 *
 * Complexity: [get] and [put] are O(1) (a hash lookup in an access-ordered linked map); memory is O(capacity).
 * Not thread-safe: used from the main thread only, during composition.
 */
class IdentityLru<K : Any, V : Any>(private val capacity: Int) {
    init {
        require(capacity > 0) { "Invariant: capacity must be positive" }
    }

    /** Wraps a key so the map compares it by identity. */
    private class Ref(val key: Any) {
        override fun equals(other: Any?): Boolean = other is Ref && other.key === key

        override fun hashCode(): Int = System.identityHashCode(key)
    }

    private val entries = object : LinkedHashMap<Ref, V>(capacity, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Ref, V>): Boolean = size > capacity
    }

    val size: Int get() = entries.size

    operator fun get(key: K): V? = entries[Ref(key)]

    fun put(key: K, value: V) {
        entries[Ref(key)] = value
    }

    fun clear() = entries.clear()

    /**
     * Drops every entry whose key is not one of [live] (by identity); the survivors keep their recency order.
     * O(|live| + size) time, O(|live|) extra space.
     */
    fun retainOnly(live: Collection<K>) {
        if (entries.isEmpty()) return
        val keep = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>(live.size))
        keep.addAll(live)
        entries.keys.removeAll { it.key !in keep }
    }

    private companion object {
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * Decoded blurred thumbnails for one screen (ADR-111): a memory-only, bounded rendering cache as
 * INTIMATE_MEDIA_PROTECTION.md row 7 allows. Each entry is at most 32 x 32 pixels (about 4 KiB), so the cache holds
 * at most [MAX_ENTRIES] x 4 KiB. Nothing is ever written to disk. It lives in the composition that remembers it, so
 * it is dropped (and cleared) when that screen leaves, which includes every lock: a locked Nook composes only the
 * lock screen. Keyed by the thumbnail array's identity: the conversation keeps an unchanged row's instance between
 * reads (ADR-111), so a scrolled-back bubble shows its picture without decoding it again. The screen prunes it to the
 * rows it holds after every read ([retainOnly]), so a removed message's picture does not outlive its row.
 */
class ThumbnailMemory internal constructor() {
    private val bitmaps = IdentityLru<ByteArray, Bitmap>(MAX_ENTRIES)

    /** The decoded thumbnail for [bytes], decoding it on a miss. O(1) on a hit. Null when the bytes do not decode. */
    internal fun bitmap(bytes: ByteArray): Bitmap? =
        bitmaps[bytes] ?: tinyThumbnail(bytes)?.also { bitmaps.put(bytes, it) }

    internal fun clear() = bitmaps.clear()

    /**
     * Keeps only the thumbnails of [live], the thumbnail arrays of the rows the screen now holds: a row that was
     * deleted, disappeared, shredded or changed its picture takes its decoded bitmap and its bytes out of memory with
     * it, instead of waiting for eviction or the screen to leave (security review, ADR-111 item 5). O(|live| + size).
     */
    fun retainOnly(live: Collection<ByteArray>) = bitmaps.retainOnly(live)

    private companion object {
        const val MAX_ENTRIES = 128
    }
}

/** The screen's thumbnail memory, or null where none is provided (each preview then decodes its own). */
val LocalThumbnailMemory = staticCompositionLocalOf<ThumbnailMemory?> { null }

/** A [ThumbnailMemory] for as long as the calling composable stays composed; cleared when it leaves. */
@Composable
fun rememberThumbnailMemory(): ThumbnailMemory {
    val memory = remember { ThumbnailMemory() }
    DisposableEffect(memory) { onDispose { memory.clear() } }
    return memory
}
