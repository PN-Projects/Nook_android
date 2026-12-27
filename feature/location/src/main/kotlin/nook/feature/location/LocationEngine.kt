package nook.feature.location

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.location.BatterySource
import nook.core.location.CoarseLevel
import nook.core.location.CrossingHold
import nook.core.location.GeoPoint
import nook.core.location.GridKey
import nook.core.location.JitterFilter
import nook.core.location.LocationFix
import nook.core.location.LocationSource
import nook.core.location.PrecisionTransform
import nook.core.location.SamplingInput
import nook.core.location.SamplingPlan
import nook.core.location.SamplingPolicy
import nook.core.location.SamplingPrecision
import nook.core.location.SourceAccess
import nook.core.location.SourceEvent
import nook.core.location.StationaryTracker
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.RequestAnswer
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision
import nook.core.protocol.location.StopReason
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.ChatSend
import nook.core.rtc.LocationInbound
import nook.core.rtc.LocationTransport
import nook.core.storage.db.SystemLines
import nook.core.storage.location.LocationKeys
import kotlin.math.ceil

/**
 * Live location (LOCATION_SHARING.md, ADR-106): this phone's own share and the partner's, both directions on the
 * session's location channel. The most dangerous feature after intimate media (CLAUDE.md rule 15), so:
 *
 * - **Consent every time.** A share starts only from [startShare] (the person's own action, or accepting a request
 *   with [answer]); nothing here can start one from a message.
 * - **Visible.** Sampling runs only while the persistent notification is verified on screen ([SharerPresence.shown],
 *   re-checked every tick and before every send) and a session whose partner announced location exists: no position
 *   is read for nobody and none without the indicator. A share whose notification cannot be shown ends.
 * - **Final stops.** A stop removes the share's live mark from the [ShareLedger] (writable while Nook is locked)
 *   before anything else, so nothing resumes a share the person stopped; its Stop is owed until delivered, retried
 *   with bounded backoff and kept across a process death.
 * - **Time-boxed on both phones.** Both deadlines are checked against the boot clock on every tick, every fix and
 *   before every send, so a coroutine timer that paused in deep sleep never lets a share outlive its end. The own
 *   share ends at its boot-clock deadline (a wall-clock change cannot lengthen it within one boot), sends Stop, and its
 *   row goes; the partner's share is wiped at this phone's own deadline for it, whatever the partner's phone does.
 * - **Least precision.** Coordinates are transformed before they are encoded ([PrecisionTransform]): an Approximate or
 *   City update never holds the exact point (acceptance test 3).
 * - **Nothing on disk but the own share's identity and times.** The partner's points, trail and requests live in
 *   memory and are wiped at the end; no coordinate reaches a log, a line or a notification (acceptance test 7).
 *
 * Every state change runs under [lock]; sends happen outside it. Memory is bounded: one own share, one partner share
 * with a trail of [PartnerShareTracker.TRAIL_CAPACITY] points, the last [PartnerShareTracker.ENDED_CAPACITY] ended
 * ids, one request each way, and a ledger of at most [LedgerState.MAX_OWED] owed Stops and
 * [LedgerState.MAX_REFUSED] refused ids.
 */
@OptIn(ExperimentalCoroutinesApi::class)
// One state machine with distinct collaborators; splitting it would spread the lock across classes.
@Suppress("TooManyFunctions", "LargeClass", "LongParameterList")
class LocationEngine(
    private val transport: LocationTransport,
    private val source: LocationSource,
    private val battery: BatterySource,
    private val rows: LocationRows,
    /** The live mark, owed Stops and refused ids, kept outside the database (writable while Nook is locked). */
    private val ledger: ShareLedger,
    /** Why the previous process ended: a share the person force-stopped ends for good (re-review M-B). */
    private val exits: ProcessExits,
    private val lines: LocationLines,
    private val settings: LocationSettings,
    private val presence: SharerPresence,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val scope: CoroutineScope,
    private val logger: NookLogger,
    /** Storage is open (the encrypted database can be read). */
    private val unlocked: Flow<Boolean>,
    /** The partner is paired and verified; null while unknown (storage locked). */
    private val paired: Flow<Boolean?>,
) {
    private val lock = Mutex()
    private val stateFlow = MutableStateFlow(LocationState())
    private val tracker = PartnerShareTracker(clock.monotonicNanos())
    private val requestBucket = TokenBucket(REQUESTS_PER_SECOND, REQUEST_BURST, clock.monotonicNanos())

    private var own: OwnShare? = null

    /** The own share's boot-clock deadline; read without the lock by the fix callback, so volatile. */
    @Volatile
    private var ownDeadline = 0L
    private var nextSequence = 1L

    /** The own share's fresh random hold before a change of cell is shown (re-review M-C); null for Exact. */
    private var hold: CrossingHold? = null

    /** A share that was running when the process died: offered, never resumed by itself (re-review M-B). */
    private var interrupted: Interrupted? = null

    /** Own shares stopped in this process: never run again, whatever storage says (re-review M-A). Bounded. */
    private val stoppedIds = ArrayDeque<LocationId>()

    /** Owed Stops already taken by the channel in a session: sent once per session ([LedgerState.owed]). */
    private val sentOn = HashMap<LocationId, Int>()
    private var exitsChecked = false

    @Volatile
    private var lowBattery = false

    @Volatile
    private var locationOff = false
    private var expiry: Job? = null
    private var partnerExpiry: Job? = null
    private var partnerEnded: PartnerView.Ended? = null
    private var asking: Pair<LocationId, Long>? = null
    private var askAnswer: AskState? = null
    private var incoming: IncomingRequest? = null
    private var book = LedgerState()
    private var bookLoaded = false
    private var stopRetryAt = 0L
    private var stopBackoff = STOP_RETRY_MIN_MILLIS
    private var notice: LocationProblem? = null
    private var grid: GridSeed? = null
    private var pairedNow = false
    private var refusedEpoch: Int? = null
    private val ownActive = MutableStateFlow<LocationId?>(null)

    /** What every location screen shows. */
    val state: StateFlow<LocationState> = stateFlow.asStateFlow()

    /** The session epoch location can use now: connected, and the partner announced Caps bit 31 in it. */
    private val usableEpoch: StateFlow<Int?> = combine(
        transport.link,
        transport.partnerFeatures,
        transport.locationClosed,
    ) { link, features, closed ->
        link?.epoch?.takeIf {
            features?.epoch == it && ProtocolFeatures.has(features.features, ProtocolFeatures.LOCATION) && closed != it
        }
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, null)

    fun start() {
        scope.launch { transport.locationInbound.collect { accept(it) } }
        scope.launch { usableEpoch.collect { epoch -> onLink(epoch) } }
        scope.launch { unlocked.collect { open -> if (open) restore() } }
        scope.launch { paired.collect { onPaired(it) } }
        scope.launch {
            settings.pauseRequested.collect { pause ->
                if (pause) {
                    endOwn(StopReason.Unavailable)
                    endInterrupted(StopReason.Unavailable)
                }
            }
        }
        scope.launch {
            combine(ownActive, usableEpoch, presence.shown) { id, epoch, shown ->
                // Never for a share past its deadline, even before the tick ends it (re-review L-F).
                epoch.takeIf { id != null && shown && ownDeadline > now() }
            }
                .distinctUntilChanged()
                .collectLatest { epoch -> if (epoch != null) sampleWhile(epoch) }
        }
        scope.launch {
            lock.withLock { ensureBook() }
            retryOwedStops()
        }
        scope.launch {
            while (isActive) {
                delay(TICK_MILLIS)
                lock.withLock { lapseRequests() }
                // Every tick, against the boot clock: the deadlines (a delay that paused in deep sleep ends late, this
                // check does not), the indicator, and any Stop still owed.
                checkDeadlines()
                checkIndicator()
                retryOwedStops()
                publish()
            }
        }
    }

    // ---- Own share -------------------------------------------------------------------------------------------------

    /**
     * Starts a live share for [durationMillis] (clamped to this part's 1 minute to 24 hours) at [precision]. Refused
     * while paused, without permission, without a verified partner, when no notification can be shown, or when the
     * share cannot be recorded in both the database and the ledger (it must survive a process death, so it never runs
     * unrecorded). The caller is a visible screen, which also shows the persistent notification
     * ([SharerPresence.show]).
     */
    suspend fun startShare(durationMillis: Long, precision: SharePrecision): LocationProblem? {
        val problem = lock.withLock { begin(durationMillis, precision) }
        if (problem != null) {
            publish()
            return problem
        }
        // Refused by Android: the share is recorded and shown in Nook, but nothing is read until the notice shows.
        val shown = presence.show()
        lines.add(SystemLines.LOCATION_STARTED)
        logger.debug(TAG, STARTED)
        publish()
        return if (shown) null else LocationProblem.Service
    }

    private suspend fun begin(durationMillis: Long, precision: SharePrecision): LocationProblem? {
        val access = source.access()
        val problem = when {
            !pairedNow -> LocationProblem.NotPaired
            settings.pausedNow() -> LocationProblem.Paused
            own != null -> LocationProblem.AlreadySharing
            access == SourceAccess.Denied -> LocationProblem.NoPermission
            access == SourceAccess.Off -> LocationProblem.LocationOff
            // A share always shows its notification; one that cannot be shown never starts (rule 15).
            !presence.canShow() -> LocationProblem.Notifications
            // An interrupted share is resumed or stopped first.
            interrupted != null -> LocationProblem.AlreadySharing
            // The ledger must be readable: a share is never recorded over one this phone cannot read (re-review L-C).
            !ensureBook() -> LocationProblem.Busy
            ensureGrid() == null -> LocationProblem.StorageLocked
            else -> null
        }
        if (problem != null) return problem
        val now = clock.nowEpochMillis()
        val length = durationMillis.coerceIn(ShareLimits.MIN_SHARE_MILLIS, ShareLimits.MAX_SHARE_MILLIS)
        val share = OwnShare(
            id = newId(),
            precision = allowed(precision, access),
            startedAtMillis = now,
            endsAtMillis = now + length,
            sequenceReserved = ShareLimits.SEQUENCE_BLOCK,
        )
        if (rows.write(LocationKeys.OWN_SHARE, OwnShareCodec.encode(share)) !is Outcome.Success) {
            return LocationProblem.StorageLocked
        }
        val boot = clock.bootElapsedMillis()
        val live = LiveEntry(share.id, share.sequenceReserved, boot + length, boot)
        if (!record(book.copy(live = live))) {
            // Without its live mark the share could not survive a process death, so it does not start.
            book = book.copy(live = null)
            rows.delete(LocationKeys.OWN_SHARE)
            return LocationProblem.Busy
        }
        activate(share, boot + length, firstSequence = 1)
        return null
    }

    /** Adds [byMillis], never past 24 hours from the start (this part has no daily re-confirmation). */
    suspend fun extend(byMillis: Long): LocationProblem? {
        var expired = false
        val problem = lock.withLock {
            val share = own ?: return@withLock LocationProblem.NotConnected
            // An ended share is never brought back by extending it (security review M: deep sleep).
            if (ownDeadline <= now()) {
                expired = true
                return@withLock null
            }
            val end = minOf(share.endsAtMillis + byMillis, share.startedAtMillis + ShareLimits.MAX_SHARE_MILLIS)
            if (end <= share.endsAtMillis) return@withLock LocationProblem.Busy
            val updated = share.copy(endsAtMillis = end)
            if (rows.write(LocationKeys.OWN_SHARE, OwnShareCodec.encode(updated)) !is Outcome.Success) {
                return@withLock LocationProblem.StorageLocked
            }
            ownDeadline += end - share.endsAtMillis
            own = updated
            book.live?.takeIf { it.id == share.id }?.let { live ->
                // Best effort: if this is not kept, the ledger holds no live mark and the share does not resume.
                record(book.copy(live = live.copy(bootDeadline = ownDeadline, bootWritten = now())))
            }
            armExpiry()
            null
        }
        if (expired) {
            checkDeadlines()
            return null
        }
        publish()
        return problem
    }

    /** Changes the precision mid-share (LOCATION_SHARING.md section 2.2); the next update uses it. */
    suspend fun setPrecision(precision: SharePrecision): LocationProblem? {
        var expired = false
        val problem = lock.withLock {
            val share = own ?: return@withLock LocationProblem.NotConnected
            if (ownDeadline <= now()) {
                expired = true
                return@withLock null
            }
            val updated = share.copy(precision = allowed(precision, source.access()))
            if (rows.write(LocationKeys.OWN_SHARE, OwnShareCodec.encode(updated)) !is Outcome.Success) {
                return@withLock LocationProblem.StorageLocked
            }
            own = updated
            hold = holdFor(updated.precision)
            null
        }
        if (expired) {
            checkDeadlines()
            return null
        }
        publish()
        return problem
    }

    /** One tap, final: sampling stops at once, the partner is told, and the row goes. */
    suspend fun stop() = endOwn(StopReason.Stopped)

    /**
     * A single snapshot ("Here I am", LOCATION_SHARING.md section 2): waits up to [ONCE_FIX_TIMEOUT_MILLIS] for a fix
     * of [ONCE_GOOD_ACCURACY_METERS] or better (else the best one), then sends it once. Needs a connected partner.
     * It shows no notification: the Location screen in front is its indicator, and the caller cancels this when the
     * screen leaves the foreground, which stops the reading at once (re-review L-F).
     */
    suspend fun shareOnce(precision: SharePrecision): LocationProblem? {
        val access = source.access()
        val epoch = usableEpoch.value
        val problem = when {
            !pairedNow -> LocationProblem.NotPaired
            settings.pausedNow() -> LocationProblem.Paused
            // A snapshot is a share of its own: sent during a live share it would replace that share on the
            // partner's phone, so the live share's updates would then be refused there.
            own != null -> LocationProblem.AlreadySharing
            access == SourceAccess.Denied -> LocationProblem.NoPermission
            access == SourceAccess.Off -> LocationProblem.LocationOff
            epoch == null -> LocationProblem.NotConnected
            else -> null
        }
        if (problem != null || epoch == null) return problem
        val key = lock.withLock { ensureGrid() } ?: return LocationProblem.StorageLocked
        val fix = bestFix() ?: return LocationProblem.NoFix
        val shared = transform(fix, allowed(precision, access), key.key, hold = null)
        val update = LocationMessage.Update(
            share = newId(),
            sequence = 1,
            mode = ShareMode.Once,
            precision = allowed(precision, access),
            remainingMillis = ShareLimits.ONCE_VISIBLE_MILLIS,
            ageMillis = sentAge(fix, allowed(precision, access)),
            windowSeconds = LocationCodec.MAX_WINDOW_SECONDS,
            latitudeE7 = shared.point.latitudeE7,
            longitudeE7 = shared.point.longitudeE7,
            accuracyMeters = shared.accuracy,
            lowBattery = SamplingPolicy.isLow(battery.read()),
        )
        if (send(epoch, update) != ChatSend.Sent) return LocationProblem.Busy
        lines.add(SystemLines.LOCATION_SENT_ONCE)
        return null
    }

    private suspend fun bestFix(): LocationFix? {
        var best: LocationFix? = null
        withTimeoutOrNull(ONCE_FIX_TIMEOUT_MILLIS) {
            source.updates(SamplingPolicy.FAST_INTERVAL_MILLIS).first { event ->
                if (event is SourceEvent.Fix) {
                    val candidate = event.fix
                    if (best.let { it == null || candidate.accuracyMeters < it.accuracyMeters }) best = candidate
                }
                event is SourceEvent.Denied ||
                    (event is SourceEvent.Fix && event.fix.accuracyMeters <= ONCE_GOOD_ACCURACY_METERS)
            }
        }
        return best
    }

    /**
     * Ends the own share, final. Durable first: the ledger loses the live mark and owes the Stop before anything else,
     * so from here on no process death, unlock or restore brings the share back, even when storage is locked now (the
     * row is then deleted at the next unlock). [why] is shown in the app when the engine ended it by itself.
     */
    private suspend fun endOwn(reason: StopReason, why: LocationProblem? = null) {
        lock.withLock {
            val share = own ?: return@withLock null
            remember(share.id)
            own = null
            ownActive.value = null
            expiry?.cancel()
            hold = null
            lowBattery = false
            locationOff = false
            if (why != null) notice = why
            recordStop(book.copy(live = null).owing(LocationMessage.Stop(share.id, reason), until(share)))
            rows.delete(LocationKeys.OWN_SHARE)
            share
        } ?: return
        publish()
        lines.add(SystemLines.LOCATION_ENDED)
        logger.debug(TAG, ENDED)
        retryOwedStops(now = true)
    }

    private fun activate(share: OwnShare, deadline: Long, firstSequence: Long) {
        own = share
        ownDeadline = deadline
        nextSequence = firstSequence
        hold = holdFor(share.precision)
        notice = null
        interrupted = null
        ownActive.value = share.id
        armExpiry()
    }

    /** Wakes at the deadline while the phone is awake; [checkDeadlines] on every tick and fix covers deep sleep. */
    private fun armExpiry() {
        expiry?.cancel()
        val wait = (ownDeadline - clock.bootElapsedMillis()).coerceAtLeast(0L)
        expiry = scope.launch {
            delay(wait)
            // endOwn cancels [expiry], which is this job: the ending must still finish (lines, Stop to the partner).
            withContext(NonCancellable) { checkDeadlines() }
        }
    }

    /**
     * After a process death, a reboot or the next unlock. A share is never resumed by itself (security re-review M-B):
     * a row whose live mark agrees, still before its end, becomes an interrupted share that the person can resume with
     * a tap or stop ([resumeInterrupted], [stopInterrupted]); until then nothing is read or sent, and it ends at its
     * deadline. A row without a mark (stopped while storage was locked, or the mark could not be kept), or one this
     * process stopped, is deleted and its Stop owed. A share whose process the person force-stopped ends for good.
     */
    private suspend fun restore() {
        val ended = lock.withLock {
            ensureBook()
            ensureGrid()
            val read = rows.read(LocationKeys.OWN_SHARE) as? Outcome.Success ?: return@withLock false
            val text = read.value
            val stored = OwnShareCodec.decode(text)
            val current = own
            val live = book.live
            when {
                current != null -> {
                    // The running share is the truth; a row that does not match it is replaced.
                    if (stored?.id != current.id) rows.write(LocationKeys.OWN_SHARE, OwnShareCodec.encode(current))
                    false
                }
                interrupted != null -> false
                text == null -> {
                    if (bookLoaded && live != null) record(book.copy(live = null))
                    false
                }
                stored == null -> {
                    rows.delete(LocationKeys.OWN_SHARE)
                    false
                }
                // Unreadable ledger: decide nothing now; the next unlock reads it again (re-review L-C).
                !bookLoaded -> false
                live == null || live.id != stored.id || stored.id in stoppedIds -> {
                    // Stopped while storage was locked, or its mark could not be kept: never run again (fail closed).
                    rows.delete(LocationKeys.OWN_SHARE)
                    if (book.owed.none { it.stop.share == stored.id }) {
                        recordStop(book.owing(LocationMessage.Stop(stored.id, StopReason.Unavailable), until(stored)))
                    }
                    false
                }
                else -> interrupt(stored, live)
            }
        }
        if (ended) lines.add(SystemLines.LOCATION_ENDED)
        publish()
        retryOwedStops()
    }

    /**
     * [stored] was running when the process died: it ends when its time is over or the person force-stopped Nook, and
     * is otherwise held as interrupted until its deadline. True when it ended. The time left is the smallest of the
     * wall-clock remainder, the share's own length and, within the same boot, the ledger's boot-clock deadline, so
     * moving the wall clock back does not lengthen it (a reboot with the clock moved back can, up to the 24-hour cap).
     */
    private suspend fun interrupt(stored: OwnShare, live: LiveEntry): Boolean {
        val boot = clock.bootElapsedMillis()
        val wallLeft = stored.endsAtMillis - clock.nowEpochMillis()
        val bootLeft = if (boot >= live.bootWritten) live.bootDeadline - boot else Long.MAX_VALUE
        val left = minOf(wallLeft, bootLeft, stored.endsAtMillis - stored.startedAtMillis)
        if (left <= 0) {
            endUnrun(stored, StopReason.Expired)
            return true
        }
        val userStopped = !exitsChecked && exits.stoppedByUserSince(stored.startedAtMillis)
        exitsChecked = true
        if (userStopped) {
            endUnrun(stored, StopReason.Stopped)
            return true
        }
        interrupted = Interrupted(stored, live, boot + left)
        return false
    }

    /**
     * The person's tap on "Resume sharing" for an interrupted share: through the same checks and the same visible
     * indicator as a new share ([startShare]), above every sequence it may have used (acceptance test 2).
     */
    suspend fun resumeInterrupted(): LocationProblem? {
        val problem = lock.withLock {
            val held = interrupted ?: return@withLock LocationProblem.Busy
            val access = source.access()
            val refused = when {
                !pairedNow -> LocationProblem.NotPaired
                settings.pausedNow() -> LocationProblem.Paused
                own != null -> LocationProblem.AlreadySharing
                access == SourceAccess.Denied -> LocationProblem.NoPermission
                access == SourceAccess.Off -> LocationProblem.LocationOff
                !presence.canShow() -> LocationProblem.Notifications
                !ensureBook() -> LocationProblem.Busy
                ensureGrid() == null -> LocationProblem.StorageLocked
                else -> null
            }
            if (refused != null) return@withLock refused
            if (held.share.id in stoppedIds || held.deadline <= now()) return@withLock LocationProblem.Busy
            resume(held)
        }
        if (problem != null) {
            checkDeadlines()
            publish()
            return problem
        }
        val shown = presence.show()
        lines.add(SystemLines.LOCATION_STARTED)
        logger.debug(TAG, STARTED)
        publish()
        return if (shown) null else LocationProblem.Service
    }

    /** The person's "Stop" on an interrupted share: final, and its Stop is owed. */
    suspend fun stopInterrupted() = endInterrupted(StopReason.Stopped)

    private suspend fun endInterrupted(reason: StopReason) {
        lock.withLock {
            val held = interrupted ?: return@withLock null
            endUnrun(held.share, reason)
        } ?: return
        lines.add(SystemLines.LOCATION_ENDED)
        publish()
        retryOwedStops(now = true)
    }

    /** Runs [held] again; null when it does, or why not. Under [lock]. */
    private suspend fun resume(held: Interrupted): LocationProblem? {
        val boot = clock.bootElapsedMillis()
        val used = maxOf(held.share.sequenceReserved, held.live.reserved)
        val reserved = used + ShareLimits.SEQUENCE_BLOCK
        val share = held.share.copy(sequenceReserved = reserved)
        if (reserved > LocationCodec.MAX_SEQUENCE ||
            !record(book.copy(live = LiveEntry(share.id, reserved, held.deadline, boot)))
        ) {
            // Sequences above the used ones cannot be reserved: the share does not run unrecorded.
            return LocationProblem.Busy
        }
        rows.write(LocationKeys.OWN_SHARE, OwnShareCodec.encode(share))
        activate(share, held.deadline, firstSequence = used + 1)
        return null
    }

    /** Ends a share that is not running: its mark goes, its Stop is owed, its row is deleted. Under [lock]. */
    private suspend fun endUnrun(stored: OwnShare, reason: StopReason) {
        remember(stored.id)
        if (interrupted?.share?.id == stored.id) interrupted = null
        recordStop(book.copy(live = null).owing(LocationMessage.Stop(stored.id, reason), until(stored)))
        rows.delete(LocationKeys.OWN_SHARE)
    }

    /** An own share that was running when the process died, with its boot-clock [deadline]. */
    private class Interrupted(val share: OwnShare, val live: LiveEntry, val deadline: Long)

    /**
     * Ends whichever share passed its deadline, against the boot clock (which keeps counting in deep sleep, unlike a
     * coroutine delay). Called on every tick, on every fix, when a timer fires, and before extending or changing a
     * share.
     */
    private suspend fun checkDeadlines() {
        val now = now()
        var ownOver = false
        var heldOver = false
        val partnerOver = lock.withLock {
            ownOver = own != null && ownDeadline <= now
            interrupted?.takeIf { it.deadline <= now }?.let {
                // Never resumed: it ends at its deadline, and nothing was read or sent.
                endUnrun(it.share, StopReason.Expired)
                heldOver = true
            }
            tracker.expire(now).also { expired ->
                if (expired) {
                    partnerExpiry?.cancel()
                    partnerEnded = PartnerView.Ended(StopReason.Expired, byMe = false)
                }
            }
        }
        if (ownOver) endOwn(StopReason.Expired)
        if (heldOver) {
            lines.add(SystemLines.LOCATION_ENDED)
            publish()
        }
        if (partnerOver) {
            lines.add(SystemLines.LOCATION_PARTNER_ENDED)
            publish()
        }
    }

    /** Ends the own share when no notification can be shown for it (security review H2). */
    private suspend fun checkIndicator() {
        if (ownActive.value == null) return
        if (presence.verify() == IndicatorCheck.Blocked) endOwn(StopReason.Unavailable, LocationProblem.NoIndicator)
    }

    // ---- Sampling and sending --------------------------------------------------------------------------------------

    /**
     * Samples and sends while this session lasts and the share runs (cancelled when either changes). Two loops on the
     * engine's scope: the platform's events update the newest smoothed fix; the sender wakes for the first fix or at
     * the plan's interval and sends the newest fix not older than [LocationCodec.MAX_FIX_AGE_MILLIS]. The next send
     * always comes within the window the previous update announced. O(1) per fix.
     */
    private suspend fun sampleWhile(epoch: Int) = coroutineScope {
        if (ownDeadline <= now()) return@coroutineScope
        val filter = JitterFilter()
        val still = StationaryTracker()
        val interval = MutableStateFlow(SamplingPolicy.FAST_INTERVAL_MILLIS)
        val wake = Channel<Unit>(Channel.CONFLATED)
        var latest: LocationFix? = null
        var stationary = 0L
        launch {
            interval.flatMapLatest { source.updates(it) }.collect { event ->
                when (event) {
                    is SourceEvent.Fix -> {
                        // A fix wakes the phone even from deep sleep: the deadline is checked here too.
                        if (ownDeadline <= now()) scope.launch { checkDeadlines() }
                        val first = latest == null
                        latest = filter.accept(event.fix).also { stationary = still.update(it) }
                        locationOff = false
                        if (first) wake.trySend(Unit)
                    }
                    SourceEvent.Off -> locationOff = true
                    SourceEvent.On -> locationOff = false
                    SourceEvent.Denied -> scope.launch { endOwn(StopReason.Unavailable) }
                }
            }
        }
        var wait = SamplingPolicy.SLOW_INTERVAL_MILLIS
        while (isActive) {
            withTimeoutOrNull(wait) { wake.receive() }
            val fix = latest
            val plan = SamplingPolicy.plan(
                SamplingInput(fix?.speedMetersPerSecond, stationary, battery.read(), samplingPrecision()),
            )
            interval.value = plan.intervalMillis
            wait = plan.intervalMillis
            if (lowBattery != plan.lowBattery) {
                lowBattery = plan.lowBattery
                publish()
            }
            if (fix != null && sendable(fix)) sendFix(epoch, fix, plan)
        }
    }

    /**
     * Whether [fix] may go out now: location on, the fix fresh, and the indicator verified on screen before every
     * update, not only when the service started (security review H2).
     */
    private fun sendable(fix: LocationFix): Boolean =
        !locationOff && ageOf(fix) <= LocationCodec.MAX_FIX_AGE_MILLIS && presence.verify() == IndicatorCheck.Visible

    private suspend fun sendFix(epoch: Int, fix: LocationFix, plan: SamplingPlan) {
        val update = lock.withLock { buildUpdate(fix, plan) } ?: return
        send(epoch, update)
    }

    private suspend fun buildUpdate(fix: LocationFix, plan: SamplingPlan): LocationMessage.Update? {
        val share = own ?: return null
        val key = grid ?: return null
        // Checked before every send: nothing goes out after the end, whatever a timer did.
        val remaining = ownDeadline - clock.bootElapsedMillis()
        if (remaining <= 0) return null
        val sequence = nextSequence
        // A sequence is used only once it is recorded; if it cannot be, nothing more is sent (fail closed).
        if (sequence > share.sequenceReserved && !reserveMore(share)) return null
        nextSequence++
        val shared = transform(fix, share.precision, key.key, hold)
        return LocationMessage.Update(
            share = share.id,
            sequence = sequence,
            mode = ShareMode.Live,
            precision = share.precision,
            remainingMillis = remaining.coerceAtMost(LocationCodec.MAX_SHARE_MILLIS),
            ageMillis = sentAge(fix, share.precision),
            windowSeconds = ceil(plan.intervalMillis / MILLIS_PER_SECOND).toInt()
                .coerceIn(1, LocationCodec.MAX_WINDOW_SECONDS),
            latitudeE7 = shared.point.latitudeE7,
            longitudeE7 = shared.point.longitudeE7,
            accuracyMeters = shared.accuracy,
            lowBattery = plan.lowBattery,
        )
    }

    /**
     * One more block of sequences, recorded in the ledger (writable while Nook is locked) before any of them is used.
     * False when it cannot be recorded: the in-memory share is then left as it was (security review L1).
     */
    private suspend fun reserveMore(share: OwnShare): Boolean {
        val reserved = share.sequenceReserved + ShareLimits.SEQUENCE_BLOCK
        val live = book.live?.takeIf { it.id == share.id } ?: return false
        if (reserved > LocationCodec.MAX_SEQUENCE || !record(book.copy(live = live.copy(reserved = reserved)))) {
            return false
        }
        own = share.copy(sequenceReserved = reserved)
        return true
    }

    /**
     * The fix age sent: exact for Exact, 0 for Approximate and City, whose updates must not tell the partner when the
     * position was taken to the millisecond (security review M: precision).
     */
    private fun sentAge(fix: LocationFix, precision: SharePrecision): Long =
        if (precision == SharePrecision.Exact) ageOf(fix) else 0L

    /**
     * The point at [precision]: exact as smoothed, or the centre of its cell in the stateless partition, shown after
     * the share's fresh random [hold] when the cell changes (the exact value never leaves this function).
     */
    private fun transform(fix: LocationFix, precision: SharePrecision, key: GridKey, hold: CrossingHold?): Shared {
        val level = when (precision) {
            SharePrecision.Exact -> return Shared(fix.point, fix.accuracyMeters)
            SharePrecision.Approximate -> CoarseLevel.Approximate
            SharePrecision.City -> CoarseLevel.City
        }
        val snapped = PrecisionTransform.snap(fix.point, fix.accuracyMeters, level, key)
        val coarse = hold?.apply(snapped, fix.point, key) ?: snapped
        return Shared(coarse.point, coarse.accuracyMeters.coerceAtMost(LocationCodec.MAX_ACCURACY_METERS))
    }

    /** A fresh hold for a coarse share; none for Exact. */
    private fun holdFor(precision: SharePrecision): CrossingHold? =
        if (precision == SharePrecision.Exact) {
            null
        } else {
            CrossingHold(HOLD_WINDOWS) { bound -> random.nextLong(bound.toLong()).toInt() }
        }

    /** A point ready to encode; redacted. */
    private class Shared(val point: GeoPoint, val accuracy: Int) {
        override fun toString(): String = "Shared(redacted)"
    }

    private suspend fun send(epoch: Int, message: LocationMessage): ChatSend {
        val payload = (LocationCodec.encode(message) as? Outcome.Success)?.value ?: return ChatSend.Closed
        return try {
            transport.sendLocation(epoch, payload)
        } finally {
            payload.fill(0)
        }
    }

    private suspend fun onLink(epoch: Int?) {
        publish()
        if (epoch == null) return
        checkDeadlines()
        retryOwedStops(now = true)
    }

    /**
     * Sends every owed Stop once per session until its share's end (security review M3, re-review L-E): a Stop the
     * channel took stays owed, and goes again at the next session, so a partner that missed it still hears it. While
     * any due Stop is refused (Busy or Closed), the next attempt waits [stopBackoff], doubling from
     * [STOP_RETRY_MIN_MILLIS] to [STOP_RETRY_MAX_MILLIS]; a new session or a new stop tries at once ([now]). At most
     * [LedgerState.MAX_OWED] sends per attempt.
     */
    private suspend fun retryOwedStops(now: Boolean = false) {
        val epoch = usableEpoch.value ?: return
        val due = lock.withLock {
            ensureBook()
            if (now) {
                stopBackoff = STOP_RETRY_MIN_MILLIS
                stopRetryAt = 0L
            }
            val wall = clock.nowEpochMillis()
            if (book.owed.any { it.untilMillis <= wall }) recordStop(book.lapsed(wall))
            if (now() < stopRetryAt) emptyList() else book.owed.filter { sentOn[it.stop.share] != epoch }
        }
        if (due.isEmpty()) return
        val sent = due.filter { send(epoch, it.stop) == ChatSend.Sent }
        lock.withLock {
            sent.forEach { sentOn[it.stop.share] = epoch }
            if (sentOn.size > SENT_MEMORY) sentOn.keys.retainAll(book.owed.map { it.stop.share }.toSet())
            if (sent.size == due.size) {
                stopBackoff = STOP_RETRY_MIN_MILLIS
                stopRetryAt = 0L
            } else {
                stopRetryAt = now() + stopBackoff
                stopBackoff = (stopBackoff * 2).coerceAtMost(STOP_RETRY_MAX_MILLIS)
            }
        }
    }

    // ---- Partner ---------------------------------------------------------------------------------------------------

    /** One opened payload; zeroed once read, whatever became of it. */
    internal suspend fun accept(item: LocationInbound) {
        try {
            val epoch = usableEpoch.value
            if (epoch == null || item.epoch != epoch || refusedEpoch == epoch) return
            when (val decoded = LocationCodec.decode(item.payload)) {
                is Outcome.Failure -> refusedEpoch = epoch
                is Outcome.Success -> onMessage(epoch, decoded.value)
            }
        } finally {
            item.payload.fill(0)
        }
    }

    private suspend fun onMessage(epoch: Int, message: LocationMessage) {
        when (message) {
            is LocationMessage.Update -> onUpdate(message)
            is LocationMessage.Request -> onRequest(epoch, message)
            is LocationMessage.Answer -> lock.withLock {
                if (asking?.first == message.request) {
                    asking = null
                    askAnswer = if (message.answer == RequestAnswer.Declined) AskState.Declined else null
                }
            }
            is LocationMessage.Stop -> onStop(message)
        }
        publish()
    }

    private suspend fun onUpdate(update: LocationMessage.Update) {
        val started = lock.withLock {
            if (!pairedNow) return@withLock false
            // The refused ids must be known before the first update is taken, and are checked here too (re-review L-B).
            // While the ledger cannot be read, only the share already shown is taken: a share this person stopped
            // seeing must not come back just because its refusal is unknown for now (third review, Low 1).
            if (!ensureBook() && tracker.current?.id != update.share) return@withLock false
            if (update.share in book.refused) return@withLock false
            val verdict = tracker.onUpdate(update, clock.bootElapsedMillis(), clock.monotonicNanos())
            if (verdict !is Verdict.Accepted) return@withLock false
            partnerEnded = null
            askAnswer = null
            armPartnerExpiry()
            verdict.started
        }
        if (started) {
            lines.add(
                if (update.mode == ShareMode.Once) {
                    SystemLines.LOCATION_PARTNER_ONCE
                } else {
                    SystemLines.LOCATION_PARTNER_STARTED
                },
            )
        }
    }

    private suspend fun onRequest(epoch: Int, request: LocationMessage.Request) {
        val decline = lock.withLock {
            if (!pairedNow || !requestBucket.tryAcquire(clock.monotonicNanos())) return
            if (incoming?.id == request.request) return
            val decline = settings.declineRequests() || own != null
            if (!decline) {
                incoming = IncomingRequest(request.request, request.durationMillis, request.precision, now())
            }
            decline
        }
        lines.add(SystemLines.LOCATION_PARTNER_ASKED)
        if (decline) send(epoch, LocationMessage.Answer(request.request, RequestAnswer.Declined, LocationId.ZERO))
    }

    private suspend fun onStop(stop: LocationMessage.Stop) {
        val outcome = lock.withLock {
            ensureBook()
            when {
                tracker.current?.id == stop.share -> {
                    tracker.stop(stop.share)
                    partnerExpiry?.cancel()
                    partnerEnded = PartnerView.Ended(stop.reason, byMe = false)
                    StopOutcome.PartnerEnded
                }
                own?.id == stop.share -> StopOutcome.OwnEnds
                // The viewer asked to stop a share that is not running here (interrupted, or marked but not restored
                // because storage is locked): it ends without running again (re-review L-A).
                interrupted?.share?.id == stop.share || book.live?.id == stop.share -> {
                    remember(stop.share)
                    interrupted = null
                    recordStop(book.copy(live = null))
                    rows.delete(LocationKeys.OWN_SHARE)
                    StopOutcome.EndedHere
                }
                else -> {
                    tracker.stop(stop.share)
                    StopOutcome.Nothing
                }
            }
        }
        when (outcome) {
            StopOutcome.PartnerEnded -> lines.add(SystemLines.LOCATION_PARTNER_ENDED)
            // The viewer asked this phone to stop sharing: the share ends here, final.
            StopOutcome.OwnEnds -> endOwn(StopReason.Stopped)
            StopOutcome.EndedHere -> lines.add(SystemLines.LOCATION_ENDED)
            StopOutcome.Nothing -> Unit
        }
    }

    private enum class StopOutcome { PartnerEnded, OwnEnds, EndedHere, Nothing }

    private fun armPartnerExpiry() {
        partnerExpiry?.cancel()
        val share = tracker.current ?: return
        val wait = (share.endsAtMillis - clock.bootElapsedMillis()).coerceAtLeast(0L)
        partnerExpiry = scope.launch {
            delay(wait)
            withContext(NonCancellable) { checkDeadlines() }
        }
    }

    /**
     * "Stop seeing": this phone wipes its copy at once and asks the partner to stop. The Stop is owed until delivered
     * (kept across a process death and retried), and the share's id is kept as refused, so it is not shown again even
     * after a restart.
     */
    suspend fun stopViewing() {
        lock.withLock {
            val share = tracker.current ?: return
            ensureBook()
            tracker.stop(share.id)
            partnerExpiry?.cancel()
            partnerEnded = PartnerView.Ended(StopReason.Stopped, byMe = true)
            val until = until(clock.nowEpochMillis() + (share.endsAtMillis - now()).coerceAtLeast(0L))
            recordStop(book.owing(LocationMessage.Stop(share.id, StopReason.Stopped), until).refusing(share.id))
        }
        publish()
        lines.add(SystemLines.LOCATION_PARTNER_ENDED)
        retryOwedStops(now = true)
    }

    /** Hides the note about a share this phone ended by itself. */
    suspend fun dismissNotice() {
        lock.withLock { notice = null }
        publish()
    }

    /** Hides the final status of an ended partner share. */
    suspend fun dismissEnded() {
        lock.withLock { partnerEnded = null }
        publish()
    }

    // ---- Requests --------------------------------------------------------------------------------------------------

    /** Asks the partner to share with a suggested [durationMillis] and [precision]. One request at a time. */
    suspend fun request(durationMillis: Long, precision: SharePrecision): LocationProblem? {
        val epoch = usableEpoch.value
        val id = lock.withLock {
            when {
                !pairedNow -> return LocationProblem.NotPaired
                settings.pausedNow() -> return LocationProblem.Paused
                epoch == null -> return LocationProblem.NotConnected
                asking != null -> return LocationProblem.Busy
            }
            newId().also { asking = it to now() }
        }
        val length = durationMillis.coerceIn(ShareLimits.MIN_SHARE_MILLIS, ShareLimits.MAX_SHARE_MILLIS)
        val sent = epoch != null && send(epoch, LocationMessage.Request(id, length, precision)) == ChatSend.Sent
        if (!sent) {
            lock.withLock { if (asking?.first == id) asking = null }
            publish()
            return LocationProblem.Busy
        }
        lock.withLock { askAnswer = null }
        lines.add(SystemLines.LOCATION_ASKED)
        publish()
        return null
    }

    /**
     * The person's answer to the partner's request: accepting starts this phone's own share with the duration and
     * precision the person chose (not the partner's suggestion, which only preselects them), then tells the partner.
     */
    suspend fun answer(accept: Boolean, durationMillis: Long, precision: SharePrecision): LocationProblem? {
        val request = lock.withLock { incoming } ?: return LocationProblem.Busy
        val problem = if (accept) startShare(durationMillis, precision) else null
        if (accept && problem != null) return problem
        val shareId = lock.withLock {
            incoming = null
            own?.id
        }
        publish()
        val answer = if (accept && shareId != null) {
            LocationMessage.Answer(request.id, RequestAnswer.Accepted, shareId)
        } else {
            LocationMessage.Answer(request.id, RequestAnswer.Declined, LocationId.ZERO)
        }
        usableEpoch.value?.let { send(it, answer) }
        return null
    }

    private fun lapseRequests() {
        val now = now()
        if (asking?.let { now - it.second > ShareLimits.REQUEST_LIFETIME_MILLIS } == true) asking = null
        if (incoming?.let { now - it.receivedAtMillis > ShareLimits.REQUEST_LIFETIME_MILLIS } == true) incoming = null
    }

    // ---- Pairing, grid and state -----------------------------------------------------------------------------------

    private suspend fun onPaired(now: Boolean?) {
        if (now == null) return
        val was = lock.withLock { pairedNow.also { pairedNow = now } }
        if (was && !now) {
            endOwn(StopReason.Unavailable)
            endInterrupted(StopReason.Unavailable)
            lock.withLock {
                tracker.wipe()
                partnerExpiry?.cancel()
                partnerEnded = null
                asking = null
                askAnswer = null
                incoming = null
                // Nothing is owed to, or refused from, a pairing that ended.
                recordStop(LedgerState())
                sentOn.clear()
                stopRetryAt = 0L
                grid?.close()
                grid = null
            }
            publish()
        }
    }

    /**
     * The pairing's grid, read or made once (16 random bytes in a setting row) and derived with HKDF ([GridSeed]); null
     * while storage is locked.
     */
    private suspend fun ensureGrid(): GridSeed? {
        grid?.let { return it }
        val read = rows.read(LocationKeys.GRID_SEED) as? Outcome.Success ?: return null
        val stored = read.value?.takeIf { it.length == GRID_SEED_SIZE * 2 }?.let(::unhex)?.let(GridSeed::of)
        val seed = stored ?: run {
            val fresh = random.nextBytes(GRID_SEED_SIZE)
            val saved = rows.write(LocationKeys.GRID_SEED, fresh.joinToString("") { HEX.format(it.toInt() and BYTE) })
            if (saved !is Outcome.Success) {
                fresh.fill(0)
                return null
            }
            GridSeed.of(fresh) ?: return null
        }
        grid = seed
        return seed
    }

    /**
     * Reads the ledger once per process, keeping what this process added meanwhile, and applies its refused ids to the
     * receiver. True once it is loaded. A read that fails for now is not taken as empty and nothing is written over it
     * (re-review L-C): it is tried again at the next call. One that can never be opened is erased and taken as empty,
     * which holds no live mark (fail closed). Under [lock].
     */
    private suspend fun ensureBook(): Boolean {
        if (bookLoaded) return true
        when (val read = ledger.read()) {
            is LedgerRead.Loaded -> book = read.state.merged(book, stoppedIds)
            LedgerRead.Damaged -> ledger.erase()
            LedgerRead.Unreadable -> return false
        }
        bookLoaded = true
        book.refused.forEach { tracker.stop(it) }
        return true
    }

    /**
     * Keeps [state] as the ledger; false when it could not be kept. Never writes over a ledger that has not been read
     * (re-review L-C). Under [lock].
     */
    private suspend fun record(state: LedgerState): Boolean {
        if (!ensureBook()) return false
        book = state
        return writeOrErase(state)
    }

    /**
     * Keeps [state] for a stop, whatever happens (re-review M-A): over a ledger that cannot be read, it is erased first
     * (the stop wins over keeping what cannot be read); and a write that fails erases what was kept, so an older live
     * mark never survives a stop. The in-process [stoppedIds] refuse the share either way. Under [lock].
     */
    private suspend fun recordStop(state: LedgerState) {
        book = state
        if (!ensureBook()) {
            ledger.erase()
            bookLoaded = true
        }
        writeOrErase(book)
    }

    private suspend fun writeOrErase(state: LedgerState): Boolean {
        val kept = runCatching { ledger.write(state) }.getOrDefault(false)
        if (!kept) ledger.erase()
        return kept
    }

    /** Remembers [id] as stopped for the rest of this process. Under [lock]. */
    private fun remember(id: LocationId) {
        if (id in stoppedIds) return
        if (stoppedIds.size == STOPPED_MEMORY) stoppedIds.removeFirst()
        stoppedIds.addLast(id)
    }

    /**
     * Until when a Stop for a share ending at [endsAtMillis] (wall clock) is sent at every session: its end, or now if
     * later (a Stop owed after the end still goes once), plus [OWED_GRACE_MILLIS] for a session that comes just after.
     */
    private fun until(endsAtMillis: Long): Long = maxOf(endsAtMillis, clock.nowEpochMillis()) + OWED_GRACE_MILLIS

    private fun until(share: OwnShare): Long = until(share.endsAtMillis)

    private suspend fun publish() {
        lock.withLock { publishLocked() }
    }

    private fun publishLocked() {
        val now = now()
        val share = own
        val partner = tracker.current
        stateFlow.value = LocationState(
            own = share?.let {
                OwnView(
                    precision = it.precision,
                    startedAtMillis = it.startedAtMillis,
                    endsAtMillis = it.endsAtMillis,
                    lowBattery = lowBattery,
                    locationOff = locationOff,
                    reaching = usableEpoch.value != null && presence.shown.value,
                    canExtend = it.endsAtMillis < it.startedAtMillis + ShareLimits.MAX_SHARE_MILLIS,
                )
            },
            // Past this phone's deadline the point is not shown, even before the wipe runs.
            partner = partner?.takeIf { now < it.endsAtMillis }?.let {
                PartnerView.Sharing(
                    share = it,
                    endsAtMillis = clock.nowEpochMillis() + (it.endsAtMillis - now),
                    silent = tracker.silent(now),
                    ageMillis = (now - it.receivedAtMillis).coerceAtLeast(0L),
                )
            } ?: if (partner != null) PartnerView.Ended(StopReason.Expired, byMe = false) else partnerEnded,
            asking = if (asking != null) AskState.Waiting else askAnswer,
            incoming = incoming,
            reachable = usableEpoch.value != null,
            access = source.access(),
            notice = notice,
            interrupted = interrupted?.let { InterruptedView(it.share.precision, it.share.endsAtMillis) },
        )
    }

    private fun allowed(precision: SharePrecision, access: SourceAccess): SharePrecision =
        if (precision == SharePrecision.Exact && access == SourceAccess.ApproximateOnly) {
            SharePrecision.Approximate
        } else {
            precision
        }

    private fun samplingPrecision(): SamplingPrecision = when (own?.precision) {
        SharePrecision.Approximate -> SamplingPrecision.Approximate
        SharePrecision.City -> SamplingPrecision.City
        else -> SamplingPrecision.Exact
    }

    private fun ageOf(fix: LocationFix): Long = (clock.bootElapsedMillis() - fix.elapsedMillis).coerceAtLeast(0L)

    private fun newId(): LocationId {
        while (true) {
            val id = LocationId.of(random.nextBytes(LocationId.SIZE))
            if (id != null && !id.isZero) return id
        }
    }

    private fun now(): Long = clock.bootElapsedMillis()

    private fun unhex(text: String): ByteArray? {
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val high = Character.digit(text[2 * i], HEX_RADIX)
            val low = Character.digit(text[2 * i + 1], HEX_RADIX)
            if (high < 0 || low < 0) return null
            out[i] = ((high shl NIBBLE) or low).toByte()
        }
        return out
    }

    private companion object {
        val TAG = LogTag.of("Location")
        val STARTED = LogEvent.of("location.started")
        val ENDED = LogEvent.of("location.ended")
        const val TICK_MILLIS = 1_000L
        const val STOP_RETRY_MIN_MILLIS = 1_000L
        const val STOP_RETRY_MAX_MILLIS = 32_000L
        const val HOLD_WINDOWS = 3
        const val OWED_GRACE_MILLIS = 10 * 60_000L
        const val STOPPED_MEMORY = 16
        const val SENT_MEMORY = 32

        /** The grid seed's size in bytes (the setting row holds it as hex). */
        const val GRID_SEED_SIZE = 16
        const val MILLIS_PER_SECOND = 1_000.0
        const val ONCE_FIX_TIMEOUT_MILLIS = 20_000L
        const val ONCE_GOOD_ACCURACY_METERS = 50
        const val REQUESTS_PER_SECOND = 1.0 / 30
        const val REQUEST_BURST = 2
        const val HEX = "%02x"
        const val BYTE = 0xFF
        const val HEX_RADIX = 16
        const val NIBBLE = 4
    }
}
