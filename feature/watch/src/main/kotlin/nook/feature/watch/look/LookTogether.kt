package nook.feature.watch.look

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.media.watch.LookPhase
import nook.core.media.watch.PhotoFrame
import nook.core.media.watch.PhotoMirror
import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import nook.core.rtc.ChatSend
import nook.core.rtc.WatchTransport
import nook.feature.watch.TogetherGate
import javax.inject.Inject
import javax.inject.Singleton

/** One photo of the set: [photo] is null when this phone does not hold it as an ordinary photo. */
class LookSlot(val id: String, val photo: LookPhoto?) {
    override fun toString(): String = "LookSlot(${photo != null})"
}

/** Something the person should know, shown once. */
enum class LookNotice { PartnerAway, NeedsUpdate, NothingToShow }

/** What the shared viewer and its invitation show. */
data class LookUi(
    val phase: LookPhase = LookPhase.Idle,
    val slots: List<LookSlot> = emptyList(),
    val shown: PhotoFrame = PhotoFrame(),
    val following: Boolean = true,
    /** The partner is in a session whose phones both speak looking together (Caps bit 34). */
    val available: Boolean = false,
    val notice: LookNotice? = null,
) {
    val leading: Boolean get() = (phase as? LookPhase.Open)?.leading == true || phase is LookPhase.Offering

    /** The viewer belongs on screen. */
    val viewing: Boolean get() = phase is LookPhase.Offering || phase is LookPhase.Open
}

/**
 * Looking at photos together (ADR-118) for the whole app: one [PhotoMirror] fed by the watch coordinator's inbound
 * bit-34 messages (the control channel's watch payloads have one consumer), local gestures and a tick, sending through
 * [WatchTransport.sendWatch]. Main thread; O(1) per event, O(n) per offer for n ≤ 30 photos (one indexed vault read
 * each). Outgoing messages keep their order through one bounded queue. Nothing is sent to a partner that did not
 * announce Caps bit 34 ([TogetherGate]), and every photo passes [LookRules] on both phones.
 */
@Singleton
class LookTogether @Inject constructor(
    private val transport: WatchTransport,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    dispatchers: DispatcherProvider,
    private val photos: LookPhotos,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.main + CoroutineExceptionHandler { _, _ -> })
    private val mirror = PhotoMirror { WatchId(random.nextBytes(WatchId.SIZE)) }
    private val outbox = Channel<WatchMessage>(OUTBOX_CAPACITY)
    private val state = MutableStateFlow(LookUi())
    val ui: StateFlow<LookUi> = state.asStateFlow()

    private var epoch: Int? = null
    private var slots: List<LookSlot> = emptyList()
    private var notice: LookNotice? = null
    private var ticker: Job? = null
    private var resolving: Job? = null

    init {
        scope.launch {
            combine(transport.link, transport.partnerFeatures) { link, features ->
                link?.epoch?.takeIf { features != null && features.epoch == it }
                    ?.takeIf { TogetherGate.allows(features?.features) }
            }.distinctUntilChanged().collect(::onEpoch)
        }
        scope.launch { for (message in outbox) send(message) }
    }

    /**
     * Offers the photos [ids] (attachment identifiers, at most 30): each is looked up again here and only an ordinary
     * photo this phone holds goes ([LookRules]); the rest are dropped before anything is sent.
     */
    fun offer(ids: List<String>) {
        if (epoch == null) {
            return say(if (transport.link.value == null) LookNotice.PartnerAway else LookNotice.NeedsUpdate)
        }
        if (mirror.active) return
        resolving?.cancel()
        resolving = scope.launch {
            val found = ids.distinct().take(TogetherWire.MAX_PHOTOS).mapNotNull { id ->
                withTimeoutOrNull(LOOKUP_MILLIS) { photos.find(id) }?.let { photo ->
                    LookRules.wireId(photo.id)?.let { photo to it }
                }
            }
            if (found.isEmpty() || epoch == null) return@launch say(LookNotice.NothingToShow)
            slots = found.map { (photo, _) -> LookSlot(photo.id, photo) }
            queue(mirror.offer(found.map { it.second }, now()))
            started()
        }
    }

    fun join() = run(mirror.join(now()))

    fun notNow() = run(mirror.notNow())

    fun leave() = run(mirror.leave())

    fun dismiss() {
        mirror.dismiss()
        if (mirror.phase == LookPhase.Idle) slots = emptyList()
        publish()
    }

    fun clearNotice() = say(null)

    /** The person swiped, zoomed or panned. */
    fun moved(frame: PhotoFrame) = run(mirror.moved(frame, now()))

    /** "Follow" or "Look on my own". */
    fun follow(on: Boolean) {
        mirror.setFollowing(on)
        publish()
    }

    /** A bit-34 viewing message the watch coordinator decoded on link [onEpoch]. Main thread. */
    internal fun receive(message: WatchMessage, onEpoch: Int) {
        if (onEpoch != epoch) return
        val wasInvited = mirror.phase is LookPhase.Invited
        run(mirror.receive(message, now()))
        if (!wasInvited && mirror.phase is LookPhase.Invited) resolveOffered()
    }

    /** The watch coordinator could not read a viewing message: the set ends as broken (fail closed). */
    internal fun broken() = run(mirror.fail())

    /** Panic lock (ADR-098): the viewer closes for both. */
    fun closeForPanic() = run(mirror.leave())

    /** Each offered identifier, looked up here: a photo this phone does not hold as ordinary media is a gap. */
    private fun resolveOffered() {
        val offered = mirror.photos
        resolving?.cancel()
        slots = offered.map { LookSlot("", null) }
        resolving = scope.launch {
            val resolved = offered.map { bytes ->
                val id = LookRules.idOf(bytes)
                val photo = id?.let { withTimeoutOrNull(LOOKUP_MILLIS) { photos.find(it) } }
                LookSlot(id.orEmpty(), photo)
            }
            if (mirror.photos === offered) slots = resolved
            publish()
        }
        started()
    }

    private fun onEpoch(current: Int?) {
        val previous = epoch
        epoch = current
        if (previous != null && current != previous) mirror.linkLost()
        publish()
    }

    private fun run(messages: List<WatchMessage>) {
        queue(messages)
        if (mirror.phase == LookPhase.Idle) slots = emptyList()
        started()
    }

    private fun queue(messages: List<WatchMessage>) {
        messages.forEach { outbox.trySend(it) }
    }

    /** Keeps a tick running while anything is open, for frames, heartbeats and deadlines. */
    private fun started() {
        val open = mirror.phase !is LookPhase.Idle && mirror.phase !is LookPhase.Ended
        if (open && ticker?.isActive != true) {
            ticker = scope.launch {
                while (isActive && mirror.phase !is LookPhase.Idle && mirror.phase !is LookPhase.Ended) {
                    delay(TICK_MILLIS)
                    queue(mirror.tick(now()))
                    publish()
                }
                publish()
            }
        }
        publish()
    }

    private fun say(what: LookNotice?) {
        notice = what
        publish()
    }

    /**
     * One watch payload on the current link, only to a partner that announced bit 34 there: a busy channel is retried
     * [SEND_TRIES] times, then the message is given up (the leader's heartbeat repairs a frame; an End is repeated by
     * the partner's silence rule).
     */
    private suspend fun send(message: WatchMessage) {
        val bytes = (WatchCodec.encodePadded(message) as? Outcome.Success)?.value ?: return
        repeat(SEND_TRIES) {
            val target = epoch ?: return
            val features = transport.partnerFeatures.value?.takeIf { it.epoch == target }?.features
            if (!TogetherGate.allows(features)) return
            when (transport.sendWatch(target, bytes)) {
                ChatSend.Sent, ChatSend.Closed -> return
                ChatSend.Busy -> delay(BUSY_RETRY_MILLIS)
            }
        }
    }

    private fun now(): Long = clock.monotonicNanos()

    private fun publish() {
        state.value = LookUi(
            phase = mirror.phase,
            slots = slots,
            shown = mirror.shown,
            following = mirror.following,
            available = epoch != null,
            notice = notice,
        )
    }

    private companion object {
        const val OUTBOX_CAPACITY = 32
        const val SEND_TRIES = 20
        const val BUSY_RETRY_MILLIS = 25L
        const val TICK_MILLIS = 100L
        const val LOOKUP_MILLIS = 5_000L
    }
}
