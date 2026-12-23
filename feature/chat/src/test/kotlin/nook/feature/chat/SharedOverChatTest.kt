package nook.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.shared.SharedEngine
import nook.core.shared.SharedList
import nook.core.shared.SharedType
import nook.core.shared.SharedTypes
import nook.core.shared.ValueCodec
import nook.core.storage.db.MessageState
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Shared collections sync carried inside the chat ratchet between two phones (M5A, ADR-066): the real post-quantum
 * ratchet, both engines, in-memory stores and the fake chat pipe. Shows that edits made online, offline and across
 * process death converge, that nothing flows to a partner whose version does not announce the feature, and that a
 * large sync does not hold chat back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedOverChatTest {

    private inner class Phone(val test: TestScope, val end: FakeChatPipe.End, private val seed: Long) {
        val chatStore = MemoryChatStore()
        val sharedStore = MemorySharedStore()
        private var incarnation = 0
        private var job = Job()
        lateinit var chat: ChatEngine
            private set
        lateinit var shared: SharedEngine
            private set
        lateinit var list: SharedList<String>
            private set

        init {
            boot()
        }

        /** A fresh process: new engines over the same databases. */
        fun boot() {
            // A child of the background scope, so the test ends the engines (and their watchdog) when it finishes.
            job = Job(test.backgroundScope.coroutineContext[Job])
            val scope = CoroutineScope(test.backgroundScope.coroutineContext + job)
            val clock = SchedulerClock(test.testScheduler)
            shared = SharedEngine(sharedStore, TYPES, SeededRandomSource(seed * 7_919 + incarnation), clock, scope)
            shared.start()
            chat = ChatEngine(
                transport = end,
                store = chatStore,
                pairing = { ChatPairing(byteArrayOf(1, 2, 3), 0) },
                random = SeededRandomSource(seed * 1_000 + incarnation++),
                clock = clock,
                scope = scope,
                shareTypingAndRead = { true },
                onIncoming = {},
                shared = shared,
            )
            chat.start()
            list = SharedList(shared, COLLECTION, ENTRY, Utf8)
        }

        fun kill() = job.cancel()

        suspend fun append(text: String): MessageId =
            (list.insert(text, after = last(), before = null) as Outcome.Success).value

        fun idOf(text: String): MessageId = checkNotNull(
            sharedStore.visible(
                COLLECTION.text
            ).first { it.value?.decodeToString() == text }.let { MessageId.parse(it.item) },
        )

        fun last(): MessageId? = sharedStore.visible(COLLECTION.text).lastOrNull()?.let { MessageId.parse(it.item) }

        fun texts(): List<String> = sharedStore.visible(COLLECTION.text).map { String(it.value!!, Charsets.UTF_8) }
    }

    private inner class World(test: TestScope) {
        val pipe = FakeChatPipe()
        val a = Phone(test, pipe.offerer, seed = 1)
        val b = Phone(test, pipe.responder, seed = 2)
    }

    private fun TestScope.settle() {
        advanceTimeBy(SETTLE)
        runCurrent()
    }

    private fun TestScope.world(): World = World(this).also { runCurrent() }

    @Test
    fun editsConvergeOnlineOfflineAndAcrossProcessDeath() = runTest {
        val world = world()
        world.pipe.connect()
        settle()
        world.a.append("milk")
        world.b.append("eggs")
        settle()
        assertEquals(world.a.texts(), world.b.texts())
        assertEquals(setOf("milk", "eggs"), world.a.texts().toSet())

        // Both edit while apart, one of them removes what the other renamed.
        world.pipe.disconnect()
        settle()
        val milk = world.a.idOf("milk")
        world.a.append("bread")
        world.b.list.remove(milk)
        world.a.list.update(milk, "oat milk")
        settle()

        // The partner's app dies before they meet again.
        world.b.kill()
        world.b.boot()
        world.pipe.connect()
        settle()
        assertEquals(world.a.texts(), world.b.texts())
        assertEquals(setOf("eggs", "bread"), world.b.texts().toSet())

        world.b.append("tea")
        settle()
        assertEquals(world.a.texts(), world.b.texts())
        assertEquals(listOf("eggs", "bread", "tea").sorted(), world.a.texts().sorted())
    }

    @Test
    fun nothingIsSentToAPartnerWithoutTheFeature() = runTest {
        val world = world()
        world.pipe.features = 0
        world.pipe.connect()
        settle()
        world.a.append("hidden")
        settle()
        assertTrue(world.b.texts().isEmpty())
        assertTrue(world.b.sharedStore.row(COLLECTION.text) == null)

        // The partner updates (a new session announcing the bit): everything written meanwhile arrives then.
        world.pipe.disconnect()
        world.pipe.features = ProtocolFeatures.SHARED_SYNC
        world.pipe.connect()
        settle()
        assertEquals(listOf("hidden"), world.b.texts())
    }

    @Test
    fun aLargeSyncDoesNotHoldChatBack() = runTest {
        val world = world()
        repeat(BIG) { world.a.append("item $it") }
        world.pipe.connect()
        val sent = (world.a.chat.send("still here") as Outcome.Success).value
        val chatFramesBefore = world.a.end.frames
        settle()
        assertEquals(MessageState.Delivered, world.a.chatStore.messages[sent]!!.state)
        assertEquals(BIG, world.b.texts().size)
        assertEquals(world.a.texts(), world.b.texts())
        assertTrue("the sync travelled in batches", world.a.end.frames - chatFramesBefore > BIG / 64)
    }

    @Test
    fun syncSurvivesAChatLoopBlockedLongerThanASharedSendWaits() = runTest {
        // Protocol review H1: a shared send that times out while the chat loop is blocked is never sent twice, and the
        // sync recovers once the channel drains.
        val world = world()
        world.pipe.connect()
        settle()
        world.a.append("before")
        settle()
        world.pipe.offerer.busy = BLOCKED
        world.a.chat.send("\u00e9".repeat(LONG_TEXT))
        repeat(DURING) { world.a.append("during $it") }
        world.b.append("from b")
        repeat(BLOCKED_ROUNDS) { settle() }
        assertTrue(world.pipe.offerer.aborted.isEmpty() && world.pipe.responder.aborted.isEmpty())
        assertEquals(world.a.texts(), world.b.texts())
        assertEquals(DURING + 2, world.b.texts().size)
        // No operation arrived twice: the partner's log holds each write once.
        assertEquals(world.a.sharedStore.allOps(COLLECTION.text).size, world.b.sharedStore.allOps(COLLECTION.text).size)
    }

    private object Utf8 : ValueCodec<String> {
        override fun encode(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

        override fun decode(bytes: ByteArray): String? = bytes.decodeToString()
    }

    private companion object {
        const val LIST = 1
        const val ENTRY = 1
        const val BIG = 600
        const val BLOCKED = 400
        const val DURING = 80
        const val BLOCKED_ROUNDS = 4
        const val LONG_TEXT = 6000
        val TYPES = SharedTypes(listOf(SharedType(LIST, setOf(ENTRY))))
        val COLLECTION = CollectionId.singleton(LIST)
        val SETTLE = 60.seconds
    }
}
