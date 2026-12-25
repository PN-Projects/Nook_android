package nook.feature.together

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.together.CheckInKind
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.shared.TogetherSyncPort
import java.util.concurrent.atomic.AtomicInteger

/** What one tap did. */
enum class SendResult {
    /** Kept, and on its way: it leaves now if a link is up, else at the next session. */
    Queued,

    /** Too many in a short time (the send rate limit): nothing was queued. */
    Slow,

    /** Too many still wait for the partner ([TogetherLimits.MAX_OUTBOX]). */
    Full,

    /** Storage is locked or failed, or the question was already answered. */
    Unavailable,
}

/** Something that just arrived while Nook is in front, for the animated heart and a polite announcement. */
sealed interface LiveEffect {
    data class Pulse(val pattern: PulsePattern) : LiveEffect

    data object Asked : LiveEffect

    data class Answered(val answer: TalkAnswer) : LiveEffect

    data class CheckedIn(val kind: CheckInKind) : LiveEffect

    data object CallMe : LiveEffect
}

/** What Our space shows. [cards] are newest first. */
data class TogetherUi(
    val ready: Boolean = false,
    val cards: List<TogetherCard> = emptyList(),
    /** Own signals the partner has not stored yet. */
    val waiting: Int = 0,
    /** An own "Can you talk?" is open. */
    val asking: Boolean = false,
    /** The partner's "Free to talk" window, only when they shared it. */
    val free: FreeWindow? = null,
    /** This person's own "call me when you're free", while it lasts (ADR-093). */
    val calling: CallRequest? = null,
    /**
     * Check-ins or call requests wait because the partner's Nook, though connected now, does not know them yet
     * (it predates ADR-093); they leave once it does.
     */
    val partnerNeedsUpdate: Boolean = false,
)

/** The platform side of Together: the haptic, and the neutral notice when Nook is not in front. */
interface TogetherEffects {
    /** Plays [pattern]'s soft haptic ([PulseWaveforms]); called only while Nook is in front. */
    fun haptic(pattern: PulsePattern)

    /** Something arrived while Nook is not in front: the neutral notification, never a name or what it was. */
    fun away()
}

/**
 * "Thinking of you" pulses (COUPLE_FEATURES.md B4, FR-LD-7), "Can you talk?" (A4, FR-LD-3), check-ins (B3, FR-LD-6)
 * and "call me when you're free" (H3, FR-LD-12), carried inside the chat ratchet as chat type 14 (ADR-087, ADR-093).
 * One actor owns all state ([TogetherBook]); every input arrives through one bounded channel.
 *
 * - **Features (ADR-093).** On every link this phone first announces what it speaks ([TogetherMessage.Features], which
 *   an older build reads as an Ack of nothing). Check-ins, CallMe and CallMeDone leave only once the partner announced
 *   [TogetherCodec.FEATURE_CHECK_INS] on the current link: an older partner would end the session on an unknown type,
 *   so until then they wait in the outbox like any signal while apart.
 * - **Calls.** When [callConnected] turns true, both phones clear "call me when you're free" on their own side.
 * - **Sharing.** A check-in and a call request are explicit one-tap sends, never ambient state: nothing about the
 *   person leaves the phone unless they tap, so they need no sharing toggle (CLAUDE.md rule 11, ADR-093).
 *
 * - **Delivery.** Own signals wait in the book until the partner's Ack says they are stored there, and go again on
 *   every new session and on a resync. A received signal is stored first, then acknowledged ("Delivered means
 *   stored", CLAUDE.md rule 17); one already seen is acknowledged again and changes nothing.
 * - **Bounds.** Sending: pulses [PULSE_BURST] at once then one per [PULSE_REFILL_SECONDS] s, questions
 *   [ASK_BURST] then one per [ASK_REFILL_SECONDS] s; taps on a pulse that has not left yet only raise its count.
 *   Receiving: [INBOUND_BURST] signals at once then [INBOUND_PER_SECOND] a second (more are dropped unacknowledged
 *   and come again; a session's resend plus one resync fit the burst); a flood of pulses joins one card
 *   ([TogetherLimits.COALESCE_MILLIS]); at most [LIVE_BURST] haptics at once then one per [LIVE_REFILL_SECONDS] s; at
 *   most one notice a minute. The person's own taps hold at most [LOCAL_SLOTS] places in the inbox (more are refused
 *   as [SendResult.Slow]), so they never take the places the chat port relies on.
 * - **Sharing (CLAUDE.md rule 11).** An answer says "Free to talk" only while this person shares presence
 *   ([presenceShared], read when answering and again before every send: an answer queued while sharing was on loses
 *   the flag once it is off); otherwise the flag is never set on the wire.
 * - **Pairing.** The state belongs to one pairing: unpairing deletes it at rest, and a change of [pairing] drops what
 *   is in memory and reads it again, so a new partner never sees the last one's cards.
 * - **Failures.** A payload that does not decode can only come from a broken or hostile partner: the chat session
 *   ends as a security failure (ADR-060). A storage failure drops what was not kept, unacknowledged, so the partner
 *   sends it again.
 *
 * Cost: O(k) per signal for k bounded by [TogetherLimits]; one state write of at most about 3.5 KiB per change.
 */
// One actor with small handlers; splitting it would share its confined state.
@Suppress("TooManyFunctions", "LongParameterList")
class TogetherEngine(
    private val store: TogetherStore,
    private val random: SecureRandomSource,
    private val clock: NookClock,
    private val scope: CoroutineScope,
    /** Storage unlocked; while false nothing is kept, shown or acknowledged. */
    private val unlocked: Flow<Boolean>,
    /** The partner the state belongs to (an identity hash; null for none). A change reads the state again. */
    private val pairing: Flow<String?>,
    /** Whether this person shares presence now (COUPLE_FEATURES.md section 4). Read on every answer and send. */
    private val presenceShared: () -> Boolean,
    /** Whether Nook is in front now. */
    private val foreground: () -> Boolean,
    private val effects: TogetherEffects,
    private val logger: NookLogger? = null,
    /** Whether a call is connected now (any call between the two phones); a rise clears call requests. */
    private val callConnected: Flow<Boolean> = emptyFlow(),
) : TogetherSyncPort {
    private sealed interface Event {
        class Up(val link: SharedLink) : Event

        class Down(val epoch: Int) : Event

        class Inbound(val epoch: Int, val payload: ByteArray) : Event

        class Resync(val epoch: Int) : Event

        class Retry(val epoch: Int) : Event

        class Storage(val unlocked: Boolean) : Event

        data object Pairing : Event

        class Act(val action: Action, val reply: CompletableDeferred<SendResult>) : Event

        class Dismiss(val id: MessageId) : Event

        data object CallConnected : Event
    }

    /** A person's action. */
    private sealed interface Action {
        class Pulse(val pattern: PulsePattern) : Action

        data object Ask : Action

        class Answer(val question: MessageId, val answer: TalkAnswer) : Action

        class CheckIn(val kind: CheckInKind, val note: String) : Action

        data object CallMe : Action

        data object ClearCallMe : Action
    }

    private val events = Channel<Event>(INBOX + EVENT_SLACK)
    private val inboundPending = AtomicInteger(0)

    /** The person's acts and dismissals waiting for the actor, at most [LOCAL_SLOTS]. */
    private val localPending = AtomicInteger(0)
    private val uiState = MutableStateFlow(TogetherUi())
    private val liveEvents = MutableSharedFlow<LiveEffect>(
        extraBufferCapacity = LIVE_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    // Actor-confined.
    private var book: TogetherBook? = null
    private var link: SharedLink? = null

    /** Own signals handed to the current link: sent again only after a resync or on a new link. */
    private val handed = HashSet<MessageId>()
    private var retry: Job? = null
    private val pulses = TokenBucket(1.0 / PULSE_REFILL_SECONDS, PULSE_BURST, clock.monotonicNanos())
    private val asks = TokenBucket(1.0 / ASK_REFILL_SECONDS, ASK_BURST, clock.monotonicNanos())
    private val inbound = TokenBucket(INBOUND_PER_SECOND, INBOUND_BURST, clock.monotonicNanos())
    private val live = TokenBucket(1.0 / LIVE_REFILL_SECONDS, LIVE_BURST, clock.monotonicNanos())
    private val notices = TokenBucket(1.0 / NOTICE_REFILL_SECONDS, 1, clock.monotonicNanos())
    private val checkIns = TokenBucket(1.0 / CHECK_IN_REFILL_SECONDS, CHECK_IN_BURST, clock.monotonicNanos())
    private val callMes = TokenBucket(1.0 / CALL_ME_REFILL_SECONDS, CALL_ME_BURST, clock.monotonicNanos())

    /** This link: Features announced to the partner, and what the partner announced (null: nothing yet). */
    private var announced = false
    private var partnerFeatures: Long? = null

    /** The first Together message on this link was not Features: the partner's build predates ADR-093. */
    private var partnerOld = false
    private var heardOnLink = false
    private var started = false

    val ui: StateFlow<TogetherUi> = uiState.asStateFlow()

    /** Arrivals while Nook is in front; lossy by design (the cards keep everything). */
    val effectsLive: SharedFlow<LiveEffect> = liveEvents.asSharedFlow()

    fun start() {
        check(!started) { "Invariant: started once" }
        started = true
        scope.launch { for (event in events) safely { handle(event) } }
        scope.launch {
            unlocked.distinctUntilChanged().collect { open -> events.send(Event.Storage(open)) }
        }
        scope.launch { pairing.distinctUntilChanged().collect { events.send(Event.Pairing) } }
        scope.launch {
            callConnected.distinctUntilChanged().collect { connected ->
                if (connected) events.send(Event.CallConnected)
            }
        }
    }

    // ---- The person's actions -----------------------------------------------------------------------------------

    suspend fun pulse(pattern: PulsePattern): SendResult = act(Action.Pulse(pattern))

    suspend fun askToTalk(): SendResult = act(Action.Ask)

    suspend fun answer(question: MessageId, answer: TalkAnswer): SendResult = act(Action.Answer(question, answer))

    /** Sends a check-in with an optional short [note] (fitted with [TogetherCodec.fitNote]; "" for none). */
    suspend fun checkIn(kind: CheckInKind, note: String = ""): SendResult =
        act(Action.CheckIn(kind, TogetherCodec.fitNote(note)))

    /** Sets "call me when you're free" for [TogetherLimits.CALL_ME_SPAN_MILLIS]; again restamps it. */
    suspend fun callMeWhenFree(): SendResult = act(Action.CallMe)

    /** Takes back this person's "call me when you're free"; never rate limited (it only ends a request). */
    suspend fun clearCallMe(): SendResult = act(Action.ClearCallMe)

    /** Removes a card. Never blocks; a full inbox drops it (the card stays and can be dismissed again). */
    fun dismiss(card: MessageId) {
        if (admitLocal()) {
            if (events.trySend(Event.Dismiss(card)).isFailure) localPending.decrementAndGet()
        }
    }

    /** Never waits for room: taps faster than the actor drains are refused, not queued without bound. */
    private suspend fun act(action: Action): SendResult {
        if (!admitLocal()) return SendResult.Slow
        val reply = CompletableDeferred<SendResult>()
        if (events.trySend(Event.Act(action, reply)).isFailure) {
            localPending.decrementAndGet()
            return SendResult.Slow
        }
        return withTimeoutOrNull(ACT_TIMEOUT_MILLIS) { reply.await() } ?: SendResult.Unavailable
    }

    private fun admitLocal(): Boolean {
        if (localPending.incrementAndGet() <= LOCAL_SLOTS) return true
        localPending.decrementAndGet()
        return false
    }

    // ---- The chat port (never blocks, never throws) -------------------------------------------------------------

    override fun linkUp(link: SharedLink) {
        if (events.trySend(Event.Up(link)).isFailure) link.abort(security = false)
    }

    override fun linkDown(epoch: Int) {
        // A handful per session: the slack above the inbound bound keeps room for them.
        events.trySend(Event.Down(epoch))
    }

    override fun receive(epoch: Int, payload: ByteArray): Boolean {
        if (inboundPending.incrementAndGet() > INBOX) {
            inboundPending.decrementAndGet()
            return false
        }
        val admitted = events.trySend(Event.Inbound(epoch, payload.copyOf())).isSuccess
        if (!admitted) inboundPending.decrementAndGet()
        return admitted
    }

    override fun resync(epoch: Int) {
        events.trySend(Event.Resync(epoch))
    }

    // ---- The actor ------------------------------------------------------------------------------------------------

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // ENGINEERING_STANDARDS 2.10, the actor's outermost handler: a fault is logged by code only, and one failed
            // event never stops the actor. What it did not keep is not acknowledged, so it comes again.
            logger?.debug(TAG, FAULT)
        }
    }

    private suspend fun handle(event: Event) {
        expire()
        when (event) {
            is Event.Storage -> onStorage(event.unlocked)
            Event.Pairing -> if (book != null) {
                // Unpaired, paired again or swapped by a restore: what memory holds may be a former partner's. The
                // reset deleted it at rest, so reading again shows nothing of theirs.
                book = reload()
                handed.clear()
                flush()
            }
            is Event.Up -> {
                link = event.link
                handed.clear()
                forgetPartnerFeatures()
                // Read again on every session: a pairing replaced meanwhile reads as empty, so nothing meant for a
                // former partner ever goes to the new one.
                if (book != null) book = reload()
                flush()
            }
            is Event.Down -> if (link?.epoch == event.epoch) dropLink()
            is Event.Resync -> if (link?.epoch == event.epoch) {
                handed.clear()
                announced = false
                flush()
            }
            is Event.Retry -> if (link?.epoch == event.epoch) flush()
            is Event.Inbound -> {
                inboundPending.decrementAndGet()
                if (link?.epoch == event.epoch) onInbound(event.payload)
            }
            is Event.Act -> {
                localPending.decrementAndGet()
                event.reply.complete(onAct(event.action))
            }
            is Event.Dismiss -> {
                localPending.decrementAndGet()
                book?.let { current -> if (current.dismiss(event.id)) persist(current) }
            }
            Event.CallConnected -> onCallConnected()
        }
        publish()
    }

    /** Drops call requests that ran out by this phone's clock (ADR-093). O(k). */
    private suspend fun expire() {
        val current = book ?: return
        if (current.expire(clock.nowEpochMillis())) persist(current)
    }

    /** A call connected: both phones clear call requests on their own side (ADR-093). */
    private suspend fun onCallConnected() {
        val current = book ?: return
        if (current.callConnected(clock.nowEpochMillis(), newId()) && persist(current)) flush()
    }

    private fun forgetPartnerFeatures() {
        announced = false
        partnerFeatures = null
        partnerOld = false
        heardOnLink = false
    }

    private suspend fun onStorage(open: Boolean) {
        if (!open) {
            book = null
            return
        }
        book = reload()
        flush()
    }

    private suspend fun reload(): TogetherBook? = when (val kept = store.load()) {
        is Outcome.Failure -> null
        is Outcome.Success -> kept.value?.let(TogetherStateCodec::decode) ?: TogetherBook()
    }

    /** Keeps [current]; on failure the in-memory state is replaced by what storage holds, so nothing unkept counts. */
    private suspend fun persist(current: TogetherBook): Boolean {
        if (store.save(TogetherStateCodec.encode(current)) is Outcome.Success) return true
        logger?.debug(TAG, NOT_KEPT)
        book = reload()
        return false
    }

    private suspend fun onAct(action: Action): SendResult {
        val current = book ?: return SendResult.Unavailable
        val now = clock.nowEpochMillis()
        val queued: SendResult = when (action) {
            is Action.Pulse -> when {
                current.mergePulse(action.pattern, now) -> SendResult.Queued
                !pulses.tryAcquire(clock.monotonicNanos()) -> SendResult.Slow
                else -> current.addPulse(action.pattern, now, newId()).asResult()
            }
            Action.Ask -> when {
                current.refreshAsk(now) -> SendResult.Queued
                !asks.tryAcquire(clock.monotonicNanos()) -> SendResult.Slow
                else -> current.addAsk(now, newId()).asResult()
            }
            is Action.Answer -> when (
                current.queueReply(action.question, action.answer, presenceShared(), now, newId())
            ) {
                is Outcome.Success -> SendResult.Queued
                is Outcome.Failure -> if (current.waiting >= TogetherLimits.MAX_OUTBOX) {
                    SendResult.Full
                } else {
                    SendResult.Unavailable
                }
            }
            is Action.CheckIn, Action.CallMe, Action.ClearCallMe -> onCheckInAct(action, current, now)
        }
        if (queued != SendResult.Queued) return queued
        if (!persist(current)) return SendResult.Unavailable
        flush()
        return SendResult.Queued
    }

    /** Check-ins and call requests (ADR-093); what is queued is kept and flushed by [onAct]. */
    private fun onCheckInAct(action: Action, current: TogetherBook, now: Long): SendResult = when (action) {
        is Action.CheckIn -> if (checkIns.tryAcquire(clock.monotonicNanos())) {
            current.addCheckIn(action.kind, action.note, now, newId()).asResult()
        } else {
            SendResult.Slow
        }
        Action.CallMe -> when {
            current.refreshCallMe(now) -> SendResult.Queued
            !callMes.tryAcquire(clock.monotonicNanos()) -> SendResult.Slow
            else -> current.setCallMe(now, newId()).asResult()
        }
        // Full: the CallMeDone did not fit, so the request stays and the person is told; never a false "taken back".
        Action.ClearCallMe -> if (current.calling == null) {
            SendResult.Unavailable
        } else {
            current.takeBackCallMe(now, newId()).asResult()
        }
        else -> error("Invariant: only check-in actions")
    }

    private fun Outcome<Unit>.asResult(): SendResult = when (this) {
        is Outcome.Success -> SendResult.Queued
        is Outcome.Failure -> SendResult.Full
    }

    private suspend fun onInbound(payload: ByteArray) {
        val message = when (val decoded = TogetherCodec.decode(payload)) {
            is Outcome.Failure -> {
                // Only a broken or hostile partner sends what does not decode (ADR-060): the session ends.
                logger?.debug(TAG, MALFORMED)
                link?.abort(security = true)
                dropLink()
                return
            }
            is Outcome.Success -> decoded.value
        }
        if (onFeatures(message)) return
        val current = book ?: return // Locked: nothing is kept, so nothing is acknowledged; it comes again.
        if (message is TogetherMessage.Ack) {
            val applied = current.receive(message, clock.nowEpochMillis()) as Applied.Acknowledged
            if (applied.removed > 0) persist(current)
            return
        }
        // Over the receive bound: dropped unacknowledged, so an honest partner sends it again later.
        if (!inbound.tryAcquire(clock.monotonicNanos())) return
        when (val applied = current.receive(message, clock.nowEpochMillis())) {
            Applied.Duplicate, Applied.Ignored -> acknowledge(message)
            is Applied.Stored -> if (persist(current)) {
                acknowledge(message)
                arrived(applied.card)
            }
            Applied.Withdrawn -> if (persist(current)) acknowledge(message)
            is Applied.Acknowledged -> Unit
        }
    }

    /**
     * Notes what the partner speaks on this link (ADR-093). The first message decides whether the partner's build is
     * older: a newer one always sends Features first. True when [message] was a Features message (nothing else to do
     * with it; it is never acknowledged and needs no storage). Bounded: it only replaces one value and flushes.
     */
    private suspend fun onFeatures(message: TogetherMessage): Boolean {
        val first = !heardOnLink
        heardOnLink = true
        if (message !is TogetherMessage.Features) {
            if (first) partnerOld = true
            return false
        }
        partnerFeatures = message.bits
        partnerOld = false
        flush()
        return true
    }

    /** The partner announced, on this link, that it speaks [message]'s type. */
    private fun partnerSpeaks(message: TogetherMessage): Boolean =
        !message.needsCheckIns || (partnerFeatures ?: 0L) and TogetherCodec.FEATURE_CHECK_INS != 0L

    private suspend fun acknowledge(message: TogetherMessage) {
        val id = message.signalId ?: return
        val ack = (TogetherCodec.encode(TogetherMessage.Ack(listOf(id))) as Outcome.Success).value
        // Best effort: a lost Ack only makes the partner send the signal again, which is acknowledged then. Features
        // always go first on a link, so the partner can tell a build that predates them (ADR-093).
        val open = link ?: return
        if (announce(open)) open.send(ack)
    }

    /** Live effects while Nook is in front, else at most one neutral notice a minute. */
    private fun arrived(card: TogetherCard) {
        val now = clock.monotonicNanos()
        if (!foreground()) {
            if (notices.tryAcquire(now)) effects.away()
            return
        }
        val effect = when (card) {
            is TogetherCard.Pulse -> LiveEffect.Pulse(card.pattern)
            is TogetherCard.Ask -> LiveEffect.Asked
            is TogetherCard.Reply -> LiveEffect.Answered(card.answer)
            is TogetherCard.CheckIn -> LiveEffect.CheckedIn(card.kind)
            is TogetherCard.CallMe -> LiveEffect.CallMe
        }
        if (!live.tryAcquire(now)) return // A flood: the card counts it, the phone stays calm.
        if (effect is LiveEffect.Pulse) effects.haptic(effect.pattern)
        liveEvents.tryEmit(effect)
    }

    /**
     * Sends every own signal not yet handed to this link, oldest first. Each is marked as left (and kept) before it
     * goes, so a tap after a crash never joins a message the partner may already hold. With presence sharing off, every
     * waiting answer loses "Free to talk" (kept) before anything goes (CLAUDE.md rule 11). Busy: tried again shortly;
     * Closed: waits for the next link.
     */
    private suspend fun flush() {
        val open = link ?: return
        if (!announce(open)) return
        val current = book ?: return
        if (current.outbox.none { it.id !in handed && partnerSpeaks(it.message) }) return
        val withdrawn = !presenceShared() && current.withdrawFree()
        val fresh = current.outbox.filter { it.id !in handed && !it.left && partnerSpeaks(it.message) }.map { it.id }
        if (fresh.isNotEmpty()) current.left(fresh)
        if ((withdrawn || fresh.isNotEmpty()) && !persist(current)) return
        // Read after the changes above, so what goes is exactly what is kept.
        val due = current.outbox.filter { it.id !in handed && partnerSpeaks(it.message) }
        for (out in due) {
            val bytes = (TogetherCodec.encode(out.message) as Outcome.Success).value
            when (open.send(bytes)) {
                LinkSend.Sent -> handed.add(out.id)
                LinkSend.Busy -> return retryLater(open.epoch)
                LinkSend.Closed -> return dropLink()
            }
        }
    }

    /** Sends Features once per link (and after a resync) before anything else; false when it could not go yet. */
    private suspend fun announce(open: SharedLink): Boolean {
        if (announced) return true
        val features = TogetherMessage.Features(TogetherCodec.OWN_FEATURES)
        val bytes = (TogetherCodec.encode(features) as Outcome.Success).value
        return when (open.send(bytes)) {
            LinkSend.Sent -> {
                announced = true
                true
            }
            LinkSend.Busy -> {
                retryLater(open.epoch)
                false
            }
            LinkSend.Closed -> {
                dropLink()
                false
            }
        }
    }

    private fun retryLater(epoch: Int) {
        if (retry?.isActive == true) return
        retry = scope.launch {
            delay(RETRY_MILLIS)
            events.trySend(Event.Retry(epoch))
        }
    }

    private fun dropLink() {
        link = null
        handed.clear()
        forgetPartnerFeatures()
        retry?.cancel()
        retry = null
    }

    private fun publish() {
        val current = book
        uiState.value = if (current == null) {
            TogetherUi()
        } else {
            TogetherUi(
                ready = true,
                cards = current.cards.asReversed(),
                waiting = current.waiting,
                asking = current.asking,
                free = current.free,
                calling = current.calling,
                partnerNeedsUpdate = link != null && partnerOld && current.outbox.any { it.message.needsCheckIns },
            )
        }
    }

    private fun newId(): MessageId = MessageId.of(clock.nowEpochMillis(), random.nextBytes(MessageId.SIZE - TIME_BYTES))

    companion object {
        /**
         * Partner messages waiting for the actor; more means a sender ignoring every bound (the session ends). An
         * honest partner sends at most its outbox on a new session and again on a resync, plus one Ack per signal of
         * ours: 3 × [TogetherLimits.MAX_OUTBOX] = 48, below this.
         */
        const val INBOX = 64

        /** The person's acts and dismissals waiting for the actor; more taps are refused ([SendResult.Slow]). */
        const val LOCAL_SLOTS = 8

        /** Room above [INBOX]: [LOCAL_SLOTS], plus a handful of link, storage, pairing and retry events. */
        private const val EVENT_SLACK = 32

        const val PULSE_BURST = 6
        const val PULSE_REFILL_SECONDS = 10.0
        const val ASK_BURST = 2
        const val ASK_REFILL_SECONDS = 60.0

        /** A session's resend plus one resync of an honest partner's full outbox. */
        const val INBOUND_BURST = 2 * TogetherLimits.MAX_OUTBOX
        const val INBOUND_PER_SECOND = 1.0
        const val LIVE_BURST = 3
        const val LIVE_REFILL_SECONDS = 5.0
        const val NOTICE_REFILL_SECONDS = 60.0

        /** Check-ins (ADR-093): 4 at once, then one a minute. */
        const val CHECK_IN_BURST = 4
        const val CHECK_IN_REFILL_SECONDS = 60.0

        /** Setting "call me when you're free" (taking it back is never limited): 2 at once, then one a minute. */
        const val CALL_ME_BURST = 2
        const val CALL_ME_REFILL_SECONDS = 60.0
        private const val LIVE_BUFFER = 4
        private const val RETRY_MILLIS = 2_000L
        private const val ACT_TIMEOUT_MILLIS = 10_000L
        private const val TIME_BYTES = 6
        private val TAG = LogTag.of("Together")
        private val FAULT = LogEvent.of("together.fault")
        private val NOT_KEPT = LogEvent.of("together.notKept")
        private val MALFORMED = LogEvent.of("together.malformed")
    }
}
