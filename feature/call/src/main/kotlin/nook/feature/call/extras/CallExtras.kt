package nook.feature.call.extras

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.protocol.overlay.CallExtrasCodec
import nook.core.protocol.overlay.CallExtrasMessage
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.OverlayTransport
import nook.core.rtc.PartnerFeatures
import nook.core.rtc.overlay.OverlayExtension
import nook.core.rtc.overlay.OverlayRefusal
import nook.core.rtc.webrtc.LocalStillSource
import nook.core.stickers.OverlaySticker
import nook.core.stickers.OverlayStickerSource
import nook.core.stickers.StickerHash

/** One sticker to float over the call: [mine] when this phone sent it; [position] 15 to 85 percent across. */
data class LiveSticker(val sticker: OverlaySticker, val mine: Boolean, val position: Int, val serial: Long)

/** What happened to one sticker tap. Refused: it may not float (sensitive or in a locked pack, ADR-119). */
enum class StickerSend { Sent, Throttled, Unavailable, Refused }

/** The first-media notice (INTIMATE_MEDIA_PROTECTION.md section 6) shows first, then this action goes on. */
sealed interface IntroFor {
    data object Ask : IntroFor

    data class Accept(val request: Long) : IntroFor
}

/**
 * The call extras (ADR-119, COUPLE_FEATURES.md B5, H1 and H2): the consented snapshot, stickers over video and hold
 * hands, over overlay types 3 and 4 behind Caps bit 35. Live only: nothing here is stored, logged, counted or shown
 * in a notification; the one thing that is kept, a snapshot, goes through [SnapshotOutbox] to the vault and the
 * conversation, protected.
 *
 * Gating: nothing is sent unless the session's partner announced both the overlay (bit 27) and the call extras
 * (bit 35), and type 3 or 4 from a partner that did not announce bit 35 is malformed (the overlay goes off for the
 * session, as for any malformed overlay payload, ADR-090 item 5). The refusal is the one [OverlayRefusal] that
 * LiveReactions writes for every overlay type, so a malformed reaction or text turns the extras off too (ADR-119 item
 * 3). A snapshot runs only while the call screen is in front of the person ([screenVisible]), so its countdown and
 * Stop are always seen, and only within one session: a request of another session ends at once.
 *
 * Bounds, all O(1) per event: token buckets per kind on both sides, each sender below its receiver (stickers 1 a
 * second, burst 3, against 2, burst 4; hold pings 2 a second, burst 3, against 4, burst 6; snapshot messages, each
 * sent [REPEATS] times, against 4 a second, burst 8), all behind the overlay's own limiter in LiveReactions and the
 * session's ceiling; sticker look-ups wait in a queue of [LOOKUP_QUEUE] that drops the newest, each bounded by
 * [LOOKUP_TIMEOUT_MILLIS]; the screen's flows drop the oldest.
 */
// One owner for the three extras: they share the gate, the overlay, the refusal and the lock.
@Suppress("TooManyFunctions", "LongParameterList")
class CallExtras(
    private val transport: OverlayTransport,
    /** The overlay's one refusal record, shared with LiveReactions (ADR-119 item 3). Read only here. */
    refusal: OverlayRefusal,
    private val gate: StateFlow<CallExtrasGate>,
    private val stills: LocalStillSource,
    private val outbox: SnapshotOutbox,
    private val stickerSource: OverlayStickerSource,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val scope: CoroutineScope,
) : OverlayExtension {
    private val lock = Any()
    private val machine = SnapshotMachine()
    private val hands = HoldHands()
    private val refusedEpoch: StateFlow<Int?> = refusal.refusedEpoch

    /** Whether the call screen is in front of the person (security review M1); false until the screen says so. */
    private val screenShown = MutableStateFlow(false)

    private val stageState = MutableStateFlow<SnapshotStage>(SnapshotStage.Idle)
    private val noticeFlow = MutableSharedFlow<SnapshotNotice>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val introState = MutableStateFlow<IntroFor?>(null)
    private val holdState = MutableStateFlow(HoldView())
    private val stickerFlow = MutableSharedFlow<LiveSticker>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Hashes waiting for a look-up in this phone's own library; a full queue drops the newest, zeroed. */
    private val lookups = Channel<ByteArray>(LOOKUP_QUEUE, BufferOverflow.DROP_LATEST) { it.fill(0) }

    private val start = clock.monotonicNanos()
    private val stickerSend = TokenBucket(STICKER_SEND_RATE, STICKER_SEND_BURST, start)
    private val stickerReceive = TokenBucket(STICKER_RECEIVE_RATE, STICKER_RECEIVE_BURST, start)
    private val holdSend = TokenBucket(HOLD_SEND_RATE, HOLD_SEND_BURST, start)
    private val holdReceive = TokenBucket(HOLD_RECEIVE_RATE, HOLD_RECEIVE_BURST, start)
    private val momentReceive = TokenBucket(MOMENT_RECEIVE_RATE, MOMENT_RECEIVE_BURST, start)
    private var serial = 0L
    private var ticker: Job? = null
    private var holdLoop: Job? = null

    /** Whether the partner can receive call extras in this session (both bits, overlay open, not refused). */
    val available: StateFlow<Boolean> = combine(
        transport.link,
        transport.partnerFeatures,
        refusedEpoch,
        transport.overlayClosed,
    ) { link, features, refused, closed -> usable(link, features, refused, closed) }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** What this phone's call allows now (a Private or Sleep call, covered, camera, the call screen in front). */
    val conditions: StateFlow<CallExtrasGate> = combine(gate, screenShown) { now, shown ->
        now.copy(screenVisible = shown)
    }.stateIn(scope, SharingStarted.Eagerly, current())

    val snapshot: StateFlow<SnapshotStage> = stageState.asStateFlow()
    val notices: SharedFlow<SnapshotNotice> = noticeFlow.asSharedFlow()
    val intro: StateFlow<IntroFor?> = introState.asStateFlow()
    val hold: StateFlow<HoldView> = holdState.asStateFlow()

    /** Mine as they leave, the partner's once found in this phone's own library. Hot; nothing replayed. */
    val stickers: SharedFlow<LiveSticker> = stickerFlow.asSharedFlow()

    init {
        scope.launch { for (hash in lookups) lookup(hash) }
        scope.launch {
            // A session change, the overlay going, or the phone or screen becoming unfit ends a snapshot under way.
            // Each change re-reads the live state (a conflated value may be stale) and runs the machine for the link's
            // session, so a request of an older session ends here too.
            combine(available, conditions, transport.link) { open, now, link -> Triple(open, now, link?.epoch) }
                .collect { (open, now, _) ->
                    transition { if (!snapshotAllowedNow()) machine.restrict() else emptyList() }
                    if (!open || !now.liveAllowed) resetHold()
                }
        }
    }

    // ---- Consented snapshot ----------------------------------------------------------------------------------------

    /** "Take a photo together": the first-media notice first if it was never seen, then a fresh ask. */
    fun ask() {
        scope.launch {
            if (!outbox.introSeen()) introState.value = IntroFor.Ask else askNow()
        }
    }

    /** Accept in the dialog of [request]: the first-media notice first if needed, then the answer. */
    fun acceptSnapshot(request: Long) {
        scope.launch {
            if (!outbox.introSeen()) introState.value = IntroFor.Accept(request) else acceptNow(request)
        }
    }

    fun declineSnapshot(request: Long) = transition { machine.decline(request) }

    /** The person withdrew their question or stopped the countdown. */
    fun cancelSnapshot() = transition { machine.cancel() }

    /**
     * The call screen came to the front ([visible]) or left it: picture in picture, Home, the screen closed or another
     * screen of Nook (security review M1). Leaving ends a snapshot at once, here and now rather than at the next tick:
     * an ask is withdrawn, a question on screen is answered Unavailable, a countdown is stopped before any still, and
     * a still in flight is discarded. Called by the call screen; nothing else sets it.
     */
    fun screenVisible(visible: Boolean) {
        screenShown.value = visible
        if (!visible) transition { machine.restrict() }
    }

    /** "I understand" on the first-media notice: it is recorded as seen and the waiting action goes on. */
    fun introAcknowledged() {
        val pending = introState.value ?: return
        introState.value = null
        scope.launch {
            outbox.markIntroSeen()
            when (pending) {
                IntroFor.Ask -> askNow()
                is IntroFor.Accept -> acceptNow(pending.request)
            }
        }
    }

    /** The notice was closed without agreeing: nothing is asked, and a waiting question is declined. */
    fun introDismissed() {
        val pending = introState.value ?: return
        introState.value = null
        if (pending is IntroFor.Accept) declineSnapshot(pending.request)
    }

    private fun askNow() {
        var request = random.nextLong()
        if (request == 0L) request = 1L
        transition { machine.ask(request, snapshotAllowedNow(), clock.monotonicNanos()) }
    }

    private fun acceptNow(request: Long) =
        transition { machine.accept(request, snapshotAllowedNow(), clock.monotonicNanos()) }

    /** Time passes for the snapshot. Called by the ticker; tests call it directly. */
    internal fun tick() = transition { machine.tick(snapshotAllowedNow(), clock.monotonicNanos()) }

    private fun snapshotAllowedNow(): Boolean = current().snapshotAllowed && usableNow()

    /** O(1): the gate as it is this instant, the screen's visibility included (no wait for the combined flow). */
    private fun current(): CallExtrasGate = gate.value.copy(screenVisible = screenShown.value)

    /**
     * Runs one machine step under the lock, publishes the stage, then carries out its effects outside the lock. The
     * machine first learns the session of the event ([epoch], the link's by default): a request of another session
     * ends before the step, and with no session at all whatever was under way ends (security review L2).
     */
    private fun transition(epoch: Int? = transport.link.value?.epoch, step: () -> List<SnapshotEffect>) {
        val (effects, stage) = synchronized(lock) {
            val effects = settle(epoch) + step()
            stageState.value = machine.stage
            effects to machine.stage
        }
        effects.forEach(::run)
        if (stage != SnapshotStage.Idle) ensureTicker()
    }

    private fun run(effect: SnapshotEffect) {
        when (effect) {
            // Lossy channel: each snapshot message goes REPEATS times; the machine ignores the repeats.
            is SnapshotEffect.Send -> scope.launch {
                repeat(REPEATS) { index ->
                    if (index > 0) delay(REPEAT_SPACING_MILLIS)
                    send(effect.message)
                }
            }
            is SnapshotEffect.Capture -> scope.launch { capture(effect.request) }
            is SnapshotEffect.Notify -> noticeFlow.tryEmit(effect.notice)
        }
    }

    /** Under [lock]: the machine enters session [epoch], or, with none, ends whatever was under way. */
    private fun settle(epoch: Int?): List<SnapshotEffect> =
        if (epoch == null) machine.restrict() else machine.enter(epoch)

    private fun ensureTicker() {
        synchronized(lock) {
            if (ticker?.isActive == true) return
            ticker = scope.launch {
                while (true) {
                    delay(TICK_MILLIS)
                    tick()
                    if (stageState.value == SnapshotStage.Idle) break
                }
            }
        }
    }

    /**
     * This phone's own still only ([LocalStillSource]: the local camera sink, never the partner's video), kept only
     * if the capture is still the one under way and the phone still fit, then handed to the outbox (vault only).
     */
    private suspend fun capture(request: Long) {
        val taken = stills.captureLocalStill(CAPTURE_TIMEOUT_MILLIS)
        val still = (taken as? Outcome.Success)?.value
        val keep = synchronized(lock) {
            // A session that changed while the frame was taken ends the request first: its still is never kept.
            settle(transport.link.value?.epoch)
            machine.captured(request, still != null, snapshotAllowedNow()).also { stageState.value = machine.stage }
        }
        if (still == null) {
            noticeFlow.tryEmit(SnapshotNotice.Failed)
            return
        }
        if (!keep) {
            still.wipe()
            return
        }
        val kept = outbox.send(still.jpeg, still.rotationDegrees)
        still.wipe()
        noticeFlow.tryEmit(if (kept is Outcome.Success) SnapshotNotice.Saved else SnapshotNotice.Failed)
    }

    // ---- Stickers over video ---------------------------------------------------------------------------------------

    /** The person's own stickers that may float now: never sensitive, never in a locked pack. */
    suspend fun pickable(): List<OverlaySticker> =
        (stickerSource.eligible() as? Outcome.Success)?.value.orEmpty()

    /** Floats [sticker] over the partner's view of this phone, and here. Its rule is checked again before it goes. */
    suspend fun sendSticker(sticker: OverlaySticker): StickerSend {
        if (!usableNow() || !gate.value.liveAllowed) return StickerSend.Unavailable
        val allowed = synchronized(lock) { stickerSend.tryAcquire(clock.monotonicNanos()) }
        if (!allowed) return StickerSend.Throttled
        // A list can be stale: a pack locked or a sticker marked sensitive since it was read never goes.
        val fresh = (stickerSource.showable(sticker.hash) as? Outcome.Success)?.value ?: return StickerSend.Refused
        return when (send(CallExtrasMessage.Sticker(fresh.hash.bytes))) {
            ChatSend.Sent -> {
                stickerFlow.tryEmit(LiveSticker(fresh, mine = true, position = position(), serial = nextSerial()))
                StickerSend.Sent
            }
            ChatSend.Busy -> StickerSend.Throttled
            ChatSend.Closed -> StickerSend.Unavailable
        }
    }

    /** A partner's sticker identity: shown only if this phone holds that sticker and may show it. */
    private suspend fun lookup(hash: ByteArray) {
        try {
            val found = withTimeoutOrNull(LOOKUP_TIMEOUT_MILLIS) { stickerSource.showable(StickerHash(hash)) }
            val sticker = (found as? Outcome.Success)?.value ?: return
            if (usableNow() && gate.value.liveAllowed) {
                stickerFlow.tryEmit(LiveSticker(sticker, mine = false, position = position(), serial = nextSerial()))
            }
        } finally {
            hash.fill(0)
        }
    }

    // ---- Hold hands ------------------------------------------------------------------------------------------------

    /** A finger went down on the heart. Pings go at most twice a second while it stays. */
    fun pressHeart() {
        if (!usableNow() || !gate.value.liveAllowed) return
        val ping = synchronized(lock) {
            hands.press(clock.monotonicNanos()).also { holdState.value = hands.view(clock.monotonicNanos()) }
        }
        if (ping) sendHold(true)
        ensureHoldLoop()
    }

    /** The finger lifted: the glow and heartbeat stop here now, and a release tells the partner. */
    fun releaseHeart() {
        val release = synchronized(lock) {
            hands.release().also { holdState.value = hands.view(clock.monotonicNanos()) }
        }
        if (release) sendHold(false)
    }

    private fun resetHold() {
        val was = synchronized(lock) {
            val mine = hands.view(clock.monotonicNanos()).mine
            hands.reset()
            holdState.value = HoldView()
            mine
        }
        if (was) sendHold(false)
    }

    private fun sendHold(holding: Boolean) {
        val allowed = synchronized(lock) { holdSend.tryAcquire(clock.monotonicNanos()) }
        if (allowed) scope.launch { send(CallExtrasMessage.Hold(holding)) }
    }

    /** Sends pings while held and lets a silent partner's hold lapse; ends when nobody holds. */
    private fun ensureHoldLoop() {
        synchronized(lock) {
            if (holdLoop?.isActive == true) return
            holdLoop = scope.launch {
                while (true) {
                    delay(HOLD_TICK_MILLIS)
                    if (!holdTick()) break
                }
            }
        }
    }

    /** One step of the hold loop; false once nobody holds. Tests call it directly. */
    internal fun holdTick(): Boolean {
        val now = clock.monotonicNanos()
        val (ping, view) = synchronized(lock) {
            val ping = hands.pingDue(now)
            val view = hands.view(now)
            holdState.value = view
            ping to view
        }
        if (ping) sendHold(true)
        return view.mine || view.partner
    }

    // ---- The overlay -----------------------------------------------------------------------------------------------

    override fun owns(type: Int): Boolean = CallExtrasCodec.owns(type)

    /**
     * Types 3 and 4 from the partner, already checked by the overlay's consumer. False (the overlay goes off for the
     * session) when the partner did not announce bit 35 in this session or the payload does not decode. O(1); the
     * sticker look-up runs later, off this thread.
     */
    override fun accept(epoch: Int, payload: ByteArray): Boolean {
        val features = transport.partnerFeatures.value
        if (features?.epoch != epoch || !ProtocolFeatures.has(features.features, EXTRAS)) return false
        val message = (CallExtrasCodec.decode(payload) as? Outcome.Success)?.value ?: return false
        if (refusedEpoch.value == epoch) return true
        val now = clock.monotonicNanos()
        when (message) {
            is CallExtrasMessage.Sticker ->
                if (gate.value.liveAllowed && stickerReceive.tryAcquire(now)) lookups.trySend(message.hash)
            is CallExtrasMessage.Hold -> if (holdReceive.tryAcquire(now)) partnerHold(message.holding, now)
            is CallExtrasMessage.SnapshotAsk -> if (momentReceive.tryAcquire(now)) {
                transition(epoch) { machine.partnerAsked(message.request, snapshotAllowedNow(), now) }
            }
            is CallExtrasMessage.SnapshotAnswer -> if (momentReceive.tryAcquire(now)) {
                transition(epoch) {
                    machine.partnerAnswered(message.request, message.reply, snapshotAllowedNow(), now)
                }
            }
            is CallExtrasMessage.SnapshotCancel -> if (momentReceive.tryAcquire(now)) {
                transition(epoch) { machine.partnerCancelled(message.request) }
            }
        }
        return true
    }

    private fun partnerHold(holding: Boolean, now: Long) {
        if (!gate.value.liveAllowed) return
        synchronized(lock) {
            hands.partner(holding, now)
            holdState.value = hands.view(now)
        }
        if (holding) ensureHoldLoop()
    }

    /** Never to a partner without bit 35 (or the overlay): checked on every send. Zeroes the encoded copy. */
    private suspend fun send(message: CallExtrasMessage): ChatSend {
        val link = transport.link.value
        if (link == null || !usableNow()) return ChatSend.Closed
        val payload = CallExtrasCodec.encode(message)
        return try {
            transport.sendOverlay(link.epoch, payload)
        } finally {
            payload.fill(0)
        }
    }

    private fun usableNow(): Boolean = usable(
        transport.link.value,
        transport.partnerFeatures.value,
        refusedEpoch.value,
        transport.overlayClosed.value,
    )

    private fun nextSerial(): Long = synchronized(lock) { ++serial }

    /** Somewhere across the middle, so a sticker never clips at an edge. Decoration only. */
    private fun position(): Int = (MIN_POSITION + random.nextLong((MAX_POSITION - MIN_POSITION + 1).toLong())).toInt()

    companion object {
        /** Both bits: the overlay itself (ADR-090) and the call extras (ADR-119). */
        const val EXTRAS = ProtocolFeatures.OVERLAY or ProtocolFeatures.CALL_EXTRAS

        const val STICKER_SEND_RATE = 1.0
        const val STICKER_SEND_BURST = 3
        const val STICKER_RECEIVE_RATE = 2.0
        const val STICKER_RECEIVE_BURST = 4
        const val HOLD_SEND_RATE = 2.0
        const val HOLD_SEND_BURST = 3
        const val HOLD_RECEIVE_RATE = 4.0
        const val HOLD_RECEIVE_BURST = 6
        const val MOMENT_RECEIVE_RATE = 4.0
        const val MOMENT_RECEIVE_BURST = 8

        /** Each snapshot message goes this many times, this far apart: the overlay is lossy. */
        const val REPEATS = 3
        const val REPEAT_SPACING_MILLIS = 300L
        const val CAPTURE_TIMEOUT_MILLIS = 2_000L
        const val LOOKUP_QUEUE = 4
        const val LOOKUP_TIMEOUT_MILLIS = 2_000L
        const val EVENT_BUFFER = 8
        const val TICK_MILLIS = 250L
        const val HOLD_TICK_MILLIS = 100L
        private const val MIN_POSITION = 15
        private const val MAX_POSITION = 85

        /** O(1): the session's partner announced the overlay and the extras, and the overlay is open and accepted. */
        fun usable(link: ChatLink?, features: PartnerFeatures?, refused: Int?, closed: Int?): Boolean =
            link != null && features?.epoch == link.epoch && ProtocolFeatures.has(features.features, EXTRAS) &&
                refused != link.epoch && closed != link.epoch
    }
}
