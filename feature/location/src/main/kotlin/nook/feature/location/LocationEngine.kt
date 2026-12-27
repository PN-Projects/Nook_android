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
import nook.core.location.SamplingPath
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
import nook.core.rtc.LocationMailbox
import nook.core.rtc.LocationTransport
import nook.core.rtc.MailboxLocationInbound
import nook.core.rtc.PartnerFeatures
import nook.core.rtc.RetainedClear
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
 * Part 2 (ADR-117) adds three things, each keeping every guarantee above:
 *
 * - **The mailbox path.** With no session, the person's "Keep updating when not connected" on, and a partner whose
 *   last session announced Caps bits 31, 33 and 24, updates go to the partner's mailbox ([LocationMailbox]: the
 *   mailbox ratchet, one fixed frame size, the latest retained) at the plan's low rate; the retained update is cleared
 *   at every end ([MailboxRoute]), after any update already on the wire, and what is owed a clear is kept in the ledger
 *   so it is cleared after a process death too. The partner's mailbox updates are taken only from a partner that
 *   announced bit 33, measured from their send time, and dropped once past their end or when their share ended here
 *   (kept in the ledger, so also after a restart); ones that arrive while storage is locked wait in memory (at most
 *   [HELD_MAILBOX]) until the pairing can be checked.
 * - **Long shares.** Up to seven days; past a day the share ends unless the person confirms it with a tap
 *   ([confirmShare], in Nook's banner behind its lock; the notification only reminds and opens Nook) at least every
 *   [ShareLimits.CONFIRM_EVERY_MILLIS], asked for [ShareLimits.REMIND_EVERY_MILLIS] after the last confirmation.
 *   The confirmation deadline is on the boot clock and in the ledger, so no restart resets it, and the partner is
 *   never told a later end than it.
 * - **Find each other.** Both phones agree ([inviteFind], [answerFind]); each then runs its own Exact Find share of at
 *   most 15 minutes over the live path only; either Stop, either end, or the connection dropping ends both.
 *
 * A one-second tick runs only while something needs it (a share, a request, Find, an owed Stop to a session, a ledger
 * to read or write again); otherwise it sleeps until then or until an owed clear is due (security re-review L-c).
 *
 * Every state change runs under [lock]; sends happen outside it. Memory is bounded: one own share, one partner share
 * with a trail of [PartnerShareTracker.TRAIL_CAPACITY] points, the last [PartnerShareTracker.ENDED_CAPACITY] ended
 * ids, one request each way, and a ledger of at most [LedgerState.MAX_OWED] owed Stops, [LedgerState.MAX_REFUSED]
 * refused ids, [LedgerState.MAX_CLEARS] owed clears and [LedgerState.MAX_ENDED] ended partner shares.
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
    /** The mailbox path (ADR-117); null where there is none (part 1's behaviour). */
    private val mailbox: LocationMailbox? = null,
    /**
     * Whether this phone is locked now (its lock screen shows); true when unknown (fail closed). Read before every
     * mailbox send and every confirmation: on Android 8 the sending tier's Keystore key does not by itself need an
     * unlocked device, so this is what keeps "only while this phone is unlocked" true there (security review).
     */
    private val deviceLocked: () -> Boolean = { true },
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

    /**
     * The last ledger write held: what [book] says is on disk (a failed write erased it, or a stop was kept in memory
     * while the ledger could not be read). While false the tick writes [book] again, with backoff (re-review L-b).
     */
    private var ledgerSynced = true

    /** An unpairing happened while the ledger could not be read: once read, only its owed clears are kept. */
    private var resetPending = false

    /** When the ledger is next read or written again after a failure (boot clock), and the wait after that. */
    private var ledgerRetryAt = 0L
    private var ledgerBackoff = LEDGER_RETRY_MIN_MILLIS

    /**
     * Something needs the one-second tick (security re-review L-c): a share either way, an interrupted share, Find,
     * a request, a Stop owed to a connected session, or a ledger not yet read or not yet written. Otherwise the tick
     * sleeps, waking only for the mailbox route's next owed clear.
     */
    private val busy = MutableStateFlow(true)

    /** Ticks run so far; tests check the engine does no periodic work when nothing happens. */
    @Volatile
    internal var ticks = 0L
        private set
    private var stopRetryAt = 0L
    private var stopBackoff = STOP_RETRY_MIN_MILLIS
    private var notice: LocationProblem? = null
    private var grid: GridSeed? = null
    private var pairedNow = false
    private var refusedEpoch: Int? = null
    private val ownActive = MutableStateFlow<LocationId?>(null)

    /** The own share's confirmation deadline on the boot clock (ADR-117): it ends there unless confirmed. */
    @Volatile
    private var confirmDeadline = Long.MAX_VALUE

    /** Storage is open now (Nook's own lock is not engaged): a confirmation needs it (security review). */
    @Volatile
    private var storageOpen = false

    /** The own share's mode, read without the lock by the sampling flow. */
    @Volatile
    private var ownMode = ShareMode.Live

    /**
     * The ledger as the mailbox route's journal of owed clears (ADR-117 amendment 2, security re-review M1): what a
     * retained send may leave on a broker is kept before it goes, and what a clear leaves owed after it, so a process
     * death never forgets a clear. Topics, broker ids and times only. Takes [lock]; the route never holds it.
     */
    private val clearJournal = object : ClearJournal {
        override suspend fun planned(clears: List<RetainedClear>): Boolean = lock.withLock {
            // More than the ledger keeps: the send is refused, never a clear dropped (security re-review N2).
            if (clears.size > LedgerState.MAX_CLEARS) return@withLock false
            when (val next = ClearLedger.planned(book.clears, clears, clock.nowEpochMillis(), now())) {
                // Already kept, as long as the last write held; after one that failed it is written again first.
                null -> bookLoaded && (ledgerSynced || record(book))
                else -> record(book.copy(clears = next))
            }
        }

        override suspend fun settled(clears: List<RetainedClear>) {
            lock.withLock {
                val next = ClearLedger.settled(book.clears, clears, clock.nowEpochMillis(), now())
                // Nothing new, but the last write failed: written again now (security re-review L-b).
                if (next != null) record(book.copy(clears = next)) else if (!ledgerSynced) record(book)
            }
        }
    }

    private val mailboxRoute = MailboxRoute(mailbox, clock, clearJournal)

    /** What the partner's last session announced about the mailbox path; null until known (ADR-117). */
    private val reach = MutableStateFlow<PartnerReach?>(null)

    /** Mailbox location messages that arrived before the pairing and the partner's bits could be checked. Bounded. */
    private val heldMailbox = ArrayDeque<MailboxLocationInbound>()
    private val findRules = FindRules()
    private var findDeclined = false
    private var findOwnPoint: GeoPoint? = null
    private var findAnchor: Double? = null
    private var findTrend = FindTrend.Steady
    private var findReading = 0
    private var findDistance: Double? = null
    private var findBearing: Double? = null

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

    /**
     * Whether the own share may go through the mailbox now (ADR-117): no session at all, the person's switch on, and
     * the partner's last session announced it listens. A session whose location channel is closed (misuse, ADR-106)
     * or whose Caps have not arrived yet pauses the share; it never moves it to the public brokers (security review).
     * The device lock is checked again as each update goes ([sendFix]).
     */
    private val mailboxReady: StateFlow<Boolean> = combine(
        transport.link,
        reach,
        settings.mailbox,
    ) { link, partner, on ->
        link == null && on && partner == PartnerReach.Listens && mailboxRoute.present
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, false)

    /** Where the own share's updates go: the session's channel, or the mailbox. */
    private sealed interface Path {
        data class Live(val epoch: Int) : Path

        data object Mailbox : Path
    }

    fun start() {
        scope.launch { transport.locationInbound.collect { accept(it) } }
        mailbox?.let { port -> scope.launch { port.inbound.collect { acceptMailbox(it) } } }
        scope.launch { transport.partnerFeatures.collect { features -> onPartnerFeatures(features) } }
        scope.launch {
            // The person turned "Keep updating when not connected" off: nothing more goes (no update taken before this
            // is sent, one on the wire is waited for), and what is retained goes.
            settings.mailbox.collect { on -> if (!on) mailboxRoute.end() }
        }
        scope.launch { usableEpoch.collect { epoch -> onLink(epoch) } }
        scope.launch {
            unlocked.collect { open ->
                storageOpen = open
                if (open) restore()
            }
        }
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
            combine(ownActive, usableEpoch, mailboxReady, presence.shown) { id, epoch, mail, shown ->
                // Never for a share past its deadline, even before the tick ends it (re-review L-F). Find each other
                // runs over the live path only.
                when {
                    id == null || !shown || endOfOwn() <= now() -> null
                    epoch != null -> Path.Live(epoch)
                    mail && ownMode != ShareMode.Find -> Path.Mailbox
                    else -> null
                }
            }
                .distinctUntilChanged()
                .collectLatest { path -> if (path != null) sampleWhile(path) }
        }
        scope.launch {
            lock.withLock { ensureBook() }
            retryOwedStops()
        }
        scope.launch {
            while (isActive) {
                if (busy.value) delay(TICK_MILLIS) else idle()
                tick()
            }
        }
    }

    /**
     * One tick, against the boot clock: requests that lapsed, the ledger read or written again after a failure, the
     * deadlines (a delay that paused in deep sleep ends late, this check does not), the indicator, any Stop still owed
     * and any clear still owed.
     */
    private suspend fun tick() {
        ticks++
        lock.withLock {
            lapseRequests()
            repairLedger()
        }
        checkDeadlines()
        checkIndicator()
        retryOwedStops()
        mailboxRoute.clearIfOwed()
        publish()
    }

    /**
     * Nothing needs the tick (re-review L-c): sleeps until something does, until the mailbox route owes a clear it did
     * not before, or until its next owed clear is due (at least a tick away). No timer runs otherwise.
     */
    private suspend fun idle() {
        val seen = mailboxRoute.changes.value
        val wait = mailboxRoute.nextClearIn()?.coerceAtLeast(TICK_MILLIS)
        val wake = combine(busy, mailboxRoute.changes) { needed, changes -> needed || changes != seen }
        if (wait == null) wake.first { it } else withTimeoutOrNull(wait) { wake.first { it } }
    }

    /**
     * A ledger that could not be read is read again, and one whose last write failed is written again, with backoff
     * from [LEDGER_RETRY_MIN_MILLIS] doubling to [LEDGER_RETRY_MAX_MILLIS] (security re-review L-a, L-b), so neither
     * waits for an unlock or a session. Under [lock].
     */
    private suspend fun repairLedger() {
        if ((bookLoaded && ledgerSynced) || now() < ledgerRetryAt) return
        val repaired = ensureBook() && (ledgerSynced || writeOrErase(book))
        if (repaired) {
            ledgerBackoff = LEDGER_RETRY_MIN_MILLIS
            ledgerRetryAt = 0L
        } else {
            ledgerRetryAt = now() + ledgerBackoff
            ledgerBackoff = (ledgerBackoff * 2).coerceAtMost(LEDGER_RETRY_MAX_MILLIS)
        }
        refreshBusy()
    }

    /** Whether the tick is needed now (re-review L-c). Under [lock]. */
    private fun refreshBusy() {
        val owedToSession = book.owed.isNotEmpty() && usableEpoch.value != null
        busy.value = own != null || interrupted != null || tracker.current != null || findRules.stage != null ||
            asking != null || incoming != null || owedToSession || !bookLoaded || !ledgerSynced
    }

    // ---- Own share -------------------------------------------------------------------------------------------------

    /**
     * Starts a live share for [durationMillis] (clamped to 1 minute to 7 days; past a day it needs a confirmation tap
     * every day, ADR-117) at [precision]. Refused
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
        // A day from the start whatever the length: a shorter share ends first, and one extended past a day ends
        // there unless the person confirms it (ADR-117).
        val confirm = ShareLimits.CONFIRM_EVERY_MILLIS
        val live = LiveEntry(share.id, share.sequenceReserved, boot + length, boot, boot + confirm, now + confirm)
        if (!record(book.copy(live = live))) {
            // Without its live mark the share could not survive a process death, so it does not start.
            book = book.copy(live = null)
            rows.delete(LocationKeys.OWN_SHARE)
            return LocationProblem.Busy
        }
        activate(share, boot + length, firstSequence = 1, confirmAt = boot + confirm)
        return null
    }

    /**
     * The person's confirmation tap on a share longer than a day (ADR-117): "Keep sharing" in Nook's banner, behind
     * Nook's lock (the notification's action only opens Nook). Confirming adds a day of sharing, so it needs what
     * opening Nook needs: refused (StorageLocked) while Nook is locked or the phone is locked, so nobody holding a
     * locked phone extends a share from its lock screen (security review). It also goes through the same visible
     * indicator as a start: refused unless the notification is verified on screen now, and kept only once the ledger
     * holds the new deadline, so a restart never loses it. Moves the deadline to a day from now, never past the
     * share's end. Stop needs none of this: it only ever reduces sharing.
     */
    suspend fun confirmShare(): LocationProblem? {
        var expired = false
        val problem = lock.withLock {
            val share = own ?: return@withLock LocationProblem.NotConnected
            val boot = now()
            if (endOfOwn() <= boot) {
                expired = true
                return@withLock null
            }
            if (!storageOpen || deviceLocked()) return@withLock LocationProblem.StorageLocked
            if (presence.verify() != IndicatorCheck.Visible) return@withLock LocationProblem.Notifications
            val next = minOf(boot + ShareLimits.CONFIRM_EVERY_MILLIS, ownDeadline)
            val live = book.live?.takeIf { it.id == share.id } ?: return@withLock LocationProblem.Busy
            val wall = clock.nowEpochMillis() + (next - boot)
            if (!record(book.copy(live = live.copy(confirmBoot = next, confirmWall = wall)))) {
                return@withLock LocationProblem.Busy
            }
            confirmDeadline = next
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

    /** The own share's effective end on the boot clock: its deadline, or its confirmation deadline if earlier. */
    private fun endOfOwn(): Long = minOf(ownDeadline, confirmDeadline)

    /** Adds [byMillis], never past 7 days from the start; past a day the daily confirmation applies (ADR-117). */
    suspend fun extend(byMillis: Long): LocationProblem? {
        var expired = false
        val problem = lock.withLock {
            val share = own ?: return@withLock LocationProblem.NotConnected
            // An ended share is never brought back by extending it (security review M: deep sleep).
            if (endOfOwn() <= now()) {
                expired = true
                return@withLock null
            }
            // Find each other lasts its 15 minutes at most (ADR-117).
            if (share.mode == ShareMode.Find) return@withLock LocationProblem.Busy
            val end = minOf(share.endsAtMillis + byMillis, share.startedAtMillis + ShareLimits.MAX_SHARE_MILLIS)
            if (end <= share.endsAtMillis) return@withLock LocationProblem.Busy
            val updated = share.copy(endsAtMillis = end)
            if (rows.write(LocationKeys.OWN_SHARE, OwnShareCodec.encode(updated)) !is Outcome.Success) {
                return@withLock LocationProblem.StorageLocked
            }
            ownDeadline += end - share.endsAtMillis
            own = updated
            // The confirmation deadline stays where it is: a share extended past a day ends there unless confirmed.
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
            if (endOfOwn() <= now()) {
                expired = true
                return@withLock null
            }
            // Find each other is always Exact (ADR-117).
            if (share.mode == ShareMode.Find) return@withLock LocationProblem.Busy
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
        val share = lock.withLock {
            val share = own ?: return@withLock null
            remember(share.id)
            own = null
            ownActive.value = null
            ownMode = ShareMode.Live
            confirmDeadline = Long.MAX_VALUE
            expiry?.cancel()
            hold = null
            lowBattery = false
            locationOff = false
            if (why != null) notice = why
            recordStop(book.copy(live = null).owing(LocationMessage.Stop(share.id, reason), until(share)), share.id)
            // Find shares are never written to the row (ADR-117); a live one is deleted.
            if (share.mode != ShareMode.Find) rows.delete(LocationKeys.OWN_SHARE)
            share
        } ?: return
        publish()
        lines.add(SystemLines.LOCATION_ENDED)
        logger.debug(TAG, ENDED)
        retryOwedStops(now = true)
        endByMailbox(LocationMessage.Stop(share.id, reason))
        // Either side's Stop, or either end, ends Find each other for both (ADR-117).
        if (share.mode == ShareMode.Find) endFind(LocationProblem.FindEnded)
    }

    /**
     * After the own share ended (ADR-117): with no session at all and this phone unlocked, the Stop also goes to the
     * partner's mailbox once (best effort; the owed Stop of the live path and the partner's own deadline remain), as
     * the retained message in place of the update, so a broker that misses the clear hands out the Stop, never a stale
     * position. Then the retained message is cleared, retried until every broker that may hold it took the clear,
     * across a process death too (the ledger keeps what is owed).
     */
    private suspend fun endByMailbox(stop: LocationMessage.Stop) {
        if (!mailboxRoute.present) return
        // No update of this share goes from here on, and one on the wire is waited for (security re-review L2).
        mailboxRoute.end(stop.takeIf { mailboxStopMayGo() })
    }

    /** The mailbox Stop may go: no session at all, the partner listens, the switch on, and this phone unlocked. */
    private fun mailboxStopMayGo(): Boolean {
        val apart = transport.link.value == null
        val listens = reach.value == PartnerReach.Listens
        return apart && listens && settings.mailbox.value && !deviceLocked()
    }

    private fun activate(share: OwnShare, deadline: Long, firstSequence: Long, confirmAt: Long = Long.MAX_VALUE) {
        own = share
        ownMode = share.mode
        ownDeadline = deadline
        confirmDeadline = confirmAt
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
        val wait = (endOfOwn() - clock.bootElapsedMillis()).coerceAtLeast(0L)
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
            loadReach()
            val read = rows.read(LocationKeys.OWN_SHARE) as? Outcome.Success ?: return@withLock false
            val text = read.value
            val stored = OwnShareCodec.decode(text)
            val current = own
            val live = book.live
            when {
                current != null -> {
                    // The running share is the truth; a row that does not match it is replaced. A Find share is never
                    // written down (ADR-117).
                    if (current.mode != ShareMode.Find && stored?.id != current.id) {
                        rows.write(LocationKeys.OWN_SHARE, OwnShareCodec.encode(current))
                    }
                    false
                }
                interrupted != null -> false
                text == null -> {
                    if (bookLoaded && live != null) {
                        record(book.copy(live = null))
                        // Its updates may have been retained before the row went (security re-review M1).
                        oweAfterDeath()
                    }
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
                        val stop = LocationMessage.Stop(stored.id, StopReason.Unavailable)
                        recordStop(book.owing(stop, until(stored)), stored.id)
                    }
                    oweAfterDeath()
                    false
                }
                else -> interrupt(stored, live)
            }
        }
        if (ended) lines.add(SystemLines.LOCATION_ENDED)
        publish()
        retryOwedStops()
        drainHeldMailbox()
    }

    /**
     * [stored] was running when the process died: it ends when its time is over or the person force-stopped Nook, and
     * is otherwise held as interrupted until its deadline. True when it ended. The time left is the smallest of the
     * wall-clock remainder, the share's own length and, within the same boot, the ledger's boot-clock deadline, so
     * moving the wall clock back does not lengthen it (a reboot with the clock moved back can, up to the 24-hour cap).
     */
    private suspend fun interrupt(stored: OwnShare, live: LiveEntry): Boolean {
        val boot = clock.bootElapsedMillis()
        val wall = clock.nowEpochMillis()
        val sameBoot = boot >= live.bootWritten
        val wallLeft = stored.endsAtMillis - wall
        val bootLeft = if (sameBoot) live.bootDeadline - boot else Long.MAX_VALUE
        val left = minOf(wallLeft, bootLeft, stored.endsAtMillis - stored.startedAtMillis)
        // The daily confirmation survives the restart (ADR-117): never more than a day from the last one.
        val confirmLeft = minOf(
            live.confirmWall.let { if (it == LiveEntry.NO_CONFIRM) Long.MAX_VALUE else it - wall },
            if (sameBoot) live.confirmBoot - boot else Long.MAX_VALUE,
            ShareLimits.CONFIRM_EVERY_MILLIS,
        )
        if (left <= 0 || confirmLeft <= 0) {
            endUnrun(stored, StopReason.Expired)
            return true
        }
        val userStopped = !exitsChecked && exits.stoppedByUserSince(stored.startedAtMillis)
        exitsChecked = true
        if (userStopped) {
            endUnrun(stored, StopReason.Stopped)
            return true
        }
        interrupted = Interrupted(stored, live, boot + left, boot + confirmLeft)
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
            if (held.share.id in stoppedIds || minOf(held.deadline, held.confirm) <= now()) {
                return@withLock LocationProblem.Busy
            }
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
        val wallConfirm = clock.nowEpochMillis() + (held.confirm - boot)
        val live = LiveEntry(share.id, reserved, held.deadline, boot, held.confirm, wallConfirm)
        if (reserved > LocationCodec.MAX_SEQUENCE || !record(book.copy(live = live))) {
            // Sequences above the used ones cannot be reserved: the share does not run unrecorded.
            return LocationProblem.Busy
        }
        rows.write(LocationKeys.OWN_SHARE, OwnShareCodec.encode(share))
        // Resuming is not a confirmation: the daily deadline from the ledger stays (ADR-117).
        activate(share, held.deadline, firstSequence = used + 1, confirmAt = held.confirm)
        return null
    }

    /** Ends a share that is not running: its mark goes, its Stop is owed, its row is deleted. Under [lock]. */
    private suspend fun endUnrun(stored: OwnShare, reason: StopReason) {
        remember(stored.id)
        if (interrupted?.share?.id == stored.id) interrupted = null
        recordStop(book.copy(live = null).owing(LocationMessage.Stop(stored.id, reason), until(stored)), stored.id)
        rows.delete(LocationKeys.OWN_SHARE)
        oweAfterDeath()
    }

    /**
     * A share that ran in an earlier process may have left a retained update on a broker (ADR-117): cleared from the
     * next tick on. The ledger's own list ([ensureBook]) names each topic and broker; this also clears today's topics
     * on every broker, for an update the list could not name. Only towards a partner that listens (nothing is sent to
     * one that does not). Under [lock]; never suspends.
     */
    private fun oweAfterDeath() {
        if (reach.value == PartnerReach.Listens && mailboxRoute.present) mailboxRoute.owe()
    }

    /**
     * An own share that was running when the process died, with its boot-clock [deadline] and its confirmation
     * deadline [confirm] (ADR-117); it ends at the earlier of the two unless resumed.
     */
    private class Interrupted(val share: OwnShare, val live: LiveEntry, val deadline: Long, val confirm: Long)

    /**
     * Ends whichever share passed its deadline, against the boot clock (which keeps counting in deep sleep, unlike a
     * coroutine delay). Called on every tick, on every fix, when a timer fires, and before extending or changing a
     * share.
     */
    private suspend fun checkDeadlines() {
        val now = now()
        var ownOver = false
        var heldOver = false
        var unconfirmed = false
        var findOver = false
        val partnerOver = lock.withLock {
            ownOver = own != null && endOfOwn() <= now
            unconfirmed = ownOver && confirmDeadline < ownDeadline
            interrupted?.takeIf { minOf(it.deadline, it.confirm) <= now }?.let {
                // Never resumed: it ends at its deadline, and nothing was read or sent.
                endUnrun(it.share, StopReason.Expired)
                heldOver = true
            }
            val partner = tracker.current?.id
            tracker.expire(now).also { expired ->
                if (expired) {
                    partner?.let { noteEnded(it) }
                    partnerExpiry?.cancel()
                    partnerEnded = PartnerView.Ended(StopReason.Expired, byMe = false)
                    findOver = partner != null && partner == findRules.partnerShare
                }
            }
        }
        // Not confirmed within a day: the share ends, and the screen says why (ADR-117).
        if (ownOver) endOwn(StopReason.Expired, if (unconfirmed) LocationProblem.NotConfirmed else null)
        if (findOver) endFind(LocationProblem.FindEnded)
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
    private suspend fun sampleWhile(path: Path) = coroutineScope {
        if (endOfOwn() <= now()) return@coroutineScope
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
                        if (endOfOwn() <= now()) scope.launch { checkDeadlines() }
                        val first = latest == null
                        latest = filter.accept(event.fix).also { stationary = still.update(it) }
                        locationOff = false
                        if (first) wake.trySend(Unit)
                        // Find each other guides from this phone's own position, which it shares anyway (ADR-117).
                        if (ownMode == ShareMode.Find) onOwnFindFix(latest.point)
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
                SamplingInput(
                    fix?.speedMetersPerSecond,
                    stationary,
                    battery.read(),
                    samplingPrecision(),
                    samplingPath(path),
                    mailboxRoute.sentToday(),
                ),
            )
            interval.value = plan.intervalMillis
            wait = plan.intervalMillis
            if (lowBattery != plan.lowBattery) {
                lowBattery = plan.lowBattery
                publish()
            }
            if (fix != null && sendable(fix)) sendFix(path, fix, plan)
        }
    }

    private fun samplingPath(path: Path): SamplingPath = when {
        ownMode == ShareMode.Find -> SamplingPath.Find
        path is Path.Mailbox -> SamplingPath.Mailbox
        else -> SamplingPath.Live
    }

    /**
     * Whether [fix] may go out now: location on, the fix fresh, and the indicator verified on screen before every
     * update, not only when the service started (security review H2).
     */
    private fun sendable(fix: LocationFix): Boolean =
        !locationOff && ageOf(fix) <= LocationCodec.MAX_FIX_AGE_MILLIS && presence.verify() == IndicatorCheck.Visible

    private suspend fun sendFix(path: Path, fix: LocationFix, plan: SamplingPlan) {
        when (path) {
            is Path.Live -> lock.withLock { buildUpdate(fix, plan) }?.let { update -> send(path.epoch, update) }
            Path.Mailbox -> {
                // Taken before the checks and the update (security re-review L2): a share's end, or the switch turned
                // off, after this point refuses it, and one already on the wire is waited for before the clear.
                val ticket = mailboxRoute.open(ownActive.value ?: return)
                // Checked again as each update goes: the switch (read at its source), the session and the partner
                // may have changed, and nothing goes while this phone is locked, whatever its Keystore enforces.
                if (!mailboxReady.value || !settings.mailbox.value || deviceLocked()) return
                val update = lock.withLock { buildUpdate(fix, plan) } ?: return
                mailboxRoute.publish(update, ticket)
            }
        }
    }

    private suspend fun buildUpdate(fix: LocationFix, plan: SamplingPlan): LocationMessage.Update? {
        val share = own ?: return null
        val key = grid ?: return null
        // Checked before every send: nothing goes out after the end, whatever a timer did. The partner is never told a
        // later end than the confirmation deadline (ADR-117).
        val remaining = endOfOwn() - clock.bootElapsedMillis()
        if (remaining <= 0) return null
        val sequence = nextSequence
        // A sequence is used only once it is recorded; if it cannot be, nothing more is sent (fail closed).
        if (sequence > share.sequenceReserved && !reserveMore(share)) return null
        nextSequence++
        val shared = transform(fix, share.precision, key.key, hold)
        val find = share.mode == ShareMode.Find
        val longest = if (find) LocationCodec.MAX_FIND_MILLIS else LocationCodec.MAX_SHARE_MILLIS
        return LocationMessage.Update(
            share = share.id,
            sequence = sequence,
            mode = share.mode,
            precision = share.precision,
            remainingMillis = remaining.coerceAtMost(longest),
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
        if (epoch == null) {
            // Find each other runs over the live path only: a dropped connection ends it on both phones (ADR-117).
            if (lock.withLock { findRules.stage != null }) endFind(LocationProblem.FindEnded)
            return
        }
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
        // Find each other needs Caps bit 33 from the partner (ADR-117): otherwise location ends for this session.
        val find = message is LocationMessage.FindInvite || message is LocationMessage.FindAnswer ||
            (message as? LocationMessage.Update)?.mode == ShareMode.Find
        if (find && !partnerSpeaksPartTwo(epoch)) {
            refusedEpoch = epoch
            return
        }
        when (message) {
            is LocationMessage.Update -> onUpdate(message)
            is LocationMessage.FindInvite -> onFindInvite(epoch, message)
            is LocationMessage.FindAnswer -> onFindAnswer(message)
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

    private fun partnerSpeaksPartTwo(epoch: Int): Boolean = transport.partnerFeatures.value?.let { features ->
        features.epoch == epoch && ProtocolFeatures.has(features.features, ProtocolFeatures.LOCATION_MAILBOX)
    } == true

    /**
     * One update from the partner, from the session ([delayMillis] null) or from the mailbox ([delayMillis] how long
     * ago it was sent, ADR-117). A Find update is taken only from the partner's agreed Find share.
     */
    private suspend fun onUpdate(update: LocationMessage.Update, delayMillis: Long? = null) {
        val started = lock.withLock {
            if (!pairedNow) return@withLock false
            if (update.mode == ShareMode.Find && !findRules.acceptsUpdate(update.share)) return@withLock false
            // The refused ids must be known before the first update is taken, and are checked here too (re-review L-B).
            // While the ledger cannot be read, only the share already shown is taken: a share this person stopped
            // seeing must not come back just because its refusal is unknown for now (third review, Low 1).
            if (!ensureBook() && tracker.current?.id != update.share) return@withLock false
            // Ended here (a Stop from either path, expiry, "Stop seeing") is kept in the ledger, so a late or withheld
            // mailbox update for it is refused after a restart too (security re-review M2).
            if (update.share in book.refused || book.hasEnded(update.share)) return@withLock false
            val previous = tracker.current?.id
            val verdict = tracker.onUpdate(
                update,
                clock.bootElapsedMillis(),
                clock.monotonicNanos(),
                delayMillis = delayMillis ?: 0L,
                viaMailbox = delayMillis != null,
            )
            if (verdict !is Verdict.Accepted) return@withLock false
            // A new share from the partner replaced the one shown: that one has ended.
            if (previous != null && previous != update.share) noteEnded(previous)
            partnerEnded = null
            askAnswer = null
            armPartnerExpiry()
            if (update.mode == ShareMode.Find) refreshFindGuide()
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
        val findEnds = lock.withLock { findRules.partnerShare == stop.share }
        val outcome = lock.withLock {
            ensureBook()
            when {
                tracker.current?.id == stop.share -> {
                    tracker.stop(stop.share)
                    noteEnded(stop.share)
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
                    recordStop(book.copy(live = null), stop.share)
                    rows.delete(LocationKeys.OWN_SHARE)
                    StopOutcome.EndedHere
                }
                else -> {
                    tracker.stop(stop.share)
                    noteEnded(stop.share)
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
        // The partner stopped its Find share: Find each other ends here too (ADR-117).
        if (findEnds) endFind(LocationProblem.FindEnded)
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
        val find = lock.withLock { tracker.current?.id?.let { it == findRules.partnerShare } == true }
        lock.withLock {
            val share = tracker.current ?: return
            ensureBook()
            tracker.stop(share.id)
            partnerExpiry?.cancel()
            partnerEnded = PartnerView.Ended(StopReason.Stopped, byMe = true)
            val until = until(clock.nowEpochMillis() + (share.endsAtMillis - now()).coerceAtLeast(0L))
            val ended = book.owing(LocationMessage.Stop(share.id, StopReason.Stopped), until).refusing(share.id)
            recordStop(ended.ending(share.id, clock.nowEpochMillis()))
        }
        publish()
        lines.add(SystemLines.LOCATION_PARTNER_ENDED)
        retryOwedStops(now = true)
        if (find) endFind(LocationProblem.FindEnded)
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
        findRules.lapse(now)
        if (asking?.let { now - it.second > ShareLimits.REQUEST_LIFETIME_MILLIS } == true) asking = null
        if (incoming?.let { now - it.receivedAtMillis > ShareLimits.REQUEST_LIFETIME_MILLIS } == true) incoming = null
    }

    // ---- Mailbox path (ADR-117) -----------------------------------------------------------------------------------

    /**
     * What a session's partner announced, remembered for the mailbox path: the last session's word counts, kept in a
     * setting row for after a restart (a write that fails while storage is locked is tried at the next session).
     */
    private suspend fun onPartnerFeatures(features: PartnerFeatures?) {
        if (features == null || transport.link.value?.epoch != features.epoch) return
        val next = PartnerReach.of(features.features)
        if (reach.value == next) return
        reach.value = next
        rows.write(LocationKeys.PARTNER_MAILBOX, next.stored)
        publish()
        drainHeldMailbox()
    }

    /** Reads the remembered partner bits once storage is open. Under [lock]. */
    private suspend fun loadReach() {
        if (reach.value != null) return
        val read = rows.read(LocationKeys.PARTNER_MAILBOX) as? Outcome.Success ?: return
        reach.value = PartnerReach.parse(read.value)
    }

    /**
     * One location message from the partner's mailbox (ADR-117); zeroed once read, whatever became of it. Until the
     * pairing and the partner's bits are known (storage locked), at most [HELD_MAILBOX] wait in memory, oldest dropped.
     */
    internal suspend fun acceptMailbox(item: MailboxLocationInbound) {
        try {
            val ready = lock.withLock {
                val known = pairedNow && reach.value != null
                if (!known) {
                    if (heldMailbox.size == HELD_MAILBOX) heldMailbox.removeFirst().payload.fill(0)
                    heldMailbox.addLast(MailboxLocationInbound(item.sentAtMillis, item.payload))
                }
                known
            }
            if (ready) openMailbox(item)
        } finally {
            item.payload.fill(0)
        }
    }

    /**
     * The receiver's rules for the mailbox path: only from a partner whose last session announced bit 33; a Live
     * update measured from when it was sent and dropped once past its end; a Stop ends the share. Older sequences,
     * ended and refused shares are dropped as on the live path.
     */
    private suspend fun openMailbox(item: MailboxLocationInbound) {
        if (reach.value?.accepts != true) return
        val message = (LocationCodec.decode(item.payload) as? Outcome.Success)?.value ?: return
        when (message) {
            is LocationMessage.Update -> {
                if (message.mode != ShareMode.Live) return
                // Measured on the sender's clock; a clock ahead of this one counts as no delay.
                val age = (clock.nowEpochMillis() - item.sentAtMillis).coerceAtLeast(0L)
                if (age >= message.remainingMillis) return
                onUpdate(message, delayMillis = age)
            }
            is LocationMessage.Stop -> onStop(message)
            else -> return
        }
        publish()
    }

    private suspend fun drainHeldMailbox() {
        val held = lock.withLock {
            if (!pairedNow || reach.value == null) return
            heldMailbox.toList().also { heldMailbox.clear() }
        }
        held.forEach { item ->
            try {
                openMailbox(item)
            } finally {
                item.payload.fill(0)
            }
        }
    }

    // ---- Find each other (ADR-117) ---------------------------------------------------------------------------------

    /**
     * Asks the partner to find each other: this person's consent. Nothing is shared until the partner agrees; then
     * both phones share Exact for at most [ShareLimits.FIND_MILLIS]. Needs a session whose partner announced bit 33,
     * precise location, a notification that can show, and no share running on this phone.
     */
    suspend fun inviteFind(): LocationProblem? {
        val epoch = usableEpoch.value
        val access = source.access()
        val find = lock.withLock {
            val problem = when {
                !pairedNow -> LocationProblem.NotPaired
                settings.pausedNow() -> LocationProblem.Paused
                epoch == null -> LocationProblem.NotConnected
                !partnerSpeaksPartTwo(epoch) || access != SourceAccess.Precise -> LocationProblem.FindUnavailable
                own != null || interrupted != null || findRules.stage != null -> LocationProblem.AlreadySharing
                !presence.canShow() -> LocationProblem.Notifications
                else -> null
            }
            if (problem != null) return problem
            findDeclined = false
            newId().also { findRules.asking(it, now()) }
        }
        val invite = LocationMessage.FindInvite(find, ShareLimits.FIND_MILLIS)
        if (epoch == null || send(epoch, invite) != ChatSend.Sent) {
            lock.withLock { if (findRules.stage?.find == find) findRules.end() }
            publish()
            return LocationProblem.Busy
        }
        publish()
        return null
    }

    /**
     * The person's answer to the partner's invitation. Agreeing starts this phone's own Find share through the same
     * checks and the same visible notification as any share, then tells the partner which share it is.
     */
    suspend fun answerFind(accept: Boolean): LocationProblem? {
        val epoch = usableEpoch.value
        val asked = lock.withLock { findRules.stage as? FindStage.Asked } ?: return LocationProblem.Busy
        val problem = when {
            !accept -> null
            epoch == null -> LocationProblem.NotConnected
            else -> startFind(asked.find, asked.durationMillis, partnerShare = null)
        }
        if (!accept || problem != null) {
            lock.withLock { if (findRules.stage == asked) findRules.end() }
            epoch?.let { send(it, LocationMessage.FindAnswer(asked.find, RequestAnswer.Declined, LocationId.ZERO)) }
            publish()
            return problem
        }
        val share = lock.withLock { own?.takeIf { it.mode == ShareMode.Find }?.id }
        val told = share != null && epoch != null &&
            send(epoch, LocationMessage.FindAnswer(asked.find, RequestAnswer.Accepted, share)) == ChatSend.Sent
        if (!told) {
            endFind(LocationProblem.FindEnded)
            return LocationProblem.Busy
        }
        return null
    }

    /** "Stop" on Find each other, at any stage: final, and it ends on both phones. */
    suspend fun stopFind() = endFind(why = null)

    /** Hides the note that the partner declined. */
    suspend fun dismissFind() {
        lock.withLock { findDeclined = false }
        publish()
    }

    private suspend fun onFindInvite(epoch: Int, invite: LocationMessage.FindInvite) {
        val decline = lock.withLock {
            if (!pairedNow || !requestBucket.tryAcquire(clock.monotonicNanos())) return
            if (findRules.stage?.find == invite.find) return
            // Paused, "Never accept location requests", or a share running: declined, as a person's answer looks.
            val busy = settings.declineRequests() || own != null || interrupted != null
            busy || !findRules.asked(invite.find, invite.durationMillis, now())
        }
        if (decline) send(epoch, LocationMessage.FindAnswer(invite.find, RequestAnswer.Declined, LocationId.ZERO))
        lines.add(SystemLines.LOCATION_PARTNER_ASKED)
    }

    private suspend fun onFindAnswer(answer: LocationMessage.FindAnswer) {
        val accepted = answer.answer == RequestAnswer.Accepted
        val asking = lock.withLock {
            val current = findRules.stage as? FindStage.Asking
            when {
                current?.find != answer.find -> null
                !accepted -> {
                    findRules.end()
                    findDeclined = true
                    null
                }
                else -> current
            }
        }
        if (asking == null) {
            // An agreement to something this phone no longer asks (stopped, lapsed): its share is asked to stop.
            if (accepted) stopPartnerFind(answer.share)
            publish()
            return
        }
        val problem = startFind(asking.find, ShareLimits.FIND_MILLIS, partnerShare = answer.share)
        if (problem != null) {
            lock.withLock { notice = problem }
            stopPartnerFind(answer.share)
            endFind(why = null)
        }
        publish()
    }

    /**
     * Starts this phone's own Find share for [find] (Exact, at most [ShareLimits.FIND_MILLIS]) once both agreed. Never
     * written to the row or the live mark: it never resumes after a process death. Shows the persistent notification
     * like every share; null when it runs.
     */
    private suspend fun startFind(find: LocationId, durationMillis: Long, partnerShare: LocationId?): LocationProblem? {
        val access = source.access()
        val problem = lock.withLock {
            val refused = when {
                !pairedNow -> LocationProblem.NotPaired
                settings.pausedNow() -> LocationProblem.Paused
                access != SourceAccess.Precise -> LocationProblem.FindUnavailable
                own != null || interrupted != null -> LocationProblem.AlreadySharing
                !presence.canShow() -> LocationProblem.Notifications
                !ensureBook() -> LocationProblem.Busy
                else -> null
            }
            if (refused != null) return@withLock refused
            val agreed = if (partnerShare == null) {
                findRules.agreed(find)
            } else {
                findRules.answered(find, accepted = true, partnerShare = partnerShare)
            }
            if (!agreed) return@withLock LocationProblem.Busy
            val length = durationMillis.coerceIn(ShareLimits.MIN_SHARE_MILLIS, ShareLimits.FIND_MILLIS)
            val wall = clock.nowEpochMillis()
            val share = OwnShare(
                id = newId(),
                precision = SharePrecision.Exact,
                startedAtMillis = wall,
                endsAtMillis = wall + length,
                sequenceReserved = LocationCodec.MAX_SEQUENCE,
                mode = ShareMode.Find,
            )
            activate(share, now() + length, firstSequence = 1)
            null
        }
        if (problem != null) return problem
        val shown = presence.show()
        lines.add(SystemLines.LOCATION_STARTED)
        logger.debug(TAG, STARTED)
        publish()
        if (!shown) {
            endFind(LocationProblem.Service)
            return LocationProblem.Service
        }
        return null
    }

    /**
     * Ends Find each other on this phone at whatever stage (ADR-117): the own Find share stops (its Stop owed), and the
     * partner's Find share is asked to stop and wiped here, so either side's Stop ends it for both. Idempotent.
     */
    private suspend fun endFind(why: LocationProblem?) {
        val ended = lock.withLock {
            val stage = findRules.end() ?: return
            findOwnPoint = null
            findAnchor = null
            findDistance = null
            findBearing = null
            findTrend = FindTrend.Steady
            if (why != null && stage is FindStage.Active) notice = why
            stage
        }
        val ownFind = lock.withLock { own?.mode == ShareMode.Find }
        if (ownFind) endOwn(StopReason.Stopped)
        (ended as? FindStage.Active)?.partnerShare?.let { stopPartnerFind(it) }
        publish()
    }

    /** Asks the partner to stop its Find share [share] and refuses it here (owed and kept like "Stop seeing"). */
    private suspend fun stopPartnerFind(share: LocationId) {
        val wiped = lock.withLock {
            ensureBook()
            val current = tracker.current?.id == share
            tracker.stop(share)
            if (current) {
                partnerExpiry?.cancel()
                partnerEnded = PartnerView.Ended(StopReason.Stopped, byMe = true)
            }
            val until = until(clock.nowEpochMillis() + ShareLimits.FIND_MILLIS)
            recordStop(book.owing(LocationMessage.Stop(share, StopReason.Stopped), until).refusing(share))
            current
        }
        if (wiped) lines.add(SystemLines.LOCATION_PARTNER_ENDED)
        retryOwedStops(now = true)
    }

    /** This phone's own fix during Find each other: the guide's distance, direction and trend. */
    private suspend fun onOwnFindFix(point: GeoPoint) {
        lock.withLock {
            findOwnPoint = point
            refreshFindGuide()
        }
        publish()
    }

    /**
     * Distance and direction from this phone to the partner's Find share, and warmer or colder once the distance moved
     * by [FindGuide.TREND_METERS] since the last haptic. Under [lock]. O(1).
     */
    private fun refreshFindGuide() {
        val me = findOwnPoint ?: return
        val partner = tracker.current?.takeIf { it.id == findRules.partnerShare }?.point ?: return
        val distance = FindGuide.distance(me, partner)
        val trend = FindGuide.trend(findAnchor, distance)
        if (findAnchor == null || trend != FindTrend.Steady) findAnchor = distance
        if (trend != FindTrend.Steady) {
            findTrend = trend
            findReading++
        }
        findDistance = distance
        findBearing = FindGuide.bearing(me, partner)
    }

    private fun findView(): FindView? = when (val stage = findRules.stage) {
        is FindStage.Asking -> FindView(FindView.Stage.Asking)
        is FindStage.Asked -> FindView(FindView.Stage.Asked)
        is FindStage.Active -> FindView(
            stage = FindView.Stage.Active,
            endsAtMillis = own?.takeIf { it.mode == ShareMode.Find }?.endsAtMillis,
            distanceMeters = findDistance,
            bearingDegrees = findBearing,
            trend = findTrend,
            reading = findReading,
        )
        null -> if (findDeclined) FindView(FindView.Stage.Declined) else null
    }

    // ---- Pairing, grid and state -----------------------------------------------------------------------------------

    private suspend fun onPaired(now: Boolean?) {
        if (now == null) return
        val was = lock.withLock { pairedNow.also { pairedNow = now } }
        if (now) drainHeldMailbox()
        if (was && !now) {
            endOwn(StopReason.Unavailable)
            endInterrupted(StopReason.Unavailable)
            endFind(why = null)
            lock.withLock {
                heldMailbox.forEach { it.payload.fill(0) }
                heldMailbox.clear()
                reach.value = null
                tracker.wipe()
                partnerExpiry?.cancel()
                partnerEnded = null
                asking = null
                askAnswer = null
                incoming = null
                // Nothing is owed to, or refused from, a pairing that ended; what may still be retained on a broker
                // is still cleared (only topics, never a key).
                // Read later if it cannot be read now: only its owed clears are kept then (re-review L-a).
                if (!bookLoaded) resetPending = true
                recordStop(LedgerState(clears = book.clears))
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
            is LedgerRead.Loaded -> {
                // What this process kept in memory meanwhile (a stop, ended or refused shares) is merged in, and
                // written by the next tick (re-review L-a); after an unpairing only the owed clears stay.
                val disk = if (resetPending) LedgerState(clears = read.state.clears) else read.state
                book = disk.merged(book, stoppedIds)
                resetPending = false
            }
            LedgerRead.Damaged -> ledger.erase()
            LedgerRead.Unreadable -> {
                refreshBusy()
                return false
            }
        }
        bookLoaded = true
        book.refused.forEach { tracker.stop(it) }
        book.ended.forEach { tracker.stop(it.id) }
        // Clears an earlier process still owed are owed again (security re-review M1), whatever day they are from.
        if (book.clears.isNotEmpty() && mailbox != null) {
            mailbox.oweClears(ClearLedger.toPort(book.clears, clock.nowEpochMillis(), now()))
            mailboxRoute.owe()
        }
        refreshBusy()
        return true
    }

    /**
     * The partner's share [id] ended here (its Stop by either path, its expiry, or a new share replacing it): kept in
     * the ledger, bounded (security re-review M2). While the ledger cannot be read it is kept in memory and merged in
     * once it can. Under [lock].
     */
    private suspend fun noteEnded(id: LocationId) {
        if (book.hasEnded(id)) return
        val next = book.ending(id, clock.nowEpochMillis())
        if (!record(next) && !bookLoaded) {
            book = next
            ledgerSynced = false
        }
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
     * Keeps [state] for a stop, whatever happens (re-review M-A), and a write that fails erases what was kept, so an
     * older live mark never survives a stop. Over a ledger that cannot be read now:
     * - when the stop ends this phone's own share [own] (its live mark may be in that ledger), the ledger is erased
     *   first: the stop wins over keeping what cannot be read;
     * - otherwise (the partner's share, a lapse, an unpairing: no own live mark at stake) nothing is erased, since the
     *   ledger may hold owed clears and ended shares this process has not read (security re-review L-a); [state] waits
     *   in memory, is merged in once a read succeeds and is then written by the tick.
     * The in-process [stoppedIds] refuse the share either way. Under [lock].
     */
    private suspend fun recordStop(state: LedgerState, own: LocationId? = null) {
        book = state
        if (!ensureBook()) {
            if (own == null) {
                ledgerSynced = false
                refreshBusy()
                return
            }
            ledger.erase()
            bookLoaded = true
        }
        writeOrErase(book)
    }

    private suspend fun writeOrErase(state: LedgerState): Boolean {
        val kept = runCatching { ledger.write(state) }.getOrDefault(false)
        if (!kept) ledger.erase()
        ledgerSynced = kept
        refreshBusy()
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
            own = share?.let { ownView(it, now) },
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
            notice = notice,
            interrupted = interrupted?.let { InterruptedView(it.share.precision, it.share.endsAtMillis) },
            find = findView(),
            partnerMailbox = reach.value?.accepts == true,
        )
        refreshBusy()
    }

    /** The own share as shown: no coordinate, ever. */
    private fun ownView(share: OwnShare, now: Long): OwnView {
        val confirms = confirmDeadline < ownDeadline
        return OwnView(
            precision = share.precision,
            startedAtMillis = share.startedAtMillis,
            endsAtMillis = share.endsAtMillis,
            lowBattery = lowBattery,
            locationOff = locationOff,
            reaching = usableEpoch.value != null && presence.shown.value,
            canExtend = share.mode != ShareMode.Find &&
                share.endsAtMillis < share.startedAtMillis + ShareLimits.MAX_SHARE_MILLIS,
            viaMailbox = usableEpoch.value == null && mailboxReady.value && presence.shown.value,
            confirmByMillis = if (confirms) clock.nowEpochMillis() + (confirmDeadline - now) else null,
            confirmDue = confirms && confirmDeadline - now <= ShareLimits.REMIND_EVERY_MILLIS,
            mode = share.mode,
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
        const val LEDGER_RETRY_MIN_MILLIS = 1_000L
        const val LEDGER_RETRY_MAX_MILLIS = 60_000L
        const val STOP_RETRY_MIN_MILLIS = 1_000L
        const val STOP_RETRY_MAX_MILLIS = 32_000L
        const val HOLD_WINDOWS = 3
        const val OWED_GRACE_MILLIS = 10 * 60_000L
        const val STOPPED_MEMORY = 16
        const val SENT_MEMORY = 32

        /** Mailbox location messages kept while the pairing cannot be checked yet (ADR-117). */
        const val HELD_MAILBOX = 4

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
