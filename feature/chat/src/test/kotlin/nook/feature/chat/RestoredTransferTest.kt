package nook.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.history.RestoreAnswer
import nook.core.history.RestoreMediaGrant
import nook.core.history.RestoreServe
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.TransferState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/**
 * Restored files between the source and the new phone (ADR-073): the new phone fetches a restored item only after
 * the person chooses and never during a call; the source serves it under the grant's key without touching its own row.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RestoredTransferTest {
    /** The restore engine's grant as the transfer engine sees it: a key per served item, nothing, or not now. */
    private class Grant : RestoreMediaGrant {
        val served = HashMap<String, Triple<ByteArray, String, ByteArray>>()
        var asked = 0

        /** Storage locked on the source. */
        var later = false

        override var generation = 0L

        override suspend fun serve(messageId: String): RestoreAnswer {
            asked++
            if (later) return RestoreAnswer.Later
            val (key, attachmentId, hash) = served[messageId] ?: return RestoreAnswer.Refused
            return RestoreAnswer.Serve(
                RestoreServe(
                    SecretBytes.copyOf(key),
                    attachmentId,
                    sticker = false,
                    contentHash = hash,
                    Long.MAX_VALUE
                ),
            )
        }
    }

    private class Phone(test: TestScope, val end: FakeChatPipe.End, grant: RestoreMediaGrant? = null) {
        val store = MemoryChatStore()
        val files = MemoryAttachmentFiles(store)
        private val pairing = ChatPairing(byteArrayOf(1, 2, 3), PAIRED_AT)
        val transfer = TransferEngine(
            end,
            store,
            files,
            { pairing },
            CoroutineScope(test.backgroundScope.coroutineContext),
            restoreGrant = grant,
        ).also { it.start() }
    }

    private class World(test: TestScope) {
        val pipe = FakeChatPipe().apply { features = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS }
        val grant = Grant()
        val source = Phone(test, pipe.offerer, grant)
        val requester = Phone(test, pipe.responder)
    }

    private fun TestScope.settle() {
        advanceTimeBy(1.seconds)
        runCurrent()
    }

    private fun TestScope.connected(): World = World(this).also {
        runCurrent()
        it.pipe.connect()
        settle()
    }

    private fun message(id: String, direction: Direction) = MessageEntity(
        id = id,
        direction = direction,
        kind = MessageKind.Photo,
        body = null,
        replyTo = null,
        state = MessageState.Delivered,
        failureCode = null,
        createdAt = BEFORE_PAIRING,
        sentAt = null,
        deliveredAt = null,
        readAt = null,
        disappearAfterSeconds = null,
        disappearDeadline = null,
        viewOnce = false,
        viewOnceConsumed = false,
        edited = false,
        deleted = false,
        attachmentId = id,
        retryCount = 0,
        nextAttemptAt = null,
    )

    private fun row(id: String, size: Long, hash: ByteArray, source: AttachmentSource) = AttachmentEntity(
        id = id,
        messageId = id,
        kind = MessageKind.Photo,
        vaultFileName = null,
        displayName = null,
        byteSize = size,
        mimeType = "image/jpeg",
        contentHash = hash,
        wrappedFileKey = null,
        thumbnail = null,
        width = 4,
        height = 3,
        durationMs = null,
        transferState = TransferState.Pending,
        bytesTransferred = 0,
        source = source,
        savedToVault = false,
        exported = false,
        createdAt = BEFORE_PAIRING,
    )

    /**
     * The source holds a photo its partner's old phone sent it; the restore page gave the new phone that item as its
     * own (turned around), keyed for it alone, not yet chosen.
     */
    private fun World.restoredPhoto(size: Int, n: Int = 1): String {
        val bytes = Random(n).nextBytes(size)
        val id = MessageId.of(BEFORE_PAIRING + n, ByteArray(RANDOM) { n.toByte() }).text
        val stored = source.files.put(bytes)
        source.store.messages[id] = message(id, Direction.Incoming)
        source.store.attachments[id] = row(id, size.toLong(), stored.contentHash, AttachmentSource.Received).copy(
            vaultFileName = stored.fileName,
            wrappedFileKey = stored.wrappedFileKey,
            transferState = TransferState.Complete,
            bytesTransferred = size.toLong(),
            savedToVault = true,
        )
        source.store.restored += id
        val key = Random(n + KEY_SEED).nextBytes(KEY)
        grant.served[id] = Triple(key, id, stored.contentHash)
        requester.store.messages[id] = message(id, Direction.Outgoing)
        requester.store.attachments[id] =
            row(id, size.toLong(), stored.contentHash, AttachmentSource.Restored).copy(transferKey = key.copyOf())
        requester.store.restored += id
        return id
    }

    /** A live photo the source sends after pairing: its own offer, which the new phone has not accepted yet. */
    private fun World.liveOffer(size: Int, n: Int): String {
        val bytes = Random(n).nextBytes(size)
        val id = MessageId.of(PAIRED_AT + n, ByteArray(RANDOM) { n.toByte() }).text
        val stored = source.files.put(bytes)
        val key = Random(n + KEY_SEED).nextBytes(KEY)
        source.store.messages[id] = message(id, Direction.Outgoing).copy(createdAt = PAIRED_AT + n)
        source.store.attachments[id] = row(id, size.toLong(), stored.contentHash, AttachmentSource.Sent).copy(
            vaultFileName = stored.fileName,
            wrappedFileKey = stored.wrappedFileKey,
            transferKey = key.copyOf(),
            createdAt = PAIRED_AT + n,
        )
        requester.store.messages[id] = message(id, Direction.Incoming).copy(createdAt = PAIRED_AT + n)
        requester.store.attachments[id] = row(id, size.toLong(), stored.contentHash, AttachmentSource.Received)
            .copy(transferKey = key, createdAt = PAIRED_AT + n)
        return id
    }

    private fun Phone.held(id: String) = store.attachments.getValue(id)

    private fun Phone.fileOf(id: String) = held(id).vaultFileName?.let(files.vault::get)

    private fun World.sourceBytes(id: String) = source.files.vault.getValue(source.held(id).vaultFileName!!)

    @Test
    fun aRestoredPhotoComesOnlyWhenChosenAndLeavesTheSourceRowAsItWas() = runTest {
        val world = connected()
        val id = world.restoredPhoto(THREE_CHUNKS)
        val before = world.source.held(id)
        world.requester.transfer.wake()
        settle()
        assertTrue("nothing is fetched before the person chooses", world.requester.files.partials.isEmpty())
        assertEquals(0, world.grant.asked)

        // The new phone's own message: accepted as a restored item, not refused as an own offer.
        assertEquals(Outcome.Unit, world.requester.transfer.accept(id))
        settle()

        val got = world.requester.held(id)
        assertEquals(TransferState.Complete, got.transferState)
        assertEquals("settled by its message: the new phone wrote it", AttachmentSource.Sent, got.source)
        assertArrayEquals(world.sourceBytes(id), world.requester.fileOf(id))
        assertNull(got.transferKey)
        val after = world.source.held(id)
        assertEquals(before.transferState, after.transferState)
        assertEquals(before.bytesTransferred, after.bytesTransferred)
        assertEquals(AttachmentSource.Received, after.source)
        assertEquals(before.vaultFileName, after.vaultFileName)
    }

    @Test
    fun aRestoredItemWaitsWhileACallIsActive() = runTest {
        val world = connected()
        val id = world.restoredPhoto(THREE_CHUNKS)
        world.requester.transfer.callActive(true)
        world.requester.transfer.accept(id)
        settle()
        assertEquals(TransferState.Pending, world.requester.held(id).transferState)
        assertEquals(0, world.grant.asked)

        world.requester.transfer.callActive(false)
        settle()
        assertEquals(TransferState.Complete, world.requester.held(id).transferState)
    }

    @Test
    fun aRunningRestoredItemStopsAtItsNextChunkWhenACallStartsAndResumesAfter() = runTest {
        val world = connected()
        val id = world.restoredPhoto(HUNDRED_CHUNKS)
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            if (payload[0] == CHUNK && ++chunks == CALL_AFTER) world.requester.transfer.callActive(true)
            payload
        }
        world.requester.transfer.accept(id)
        settle()
        val paused = world.requester.held(id)
        assertEquals(TransferState.Transferring, paused.transferState)
        assertEquals("the partial file stays for the resume", 1, world.requester.files.partials.size)

        world.pipe.offerer.tapTransfer = { it }
        world.requester.transfer.callActive(false)
        repeat(RESUME_ROUNDS) { settle() }
        assertEquals(TransferState.Complete, world.requester.held(id).transferState)
        assertArrayEquals(world.sourceBytes(id), world.requester.fileOf(id))
    }

    @Test
    fun anItemTheGrantNoLongerCoversFailsOnTheNewPhoneOnly() = runTest {
        val world = connected()
        val id = world.restoredPhoto(THREE_CHUNKS)
        val before = world.source.held(id)
        world.grant.served.clear()
        world.requester.transfer.accept(id)
        settle()
        assertEquals(TransferState.Failed, world.requester.held(id).transferState)
        assertTrue(world.requester.files.partials.isEmpty())
        assertEquals(before.transferState, world.source.held(id).transferState)
        assertEquals(before.vaultFileName, world.source.held(id).vaultFileName)
    }

    @Test
    fun aRestoredOwnItemCannotBeCancelledAsAnOffer() = runTest {
        val world = connected()
        val id = world.restoredPhoto(THREE_CHUNKS)
        val result = world.requester.transfer.cancel(id)
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, (result as Outcome.Failure).error.code)
        assertEquals(TransferState.Pending, world.requester.held(id).transferState)
    }

    @Test
    fun skippingARestoredItemFailsItWithoutFetching() = runTest {
        val world = connected()
        val id = world.restoredPhoto(THREE_CHUNKS)
        assertEquals(Outcome.Unit, world.requester.transfer.decline(id))
        settle()
        assertEquals(TransferState.Failed, world.requester.held(id).transferState)
        assertEquals(TransferState.Complete, world.source.held(id).transferState)
        assertEquals(0, world.grant.asked)
    }

    @Test
    fun aWrongKeyFailsTheItemOnTheNewPhoneOnly() = runTest {
        val world = connected()
        val id = world.restoredPhoto(THREE_CHUNKS)
        // The new phone's key no longer matches: the chunks cannot open, so the item fails as corrupt there only.
        world.requester.store.attachments[id] = world.requester.held(id).copy(transferKey = ByteArray(KEY))
        world.requester.transfer.accept(id)
        settle()
        assertEquals(TransferState.Failed, world.requester.held(id).transferState)
        assertEquals(TransferState.Complete, world.source.held(id).transferState)
    }

    @Test
    fun aLockedSourceAnswersNothingSoTheItemComesLaterInsteadOfFailing() = runTest {
        val world = connected()
        val id = world.restoredPhoto(THREE_CHUNKS)
        world.grant.later = true
        world.requester.transfer.accept(id)
        settle()
        assertTrue(world.grant.asked > 0)
        assertNotEquals(
            "no Abort: nothing fails for good",
            TransferState.Failed,
            world.requester.held(id).transferState
        )

        world.grant.later = false
        advanceTimeBy(ASK_AGAIN)
        repeat(RESUME_ROUNDS) { settle() }
        assertEquals(TransferState.Complete, world.requester.held(id).transferState)
    }

    @Test
    fun aSourceInACallServesNoRestoredFileUntilItEnds() = runTest {
        val world = connected()
        val id = world.restoredPhoto(THREE_CHUNKS)
        world.source.transfer.callActive(true)
        world.requester.transfer.accept(id)
        settle()
        assertEquals("the grant is not even asked", 0, world.grant.asked)
        assertNotEquals(TransferState.Failed, world.requester.held(id).transferState)

        world.source.transfer.callActive(false)
        advanceTimeBy(ASK_AGAIN)
        repeat(RESUME_ROUNDS) { settle() }
        assertEquals(TransferState.Complete, world.requester.held(id).transferState)
    }

    @Test
    fun endingTheGrantStopsAFileBeingServedAtOnce() = runTest {
        val world = connected()
        val id = world.restoredPhoto(HUNDRED_CHUNKS)
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            if (payload[0] == CHUNK && ++chunks == CALL_AFTER) {
                // "Stop" on the source: the grant ends, and the restore engine wakes the transfer engine.
                world.grant.generation++
                world.source.transfer.wake()
            }
            payload
        }
        world.requester.transfer.accept(id)
        repeat(RESUME_ROUNDS) { settle() }
        assertEquals("no chunk after the grant ended", CALL_AFTER, chunks)
        assertEquals(TransferState.Failed, world.requester.held(id).transferState)
        assertEquals("the source's own copy stays", TransferState.Complete, world.source.held(id).transferState)
    }

    @Test
    fun aLiveOfferAcceptedDuringARestoredFetchGoesFirst() = runTest {
        val world = connected()
        val restored = world.restoredPhoto(HUNDRED_CHUNKS)
        val live = world.liveOffer(THREE_CHUNKS, n = 2)
        var restoredWhenLiveDone: TransferState? = null
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            if (payload[0] == CHUNK && ++chunks == CALL_AFTER) {
                world.requester.store.attachments[live] = world.requester.held(live).copy(accepted = true)
                world.requester.transfer.wake()
            }
            payload
        }
        val liveBytes = MessageId.parse(live)!!.bytes
        world.pipe.responder.tapTransfer = { payload ->
            val done = payload[0] == DONE && payload.copyOfRange(1, 1 + MessageId.SIZE).contentEquals(liveBytes)
            if (done) restoredWhenLiveDone = world.requester.held(restored).transferState
            payload
        }
        world.requester.transfer.accept(restored)
        repeat(RESUME_ROUNDS) { settle() }
        assertEquals("the restored item gave way", TransferState.Transferring, restoredWhenLiveDone)
        assertEquals(TransferState.Complete, world.requester.held(live).transferState)
        assertEquals(TransferState.Complete, world.requester.held(restored).transferState)
        assertArrayEquals(world.sourceBytes(restored), world.requester.fileOf(restored))
    }

    @Test
    fun aCallOnTheSourceStopsAFileBeingServedWithoutFailingIt() = runTest {
        val world = connected()
        val id = world.restoredPhoto(HUNDRED_CHUNKS)
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            if (payload[0] == CHUNK && ++chunks == CALL_AFTER) world.source.transfer.callActive(true)
            payload
        }
        world.requester.transfer.accept(id)
        repeat(RESUME_ROUNDS) { settle() }
        assertEquals("no restored chunk during the call", CALL_AFTER, chunks)
        assertNotEquals(TransferState.Failed, world.requester.held(id).transferState)

        world.source.transfer.callActive(false)
        repeat(RESUME_ROUNDS) {
            advanceTimeBy(ASK_AGAIN)
            settle()
        }
        assertEquals(TransferState.Complete, world.requester.held(id).transferState)
        assertArrayEquals(world.sourceBytes(id), world.requester.fileOf(id))
    }

    @Test
    fun givenUpRestoredFilesAreShreddedWithoutASession() = runTest {
        val world = World(this)
        runCurrent()
        val id = world.restoredPhoto(THREE_CHUNKS)
        world.requester.files.partials["p-given-up"] = java.io.ByteArrayOutputStream()
        world.requester.store.attachments[id] = world.requester.held(id).copy(
            transferState = TransferState.Failed,
            transferKey = null,
            partialFileName = "p-given-up",
        )
        world.requester.transfer.sweepAbandoned()
        runCurrent()
        assertTrue(world.requester.files.partials.isEmpty())
        assertNull(world.requester.held(id).partialFileName)
    }

    private companion object {
        const val PAIRED_AT = 1_000_000L
        const val BEFORE_PAIRING = 500_000L
        const val RANDOM = 10
        const val KEY = 32
        const val KEY_SEED = 100
        const val CHUNK: Byte = 2
        const val DONE: Byte = 4
        val ASK_AGAIN = 45.seconds
        const val CALL_AFTER = 20
        const val RESUME_ROUNDS = 30
        const val THREE_CHUNKS = 40_000
        const val HUNDRED_CHUNKS = 1_600_000
    }
}
