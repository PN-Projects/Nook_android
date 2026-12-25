package nook.core.history.buddy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.buddy.BuddySecretKind
import nook.core.crypto.buddy.RecoveryCode
import nook.core.protocol.buddy.BuddyCodec
import nook.core.protocol.buddy.BuddyMessage
import nook.core.protocol.buddy.BuddyPurpose
import nook.core.protocol.chat.MessageId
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
class BuddyEngineTest {
    private val sticker = BuddyStickers.bytes(60_000)
    private val other = BuddyStickers.bytes(90_000)

    private fun TestScope.settle(rounds: Int = 6) = repeat(rounds) {
        advanceTimeBy(SETTLE_MILLIS)
        runCurrent()
    }

    private fun TestScope.phones(): Triple<BuddyPhone, BuddyPhone, BuddyWire> {
        val owner = BuddyPhone("o", this, 1)
        val keeper = BuddyPhone("k", this, 2)
        owner.store.pairing = BuddyPairing("keeper", PAIRED_AT)
        keeper.store.pairing = BuddyPairing("owner", PAIRED_AT)
        owner.store.settings[ChatSettingKeys.AUTO_ACCEPT_MEDIA] = "1"
        owner.store.settings["lock.pin"] = "never"
        owner.store.addSticker(BuddyStickers.record(sticker), sticker)
        owner.store.packs["P1"] = BuddyRecord.Pack("P1", "Ours", false, false, null, 5)
        owner.store.memberships += BuddyRecord.Membership("P1", MemoryBuddyStore.sha(sticker), "a", 6)
        return Triple(owner, keeper, BuddyWire(this, owner, keeper))
    }

    private suspend fun enable(owner: BuddyPhone, seed: Long = 9): RecoveryCode {
        val code = RecoveryCode.generate(SeededRandomSource(seed))
        val result = code.secret().use { owner.engine.enable(BuddySecretKind.RecoveryCode, it, BuddyLimits.ALL_PARTS) }
        assertTrue(result is Outcome.Success)
        return code
    }

    private fun kept(keeper: BuddyPhone): StoredBlob? = StoredBlob.parse(keeper.store.settings[BuddyKeys.HELD_BLOB])

    private fun own(owner: BuddyPhone): StoredBlob? = StoredBlob.parse(owner.store.settings[BuddyKeys.OWN_BLOB])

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

        // The keeper holds opaque bytes: no key, no sticker run, no setting in them.
        assertTrue(keeper.store.buddyKeysOpened.isEmpty())
        assertNull(keeper.store.settings[BuddyKeys.OWN_STATE])
        val keptBytes = keeper.store.files.getValue(keeper.store.settings.getValue(BuddyKeys.HELD_FILE)).bytes
        assertFalse(contains(keptBytes, sticker.copyOfRange(2_000, 2_032)))
        val ownBytes = owner.store.files.getValue(owner.store.settings.getValue(BuddyKeys.OWN_FILE)).bytes
        assertArrayEquals(ownBytes, keptBytes)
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

        assertTrue(fresh.engine.askBack() is Outcome.Success)
        settle()
        assertEquals(BuddyFetch.Ready(blob.size, BuddySecretKind.RecoveryCode), fresh.engine.status.value.fetch)
        assertTrue(again.messages("k").contains("k:OfferReturn"))

        val wrong = RecoveryCode.generate(SeededRandomSource(99))
        val refused = wrong.secret().use { fresh.engine.restore(it) }
        assertEquals(ErrorCode.STORAGE_ARCHIVE_UNREADABLE, (refused as Outcome.Failure).error.code)
        assertTrue(fresh.store.library.isEmpty())
        assertNull(fresh.store.settings[ChatSettingKeys.AUTO_ACCEPT_MEDIA])

        val merged = code.secret().use { fresh.engine.restore(it) }
        assertEquals(BuddyMerged(settings = 1, stickers = 1, packs = 1, skipped = 0), (merged as Outcome.Success).value)
        assertEquals("1", fresh.store.settings[ChatSettingKeys.AUTO_ACCEPT_MEDIA])
        assertNull(fresh.store.settings["lock.pin"])
        assertEquals(1, fresh.store.library.size)
        settle()
        assertEquals(BuddyFetch.None, fresh.engine.status.value.fetch)
        assertNull(fresh.store.settings[BuddyKeys.FETCH_FILE])
        // The keeper still keeps it: the owner may need it again.
        assertEquals(blob.hash, kept(keeper)?.hash)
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
        val offer = BuddyMessage.Offer(id, BuddyPurpose.Keep, BuddyLimits.MAX_BLOB_BYTES, ByteArray(32), ByteArray(32))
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
        enable(owner).close()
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
        fresh.engine.askBack()
        settle()
        assertFalse(again.messages("k").any { it.startsWith("k:Offer") })

        assertTrue(keeper.engine.giveBack() is Outcome.Success)
        settle()
        assertFalse(keeper.engine.status.value.kept!!.orphaned)
        assertTrue(fresh.engine.status.value.fetch is BuddyFetch.Ready)
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { i -> needle.indices.all { haystack[i + it] == needle[it] } }

    private companion object {
        const val SETTLE_MILLIS = 1_000L
        const val PAIRED_AT = 1_700_000_000_000L
    }
}
