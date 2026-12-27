package nook.feature.play.games

import nook.core.common.result.Outcome
import nook.core.games.CommitReveal
import nook.core.games.SealedGame
import nook.core.protocol.chat.MessageId
import nook.core.storage.StorageSession
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.SharedSettingKeys
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.util.Base64

/**
 * This phone's durable record of its latest sealed step in [game] (ADR-099, ADR-120). Usually the secret half of one
 * of its commitments: the [nonce] and [secret] behind its commitment in [round] (a pick, an answer and a guess, or a
 * lie's position), never shared as such before it is revealed, and kept after its reveal ([revealed]) until the game
 * is removed, so a reveal removed or overwritten by a modified partner build is noticed and never written a second
 * time.
 *
 * Or, when [isGuess], the record of a "Two truths and a lie" guess this phone made ([guessed]): the [pick] it guessed
 * in [round] and the partner's [commitment] it guessed against. A guess is a plain move, so without this record a
 * modified teller build could remove the guess and its own commitment, commit again to another lie and have the round
 * played again without this phone noticing (ADR-120 amendment A).
 *
 * One record is kept per game, for the latest round this phone committed or guessed in: a later record supersedes an
 * earlier one, because replay going back before the later round is itself tampering ([GameTables.tampered]).
 */
class GameOpening(
    val game: MessageId,
    val round: Int,
    nonce: ByteArray,
    secret: ByteArray,
    val revealed: Boolean = false,
    /** A guess record ([guessed]): [nonce] holds the commitment guessed against and [secret] the pick. */
    val isGuess: Boolean = false,
) {
    private val nonceBytes = nonce.copyOf()
    private val secretBytes = secret.copyOf()

    init {
        require(!(revealed && isGuess)) { "Invariant: a guess record is never revealed" }
    }

    /** A one-byte secret (a pick): the form of "Would you rather" (ADR-099). */
    constructor(game: MessageId, round: Int, nonce: ByteArray, pick: Int, revealed: Boolean = false) :
        this(game, round, nonce, byteArrayOf(pick.toByte()), revealed)

    val nonce: ByteArray get() = nonceBytes.copyOf()

    val secret: ByteArray get() = secretBytes.copyOf()

    /** The first byte of the secret: the pick of a one-byte secret, or the pick of a guess record. */
    val pick: Int get() = if (secretBytes.isEmpty()) -1 else secretBytes[0].toInt() and BYTE

    /** The partner's commitment a guess record was made against; null for an opening. */
    val commitment: ByteArray? get() = if (isGuess) nonceBytes.copyOf() else null

    /** This opening once its reveal is written. Never called for a guess record. */
    fun asRevealed(): GameOpening = GameOpening(game, round, nonceBytes, secretBytes, revealed = true)

    override fun toString(): String = "GameOpening(redacted)"

    companion object {
        private const val BYTE = 0xFF

        /** The record of a guess of [pick] in [round] of [game], made against the partner's [commitment]. */
        fun guessed(game: MessageId, round: Int, pick: Int, commitment: ByteArray): GameOpening {
            require(commitment.size == CommitReveal.SIZE && pick in 0..BYTE) { "Invariant: guess record" }
            return GameOpening(game, round, commitment, byteArrayOf(pick.toByte()), isGuess = true)
        }
    }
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
 * The openings row: base64 of version 3, a count (u8, at most [MAX_OPENINGS]), then per opening game (16), round
 * (u8, below [SealedGame.MAX_ROUNDS]), nonce (32), secret length (u8, 1 to [SealedGame.MAX_SECRET]), secret and flags
 * (u8: bit 0 revealed, bit 1 a guess record whose 32 bytes are the commitment guessed against and whose secret is the
 * pick, never both bits, other bits zero; [GameOpening.isGuess]). Version 2 rows (ADR-099: a one-byte pick in place
 * of the length and secret, bit 0 only) are still read, so an update keeps the openings of games in progress.
 * [decode] is total: a missing, broken or other-version row gives no openings (a secret then cannot be revealed and its
 * round waits, never shows wrongly).
 * O(n) in the row length.
 */
object GameOpeningCodec {
    /** Openings kept: one per game the table can hold ([GameTables.MAX_GAMES]). */
    const val MAX_OPENINGS = GameTables.MAX_GAMES
    private const val VERSION_PICK = 2
    private const val VERSION = 3
    private const val U8 = 0xFF
    private const val FLAG_REVEALED = 1
    private const val FLAG_GUESS = 2
    private const val FIXED = 16 + 1 + CommitReveal.NONCE_SIZE + 1 + 1

    fun encode(openings: List<GameOpening>): String {
        val kept = openings.takeLast(MAX_OPENINGS)
        val buffer = ByteBuffer.allocate(2 + kept.sumOf { FIXED + it.secret.size })
        buffer.put(VERSION.toByte()).put(kept.size.toByte())
        kept.forEach { o ->
            val secret = o.secret
            require(secret.size in 1..SealedGame.MAX_SECRET) { "Invariant: secret" }
            val flags = (if (o.revealed) FLAG_REVEALED else 0) or (if (o.isGuess) FLAG_GUESS else 0)
            buffer.put(o.game.bytes).put(o.round.toByte()).put(o.nonce)
            buffer.put(secret.size.toByte()).put(secret).put(flags.toByte())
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
        val version = buffer.get().toInt() and U8
        if (version != VERSION && version != VERSION_PICK) return null
        val count = buffer.get().toInt() and U8
        if (count > MAX_OPENINGS) return null
        val openings = ArrayList<GameOpening>(count)
        repeat(count) {
            val game = MessageId.fromBytes(ByteArray(MessageId.SIZE).also { buffer.get(it) }) ?: return null
            val round = buffer.get().toInt() and U8
            val nonce = ByteArray(CommitReveal.NONCE_SIZE).also { buffer.get(it) }
            val secret = if (version == VERSION_PICK) pick(buffer) else secret(buffer)
            val flags = buffer.get().toInt() and U8
            // Version 2 rows know only bit 0; version 3 rows bit 0 or bit 1, never both.
            val known = when (version) {
                VERSION_PICK -> flags == 0 || flags == FLAG_REVEALED
                else -> flags == 0 || flags == FLAG_REVEALED || flags == FLAG_GUESS
            }
            if (secret == null || round >= SealedGame.MAX_ROUNDS || !known) return null
            openings += GameOpening(
                game,
                round,
                nonce,
                secret,
                revealed = flags == FLAG_REVEALED,
                isGuess = flags == FLAG_GUESS,
            )
        }
        return openings.takeIf { !buffer.hasRemaining() }
    }

    /** A version 2 pick: one byte, 0 or 1. */
    private fun pick(buffer: ByteBuffer): ByteArray? = (buffer.get().toInt() and U8).takeIf { it in 0..1 }
        ?.let { byteArrayOf(it.toByte()) }

    /** A version 3 secret: its length, then its bytes. */
    private fun secret(buffer: ByteBuffer): ByteArray? {
        val length = buffer.get().toInt() and U8
        if (length !in 1..SealedGame.MAX_SECRET) return null
        return ByteArray(length).also { buffer.get(it) }
    }
}
