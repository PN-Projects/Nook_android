package nook.core.common.collections

/**
 * Bounded collections used on hot paths (ENGINEERING_STANDARDS.md sections 3 and 4). None of these classes is
 * thread-safe: each instance is owned by a single coroutine or a serial dispatcher (ARCHITECTURE.md section 9).
 */

/**
 * Least-recently-used cache bounded by total weight (for example bytes). O(1) get and put.
 * [onEvict] runs for every entry removed by capacity pressure or replaced by [put], so owners can zero or close values.
 */
class LruCache<K : Any, V : Any>(
    val maxWeight: Long,
    private val weigher: (K, V) -> Long = { _, _ -> 1L },
    private val onEvict: (K, V) -> Unit = { _, _ -> },
) {
    init {
        require(maxWeight > 0) { "Invariant: LRU capacity must be positive" }
    }

    private val map = LinkedHashMap<K, V>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    var weight: Long = 0
        private set

    val size: Int get() = map.size

    operator fun get(key: K): V? = map[key]

    operator fun contains(key: K): Boolean = map.containsKey(key)

    /** Inserts or replaces. An entry heavier than the whole cache is rejected and reported through [onEvict]. */
    fun put(key: K, value: V) {
        val entryWeight = weigher(key, value)
        require(entryWeight >= 0) { "Invariant: weights are non-negative" }
        map.remove(key)?.let { previous ->
            weight -= weigher(key, previous)
            // A replaced value leaves the cache too; its owner must get the chance to zero or close it.
            if (previous !== value) onEvict(key, previous)
        }
        if (entryWeight > maxWeight) {
            onEvict(key, value)
            return
        }
        map[key] = value
        weight += entryWeight
        trim()
    }

    fun remove(key: K): V? = map.remove(key)?.also { weight -= weigher(key, it) }

    /** Removes everything, reporting each entry to [onEvict] (used when a session ends or the app locks). */
    fun clear() {
        val snapshot = map.entries.toList()
        map.clear()
        weight = 0
        snapshot.forEach { onEvict(it.key, it.value) }
    }

    private fun trim() {
        val iterator = map.entries.iterator()
        while (weight > maxWeight && iterator.hasNext()) {
            val eldest = iterator.next()
            iterator.remove()
            weight -= weigher(eldest.key, eldest.value)
            onEvict(eldest.key, eldest.value)
        }
    }

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}

/** Fixed-capacity ring buffer that overwrites the oldest element. O(1) add, O(n) snapshot. */
class RingBuffer<T>(val capacity: Int) {
    init {
        require(capacity > 0) { "Invariant: ring capacity must be positive" }
    }

    private val items = arrayOfNulls<Any?>(capacity)
    private var head = 0

    var size: Int = 0
        private set

    /** Adds [item]; returns true when an older element was overwritten. */
    fun add(item: T): Boolean {
        items[(head + size) % capacity] = item
        return if (size < capacity) {
            size++
            false
        } else {
            head = (head + 1) % capacity
            true
        }
    }

    /** Oldest first. */
    @Suppress("UNCHECKED_CAST") // Only values of type T are ever stored.
    fun toList(): List<T> = List(size) { items[(head + it) % capacity] as T }

    @Suppress("UNCHECKED_CAST") // Only values of type T are ever stored.
    fun latest(): T? = if (size == 0) null else items[(head + size - 1) % capacity] as T

    fun clear() {
        items.fill(null)
        head = 0
        size = 0
    }
}

/**
 * De-duplication set with bounded size and insertion-ordered eviction, for recent message identifiers and signaling
 * (sender, counter) pairs. O(1) expected per operation.
 */
class BoundedRecentSet<T : Any>(val capacity: Int) {
    init {
        require(capacity > 0) { "Invariant: capacity must be positive" }
    }

    private val set = LinkedHashSet<T>()

    val size: Int get() = set.size

    operator fun contains(item: T): Boolean = item in set

    /** Returns true when [item] was not present (first sighting); evicts the oldest entry when full. */
    fun add(item: T): Boolean {
        if (!set.add(item)) return false
        if (set.size > capacity) set.remove(set.first())
        return true
    }

    fun clear() = set.clear()
}
