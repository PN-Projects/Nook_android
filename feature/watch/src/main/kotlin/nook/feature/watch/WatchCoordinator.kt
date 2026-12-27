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
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.PickerTrips
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.media.watch.PlayerSnapshot
import nook.core.media.watch.StreamClient
import nook.core.media.watch.StreamHost
import nook.core.media.watch.StreamVerdict
import nook.core.media.watch.WatchEffect
import nook.core.media.watch.WatchEnd
import nook.core.media.watch.WatchFile
import nook.core.media.watch.WatchPhase
import nook.core.media.watch.WatchRole
import nook.core.media.watch.WatchSession
import nook.core.media.watch.WatchWait
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.watch.ListenSkip
import nook.core.protocol.watch.ListenStep
import nook.core.protocol.watch.StreamCodec
import nook.core.protocol.watch.StreamMessage
import nook.core.protocol.watch.TogetherMessage
import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import nook.core.rtc.ChatSend
import nook.core.rtc.StreamInbound
import nook.core.rtc.WatchInbound
import nook.core.rtc.WatchTransport
import nook.feature.watch.listen.ListenControls
import nook.feature.watch.listen.ListenHost
import nook.feature.watch.listen.ListenPresence
import nook.feature.watch.listen.ListenRunner
import nook.feature.watch.listen.ListenSnapshot
import nook.feature.watch.look.LookTogether
import nook.feature.watch.resume.FilmIdentity
import nook.feature.watch.resume.FilmPosition
import nook.feature.watch.resume.ResumeKeeper
import nook.feature.watch.resume.WatchResume
import nook.feature.watch.subtitle.OwnSubtitles
import nook.feature.watch.subtitle.SubtitleFiles
import nook.feature.watch.subtitle.SubtitleUi
import javax.inject.Inject
import javax.inject.Singleton

/** Something the person should know, shown once. */
enum class WatchNotice { PartnerAway, Unreadable, NotAVideo, TooLarge, PartnerInvitedFirst, NoPicker, NeedsUpdate }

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
    /** The partner's phone can receive a film streamed from this one (Stream mode, ADR-076). */
    val canStream: Boolean = false,
    /** This session streams the film from the proposer's phone. */
    val streamed: Boolean = false,
    /** Stream mode, as the guest: the link carries less than the film needs, so it may pause to load. */
    val tooSlow: Boolean = false,
    /**
     * The film just picked to propose was watched here before (ADR-105): where it stopped, offered as "Resume from"
     * or "Start over" before the invitation goes. Null when there is nothing to offer.
     */
    val resumeOffer: Long? = null,
    /** Listen together (ADR-118): the partner's phone speaks it on this link (Caps bit 34). */
    val canListen: Boolean = false,
    /** A playlist runs here (as its leader or as the partner who joined), or the invitation shown is one. */
    val listening: Boolean = false,
    /** This phone leads the playlist. */
    val listenLeading: Boolean = false,
    /** A playlist runs on this phone right now (between two tracks too). */
    val listenRunning: Boolean = false,
    /** 1-based track number and the playlist's length; null outside a playlist. */
    val track: Pair<Int, Int>? = null,
) {
    // The title is the partner's file name: never in a log line or crash text (security review L10).
    override fun toString(): String = "WatchUi(phase=$phase, role=$role, playerOpen=$playerOpen)"
}

/**
 * Watch Together for the whole app, in Sync mode (ADR-075) and Stream mode (ADR-076): one [WatchSession] fed by the
 * session's control channel,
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
    resume: WatchResume,
    together: TogetherParts,
) : WatchPlayerEvents {
    // A last resort only: every handler below catches its own failure and ends the watch session (review M7).
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.main + CoroutineExceptionHandler { _, _ -> })
    private val files = WatchFiles(context)
    private val session = WatchSession(newId = { WatchId(random.nextBytes(WatchId.SIZE)) }, newToken = random::nextLong)
    private val outbox = Channel<WatchMessage>(OUTBOX_CAPACITY)
    private val state = MutableStateFlow(WatchUi())
    val ui: StateFlow<WatchUi> = state.asStateFlow()

    /** Looking at photos together (ADR-118): its messages arrive here, the control channel's one watch consumer. */
    private val look: LookTogether = together.look

    /** Listen together's foreground notification, verified on screen before anything plays out of sight (ADR-118). */
    private val presence: ListenPresence = together.presence

    /** Listen together (ADR-118): playlists over this session, and the foreground service that plays them unseen. */
    private val listen = ListenRunner(Host(), together.presence, files::inspect, scope, dispatchers.io) {
        WatchId(random.nextBytes(WatchId.SIZE))
    }
    private val snapshotState = MutableStateFlow<ListenSnapshot?>(null)

    /** What the system's media controls show while a playlist runs; null otherwise (the service then stops). */
    val listenSnapshot: StateFlow<ListenSnapshot?> = snapshotState.asStateFlow()

    /** Controls from outside Nook (headset, lock screen), all through the shared timeline. */
    val listenControls: ListenControls = object : ListenControls {
        override fun play() = this@WatchCoordinator.play()

        override fun pause() = this@WatchCoordinator.pause()

        override fun seekTo(positionMillis: Long) = this@WatchCoordinator.seekTo(positionMillis)

        override fun skip(step: ListenStep) = this@WatchCoordinator.skip(step)
    }

    /** The partner announced Caps bit 34 on this link. */
    private var partnerTogether = false

    /** Remembered positions (ADR-105): offered when proposing a film again, written while one plays. */
    private val keeper = ResumeKeeper(resume, scope, dispatchers.io)

    /** The person's own subtitle file for this session (ADR-105); memory only. */
    private val subtitles = OwnSubtitles(scope, dispatchers.io)
    val subtitleUi: StateFlow<SubtitleUi> = subtitles.ui

    /**
     * A picked film waiting for "Resume from" or "Start over" before its invitation goes (ADR-105). Dropped as soon as
     * the question is out of date: a session starts (the partner invited first), the link is lost, Nook leaves the
     * front or a panic lock runs. So an answer never proposes a film picked long before (security review).
     */
    private var pendingStart: PendingStart? = null

    // Read by the stream threads too.
    @Volatile
    private var epoch: Int? = null
    private var partnerStreams = false

    /** Stream mode, as the host: serves the guest's ranges from this phone's file. */
    @Volatile
    private var streamHost: StreamHost? = null
    private var hostPump: Job? = null

    /** Stream mode, as the guest: the player's reads become range requests. */
    @Volatile
    private var streamClient: StreamClient? = null

    /**
     * The guest's requests and the host's refusals, in order, each with the link it belongs to (the host's chunks go
     * through [hostPump]). A message whose link has gone is dropped by the transport, never sent on the next link
     * (protocol review M5): the guest asks again there under new numbers.
     */
    private val streamOut = Channel<Pair<StreamMessage, Int>>(STREAM_OUTBOX_CAPACITY)

    /**
     * Requests that came before this phone's host started (the partner's Accept and its first requests travel on
     * different channels): replayed into the host when it starts. Bounded; other sessions' requests are ignored there.
     */
    private val earlyRequests = ArrayDeque<Pair<StreamMessage, Int>>()

    /** Wakes the host's pump when a request arrives, so an idle host sleeps instead of polling (review L7). */
    private val hostWake = Channel<Unit>(Channel.CONFLATED)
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
                val streams = features != null && ProtocolFeatures.has(features.features, ProtocolFeatures.WATCH_STREAM)
                link?.epoch?.takeIf { watch && features.epoch == it }
                    ?.let { Triple(it, streams, TogetherGate.allows(features?.features)) }
            }.distinctUntilChanged().collect { current ->
                partnerStreams = current?.second == true
                partnerTogether = current?.third == true
                onEpoch(current?.first)
            }
        }
        // Each message is handled on its own: a surprise in one ends the watch session, never these loops (L8).
        scope.launch(dispatchers.io) { transport.streamInbound.collect { streamGuarded { onStream(it) } } }
        scope.launch(dispatchers.io) {
            for ((message, link) in streamOut) streamGuarded { sendStream(message, link) }
        }
        scope.launch {
            transport.streamClosed.collect { closed ->
                // The stream cannot go on in this session (closed or overrun): say so rather than buffer forever.
                guarded {
                    if (closed != null && closed == epoch && session.file?.stream == true) run(session.fail())
                    publish()
                }
            }
        }
        scope.launch { transport.watchInbound.collect { guarded { onInbound(it) } } }
        // ADR-081: through an ICE restart the session stays; the partner's silence then means nothing.
        scope.launch {
            transport.linkDegraded.collect { degraded -> guarded { session.linkDegraded(degraded, now()) } }
        }
        scope.launch { for (message in outbox) guarded { send(message) } }
        // The listening service came up or went: music may play out of sight only while it shows (ADR-118).
        scope.launch { presence.shown.collect { guarded { run(session.setVisible(visibleNow(), now())) } } }
    }

    // ---- From the screens -----------------------------------------------------------------------------------------

    /**
     * Propose [uri], the person's copy, to the partner: in Sync mode, or in Stream mode ([stream]) when the partner's
     * phone supports it, where only this phone needs the file.
     */
    fun propose(uri: Uri, stream: Boolean = false) = pick(uri, offerResume = true) { file, offered ->
        if (session.active) {
            notice = WatchNotice.PartnerInvitedFirst
            return@pick
        }
        // Watched here before: the person chooses where it starts before the invitation goes (ADR-105).
        if (offered != null) {
            pendingStart = PendingStart(file, stream, offered)
            return@pick
        }
        start(file, stream, 0)
    }

    /**
     * The person answered the resume offer: from the remembered position ([resume]) or from the start. The position
     * travels as the first Play's position once both phones are Ready; the invitation itself is unchanged.
     */
    fun startFrom(resume: Boolean) = guarded {
        val pending = pendingStart ?: return@guarded
        pendingStart = null
        when {
            session.active -> notice = WatchNotice.PartnerInvitedFirst
            epoch == null -> notice = WatchNotice.PartnerAway
            else -> start(pending.file, pending.stream, if (resume) pending.offerMillis else 0)
        }
        publish()
    }

    /** The person closed the resume offer: nothing is proposed. */
    fun cancelStart() {
        pendingStart = null
        publish()
    }

    private fun start(file: PickedFile, stream: Boolean, startAtMillis: Long) {
        adopt(file)
        val streamed = stream && streamUsable()
        val offered = WatchFile(file.name, file.size, file.fingerprint, file.durationMillis, streamed)
        run(session.propose(offered, now(), startAtMillis))
    }

    /** Answer the partner's Stream mode invitation: nothing to pick, the film comes from their phone. */
    fun acceptStream() = guarded {
        val invited = session.phase as? WatchPhase.Invited ?: return@guarded
        if (!invited.file.stream || epoch == null) return@guarded
        // This link's stream already closed: accepting would only wait forever (security re-review M1).
        if (!streamUsable()) return@guarded run(session.fail())
        localUri = null
        run(session.accept(invited.file.size, invited.file.fingerprint, now()))
    }

    /** Answer the partner's invitation with [uri], this person's copy. */
    fun accept(uri: Uri) = pick(uri) { file, _ ->
        val invited = session.phase as? WatchPhase.Invited ?: return@pick
        if (invited.file.stream) return@pick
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

    /**
     * Plays the film for both phones, whatever the session's phase was: a late or repeated press never pauses (the
     * picture-in-picture Play action, ADR-097). Already playing or counting down: nothing is sent.
     */
    fun play() = guarded {
        if (!startedOrPlaying()) run(session.play(snapshot(), now()))
    }

    /**
     * Pauses the film for both phones; a late or repeated press never resumes it (ADR-097). Already paused: nothing is
     * sent.
     */
    fun pause() = guarded {
        if (startedOrPlaying()) run(session.pause(snapshot(), now()))
    }

    /**
     * Panic lock (ADR-098): pauses a film that plays or counts down, for both phones as any pause does; does nothing
     * otherwise, so a second call changes nothing. Main thread, O(1).
     */
    fun pauseForPanic() = guarded {
        dropPendingStart()
        look.closeForPanic()
        if (startedOrPlaying()) run(session.pause(snapshot(), now())) else publish()
    }

    /** Nook came to the front ([visible]) or left it: playing on unseen is never what the person wants. */
    private fun setVisible(visible: Boolean) = guarded {
        background = !visible
        // Leaving the front (and so any app lock) drops an unanswered resume offer.
        if (!visible) dropPendingStart()
        // Out of sight only with the notification verified on screen now, not as last seen (security review M).
        if (!visible && listen.driver.active) presence.verify()
        run(session.setVisible(visibleNow(), now()))
    }

    /** Nook is in front, or a playlist runs with its notification showing (ADR-118). */
    private fun visibleNow(): Boolean = !background || listen.playsUnseen

    private fun dropPendingStart() {
        pendingStart = null
    }

    private fun startedOrPlaying(): Boolean =
        session.phase == WatchPhase.Playing || session.phase is WatchPhase.Countdown

    fun seekTo(positionMillis: Long) = guarded { run(session.seek(positionMillis, now())) }

    fun skip(deltaMillis: Long) = seekTo((snapshot().positionMillis + deltaMillis).coerceAtLeast(0))

    fun setSpeed(permille: Int) = guarded { run(session.speed(permille, snapshot(), now())) }

    // ---- Listen together (ADR-118) --------------------------------------------------------------------------------

    /** Plays [uris] (1 to 50 audio files) together, track after track: streamed from here, or each its own copy. */
    fun listen(uris: List<Uri>, stream: Boolean) = guarded {
        when {
            epoch == null -> notice = WatchNotice.PartnerAway
            !partnerTogether -> notice = WatchNotice.NeedsUpdate
            session.active -> notice = WatchNotice.PartnerInvitedFirst
            else -> listen.start(uris, stream) { notice = WatchNotice.Unreadable }
        }
        publish()
    }

    /** Joins the partner's playlist with this person's own copies [uris] (Sync mode). */
    fun joinListening(uris: List<Uri>) = guarded { listen.join(uris) { notice = WatchNotice.Unreadable } }

    /** Joins the partner's playlist from their phone (Stream mode). */
    fun joinListeningStream() = guarded { listen.joinStream() }

    /** Next or previous track: the leader moves both phones; the partner asks the leader. */
    fun skip(step: ListenStep) = guarded { listen.step(step) }

    /** Leaves the playlist: the current track ends for both phones and nothing more is offered. */
    fun leaveListening() = guarded {
        listen.stop()
        run(session.leave())
    }

    // ---- Own subtitle file (ADR-105) ------------------------------------------------------------------------------

    /** Reads the person's own subtitle file at [uri] for this session; its subtitles replace the film's own. */
    fun addSubtitles(uri: Uri) {
        if (player == null) return
        subtitles.load({ SubtitleFiles.read(context.contentResolver, uri) }) { player?.embeddedSubtitles(false) }
    }

    /** Shows the own file's subtitles ([on]) or hides them; the film's own subtitles are then the player's choice. */
    fun showOwnSubtitles(on: Boolean) {
        subtitles.show(on)
        player?.embeddedSubtitles(!subtitles.ui.value.shown)
    }

    /** The own file's subtitles one step later ([later]) or earlier. */
    fun shiftSubtitles(later: Boolean) = subtitles.shift(later)

    fun clearSubtitleProblem() = subtitles.clearProblem()

    // ---- From the player ------------------------------------------------------------------------------------------

    override fun onPlayerReady(positionMillis: Long) = guarded { run(session.playerReady(positionMillis, now())) }

    override fun onPlayerStalled(positionMillis: Long) = guarded { run(session.playerStalled(positionMillis, now())) }

    override fun onPlayerEnded() = guarded { run(session.finished()) }

    /**
     * Listen together (ADR-118 amendment): the headphones went (unplugged, or Bluetooth disconnected). The music would
     * go on from the loudspeaker, usually with nobody looking, so it pauses for both phones as any pause does: never
     * one phone alone. Already paused: nothing is sent. The player stops at once, not at the Pause's instant.
     */
    override fun onAudioBecomingNoisy() = guarded {
        if (session.file?.listen == null) return@guarded
        if (startedOrPlaying()) run(session.pause(snapshot(), now()))
        player?.hold()
    }

    override fun onPlayerFailed() = guarded {
        // The guest's player stops when the host's file went: that is the partner's file, not this phone's (re-review
        // L-B), whichever thread noticed first.
        if (streamClient?.hostLost == true) run(session.partnerLost()) else run(session.leave(lost = true))
    }

    /** Stream mode can run on this link: the partner's phone has it and the stream channel has not closed. */
    private fun streamUsable(): Boolean {
        val current = epoch ?: return false
        return partnerStreams && transport.streamClosed.value != current
    }

    // ---- Internals ------------------------------------------------------------------------------------------------

    /** Reads and fingerprints [uri]; with [offerResume], also looks up a remembered position for it (ADR-105). */
    private fun pick(uri: Uri, offerResume: Boolean = false, then: (PickedFile, Long?) -> Unit) {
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
            val offered = (result as? WatchFiles.Result.Picked)?.file?.takeIf { offerResume }?.let { file ->
                keeper.offerFor(FilmIdentity(file.size, file.fingerprint))
            }
            checking = false
            when (result) {
                is WatchFiles.Result.Picked -> guarded { then(result.file, offered) }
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
        if (previous != null && current != previous) {
            // An unanswered resume offer belongs to the lost link; the person picks again once it is back.
            dropPendingStart()
            // The host needs no reset here: it follows the link its requests come on (review L6).
            streamClient?.linkLost()
            run(session.linkLost(now()))
        }
        if (current != null && current != previous) {
            streamClient?.linkBack()
            pendingFarewell?.let { farewell ->
                pendingFarewell = null
                outbox.trySend(farewell)
            }
            run(session.linkBack(snapshot(), now()))
            endListeningIfUncarried()
        }
        publish()
    }

    /**
     * A new link whose partner no longer announces Caps bit 34 (or Stream mode, for a streamed playlist) cannot carry
     * the playlist (ADR-118 item 6, security review M): it ends here, and for the partner through an ordinary End or
     * Decline, so no type 12 or 13 ever goes to a phone that did not announce it on this link.
     */
    private fun endListeningIfUncarried() {
        if (!listen.driver.active) return
        val streamed = session.file?.let { it.listen != null && it.stream } == true
        if (partnerTogether && (!streamed || partnerStreams)) return
        listen.stop()
        if (session.active && session.file?.listen != null) run(session.leave())
    }

    private fun onInbound(inbound: WatchInbound) {
        if (inbound.epoch != epoch || !admit(now())) return
        when (val decoded = WatchCodec.decodePadded(inbound.payload, together = partnerTogether)) {
            is Outcome.Success -> {
                val message = decoded.value
                if (message is TogetherMessage) return onTogether(message, inbound.epoch)
                // A Stream invitation from a phone that never announced Stream mode could never stream (review L3).
                if (message is WatchMessage.Propose && message.stream && !partnerStreams) return run(session.fail())
                val wasInvited = session.phase is WatchPhase.Invited
                val effects = session.receive(message, inbound.receivedAtNanos, snapshot(), now())
                // The partner's file name names this session only once it is the invitation shown (review L1).
                if (message is WatchMessage.Propose && !wasInvited && session.phase is WatchPhase.Invited) {
                    title = WatchNames.clean(message.name)
                }
                run(effects)
                if (message is WatchMessage.Propose) listen.onInvited()
            }
            // Authenticated yet malformed: a broken or hostile sender. A viewing message ends the photo set as
            // broken (security review L); anything else ends the watch session here.
            is Outcome.Failure -> {
                val type = WatchCodec.peekPaddedType(inbound.payload)
                val viewing = partnerTogether && type != null && TogetherWire.isViewing(type)
                if (viewing) look.broken() else run(session.fail())
            }
        }
    }

    /** A bit-34 message (ADR-118): a listen skip for the playlist, anything else for the shared photo viewer. */
    private fun onTogether(message: TogetherMessage, onEpoch: Int) {
        if (message is ListenSkip) listen.onSkip(message) else look.receive(message, onEpoch)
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
        runCatching { keeper.closing(filmPosition()) }
        subtitles.clear()
        runCatching { player?.release() }
        runCatching { stopStream() }
        player = null
        localUri = null
        ticker?.cancel()
        ticker = null
    }

    private fun run(effects: List<WatchEffect>) {
        effects.forEach(::apply)
        listen.afterRun()
        // A session started (the partner's invitation came first): the unanswered resume offer is out of date.
        if (session.active) dropPendingStart()
        holdWhileUnseen()
        keeper.observe(session.phase, now(), ::filmPosition)
        if (session.phase == WatchPhase.Idle) title = ""
        // Only a session this person chose keeps a quiet session up; an invitation alone never does (review H1).
        transport.setWatching(session.wantsSession)
        if (session.active && ticker?.isActive != true) {
            ticker = scope.launch {
                while (isActive && session.active) {
                    delay(TICK_MILLIS)
                    guarded {
                        streamClient?.tick(now())
                        session.tick(snapshot(), now()).forEach(::apply)
                        holdWhileUnseen()
                        keeper.observe(session.phase, now(), ::filmPosition)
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
        val file = session.file ?: return run(session.leave(lost = true))
        val id = session.sessionId ?: return run(session.leave(lost = true))
        player?.release()
        stopStream()
        // The stream channel of this link closed before the film opened (security re-review M1, re-review M-B).
        if (file.stream && !streamUsable()) return run(session.fail())
        if (file.stream && session.role == WatchRole.Follower) {
            val client = StreamClient(id, file.size, file.durationMillis, clock::monotonicNanos, { message ->
                val link = epoch
                link != null && streamOut.trySend(message to link).isSuccess
            })
            streamClient = client
            player = WatchPlayer(context, WatchMedia.Stream(client), this, clock::monotonicNanos, file.listen != null)
            return
        }
        val uri = localUri ?: return run(session.leave(lost = true))
        if (file.stream && !startHost(uri, file, id)) return run(session.leave(lost = true))
        player = WatchPlayer(context, WatchMedia.Local(uri), this, clock::monotonicNanos, file.listen != null)
    }

    /** Stream mode, as the host: serve [file] to the partner for session [id]. False when it cannot be opened. */
    private fun startHost(uri: Uri, file: WatchFile, id: WatchId): Boolean {
        val source = ContentStreamSource.open(context, uri) ?: return false
        val host = StreamHost(id, source, file.size, StreamHost.rateFor(file.size, file.durationMillis))
        synchronized(earlyRequests) {
            earlyRequests.forEach { (message, onEpoch) ->
                host.receive(message, onEpoch).forEach { streamOut.trySend(it to onEpoch) }
            }
            earlyRequests.clear()
            // Set under the same lock onStream checks it under, so no request lands between the replay and this
            // (protocol re-review M-A).
            streamHost = host
        }
        transport.setStreaming(true)
        hostPump = scope.launch(dispatchers.io) { serve(host) }
        return true
    }

    private fun stopStream() {
        hostPump?.cancel()
        hostPump = null
        streamHost?.close()
        streamHost = null
        streamClient?.close()
        streamClient = null
        transport.setStreaming(false)
    }

    /**
     * The host's sending loop (IO dispatcher): one chunk at a time, as the pacing allows; a busy channel is waited
     * out. A file that cannot be read any more ends the session as this phone's file lost.
     */
    private suspend fun serve(host: StreamHost) {
        while (streamHost === host && !host.lost) {
            val message = host.next(now())
            if (message != null) {
                // On the link the requests came on, which may be newer than this phone has noticed yet (review L6).
                sendStream(message, host.epoch)
            } else if (!host.lost) {
                when (val wait = host.waitNanos(now())) {
                    // Nothing asked: sleep until a request arrives (or a while, to notice the end).
                    null -> withTimeoutOrNull(IDLE_SERVE_MILLIS) { hostWake.receive() }
                    else -> delay((wait / NANOS_PER_MILLI).coerceIn(1, PACE_WAIT_MILLIS))
                }
            }
        }
        if (host.lost) withContext(dispatchers.main) { guarded { if (streamHost === host) run(session.leave(true)) } }
    }

    /** A stream message from the partner (IO dispatcher): to this phone's host or guest, whichever runs. */
    private suspend fun onStream(inbound: StreamInbound) {
        val decoded = StreamCodec.decode(inbound.plaintext)
        inbound.plaintext.fill(0) // Decoded into its own copy (review L1).
        // A request before this phone's host started is kept for it; a guest hands requests to its client, which
        // calls them broken (re-review L-C).
        val early = streamClient == null && decoded is Outcome.Success && decoded.value is StreamMessage.Request
        val host = synchronized(earlyRequests) {
            val current = streamHost
            if (current == null && early) {
                if (earlyRequests.size >= StreamHost.MAX_QUEUED) earlyRequests.removeFirst()
                earlyRequests.addLast(decoded.value to inbound.epoch)
                return
            }
            current
        }
        host?.let { serving ->
            when (decoded) {
                is Outcome.Success -> serving.receive(decoded.value, inbound.epoch).forEach {
                    streamOut.trySend(it to inbound.epoch)
                }
                is Outcome.Failure -> withContext(dispatchers.main) { guarded { run(session.fail()) } }
            }
            hostWake.trySend(Unit)
            return
        }
        val message = when (decoded) {
            is Outcome.Success -> decoded.value
            // Authenticated yet malformed: a broken or hostile sender. The watch session ends here (a link's own).
            is Outcome.Failure -> {
                if (inbound.epoch != epoch) return
                return withContext(dispatchers.main) { guarded { run(session.fail()) } }
            }
        }
        val client = streamClient
        if (inbound.epoch != epoch || client == null) {
            (message as? StreamMessage.Data)?.bytes?.fill(0) // Dropped, and not left behind (security re-review L3).
            return
        }
        when (client.receive(message)) {
            StreamVerdict.Fine -> Unit
            // The host's file is gone: the session ends here with that reason (review L4), not after its End.
            StreamVerdict.HostLost -> withContext(dispatchers.main) {
                guarded { if (streamClient === client) run(session.partnerLost()) }
            }
            StreamVerdict.Broken -> withContext(dispatchers.main) {
                guarded { if (streamClient === client) run(session.fail()) }
            }
        }
    }

    /** Runs one stream step; a failure inside it ends the watch session on the main thread (review L8). */
    @Suppress("TooGenericExceptionCaught")
    private suspend inline fun streamGuarded(block: () -> Unit) {
        try {
            block()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            withContext(dispatchers.main) { guarded { run(session.fail()) } }
        }
    }

    /**
     * Sends [message] on link [target]'s stream channel, waiting out a busy channel with a growing pause (review L7);
     * dropped when that link is gone. The film's bytes are zeroed once sent.
     */
    private suspend fun sendStream(message: StreamMessage, target: Int) {
        val bytes = (StreamCodec.encode(message) as? Outcome.Success)?.value ?: return
        var pause = STREAM_BUSY_RETRY_MILLIS
        try {
            while (true) {
                when (transport.sendStream(target, bytes)) {
                    ChatSend.Sent, ChatSend.Closed -> return
                    ChatSend.Busy -> delay(pause)
                }
                pause = (pause * 2).coerceAtMost(MAX_BUSY_RETRY_MILLIS)
            }
        } finally {
            bytes.fill(0)
            (message as? StreamMessage.Data)?.bytes?.fill(0)
        }
    }

    /**
     * Whatever started it (a partner's Play, the countdown, a stall's resume), nothing plays while Nook is not in
     * front: this phone pauses both (security review M5). Called after every batch of effects.
     */
    private fun holdWhileUnseen() {
        if (visibleNow()) return
        if (startedOrPlaying()) session.pause(snapshot(), now()).forEach(::apply)
        // The player itself, whatever the session believes: it stops now, not at the Pause's instant.
        if (player?.playing == true) player?.hold()
    }

    private fun close() {
        keeper.closing(filmPosition())
        subtitles.clear()
        player?.release()
        stopStream()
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
            // Bit-34 types go only to a partner that announced them on this very link, checked before every send
            // (ADR-118 item 6): a playlist that outlived a reconnect never sends a type 12 or 13 to an older phone.
            val features = transport.partnerFeatures.value?.takeIf { it.epoch == target }?.features
            if (!TogetherGate.mayGo(message, features)) return
            when (transport.sendWatch(target, bytes)) {
                ChatSend.Sent, ChatSend.Closed -> return
                ChatSend.Busy -> delay(BUSY_RETRY_MILLIS)
            }
        }
    }

    /** Where this phone's player is in the session's film, for remembering it (ADR-105); null without one. */
    private fun filmPosition(): FilmPosition? {
        val file = session.file ?: return null
        val open = player ?: return null
        val duration = open.durationMillis.takeIf { it > 0 } ?: file.durationMillis
        return FilmPosition(FilmIdentity(file.size, file.fingerprint), open.positionMillis, duration)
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
            canStream = streamUsable(),
            streamed = file?.stream == true,
            tooSlow = streamClient?.tooSlow == true,
            resumeOffer = pendingStart?.offerMillis?.takeIf { !session.active },
            canListen = epoch != null && partnerTogether,
            // By the session's file: a film offered during a playlist is a film, full screen (security review M).
            listening = file?.listen != null || (file == null && listen.driver.active),
            listenLeading = listen.driver.leading,
            listenRunning = listen.driver.active,
            track = listen.driver.position(file),
        )
        snapshotState.value = listen.snapshot(player?.playing == true, own ?: 0, state.value.durationMillis)
    }

    /** What Listen together borrows from this coordinator (ADR-118). Main thread. */
    private inner class Host : ListenHost {
        override val session: WatchSession get() = this@WatchCoordinator.session

        override fun run(effects: List<WatchEffect>) = this@WatchCoordinator.run(effects)

        override fun adopt(file: PickedFile) = this@WatchCoordinator.adopt(file)

        override fun acceptStream() = this@WatchCoordinator.acceptStream()

        override fun send(message: WatchMessage) {
            outbox.trySend(message)
        }

        override fun streamUsable(): Boolean = this@WatchCoordinator.streamUsable()

        override fun positionMillis(): Long = snapshot().positionMillis

        override fun now(): Long = this@WatchCoordinator.now()

        override fun publish() = this@WatchCoordinator.publish()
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
        const val STREAM_OUTBOX_CAPACITY = 64
        const val STREAM_BUSY_RETRY_MILLIS = 5L
        const val MAX_BUSY_RETRY_MILLIS = 80L
        const val IDLE_SERVE_MILLIS = 1_000L
        const val PACE_WAIT_MILLIS = 50L
    }
}

/** The parts of looking and listening together the coordinator holds (ADR-118); one injection, two singletons. */
class TogetherParts @Inject constructor(val look: LookTogether, val presence: ListenPresence)

/** A picked film waiting for the person's answer to the resume offer (ADR-105). Never logged: it names a file. */
private class PendingStart(val file: PickedFile, val stream: Boolean, val offerMillis: Long) {
    override fun toString(): String = "PendingStart(redacted)"
}

/** Whether the waiting phase is about this phone's own stall. */
internal val WatchPhase.waitingForMe: Boolean get() = this == WatchPhase.Waiting(WatchWait.MyBuffering)

/** The end reasons the person needs explained. */
internal val WatchPhase.endReason: WatchEnd? get() = (this as? WatchPhase.Ended)?.why
