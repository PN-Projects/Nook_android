package nook.core.history.buddy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.buddy.BuddyHeader
import nook.core.crypto.buddy.RecoveryCode
import nook.core.protocol.buddy.BuddyCodec
import nook.core.protocol.buddy.BuddyMessage
import nook.core.protocol.buddy.BuddyPurpose
import nook.core.protocol.chat.MessageId
import nook.core.protocol.transfer.TransferCodec
import nook.core.protocol.transfer.TransferMessage
import nook.core.storage.db.BuddyKeys
import nook.core.storage.db.ChatSettingKeys
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Buddy backup between two phones (ADR-104): the owner's blob is kept on the partner's phone as opaque bytes, replaced
 * only by a whole, hash-verified newer one, returned to the owner's new phone and opened only with the code.
 */
@OptIn(ExperimentalCoroutinesApi::class) // advanceTimeBy, runCurrent
class BuddyEngineTest : BuddyEngineTestBase() {
    @Test
    fun `the partner keeps the blob, can never open it, and returns it to the owner's new phone`() = runTest {
        val (owner, keeper, wire) = phones()
        val code = enable(owner)
        wire.connect()
        settle()

        val blob = own(owner)!!
        assertEquals(blob.hash, kept(keeper)?.hash)
        assertEquals(blob.size, keeper.engine.status.value.kept?.size)
        val status = owner.engine.status.value.own as BuddyOwn.On
        assertTrue(status.partnerKeeps)
        assertEquals(listOf("o:OfferKeep"), wire.messages("o").filter { it.startsWith("o:Offer") })

        // The keeper holds opaque bytes: no key, no sticker run, no setting in them; only the return check the Keep
        // offer carried and the header copied verbatim.
        assertTrue(keeper.store.buddyKeysOpened.isEmpty())
        val ownState = OwnState.parse(owner.store.settings[BuddyKeys.OWN_STATE]) as OwnState.On
        assertEquals(ownState.check, kept(keeper)?.check)
        assertNull(keeper.store.settings[BuddyKeys.OWN_STATE])
        val keptBytes = keeper.store.files.getValue(keeper.store.settings.getValue(BuddyKeys.HELD_FILE)).bytes
        assertFalse(contains(keptBytes, sticker.copyOfRange(2_000, 2_032)))
        val ownBytes = owner.store.files.getValue(owner.store.settings.getValue(BuddyKeys.OWN_FILE)).bytes
        assertArrayEquals(ownBytes, keptBytes)
        assertArrayEquals(ownBytes.copyOf(BuddyHeader.SIZE), kept(keeper)?.header)
        // The copy is the keeper's own vault file, bound to the keeper's id.
        val keptFile = keeper.store.files.getValue(keeper.store.settings.getValue(BuddyKeys.HELD_FILE))
        assertEquals(BuddyEngine.KEPT_ID, keptFile.id)

        // The owner's phone is lost; the new phone is paired again (the same relationship keeps its pairing time).
        wire.disconnect()
        settle()
        val fresh = BuddyPhone("n", this, 3)
        fresh.store.pairing = BuddyPairing("keeper", PAIRED_AT)
        fresh.store.settings[ChatSettingKeys.MEDIA_PAUSED] = "1"
        val again = BuddyWire(this, fresh, keeper)
        again.connect()
        settle()
        assertEquals(BuddyFetch.Available(blob.size, kept(keeper)!!.at), fresh.engine.status.value.fetch)
        // The Have carried the blob's header, which the new phone needs to derive the return token.
        val described = PartnerView.parse(fresh.store.settings[BuddyKeys.OWN_PARTNER]).header
        assertArrayEquals(ownBytes.copyOf(BuddyHeader.SIZE), described)

        // A wrong code: the keeper does not return the blob (security re-review M5), and nothing is fetched.
        val wrong = RecoveryCode.generate(SeededRandomSource(99))
        assertTrue(askBack(fresh, wrong) is Outcome.Success)
        settle()
        assertFalse(again.messages("k").contains("k:OfferReturn"))
        assertTrue(again.messages("k").contains("k:HaveHeldDenied"))
        val denied = BuddyFetch.Available(blob.size, kept(keeper)!!.at, wrongCode = true)
        assertEquals(denied, fresh.engine.status.value.fetch)
        assertNull(fresh.store.settings[BuddyKeys.FETCH_KEY])
        assertNull(fresh.store.settings[BuddyKeys.FETCH_WANTED])
        assertTrue(fresh.store.library.isEmpty())

        assertTrue(askBack(fresh, code) is Outcome.Success)
        settle()
        assertEquals(BuddyFetch.Ready(blob.size), fresh.engine.status.value.fetch)
        assertTrue(again.messages("k").contains("k:OfferReturn"))

        // The code was typed once: the key it derived opens the fetched copy.
        val merged = fresh.engine.restore()
        assertEquals(BuddyMerged(settings = 1, stickers = 1, packs = 1, skipped = 0), (merged as Outcome.Success).value)
        assertEquals("1", fresh.store.settings[ChatSettingKeys.AUTO_ACCEPT_MEDIA])
        assertNull(fresh.store.settings["lock.pin"])
        assertEquals(1, fresh.store.library.size)
        settle()
        assertEquals(BuddyFetch.None, fresh.engine.status.value.fetch)
        assertNull(fresh.store.settings[BuddyKeys.FETCH_FILE])
        // The keeper still keeps it: the owner may need it again.
        assertEquals(blob.hash, kept(keeper)?.hash)
        assertNull(fresh.store.settings[BuddyKeys.FETCH_KEY])
        code.close()
        wrong.close()
    }

    @Test
    fun `a cut or corrupt transfer keeps the old blob until a whole new one is verified`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        wire.connect()
        settle()
        val first = kept(keeper)!!
        val firstName = keeper.store.settings.getValue(BuddyKeys.HELD_FILE)
        val firstBytes = keeper.store.files.getValue(firstName).bytes.copyOf()

        // A new sticker and a change of parts: the next blob is built at once and offered.
        owner.store.addSticker(BuddyStickers.record(other), other)
        var chunks = 0
        wire.after = { from, message ->
            if (from == "o" && message is TransferMessage.Chunk && ++chunks == 2) wire.disconnect()
        }
        assertTrue(owner.engine.setParts(BuddyLimits.ALL_PARTS) is Outcome.Success)
        settle()
        val second = own(owner)!!
        assertNotEquals(first.hash, second.hash)
        // Cut after two chunks: the kept blob is the old one, whole.
        assertEquals(first.hash, kept(keeper)?.hash)
        assertArrayEquals(firstBytes, keeper.store.files.getValue(firstName).bytes)
        assertTrue(keeper.store.settings[BuddyKeys.HELD_PENDING] != null)

        // A corrupted chunk on the resumed transfer: the item is dropped, the old blob stays.
        wire.after = { _, _ -> }
        wire.tamper = { from, message ->
            if (from == "o" && message is TransferMessage.Chunk && message.index == 3L) {
                val sealed = message.sealed.also { it[0] = (it[0] + 1).toByte() }
                TransferMessage.Chunk(message.id, message.index, message.last, sealed)
            } else {
                message
            }
        }
        wire.connect()
        settle()
        assertEquals(first.hash, kept(keeper)?.hash)
        assertArrayEquals(firstBytes, keeper.store.files.getValue(firstName).bytes)
        assertNull(keeper.store.settings[BuddyKeys.HELD_PENDING])
        assertTrue(keeper.store.partials.isEmpty())
        assertTrue((owner.engine.status.value.own as BuddyOwn.On).refused)

        // The person sends it again over a clean link: now it replaces the old one, and the old file is shredded.
        wire.tamper = { _, m -> m }
        assertTrue(owner.engine.sendAgain() is Outcome.Success)
        settle()
        assertEquals(second.hash, kept(keeper)?.hash)
        assertFalse(firstName in keeper.store.files)
        assertTrue((owner.engine.status.value.own as BuddyOwn.On).partnerKeeps)
    }

    @Test
    fun `a partner that did not announce bit 30 never receives a type 16 message`() = runTest {
        val (owner, keeper, wire) = phones()
        wire.features = 0
        enable(owner).close()
        wire.connect()
        settle()
        assertTrue(wire.trace.isEmpty())
        assertNull(kept(keeper))
        assertTrue(own(owner) == null)
    }

    @Test
    fun `nothing builds or moves during a call`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        owner.engine.callActive(true)
        wire.connect()
        settle()
        assertNull(own(owner))
        assertNull(kept(keeper))
        owner.engine.callActive(false)
        settle()
        assertEquals(own(owner)?.hash, kept(keeper)?.hash)
    }

    @Test
    fun `the keeper refuses what does not fit and a malformed offer ends the session`() = runTest {
        val (owner, keeper, wire) = phones()
        keeper.store.free = 1_000
        enable(owner).close()
        wire.connect()
        settle()
        assertNull(kept(keeper))
        assertTrue(wire.messages("k").contains("k:HaveNoneRefused"))
        assertTrue((owner.engine.status.value.own as BuddyOwn.On).refused)

        // Over the one cap: the codec refuses it, so it can only come from a broken or hostile peer.
        val id = MessageId.of(1, ByteArray(10))
        val offer = BuddyMessage.Offer(
            id,
            BuddyPurpose.Keep,
            BuddyLimits.MAX_BLOB_BYTES,
            ByteArray(32),
            ByteArray(32),
            ByteArray(32),
        )
        val bytes = (BuddyCodec.encode(offer) as Outcome.Success).value
        bytes[1 + MessageId.SIZE + 1 + 3] = (bytes[1 + MessageId.SIZE + 1 + 3] + 1).toByte()
        wire.inject(keeper, bytes)
        settle()
        assertEquals(listOf(true), wire.aborts)
    }

    @Test
    fun `deleting on either side reaches the other`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        wire.connect()
        settle()
        assertTrue(keeper.engine.deleteKept() is Outcome.Success)
        settle()
        assertNull(kept(keeper))
        assertTrue(keeper.store.files.keys.none { it == keeper.store.settings[BuddyKeys.HELD_FILE] })
        val status = owner.engine.status.value.own as BuddyOwn.On
        assertTrue(status.deleted)
        assertFalse(status.partnerKeeps)
        // No new offer until the owner asks.
        assertEquals(1, wire.messages("o").count { it == "o:OfferKeep" })

        assertTrue(owner.engine.sendAgain() is Outcome.Success)
        settle()
        assertEquals(own(owner)?.hash, kept(keeper)?.hash)

        // Off while apart: the keeper is told at the next session and drops its copy.
        wire.disconnect()
        settle()
        assertTrue(owner.engine.disable() is Outcome.Success)
        assertEquals(BuddyOwn.Off, owner.engine.status.value.own)
        wire.connect()
        settle()
        assertNull(kept(keeper))
        assertTrue(wire.messages("o").contains("o:DeleteOwnerTurnedOff"))
        assertNull(owner.store.settings[BuddyKeys.OWN_STATE])
    }

    @Test
    fun `a blob from an earlier pairing goes back only after the keeper agrees`() = runTest {
        val (owner, keeper, wire) = phones()
        val code = enable(owner)
        wire.connect()
        settle()
        wire.disconnect()
        // A new pairing (a new pairing time): the kept blob is orphaned and is not handed out.
        keeper.store.pairing = BuddyPairing("owner2", PAIRED_AT + 1)
        val fresh = BuddyPhone("n", this, 3)
        fresh.store.pairing = BuddyPairing("keeper", PAIRED_AT + 1)
        val again = BuddyWire(this, fresh, keeper)
        again.connect()
        settle()
        assertTrue(keeper.engine.status.value.kept!!.orphaned)
        assertEquals(BuddyFetch.None, fresh.engine.status.value.fetch)
        // Nothing described, so nothing to ask for: the code cannot even be checked yet.
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, (askBack(fresh, code) as Outcome.Failure).error.code)
        settle()
        assertFalse(again.messages("k").any { it.startsWith("k:Offer") })

        assertTrue(keeper.engine.giveBack() is Outcome.Success)
        settle()
        assertFalse(keeper.engine.status.value.kept!!.orphaned)
        assertTrue(fresh.engine.status.value.fetch is BuddyFetch.Available)
        assertTrue(askBack(fresh, code) is Outcome.Success)
        settle()
        assertTrue(fresh.engine.status.value.fetch is BuddyFetch.Ready)
        code.close()
    }

    @Test
    fun `nothing is sent while buddy backup is off on both phones, nor after it was turned off`() = runTest {
        val (owner, keeper, wire) = phones()
        // Both phones announce bit 30 (every build does); neither person turned the backup on.
        wire.connect()
        settle()
        assertEquals(setOf("o:HaveNone", "k:HaveNone"), wire.trace.toSet())
        assertTrue(wire.frames.isEmpty())
        assertNull(owner.store.settings[BuddyKeys.OWN_FILE])
        assertNull(keeper.store.settings[BuddyKeys.OWN_FILE])
        assertTrue(owner.store.files.keys.all { it.startsWith("s") })

        // On, kept, then off while apart: the Delete owed goes once, then nothing but Have(none) again.
        enable(owner).close()
        wire.disconnect()
        wire.connect()
        settle()
        assertTrue(kept(keeper) != null)
        wire.disconnect()
        assertTrue(owner.engine.disable() is Outcome.Success)
        wire.connect()
        settle()
        assertNull(kept(keeper))
        wire.disconnect()
        wire.trace.clear()
        wire.frames.clear()
        wire.connect()
        settle()
        assertEquals(setOf("o:HaveNone", "k:HaveNone"), wire.trace.toSet())
        assertTrue(wire.frames.isEmpty())
        assertNull(owner.store.settings[BuddyKeys.OWN_FILE])
        assertNull(owner.store.settings[BuddyKeys.OWN_STATE])
    }

    @Test
    fun `ending the pairing tells the connected partner to delete the backup first`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        wire.connect()
        settle()
        assertTrue(kept(keeper) != null)

        val told = async { owner.engine.beforePairingEnds() }
        settle(rounds = 2)
        assertTrue(told.await())
        settle()
        assertTrue(wire.messages("o").contains("o:DeleteOwnerTurnedOff"))
        assertNull(kept(keeper))
        assertNull(keeper.store.settings[BuddyKeys.HELD_FILE])
        // The keeper's answer does not invite a new offer before the pairing ends.
        assertEquals(1, wire.messages("o").count { it.startsWith("o:OfferKeep") })

        // Apart: nothing can go out, and the wait is bounded.
        wire.disconnect()
        settle()
        val apart = async { owner.engine.beforePairingEnds() }
        advanceTimeBy(BuddyEngine.PAIRING_END_NOTICE_MILLIS + SETTLE_MILLIS)
        runCurrent()
        assertFalse(apart.await())
    }

    @Test
    fun `a kept blob whose owner never connects again is shredded after the silence limit`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        wire.connect()
        settle()
        val name = keeper.store.settings.getValue(BuddyKeys.HELD_FILE)
        wire.disconnect()
        settle()

        // A session refreshes the time; just short of the limit after it, the blob stays.
        advanceTimeBy(BuddyEngine.KEEPER_SILENCE_MILLIS / 2)
        wire.connect()
        settle()
        wire.disconnect()
        settle()
        advanceTimeBy(BuddyEngine.KEEPER_SILENCE_MILLIS - DAY_MILLIS)
        keeper.engine.refresh()
        settle()
        assertTrue(kept(keeper) != null)

        // The owner removed this phone (or was removed) and never comes back: the limit passes.
        advanceTimeBy(2 * DAY_MILLIS)
        keeper.engine.refresh()
        settle()
        assertNull(kept(keeper))
        assertNull(keeper.store.settings[BuddyKeys.HELD_FILE])
        assertFalse(name in keeper.store.files)
        assertNull(keeper.engine.status.value.kept)
    }

    @Test
    fun `a deleted sticker leaves the own blob at once and the next session sends a new one`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        wire.connect()
        settle()
        val first = own(owner)!!
        val firstName = owner.store.settings.getValue(BuddyKeys.OWN_FILE)
        wire.disconnect()
        settle()

        // The person deletes the sticker while apart, well inside the daily limit.
        owner.store.library.clear()
        owner.store.memberships.clear()
        owner.engine.contentRemoved()
        settle()
        assertNull(own(owner))
        assertNull(owner.store.settings[BuddyKeys.OWN_FILE])
        assertFalse(firstName in owner.store.files)

        wire.connect()
        settle()
        val second = own(owner)!!
        assertNotEquals(first.hash, second.hash)
        assertEquals(second.hash, kept(keeper)?.hash)

        // A removal the blob never carried changes nothing.
        owner.engine.contentRemoved()
        settle()
        assertEquals(second.hash, own(owner)?.hash)
    }

    @Test
    fun `an orphan survives a new pairing's offer until it is given back`() = runTest {
        val (owner, keeper, wire) = phones()
        val code = enable(owner)
        wire.connect()
        settle()
        val orphan = kept(keeper)!!
        wire.disconnect()
        // The owner lost the phone and paired afresh (a new pairing time), then turned the backup on again.
        keeper.store.pairing = BuddyPairing("owner2", PAIRED_AT + 1)
        val fresh = BuddyPhone("n", this, 3)
        fresh.store.pairing = BuddyPairing("keeper", PAIRED_AT + 1)
        fresh.store.settings[ChatSettingKeys.MEDIA_PAUSED] = "1"
        enable(fresh, seed = 11).close()
        val again = BuddyWire(this, fresh, keeper)
        again.connect()
        settle()

        // The new phone's Keep offer is refused: the orphan (the lost phone's library) is still the one kept.
        assertTrue(again.messages("n").contains("n:OfferKeep"))
        assertTrue(again.messages("k").contains("k:HaveNoneRefused"))
        assertEquals(orphan.hash, kept(keeper)?.hash)
        assertTrue(keeper.engine.status.value.kept!!.orphaned)
        assertTrue((fresh.engine.status.value.own as BuddyOwn.On).refused)

        // Given back: the new phone can bring it back even with its own backup on.
        assertTrue(keeper.engine.giveBack() is Outcome.Success)
        settle()
        assertTrue(fresh.engine.status.value.fetch is BuddyFetch.Available)
        assertEquals(orphan.hash, kept(keeper)?.hash)
        assertTrue(askBack(fresh, code) is Outcome.Success)
        settle()
        assertTrue(fresh.engine.status.value.fetch is BuddyFetch.Ready)
        code.close()
    }

    @Test
    fun `a lost offer goes again in the session, and a resync sends what is owed`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        var lost = 0
        wire.lose = { from, payload -> from == "o" && payload[0].toInt() == BuddyCodec.OFFER_TYPE && lost++ == 0 }
        wire.connect()
        settle()
        assertNull(kept(keeper))
        advanceTimeBy(BuddyEngine.STALL_MILLIS + BuddyEngine.TICK_MILLIS)
        settle()
        assertEquals(own(owner)?.hash, kept(keeper)?.hash)
        assertEquals(2, wire.messages("o").count { it.startsWith("o:OfferKeep") })

        // A resync (the partner's ratchet restarted): Have goes again.
        val haves = wire.messages("k").size
        keeper.engine.resync(1)
        settle()
        assertTrue(wire.messages("k").size > haves)
    }

    /** Security re-review L1: bit 30 means exactly four messages; nothing that fails to decode is dropped quietly. */
    @Test
    fun `any buddy payload that does not decode ends the session`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        listOf(byteArrayOf(9), byteArrayOf(3, 9), byteArrayOf(2, 8), byteArrayOf(BuddyCodec.OFFER_TYPE.toByte(), 1))
            .forEachIndexed { at, payload ->
                wire.connect()
                settle()
                wire.inject(keeper, payload)
                settle()
                assertEquals(List(at + 1) { true }, wire.aborts)
            }
    }

    @Test
    fun `a request flood is answered only a bounded number of times`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        wire.connect()
        settle()
        // A live offer, and a hostile partner asking for its chunk 0 again and again.
        owner.store.settings[BuddyKeys.OWN_OFFER] = newLiveOffer(owner, own(owner)!!.hash)
        val id = LiveOffer.parse(owner.store.settings[BuddyKeys.OWN_OFFER])!!.id
        wire.frames.clear()
        repeat(BuddyEngine.MAX_REQUESTS * 3) {
            owner.engine.onTransfer(1, TransferMessage.Request(id, 0))
            runCurrent()
        }
        settle()
        val chunks = wire.frames.count { it == "o:Chunk" }
        val perRequest = minOf(BuddyEngine.WINDOW, TransferCodec.chunkCount(own(owner)!!.size))
        assertTrue(wire.frames.toString(), chunks > 0)
        assertTrue(chunks <= BuddyEngine.MAX_REQUESTS * perRequest)
    }

    @Test
    fun `a local storage failure keeps the partial and resumes, never reported as corrupt`() = runTest {
        val (owner, keeper, wire) = phones()
        enable(owner).close()
        keeper.store.failWrites = ErrorCode.STORAGE_IO
        wire.connect()
        settle()
        assertNull(kept(keeper))
        assertTrue(keeper.store.settings[BuddyKeys.HELD_PENDING] != null)
        assertTrue(keeper.store.partials.isNotEmpty())
        assertFalse(wire.frames.contains("k:Abort"))
        assertFalse((owner.engine.status.value.own as BuddyOwn.On).refused)

        keeper.store.failWrites = null
        wire.disconnect()
        wire.connect()
        settle()
        assertEquals(own(owner)?.hash, kept(keeper)?.hash)
    }
}
