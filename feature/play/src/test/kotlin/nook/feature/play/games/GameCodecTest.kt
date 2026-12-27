package nook.feature.play.games

import nook.core.games.CommitReveal
import nook.core.games.GameRegistry
import nook.core.games.GameReplay
import nook.core.games.GameSetup
import nook.core.games.LoggedMove
import nook.core.games.TicTacToe
import nook.core.games.TicTacToeState
import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The games' value bytes and the openings row (ADR-099, PROTOCOL.md section 12.5): golden bytes, round trips, every
 * truncation and trailing byte refused, random input never throws; and [GameTables]: slots from the authenticated
 * author, a forged slot claim refused, rematch winners, and the finished-game bound.
 */
class GameCodecTest {
    private val game = requireNotNull(MessageId.fromBytes(ByteArray(16) { (it + 1).toByte() }))

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun `header golden bytes and round trip`() {
        val plain = GameCodec.encodeHeader(GameHeader(1, 0, null, ByteArray(0)))
        assertEquals("0101000000", hex(plain))
        val rematch = GameCodec.encodeHeader(GameHeader(2, 1, game, byteArrayOf(0, 7, 0, 9)))
        assertEquals("010201" + "01" + hex(game.bytes) + "04" + "00070009", hex(rematch))
        val back = requireNotNull(GameCodec.decodeHeader(rematch))
        assertEquals(2, back.kind)
        assertEquals(1, back.first)
        assertEquals(game, back.rematchOf)
        assertEquals("00070009", hex(back.params))
    }

    @Test
    fun `move golden bytes and round trip`() {
        val parent = ByteArray(GameReplay.HASH_SIZE) { 0x22 }
        val bytes = GameCodec.encodeMove(GameMoveValue(game, 1, 3, parent, byteArrayOf(4)))
        assertEquals("01" + hex(game.bytes) + "01" + "0003" + hex(parent) + "01" + "04", hex(bytes))
        val back = requireNotNull(GameCodec.decodeMove(bytes))
        assertEquals(game, back.game)
        assertEquals(1, back.slot)
        assertEquals(3, back.basis)
        assertEquals(hex(parent), hex(back.parent))
        assertEquals("04", hex(back.payload))
    }

    @Test
    fun `every truncation, trailing byte and bad field is refused`() {
        val header = GameCodec.encodeHeader(GameHeader(2, 1, game, byteArrayOf(0, 7)))
        val move = GameCodec.encodeMove(GameMoveValue(game, 0, 0, ByteArray(32), byteArrayOf(1, 2)))
        for (cut in 0 until header.size) assertNull(GameCodec.decodeHeader(header.copyOf(cut)))
        for (cut in 0 until move.size) assertNull(GameCodec.decodeMove(move.copyOf(cut)))
        assertNull(GameCodec.decodeHeader(header + 0))
        assertNull(GameCodec.decodeMove(move + 0))
        assertNull(GameCodec.decodeHeader(header.copyOf().also { it[0] = 2 }))
        assertNull(GameCodec.decodeHeader(header.copyOf().also { it[1] = 0 }))
        assertNull(GameCodec.decodeHeader(header.copyOf().also { it[2] = 2 }))
        assertNull(GameCodec.decodeHeader(header.copyOf().also { it[3] = 3 }))
        assertNull(GameCodec.decodeMove(move.copyOf().also { it[17] = 2 }))
        assertNull(GameCodec.decodeMove(move.copyOf().also { it[18] = 1 }))
        assertNull(GameCodec.decodeMove(move.copyOf().also { it[52] = 0 }))
    }

    @Test
    fun `random input never throws`() {
        val random = Random(3)
        repeat(20_000) {
            val bytes = random.nextBytes(random.nextInt(130))
            GameCodec.decodeHeader(bytes)
            GameCodec.decodeMove(bytes)
            GameOpeningCodec.decode(java.util.Base64.getEncoder().encodeToString(bytes))
        }
        assertTrue(GameOpeningCodec.decode("not base64 !").isEmpty())
        assertTrue(GameOpeningCodec.decode(null).isEmpty())
    }

    @Test
    fun `openings round trip and are bounded`() {
        val nonce = ByteArray(CommitReveal.NONCE_SIZE) { 5 }
        val openings = (0 until GameOpeningCodec.MAX_OPENINGS + 5).map {
            GameOpening(game, it % 10, nonce, it % 2, revealed = it % 3 == 0)
        }
        val back = GameOpeningCodec.decode(GameOpeningCodec.encode(openings))
        assertEquals(GameOpeningCodec.MAX_OPENINGS, back.size)
        assertEquals(openings.last().round, back.last().round)
        assertEquals(openings.takeLast(back.size).map { it.revealed }, back.map { it.revealed })
        assertEquals(hex(nonce), hex(back.first().nonce))
    }

    @Test
    fun `an openings row with unknown flags or another version is refused`() {
        val nonce = ByteArray(CommitReveal.NONCE_SIZE) { 5 }
        val row = java.util.Base64.getDecoder().decode(
            GameOpeningCodec.encode(listOf(GameOpening(game, 1, nonce, 1, revealed = true))),
        )
        assertTrue(GameOpeningCodec.decode(java.util.Base64.getEncoder().encodeToString(row)).single().revealed)
        // Bit 1 alone is a guess record (ADR-120 amendment A); both bits, or any other bit, are refused.
        listOf(3, 4).forEach { bad ->
            val flags = row.copyOf().also { it[it.size - 1] = bad.toByte() }
            assertTrue(GameOpeningCodec.decode(java.util.Base64.getEncoder().encodeToString(flags)).isEmpty())
        }
        val version = row.copyOf().also { it[0] = 1 }
        assertTrue(GameOpeningCodec.decode(java.util.Base64.getEncoder().encodeToString(version)).isEmpty())
    }

    @Test
    fun `only the newest headers count, and a window is reported`() {
        val items = (1..GameTables.MAX_GAMES + 1).map { header(it, byPartner = false) }
        val table = build(items)
        assertTrue(table.windowed)
        assertNull(table.game(idOf(1)))
        assertNotNull(table.game(idOf(GameTables.MAX_GAMES + 1)))
        assertEquals(idOf(GameTables.MAX_GAMES + 1), table.games.first().id)
    }

    private fun header(id: Int, byPartner: Boolean, rematchOf: MessageId? = null) = GameItem.Header(
        idOf(id),
        byPartner,
        GameHeader(TicTacToe.kind, 0, rematchOf, ByteArray(0)),
    )

    private fun idOf(n: Int): MessageId =
        requireNotNull(MessageId.fromBytes(ByteArray(16).also { it[15] = n.toByte() }))

    private fun moveId(game: Int, index: Int): MessageId = requireNotNull(
        MessageId.fromBytes(
            ByteArray(16).also {
                it[13] = 1
                it[14] = game.toByte()
                it[15] = index.toByte()
            },
        ),
    )

    private fun build(items: List<GameItem>): GameTable {
        val headers = items.filterIsInstance<GameItem.Header>().mapTo(HashSet()) { it.id }
        return GameTables.build(items, headers, GameRegistry.standard, truncated = false)
    }

    @Test
    fun `slots come from the authenticated author and a forged claim is refused`() {
        val partnerGame = header(1, byPartner = true)
        val start = GameReplay.start(TicTacToe, GameSetup(idOf(1).bytes, 0, ByteArray(0)))!!
        // The partner created the game (slot 0 for them, 1 for this phone) and moves first.
        val theirs = GameItem.Move(idOf(2), true, GameMoveValue(idOf(1), 0, 0, start.hash, TicTacToe.move(4)))
        val table = build(listOf(partnerGame, theirs))
        val view = table.games.single()
        assertEquals(1, view.me)
        // Their mark (slot 0's) is on the board.
        assertEquals(1, (view.replayed.state as TicTacToeState).at(4))
        // A value this phone wrote but claiming the partner's slot (an overwritten move) is refused.
        val forged = GameItem.Move(idOf(3), false, GameMoveValue(idOf(1), 0, 0, start.hash, TicTacToe.move(0)))
        val refused = build(listOf(partnerGame, forged)).games.single().replayed
        assertEquals(0, refused.count)
        assertTrue(refused.troubled)
    }

    @Test
    fun `the smallest rematch wins, the other is superseded and removed by its creator`() {
        val old = header(1, byPartner = false)
        val mine = header(9, byPartner = false, rematchOf = idOf(1))
        val theirs = header(5, byPartner = true, rematchOf = idOf(1))
        val table = build(listOf(old, mine, theirs))
        assertEquals(idOf(5), table.game(idOf(1))!!.rematch)
        assertTrue(table.game(idOf(9))!!.superseded)
        assertTrue(idOf(9) in table.removals)
        assertTrue(table.visible.none { it.id == idOf(9) })
        // On the partner's phone the roles flip, and the result is the same.
        val other = build(
            listOf(header(1, true), header(9, true, idOf(1)), header(5, false, idOf(1))),
        )
        assertEquals(idOf(5), other.game(idOf(1))!!.rematch)
        assertTrue(idOf(9) !in other.removals)
    }

    @Test
    fun `orphan moves are swept unless the read was truncated, and unknown kinds are skipped`() {
        val orphan = GameItem.Move(idOf(7), true, GameMoveValue(idOf(6), 0, 0, ByteArray(32), TicTacToe.move(0)))
        assertEquals(listOf(idOf(7)), build(listOf(orphan)).removals)
        val truncated = GameTables.build(listOf(orphan), emptySet(), GameRegistry.standard, truncated = true)
        assertTrue(truncated.removals.isEmpty())
        // A header this build cannot read still protects its moves.
        val kept = GameTables.build(listOf(orphan), setOf(idOf(6)), GameRegistry.standard, truncated = false)
        assertTrue(kept.removals.isEmpty())
        val unknown = GameItem.Header(idOf(8), false, GameHeader(200, 0, null, ByteArray(0)))
        assertTrue(build(listOf(unknown)).games.isEmpty())
    }

    @Test
    fun `finished games beyond the bound are removed, oldest first`() {
        val items = ArrayList<GameItem>()
        val count = GameTables.KEEP_FINISHED + 3
        for (g in 1..count) {
            items += header(g, byPartner = false)
            // A draw: nine moves alternate from slot 0.
            var replay = GameReplay.start(TicTacToe, GameSetup(idOf(g).bytes, 0, ByteArray(0)))!!
            val log = ArrayList<LoggedMove>()
            listOf(0, 1, 2, 4, 3, 5, 7, 6, 8).forEachIndexed { i, cell ->
                val key = moveId(g, i)
                val value = GameMoveValue(idOf(g), i % 2, i, replay.hash, TicTacToe.move(cell))
                items += GameItem.Move(key, i % 2 == 1, value)
                log += LoggedMove(key.bytes, i % 2, i, replay.hash, TicTacToe.move(cell))
                replay = GameReplay.replay(TicTacToe, GameSetup(idOf(g).bytes, 0, ByteArray(0)), log)!!
            }
        }
        val table = build(items)
        assertTrue(table.games.all { it.finished })
        val removedHeaders = table.removals.filter { id -> table.games.any { it.id == id } }
        assertEquals((1..3).map(::idOf), removedHeaders.sorted())
        assertNotNull(table.game(idOf(count)))
    }
}
