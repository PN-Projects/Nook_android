package nook.core.history.buddy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.crypto.buddy.BuddyHeader
import nook.core.crypto.buddy.RecoveryCode
import nook.core.crypto.primitive.TransferChunks
import nook.core.protocol.buddy.BuddyCodec
import nook.core.protocol.buddy.BuddyDeleteReason
import nook.core.protocol.buddy.BuddyMessage
import nook.core.protocol.transfer.TransferMessage
import nook.core.storage.db.BuddyKeys
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Buddy backup hardening from the security re-review (ADR-104 amendment): what the end of a pairing leaves behind,
 * how long half-received copies stay, who may ask for a copy back, and what a partner's malformed chunk ends.
 */
@OptIn(ExperimentalCoroutinesApi::class) // advanceTimeBy, runCurrent
class BuddyHardeningTest : BuddyEngineTestBase() {
    @Test
    fun `a half-received blob of an earlier pairing does not reach a new partner`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        var chunks = 0
        wire.after = { from, message ->
            if (from == "o" && message is TransferMessage.Chunk && ++chunks == 2) wire.disconnect()
        }
        wire.connect()
        settle()
        assertNull(kept(keeper))
        assertTrue(keeper.store.settings[BuddyKeys.HELD_PENDING] != null)
        // The pairing ends (the transaction deletes what ends with it), and a new partner arrives.
        keeper.store.settings.keys.removeAll(BuddyKeys.ENDS_WITH_PAIRING.toSet())
        keeper.store.pairing = BuddyPairing("someone", PAIRED_AT + 5)
        val other = BuddyPhone("x", this, 4)
        other.store.pairing = BuddyPairing("keeper", PAIRED_AT + 5)
        val next = BuddyWire(this, other, keeper)
        next.connect()
        settle()
        assertFalse(next.frames.any { it.startsWith("k:Request") })
    }

    @Test
    fun `chunks still queued when the pairing ends never come back as a blob`() = runTest {
        // With the notice (the removal runs it first), and without it (it timed out): either way nothing is stored.
        for (notice in listOf(true, false)) {
            val (owner, keeper, wire) = phones()
            enable(owner).close()
            val queued = mutableListOf<TransferMessage.Chunk>()
            wire.tamper = { from, message ->
                if (from == "o" && message is TransferMessage.Chunk && message.index >= 1) {
                    queued += message
                    null
                } else {
                    message
                }
            }
            wire.connect()
            settle()
            assertTrue(queued.isNotEmpty())
            assertNotNull(keeper.store.settings[BuddyKeys.HELD_PENDING])
            val partial = keeper.store.settings.getValue(BuddyKeys.HELD_PARTIAL)
            if (notice) {
                val told = async { keeper.engine.beforePairingEnds() }
                settle(rounds = 2)
                assertTrue(told.await())
            }
            // The removal's transaction, then the chunks that were still on their way.
            keeper.store.settings.keys.removeAll((BuddyKeys.ENDS_WITH_PAIRING + BuddyKeys.ENDS_WITH_UNPAIR).toSet())
            keeper.store.pairing = null
            queued.forEach { keeper.engine.onTransfer(1, it) }
            settle()
            assertNull(keeper.store.settings[BuddyKeys.HELD_BLOB])
            assertNull(keeper.store.settings[BuddyKeys.HELD_FILE])
            assertTrue(keeper.store.files.values.none { it.id == BuddyEngine.KEPT_ID })
            if (!notice) assertFalse(partial in keeper.store.partials)
            assertNull(keeper.engine.status.value.kept)
        }
    }

    @Test
    fun `a half-received blob is shredded after the silence limit even with no whole one kept`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        var chunks = 0
        wire.after = { from, message ->
            if (from == "o" && message is TransferMessage.Chunk && ++chunks == 2) wire.disconnect()
        }
        wire.connect()
        settle()
        assertNull(kept(keeper))
        val partial = keeper.store.settings.getValue(BuddyKeys.HELD_PARTIAL)

        advanceTimeBy(BuddyEngine.KEEPER_SILENCE_MILLIS - DAY_MILLIS)
        keeper.engine.refresh()
        settle()
        assertNotNull(keeper.store.settings[BuddyKeys.HELD_PENDING])

        advanceTimeBy(2 * DAY_MILLIS)
        keeper.engine.refresh()
        settle()
        assertNull(keeper.store.settings[BuddyKeys.HELD_PENDING])
        assertNull(keeper.store.settings[BuddyKeys.HELD_PARTIAL])
        assertFalse(partial in keeper.store.partials)
    }

    @Test
    fun `a delete from a new partner leaves the orphan of an earlier pairing`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        wire.connect()
        settle()
        val orphan = kept(keeper)!!
        wire.disconnect()
        keeper.store.pairing = BuddyPairing("someone", PAIRED_AT + 1)
        val other = BuddyPhone("x", this, 4)
        other.store.pairing = BuddyPairing("keeper", PAIRED_AT + 1)
        val next = BuddyWire(this, other, keeper)
        next.connect()
        settle()
        assertTrue(keeper.engine.status.value.kept!!.orphaned)

        next.inject(keeper, encoded(BuddyMessage.Delete(BuddyDeleteReason.OwnerTurnedOff)))
        settle()
        assertEquals(orphan.hash, kept(keeper)?.hash)
        assertTrue(keeper.store.settings.getValue(BuddyKeys.HELD_FILE) in keeper.store.files)
    }

    @Test
    fun `a backup given back reaches only someone who proves the recovery code`() = runTest {
        val (owner, keeper, wire) = phones()
        val code = enable(owner)
        wire.connect()
        settle()
        wire.disconnect()
        // The keeper pairs with someone else and gives the orphan back (by mistake, or talked into it).
        keeper.store.pairing = BuddyPairing("stranger", PAIRED_AT + 1)
        val stranger = BuddyPhone("x", this, 4)
        stranger.store.pairing = BuddyPairing("keeper", PAIRED_AT + 1)
        val next = BuddyWire(this, stranger, keeper)
        next.connect()
        settle()
        assertTrue(keeper.engine.giveBack() is Outcome.Success)
        settle()
        assertTrue(stranger.engine.status.value.fetch is BuddyFetch.Available)

        val guess = RecoveryCode.generate(SeededRandomSource(77))
        assertTrue(askBack(stranger, guess) is Outcome.Success)
        settle()
        assertTrue((stranger.engine.status.value.fetch as BuddyFetch.Available).wrongCode)
        // A flood of made-up tokens: answered a bounded number of times a session, and never with the blob.
        repeat(BuddyEngine.MAX_FETCH_DENIALS * 3) { n ->
            next.inject(keeper, encoded(BuddyMessage.Fetch(ByteArray(32) { (it + n).toByte() })))
        }
        settle()
        assertEquals(BuddyEngine.MAX_FETCH_DENIALS, next.messages("k").count { it.endsWith("Denied") })
        assertFalse(next.messages("k").any { it.startsWith("k:Offer") })
        assertFalse(next.frames.any { it == "k:Chunk" })
        assertTrue(stranger.store.files.values.none { it.id == BuddyEngine.FETCHED_ID })

        // Only the code opens the way (here typed on the same phone, in a new session).
        next.disconnect()
        next.connect()
        settle()
        assertTrue(askBack(stranger, code) is Outcome.Success)
        settle()
        assertTrue(stranger.engine.status.value.fetch is BuddyFetch.Ready)
        code.close()
        guess.close()
    }

    @Test
    fun `a chunk of the wrong length from the partner drops the item instead of retrying it`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        wire.tamper = { from, message ->
            if (from == "o" && message is TransferMessage.Chunk && message.index == 1L) {
                // Authentic (sealed under the offer's key) but of the wrong length: only the partner can send it.
                val sealed = transferKey(owner).use {
                    (TransferChunks.seal(it, message.id.bytes, 1, message.last, ByteArray(10)) as Outcome.Success).value
                }
                TransferMessage.Chunk(message.id, message.index, message.last, sealed)
            } else {
                message
            }
        }
        wire.connect()
        settle()
        assertNull(kept(keeper))
        assertTrue(wire.frames.contains("k:Abort"))
        assertNull(keeper.store.settings[BuddyKeys.HELD_PENDING])
        assertTrue(keeper.store.partials.isEmpty())
        assertTrue((owner.engine.status.value.own as BuddyOwn.On).refused)
        val requests = wire.frames.count { it == "k:Request" }
        repeat(5) {
            advanceTimeBy(BuddyEngine.STALL_MILLIS)
            runCurrent()
        }
        assertEquals(requests, wire.frames.count { it == "k:Request" })
    }

    @Test
    fun `a removal while storage is locked is compared at the next refresh`() = runTest {
        val (owner, _, wire) = phones()
        enable(owner).close()
        wire.connect()
        settle()
        val firstName = owner.store.settings.getValue(BuddyKeys.OWN_FILE)
        wire.disconnect()
        settle()

        owner.store.library.clear()
        owner.store.memberships.clear()
        owner.store.locked = true
        owner.engine.contentRemoved()
        settle()
        owner.store.locked = false
        assertNotNull(own(owner))

        // Unlocking refreshes the engine: the removal it could not read is handled now.
        owner.engine.refresh()
        settle()
        assertNull(own(owner))
        assertFalse(firstName in owner.store.files)
    }

    @Test
    fun `the wire's header size is the blob header's`() {
        assertEquals(BuddyHeader.SIZE, BuddyCodec.HEADER_SIZE)
    }

    @Test
    fun `a fetch that can no longer happen forgets the wish and its sealed key`() = runTest {
        val (owner, keeper, wire) = phones()
        val code = enable(owner)
        wire.connect()
        settle()
        wire.disconnect()
        keeper.store.pairing = BuddyPairing("stranger", PAIRED_AT + 1)
        val asker = BuddyPhone("x", this, 4)
        asker.store.pairing = BuddyPairing("keeper", PAIRED_AT + 1)
        val next = BuddyWire(this, asker, keeper)
        next.connect()
        settle()
        assertTrue(keeper.engine.giveBack() is Outcome.Success)
        settle()
        assertTrue(asker.engine.status.value.fetch is BuddyFetch.Available)
        // The asker's Fetch is lost, so nothing is fetching or fetched when the keeper's answer comes.
        next.lose = { from, _ -> from == "x" }
        // The keeper's delete first: "nothing here" also forgets the described header, so no code can be typed after.
        val answers = listOf(
            BuddyMessage.Delete(BuddyDeleteReason.KeeperDeleted),
            BuddyMessage.Have(null, refused = false),
        )
        for (answer in answers) {
            assertTrue(askBack(asker, code) is Outcome.Success)
            settle()
            assertNotNull(asker.store.settings[BuddyKeys.FETCH_KEY])
            assertNotNull(asker.store.settings[BuddyKeys.FETCH_WANTED])
            next.inject(asker, encoded(answer))
            settle()
            assertNull("$answer", asker.store.settings[BuddyKeys.FETCH_KEY])
            assertNull("$answer", asker.store.settings[BuddyKeys.FETCH_WANTED])
        }

        // A pairing that is ending is asked for nothing, whatever is typed (third review). A new session first: the
        // keeper describes its blob again, so a code can be typed.
        next.lose = { _, _ -> false }
        next.disconnect()
        next.connect()
        settle()
        assertTrue(asker.engine.status.value.fetch is BuddyFetch.Available)
        val told = async { asker.engine.beforePairingEnds() }
        settle(rounds = 2)
        told.await()
        val fetches = next.messages("x").count { it.startsWith("x:Fetch") }
        assertTrue(fetches > 0)
        assertTrue(askBack(asker, code) is Outcome.Success)
        settle()
        assertEquals(fetches, next.messages("x").count { it.startsWith("x:Fetch") })
        code.close()
    }

    @Test
    fun `a session that comes up while the pairing is ending neither offers nor receives`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        var chunks = 0
        wire.after = { from, message ->
            if (from == "o" && message is TransferMessage.Chunk && ++chunks == 2) wire.disconnect()
        }
        wire.connect()
        settle()
        wire.after = { _, _ -> }
        assertNotNull(keeper.store.settings[BuddyKeys.HELD_PENDING])

        // Both phones were told the pairing ends; apart, so neither notice reached the other.
        val ownerTold = async { owner.engine.beforePairingEnds() }
        val keeperTold = async { keeper.engine.beforePairingEnds() }
        advanceTimeBy(BuddyEngine.PAIRING_END_NOTICE_MILLIS + SETTLE_MILLIS)
        runCurrent()
        assertFalse(ownerTold.await())
        keeperTold.await()
        // A new session comes up before the pairing-end transaction runs.
        val sent = wire.trace.size
        val framed = wire.frames.size
        wire.connect()
        settle()
        val later = wire.trace.drop(sent)
        val laterFrames = wire.frames.drop(framed)
        assertFalse(later.toString(), later.any { it.startsWith("o:Offer") })
        assertFalse(laterFrames.toString(), laterFrames.any { it == "k:Request" || it == "o:Chunk" })
        assertNull(kept(keeper))

        // A refresh that still reads the pairing keeps it ending; the first one after the pairing is gone clears it.
        owner.engine.refresh()
        settle()
        assertFalse(wire.trace.drop(sent).any { it.startsWith("o:Offer") })
        wire.disconnect()
        owner.store.pairing = null
        owner.engine.refresh()
        settle()
        owner.store.pairing = BuddyPairing("keeper", PAIRED_AT + 9)
        val resumed = wire.trace.size
        wire.connect()
        settle()
        assertTrue(wire.trace.drop(resumed).any { it.startsWith("o:OfferKeep") })
    }
}
