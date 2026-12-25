@file:OptIn(ExperimentalCoroutinesApi::class)

package nook.feature.together

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource

/** The epoch milliseconds every test phone's clock starts at. */
internal const val HARNESS_START = 1_767_268_800_000L

// Two Together engines over a fake chat link (ADR-087, ADR-093), shared by the engine tests.

/** Kept state in memory; [broken] fails every load and save as locked storage would. */
internal class MemoryStore : TogetherStore {
    var bytes: ByteArray? = null
    var broken = false

    override suspend fun load(): Outcome<ByteArray?> =
        if (broken) failure(ErrorCode.STORAGE_LOCKED) else Outcome.Success(bytes?.copyOf())

    override suspend fun save(state: ByteArray): Outcome<Unit> {
        if (broken) return failure(ErrorCode.STORAGE_LOCKED)
        bytes = state.copyOf()
        return Outcome.Success(Unit)
    }
}

/** Records haptics and neutral notices. */
internal class Effects : TogetherEffects {
    val haptics = mutableListOf<PulsePattern>()
    var notices = 0

    override fun haptic(pattern: PulsePattern) {
        haptics += pattern
    }

    override fun away() {
        notices++
    }
}

/**
 * One direction of the chat pipe: what one phone sends reaches [to] while [open]. [sent] records every signal and Ack;
 * Features messages (ADR-093), which every link starts with, are kept apart in [features].
 */
internal class Link(override val epoch: Int, override val rank: Int) : SharedLink {
    lateinit var to: TogetherEngine
    var open = true
    val sent = mutableListOf<TogetherMessage>()
    val features = mutableListOf<TogetherMessage.Features>()
    val raw = mutableListOf<ByteArray>()
    var aborted: Boolean? = null

    override suspend fun send(payload: ByteArray): LinkSend {
        if (!open) return LinkSend.Closed
        when (val message = (TogetherCodec.decode(payload) as Outcome.Success).value) {
            is TogetherMessage.Features -> features += message
            else -> sent += message
        }
        raw += payload.copyOf()
        to.receive(epoch, payload)
        return LinkSend.Sent
    }

    override fun abort(security: Boolean) {
        aborted = security
    }
}

/** One phone: its engine over [store], with its lock, pairing, presence sharing, foreground and call state. */
internal class Phone(val test: TestScope, seed: Long, val store: MemoryStore = MemoryStore()) {
    val unlocked = MutableStateFlow(true)
    val pairing = MutableStateFlow<String?>("partner")
    var presence = false
    var inFront = true
    val inCall = MutableStateFlow(false)
    val effects = Effects()
    val engine = TogetherEngine(
        store = store,
        random = SeededRandomSource(seed),
        clock = SchedulerClock(test.testScheduler, HARNESS_START),
        scope = test.backgroundScope,
        unlocked = unlocked,
        pairing = pairing,
        presenceShared = { presence },
        foreground = { inFront },
        effects = effects,
        callConnected = inCall,
    ).also { it.start() }

    fun send(action: suspend TogetherEngine.() -> SendResult): SendResult {
        var result: SendResult? = null
        test.backgroundScope.launch { result = engine.action() }
        test.runCurrent()
        return checkNotNull(result)
    }
}

/** Two phones, [a] and [b], and the link between them while connected. */
internal class World(val test: TestScope) {
    val a = Phone(test, 1)
    val b = Phone(test, 2)
    var epoch = 0
    lateinit var ab: Link
    lateinit var ba: Link

    fun connect() {
        epoch++
        ab = Link(epoch, 0).also { it.to = b.engine }
        ba = Link(epoch, 1).also { it.to = a.engine }
        a.engine.linkUp(ab)
        b.engine.linkUp(ba)
        test.runCurrent()
    }

    fun disconnect() {
        ab.open = false
        ba.open = false
        a.engine.linkDown(epoch)
        b.engine.linkDown(epoch)
        test.runCurrent()
    }
}
