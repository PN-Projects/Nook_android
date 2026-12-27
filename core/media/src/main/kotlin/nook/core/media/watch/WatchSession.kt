package nook.core.media.watch

import nook.core.protocol.watch.DeclineReason
import nook.core.protocol.watch.EndReason
import nook.core.protocol.watch.ListenTrack
import nook.core.protocol.watch.TogetherMessage
import nook.core.protocol.watch.WatchAction
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage

/**
 * A file one phone picked: what the partner's copy must match (PROTOCOL.md section 8.1). With [stream] (Stream mode,
 * ADR-076) only the proposer has it, and the partner plays it over the stream channel. With [listen] (ADR-118) it is
 * one track of a shared playlist: the session is a Listen together session, played the same way.
 */
class WatchFile(
    val name: String,
    val size: Long,
    fingerprint: ByteArray,
    val durationMillis: Long,
    val stream: Boolean = false,
    val listen: ListenTrack? = null,
) {
    val fingerprint: ByteArray = fingerprint.copyOf()

    fun matches(size: Long, fingerprint: ByteArray): Boolean =
        size == this.size && fingerprint.contentEquals(this.fingerprint)

    override fun toString(): String = "WatchFile(size=$size, stream=$stream, listen=${listen != null}, name=redacted)"

    /** The invitation that offers this file as session [id]. */
    fun proposal(id: WatchId): WatchMessage.Propose =
        WatchMessage.Propose(id, size, fingerprint, durationMillis, name, stream, listen)

    companion object {
        /** The file the partner's invitation [message] offers. */
        fun offeredBy(message: WatchMessage.Propose): WatchFile = WatchFile(
            message.name,
            message.size,
            message.fingerprint,
            message.durationMillis,
            message.stream,
            message.listen,
        )
    }
}

/** The proposer leads the shared timeline; the other phone follows it and corrects its own drift (ADR-075). */
enum class WatchRole { Leader, Follower }

/** Why a session ended, as the person sees it. */
enum class WatchEnd {
    Left,
    PartnerLeft,
    Finished,
    FileLost,
    PartnerFileLost,
    Declined,
    DifferentFile,
    Busy,
    NoAnswer,
    ConnectionLost,
    Broken,
}

/** Why playback waits. */
enum class WatchWait { MyBuffering, PartnerBuffering, Connection }

sealed interface WatchPhase {
    data object Idle : WatchPhase

    /** This phone proposed [file]; the partner has not answered. */
    data class Inviting(val file: WatchFile) : WatchPhase

    /** The partner proposed [file]; this phone has not picked its copy. */
    data class Invited(val file: WatchFile) : WatchPhase

    /** Both agreed; the players prepare and buffer. */
    data object Preparing : WatchPhase

    /** Playback starts at [atNanos] on this phone's clock. */
    data class Countdown(val atNanos: Long) : WatchPhase

    data object Playing : WatchPhase

    data object Paused : WatchPhase

    data class Waiting(val why: WatchWait) : WatchPhase

    data class Ended(val why: WatchEnd) : WatchPhase
}

/** What the session asks of the player and the transport. Instants are this phone's monotonic nanoseconds. */
sealed interface WatchEffect {
    data class Send(val message: WatchMessage) : WatchEffect

    /** Open [file] in the player, paused at the start. */
    data class Open(val file: WatchFile) : WatchEffect

    /**
     * Be at [positionMillis] at [atNanos], then [play] or stay paused, at [speedPermille]. An instant already past
     * means: start from where the media would be now.
     */
    data class Schedule(val play: Boolean, val positionMillis: Long, val atNanos: Long, val speedPermille: Int) :
        WatchEffect

    /** Drift correction: this many times the session's speed (1.0 when aligned). */
    data class Rate(val factor: Double) : WatchEffect

    data class Seek(val positionMillis: Long) : WatchEffect

    /** Pause where the player is, without a shared command (the link went away). */
    data object Hold : WatchEffect

    data object Close : WatchEffect
}

/** Where the local player is right now. */
/**
 * The local player as the session sees it. [buffering]: the player is loading or decoding toward [positionMillis] (a
 * seek still landing), so its position says nothing about drift yet (ADR-079).
 */
data class PlayerSnapshot(val positionMillis: Long, val playing: Boolean, val buffering: Boolean = false)

/**
 * One Watch Together session in Sync mode (ARCHITECTURE.md section 6, ADR-075), independent of the transport and the
 * player: inputs are local actions, partner messages and ticks; outputs are [WatchEffect]s. Deterministic given its
 * inputs (every instant is passed in), so it is tested without a clock, a player or a network.
 *
 * Ordering (section 6.3): every command carries (seq, issuer). Seq is a Lamport counter, so a command issued after
 * seeing another always sorts after it; equal seqs are broken by role, the leader's winning. Both phones apply only
 * commands that sort after the last one applied, so a race converges within one round trip. Heartbeats every
 * [HEARTBEAT_NANOS] repair a lost command and drive the follower's drift correction.
 */
@Suppress("TooManyFunctions")
class WatchSession(private val newId: () -> WatchId, private val newToken: () -> Long) {
    var phase: WatchPhase = WatchPhase.Idle
        private set
    var role: WatchRole = WatchRole.Leader
        private set
    var file: WatchFile? = null
        private set

    /** The partner's last reported position and whether it plays, mapped to our clock at [partnerAtNanos]. */
    var partnerPositionMillis: Long? = null
        private set
    var partnerPlaying: Boolean = false
        private set
    var partnerAtNanos: Long = 0
        private set

    /** The session speed, per mille (1000 = normal). */
    var speedPermille: Int = NORMAL_SPEED
        private set

    private var id: WatchId? = null
    private val clock = ClockSync()
    private val drift = DriftController()
    private var seq = 0L
    private var applied: Pair<Long, Int>? = null
    private var preparedAt: Long? = null
    private var localReady = false
    private var partnerReady = false
    private var appliedAtNanos = 0L
    private var stalledAt: Long? = null

    /** The order of the Pause this phone's own stall issued: recovery resumes only if nothing newer came since. */
    private var stallOrder: Pair<Long, Int>? = null
    private var readyPosition = 0L

    /** Where the leader's first Play starts the film (ADR-105); 0 unless a remembered position was chosen. */
    private var startAt = 0L
    private var nextReady = 0L
    private var lastHeard = 0L

    /** The session's path is degraded or reconnecting (ADR-081): the partner's silence means nothing meanwhile. */
    private var degraded = false

    /** After the path came back, silence ends the session no earlier than this (ADR-081). */
    private var graceUntil = 0L

    /** When the current connection began ([linkBack]); silence on it is bounded from here or the last message. */
    private var connectedAt = 0L
    private var preparingWhenLost = false

    /** Unseen until told otherwise (fails closed): the coordinator reports the process lifecycle. */
    private var visible = false
    private var nextHeartbeat = 0L
    private var nextClockPing = 0L
    private var pingsSent = 0

    /** Pings in flight: token and the local send instant, so a pong's echoed t0 is never trusted. */
    private val pings = ArrayDeque<Pair<Long, Long>>(MAX_PINGS)

    /** When the current waiting phase (inviting, invited, preparing, reconnecting) gives up. */
    private var deadline = Long.MAX_VALUE

    /**
     * Added to every instant this phone sends (security review L3): the partner learns clock differences, never this
     * phone's uptime. Fixed for a session, so offsets and round trips are unaffected.
     */
    private var wireShift = 0L

    val active: Boolean
        get() = phase !is WatchPhase.Idle && phase !is WatchPhase.Ended

    /** The current session's identifier, which binds its stream messages (ADR-076); null when there is none. */
    val sessionId: WatchId?
        get() = id

    /**
     * Whether the person chose to be in this session (they proposed it or accepted), so it may keep a quiet session
     * up as an open chat would (ADR-075 item 1). Never for an invitation alone: the partner must not be able to make
     * this phone show presence (security review H1).
     */
    val wantsSession: Boolean
        get() = active && phase !is WatchPhase.Invited

    // ---- Local actions --------------------------------------------------------------------------------------------

    /**
     * This phone proposes [file] to the partner and will lead. Refused while another session runs. [startAtMillis] is
     * where the film starts for both (a remembered position, ADR-105): it is not in the invitation, it is the
     * position of the first Play the leader issues once both phones are Ready, which every Command already carries.
     */
    fun propose(file: WatchFile, nowNanos: Long, startAtMillis: Long = 0): List<WatchEffect> {
        if (active) return emptyList()
        reset()
        val proposal = newId()
        id = proposal
        role = WatchRole.Leader
        this.file = file
        startAt = startAtMillis.coerceIn(0, maxPosition())
        phase = WatchPhase.Inviting(file)
        deadline = nowNanos + INVITE_TIMEOUT_NANOS
        return listOf(
            WatchEffect.Send(file.proposal(proposal)),
        )
    }

    /**
     * This phone picked its copy for the partner's invitation: accepted when it is the same file, else the session
     * ends as DifferentFile on both phones (the partner learns why).
     */
    fun accept(size: Long, fingerprint: ByteArray, nowNanos: Long): List<WatchEffect> {
        val invited = phase as? WatchPhase.Invited ?: return emptyList()
        val session = id ?: return emptyList()
        if (!invited.file.matches(size, fingerprint)) {
            phase = WatchPhase.Ended(WatchEnd.DifferentFile)
            return listOf(
                WatchEffect.Send(WatchMessage.Decline(session, DeclineReason.DifferentFile)),
                WatchEffect.Close
            )
        }
        phase = WatchPhase.Preparing
        deadline = nowNanos + PREPARE_TIMEOUT_NANOS
        lastHeard = nowNanos
        startClock(nowNanos)
        return listOf(WatchEffect.Send(WatchMessage.Accept(session)), WatchEffect.Open(invited.file))
    }

    fun decline(): List<WatchEffect> {
        if (phase !is WatchPhase.Invited) return emptyList()
        val session = id ?: return emptyList()
        reset()
        phase = WatchPhase.Idle
        return listOf(WatchEffect.Send(WatchMessage.Decline(session, DeclineReason.NotNow)))
    }

    /** The local player is prepared and buffered at [positionMillis]. */
    fun playerReady(positionMillis: Long, nowNanos: Long): List<WatchEffect> {
        val session = id ?: return emptyList()
        if (!active) return emptyList()
        val stalled = stalledAt
        val stallPause = stallOrder
        stalledAt = null
        stallOrder = null
        val untouched = stallPause != null && applied == stallPause
        if (stalled != null && untouched && visible) {
            // Recovered from this phone's own stall, and nobody did anything since: resume both after a short beat.
            return issue(WatchAction.Play, stalled, nowNanos + lead(nowNanos) + RESUME_BEAT_NANOS, nowNanos)
        }
        if (stalled != null && untouched) {
            // Recovered while Nook is not in front: both stay paused, and the partner stops waiting for this phone.
            val pause = issue(WatchAction.Pause, stalled, nowNanos, nowNanos)
            phase = WatchPhase.Paused
            return pause
        }
        if (phase == WatchPhase.Waiting(WatchWait.MyBuffering)) {
            // A newer command (a seek, a pause) replaced the stall's own: this phone is simply paused now.
            phase = WatchPhase.Paused
            return emptyList()
        }
        if (preparedAt != null) return emptyList()
        preparedAt = nowNanos
        readyPosition = positionMillis.coerceIn(0, WatchCodec.MAX_POSITION_MILLIS)
        return announceReady(session, nowNanos)
    }

    /**
     * Ready is announced once the player is prepared and the clocks are aligned, so a scheduled start is honoured on
     * both phones; without a clock sample after [READY_CLOCK_WAIT_NANOS] it goes ahead (commands then act on arrival).
     */
    private fun announceReady(session: WatchId, nowNanos: Long): List<WatchEffect> {
        val prepared = preparedAt ?: return emptyList()
        if (localReady) return emptyList()
        if (clock.best(nowNanos) == null && nowNanos - prepared < READY_CLOCK_WAIT_NANOS) return emptyList()
        localReady = true
        nextReady = nowNanos + READY_RESEND_NANOS
        return listOf(WatchEffect.Send(WatchMessage.Ready(session, readyPosition))) + maybeStart(nowNanos)
    }

    /** The local player stalled while playing: both pause until it recovers ([playerReady] again). */
    fun playerStalled(positionMillis: Long, nowNanos: Long): List<WatchEffect> {
        val session = id ?: return emptyList()
        if (phase != WatchPhase.Playing) return emptyList()
        val position = positionMillis.coerceIn(0, WatchCodec.MAX_POSITION_MILLIS)
        // Pause first, then Buffering: the partner pauses, then shows that it waits for this phone.
        val effects = issue(WatchAction.Pause, position, nowNanos, nowNanos).toMutableList()
        effects += WatchEffect.Send(WatchMessage.Buffering(session, position))
        stalledAt = position
        stallOrder = applied
        phase = WatchPhase.Waiting(WatchWait.MyBuffering)
        return effects
    }

    fun play(player: PlayerSnapshot, nowNanos: Long): List<WatchEffect> =
        if (controllable()) {
            issue(WatchAction.Play, player.positionMillis, nowNanos + lead(nowNanos), nowNanos)
        } else {
            emptyList()
        }

    fun pause(player: PlayerSnapshot, nowNanos: Long): List<WatchEffect> {
        if (!controllable()) return emptyList()
        val at = nowNanos + lead(nowNanos)
        return issue(WatchAction.Pause, projected(player, at - nowNanos), at, nowNanos)
    }

    fun seek(positionMillis: Long, nowNanos: Long): List<WatchEffect> {
        if (!controllable()) return emptyList()
        val target = positionMillis.coerceIn(0, maxPosition())
        return issue(WatchAction.Seek, target, nowNanos + lead(nowNanos), nowNanos)
    }

    fun speed(permille: Int, player: PlayerSnapshot, nowNanos: Long): List<WatchEffect> {
        if (!controllable()) return emptyList()
        val at = nowNanos + lead(nowNanos)
        val position = projected(player, at - nowNanos)
        speedPermille = permille.coerceIn(WatchCodec.MIN_SPEED, WatchCodec.MAX_SPEED)
        return issue(WatchAction.Speed, position, at, nowNanos)
    }

    /** Where the timeline will be [aheadNanos] from now: a command names the position at its own instant. */
    private fun projected(player: PlayerSnapshot, aheadNanos: Long): Long {
        if (!player.playing) return player.positionMillis
        return (player.positionMillis + aheadNanos / NANOS_PER_MILLI * speedPermille / NORMAL_SPEED)
            .coerceIn(0, maxPosition())
    }

    /** The person has seen how the session ended: back to Idle. */
    fun dismiss() {
        if (phase !is WatchPhase.Ended) return
        reset()
        phase = WatchPhase.Idle
    }

    /** The media ended on this phone. */
    fun finished(): List<WatchEffect> = end(EndReason.Finished, WatchEnd.Finished)

    /**
     * Something on this phone went wrong mid-session (a malformed partner message, a player that threw). An
     * invitation only lapses: nothing a partner sends may put this phone in a full-screen state unasked.
     */
    fun fail(): List<WatchEffect> =
        if (phase is WatchPhase.Invited) outOfTurn() else end(EndReason.Left, WatchEnd.Broken)

    /** Stream mode, as the guest: the host said its file cannot be read any more (ADR-076). */
    fun partnerLost(): List<WatchEffect> = end(EndReason.Left, WatchEnd.PartnerFileLost)

    /**
     * Whether Nook's screen can be seen. Unseen, this phone never starts playback by itself (the countdown, a stall's
     * resume); the coordinator pauses anything that starts anyway. Seen again, a start that was waiting goes ahead.
     */
    fun setVisible(visible: Boolean, nowNanos: Long): List<WatchEffect> {
        this.visible = visible
        return if (visible && phase == WatchPhase.Preparing) maybeStart(nowNanos) else emptyList()
    }

    /** The person left, or the file can no longer be read ([lost]). */
    fun leave(lost: Boolean = false): List<WatchEffect> =
        if (lost) end(EndReason.FileLost, WatchEnd.FileLost) else end(EndReason.Left, WatchEnd.Left)

    /** The session's connection went away: pause and wait; the session itself survives a reconnect. */
    fun linkLost(nowNanos: Long): List<WatchEffect> {
        // An invitation needs the link to be answered: without it, it lapses (and frees a kept quiet session).
        if (phase is WatchPhase.Invited) {
            phase = WatchPhase.Idle
            return emptyList()
        }
        if (phase is WatchPhase.Inviting) {
            phase = WatchPhase.Ended(WatchEnd.ConnectionLost)
            return listOf(WatchEffect.Close)
        }
        if (!active || phase == WatchPhase.Waiting(WatchWait.Connection)) return emptyList()
        val wasPlaying = phase == WatchPhase.Playing || phase is WatchPhase.Countdown
        preparingWhenLost = phase == WatchPhase.Preparing
        stalledAt = null
        stallOrder = null
        phase = WatchPhase.Waiting(WatchWait.Connection)
        deadline = nowNanos + RECONNECT_TIMEOUT_NANOS
        clock.clear()
        drift.reset()
        return if (wasPlaying) listOf(WatchEffect.Hold) else emptyList()
    }

    /**
     * The session's path went degraded (ICE lost its checks and restarts) or came back, the session itself unchanged
     * (ADR-081). Meanwhile each phone plays on its own clock and silence does not end the film. It still sends its
     * heartbeat, every [DEGRADED_HEARTBEAT_NANOS], because the partner may already see the path as healthy and would
     * otherwise end the session on silence (protocol re-review 1); clock pings and Ready resends wait. Once the path
     * is back, the partner gets a fresh silence grace, the clock is measured again and drift correction starts
     * afresh. Silence on one connection ends the session after [MAX_SILENCE_NANOS] whatever the path does, and after
     * [ABSOLUTE_SILENCE_NANOS] across new connections, so outages one after another cannot keep a silent session alive
     * (security review M1, re-review N1). A restart that fails ends the link, and [linkLost] takes over.
     */
    fun linkDegraded(isDegraded: Boolean, nowNanos: Long) {
        if (degraded && !isDegraded) {
            graceUntil = nowNanos + SILENCE_NANOS
            restartPings(nowNanos)
            nextHeartbeat = nowNanos
            drift.reset()
        }
        degraded = isDegraded
    }

    /** A new connection: realign clocks; the leader tells where it is. Playback resumes by a person's Play. */
    fun linkBack(player: PlayerSnapshot, nowNanos: Long): List<WatchEffect> {
        if (phase != WatchPhase.Waiting(WatchWait.Connection)) return emptyList()
        deadline = Long.MAX_VALUE
        // Not a message from the partner: a grace, but the absolute silence bound still counts from the last one.
        connectedAt = nowNanos
        graceUntil = nowNanos + SILENCE_NANOS
        startClock(nowNanos)
        if (preparingWhenLost) {
            // Lost before the start: prepare again, both announce Ready again, the leader counts down again.
            preparingWhenLost = false
            phase = WatchPhase.Preparing
            deadline = nowNanos + PREPARE_TIMEOUT_NANOS
            localReady = false
            partnerReady = false
            return emptyList()
        }
        phase = WatchPhase.Paused
        return if (role == WatchRole.Leader) listOf(heartbeat(player, nowNanos)) else emptyList()
    }

    // ---- Ticks ----------------------------------------------------------------------------------------------------

    /** Called a few times a second: countdown, heartbeats and clock pings. */
    fun tick(player: PlayerSnapshot, nowNanos: Long): List<WatchEffect> {
        if (nowNanos >= deadline) expire()?.let { return it }
        val countdown = phase as? WatchPhase.Countdown
        if (countdown != null && nowNanos >= countdown.atNanos) phase = WatchPhase.Playing
        val session = id
        // Before any early return: no loop of reconnects, or of preparing again after them, outlives it (re-review P1).
        if (abandoned(nowNanos)) return end(EndReason.Left, WatchEnd.ConnectionLost)
        val connected = phase != WatchPhase.Waiting(WatchWait.Connection)
        if (!running() || session == null || !connected) return emptyList()
        // The partner speaks at least every heartbeat while connected: silence means it is gone. Preparing has its
        // own deadline (a large file may take a while to open).
        if (phase == WatchPhase.Preparing) {
            return if (degraded) emptyList() else preparingTick(session, nowNanos) + pingIfDue(nowNanos)
        }
        if (silent(nowNanos)) return end(EndReason.Left, WatchEnd.ConnectionLost)
        // Not between a command and its instant: the player still shows the old position (protocol review H3).
        val heartbeatDue = nowNanos >= appliedAtNanos && nowNanos >= nextHeartbeat
        val beat = if (heartbeatDue) {
            nextHeartbeat = nowNanos + if (degraded) DEGRADED_HEARTBEAT_NANOS else HEARTBEAT_NANOS
            listOf(heartbeat(player, nowNanos))
        } else {
            emptyList()
        }
        // Clock pings wait for a healthy path: their round trips would measure the restart.
        return if (degraded) beat else beat + pingIfDue(nowNanos)
    }

    /** Silent past [ABSOLUTE_SILENCE_NANOS], in any phase of a running session. */
    private fun abandoned(nowNanos: Long): Boolean =
        running() && id != null && nowNanos - lastHeard > ABSOLUTE_SILENCE_NANOS

    /** The partner is gone: the silence rules of [linkDegraded]. */
    private fun silent(nowNanos: Long): Boolean {
        val silence = nowNanos - lastHeard
        if (nowNanos - maxOf(lastHeard, connectedAt) > MAX_SILENCE_NANOS) return true
        return !degraded && silence > SILENCE_NANOS && nowNanos > graceUntil
    }

    /** Ready once the player and the clock are, resent until the session starts (protocol review H1). */
    private fun preparingTick(session: WatchId, nowNanos: Long): List<WatchEffect> {
        val announced = announceReady(session, nowNanos)
        if (announced.isNotEmpty() || !localReady || nowNanos < nextReady) return announced
        nextReady = nowNanos + READY_RESEND_NANOS
        return listOf(WatchEffect.Send(WatchMessage.Ready(session, readyPosition)))
    }

    private fun pingIfDue(nowNanos: Long): List<WatchEffect> {
        if (nowNanos < nextClockPing) return emptyList()
        pingsSent++
        nextClockPing = nowNanos + if (pingsSent < BURST) BURST_SPACING_NANOS else CLOCK_REFRESH_NANOS
        val token = newToken()
        if (pings.size == MAX_PINGS) pings.removeFirst()
        pings.addLast(token to nowNanos)
        return listOf(WatchEffect.Send(WatchMessage.ClockPing(token, wire(nowNanos))))
    }

    // ---- Partner messages -----------------------------------------------------------------------------------------

    /** A partner message, opened at [receivedAtNanos]; [player] is where the local player is now. */
    @Suppress("CyclomaticComplexMethod")
    fun receive(
        message: WatchMessage,
        receivedAtNanos: Long,
        player: PlayerSnapshot,
        nowNanos: Long
    ): List<WatchEffect> {
        val session = sessionOf(message)
        if (session != null && mine(session)) lastHeard = nowNanos
        if (session != null && !mine(session) && message.answersWithEnd()) {
            // The partner still runs a session this phone no longer has (an End lost while apart): tell it again.
            return listOf(WatchEffect.Send(WatchMessage.End(session, EndReason.Left)))
        }
        return dispatch(message, receivedAtNanos, player, nowNanos)
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun dispatch(
        message: WatchMessage,
        receivedAtNanos: Long,
        player: PlayerSnapshot,
        nowNanos: Long
    ): List<WatchEffect> =
        when (message) {
            is WatchMessage.Propose -> onPropose(message, nowNanos)
            is WatchMessage.Accept -> onAccept(message, nowNanos)
            is WatchMessage.Decline -> if (mine(message.id) && phase is WatchPhase.Inviting) {
                phase = WatchPhase.Ended(
                    when (message.reason) {
                        DeclineReason.DifferentFile -> WatchEnd.DifferentFile
                        DeclineReason.Busy -> WatchEnd.Busy
                        DeclineReason.NotNow -> WatchEnd.Declined
                    },
                )
                listOf(WatchEffect.Close)
            } else {
                emptyList()
            }
            is WatchMessage.Ready -> when {
                !mine(message.id) -> emptyList()
                !running() -> outOfTurn()
                // A resent Ready that crossed the start: already counted.
                phase != WatchPhase.Preparing -> emptyList()
                else -> {
                    partnerReady = true
                    maybeStart(nowNanos)
                }
            }
            is WatchMessage.Command -> when {
                !mine(message.id) -> emptyList()
                !running() -> outOfTurn()
                else -> onCommand(message, nowNanos)
            }
            is WatchMessage.State -> when {
                !mine(message.id) -> emptyList()
                !running() -> outOfTurn()
                else -> onState(message, player, nowNanos)
            }
            is WatchMessage.Buffering -> when {
                !mine(message.id) -> emptyList()
                !running() -> outOfTurn()
                else -> {
                    if (phase != WatchPhase.Preparing) phase = WatchPhase.Waiting(WatchWait.PartnerBuffering)
                    emptyList()
                }
            }
            // An invitation withdrawn before it was answered just goes away.
            is WatchMessage.End -> if (mine(message.id) && phase is WatchPhase.Invited) {
                phase = WatchPhase.Idle
                emptyList()
            } else if (mine(message.id) && active) {
                phase = WatchPhase.Ended(
                    when (message.reason) {
                        EndReason.Left -> WatchEnd.PartnerLeft
                        EndReason.Finished -> WatchEnd.Finished
                        EndReason.FileLost -> WatchEnd.PartnerFileLost
                    },
                )
                listOf(WatchEffect.Close)
            } else {
                emptyList()
            }
            // Answered only inside an accepted session: an idle phone tells nothing about its clock.
            is WatchMessage.ClockPing -> if (running()) {
                val pong = WatchMessage.ClockPong(message.token, message.t0, wire(receivedAtNanos), wire(nowNanos))
                listOf(WatchEffect.Send(pong))
            } else {
                emptyList()
            }
            is TogetherMessage -> emptyList() // Listen skips and photo viewing are the coordinator's (ADR-118).
            is WatchMessage.ClockPong -> {
                val ping = pings.firstOrNull { it.first == message.token }
                if (ping != null && message.t0 == wire(ping.second)) {
                    pings.remove(ping)
                    clock.add(ping.second, message.t1, message.t2, receivedAtNanos)
                }
                emptyList()
            }
        }

    private fun onPropose(message: WatchMessage.Propose, nowNanos: Long): List<WatchEffect> {
        val own = id
        val crossed = phase is WatchPhase.Inviting && own != null && compare(own, message.id) > 0
        if (active && !crossed) return listOf(WatchEffect.Send(WatchMessage.Decline(message.id, DeclineReason.Busy)))
        // Both proposed at once: the invitation with the smaller id stands on both phones; this one withdraws its own.
        val withdraw = if (own != null && crossed) {
            listOf(WatchEffect.Send(WatchMessage.End(own, EndReason.Left)))
        } else {
            emptyList()
        }
        reset()
        id = message.id
        role = WatchRole.Follower
        lastHeard = nowNanos
        val offered = WatchFile.offeredBy(message)
        file = offered
        phase = WatchPhase.Invited(offered)
        deadline = nowNanos + INVITE_TIMEOUT_NANOS
        return withdraw
    }

    private fun onAccept(message: WatchMessage.Accept, nowNanos: Long): List<WatchEffect> {
        val inviting = phase as? WatchPhase.Inviting ?: return emptyList()
        if (!mine(message.id)) return emptyList()
        phase = WatchPhase.Preparing
        deadline = nowNanos + PREPARE_TIMEOUT_NANOS
        lastHeard = nowNanos
        startClock(nowNanos)
        return listOf(WatchEffect.Open(inviting.file))
    }

    private fun onCommand(message: WatchMessage.Command, nowNanos: Long): List<WatchEffect> {
        if (message.seq > seq + MAX_SEQ_STEP) return outOfTurn()
        // Without a clock sample yet, the partner's instant is unknown: act on arrival.
        val mapped = clock.toLocal(message.atNanos, nowNanos) ?: nowNanos
        val sane = mapped in (nowNanos - LATE_LIMIT_NANOS)..(nowNanos + EARLY_LIMIT_NANOS)
        // An instant no honest command names (a clock that slept, or a hostile one; security review M4): never parked
        // on and never caught up to; act on arrival and measure the clocks again.
        val at = if (sane) mapped else nowNanos
        if (!sane) restartPings(nowNanos)
        seq = maxOf(seq, message.seq)
        val order = message.seq to rank(partnerRole())
        if (!after(order)) return emptyList()
        // Every command carries the session speed: a lost Speed command is repaired by the next one (review M1).
        speedPermille = message.speedPermille
        return apply(message.action, message.positionMillis, at, order, nowNanos)
    }

    private fun onState(message: WatchMessage.State, player: PlayerSnapshot, nowNanos: Long): List<WatchEffect> {
        if (message.seq > seq + MAX_SEQ_STEP) return outOfTurn()
        val at = clock.toLocal(message.atNanos, nowNanos) ?: nowNanos
        // Too far away in time to say anything about now, or sent before this phone's last command took effect (it
        // describes the past; protocol review H3).
        val current = at >= nowNanos - STALE_STATE_NANOS && at <= nowNanos + EARLY_LIMIT_NANOS && at >= appliedAtNanos
        if (!current) return emptyList()
        partnerPositionMillis = message.positionMillis
        partnerPlaying = message.playing
        partnerAtNanos = at
        // A follower stuck preparing because the leader's start never arrived is repaired like a missed command.
        val stranded = phase == WatchPhase.Preparing && localReady && role == WatchRole.Follower
        val lastSeq = applied?.first ?: -1
        // An older heartbeat crossed a newer command in flight: ignore it, the next one will agree.
        if (!settled() && !stranded || message.seq < lastSeq) return emptyList()
        val sinceMillis = (nowNanos - at) / NANOS_PER_MILLI
        val elapsed = if (message.playing) sinceMillis * message.speedPermille / NORMAL_SPEED else 0
        val expected = (message.positionMillis + elapsed.coerceAtLeast(0)).coerceIn(0, maxPosition())
        if (message.seq > lastSeq || disagrees(message, player, nowNanos) || stranded) {
            return adopt(message, expected, nowNanos)
        }
        return correct(message, player, expected, nowNanos)
    }

    /** The follower went its own way (play state or speed) for longer than a command takes to settle. */
    private fun disagrees(message: WatchMessage.State, player: PlayerSnapshot, nowNanos: Long): Boolean =
        role == WatchRole.Follower && nowNanos - appliedAtNanos > SETTLE_NANOS &&
            (message.playing != player.playing || message.speedPermille != speedPermille)

    /** A command never arrived here, or this player went its own way: adopt the partner's state as it is now. */
    private fun adopt(message: WatchMessage.State, expected: Long, nowNanos: Long): List<WatchEffect> {
        seq = maxOf(seq, message.seq)
        applied = message.seq to rank(partnerRole())
        appliedAtNanos = nowNanos
        speedPermille = message.speedPermille
        drift.reset()
        phase = if (message.playing) WatchPhase.Playing else WatchPhase.Paused
        return listOf(WatchEffect.Schedule(message.playing, expected, nowNanos, speedPermille), WatchEffect.Rate(1.0))
    }

    /** The follower's drift correction toward the leader's reported timeline. */
    private fun correct(
        message: WatchMessage.State,
        player: PlayerSnapshot,
        expected: Long,
        nowNanos: Long,
    ): List<WatchEffect> {
        if (role != WatchRole.Follower || !message.playing || phase != WatchPhase.Playing) return emptyList()
        // A seek still landing: correcting now would seek again on top of it (ADR-079).
        if (player.buffering) return emptyList()
        return when (val decision = drift.decide(player.positionMillis, expected, nowNanos)) {
            DriftController.Decision.Hold -> listOf(WatchEffect.Rate(1.0))
            is DriftController.Decision.Nudge -> listOf(WatchEffect.Rate(decision.factor))
            is DriftController.Decision.Seek -> {
                // The learned lead never carries a seek past the leader into the film's last seconds: landing at the
                // end would finish this phone's film before the leader's.
                val target = decision.positionMillis.coerceAtMost(maxOf(expected, maxPosition() - END_GUARD_MILLIS))
                listOf(WatchEffect.Seek(target), WatchEffect.Rate(1.0))
            }
        }
    }

    // ---- Internals ------------------------------------------------------------------------------------------------

    private fun issue(action: WatchAction, positionMillis: Long, atNanos: Long, nowNanos: Long): List<WatchEffect> {
        val session = id ?: return emptyList()
        seq = (seq + 1).coerceAtMost(WatchCodec.MAX_SEQ)
        val position = positionMillis.coerceIn(0, WatchCodec.MAX_POSITION_MILLIS)
        val order = seq to rank(role)
        val command = WatchMessage.Command(session, seq, action, position, wire(atNanos), speedPermille)
        val send = WatchEffect.Send(command)
        return listOf(send) + apply(action, position, atNanos, order, nowNanos)
    }

    private fun apply(
        action: WatchAction,
        positionMillis: Long,
        atNanos: Long,
        order: Pair<Long, Int>,
        nowNanos: Long,
    ): List<WatchEffect> {
        applied = order
        appliedAtNanos = maxOf(atNanos, nowNanos)
        drift.reset()
        // Anything newer than the stall's own Pause replaces the stall's resume (protocol review H4).
        if (stallOrder != null && order != stallOrder) {
            stalledAt = null
            stallOrder = null
        }
        val playing = when (action) {
            WatchAction.Play -> true
            WatchAction.Pause -> false
            WatchAction.Seek, WatchAction.Speed -> phase == WatchPhase.Playing || phase is WatchPhase.Countdown
        }
        if (stalledAt == null || action == WatchAction.Play) {
            phase = when {
                // Still waiting for this phone's own player or the link; waiting for the partner ends with the
                // partner's own command.
                !playing -> if (phase is WatchPhase.Waiting && !waitingForPartner()) phase else WatchPhase.Paused
                atNanos - nowNanos > COUNTDOWN_MIN_NANOS -> WatchPhase.Countdown(atNanos)
                else -> WatchPhase.Playing
            }
        }
        return listOf(WatchEffect.Schedule(playing, positionMillis, atNanos, speedPermille), WatchEffect.Rate(1.0))
    }

    private fun maybeStart(nowNanos: Long): List<WatchEffect> {
        val bothReady = localReady && partnerReady && visible
        if (role != WatchRole.Leader || phase != WatchPhase.Preparing || !bothReady) return emptyList()
        return issue(WatchAction.Play, startAt, nowNanos + COUNTDOWN_NANOS, nowNanos)
    }

    private fun end(reason: EndReason, shown: WatchEnd): List<WatchEffect> {
        val session = id
        if (!active || session == null) return emptyList()
        val invitedOnly = phase is WatchPhase.Invited
        phase = WatchPhase.Ended(shown)
        val effects = mutableListOf<WatchEffect>()
        effects += if (invitedOnly) {
            WatchEffect.Send(WatchMessage.Decline(session, DeclineReason.NotNow))
        } else {
            WatchEffect.Send(WatchMessage.End(session, reason))
        }
        effects += WatchEffect.Close
        return effects
    }

    private fun heartbeat(player: PlayerSnapshot, nowNanos: Long): WatchEffect {
        val session = requireNotNull(id) { "Invariant: a running session has an id" }
        val position = player.positionMillis.coerceIn(0, WatchCodec.MAX_POSITION_MILLIS)
        val last = applied?.first ?: 0
        val state = WatchMessage.State(session, last, player.playing, position, wire(nowNanos), speedPermille)
        return WatchEffect.Send(state)
    }

    private fun startClock(nowNanos: Long) {
        clock.clear()
        pings.clear()
        pingsSent = 0
        nextClockPing = nowNanos
        nextHeartbeat = nowNanos + HEARTBEAT_NANOS
    }

    /** How far ahead a command is scheduled: one way plus a margin, so it arrives before its instant. */
    private fun lead(nowNanos: Long): Long {
        val roundTrip = clock.best(nowNanos)?.roundTripNanos ?: return DEFAULT_LEAD_NANOS
        return (roundTrip / 2 + LEAD_MARGIN_NANOS).coerceIn(MIN_LEAD_NANOS, MAX_LEAD_NANOS)
    }

    private fun controllable(): Boolean = phase == WatchPhase.Playing || phase == WatchPhase.Paused ||
        phase is WatchPhase.Countdown || phase == WatchPhase.Waiting(WatchWait.PartnerBuffering)

    /** Both phones play or pause together, nobody waits: the only time heartbeats repair or correct drift. */
    private fun settled(): Boolean = phase == WatchPhase.Playing || phase == WatchPhase.Paused

    private fun running(): Boolean = active && phase !is WatchPhase.Inviting && phase !is WatchPhase.Invited

    private fun mine(other: WatchId): Boolean = id == other

    private fun wire(localNanos: Long): Long = localNanos + wireShift

    private fun waitingForPartner(): Boolean = phase == WatchPhase.Waiting(WatchWait.PartnerBuffering)

    private fun restartPings(nowNanos: Long) {
        pingsSent = 0
        nextClockPing = nowNanos
    }

    /**
     * A partner message the session's phase cannot have produced from an honest phone (security review M1): an
     * invitation lapses quietly; a running session ends as broken. Never a jump into playback nobody accepted.
     */
    private fun outOfTurn(): List<WatchEffect> {
        if (phase is WatchPhase.Ended) {
            // This phone ended the session and the partner still runs it (its End was lost): say so again.
            return id?.let { listOf(WatchEffect.Send(WatchMessage.End(it, EndReason.Left))) }.orEmpty()
        }
        if (phase is WatchPhase.Invited) {
            val session = id
            phase = WatchPhase.Idle
            return session?.let { listOf(WatchEffect.Send(WatchMessage.Decline(it, DeclineReason.NotNow))) }.orEmpty()
        }
        return end(EndReason.Left, WatchEnd.Broken)
    }

    /** A waiting phase ran out of time; null when the deadline belongs to a phase already left. */
    private fun expire(): List<WatchEffect>? {
        deadline = Long.MAX_VALUE
        return when (phase) {
            is WatchPhase.Invited -> decline()
            is WatchPhase.Inviting -> end(EndReason.Left, WatchEnd.NoAnswer)
            WatchPhase.Preparing, WatchPhase.Waiting(
                WatchWait.Connection
            ) -> end(EndReason.Left, WatchEnd.ConnectionLost)
            else -> null
        }
    }

    private fun after(order: Pair<Long, Int>): Boolean {
        val last = applied ?: return true
        return order.first > last.first || (order.first == last.first && order.second > last.second)
    }

    private fun partnerRole() = if (role == WatchRole.Leader) WatchRole.Follower else WatchRole.Leader

    private fun rank(of: WatchRole): Int = if (of == WatchRole.Leader) 1 else 0

    private fun maxPosition(): Long {
        val duration = file?.durationMillis ?: 0
        return if (duration > 0) duration else WatchCodec.MAX_POSITION_MILLIS
    }

    private fun reset() {
        deadline = Long.MAX_VALUE
        wireShift = newToken() and WIRE_SHIFT_MASK
        id = null
        file = null
        seq = 0
        applied = null
        appliedAtNanos = 0
        preparedAt = null
        readyPosition = 0
        startAt = 0
        localReady = false
        partnerReady = false
        stalledAt = null
        stallOrder = null
        nextReady = 0
        preparingWhenLost = false
        speedPermille = NORMAL_SPEED
        graceUntil = 0L
        connectedAt = 0L
        partnerPositionMillis = null
        partnerPlaying = false
        clock.clear()
        drift.reset()
        pings.clear()
    }

    companion object {
        const val NORMAL_SPEED = 1_000
        const val HEARTBEAT_NANOS = 2_000_000_000L
        private const val END_GUARD_MILLIS = 5_000L
        const val COUNTDOWN_NANOS = 3_000_000_000L
        const val COUNTDOWN_MIN_NANOS = 1_000_000_000L
        const val RESUME_BEAT_NANOS = 1_000_000_000L
        const val DEFAULT_LEAD_NANOS = 300_000_000L
        const val MIN_LEAD_NANOS = 150_000_000L
        const val MAX_LEAD_NANOS = 800_000_000L
        const val LEAD_MARGIN_NANOS = 100_000_000L
        const val CLOCK_REFRESH_NANOS = 30_000_000_000L
        const val BURST = 5
        const val BURST_SPACING_NANOS = 400_000_000L
        const val MAX_PINGS = 8
        const val READY_CLOCK_WAIT_NANOS = 5_000_000_000L
        const val SETTLE_NANOS = 1_500_000_000L
        const val INVITE_TIMEOUT_NANOS = 120_000_000_000L
        const val PREPARE_TIMEOUT_NANOS = 60_000_000_000L
        const val RECONNECT_TIMEOUT_NANOS = 300_000_000_000L
        const val LATE_LIMIT_NANOS = 5_000_000_000L
        const val EARLY_LIMIT_NANOS = COUNTDOWN_NANOS + MAX_LEAD_NANOS + RESUME_BEAT_NANOS + 1_000_000_000L
        const val STALE_STATE_NANOS = 10_000_000_000L
        const val MAX_SEQ_STEP = 1_024L
        const val READY_RESEND_NANOS = 1_000_000_000L
        const val SILENCE_NANOS = 3 * HEARTBEAT_NANOS + 4_000_000_000L

        /**
         * Beyond one link outage's recovery budget in core:rtc (about 100 to 115 s with its default timeouts), with
         * margin, however the path behaves. A change to core:rtc's reconnect timeouts must keep it above them.
         */
        const val MAX_SILENCE_NANOS = 180_000_000_000L

        /** Across new connections too: a reconnect may take [RECONNECT_TIMEOUT_NANOS], then one connection's bound. */
        const val ABSOLUTE_SILENCE_NANOS = RECONNECT_TIMEOUT_NANOS + MAX_SILENCE_NANOS

        /** Heartbeats while the path is degraded: inside the partner's silence rule, at half the rate. */
        const val DEGRADED_HEARTBEAT_NANOS = 2 * HEARTBEAT_NANOS

        /** About 3 days: wide enough to hide uptime, narrow enough that no instant can overflow. */
        private const val WIRE_SHIFT_MASK = (1L shl 48) - 1

        private const val NANOS_PER_MILLI = 1_000_000L

        private fun sessionOf(message: WatchMessage): WatchId? = when (message) {
            is WatchMessage.Propose -> null
            is WatchMessage.Accept -> message.id
            is WatchMessage.Decline -> message.id
            is WatchMessage.Ready -> message.id
            is WatchMessage.Command -> message.id
            is WatchMessage.State -> message.id
            is WatchMessage.Buffering -> message.id
            is WatchMessage.End -> message.id
            is WatchMessage.ClockPing, is WatchMessage.ClockPong -> null
            is TogetherMessage -> null
        }

        /** Running-session traffic for a session this phone does not have; never End or Decline (no echo loops). */
        private fun WatchMessage.answersWithEnd(): Boolean =
            this is WatchMessage.Ready || this is WatchMessage.Command || this is WatchMessage.State ||
                this is WatchMessage.Buffering
    }
}

/** Unsigned byte order of two ids; decides which of two crossed invitations stands. */
private fun compare(a: WatchId, b: WatchId): Int {
    for (i in 0 until WatchId.SIZE) {
        val diff = (a.bytes[i].toInt() and BYTE_MASK) - (b.bytes[i].toInt() and BYTE_MASK)
        if (diff != 0) return diff
    }
    return 0
}

private const val BYTE_MASK = 0xFF
