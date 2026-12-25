package nook.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.chat.AttachmentKind
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.transfer.AbortReason
import nook.core.protocol.transfer.DecodedTransfer
import nook.core.protocol.transfer.TransferCodec
import nook.core.protocol.transfer.TransferMessage
import nook.core.rtc.ChatLink
import nook.core.rtc.TransferTransport
import nook.core.storage.StorageSession
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.MessageState
import nook.core.storage.db.TransferState
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/**
 * Attachments end to end between two phones (M6 acceptance, ADR-068): the real ratchet carries the offer, the real
 * chunk cipher seals the file, and the transfer engines pull it over a fake transfer channel into in-memory files
 * with the rules of the partial store and the vault.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentTransferTest {

    private inner class Phone(
        test: TestScope,
        val end: FakeChatPipe.End,
        seed: Long,
        transferTransport: TransferTransport = end,
    ) {
        val store = MemoryChatStore()
        val files = MemoryAttachmentFiles(store)
        private val pairing = ChatPairing(byteArrayOf(1, 2, 3), 0)
        private val scope = CoroutineScope(test.backgroundScope.coroutineContext)
        private var names = 0
        val transfer = TransferEngine(transferTransport, store, files, { pairing }, scope)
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
        )

        init {
            transfer.start()
            chat.start()
        }

        /** Offers [bytes]; returns the message id and this phone's attachment id. */
        suspend fun send(
            bytes: ByteArray,
            kind: AttachmentKind = AttachmentKind.Photo,
            viewOnce: Boolean = false,
            file: StoredAttachment = files.put(bytes),
        ): Pair<String, String> {
            val attachmentId = "%032x".format(++names)
            val draft = AttachmentDraft(
                attachmentId = attachmentId,
                kind = kind,
                file = file,
                mediaType = if (kind == AttachmentKind.VoiceNote) "audio/ogg" else "image/jpeg",
                width = 4,
                height = 3,
                durationMillis = 0,
                thumbnail = byteArrayOf(1, 2, 3),
                caption = "",
                name = "",
                captureProtected = false,
                viewOnce = viewOnce,
                replyTo = null,
            )
            return (chat.sendAttachment(draft) as Outcome.Success).value to attachmentId
        }

        fun autoAccept() {
            store.settings[ChatSettingKeys.AUTO_ACCEPT_MEDIA] = "1"
        }

        fun received(id: String) = checkNotNull(store.attachments[id]) { "no offer $id" }

        fun fileOf(id: String): ByteArray? = store.attachments[id]?.vaultFileName?.let(files.vault::get)
    }

    private inner class World(test: TestScope, senderTransfer: ((FakeChatPipe.End) -> TransferTransport)? = null) {
        val pipe = FakeChatPipe().apply { features = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS }
        val a = Phone(test, pipe.offerer, seed = 1, senderTransfer?.invoke(pipe.offerer) ?: pipe.offerer)
        val b = Phone(test, pipe.responder, seed = 2)
    }

    /**
     * The sender's transfer side sees its link only through [shown], which the test holds back: frames of a session
     * can then arrive before that session's link update, as they may on a phone (two flows).
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class LateLink(private val real: StateFlow<ChatLink?>, val shown: MutableStateFlow<ChatLink?>) :
        StateFlow<ChatLink?> {
        override val value: ChatLink? get() = real.value
        override val replayCache: List<ChatLink?> get() = listOf(real.value)
        override suspend fun collect(collector: FlowCollector<ChatLink?>): Nothing = shown.collect(collector)
    }

    private class LateTransport(end: FakeChatPipe.End, val late: LateLink) : TransferTransport by end {
        override val link: StateFlow<ChatLink?> get() = late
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

    private fun bytes(size: Int, seed: Int = size): ByteArray = Random(seed).nextBytes(size)

    @Test
    fun aPhotoArrivesIntactOnlyAfterTheTapAndLeavesNoKeyOrPartialFileBehind() = runTest {
        val world = connected()
        val photo = bytes(THREE_CHUNKS)
        val (id, mine) = world.a.send(photo)
        settle()
        val offer = world.b.received(id)
        assertEquals("waits for the tap (FR-MEDIA-6)", TransferState.Pending, offer.transferState)
        assertFalse(offer.accepted)
        assertTrue("nothing fetched before the tap", world.b.files.partials.isEmpty())
        assertEquals(MessageState.Delivered, world.a.store.messages.getValue(id).state)

        assertEquals(Outcome.Unit, world.b.transfer.accept(id))
        settle()

        val got = world.b.received(id)
        assertEquals(TransferState.Complete, got.transferState)
        assertArrayEquals(photo, world.b.fileOf(id))
        assertNull("the transfer key is dropped once stored", got.transferKey)
        assertNull(got.partialFileName)
        assertTrue("the partial file is shredded", world.b.files.partials.isEmpty())
        val sent = checkNotNull(world.a.store.attachments[mine])
        assertEquals(TransferState.Complete, sent.transferState)
        assertNull("the sender drops its key on Done", sent.transferKey)
    }

    @Test
    fun aLargeFileResumesAfterADisconnectFromTheFirstChunkNotHeld() = runTest {
        val world = connected()
        world.b.autoAccept()
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            if (payload[0] == CHUNK && ++chunks == CUT_AFTER) world.pipe.disconnect()
            payload
        }
        val file = bytes(HUNDRED_CHUNKS)
        val (id, _) = world.a.send(file)
        settle()
        val partial = world.b.received(id)
        assertEquals(TransferState.Transferring, partial.transferState)
        assertEquals("the partial file stays for the resume", 1, world.b.files.partials.size)
        val partialName = checkNotNull(partial.partialFileName)
        val held = (world.b.files.chunksHeld(partialName, file.size.toLong()) as Outcome.Success).value
        assertTrue("part of the file arrived before the cut", held in 1..CUT_AFTER.toLong())

        val readsBefore = world.a.files.reads
        world.pipe.offerer.tapTransfer = { it }
        world.pipe.connect()
        settle()

        assertEquals(TransferState.Complete, world.b.received(id).transferState)
        assertArrayEquals(file, world.b.fileOf(id))
        assertEquals(
            "the resume sent only the chunks the partner did not hold",
            HUNDRED_CHUNKS / TransferCodec.CHUNK_SIZE - held,
            (world.a.files.reads - readsBefore).toLong(),
        )
    }

    @Test
    fun aFullChannelDelaysChunksWithoutSealingThemTwice() = runTest {
        val world = connected()
        world.b.autoAccept()
        world.pipe.offerer.transferBusy = BUSY
        val file = bytes(THREE_CHUNKS)
        val (id, _) = world.a.send(file)
        settle()
        assertArrayEquals(file, world.b.fileOf(id))
        assertEquals("each chunk read once", THREE_CHUNKS / TransferCodec.CHUNK_SIZE + 1, world.a.files.reads)
    }

    @Test
    fun aTamperedChunkFailsOnlyThatItemAndChatGoesOn() = runTest {
        val world = connected()
        world.b.autoAccept()
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            if (payload[0] == CHUNK && ++chunks == 2) {
                payload.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() }
            } else {
                payload
            }
        }
        val (id, mine) = world.a.send(bytes(THREE_CHUNKS))
        settle()

        val failed = world.b.received(id)
        assertEquals(TransferState.Failed, failed.transferState)
        assertEquals(TransferEngine.abortCode(AbortReason.Corrupt), failed.failureCode)
        assertNull(failed.transferKey)
        assertTrue("what arrived is shredded", world.b.files.partials.isEmpty())
        assertEquals(TransferState.Failed, world.a.store.attachments.getValue(mine).transferState)
        assertTrue(
            "the session is not ended",
            world.pipe.offerer.aborted.isEmpty() && world.pipe.responder.aborted.isEmpty()
        )

        val text = (world.a.chat.send("still here") as Outcome.Success).value
        settle()
        assertEquals("still here", world.b.store.messages.getValue(text).body)
    }

    @Test
    fun aFileWhoseHashDoesNotMatchTheOfferNeverStaysInTheVault() = runTest {
        val world = connected()
        world.b.autoAccept()
        val real = bytes(THREE_CHUNKS)
        val stored = world.a.files.put(real)
        val forged =
            StoredAttachment(stored.fileName, stored.byteSize, MemoryAttachmentFiles.sha256(bytes(4)), byteArrayOf(9))
        val (id, _) = world.a.send(real, file = forged)
        settle()
        assertEquals(TransferState.Failed, world.b.received(id).transferState)
        assertTrue("no vault file kept", world.b.files.vault.isEmpty())
        assertTrue(world.b.files.partials.isEmpty())
    }

    @Test
    fun aViewOnceItemIsConsumedOnceAndShreddedOnBothPhones() = runTest {
        val world = connected()
        world.b.autoAccept()
        val (id, mine) = world.a.send(bytes(THREE_CHUNKS), viewOnce = true)
        settle()
        val offer = world.b.received(id)
        assertEquals(TransferState.Complete, offer.transferState)
        assertNull("no preview at all before it is opened", offer.thumbnail)
        assertTrue("always shown with the secure window", world.b.store.messages.getValue(id).captureProtected)
        assertNull("the sender keeps no copy once it is delivered", world.a.store.attachments[mine])
        assertTrue(world.a.files.vault.isEmpty())

        assertEquals(Outcome.Success(id), world.b.chat.consumeViewOnce(id))
        settle()
        assertTrue("consumed as it opens", world.b.store.messages.getValue(id).viewOnceConsumed)
        assertEquals(Outcome.Success(id), world.b.chat.shredViewOnce(id))
        assertNull("wrapped key and thumbnail gone (FR-MEDIA-7)", world.b.store.attachments[id])
        assertTrue("file gone", world.b.files.vault.isEmpty())
        assertTrue(world.b.store.messages.getValue(id).viewOnceConsumed)
        assertTrue("the partner is told", world.a.store.messages.getValue(id).viewOnceConsumed)
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, (world.b.chat.consumeViewOnce(id) as Outcome.Failure).error.code)
    }

    @Test
    fun theDisappearingTimerReachesThePartnerAndMessagesGoOnBothPhones() = runTest {
        val world = connected()
        world.a.chat.setDisappearTimer(TIMER_SECONDS)
        settle()
        assertEquals(TIMER_SECONDS.toString(), world.b.store.settings[ChatSettingKeys.DISAPPEAR_SECONDS])

        val fromA = (world.a.chat.send("soon gone") as Outcome.Success).value
        val fromB = (world.b.chat.send("me too") as Outcome.Success).value
        settle()
        assertEquals(TIMER_SECONDS, world.b.store.messages.getValue(fromA).disappearAfterSeconds)
        assertEquals(TIMER_SECONDS, world.a.store.messages.getValue(fromB).disappearAfterSeconds)

        advanceTimeBy((TIMER_SECONDS * 2 + 1).seconds)
        runCurrent()
        for (phone in listOf(world.a, world.b)) {
            assertNull(phone.store.messages[fromA])
            assertNull(phone.store.messages[fromB])
        }
    }

    @Test
    fun pausedIncomingMediaFetchesNothingUntilResumed() = runTest {
        val world = connected()
        world.b.autoAccept()
        world.b.store.settings[ChatSettingKeys.MEDIA_PAUSED] = "1"
        val (id, _) = world.a.send(bytes(THREE_CHUNKS))
        settle()
        assertFalse("pausing turns automatic accepting off", world.b.received(id).accepted)
        world.b.transfer.accept(id)
        settle()
        assertEquals(TransferState.Pending, world.b.received(id).transferState)
        assertTrue(world.b.files.partials.isEmpty())

        world.b.store.settings.remove(ChatSettingKeys.MEDIA_PAUSED)
        world.b.transfer.wake()
        settle()
        assertEquals(TransferState.Complete, world.b.received(id).transferState)
    }

    @Test
    fun voiceNotesAreFetchedBeforePhotos() = runTest {
        val world = connected()
        world.b.store.settings[ChatSettingKeys.MEDIA_PAUSED] = "1"
        val (photo, _) = world.a.send(bytes(THREE_CHUNKS))
        val (voice, _) = world.a.send(bytes(THREE_CHUNKS, seed = 7), kind = AttachmentKind.VoiceNote)
        settle()
        world.b.transfer.accept(photo)
        world.b.transfer.accept(voice)
        val requests = ArrayList<MessageId>()
        world.pipe.responder.tapTransfer = { payload ->
            decode(payload).let { if (it is TransferMessage.Request) requests += it.id }
            payload
        }
        world.b.store.settings.remove(ChatSettingKeys.MEDIA_PAUSED)
        world.b.transfer.wake()
        settle()
        assertEquals(listOf(voice, photo), requests.map { it.text })
    }

    @Test
    fun deletingADeliveredPhotoCryptoShredsItOnBothPhones() = runTest {
        val world = connected()
        world.b.autoAccept()
        val (id, mine) = world.a.send(bytes(THREE_CHUNKS))
        settle()
        assertEquals(TransferState.Complete, world.b.received(id).transferState)

        assertEquals(Outcome.Success(id), world.a.chat.delete(id))
        settle()

        assertNull("the sender's row and wrapped key are gone (FR-MEDIA-8)", world.a.store.attachments[mine])
        assertTrue("the sender's vault file is shredded", world.a.files.vault.isEmpty())
        assertTrue(world.b.store.messages.getValue(id).deleted)
        assertNull("the partner's copy is shredded when the delete arrives", world.b.store.attachments[id])
        assertTrue(world.b.files.vault.isEmpty())
    }

    @Test
    fun deletingDuringATransferStopsItBeforeShredding() = runTest {
        val world = connected()
        world.b.autoAccept()
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            // Stalls the channel part-way, as a slow network would, so the transfer is still running.
            if (payload[0] == CHUNK && ++chunks == CUT_AFTER) world.pipe.offerer.transferBusy = Int.MAX_VALUE
            payload
        }
        val (id, mine) = world.a.send(bytes(HUNDRED_CHUNKS))
        settle()
        assertEquals(TransferState.Transferring, world.b.received(id).transferState)

        world.pipe.offerer.transferBusy = 0
        world.pipe.offerer.tapTransfer = { it }
        world.a.chat.delete(id)
        val readsAfterDelete = world.a.files.reads
        settle()

        assertEquals("no chunk is read once the message is deleted", readsAfterDelete, world.a.files.reads)
        assertNull(world.a.store.attachments[mine])
        assertTrue(world.a.files.vault.isEmpty())
        assertNull("the receiving side drops its row", world.b.store.attachments[id])
        assertTrue("and its partial file", world.b.files.partials.isEmpty())
    }

    @Test
    fun declineTellsTheSenderAndDropsTheKeyAndThumbnail() = runTest {
        val world = connected()
        val (id, mine) = world.a.send(bytes(THREE_CHUNKS))
        settle()
        assertEquals(Outcome.Unit, world.b.transfer.decline(id))
        settle()
        val declined = world.b.received(id)
        assertEquals(TransferState.Failed, declined.transferState)
        assertNull(declined.thumbnail)
        assertNull(declined.transferKey)
        val sent = world.a.store.attachments.getValue(mine)
        assertEquals(TransferEngine.abortCode(AbortReason.Declined), sent.failureCode)
    }

    @Test
    fun anOfferWaitsForAPartnerThatAnnouncesAttachments() = runTest {
        val world = World(this)
        runCurrent()
        world.pipe.features = ProtocolFeatures.SHARED_SYNC
        world.pipe.connect()
        settle()
        val (id, _) = world.a.send(bytes(THREE_CHUNKS))
        settle()
        assertNull("not offered to a partner without the feature", world.b.store.messages[id])
        assertEquals("waiting, not failed", MessageState.Queued, world.a.store.messages.getValue(id).state)

        world.pipe.disconnect()
        settle()
        world.pipe.features = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS
        world.pipe.connect()
        settle()
        assertEquals(MessageState.Delivered, world.a.store.messages.getValue(id).state)
    }

    @Test
    fun aRequestForAnythingButAnOwnWaitingItemIsRefused() = runTest {
        val world = connected()
        val (incoming, _) = world.b.send(bytes(THREE_CHUNKS))
        settle()
        val answers = ArrayList<TransferMessage>()
        world.pipe.offerer.tapTransfer = { payload ->
            answers += decode(payload)
            payload
        }
        val unknown = MessageId.of(1, ByteArray(10) { 5 })
        for (target in listOf(unknown, checkNotNull(MessageId.parse(incoming)))) {
            world.pipe.offerer.injectTransfer(
                (TransferCodec.encode(TransferMessage.Request(target, 0)) as Outcome.Success).value
            )
        }
        settle()
        assertEquals(
            listOf(
                TransferMessage.Abort(unknown, AbortReason.Unavailable),
                TransferMessage.Abort(checkNotNull(MessageId.parse(incoming)), AbortReason.Unavailable),
            ),
            answers,
        )
    }

    @Test
    fun ownAttachmentNamesAreThirtyTwoHexDigits() = runTest {
        val world = connected()
        val draft = AttachmentDraft(
            "not-hex", AttachmentKind.Photo, world.a.files.put(bytes(4)), "image/jpeg", 0, 0, 0, ByteArray(0), "", "",
            captureProtected = false, viewOnce = false, replyTo = null,
        )
        assertEquals(
            "own attachment names are 32 hex digits",
            ErrorCode.PROTOCOL_INVALID_FIELD,
            (world.a.chat.sendAttachment(draft) as Outcome.Failure).error.code,
        )
    }

    @Test
    fun theStoreAndTheWireCutFilesIntoTheSameChunks() {
        assertEquals(TransferCodec.CHUNK_SIZE, StorageSession.TRANSFER_CHUNK_SIZE)
    }

    @Test
    fun aRequestThatArrivesBeforeItsSessionsLinkIsServed() = runTest {
        val shown = MutableStateFlow<ChatLink?>(null)
        val world = World(this) { end -> LateTransport(end, LateLink(end.link, shown)) }
        runCurrent()
        world.pipe.connect()
        settle()
        world.b.autoAccept()
        val file = bytes(THREE_CHUNKS)
        val (id, _) = world.a.send(file)
        settle()
        assertNull("the sender's transfer side never saw the link update", shown.value)
        assertArrayEquals("its partner's Request was still served (protocol review H1)", file, world.b.fileOf(id))
    }

    @Test
    fun aLostDoneIsSentAgainSoTheSenderLetsGoOfTheKey() = runTest {
        val world = connected()
        world.b.autoAccept()
        world.pipe.responder.tapTransfer = { payload -> payload.takeUnless { decode(it) is TransferMessage.Done } }
        val (id, mine) = world.a.send(bytes(THREE_CHUNKS))
        settle()
        assertEquals(TransferState.Complete, world.b.received(id).transferState)
        assertEquals(TransferState.Transferring, world.a.store.attachments.getValue(mine).transferState)

        world.pipe.responder.tapTransfer = { it }
        world.pipe.disconnect()
        settle()
        world.pipe.connect()
        settle()
        val sent = world.a.store.attachments.getValue(mine)
        assertEquals(TransferState.Complete, sent.transferState)
        assertNull("the sender's key goes once Done gets through (protocol review H2)", sent.transferKey)
    }

    @Test
    fun aViewOnceCopyLeavesTheSenderWhenOpenedEvenIfDoneWasLost() = runTest {
        val world = connected()
        world.b.autoAccept()
        world.pipe.responder.tapTransfer = { payload -> payload.takeUnless { decode(it) is TransferMessage.Done } }
        val (id, mine) = world.a.send(bytes(THREE_CHUNKS), viewOnce = true)
        settle()
        assertTrue("still held while Done is lost", world.a.store.attachments.containsKey(mine))

        world.b.chat.consumeViewOnce(id)
        settle()
        assertNull("opened there: the sender's copy is shredded", world.a.store.attachments[mine])
        assertTrue(world.a.files.vault.isEmpty())
        assertTrue(world.a.store.messages.getValue(id).viewOnceConsumed)
    }

    @Test
    fun theTimerWaitsForAPartnerThatAnnouncesAttachments() = runTest {
        val world = World(this)
        runCurrent()
        world.pipe.features = ProtocolFeatures.SHARED_SYNC
        world.pipe.connect()
        settle()
        world.a.chat.setDisappearTimer(TIMER_SECONDS)
        settle()
        assertNull("type 10 never goes to an older partner", world.b.store.settings[ChatSettingKeys.DISAPPEAR_SECONDS])
        assertTrue(
            "and no session is ended over it (protocol review H3)",
            world.pipe.offerer.aborted.isEmpty() && world.pipe.responder.aborted.isEmpty(),
        )

        world.pipe.disconnect()
        settle()
        world.pipe.features = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS
        world.pipe.connect()
        settle()
        assertEquals(TIMER_SECONDS.toString(), world.b.store.settings[ChatSettingKeys.DISAPPEAR_SECONDS])
    }

    @Test
    fun lostAcksStallNothingForLong() = runTest {
        val world = connected()
        world.b.autoAccept()
        world.pipe.responder.tapTransfer = { payload -> payload.takeUnless { decode(it) is TransferMessage.Ack } }
        val file = bytes(HUNDRED_CHUNKS)
        val (id, _) = world.a.send(file)
        settle()
        assertEquals("the window filled, then nothing", TransferState.Transferring, world.b.received(id).transferState)

        advanceTimeBy(STALL_WAIT)
        runCurrent()
        assertArrayEquals("asked again from the first chunk not held (protocol review M2)", file, world.b.fileOf(id))
    }

    @Test
    fun aStalledItemRestsAndFinishesInTheSameSession() = runTest {
        val world = connected()
        world.b.autoAccept()
        // The path stops carrying chunks for longer than every ask (ADR-084): before, the item waited for the next
        // session; now it rests with back-off and is asked for again in this one.
        var dropping = true
        world.pipe.offerer.tapTransfer = { payload -> payload.takeUnless { dropping && it[0] == CHUNK } }
        val file = bytes(HUNDRED_CHUNKS)
        val (id, _) = world.a.send(file)
        settle()
        advanceTimeBy(STALLED_PAST_ASKS)
        runCurrent()
        assertEquals("nothing arrived yet", TransferState.Transferring, world.b.received(id).transferState)
        dropping = false
        advanceTimeBy(STALL_WAIT)
        runCurrent()
        assertArrayEquals("finished without a new session", file, world.b.fileOf(id))
    }

    @Test
    fun aLongStallStillRecoversInTheLastRestWithinTheSendersBudget() = runTest {
        val world = connected()
        world.b.autoAccept()
        var dropping = true
        var requests = 0
        world.pipe.offerer.tapTransfer = { payload -> payload.takeUnless { dropping && it[0] == CHUNK } }
        world.pipe.responder.tapTransfer = { payload ->
            if (decode(payload) is TransferMessage.Request) requests++
            payload
        }
        val file = bytes(HUNDRED_CHUNKS)
        val (id, _) = world.a.send(file)
        settle()
        // Past three rest rounds (protocol review H3): each round asks once, so the last one is still served.
        advanceTimeBy(LONG_STALL)
        runCurrent()
        assertTrue("the stall's rounds stay within the sender's budget ($requests)", requests < SENDER_BUDGET)
        dropping = false
        advanceTimeBy(LAST_REST_AND_FINISH)
        runCurrent()
        assertArrayEquals("finished in the last rest round", file, world.b.fileOf(id))
    }

    /** Protocol review round 3, M3: a ladder of Requests never costs more than a few copies of the file. */
    @Test
    fun aLadderOfRequestsCostsAtMostAFewCopiesOfTheFile() = runTest {
        val world = connected()
        world.b.autoAccept()
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            if (payload[0] == CHUNK) chunks++
            payload.takeUnless { it[0] == CHUNK }
        }
        val (id, _) = world.a.send(bytes(HUNDRED_CHUNKS))
        settle()
        val target = checkNotNull(MessageId.parse(id))
        val total = (HUNDRED_CHUNKS / TransferCodec.CHUNK_SIZE + 1).toLong()
        for (first in 1 until total) {
            // Requests for made-up ids in between never push the real item's count out (round 4, M1).
            val junk = MessageId.of(1, ByteArray(10) { (first % JUNK_IDS).toByte() })
            for (target2 in listOf(junk, target)) {
                world.pipe.offerer.injectTransfer(
                    (TransferCodec.encode(TransferMessage.Request(target2, first)) as Outcome.Success).value
                )
            }
            runCurrent()
        }
        settle()
        assertTrue("sealed $chunks chunks", chunks <= LADDER_BOUND_COPIES * total + SENDER_BUDGET * WINDOW)
    }

    @Test
    fun pausingStopsARunningTransferAndResumingFinishesIt() = runTest {
        val world = connected()
        world.b.autoAccept()
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            if (payload[0] == CHUNK && ++chunks == CUT_AFTER) world.pipe.offerer.transferBusy = Int.MAX_VALUE
            payload
        }
        val file = bytes(HUNDRED_CHUNKS)
        val (id, _) = world.a.send(file)
        settle()
        val running = world.b.received(id)
        assertEquals(TransferState.Transferring, running.transferState)
        val sealed = checkNotNull(running.transferKey)
        assertTrue(
            "with a partial file on disk, only the vault-sealed key is stored (ADR-069 point 9)",
            sealed.size != TransferChunksKeySize && sealed.copyOf(2).contentEquals(MemoryAttachmentFiles.SEALED_MARK),
        )

        world.b.store.settings[ChatSettingKeys.MEDIA_PAUSED] = "1"
        world.b.transfer.wake()
        settle()
        world.pipe.offerer.transferBusy = 0
        world.pipe.offerer.tapTransfer = { it }
        advanceTimeBy(STALL_WAIT)
        runCurrent()
        val partial = checkNotNull(world.b.received(id).partialFileName)
        val held = (world.b.files.chunksHeld(partial, file.size.toLong()) as Outcome.Success).value
        assertTrue("nothing more is stored while paused (security review M2)", held <= CUT_AFTER.toLong())

        world.b.store.settings.remove(ChatSettingKeys.MEDIA_PAUSED)
        world.b.transfer.wake()
        settle()
        assertArrayEquals(file, world.b.fileOf(id))
    }

    @Test
    fun aPauseFromTheSwitchMidTransferAndAQuickResumeLoseNothingAndAbortNothing() = runTest {
        val world = connected()
        world.b.autoAccept()
        var chunks = 0
        world.pipe.offerer.tapTransfer = { payload ->
            if (payload[0] == CHUNK && ++chunks == CUT_AFTER) {
                // The person pauses while the sender's window is still arriving (security re-review M1).
                world.b.store.settings[ChatSettingKeys.MEDIA_PAUSED] = "1"
                world.b.transfer.mediaPaused(true)
            }
            payload
        }
        val fromB = ArrayList<TransferMessage>()
        world.pipe.responder.tapTransfer = { payload -> payload.also { fromB += decode(it) } }
        val file = bytes(HUNDRED_CHUNKS)
        val (id, _) = world.a.send(file)
        settle()
        assertEquals(TransferState.Transferring, world.b.received(id).transferState)

        // Resumed at once. The fake pipe delivers in order without delay, so this does not reproduce chunks of the
        // first stream overlapping the new Request (re-review H1); it checks the switch path end to end.
        world.b.store.settings.remove(ChatSettingKeys.MEDIA_PAUSED)
        world.b.transfer.mediaPaused(false)
        settle()
        assertArrayEquals(file, world.b.fileOf(id))
        assertTrue("no chunk was taken as corrupt", fromB.none { it is TransferMessage.Abort })
    }

    private fun decode(payload: ByteArray): TransferMessage {
        val decoded = (TransferCodec.decode(payload, ProtocolVersion.MINOR) as Outcome.Success).value
        return (decoded as DecodedTransfer.Message).message
    }

    private companion object {
        const val CHUNK: Byte = 2
        const val THREE_CHUNKS = 40_000
        const val HUNDRED_CHUNKS = 1_600_000
        const val CUT_AFTER = 40
        const val BUSY = 5
        const val TIMER_SECONDS = 60
        const val TransferChunksKeySize = 32
        val STALL_WAIT = 90.seconds

        /** Three asks 30 seconds apart after the first Request, and the first rest begun. */
        val STALLED_PAST_ASKS = 135.seconds

        /** Asks, then rests of 1, 2 and 4 ticks with a round each: the fourth rest (8 ticks) is under way. */
        val LONG_STALL = 300.seconds
        val LAST_REST_AND_FINISH = 150.seconds

        /** The sender's Requests served per item without progress (TransferEngine.MAX_REPEATS). */
        const val SENDER_BUDGET = 8
        const val LADDER_BOUND_COPIES = 4
        const val JUNK_IDS = 97
        const val WINDOW = 64
    }
}
