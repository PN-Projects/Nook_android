package nook.feature.play.games

import nook.core.games.GameRegistry
import nook.core.games.GameReplay
import nook.core.games.GameSetup
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.shared.SharedType
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/**
 * The games' shared collection (ADR-099, PROTOCOL.md section 12.5): one singleton collection holding every game's
 * header and every move. Identifiers are stable forever; the item-type set is frozen at {1, 2} (new kinds of item need
 * a new value version or a new collection type, as ADR-089 explains). A partner whose build does not list the type is
 * never sent its operations.
 */
object GameCollection {
    /** Game move logs. */
    const val TYPE = 0x0302

    /** A game's header: which game, who moves first, its parameters, the game it is a rematch of. */
    const val ITEM_HEADER = 1

    /** One move of one game. */
    const val ITEM_MOVE = 2

    val id: CollectionId = CollectionId.singleton(TYPE)

    val sharedType: SharedType = SharedType(TYPE, setOf(ITEM_HEADER, ITEM_MOVE))
}

/** A game's header as it travels. Slot 0 is its author (the shared engine says who wrote it). */
class GameHeader(val kind: Int, val first: Int, val rematchOf: MessageId?, params: ByteArray) {
    private val bytes = params.copyOf()

    val params: ByteArray get() = bytes.copyOf()

    override fun toString(): String = "GameHeader($kind, redacted)"
}

/**
 * One move as it travels: its [game], the [slot] its author claims (checked against the shared engine's
 * authenticated author), the accepted moves its author had seen ([basis]), the state hash at that point ([parent])
 * and the game's own [payload].
 */
class GameMoveValue(val game: MessageId, val slot: Int, val basis: Int, parent: ByteArray, payload: ByteArray) {
    private val parentBytes = parent.copyOf()
    private val payloadBytes = payload.copyOf()

    val parent: ByteArray get() = parentBytes.copyOf()
    val payload: ByteArray get() = payloadBytes.copyOf()

    override fun toString(): String = "GameMoveValue($slot, $basis, redacted)"
}

/**
 * The value bytes of [GameCollection] (ADR-099, PROTOCOL.md section 12.5). Big-endian, version 1, nothing may follow.
 *
 * Header (item type 1, at most 85 bytes): version (u8, 1), kind (u8, 1 to 255), first (u8, 0 or 1), flags (u8: bit 0
 * a rematch identifier follows; other bits zero), [rematch of (16)], parameters length (u8, 0 to 64), parameters.
 *
 * Move (item type 2, at most 117 bytes): version (u8, 1), game (16, the header's item identifier), slot (u8, 0 or 1),
 * basis (u16, 0 to [GameReplay.MAX_LOG]), parent state hash (32), payload length (u8, 1 to 64), payload.
 *
 * The decoders are total: anything else gives null and the item is skipped, never shown wrong. O(n) in the value size.
 */
object GameCodec {
    /** Version, kind, first and flags. */
    private const val HEADER_FIXED = 4
    const val VERSION = 1
    const val MAX_PAYLOAD = 64
    const val MAX_HEADER = HEADER_FIXED + MessageId.SIZE + 1 + GameSetup.MAX_PARAMS
    const val MAX_MOVE = 1 + MessageId.SIZE + 1 + Short.SIZE_BYTES + GameReplay.HASH_SIZE + 1 + MAX_PAYLOAD
    private const val FLAG_REMATCH = 1
    private const val U8 = 0xFF
    private const val U16 = 0xFFFF

    fun encodeHeader(header: GameHeader): ByteArray {
        val params = header.params
        require(header.kind in 1..GameRegistry.MAX_KIND && header.first in GameSetup.SLOTS) { "Invariant: header" }
        require(params.size <= GameSetup.MAX_PARAMS) { "Invariant: params" }
        val rematch = header.rematchOf
        val size = HEADER_FIXED + (if (rematch != null) MessageId.SIZE else 0) + 1 + params.size
        val buffer = ByteBuffer.allocate(size)
        buffer.put(VERSION.toByte()).put(header.kind.toByte()).put(header.first.toByte())
        buffer.put((if (rematch != null) FLAG_REMATCH else 0).toByte())
        if (rematch != null) buffer.put(rematch.bytes)
        buffer.put(params.size.toByte()).put(params)
        return buffer.array()
    }

    fun encodeMove(move: GameMoveValue): ByteArray {
        val payload = move.payload
        val parent = move.parent
        require(move.slot in GameSetup.SLOTS && move.basis in 0..GameReplay.MAX_LOG) { "Invariant: move" }
        require(parent.size == GameReplay.HASH_SIZE && payload.size in 1..MAX_PAYLOAD) { "Invariant: move bytes" }
        val buffer = ByteBuffer.allocate(MAX_MOVE - MAX_PAYLOAD + payload.size)
        buffer.put(VERSION.toByte()).put(move.game.bytes).put(move.slot.toByte()).putShort(move.basis.toShort())
        buffer.put(parent).put(payload.size.toByte()).put(payload)
        return buffer.array()
    }

    fun decodeHeader(bytes: ByteArray): GameHeader? {
        if (bytes.size > MAX_HEADER) return null
        return read(bytes) { buffer ->
            val version = buffer.get().toInt() and U8
            val kind = buffer.get().toInt() and U8
            val first = buffer.get().toInt() and U8
            val flags = buffer.get().toInt() and U8
            val valid = version == VERSION && kind >= 1 && first in GameSetup.SLOTS && flags and FLAG_REMATCH.inv() == 0
            if (!valid) return@read null
            val rematch = if (flags and FLAG_REMATCH != 0) id(buffer) ?: return@read null else null
            val length = buffer.get().toInt() and U8
            if (length > GameSetup.MAX_PARAMS) return@read null
            GameHeader(kind, first, rematch, ByteArray(length).also { buffer.get(it) })
        }
    }

    fun decodeMove(bytes: ByteArray): GameMoveValue? {
        if (bytes.size > MAX_MOVE) return null
        return read(bytes) { buffer ->
            if ((buffer.get().toInt() and U8) != VERSION) return@read null
            val game = id(buffer) ?: return@read null
            val slot = buffer.get().toInt() and U8
            val basis = buffer.getShort().toInt() and U16
            val parent = ByteArray(GameReplay.HASH_SIZE).also { buffer.get(it) }
            val length = buffer.get().toInt() and U8
            if (slot !in GameSetup.SLOTS || basis > GameReplay.MAX_LOG || length !in 1..MAX_PAYLOAD) return@read null
            GameMoveValue(game, slot, basis, parent, ByteArray(length).also { buffer.get(it) })
        }
    }

    private fun id(buffer: ByteBuffer): MessageId? =
        MessageId.fromBytes(ByteArray(MessageId.SIZE).also { buffer.get(it) })

    /** Runs [block] over [bytes]; null on underflow or when anything is left over. */
    private fun <T> read(bytes: ByteArray, block: (ByteBuffer) -> T?): T? {
        val buffer = ByteBuffer.wrap(bytes)
        return try {
            block(buffer)?.takeIf { !buffer.hasRemaining() }
        } catch (_: BufferUnderflowException) {
            null
        }
    }
}
