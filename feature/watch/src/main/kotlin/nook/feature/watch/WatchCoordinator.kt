package nook.feature.watch

import android.content.Context
import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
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
import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.PickerTrips
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.media.watch.PlayerSnapshot
import nook.core.media.watch.WatchEffect
import nook.core.media.watch.WatchEnd
import nook.core.media.watch.WatchFile
import nook.core.media.watch.WatchPhase
import nook.core.media.watch.WatchRole
import nook.core.media.watch.WatchSession
import nook.core.media.watch.WatchWait
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import nook.core.rtc.ChatSend
import nook.core.rtc.WatchInbound
import nook.core.rtc.WatchTransport
import javax.inject.Inject
import javax.inject.Singleton

/** Something the person should know, shown once. */
enum class WatchNotice { PartnerAway, Unreadable, NotAVideo, TooLarge, PartnerInvitedFirst, NoPicker }

/** What the watch screens show. Positions are media milliseconds. */
data class WatchUi(
    val phase: WatchPhase = WatchPhase.Idle,
    val role: WatchRole = WatchRole.Leader,
    val title: String = "",
    val sizeBytes: Long = 0,
    val durationMillis: Long = 0,
    /** The partner is in a session that can carry Watch Together right now. */
    val available: Boolean = false,
    /** A picked file is being read and fingerprinted. */
    val checking: Boolean = false,
    val notice: WatchNotice? = null,
    val speedPermille: Int = WatchSession.NORMAL_SPEED,
    /** Where the partner's player is now, by their last report; null before one arrives. */
    val partnerPositionMillis: Long? = null,
    /**
     * How far the partner's playhead is from this phone's, both taken at the same instant; null before a report or
     * without a player. The sync line reads this, not two positions sampled at different times.
     */
    val partnerGapMillis: Long? = null,
    /** This phone has a player open (the full-screen player belongs on screen). */
    val playerOpen: Boolean = false,
) {
    // The title is the partner's file name: never in a log line or crash text (security review L10).
    override fun toString(): String = "WatchUi(phase=$phase, role=$role, playerOpen=$playerOpen)"
}

/**
 * Watch Together in Sync mode for the whole app (ADR-075): one [WatchSession] fed by the session's control channel,
 * a tick and the local player, whose effects it carries out. Everything runs on the main thread, where the player
 * lives; the work per event is O(1) and fingerprinting runs on the IO dispatcher. Outgoing messages keep their order
 * through one bounded queue. A malformed watch message from the partner ends the watch session (fail closed).
 */
@Singleton
@Suppress("TooManyFunctions")
class WatchCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val transport: WatchTransport,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val dispatchers: DispatcherProvider,
    private val trips: PickerTrips,
) : WatchPlayerEvents {
    // A last resort only: every handler below catches its own failure and ends the watch session (review M7).
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.main + CoroutineExceptionHandler { _, _ -> })
    private val files = WatchFiles(context)
    private val session = WatchSession(newId = { WatchId(random.nextBytes(WatchId.SIZE)) }, newToken = random::nextLong)
    private val outbox = Channel<WatchMessage>(OUTBOX_CAPACITY)
    private val state = MutableStateFlow(WatchUi())
    val ui: StateFlow<WatchUi> = state.asStateFlow()

    private var epoch: Int? = null
    private var localUri: Uri? = null
    private var title = ""
    private var player: WatchPlayer? = null
    private var ticker: Job? = null
    private var checking = false
    private var notice: WatchNotice? = null

    /**
     * Nook is not in front (process ON_STOP, which also covers a destroyed activity under a running call): nothing
     * plays unseen. Unseen until the process lifecycle says otherwise, so a failure to observe it fails closed.
     */
    private var background = true

    /** An End or Decline written while apart: sent on the next connection, so the partner does not wait. */
    private var pendingFarewell: WatchMessage? = null

    /** Inbound token bucket: a partner flooding watch messages is cut off, never a busy main thread. */
    private var tokens = INBOUND_BURST.toDouble()
    private var tokensAt = 0L

    /** The open player, for the screen's video surface; null when none is open. */
    internal val currentPlayer: WatchPlayer? get() = player

    init {
        scope.launch {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> setVisible(true)
                        Lifecycle.Event.ON_STOP -> setVisible(false)
                        else -> Unit
                    }
                },
            )
        }
        scope.launch {
            combine(transport.link, transport.partnerFeatures) { link, features ->
                val watch = features != null && ProtocolFeatures.has(features.features, ProtocolFeatures.WATCH)
                link?.epoch?.takeIf { watch && features.epoch == it }
            }.distinctUntilChanged().collect(::onEpoch)
        }
        scope.launch { transport.watchInbound.collect { guarded { onInbound(it) } } }
        scope.launch { for (message in outbox) guarded { send(message) } }
    }

    // ---- From the screens -----------------------------------------------------------------------------------------

    /** Propose [uri], the person's copy, to the partner. */
    fun propose(uri: Uri) = pick(uri) { file ->
        if (session.active) {
            notice = WatchNotice.PartnerInvitedFirst
            return@pick
        }
        adopt(file)
        run(session.propose(WatchFile(file.name, file.size, file.fingerprint, file.durationMillis), now()))
    }

    /** Answer the partner's invitation with [uri], this person's copy. */
    fun accept(uri: Uri) = pick(uri) { file ->
        if (session.phase !is WatchPhase.Invited) return@pick
        adopt(file)
        run(session.accept(file.size, file.fingerprint, clock.monotonicNanos()))
    }

    /**
     * The system picker opened (true) or returned (false): the app lock and the link both count the trip as being in
     * Nook, within their bounds (ADR-077), so the choice still has a session to go to.
     */
    fun picking(active: Boolean) {
        if (active) trips.opening() else trips.returned()
        transport.setPicking(active)
    }

    fun decline() = guarded { run(session.decline()) }

    fun leave() = guarded { run(session.leave()) }

    fun dismiss() = guarded {
        session.dismiss()
        notice = null
        title = ""
        publish()
    }

    fun clearNotice() {
        notice = null
        publish()
    }

    /** The phone has no system file picker to choose a film with. */
    fun noPicker() {
        notice = WatchNotice.NoPicker
        publish()
    }

    fun togglePlay() = guarded {
        val snapshot = snapshot()
        // By the session, not the player: during a countdown or a parked start the player is still paused.
        run(if (startedOrPlaying()) session.pause(snapshot, now()) else session.play(snapshot, now()))
    }

    /** Nook came to the front ([visible]) or left it: playing on unseen is never what the person wants. */
    private fun setVisible(visible: Boolean) = guarded {
        background = !visible
        run(session.setVisible(visible, now()))
    }

    private fun startedOrPlaying(): Boolean =
        session.phase == WatchPhase.Playing || session.phase is WatchPhase.Countdown

    fun seekTo(positionMillis: Long) = guarded { run(session.seek(positionMillis, now())) }

    fun skip(deltaMillis: Long) = seekTo((snapshot().positionMillis + deltaMillis).coerceAtLeast(0))

    fun setSpeed(permille: Int) = guarded { run(session.speed(permille, snapshot(), now())) }

    // ---- From the player ------------------------------------------------------------------------------------------

    override fun onPlayerReady(positionMillis: Long) = guarded { run(session.playerReady(positionMillis, now())) }

    override fun onPlayerStalled(positionMillis: Long) = guarded { run(session.playerStalled(positionMillis, now())) }

    override fun onPlayerEnded() = guarded { run(session.finished()) }

    override fun onPlayerFailed() = guarded { run(session.leave(lost = true)) }

    // ---- Internals ------------------------------------------------------------------------------------------------

    private fun pick(uri: Uri, then: (PickedFile) -> Unit) {
        if (checking) return
        if (epoch == null) {
            notice = WatchNotice.PartnerAway
            publish()
            return
        }
        checking = true
        publish()
        scope.launch {
            val result = withContext(dispatchers.io) { files.inspect(uri) }
            checking = false
            when (result) {
                is WatchFiles.Result.Picked -> guarded { then(result.file) }
                is WatchFiles.Result.Failed -> notice = when (result.problem) {
                    PickProblem.TooLarge -> WatchNotice.TooLarge
                    PickProblem.Empty -> WatchNotice.NotAVideo
                    PickProblem.Unreadable -> WatchNotice.Unreadable
                }
            }
            publish()
        }
    }

    /** The picker's grant to [file] lasts while Nook runs; it is never taken as persistable (ADR-075 item 10). */
    private fun adopt(file: PickedFile) {
        localUri = file.uri
        title = file.name
    }

    private fun onEpoch(current: Int?) = guarded {
        val previous = epoch
        epoch = current
        if (previous != null && current != previous) run(session.linkLost(now()))
        if (current != null && current != previous) {
            pendingFarewell?.let { farewell ->
                pendingFarewell = null
                outbox.trySend(farewell)
            }
            run(session.linkBack(snapshot(), now()))
        }
        publish()
    }

    private fun onInbound(inbound: WatchInbound) {
        if (inbound.epoch != epoch || !admit(now())) return
        when (val decoded = WatchCodec.decodePadded(inbound.payload)) {
            is Outcome.Success -> {
                val message = decoded.value
                val wasInvited = session.phase is WatchPhase.Invited
                val effects = session.receive(message, inbound.receivedAtNanos, snapshot(), now())
                // The partner's file name names this session only once it is the invitation shown (review L1).
                if (message is WatchMessage.Propose && !wasInvited && session.phase is WatchPhase.Invited) {
                    title = WatchNames.clean(message.name)
                }
                run(effects)
            }
            // Authenticated yet malformed: a broken or hostile sender. The watch session ends here.
            is Outcome.Failure -> run(session.fail())
        }
    }

    /** Token bucket over inbound messages: [INBOUND_PER_SECOND] sustained, [INBOUND_BURST] at once. O(1). */
    private fun admit(nowNanos: Long): Boolean {
        val refill = (nowNanos - tokensAt).coerceAtLeast(0) / NANOS_PER_SECOND * INBOUND_PER_SECOND
        tokens = (tokens + refill).coerceAtMost(INBOUND_BURST.toDouble())
        tokensAt = nowNanos
        if (tokens < 1) return false
        tokens -= 1
        return true
    }

    /**
     * Runs [block]; a failure inside it (a player that throws, a platform surprise) ends the watch session with a
     * typed reason instead of silently killing the loop that called it (protocol review M7). Never the call.
     */
    @Suppress("TooGenericExceptionCaught")
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            closeQuietly()
            // The partner is told (End), so it stops at once instead of waiting for silence.
            runCatching { session.fail().filterIsInstance<WatchEffect.Send>().forEach { outbox.trySend(it.message) } }
            if (session.phase == WatchPhase.Idle) title = ""
            transport.setWatching(false)
            publish()
        }
    }

    private fun closeQuietly() {
        runCatching { player?.release() }
        player = null
        localUri = null
        ticker?.cancel()
        ticker = null
    }

    private fun run(effects: List<WatchEffect>) {
        effects.forEach(::apply)
        holdWhileUnseen()
        if (session.phase == WatchPhase.Idle) title = ""
        // Only a session this person chose keeps a quiet session up; an invitation alone never does (review H1).
        transport.setWatching(session.wantsSession)
        if (session.active && ticker?.isActive != true) {
            ticker = scope.launch {
                while (isActive && session.active) {
                    delay(TICK_MILLIS)
                    guarded {
                        session.tick(snapshot(), now()).forEach(::apply)
                        holdWhileUnseen()
                        if (!session.active) transport.setWatching(false)
                        publish()
                    }
                }
            }
        }
        publish()
    }

    private fun apply(effect: WatchEffect) {
        when (effect) {
            is WatchEffect.Send -> outbox.trySend(effect.message)
            is WatchEffect.Open -> open()
            // Unseen, nothing may start the player, not even for the lead before a Pause lands (review M-1).
            is WatchEffect.Schedule -> player?.schedule(if (background) effect.copy(play = false) else effect)
            is WatchEffect.Rate -> player?.rate(effect.factor)
            is WatchEffect.Seek -> player?.seek(effect.positionMillis)
            WatchEffect.Hold -> player?.hold()
            WatchEffect.Close -> close()
        }
    }

    private fun open() {
        val uri = localUri ?: return run(session.leave(lost = true))
        player?.release()
        player = WatchPlayer(context, uri, this, clock::monotonicNanos)
    }

    /**
     * Whatever started it (a partner's Play, the countdown, a stall's resume), nothing plays while Nook is not in
     * front: this phone pauses both (security review M5). Called after every batch of effects.
     */
    private fun holdWhileUnseen() {
        if (!background) return
        if (startedOrPlaying()) session.pause(snapshot(), now()).forEach(::apply)
        // The player itself, whatever the session believes: it stops now, not at the Pause's instant.
        if (player?.playing == true) player?.hold()
    }

    private fun close() {
        player?.release()
        player = null
        localUri = null
        ticker?.cancel()
        ticker = null
    }

    private suspend fun send(message: WatchMessage) {
        val bytes = (WatchCodec.encodePadded(message) as? Outcome.Success)?.value ?: return
        val farewell = message is WatchMessage.End || message is WatchMessage.Decline
        repeat(SEND_TRIES) {
            val target = epoch
            if (target == null) {
                // Apart: a goodbye waits for the next connection (one slot, the latest); anything else is moot.
                if (farewell) pendingFarewell = message
                return
            }
            when (transport.sendWatch(target, bytes)) {
                ChatSend.Sent, ChatSend.Closed -> return
                ChatSend.Busy -> delay(BUSY_RETRY_MILLIS)
            }
        }
    }

    private fun snapshot(): PlayerSnapshot {
        val open = player ?: return PlayerSnapshot(0, false)
        return PlayerSnapshot(open.positionMillis, open.playing, open.buffering)
    }

    private fun now(): Long = clock.monotonicNanos()

    private fun publish() {
        val file = session.file
        val partnerAt = session.partnerPositionMillis
        val partnerNow = partnerAt?.let { position ->
            if (!session.partnerPlaying) return@let position
            val elapsedMillis = (now() - session.partnerAtNanos) / NANOS_PER_MILLI
            position + (elapsedMillis * session.speedPermille / WatchSession.NORMAL_SPEED).coerceAtLeast(0)
        }
        val own = player?.positionMillis
        val gap = if (partnerNow != null && own != null) partnerNow - own else null
        state.value = WatchUi(
            phase = session.phase,
            role = session.role,
            title = title,
            sizeBytes = file?.size ?: 0,
            durationMillis = player?.durationMillis?.takeIf { it > 0 } ?: file?.durationMillis ?: 0,
            available = epoch != null,
            checking = checking,
            notice = notice,
            speedPermille = session.speedPermille,
            partnerPositionMillis = partnerNow,
            partnerGapMillis = gap,
            playerOpen = player != null,
        )
    }

    private companion object {
        const val OUTBOX_CAPACITY = 64
        const val SEND_TRIES = 20
        const val BUSY_RETRY_MILLIS = 25L
        const val TICK_MILLIS = 100L
        const val NANOS_PER_MILLI = 1_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000.0
        const val INBOUND_PER_SECOND = 40.0
        const val INBOUND_BURST = 80
    }
}

/** Whether the waiting phase is about this phone's own stall. */
internal val WatchPhase.waitingForMe: Boolean get() = this == WatchPhase.Waiting(WatchWait.MyBuffering)

/** The end reasons the person needs explained. */
internal val WatchPhase.endReason: WatchEnd? get() = (this as? WatchPhase.Ended)?.why
