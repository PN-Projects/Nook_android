package nook.feature.intimacy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.shared.OpKind
import nook.core.shared.LinkSend
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLink
import nook.core.shared.SharedStore
import nook.core.shared.SharedTx
import nook.core.shared.SharedTypes
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedOpEntity
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import nook.feature.intimacy.store.IntimacyVault
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** One phone: its shared store and engine, its Intimacy vault (a fake Keystore wrapper) and its space. */
class IntimacyPhone(val rank: Int, test: TestScope, seed: Long, dir: File) {
    val store = MemorySharedStore()

    /** Runs once, just before the next transaction on this phone's shared store (a lock landing inside a write). */
    var beforeNextTransaction: (() -> Unit)? = null

    /** While set: every change of this phone's that removes an item of this collection fails (STORAGE_IO). */
    @Volatile
    var failRemovesIn: nook.core.protocol.shared.CollectionId? = null

    private val hooked = object : SharedStore by store {
        override suspend fun <T> transaction(block: (SharedTx) -> T): Outcome<T> {
            beforeNextTransaction?.let { hook ->
                beforeNextTransaction = null
                hook()
            }
            val failing = failRemovesIn?.text ?: return store.transaction(block)
            return try {
                store.transaction { tx -> block(FailingRemoves(tx, failing)) }
            } catch (_: InjectedFault) {
                // The store rolled the whole transaction back, as a database fault would.
                failure(ErrorCode.STORAGE_IO)
            }
        }
    }
    val engine = SharedEngine(
        hooked,
        SharedTypes(IntimacyCollections.sharedTypes),
        SeededRandomSource(seed),
        SchedulerClock(test.testScheduler),
        test.backgroundScope,
    ).also { it.start() }
    val wrapper = FakeKeyWrapper(SeededRandomSource(seed + WRAPPER_SEED))
    internal val vault = IntimacyVault(dir, wrapper, SeededRandomSource(seed + VAULT_SEED))

    /** Whether content may be shown (false: the app lock hides it, ADR-084). */
    val shown = MutableStateFlow(true)

    /** Whether storage is open (StorageSession.isUnlocked); the app lock hides content before it closes storage. */
    val storageOpen = MutableStateFlow(true)

    /** This phone's call, as feature:call would answer through the app (ADR-121 item 1). */
    val call = FakeCallPort()

    /** "Pause incoming media" as the chat's stored setting would answer it through the app (FR-MEDIA-6). */
    @Volatile
    var mediaPaused = false

    /** The port the space is given, passed explicitly (it has no default, re-review L1). */
    val media = object : nook.feature.intimacy.media.IntimacyMediaPort {
        override suspend fun incomingPaused(): Boolean = mediaPaused
    }
    val space = IntimacySpace(
        engine,
        vault,
        shown,
        storageOpen,
        SeededRandomSource(seed + SPACE_SEED),
        test.backgroundScope,
        StandardTestDispatcher(test.testScheduler),
        callPort = call,
        mediaPort = media,
    ).also { it.start() }

    internal val view: OpenView get() = (space.state.value as SpaceState.Open).view

    internal val phase: Phase get() = view.activity.phase

    /** Every value bytes this phone holds in the shared tables, operations and items alike. */
    fun sharedBytes(): List<ByteArray> {
        val all = IntimacyCollections.content + IntimacyCollections.keys
        return all.flatMap { c ->
            store.allOps(c.text).mapNotNull { it.value } + store.allItems(c.text).mapNotNull { it.value }
        }
    }

    /** Operations this phone ever wrote or received in the mode's collections. */
    fun opCount(): Int = (IntimacyCollections.content + IntimacyCollections.keys).sumOf { store.allOps(it.text).size }

    /** Present items of [collection] in the shared tables. */
    fun visible(collection: nook.core.protocol.shared.CollectionId): Int = store.visible(collection.text).size

    private class InjectedFault : RuntimeException()

    private class FailingRemoves(private val tx: SharedTx, private val collection: String) : SharedTx by tx {
        override fun insertOp(op: SharedOpEntity): Boolean {
            val remove = op.author == SharedAuthor.MINE && op.kind == OpKind.Remove.id && op.collection == collection
            if (remove) throw InjectedFault()
            return tx.insertOp(op)
        }
    }

    private companion object {
        const val WRAPPER_SEED = 5L
        const val VAULT_SEED = 9L
        const val SPACE_SEED = 11L
    }
}

/** The chat ratchet between two phones as shared sync sees it. */
class IntimacyLink(private val a: IntimacyPhone, private val b: IntimacyPhone) {
    private var epochs = 0
    private var live: Session? = null

    private inner class Session(val epoch: Int) {
        var closed = false
        val ends = listOf(End(this, a, b), End(this, b, a))
    }

    private inner class End(
        private val session: Session,
        private val from: IntimacyPhone,
        private val to: IntimacyPhone,
    ) : SharedLink {
        override val epoch: Int get() = session.epoch
        override val rank: Int get() = from.rank

        override suspend fun send(payload: ByteArray): LinkSend {
            if (session.closed) return LinkSend.Closed
            to.engine.receive(session.epoch, payload)
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) = disconnect()
    }

    fun connect() {
        disconnect()
        val session = Session(++epochs)
        live = session
        a.engine.linkUp(session.ends[0])
        b.engine.linkUp(session.ends[1])
    }

    fun disconnect() {
        val session = live ?: return
        live = null
        session.closed = true
        a.engine.linkDown(session.epoch)
        b.engine.linkDown(session.epoch)
    }
}

/** Lets the engines and the spaces run for [time] of virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.settle(time: Duration = 30.seconds) {
    advanceTimeBy(time)
    runCurrent()
}

/**
 * A call as Intimacy Call Mode sees it: [inCall] is driven by the test (or by [start] when [connects]); the veil and
 * the unrecorded holds are counted like feature:call's CallConsentGate.
 */
class FakeCallPort(var connects: Boolean = true) : nook.feature.intimacy.call.IntimacyCallPort {
    private val active = MutableStateFlow(false)
    override val inCall: kotlinx.coroutines.flow.StateFlow<Boolean> = active

    var starts = 0
        private set
    var ends = 0
        private set
    var lastCamera: Boolean? = null
        private set
    var lightsLow: Boolean? = null
        private set
    var veils = 0
        private set
    var unrecorded = 0
        private set

    /** Whether this phone's camera is on: off whenever the call is veiled. */
    var cameraOn = false
        private set

    val veiled: Boolean get() = veils > 0

    override fun start(cameraOn: Boolean, lightsLow: Boolean) {
        starts++
        lastCamera = cameraOn
        this.lightsLow = lightsLow
        this.cameraOn = cameraOn && !veiled
        if (connects) active.value = true
    }

    override fun lightsLow(on: Boolean) {
        lightsLow = on
    }

    override fun holdVeil(): AutoCloseable {
        veils++
        cameraOn = false
        return once { veils-- }
    }

    override fun holdUnrecorded(): AutoCloseable {
        unrecorded++
        return once { unrecorded-- }
    }

    override fun end() {
        ends++
        active.value = false
    }

    private val refused = MutableStateFlow(0)
    override val refusals: kotlinx.coroutines.flow.StateFlow<Int> = refused

    /** The app hung up the call because it could not be made Private (re-review L3). */
    fun refuse() {
        active.value = false
        refused.value++
    }

    /** The partner hung up, or the link failed. */
    fun drop() {
        active.value = false
    }

    private fun once(release: () -> Unit): AutoCloseable {
        var closed = false
        return AutoCloseable {
            if (!closed) {
                closed = true
                release()
            }
        }
    }
}
