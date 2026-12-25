package nook.feature.play.games

import nook.core.common.result.Outcome
import nook.core.games.CommitReveal
import nook.core.games.WouldYouRather
import nook.core.protocol.chat.MessageId
import nook.core.storage.StorageSession
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.SharedSettingKeys
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.util.Base64

/**
 * The secret half of one of this phone's commitments (ADR-099): the [nonce] and [pick] behind its commitment in
 * [round] of [game]. Kept only on this phone until revealed, never shared as such.
 */
class GameOpening(val game: MessageId, val round: Int, nonce: ByteArray, val pick: Int) {
    private val nonceBytes = nonce.copyOf()

    val nonce: ByteArray get() = nonceBytes.copyOf()

    override fun toString(): String = "GameOpening(redacted)"
}

/** Where [GameOpening]s are kept. STORAGE_LOCKED while storage is locked. */
interface GameOpeningStore {
    suspend fun load(): Outcome<List<GameOpening>>

    suspend fun save(openings: List<GameOpening>): Outcome<Unit>
}

/**
 * One row of the encrypted settings table (SQLCipher), pairing-scoped ([SharedSettingKeys.GAME_OPENINGS]): an
 * unpairing deletes it. One primary-key read to load, one upsert to save.
 */
class RoomGameOpeningStore(private val session: StorageSession) : GameOpeningStore {
    override suspend fun load(): Outcome<List<GameOpening>> = session.withStorage { storage ->
        GameOpeningCodec.decode(storage.database.settingDao().get(SharedSettingKeys.GAME_OPENINGS))
    }

    override suspend fun save(openings: List<GameOpening>): Outcome<Unit> = session.withStorage { storage ->
        val row = SettingEntity(SharedSettingKeys.GAME_OPENINGS, GameOpeningCodec.encode(openings))
        storage.database.settingDao().put(row)
    }
}

/**
 * The openings row: base64 of version 1, a count (u8, at most [MAX_OPENINGS]), then per opening game (16), round
 * (u8), nonce (32) and pick (u8, 0 or 1). [decode] is total: a missing or broken row gives no openings (a pick then
 * cannot be revealed and its round waits, never shows wrongly). O(n) in the row length.
 */
object GameOpeningCodec {
    /** Openings kept: one per round in progress, for every game this phone may have going. */
    const val MAX_OPENINGS = 2 * GameTables.MAX_ACTIVE * 2
    private const val VERSION = 1
    private const val U8 = 0xFF
    private const val ENTRY = 16 + 1 + CommitReveal.NONCE_SIZE + 1

    fun encode(openings: List<GameOpening>): String {
        val kept = openings.takeLast(MAX_OPENINGS)
        val buffer = ByteBuffer.allocate(2 + kept.size * ENTRY)
        buffer.put(VERSION.toByte()).put(kept.size.toByte())
        kept.forEach { o ->
            buffer.put(o.game.bytes).put(o.round.toByte()).put(o.nonce).put(o.pick.toByte())
        }
        return Base64.getEncoder().encodeToString(buffer.array())
    }

    fun decode(text: String?): List<GameOpening> {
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

    private fun read(buffer: ByteBuffer): List<GameOpening>? {
        if ((buffer.get().toInt() and U8) != VERSION) return null
        val count = buffer.get().toInt() and U8
        if (count > MAX_OPENINGS) return null
        val openings = ArrayList<GameOpening>(count)
        repeat(count) {
            val game = MessageId.fromBytes(ByteArray(MessageId.SIZE).also { buffer.get(it) }) ?: return null
            val round = buffer.get().toInt() and U8
            val nonce = ByteArray(CommitReveal.NONCE_SIZE).also { buffer.get(it) }
            val pick = buffer.get().toInt() and U8
            if (round >= WouldYouRather.MAX_ROUNDS || pick !in 0..1) return null
            openings += GameOpening(game, round, nonce, pick)
        }
        return openings.takeIf { !buffer.hasRemaining() }
    }
}
