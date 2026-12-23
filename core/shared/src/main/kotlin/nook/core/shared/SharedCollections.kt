package nook.core.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId

/**
 * How a feature turns its values into register bytes and back. [decode] is total: bytes it cannot read (a value
 * from a newer version, or a broken one) give null, and the item is then skipped rather than shown wrong.
 */
interface ValueCodec<T> {
    fun encode(value: T): ByteArray

    fun decode(bytes: ByteArray): T?
}

/** One decoded entry of a shared set or list. */
data class Entry<T>(val id: MessageId, val value: T)

/**
 * A single value both partners edit, last writer wins (for example the next-visit date). Stored as one item with a
 * fixed identifier in its own collection.
 */
class SharedRegister<T>(
    private val engine: SharedEngine,
    private val collection: CollectionId,
    private val itemType: Int,
    private val codec: ValueCodec<T>,
) {
    /** The current value; null when unset, cleared or unreadable. */
    val value: Flow<T?> = engine.items(collection, 1).map { items ->
        items.firstOrNull()?.value?.let(codec::decode)
    }

    /** Always re-asserts presence, so a set concurrent with a [clear] keeps the value (add-wins). */
    suspend fun set(value: T): Outcome<Unit> = engine.change(collection) {
        add(ITEM, itemType)
        setValue(ITEM, codec.encode(value))
    }

    suspend fun clear(): Outcome<Unit> = engine.change(collection) { remove(ITEM) }

    private companion object {
        val ITEM: MessageId = checkNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE)))
    }
}

/**
 * An add-wins set (for example the stickers of a shared pack): adding and removing different members never
 * conflict, and an add concurrent with a removal keeps the member. Each member carries a value register.
 */
class SharedSet<T>(
    private val engine: SharedEngine,
    private val collection: CollectionId,
    private val itemType: Int,
    private val codec: ValueCodec<T>,
) {
    val members: Flow<List<Entry<T>>> = engine.items(collection).map { items -> items.decoded(codec) }

    /**
     * Adds [id] or replaces its value. Always re-asserts membership (older Adds are compacted), so a put concurrent
     * with a [remove] keeps the member.
     */
    suspend fun put(id: MessageId, value: T): Outcome<Unit> = engine.change(collection) {
        add(id, itemType)
        setValue(id, codec.encode(value))
    }

    suspend fun remove(id: MessageId): Outcome<Unit> = engine.change(collection) { remove(id) }
}

/**
 * An ordered list (for example a packing list): each item has a value and a fractional position, so inserts and moves
 * write one item and never the list. Concurrent moves of one item: the later wins; concurrent inserts at one spot
 * both stay, in a deterministic order.
 */
class SharedList<T>(
    private val engine: SharedEngine,
    private val collection: CollectionId,
    private val itemType: Int,
    private val codec: ValueCodec<T>,
) {
    val entries: Flow<List<Entry<T>>> = engine.items(collection).map { items -> items.decoded(codec) }

    /**
     * Inserts [value] between the present items [after] and [before] (null: that end of the list) and returns its
     * identifier. PLATFORM_RESOURCE_EXHAUSTED when no position key fits (very many inserts at one spot), and
     * PROTOCOL_INVALID_FIELD when a neighbour is not in the list.
     */
    suspend fun insert(value: T, after: MessageId?, before: MessageId?): Outcome<MessageId> {
        val id = engine.newItemId()
        val written = place(id, after, before) {
            add(id, itemType)
            setValue(id, codec.encode(value))
        }
        return when (written) {
            is Outcome.Failure -> written
            is Outcome.Success -> Outcome.Success(id)
        }
    }

    /** Moves [id] between [after] and [before] (null: that end). */
    suspend fun move(id: MessageId, after: MessageId?, before: MessageId?): Outcome<Unit> =
        place(id, after, before) { if (item(id) == null) throw MissingItem() }

    /** Changes the value of a present item. An update concurrent with a [remove] does not bring the item back. */
    suspend fun update(id: MessageId, value: T): Outcome<Unit> = guarded {
        engine.change(collection) {
            if (item(id) == null) throw MissingItem()
            setValue(id, codec.encode(value))
        }
    }

    suspend fun remove(id: MessageId): Outcome<Unit> = engine.change(collection) { remove(id) }

    private suspend fun place(
        id: MessageId,
        after: MessageId?,
        before: MessageId?,
        first: SharedWriter.() -> Unit,
    ): Outcome<Unit> = guarded {
        engine.change(collection) {
            val low = after?.let { item(it) ?: throw MissingItem() }?.position
            val high = before?.let { item(it) ?: throw MissingItem() }?.position
            first()
            // Neighbours whose keys are equal or crossed (both phones placed items at one spot at the same time) leave
            // no key between them: the item then goes just after its anchor and before the next distinct key, which
            // is where the person put it (protocol review M5).
            val crossed = low != null && high != null && low >= high
            val upper = if (crossed) positionAfter(checkNotNull(low)) else high
            val key = engine.positionBetween(low, upper) ?: throw NoRoom()
            setPosition(id, key)
        }
    }

    private suspend fun guarded(block: suspend () -> Outcome<Unit>): Outcome<Unit> = try {
        block()
    } catch (_: MissingItem) {
        failure(ErrorCode.PROTOCOL_INVALID_FIELD)
    } catch (_: NoRoom) {
        failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
    }

    // Thrown inside the change's transaction so that it rolls back.
    private class MissingItem : RuntimeException(null, null, false, false)

    private class NoRoom : RuntimeException(null, null, false, false)
}

private fun <T> List<CollectionItem>.decoded(codec: ValueCodec<T>): List<Entry<T>> =
    mapNotNull { item -> item.value?.let(codec::decode)?.let { Entry(item.id, it) } }
