package nook.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.stickers.webp.AnimationWriter
import nook.core.stickers.webp.WebPContainer
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.TransferState
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Stickers between two phones (M6A, ADR-070): offered by hash over the real ratchet, fetched without a tap over the
 * transfer channel, checked as canonical WebP against the offer, kept by the sticker library, and never fetched twice.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StickerTransferTest {

    private class Phone(test: TestScope, val end: FakeChatPipe.End, seed: Long) {
        val store = MemoryChatStore()
        val files = MemoryAttachmentFiles(store)
        private val pairing = ChatPairing(byteArrayOf(1, 2, 3), 0)
        private val scope = CoroutineScope(test.backgroundScope.coroutineContext)
        val transfer = TransferEngine(end, store, files, { pairing }, scope)
        val chat = ChatEngine(
            transport = end,
            store = store,
            pairing = { pairing },
            random = SeededRandomSource(seed),
            clock = SchedulerClock(test.testScheduler),
            scope = scope,
            shareTypingAndRead = { true },
            files = files,
            onAttachments = transfer::wake,
            beforeShred = transfer::release,
            releaseStickers = { _ -> store.collectStickers(files) },
        )

        init {
            transfer.start()
            chat.start()
        }

        suspend fun send(sticker: StickerEntity): String =
            (chat.sendSticker(sticker.hash) as Outcome.Success).value

        fun sticker(hash: ByteArray): StickerEntity? = store.sticker(hash)

        fun fileOf(hash: ByteArray): ByteArray? = sticker(hash)?.vaultFileName?.let(files.vault::get)
    }

    private class World(test: TestScope, features: Long = ALL) {
        val pipe = FakeChatPipe().apply { this.features = features }
        val a = Phone(test, pipe.offerer, seed = 1)
        val b = Phone(test, pipe.responder, seed = 2)
    }

    private fun TestScope.settle() {
        advanceTimeBy(1.seconds)
        runCurrent()
    }

    private fun TestScope.connected(features: Long = ALL): World = World(this, features).also {
        runCurrent()
        it.pipe.connect()
        settle()
    }

    @Test
    fun aStickerArrivesWithoutATapAndIsKeptByTheLibraryNotTheMessage() = runTest {
        val world = connected()
        val bytes = still(FILLER)
        val mine = world.a.store.ownSticker(world.a.files, bytes)
        val id = world.a.send(mine)
        settle()

        val message = world.b.store.messages.getValue(id)
        assertEquals(MessageKind.Sticker, message.kind)
        val row = world.b.store.attachments.getValue(id)
        assertEquals("fetched with no tap", TransferState.Complete, row.transferState)
        assertNull("the message row never holds the file", row.vaultFileName)
        assertNull(row.transferKey)
        assertArrayEquals("the library holds the exact bytes", bytes, world.b.fileOf(mine.hash))
        assertEquals("bound to the attachment that brought it", id, world.b.sticker(mine.hash)?.fileId)
        assertTrue(world.b.files.partials.isEmpty())
        val sent = world.a.store.attachments.values.single()
        assertEquals(TransferState.Complete, sent.transferState)
        assertNull("the sender drops its key on Done", sent.transferKey)
        assertEquals("a send counts as a use", 1, world.a.sticker(mine.hash)?.useCount)
    }

    @Test
    fun aStickerThePartnerHoldsIsNeverSentAgain() = runTest {
        val world = connected()
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload -> payload.also { if (it[0] == CHUNK) chunks++ } }
        val mine = world.a.store.ownSticker(world.a.files, still(FILLER))
        world.a.send(mine)
        settle()
        val first = chunks
        assertTrue("the first send moves the bytes", first > 1)
        val reads = world.a.files.reads

        val again = world.a.send(mine)
        settle()

        assertEquals("hash first: not one chunk the second time", first, chunks)
        assertEquals("the file is not even read", reads, world.a.files.reads)
        assertEquals(TransferState.Complete, world.b.store.attachments.getValue(again).transferState)
        assertEquals("one copy in the vault", 1, world.b.files.vault.size)
        assertTrue(world.a.store.attachments.values.all { it.transferState == TransferState.Complete })
    }

    @Test
    fun anAnimatedStickerKeepsItsFramesAndDuration() = runTest {
        val world = connected()
        val bytes = animated(frames = 4, frameMillis = 120)
        val mine = world.a.store.ownSticker(world.a.files, bytes)
        world.a.send(mine)
        settle()

        val got = checkNotNull(world.b.sticker(mine.hash))
        assertTrue(got.animated)
        assertEquals(4, got.frames)
        assertEquals(480, got.durationMs)
        assertArrayEquals(bytes, world.b.fileOf(mine.hash))
    }

    @Test
    fun bytesThatAreNotTheOfferedStickerAreRefusedAndShredded() = runTest {
        val world = connected()
        val mine = world.a.store.ownSticker(world.a.files, still(FILLER))
        // The sender's row claims another size than its bytes have: the partner checks the bytes, not the claim.
        world.a.store.stickers.replaceAll { _, s -> s.copy(width = 300) }
        val id = world.a.send(mine)
        settle()

        assertEquals(TransferState.Failed, world.b.store.attachments.getValue(id).transferState)
        assertNull("no file is adopted", world.b.sticker(mine.hash)?.vaultFileName)
        assertTrue("the checked copy is shredded", world.b.files.vault.isEmpty())
        assertTrue(world.b.files.partials.isEmpty())
    }

    @Test
    fun bytesThatAreNotACanonicalWebPAreRefused() = runTest {
        val world = connected()
        val good = world.a.store.ownSticker(world.a.files, still(FILLER))
        // Same claim, other bytes: a valid hash of a file that is no sticker at all.
        val junk = ByteArray(good.byteSize) { (it * 7).toByte() }
        val stored = world.a.files.put(junk)
        world.a.store.putSticker(good.copy(hash = stored.contentHash, vaultFileName = stored.fileName))
        val id = world.a.send(good.copy(hash = stored.contentHash))
        settle()

        assertEquals(TransferState.Failed, world.b.store.attachments.getValue(id).transferState)
        assertTrue(world.b.files.vault.isEmpty())
    }

    @Test
    fun deletingTheLastMessageThatNamesAStickerShredsItOnThePartnersPhone() = runTest {
        val world = connected()
        val mine = world.a.store.ownSticker(world.a.files, still(FILLER))
        val id = world.a.send(mine)
        settle()
        assertNotNull(world.b.fileOf(mine.hash))

        assertEquals(Outcome.Success(id), world.a.chat.delete(id))
        settle()

        assertTrue(world.b.store.messages.getValue(id).deleted)
        assertNull("no pack or message names it: gone (ADR-070)", world.b.sticker(mine.hash))
        assertTrue(world.b.files.vault.isEmpty())
    }

    @Test
    fun aStickerWaitsForAPartnerThatAnnouncesStickers() = runTest {
        val world = connected(ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS)
        val mine = world.a.store.ownSticker(world.a.files, still(FILLER))
        val id = world.a.send(mine)
        settle()
        assertNull("type 11 never reaches a phone that cannot read it", world.b.store.messages[id])
        assertEquals(MessageState.Queued, world.a.store.messages.getValue(id).state)

        world.pipe.disconnect()
        settle()
        world.pipe.features = ALL
        world.pipe.connect()
        settle()
        assertEquals(MessageState.Delivered, world.a.store.messages.getValue(id).state)
        assertNotNull(world.b.fileOf(mine.hash))
    }

    @Test
    fun aSensitiveStickerIsCaptureProtectedOnBothPhones() = runTest {
        val world = connected()
        val mine = world.a.store.ownSticker(world.a.files, still(FILLER), sensitive = true)
        val id = world.a.send(mine)
        settle()

        assertTrue(world.a.store.messages.getValue(id).captureProtected)
        assertTrue(world.b.store.messages.getValue(id).captureProtected)
        assertTrue("sensitive is sticky on the receiving library", world.b.sticker(mine.hash)?.sensitive == true)
    }

    @Test
    fun aStickerNotInTheLibraryCannotBeSent() = runTest {
        val world = connected()
        assertTrue(world.a.chat.sendSticker(ByteArray(HASH_BYTES)) is Outcome.Failure)
        assertTrue(world.a.store.messages.isEmpty())
    }

    @Test
    fun aDoneThatOutrunsALostDeliveredStillMarksTheStickerDelivered() = runTest {
        val world = connected()
        val mine = world.a.store.ownSticker(world.a.files, still(FILLER))
        world.a.send(mine)
        settle()
        // B holds it now. Every chat frame from B is lost; only the transfer channel's Done reaches A.
        world.pipe.responder.drop = { true }
        val again = world.a.send(mine)
        settle()
        val state = { world.a.store.messages.getValue(again).state }
        assertEquals("a Done proves the partner stored it", MessageState.Delivered, state())

        world.pipe.responder.drop = { false }
        world.pipe.disconnect()
        settle()
        world.pipe.connect()
        settle()
        assertEquals("never failed for its missing key", MessageState.Delivered, state())
    }

    @Test
    fun aStickerTheReceiverDeletedMidTransferComesBackFromTheBytes() = runTest {
        val world = connected()
        world.pipe.offerer.tapTransfer = { null } // A's chunks are lost for now.
        val mine = world.a.store.ownSticker(world.a.files, still(FILLER))
        val id = world.a.send(mine)
        settle()
        world.b.store.stickers.clear() // Deleted from B's library while it waits for the bytes.

        world.pipe.offerer.tapTransfer = { it }
        advanceTimeBy(STALL)
        runCurrent()
        settle()
        assertEquals(TransferState.Complete, world.b.store.attachments.getValue(id).transferState)
        assertNotNull("the Done B sent is true: it holds the bytes", world.b.fileOf(mine.hash))
    }

    @Test
    fun aStickerTheSenderDeletedBeforeItWasAskedForFailsAndDropsItsKey() = runTest {
        val world = connected()
        world.pipe.responder.tapTransfer = { null } // B's first Request is lost.
        val mine = world.a.store.ownSticker(world.a.files, still(FILLER))
        val id = world.a.send(mine)
        settle()
        world.a.store.stickers.clear()
        mine.vaultFileName?.let(world.a.files.vault::remove)

        world.pipe.responder.tapTransfer = { it }
        advanceTimeBy(STALL)
        runCurrent()
        settle()
        val sent = world.a.store.attachments.values.single()
        assertEquals(TransferState.Failed, sent.transferState)
        assertNull("the key never outlives the item", sent.transferKey)
        assertEquals(TransferState.Failed, world.b.store.attachments.getValue(id).transferState)
    }

    private companion object {
        val STALL = 45.seconds
        const val CHUNK: Byte = 2
        const val FILLER = 40_000
        const val HASH_BYTES = 32
        val ALL = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS or ProtocolFeatures.STICKERS

        /** A canonical lossless still: a VP8L header for a 512 x 512 image with alpha, and filler. */
        fun still(filler: Int): ByteArray = WebPContainer.still(image(filler))

        fun animated(frames: Int, frameMillis: Int): ByteArray {
            val writer = AnimationWriter(SIDE, SIDE, ANIMATED_CAP)
            repeat(frames) { check(writer.add(image(FRAME_FILLER + it), frameMillis)) }
            return writer.finish()
        }

        private fun image(filler: Int) =
            (WebPContainer.image(riff(chunk("VP8L", vp8l(filler)))) as Outcome.Success).value

        private fun vp8l(filler: Int): ByteArray {
            val bits = (SIDE - 1) or ((SIDE - 1) shl 14) or (1 shl 28)
            return byteArrayOf(0x2F) + le32(bits) + ByteArray(filler) { (it % 251).toByte() }
        }

        private fun riff(vararg chunks: ByteArray): ByteArray {
            val body = chunks.fold("WEBP".toByteArray()) { acc, c -> acc + c }
            return "RIFF".toByteArray() + le32(body.size) + body
        }

        private fun chunk(fourCc: String, payload: ByteArray): ByteArray {
            val pad = if (payload.size % 2 == 1) byteArrayOf(0) else ByteArray(0)
            return fourCc.toByteArray() + le32(payload.size) + payload + pad
        }

        private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

        const val SIDE = 512
        const val FRAME_FILLER = 2_000
        const val ANIMATED_CAP = 1_536 * 1_024
    }
}
