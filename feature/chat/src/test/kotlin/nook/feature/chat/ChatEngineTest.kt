package nook.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.ChatEnvelope
import nook.core.protocol.chat.ChatFrame
import nook.core.protocol.chat.ChatFrames
import nook.core.protocol.chat.DecodedChatFrame
import nook.core.protocol.chat.EnvelopeKind
import nook.core.protocol.chat.MessageId
import nook.core.protocol.mailbox.SmallText
import nook.core.ratchet.RecordKind
import nook.core.signaling.mailbox.EarlyText
import nook.core.storage.db.Author
import nook.core.storage.db.MessageState
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The chat engine end to end between two phones (M5 acceptance): the real post-quantum ratchet (libsignal's desktop
 * build), in-memory stores with the database's rules and a fake chat pipe. Process death is a new engine over the
 * same store; a reconnect is a new Nook session.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // One two-phone fixture (Phone, World) serves every chat scenario.
class ChatEngineTest {

    private inner class Phone(val test: TestScope, val end: FakeChatPipe.End, private val seed: Long) {
        val store = MemoryChatStore()
        var pairing: ChatPairing? = ChatPairing(byteArrayOf(1, 2, 3), 0)
        var sharing = true

        /** Wall-clock offset: a negative step moves this phone's clock back (the scheduler keeps running). */
        var clockStep = 0L
        var incoming = 0
        var apart = 0
        val early = mutableListOf<SmallText?>()
        val changed = mutableListOf<String>()
        var together = 0
        private var incarnation = 0
        private var job = Job()
        lateinit var engine: ChatEngine
            private set

        init {
            boot()
        }

        /** A fresh process: a new engine over the same database. */
        fun boot() {
            job = Job()
            engine = ChatEngine(
                transport = end,
                store = store,
                pairing = { pairing },
                random = SeededRandomSource(seed * 1_000 + incarnation++),
                clock = SteppedClock(SchedulerClock(test.testScheduler)) { clockStep },
                scope = CoroutineScope(test.backgroundScope.coroutineContext + job),
                shareTypingAndRead = { sharing },
                onIncoming = { incoming += it },
                onQueuedApart = { text ->
                    apart++
                    early += text
                },
                onTogether = { together++ },
                onOwnChanged = { changed += it },
            )
            engine.start()
        }

        fun kill() = job.cancel()

        suspend fun send(text: String): String = (engine.send(text) as Outcome.Success).value
    }

    private inner class World(test: TestScope) {
        val pipe = FakeChatPipe()
        val a = Phone(test, pipe.offerer, seed = 1)
        val b = Phone(test, pipe.responder, seed = 2)
    }

    private fun TestScope.settle() {
        advanceTimeBy(1.seconds)
        runCurrent()
    }

    private fun TestScope.world(): World = World(this).also { runCurrent() }

    private fun TestScope.wallNow(): Long = SchedulerClock(testScheduler).nowEpochMillis()

    /** ADR-083: a message stored with no ready link asks for the partner's alert; a ready link ends the spell apart. */
    @Test
    fun aMessageStoredApartAsksForAnAlertAndMeetingEndsTheSpell() = runTest {
        val world = world()
        world.a.send("before")
        settle()
        assertEquals(1, world.a.apart)
        assertEquals(0, world.a.together)
        world.pipe.connect()
        settle()
        assertTrue(world.a.together >= 1)
        // With the link ready, a message goes directly and asks for no alert.
        world.a.send("together")
        settle()
        assertEquals(1, world.a.apart)
        world.pipe.disconnect()
        settle()
        world.a.send("after")
        settle()
        assertEquals(2, world.a.apart)
        // The partner receives nothing it was not sent: the alerts are counted, not delivered as messages.
        assertEquals(listOf("before", "together"), world.b.store.incoming().map { it.body })
    }

    /** ADR-086: plain text apart carries itself for a closed Nook; text the sender protected never does. */
    @Test
    fun plainTextApartCarriesItselfAndProtectedTextNever() = runTest {
        val world = world()
        val id = world.a.send("plain")
        settle()
        val early = world.a.early.last()!!
        assertEquals("plain", early.body)
        assertEquals(id, MessageId.fromBytes(early.id)!!.text)
        assertNull(early.replyTo)
        world.a.engine.send("guarded", captureProtected = true)
        settle()
        assertNull(world.a.early.last())
        world.a.engine.send("answer", replyTo = id)
        settle()
        assertEquals(id, MessageId.fromBytes(world.a.early.last()!!.replyTo!!)!!.text)
    }

    /** ADR-086: a message that arrived early is stored once as the partner's; the ratchet copy adds nothing. */
    @Test
    fun anEarlyTextIsStoredOnceAndTheRatchetCopyStillDelivers() = runTest {
        val world = world()
        val id = world.a.send("early hello")
        settle()
        val early = EarlyText(world.a.early.last()!!, wallNow())
        assertEquals(1, (world.b.engine.receiveEarly(listOf(early)) as Outcome.Success).value)
        assertEquals(0, (world.b.engine.receiveEarly(listOf(early)) as Outcome.Success).value)
        assertEquals(1, world.b.incoming)
        assertEquals(listOf("early hello"), world.b.store.incoming().map { it.body })
        world.pipe.connect()
        repeat(5) { settle() }
        assertEquals(listOf(id), world.b.store.incoming().map { it.id })
        assertEquals(1, world.b.incoming)
        // Delivered still means stored on the partner's phone and acknowledged over the ratchet.
        assertTrue(world.a.store.outgoing().all { it.state == MessageState.Delivered || it.state == MessageState.Read })
    }

    /** ADR-086 (security review M1): the ratchet copy is the message; an early copy that differs is corrected. */
    @Test
    fun theRatchetCopyCorrectsAnEarlyCopy() = runTest {
        val world = world()
        val id = world.a.send("the real text")
        settle()
        val real = world.a.early.last()!!
        val forged = EarlyText(SmallText(real.id, null, "something else"), wallNow())
        assertEquals(1, (world.b.engine.receiveEarly(listOf(forged)) as Outcome.Success).value)
        world.pipe.connect()
        repeat(5) { settle() }
        assertEquals("the real text", world.b.store.messages[id]!!.body)
        assertEquals(1, world.b.store.incoming().size)
    }

    /**
     * ADR-086 (round 2, H1 and M-2): Read is never claimed for what the partner did not see. An early copy read before
     * the phones met may stay Delivered at the sender until a later message is read; no extra Read goes.
     */
    @Test
    fun anEarlyCopyNeverMakesTheSenderClaimRead() = runTest {
        val world = world()
        val photoLike = world.a.send("first, not sent early here")
        val id = world.a.send("read me early")
        settle()
        world.b.engine.receiveEarly(listOf(EarlyText(world.a.early.last()!!, wallNow())))
        world.b.engine.markRead()
        settle()
        world.pipe.connect()
        repeat(5) { settle() }
        assertEquals(MessageState.Delivered, world.a.store.messages[photoLike]!!.state)
        assertEquals(MessageState.Delivered, world.a.store.messages[id]!!.state)
    }

    /** ADR-086 (security review round 2, M-1): an early copy after the ratchet copy changes nothing. */
    @Test
    fun aLateEarlyCopyNeverOverwritesTheRatchetCopy() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        world.pipe.disconnect()
        settle()
        val id = world.a.send("the real text")
        settle()
        val real = world.a.early.last()!!
        world.pipe.connect()
        repeat(5) { settle() }
        assertEquals("the real text", world.b.store.messages[id]!!.body)
        val forged = EarlyText(SmallText(real.id, null, "forged"), wallNow())
        assertEquals(0, (world.b.engine.receiveEarly(listOf(forged)) as Outcome.Success).value)
        assertEquals("the real text", world.b.store.messages[id]!!.body)
    }

    /** ADR-086 (round 2, M4): a text that says more waits shows it until the phones meet. */
    @Test
    fun moreWaitingShowsUntilThePhonesMeet() = runTest {
        val world = world()
        world.a.send("hi")
        settle()
        val early = EarlyText(world.a.early.last()!!.withEarlierWaiting(), wallNow())
        world.b.engine.receiveEarly(listOf(early))
        assertTrue(world.b.engine.moreWaiting.value)
        world.pipe.connect()
        repeat(5) { settle() }
        assertFalse(world.b.engine.moreWaiting.value)
    }

    /** ADR-086 (security review H1): a message deleted for both never comes back through a late early copy. */
    @Test
    fun aDeletedMessageIsNotResurrectedByALateEarlyCopy() = runTest {
        val world = world()
        val id = world.a.send("take it back")
        settle()
        val early = EarlyText(world.a.early.last()!!, wallNow())
        assertTrue(world.a.engine.delete(id) is Outcome.Success)
        assertEquals(listOf(id), world.a.changed)
        world.pipe.connect()
        repeat(5) { settle() }
        assertEquals(0, (world.b.engine.receiveEarly(listOf(early)) as Outcome.Success).value)
        val row = world.b.store.messages[id]
        assertTrue(row == null || (row.deleted && row.body == null))
    }

    /** ADR-086 (protocol review M3): own edits report the id, so a text not yet sent early is withdrawn. */
    @Test
    fun ownEditsReportTheMessage() = runTest {
        val world = world()
        val id = world.a.send("draft")
        settle()
        assertTrue(world.a.engine.edit(id, "final") is Outcome.Success)
        assertEquals(listOf(id), world.a.changed)
        // Someone else's message is not this phone's to withdraw.
        assertTrue(world.a.engine.edit("not-an-id", "x") is Outcome.Failure)
        assertEquals(listOf(id), world.a.changed)
    }

    /** ADR-086: nothing arrives early without a verified partner. */
    @Test
    fun earlyTextsNeedAPartner() = runTest {
        val world = world()
        world.a.send("hi")
        settle()
        world.b.pairing = null
        val early = EarlyText(world.a.early.last()!!, wallNow())
        val refused = world.b.engine.receiveEarly(listOf(early)) as Outcome.Failure
        assertEquals(ErrorCode.PEER_NO_PARTNER, refused.error.code)
        assertTrue(world.b.store.incoming().isEmpty())
    }

    /** ADR-083: only a new message asks for an alert; changes, reactions and typing apart never do. */
    @Test
    fun editsReactionsDeletionsAndTypingApartAskForNoAlert() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        val mine = world.a.send("first")
        val theirs = world.b.send("reply")
        settle()
        world.pipe.disconnect()
        settle()
        val before = world.a.apart
        world.a.engine.edit(mine, "first, edited")
        world.a.engine.react(theirs, "\u2764\uFE0F")
        world.a.engine.typing(true)
        world.a.engine.delete(mine)
        settle()
        assertEquals(before, world.a.apart)
    }

    @Test
    fun aHundredMessagesKeepCorrectStatesAcrossProcessDeathAndReconnects() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        val sentByA = ArrayList<String>()
        val sentByB = ArrayList<String>()
        for (round in 0 until HUNDRED) {
            if (round % 2 == 0) sentByA += world.a.send("a$round") else sentByB += world.b.send("b$round")
            settle()
            when (round) {
                // The partner's app dies mid-conversation and comes back on a new session.
                25 -> {
                    world.b.kill()
                    world.pipe.disconnect()
                    settle()
                    world.b.boot()
                    world.pipe.connect()
                    settle()
                }
                // The link drops while messages are queued on both sides.
                50 -> {
                    world.pipe.disconnect()
                    settle()
                    sentByA += world.a.send("offline-a")
                    sentByB += world.b.send("offline-b")
                    settle()
                    assertEquals(1, world.a.store.waiting())
                    assertEquals(MessageState.Queued, world.a.store.messages[sentByA.last()]!!.state)
                    world.pipe.connect()
                    settle()
                }
                // Both die at once.
                75 -> {
                    world.a.kill()
                    world.b.kill()
                    world.pipe.disconnect()
                    world.a.boot()
                    world.b.boot()
                    world.pipe.connect()
                    settle()
                }
            }
        }
        settle()
        assertEquals(sentByA, world.b.store.incoming().map { it.id })
        assertEquals(sentByB, world.a.store.incoming().map { it.id })
        assertEquals(sentByA.size + sentByB.size, HUNDRED + 2)
        listOf(world.a, world.b).forEach { phone ->
            assertEquals("every message reached the partner's storage", 0, phone.store.waiting())
            assertTrue(phone.store.outgoing().all { it.state == MessageState.Delivered })
        }
        assertEquals(listOf("a0", "a2"), world.b.store.incoming().take(2).map { it.body })
        // Reading moves the partner's states to Read, cumulatively.
        world.b.engine.markRead()
        settle()
        assertTrue(world.a.store.outgoing().all { it.state == MessageState.Read })
        assertTrue(world.b.store.outgoing().all { it.state == MessageState.Delivered })
    }

    @Test
    fun anOfflineQueueIsDeliveredAfterTheSessionComesUp() = runTest {
        val world = world()
        val ids = (1..10).map { world.a.send("queued $it") }
        settle()
        assertEquals(10, world.a.store.waiting())
        assertTrue(world.a.store.outgoing().all { it.state == MessageState.Queued })
        world.pipe.connect()
        settle()
        assertEquals(0, world.a.store.waiting())
        assertEquals(ids, world.b.store.incoming().map { it.id })
        assertEquals(10, world.b.incoming)
    }

    @Test
    fun aLostReceiptMeansAResendThatIsAppliedOnce() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        // Every frame from B is lost: A's message arrives and is stored, but its receipt never comes back.
        world.pipe.responder.drop = { true }
        val id = world.a.send("hello")
        settle()
        assertEquals(1, world.b.store.incoming().size)
        assertEquals(MessageState.Sent, world.a.store.messages[id]!!.state)
        world.pipe.responder.drop = { false }
        world.pipe.disconnect()
        settle()
        world.pipe.connect()
        settle()
        assertEquals("the re-send was recognised", 1, world.b.store.incoming().size)
        assertEquals(1, world.b.incoming)
        assertEquals(MessageState.Delivered, world.a.store.messages[id]!!.state)
        assertEquals(2, world.a.store.messages[id]!!.retryCount)
    }

    @Test
    fun editsDeletionsAndReactionsReachThePartnerAndTheLatestWins() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        val mine = world.a.send("first")
        val theirs = world.b.send("reply")
        settle()
        world.a.engine.edit(mine, "first, edited")
        world.a.engine.react(theirs, "\u2764\uFE0F")
        world.b.engine.react(mine, "\uD83D\uDC4D")
        settle()
        assertEquals("first, edited", world.b.store.messages[mine]!!.body)
        assertTrue(world.b.store.messages[mine]!!.edited)
        assertEquals("\u2764\uFE0F", world.b.store.reactions[theirs to Author.Partner]!!.emoji)
        assertEquals("\uD83D\uDC4D", world.a.store.reactions[mine to Author.Partner]!!.emoji)
        // Changes made offline go on the next session; a removal is an empty reaction.
        world.pipe.disconnect()
        settle()
        world.a.engine.react(theirs, "")
        world.a.engine.delete(mine)
        settle()
        world.a.kill()
        world.a.boot()
        world.pipe.connect()
        settle()
        assertEquals("", world.b.store.reactions[theirs to Author.Partner]!!.emoji)
        assertTrue(world.b.store.messages[mine]!!.deleted)
        assertNull(world.b.store.messages[mine]!!.body)
        // An edit of a message that is not the sender's own is refused.
        assertTrue(world.a.engine.edit(theirs, "not mine") is Outcome.Failure)
        // Deleting the partner's message removes it here only.
        world.a.engine.delete(theirs)
        settle()
        assertTrue(world.a.store.messages[theirs]!!.deleted)
        assertFalse(world.b.store.messages[theirs]!!.deleted)
    }

    @Test
    fun aPhoneThatLostItsRatchetStateGetsANewSession() {
        for (loser in listOf("offerer", "responder")) {
            runTest {
                val world = world()
                world.pipe.connect()
                settle()
                world.a.send("before")
                settle()
                val phone = if (loser == "offerer") world.a else world.b
                phone.kill()
                world.pipe.disconnect()
                // Only the session is lost (for example a damaged record): the identity, and so the pin, stays.
                val records = phone.store.records
                records.ids(RecordKind.Session).forEach { records.delete(RecordKind.Session, it) }
                phone.boot()
                world.pipe.connect()
                settle()
                val fromA = world.a.send("after a")
                val fromB = world.b.send("after b")
                settle()
                assertEquals(MessageState.Delivered, world.a.store.messages[fromA]!!.state)
                assertEquals(MessageState.Delivered, world.b.store.messages[fromB]!!.state)
                assertEquals(listOf("before", "after a"), world.b.store.incoming().map { it.body })
            }
        }
    }

    @Test
    fun aBacklogNeverRunsIntoAnOffererThatLostItsSession() = runTest {
        // Protocol review N-M1: the responder used to send its backlog under the session the offerer had lost, and
        // enough of them ended the session as an attack.
        val world = world()
        world.pipe.connect()
        settle()
        world.a.send("before")
        settle()
        world.a.kill()
        world.pipe.disconnect()
        val records = world.a.store.records
        records.ids(RecordKind.Session).forEach { records.delete(RecordKind.Session, it) }
        world.a.boot()
        val queued = (1..BACKLOG).map { world.b.send("queued $it") }
        settle()
        world.pipe.connect()
        settle()
        assertTrue(world.pipe.offerer.aborted.isEmpty() && world.pipe.responder.aborted.isEmpty())
        queued.forEach { assertEquals(MessageState.Delivered, world.b.store.messages[it]!!.state) }
        assertEquals(BACKLOG, world.a.store.incoming().count { it.body?.startsWith("queued") == true })
    }

    @Test
    fun chatThatOpensPartWayThroughASessionStillWorks() = runTest {
        // Protocol review N-M4: the partner's bundle went by while this phone could not open chat.
        for (late in listOf("offerer", "responder")) {
            val world = world()
            val phone = if (late == "offerer") world.a else world.b
            val pairing = phone.pairing
            phone.pairing = null
            world.pipe.connect()
            settle()
            phone.pairing = pairing
            advanceTimeBy(LATE_OPEN)
            settle()
            val fromA = world.a.send("to b")
            val fromB = world.b.send("to a")
            settle()
            assertEquals(late, MessageState.Delivered, world.a.store.messages[fromA]!!.state)
            assertEquals(late, MessageState.Delivered, world.b.store.messages[fromB]!!.state)
            assertTrue(late, world.pipe.offerer.aborted.isEmpty() && world.pipe.responder.aborted.isEmpty())
        }
    }

    @Test
    fun theFirstFramesAreRatchetBundlesAndNothingGoesOutUnderNoSession() = runTest {
        val world = world()
        val seen = ArrayList<ChatFrame>()
        world.pipe.offerer.drop = { payload ->
            val decoded = ChatFrames.decode(payload, ProtocolVersion.MINOR)
            ((decoded as? Outcome.Success)?.value as? DecodedChatFrame.Frame)?.let { seen += it.frame }
            false
        }
        world.pipe.connect()
        settle()
        assertTrue(seen.first() is ChatFrame.Bundle)
        assertTrue((seen.first() as ChatFrame.Bundle).bundle.needSession)
        assertTrue("then the session's first ratchet message", seen.drop(1).all { it is ChatFrame.Fragment })
    }

    @Test
    fun typingShowsAndClearsByItself() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        world.a.engine.typing(true)
        runCurrent()
        assertTrue(world.b.engine.partnerTyping.value)
        advanceTimeBy(ChatEngine.TYPING_TIMEOUT + 1.seconds)
        runCurrent()
        assertFalse(world.b.engine.partnerTyping.value)
        world.a.engine.typing(true)
        runCurrent()
        assertTrue(world.b.engine.partnerTyping.value)
        world.a.send("done")
        settle()
        assertFalse("a message ends typing", world.b.engine.partnerTyping.value)
    }

    @Test
    fun aNewPairingStartsWithCleanRatchetState() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        world.a.send("old partner")
        settle()
        assertTrue(world.a.store.records.size > 1)
        world.pipe.disconnect()
        settle()
        world.a.pairing = ChatPairing(byteArrayOf(9, 9, 9), wallNow())
        world.b.pairing = ChatPairing(byteArrayOf(9, 9, 9), wallNow())
        world.pipe.connect()
        settle()
        // Bound to the new pairing: both phones erased the old identities, pins and sessions, and chat works again.
        val id = world.a.send("new")
        settle()
        assertEquals(MessageState.Delivered, world.a.store.messages[id]!!.state)
    }

    @Test
    fun aBusyChannelIsRetriedAndInvalidInputIsRefused() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        world.pipe.offerer.busy = 5
        val id = world.a.send("patience")
        settle()
        assertEquals(MessageState.Delivered, world.a.store.messages[id]!!.state)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (world.a.engine.send("   ") as Outcome.Failure).error.code)
        val long = "x".repeat(nook.core.protocol.chat.ChatCodec.MAX_TEXT_BYTES + 1)
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, (world.a.engine.send(long) as Outcome.Failure).error.code)
        world.a.store.locked = true
        assertEquals(ErrorCode.STORAGE_LOCKED, (world.a.engine.send("locked") as Outcome.Failure).error.code)
    }

    @Test
    fun aMaximumSizeMessageCrossesInFragments() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        val body = "\u00e9".repeat(nook.core.protocol.chat.ChatCodec.MAX_TEXT_BYTES / 2)
        val id = world.a.send(body)
        settle()
        assertEquals(body, world.b.store.messages[id]!!.body)
        assertEquals(MessageState.Delivered, world.a.store.messages[id]!!.state)
    }

    @Test
    fun deletingAMessageBeforeItWasDeliveredNeverWedgesChat() = runTest {
        // Protocol review H2: a deleted, unsent message used to loop the outbox forever.
        val world = world()
        val gone = world.a.send("oops")
        world.a.engine.delete(gone)
        val kept = world.a.send("kept")
        settle()
        world.pipe.connect()
        settle()
        assertEquals(MessageState.Delivered, world.a.store.messages[kept]!!.state)
        assertNull("the deleted message never left", world.b.store.messages[gone])
        assertEquals(0, world.a.store.waiting())
        // The engine still answers.
        assertTrue(world.a.engine.send("still here") is Outcome.Success)
    }

    @Test
    fun aReadReceiptNeverCoversAMessageThePartnerDidNotStore() = runTest {
        // Security review H3 and protocol review H3: Read only follows Delivered (rule 17).
        val world = world()
        world.pipe.connect()
        settle()
        world.pipe.offerer.drop = { true }
        val lost = world.a.send("lost")
        settle()
        world.pipe.offerer.drop = { false }
        val kept = world.a.send("kept")
        settle()
        world.b.engine.markRead()
        settle()
        assertEquals(MessageState.Read, world.a.store.messages[kept]!!.state)
        assertEquals(MessageState.Sent, world.a.store.messages[lost]!!.state)
        assertEquals(1, world.a.store.waiting())
        world.pipe.disconnect()
        settle()
        world.pipe.connect()
        settle()
        assertEquals("sent again and stored", "lost", world.b.store.messages[lost]!!.body)
        assertEquals(MessageState.Delivered, world.a.store.messages[lost]!!.state)
    }

    @Test
    fun nothingFromAnEarlierPairingReachesANewPartner() = runTest {
        // Security review H1: queued messages, read positions and changes belong to the pairing they were made in.
        val world = world()
        world.pipe.connect()
        settle()
        val old = world.b.send("from the old partner")
        settle()
        world.pipe.disconnect()
        settle()
        val stale = world.a.send("queued for the old partner")
        world.a.engine.react(old, "\uD83D\uDC4D")
        settle()
        advanceTimeBy(1.seconds)
        world.a.pairing = ChatPairing(byteArrayOf(7, 7, 7), wallNow())
        world.b.pairing = ChatPairing(byteArrayOf(7, 7, 7), wallNow())
        val bStore = world.b.store
        bStore.messages.keys.toList().forEach { bStore.messages.remove(it) }
        world.a.engine.markRead()
        world.pipe.connect()
        settle()
        assertNull(world.b.store.messages[stale])
        assertEquals(MessageState.Failed, world.a.store.messages[stale]!!.state)
        assertTrue("no reaction to an old message", world.b.store.reactions.isEmpty())
        val fresh = world.a.send("hello, new partner")
        settle()
        assertEquals(MessageState.Delivered, world.a.store.messages[fresh]!!.state)
    }

    @Test
    fun deletionsOfRestoredMessagesReachTheOtherPhoneBothWays() = runTest {
        // ADR-072 amendment item 13: a restored phone paired after its messages were written, yet they are of this
        // pairing, so "delete for both" works on them in both directions (security review H2, protocol review H1).
        val world = world()
        world.pipe.connect()
        settle()
        val fromA = world.a.send("from A, later restored")
        val fromB = world.b.send("from B, later restored")
        settle()
        world.pipe.disconnect()
        settle()
        advanceTimeBy(1.seconds)
        // B is the restored phone: its pairing time is the restore's, and both rows came in by the restore.
        world.b.pairing = ChatPairing(byteArrayOf(1, 2, 3), wallNow())
        world.b.store.restored += listOf(fromA, fromB)
        world.pipe.connect()
        settle()
        world.a.engine.delete(fromA)
        world.b.engine.delete(fromB)
        settle()
        assertTrue("A's deletion applies on the restored phone", world.b.store.messages[fromA]!!.deleted)
        assertTrue("the restored phone's deletion reaches A", world.a.store.messages[fromB]!!.deleted)
    }

    @Test
    fun malformedOrSplicedInputEndsTheSessionAsASecurityFailure() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        val epoch = world.pipe.responder.link.value!!.epoch
        // A continuation with no start: a splice of two envelopes (security review M1, protocol review H4).
        world.pipe.responder.inject(ChatFrames.encode(ChatFrame.Fragment(false, true, byteArrayOf(1, 2, 3))))
        settle()
        assertEquals(listOf(epoch), world.pipe.responder.aborted)
        world.pipe.connect()
        settle()
        val next = world.pipe.responder.link.value!!.epoch
        world.pipe.responder.inject(byteArrayOf(99, 0, 0))
        settle()
        assertEquals(listOf(epoch, next), world.pipe.responder.aborted)
        // A fresh session still carries chat.
        world.pipe.connect()
        settle()
        val id = world.a.send("after")
        settle()
        assertEquals(MessageState.Delivered, world.a.store.messages[id]!!.state)
    }

    @Test
    fun authenticationFailuresAskForANewSessionThenEndTheSession() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        val forged = ChatEnvelope(EnvelopeKind.Signal, ByteArray(FORGED_SIZE) { it.toByte() }).encode()
        repeat(ChatEngine.MAX_AUTH_FAILURES - 1) {
            ChatFrames.fragments(forged).forEach { world.pipe.responder.inject(ChatFrames.encode(it)) }
        }
        settle()
        assertTrue("a few failures never end a session", world.pipe.responder.aborted.isEmpty())
        ChatFrames.fragments(forged).forEach { world.pipe.responder.inject(ChatFrames.encode(it)) }
        settle()
        assertEquals(1, world.pipe.responder.aborted.size)
    }

    @Test
    fun aDifferentRatchetIdentityIsASafetyNoticeAndStopsChat() = runTest {
        // Protocol review M2, security review M3.
        val world = world()
        world.pipe.connect()
        settle()
        world.a.send("before")
        settle()
        world.b.kill()
        world.pipe.disconnect()
        world.b.store.records.clear() // A new ratchet identity under the same pairing: the pin must refuse it.
        world.b.boot()
        world.pipe.connect()
        settle()
        assertTrue(world.a.engine.securityAlert.value)
        val after = world.a.send("after")
        settle()
        assertTrue(world.a.store.messages[after]!!.state != MessageState.Delivered)
    }

    @Test
    fun typingAndReadReceiptsAreNeverSentWhileNotShared() = runTest {
        // Rule 11: off means not transmitted, verifiably.
        val world = world()
        world.pipe.connect()
        settle()
        world.b.sharing = false
        val id = world.a.send("hi")
        settle()
        val before = world.pipe.responder.frames
        world.b.engine.typing(true)
        world.b.engine.markRead()
        settle()
        assertEquals("nothing left the phone", before, world.pipe.responder.frames)
        assertFalse(world.a.engine.partnerTyping.value)
        assertEquals(MessageState.Delivered, world.a.store.messages[id]!!.state)
        // Turned back on, what was read meanwhile stays unshared (security review L5); new reads go again.
        world.b.sharing = true
        world.b.engine.markRead()
        settle()
        assertEquals(MessageState.Delivered, world.a.store.messages[id]!!.state)
        val later = world.a.send("later")
        settle()
        world.b.engine.markRead()
        settle()
        assertEquals(MessageState.Read, world.a.store.messages[later]!!.state)
    }

    @Test
    fun aStallInTheMiddleOfAMessageNeverSplicesItWithTheNext() = runTest {
        // Protocol review H4: once a message's first piece left, the rest follows on the same session.
        val world = world()
        world.pipe.connect()
        settle()
        var armed = true
        world.pipe.offerer.drop = { _ ->
            if (armed) {
                armed = false
                world.pipe.offerer.busy = STALL
            }
            false
        }
        val big = world.a.send("\u00e9".repeat(ChatCodec.MAX_TEXT_BYTES / 2))
        val next = world.a.send("next")
        advanceTimeBy(STALL_TIME)
        settle()
        assertTrue(world.pipe.responder.aborted.isEmpty() && world.pipe.offerer.aborted.isEmpty())
        assertEquals(MessageState.Delivered, world.a.store.messages[big]!!.state)
        assertEquals(MessageState.Delivered, world.a.store.messages[next]!!.state)
    }

    @Test
    fun ownIdentifiersKeepIncreasingWhenTheClockStepsBackAcrossARestart() = runTest {
        // Protocol review M9.
        val world = world()
        world.pipe.connect()
        settle()
        val first = world.a.send("first")
        settle()
        // Process death ends the Nook session with the app, as on a phone.
        world.a.kill()
        world.pipe.disconnect()
        world.a.clockStep = -CLOCK_STEP
        world.a.boot()
        world.pipe.connect()
        settle()
        val second = world.a.send("second")
        settle()
        assertTrue(MessageId.parse(second)!! > MessageId.parse(first)!!)
        assertEquals(MessageState.Delivered, world.a.store.messages[second]!!.state)
    }

    /** A wall clock moved by [step]; monotonic time is untouched, as on a phone. */
    private class SteppedClock(private val base: NookClock, private val step: () -> Long) : NookClock {
        override fun nowEpochMillis(): Long = base.nowEpochMillis() + step()

        override fun monotonicNanos(): Long = base.monotonicNanos()

        override fun bootElapsedMillis(): Long = base.bootElapsedMillis()
    }

    private companion object {
        const val HUNDRED = 100
        const val FORGED_SIZE = 120
        const val STALL = 120
        val STALL_TIME = 30.seconds
        const val CLOCK_STEP = 3_600_000L
        const val BACKLOG = 12
        val LATE_OPEN = 3.seconds
    }
}
