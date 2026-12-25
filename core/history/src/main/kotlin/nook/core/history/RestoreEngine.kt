package nook.core.history

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.crypto.restore.RestoreTransferKeys
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreItem
import nook.core.protocol.history.RestoreMessage
import nook.core.protocol.history.RestoreScope
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.shared.SharedRestore
import nook.core.shared.SharedSyncPort
import nook.core.storage.StorageSession
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.RESTORE_NEWEST
import nook.core.storage.db.RestoreDao
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.RestoreRow
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.SystemLines
import nook.core.storage.db.TransferState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** What feature:chat links restore through: its own type, so injection tells it from shared sync and history. */
interface RestoreSyncPort : SharedSyncPort

/** What the restore screens show. Counts are not content. */
sealed interface RestoreStatus {
    data object None : RestoreStatus

    /**
     * Source: giving the history to the partner's new phone; while [servingUntil] is set it may also fetch restored
     * photos and files from this phone, which the person can stop (protocol review M7).
     */
    data class Giving(
        val sent: Long,
        val total: Long,
        val servingUntil: Long? = null,
        /** What this restore gives (ADR-103); [scopeOpen]: nothing went yet, so the person may still change it. */
        val scope: RestoreScope = RestoreScope.EVERYTHING,
        val scopeOpen: Boolean = false,
        /** A change of [scope] came after it was fixed and was not taken (security re-review L-4): say so. */
        val scopeRefused: Boolean = false,
    ) : RestoreStatus

    /**
     * Source: the security delay runs (FR-HIST-6, ADR-103); the transfer starts at [startsAt] (epoch milliseconds)
     * unless the person cancels. [scope] may still be changed: nothing was sent yet.
     */
    data class Waiting(val startsAt: Long, val scope: RestoreScope = RestoreScope.EVERYTHING) : RestoreStatus

    /**
     * Requester: receiving the history from the partner's phone; [scope] is what the partner chose to give, once it
     * said (ADR-103), and [collections] the shared collections it gives.
     */
    data class Receiving(
        val received: Long,
        val total: Long,
        val scope: RestoreScope? = null,
        val collections: Long = 0,
    ) : RestoreStatus

    /** Source: the partner's new phone may still fetch restored photos and files until [until] (ADR-073 item 6). */
    data class Serving(val until: Long) : RestoreStatus

    /**
     * Requester: [waiting] restored photos, videos, voice notes, files and stickers are still to fetch, [unaccepted]
     * of them until the person chooses (ADR-073 item 4); [bytes] is the size the source described.
     */
    data class MediaWaiting(val waiting: Long, val unaccepted: Long, val bytes: Long) : RestoreStatus
}

/** Where restore state and messages are read and written. STORAGE_LOCKED while locked; a throwing block rolls back. */
interface RestoreStore {
    suspend fun <T> transaction(block: (RestoreDao) -> T): Outcome<T>

    /** Seals a restore secret under the vault key, bound to [partner] (ADR-073 item 2); null while locked. */
    suspend fun sealSecret(partner: String, secret: ByteArray): ByteArray? = null

    /** The secret [sealSecret] sealed for [partner]; null while locked or on any change (fails closed). */
    suspend fun openSecret(partner: String, sealed: ByteArray): SecretBytes? = null
}

/** The encrypted database (SQLCipher through Room): one Room transaction per call, on the IO dispatcher. */
class RoomRestoreStore(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : RestoreStore {
    override suspend fun <T> transaction(block: (RestoreDao) -> T): Outcome<T> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val database = storage.database
            database.runInTransaction<T> { block(database.restoreDao()) }
        }
    }

    override suspend fun sealSecret(partner: String, secret: ByteArray): ByteArray? =
        session.withStorage { it.vault.sealRestoreSecret(partner, secret) }.flatten()

    override suspend fun openSecret(partner: String, sealed: ByteArray): SecretBytes? =
        session.withStorage { it.vault.openRestoreSecret(partner, sealed) }.flatten()

    private fun <T> Outcome<Outcome<T>>.flatten(): T? = ((this as? Outcome.Success)?.value as? Outcome.Success)?.value
}

/**
 * Partner-assisted restore (HISTORY_AND_RESTORE.md section 3, PROTOCOL.md section 16.2, ADR-072), carried by the chat
 * ratchet. The pairing coordinator records who restores from whom: the source (the phone that kept the history,
 * after its person approved with the device credential and the safety words) and the requester (the new phone that
 * joined with the restore code). This engine then moves the messages in rounds:
 * - the source sends Plan (the next page's sequence number), then pages newest first from its stored cursor, at
 *   most [RestoreLimits.WINDOW] unacknowledged; each Ack moves the cursor, so an interrupted restore resumes from the
 *   last committed page. With no Ack for [RestoreLimits.ACK_TIMEOUT_MILLIS] it starts a new round from the cursor;
 * - the requester imports each page in one transaction, idempotently by identifier, then acknowledges it; a page out
 *   of turn makes it wait for the next round's Plan;
 * - with nothing left below the cursor the source sends Done; the requester records "History restored" and answers
 *   Done, and the source then ends its side.
 * A link is bound to the partner identity it was opened with: once that changes (a restore's swap), the link is
 * ignored. A restore message from a partner neither side's state names is answered with Cancel (a stale restore
 * heals itself) or ignored. Only a malformed payload ends the chat session.
 *
 * Cost: per page, one primary-key range read of at most [RestoreLimits.READ_ROWS] rows on the source and one insert
 * of each row on the requester, O(k + s + log n) for k rows sent and s rows skipped. Memory: at most
 * [RestoreLimits.WINDOW] pages in flight.
 */
// The engine is the one place restore lives: its protocol steps, both roles on one single-writer loop, belong together.
@Suppress("TooManyFunctions", "LargeClass")
class RestoreEngine(
    private val store: RestoreStore,
    private val random: SecureRandomSource,
    private val clock: NookClock,
    private val scope: CoroutineScope,
    private val logger: NookLogger? = null,
    private val startDelayMillis: Long = RestoreLimits.START_DELAY_MILLIS,
    /** Shared collections (ADR-103); without it this phone keeps the hold, as before part 2c. */
    private val sharedRestore: SharedRestore? = null,
    /** Where "Cancel restore" is kept until this engine confirms it, readable while storage is locked (ADR-103). */
    private val cancelRequest: RestoreCancelRequest = MemoryRestoreCancelRequest(),
) : RestoreSyncPort, RestoreMediaGrant {
    private sealed interface Event {
        class Up(val link: SharedLink) : Event

        class Down(val epoch: Int) : Event

        class Inbound(val epoch: Int, val payload: ByteArray, val page: Boolean) : Event

        class Open(val epoch: Int) : Event

        /** The source's Ack watch fired; [progress] is the Ack count when it was set. */
        class Timeout(val epoch: Int, val progress: Long) : Event

        /** Chat says restore messages of this session may have been lost (protocol R1). */
        class Resync(val epoch: Int) : Event

        /** Requester: whether MediaDone is due (ADR-073 item 6), at open and then every minute while files wait. */
        class MediaCheck(val epoch: Int) : Event

        /** Requester: the person chose to restore every photo and file (ADR-073 item 4). */
        data object AcceptMedia : Event

        /** Source: the person stopped serving restored files before the grant ran out (ADR-073 item 6). */
        data object StopServing : Event

        /**
         * A call started or ended: pages wait while one is active (CALL_QUALITY.md principle 1, rule 16). Carries no
         * value: the actor reads the latest one, so signals that overtake each other never leave a stale state.
         */
        data object PauseChanged : Event

        data object Cancel : Event

        data object Refresh : Event

        /** Source: the security delay ended (ADR-103): the first round may start. */
        class Start(val epoch: Int) : Event

        /** Source: the person chose what to give (ADR-103). */
        class ChooseScope(val scope: RestoreScope) : Event

        /** The security delay chosen in Settings (ADR-103), for restores this phone helps from now on. */
        class ChooseDelay(val delay: RestoreDelay) : Event
    }

    /** The security delay of the restore this phone gives: when it ends, and whether it has (ADR-103 amendment). */
    private class Deadline(val startsAt: Long, val due: Boolean)

    /** One page sent and not yet acknowledged; a shared page carries the export [cursor] after it (ADR-103). */
    private class Sent(val seq: Long, val oldest: String, val count: Int, val cursor: String? = null)

    /** One session's restore; actor-confined. */
    private class Session(val link: SharedLink) {
        /** The Verified partner this link was opened with; a link outlives no swap (ADR-072 amendment item 15). */
        var partner: String? = null
        var opened = false
        var stopped = false
        var opener: Job? = null

        /** Source: the next sequence number, where the next page starts, and the pages awaiting Ack, in order. */
        var nextSeq = 0L
        var before: String? = null
        var exhausted = false
        val unacked = ArrayDeque<Sent>()

        /** Source: Acks accepted this session, the Ack watch, and the rounds started again after a silence. */
        var progress = 0L
        var watch: Job? = null
        var rounds = 0

        /** Requester: the sequence number expected next, and whether pages wait for the next round's Plan. */
        var expected = 0L
        var awaitingPlan = true

        /** A Cancel already answered a stale message this session. */
        var cancelSent = false

        /**
         * A Done already answered a Done this phone had no restore for (the answer to an earlier one was lost), and
         * how many such Done this session tried to answer: a locked read of the hold's word leaves it unanswered, at
         * most [RestoreLimits.DONE_ANSWERS] times (security review L-C).
         */
        var doneAnswered = false
        var doneAnswers = 0

        /** The partner announced restored media (Caps bit 21, ADR-073): pages may carry attachments and stickers. */
        val media = ProtocolFeatures.has(link.partnerFeatures, ProtocolFeatures.RESTORE_MEDIA)

        /** Source: MediaPlan went this session. Requester: the MediaDone check runs, and MediaDone went. */
        var mediaPlanned = false
        var mediaCheck: Job? = null
        var mediaDoneSent = false

        /** Both announced restored collections, scope and delay (Caps bit 29, ADR-103). */
        var shared = false

        /** Source: this round's scope, and the collection phase (its next export cursor, and whether it ended). */
        var scope = RestoreScope.EVERYTHING
        var sharedPhase = false
        var sharedNext: String? = null
        var sharedExhausted = false
        var sharedTotal = 0L

        /** Source: the timer to the end of the security delay, or to a start that storage refused. */
        var starter: Job? = null

        /**
         * Source: a round could not start because storage refused a read (locked): it is tried again on a timer, at
         * most [RestoreLimits.OPEN_ATTEMPTS] times in a row, and at the next unlock (security re-review L-3).
         */
        var startOwed = false
        var startRetries = 0

        /**
         * Source: Ack watches armed again because storage was locked when one ran out, in a row; past
         * [RestoreLimits.OPEN_ATTEMPTS] the next unlock's refresh starts the round instead (security review L-D).
         */
        var lockedWatches = 0

        /**
         * Source: the requester's word on its shared hold this session (ADR-103 amendment, security re-review L-2):
         * released, kept (an incomplete import), or not heard yet.
         */
        var partnerReleased: Boolean? = null
    }

    /** What ending the shared hold on this phone did. */
    private enum class Release {
        /** The hold is gone: shared sync runs again. */
        Released,

        /** The hold stays (an incomplete import, or no rank named): nothing is lost, and the restore may end. */
        Kept,

        /** Storage refused: try again later. */
        Later,
    }

    /** Source: how many messages a round with [scope] gives, counted for [media] (security re-review L-1). */
    private class GivingCount(val scope: RestoreScope, val media: Boolean, val total: Long)

    private val events = Channel<Event>(RestoreLimits.INBOX + RestoreLimits.WINDOW + EVENT_SLACK)
    private val pagesPending = AtomicInteger(0)
    private val othersPending = AtomicInteger(0)
    private val statusState = MutableStateFlow<RestoreStatus>(RestoreStatus.None)
    private val delayState = MutableStateFlow(RestoreDelay.None)
    private val delayChangeState = MutableStateFlow<RestoreDelayChange?>(null)
    private val knownState = MutableStateFlow(false)

    /**
     * "Cancel restore" requests made (a stored one counts once at start) and those the actor confirmed; while more were
     * made than confirmed, nothing but Cancel is sent and no round starts (ADR-103 amendment, security review H2).
     */
    private val cancelAsked = AtomicLong(if (cancelRequest.requested()) 1L else 0L)

    @Volatile
    private var cancelSettled = 0L
    private val cancelPendingState = MutableStateFlow(cancelAsked.get() > 0L)

    /** A cancel storage refused, or one kept from before a process death: tried again before every event. */
    private var cancelRetry = cancelAsked.get() > 0L

    /**
     * A cancelled requester's drop of its owner-written collections may be owed ([RestoreKeys.SHARED_KEEP_OWED],
     * ADR-103 amendment C7): looked at before the first event of this process, and tried again before every event
     * while storage refuses it.
     */
    private var keepRetry = sharedRestore != null
    private var session: Session? = null
    private var started = false

    /** A call is active: the source sends no pages, and the Ack watch counts no rounds, until it ends. */
    private var paused = false

    /** The latest call state from [pause], read by the actor (protocol re-review M1). */
    private val pauseWanted = AtomicBoolean(false)

    /**
     * Source: how many messages this restore sends (an O(n) count), for progress and Plan. Kept with the scope and the
     * media it counted, so a count made before the person narrowed the scope is never sent (security re-review L-1).
     */
    private var givingCount: GivingCount? = null

    /** Source: whether the last round's count includes attachments and stickers, as the partner's restore does. */
    private var givingMedia = false

    /** Source: a scope change came after the scope was fixed and was not taken (security re-review L-4). */
    private var scopeRefused = false

    private val grants = RestoreGrants(store, random, clock)
    private val mediaChangedFlow =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Restored files were imported, accepted or given up, or the grant serving them ended: the transfer engine looks
     * for work, shreds what was given up and stops a stream whose grant ended (ADR-073 items 3 and 6). Conflated: one
     * signal stands for any number of changes.
     */
    val mediaChanged: SharedFlow<Unit> = mediaChangedFlow.asSharedFlow()

    private val givenUpFlow =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Restored files were given up: the transfer engine shreds their partial files. Conflated. */
    val mediaGivenUp: SharedFlow<Unit> = givenUpFlow.asSharedFlow()

    /**
     * "Stop" was pressed while storage was locked: nothing is served meanwhile, and the grant ends as soon as storage
     * opens (security re-review L-E, protocol re-review 3: fail closed). Read by the transfer engine's loop too.
     */
    @Volatile
    private var stopOwed = false

    @Volatile
    private var alive = true

    @Volatile
    private var abandoned: Int? = null

    /** The restore in progress on this phone, for the screens. */
    val status: StateFlow<RestoreStatus> = statusState.asStateFlow()

    /** The security delay chosen in Settings (FR-HIST-6, ADR-103); None until storage was read. */
    val delay: StateFlow<RestoreDelay> = delayState.asStateFlow()

    /** A shorter delay chosen in Settings, waiting for the current one to pass first (ADR-103 amendment); or null. */
    val delayChange: StateFlow<RestoreDelayChange?> = delayChangeState.asStateFlow()

    /** Whether [status] was read from storage at least once in this process (false while it only holds the default). */
    val statusKnown: StateFlow<Boolean> = knownState.asStateFlow()

    /**
     * "Cancel restore" was asked for and not yet confirmed (storage was locked): nothing but Cancel is sent meanwhile,
     * and the restore ends at the next unlock (ADR-103 amendment).
     */
    val cancelPending: StateFlow<Boolean> = cancelPendingState.asStateFlow()

    /** Starts the actor. Call once. */
    fun start() {
        check(!started) { "Invariant: started once" }
        started = true
        scope.launch {
            try {
                for (event in events) safely { handle(event) }
            } finally {
                alive = false
            }
        }
    }

    /** Reads the stored state again (after unlock, or after the pairing coordinator recorded a restore). */
    fun refresh() {
        events.trySend(Event.Refresh)
    }

    /**
     * Either side ends the restore (ADR-072 item 11); what was imported stays. Never dropped: the request is kept
     * where a locked Nook can write it before this returns, and until the actor has ended the restore nothing but
     * Cancel is sent and no round starts, also after a process death (ADR-103 amendment, security review H2).
     */
    fun cancel() {
        cancelAsked.incrementAndGet()
        cancelRequest.request()
        cancelPendingState.value = true
        // A file being served stops at its next chunk now, not when storage takes the cancel (security re-review L-5).
        grants.interrupt()
        post(Event.Cancel)
    }

    private fun cancelOwed(): Boolean = cancelAsked.get() > cancelSettled

    /**
     * Pauses the pages while a call is active, so a restore never competes with call audio (CALL_QUALITY.md
     * principle 1, CLAUDE.md rule 16); Plan, Ack, Done and Cancel are a few bytes and still pass. Never dropped.
     */
    fun pause(paused: Boolean) {
        pauseWanted.set(paused)
        if (events.trySend(Event.PauseChanged).isFailure) scope.launch { events.send(Event.PauseChanged) }
    }

    /**
     * Requester: the person chose "Restore photos and files" (ADR-073 item 4): every restored item is accepted and
     * fetched, newest first, as the transfer engine finds time. Never dropped.
     */
    fun acceptAllMedia() = post(Event.AcceptMedia)

    /** Source: stop serving restored files now (ADR-073 item 6); the new phone shows what it did not fetch. */
    fun stopServing() = post(Event.StopServing)

    /**
     * Source: the person chose what to give (HISTORY_AND_RESTORE.md section 3 step 5, ADR-103). Taken only before the
     * first round sent anything (the scope is fixed then); the status shows whether it still may change. Never dropped.
     */
    fun chooseScope(scope: RestoreScope) = post(Event.ChooseScope(scope))

    /**
     * Settings: the security delay for restores this phone helps (ADR-103). A longer one counts at once; a shorter one
     * only after the current delay has passed ([delayChange]), so whoever can start a restore cannot switch the delay
     * off first. A restore whose start was already fixed keeps it. Never dropped.
     */
    fun chooseDelay(delay: RestoreDelay) = post(Event.ChooseDelay(delay))

    /** Never dropped, and a burst of taps launches nothing while the inbox has room (protocol review L9). */
    private fun post(event: Event) {
        if (events.trySend(event).isFailure) scope.launch { events.send(event) }
    }

    /**
     * Refused while a Stop or a "Cancel restore" waits for storage (fail closed, security re-review L-5); otherwise the
     * grant decides, within the scope it was opened for.
     */
    override suspend fun serve(messageId: String): RestoreAnswer =
        if (stopOwed || cancelOwed()) RestoreAnswer.Refused else grants.serve(messageId)

    override val generation: Long get() = grants.generation

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // ENGINEERING_STANDARDS 2.10: logged by code only; this session's restore stops, the next one resumes.
            logger?.debug(TAG, FAULT)
            session?.stopped = true
        }
    }

    // ---- Port (called by feature:chat) ------------------------------------------------------------------------------

    override fun linkUp(link: SharedLink) {
        if (events.trySend(Event.Up(link)).isFailure && alive) link.abort(security = false)
    }

    override fun linkDown(epoch: Int) {
        events.trySend(Event.Down(epoch))
    }

    /**
     * Always true. A page past the window is dropped: the requester sees the gap and waits for the source's next
     * round, which sends it again. Too many other waiting messages stop this session's restore; the next session
     * resumes from the cursor.
     */
    override fun receive(epoch: Int, payload: ByteArray): Boolean {
        if (!alive || abandoned == epoch) return true
        val page = RestoreCodec.isPage(payload.firstOrNull())
        val pending = if (page) pagesPending else othersPending
        val bound = if (page) RestoreLimits.WINDOW else RestoreLimits.INBOX
        val admitted = pending.incrementAndGet() <= bound &&
            events.trySend(Event.Inbound(epoch, payload, page)).isSuccess
        if (!admitted) {
            pending.decrementAndGet()
            if (!page || events.trySend(Event.Resync(epoch)).isFailure) abandoned = epoch
        }
        return true
    }

    /**
     * Messages may have been lost: the requester takes no page until the source's next round, which its Ack watch
     * starts (protocol R1); the restore goes on in this session.
     */
    override fun resync(epoch: Int) {
        if (events.trySend(Event.Resync(epoch)).isFailure) abandoned = epoch
    }

    // ---- Actor ------------------------------------------------------------------------------------------------------

    private suspend fun handle(event: Event) {
        // Any event after a Stop that storage refused tries the Stop again first; Refresh follows every unlock.
        if (stopOwed && transaction(grants::end) != null) {
            stopOwed = false
            mediaChangedFlow.tryEmit(Unit)
        }
        settleOwed()
        when (event) {
            is Event.Up -> onUp(event.link)
            is Event.Down -> session?.takeIf { it.link.epoch == event.epoch }?.let {
                close(it)
                session = null
            }
            is Event.Open -> current(event.epoch)?.let { open(it) }
            is Event.Timeout -> current(event.epoch)?.let { onTimeout(it, event.progress) }
            is Event.Inbound -> {
                (if (event.page) pagesPending else othersPending).decrementAndGet()
                current(event.epoch)?.let { onInbound(it, event.payload) }
            }
            is Event.Resync -> current(event.epoch)?.let { onResync(it) }
            is Event.MediaCheck -> current(event.epoch)?.let { checkMediaDone(it) }
            Event.AcceptMedia -> acceptMedia()
            Event.StopServing -> onStopServing()
            Event.PauseChanged -> onPause(pauseWanted.get())
            // In turn with the events before it; one storage refuses is tried again before every later event.
            Event.Cancel -> if (cancelOwed()) settleCancel()
            Event.Refresh -> onRefresh()
            is Event.Start -> {
                current(event.epoch)?.let { startOwed(it) }
                publish()
            }
            is Event.ChooseScope -> keepScope(event.scope)
            is Event.ChooseDelay -> keepDelay(event.delay)
        }
    }

    /** Storage was read again (after unlock): the status, and a round storage refused (security re-review L-3). */
    private suspend fun onRefresh() {
        publish()
        val owed = session?.takeIf { it.startOwed } ?: return
        current(owed.link.epoch)?.let { startOwed(it) }
    }

    /** A round that is due (the delay ended, or storage refused it before): started when this is the source. */
    private suspend fun startOwed(current: Session) {
        if (!current.opened) return
        when (role(current)) {
            Role.Source -> startRound(current)
            // Storage locked: tried again shortly. A partner that changed since the link opened ends the session.
            null -> if (partnerChanged(current)) current.stopped = true else retryStart(current)
            else -> current.startOwed = false
        }
    }

    /**
     * The Verified partner is no longer the one [current]'s link opened with (a re-pairing): nothing more goes to that
     * link (security review L-D). False while storage is locked.
     */
    private suspend fun partnerChanged(current: Session): Boolean {
        val opened = current.partner ?: return false
        return transaction { dao -> dao.verifiedPartner().let { it != null && it != opened } } == true
    }

    /**
     * Storage refused what a round needs before it starts (locked): it is tried again after
     * [RestoreLimits.OPEN_RETRY_MILLIS], at most [RestoreLimits.OPEN_ATTEMPTS] times in a row, and in any case at the
     * next unlock's refresh, so a locked read never stalls the restore until the next session (security re-review
     * L-3).
     */
    private fun retryStart(current: Session) {
        current.startOwed = true
        if (current.startRetries >= RestoreLimits.OPEN_ATTEMPTS) return
        current.startRetries++
        current.starter?.cancel()
        val epoch = current.link.epoch
        current.starter = scope.launch {
            delay(RestoreLimits.OPEN_RETRY_MILLIS)
            events.send(Event.Start(epoch))
        }
    }

    private suspend fun onUp(link: SharedLink) {
        session?.let(::close)
        val opened = Session(link)
        // The collection phase and scope (ADR-103) only with a partner that announced them this session.
        opened.shared = sharedRestore != null &&
            ProtocolFeatures.has(link.partnerFeatures, ProtocolFeatures.RESTORE_SHARED)
        session = opened
        opened.partner = transaction { it.verifiedPartner() }
        opened.opener = scope.launch {
            delay(startDelayMillis)
            // Storage may be locked when the session starts: try again a few times.
            repeat(RestoreLimits.OPEN_ATTEMPTS) {
                events.send(Event.Open(link.epoch))
                delay(RestoreLimits.OPEN_RETRY_MILLIS)
            }
        }
        publish()
    }

    private suspend fun onStopServing() {
        stopOwed = transaction(grants::end) == null
        // Not committed: a file being served stops anyway, and no Request is served until it is.
        if (stopOwed) grants.interrupt()
        // The transfer engine stops a file being served now, not at its end (security review M2).
        mediaChangedFlow.tryEmit(Unit)
        publish()
    }

    /**
     * A longer delay (or the same one) counts at once and drops a pending decrease. A shorter one waits as long as the
     * delay it replaces, counted as real time (security review M4); a pending decrease keeps the time it waited.
     */
    private suspend fun keepDelay(chosen: RestoreDelay) {
        transaction { dao ->
            val current = effectiveDelay(dao)
            if (chosen.hours >= current.hours) {
                dao.putSetting(SettingEntity(RestoreKeys.DELAY, chosen.name))
                dao.deleteSettings(DELAY_PENDING_KEYS)
            } else {
                dao.putSetting(SettingEntity(RestoreKeys.DELAY_PENDING, chosen.name))
                if (RestoreWait.decode(dao.setting(RestoreKeys.DELAY_PENDING_WAIT)) == null) {
                    val wait = RestoreWait.start(current.millis, clock.bootElapsedMillis(), clock.nowEpochMillis())
                    dao.putSetting(SettingEntity(RestoreKeys.DELAY_PENDING_WAIT, wait.encode()))
                }
            }
        } ?: return
        publish()
    }

    /**
     * The delay chosen in Settings, with a pending decrease applied once the delay before it has passed (ADR-103
     * amendment). A damaged pending record is dropped: the longer delay stays. In the caller's transaction, O(1).
     */
    private fun effectiveDelay(dao: RestoreDao): RestoreDelay {
        val chosen = RestoreDelay.of(dao.setting(RestoreKeys.DELAY))
        val pendingText = dao.setting(RestoreKeys.DELAY_PENDING) ?: return chosen
        val pending = RestoreDelay.entries.firstOrNull { it.name == pendingText }
        val wait = RestoreWait.decode(dao.setting(RestoreKeys.DELAY_PENDING_WAIT))
            ?.advance(clock.bootElapsedMillis(), clock.nowEpochMillis())
        if (pending == null || wait == null || pending.hours >= chosen.hours) {
            dao.deleteSettings(DELAY_PENDING_KEYS)
            return chosen
        }
        if (!wait.done) {
            dao.putSetting(SettingEntity(RestoreKeys.DELAY_PENDING_WAIT, wait.encode()))
            return chosen
        }
        dao.putSetting(SettingEntity(RestoreKeys.DELAY, pending.name))
        dao.deleteSettings(DELAY_PENDING_KEYS)
        return pending
    }

    /** The pending decrease, for Settings: what it becomes, and about when (epoch milliseconds). */
    private fun delayChange(dao: RestoreDao): RestoreDelayChange? {
        val pending = RestoreDelay.entries.firstOrNull { it.name == dao.setting(RestoreKeys.DELAY_PENDING) }
        val wait = RestoreWait.decode(dao.setting(RestoreKeys.DELAY_PENDING_WAIT))
        if (pending == null || wait == null) return null
        return RestoreDelayChange(pending, clock.nowEpochMillis() + wait.remaining)
    }

    private suspend fun acceptMedia() {
        val accepted = transaction { it.acceptRestored() } ?: return
        if (accepted > 0) mediaChangedFlow.tryEmit(Unit)
        publish()
    }

    /**
     * Requester: once no restored file waits (fetched, failed or given up), MediaDone tells the source its grant can
     * end (ADR-073 item 6). Checked at open and every [RestoreLimits.MEDIA_CHECK_MILLIS]; an unsent one goes next time.
     */
    private suspend fun checkMediaDone(current: Session) {
        // Storage refused the read: looked at again in a minute, so neither MediaDone nor the horizon is lost.
        val due = transaction(::mediaDue) ?: return armMediaCheck(current)
        // Fetched and failed files change the banner's counts: it follows them at each check.
        publish()
        if (due.gaveUp) {
            // The transfer engine stops and shreds what it held of the given-up files.
            mediaChangedFlow.tryEmit(Unit)
            givenUpFlow.tryEmit(Unit)
        }
        when {
            !due.pending -> current.mediaCheck?.cancel()
            // Pages still bring files, or files still wait: looked at again in a minute (the horizon too).
            due.waiting -> armMediaCheck(current)
            // Only to a partner that announced restored media this session (PROTOCOL.md section 10; review M2).
            !current.media || current.mediaDoneSent -> current.mediaCheck?.cancel()
            else -> sendMediaDone(current, due.items)
        }
    }

    /** What the MediaDone check found, with what nobody chose given up past the horizon. */
    private class MediaDue(val pending: Boolean, val waiting: Boolean, val items: Long, val gaveUp: Boolean)

    private fun mediaDue(dao: RestoreDao): MediaDue {
        val pending = dao.setting(RestoreKeys.MEDIA_PENDING) != null
        val until = dao.setting(RestoreKeys.REQUESTER_MEDIA_UNTIL)?.toLongOrNull()
        // Past the source's grant nothing more arrives: every restored file still waiting is given up, and says so.
        val gaveUp = pending && until != null && until <= clock.nowEpochMillis() &&
            dao.giveUpRestored(ErrorCode.MEDIA_FILE_UNAVAILABLE.stableId) > 0
        // MediaDone waits for the text restore (its pages still bring files) and for every file to settle.
        val waiting = dao.setting(RestoreKeys.REQUESTER) != null || dao.restoredWaiting() > 0
        val items = dao.setting(RestoreKeys.REQUESTER_MEDIA_ITEMS)?.toLongOrNull() ?: 0L
        return MediaDue(pending, waiting, items, gaveUp)
    }

    /**
     * Once a session, in up to [RestoreLimits.MEDIA_DONE_SESSIONS] sessions: a MediaDone handed to a link that then
     * drops is lost, and it is idempotent at the source (protocol review M3).
     */
    private suspend fun sendMediaDone(current: Session, items: Long) {
        if (!send(current, RestoreMessage.MediaDone(items.coerceIn(0, RestoreCodec.MAX_COUNT)))) {
            armMediaCheck(current)
            return
        }
        current.mediaDoneSent = true
        current.mediaCheck?.cancel()
        transaction { dao ->
            val sent = (dao.setting(RestoreKeys.MEDIA_DONE_SENT)?.toIntOrNull() ?: 0) + 1
            if (sent >= RestoreLimits.MEDIA_DONE_SESSIONS) {
                dao.deleteSettings(RestoreKeys.REQUESTER_MEDIA)
            } else {
                dao.putSetting(SettingEntity(RestoreKeys.MEDIA_DONE_SENT, sent.toString()))
            }
        }
        publish()
    }

    private fun armMediaCheck(current: Session) {
        current.mediaCheck?.cancel()
        val epoch = current.link.epoch
        current.mediaCheck = scope.launch {
            delay(RestoreLimits.MEDIA_CHECK_MILLIS)
            events.send(Event.MediaCheck(epoch))
        }
    }

    /**
     * Messages may have been lost. The requester takes no page until the next Plan; an opened source starts that round
     * at once, counted as a round, instead of waiting for its Ack watch.
     */
    private suspend fun onResync(current: Session) {
        current.awaitingPlan = true
        if (!current.opened || paused || role(current) != Role.Source) return
        if (++current.rounds > RestoreLimits.MAX_ROUNDS) {
            current.stopped = true
            return
        }
        startRound(current)
    }

    private suspend fun onPause(next: Boolean) {
        if (paused == next) return
        paused = next
        val resumed = session?.takeIf { !next && it.opened && !it.stopped && abandoned != it.link.epoch } ?: return
        if (role(resumed) == Role.Source) pump(resumed)
    }

    private fun close(ended: Session) {
        ended.starter?.cancel()
        ended.opener?.cancel()
        ended.watch?.cancel()
        ended.mediaCheck?.cancel()
    }

    private fun current(epoch: Int): Session? =
        session?.takeIf { it.link.epoch == epoch && !it.stopped && abandoned != epoch }

    /** The role this phone's stored state gives it with the current Verified partner. */
    private enum class Role { None, Source, Requester }

    /**
     * The role, or null when storage is locked or the partner changed since [current]'s link opened: such a link
     * belongs to an identity that is no longer the partner, and nothing is sent to it or taken from it.
     */
    private suspend fun role(current: Session): Role? {
        val (partner, source, requester) = transaction { dao ->
            Triple(dao.verifiedPartner(), dao.setting(RestoreKeys.SOURCE), dao.setting(RestoreKeys.REQUESTER))
        } ?: return null
        if (current.partner == null) current.partner = partner
        return when {
            partner == null -> Role.None
            partner != current.partner -> null
            partner == source -> Role.Source
            partner == requester -> Role.Requester
            else -> Role.None
        }
    }

    /** Once per session: a Cancel owed from an earlier session goes first; the source then starts its first round. */
    private suspend fun open(current: Session) {
        if (current.opened) return
        val role = role(current) ?: return
        val owed = transaction { it.setting(RestoreKeys.CANCEL_OWED) != null } ?: return
        current.opened = true
        current.opener?.cancel()
        if (owed && send(current, RestoreMessage.Cancel)) {
            transaction { it.deleteSettings(listOf(RestoreKeys.CANCEL_OWED)) }
        }
        // A grant past its time ends here, whatever else this session does (ADR-073 item 6).
        transaction { grants.expire(it, current.partner) }
        if (role == Role.Source) {
            // Owner-written features decide again before anything is exported (ADR-103 amendment C8).
            sharedRestore?.started()
            startRound(current)
        }
        checkMediaDone(current)
    }

    private suspend fun onInbound(current: Session, payload: ByteArray) {
        val message = when (val decoded = RestoreCodec.decode(payload)) {
            is Outcome.Failure -> {
                // Authenticated by the ratchet, yet not a restore message: only a broken or hostile peer sends it.
                current.stopped = true
                current.link.abort(security = true)
                return
            }
            is Outcome.Success -> decoded.value
        }
        val role = role(current) ?: return
        when (message) {
            is RestoreMessage.Ack -> if (role == Role.Source) onAck(current, message) else stale(current)
            // A Plan carries nothing: one this phone has no restore for needs no answer (the Done after it does).
            is RestoreMessage.Plan -> if (role == Role.Requester) onPlan(current, message)
            is RestoreMessage.Page -> if (role == Role.Requester) onPage(current, message) else stale(current)
            is RestoreMessage.Done -> when (role) {
                Role.Requester -> onDone(current, message)
                // The requester's answer to Done: it holds everything, so this side ends too.
                Role.Source -> if (finished(current)) finishSource(current)
                // Finished here already, but the source never got the answer: answer once per session.
                Role.None -> answerDone(current, message)
            }
            RestoreMessage.Cancel -> if (role != Role.None) cancelLocal(send = false)
            // Both only from a partner that announced restored media this session (protocol review M2).
            is RestoreMessage.MediaPlan -> if (role == Role.Requester && current.media) onMediaPlan(message)
            // The new phone holds or gave up every restored file: the grant serving it ends, whatever the role now.
            is RestoreMessage.MediaDone -> if (current.media) {
                transaction { dao -> if (dao.setting(RestoreKeys.MEDIA_PARTNER) == current.partner) grants.end(dao) }
                mediaChangedFlow.tryEmit(Unit)
                publish()
            }
            is RestoreMessage.SharedAck, is RestoreMessage.SharedPlan, is RestoreMessage.SharedPage,
            is RestoreMessage.SharedDone, is RestoreMessage.Scope, is RestoreMessage.SharedReleased ->
                onSharedInbound(current, role, message)
        }
    }

    /** Finished here already, but the source never got the answer: answered once per session. */
    private suspend fun answerDone(current: Session, done: RestoreMessage.Done) {
        if (current.doneAnswered || current.doneAnswers >= RestoreLimits.DONE_ANSWERS) return
        current.doneAnswers++
        // The source releases its hold only on this phone's word, which may have been lost with the Done. A locked
        // read sends neither, so the source's next round asks again (security review L-C).
        val word = if (current.shared) releasedWord() ?: return else null
        current.doneAnswered = true
        word?.let { send(current, RestoreMessage.SharedReleased(it)) }
        send(current, RestoreMessage.Done(done.messages))
    }

    /** A phone whose restore ended: whether its shared hold is gone, as the source needs to hear; null when locked. */
    private suspend fun releasedWord(): Boolean? =
        (sharedRestore?.held() as? Outcome.Success)?.value?.let { held -> !held }

    /** The collection phase and scope (ADR-103): only between phones that both announced bit 29. */
    private suspend fun onSharedInbound(current: Session, role: Role, message: RestoreMessage) {
        when (message) {
            is RestoreMessage.SharedAck -> when {
                role == Role.Source -> if (current.shared) onSharedAck(current, message)
                else -> stale(current)
            }
            is RestoreMessage.SharedPage -> when {
                role == Role.Requester -> if (current.shared) onSharedPage(current, message)
                else -> stale(current)
            }
            // The requester's word on its hold, heard before its Done (security re-review L-2); carries nothing else.
            is RestoreMessage.SharedReleased -> if (role == Role.Source && current.shared) {
                current.partnerReleased = message.released
            }
            else -> if (role == Role.Requester && current.shared) {
                when (message) {
                    is RestoreMessage.SharedPlan -> onSharedPlan(current, message)
                    is RestoreMessage.SharedDone -> onSharedDone()
                    is RestoreMessage.Scope -> onScope(message.scope)
                    else -> Unit
                }
            }
        }
    }

    /** Requester: the source described its restored files; MediaDone is owed once none of them waits. */
    private suspend fun onMediaPlan(plan: RestoreMessage.MediaPlan) {
        transaction { dao ->
            dao.putSetting(SettingEntity(RestoreKeys.REQUESTER_MEDIA_ITEMS, plan.items.toString()))
            dao.putSetting(SettingEntity(RestoreKeys.REQUESTER_MEDIA_BYTES, plan.bytes.toString()))
            markMediaPending(dao)
        }
        publish()
    }

    /** Restored files may come: MediaDone is owed, and the horizon starts if it has not. */
    private fun markMediaPending(dao: RestoreDao) {
        dao.putSetting(SettingEntity(RestoreKeys.MEDIA_PENDING, "1"))
        // The source's grant runs from the swap, which was before now: this horizon is never earlier than its end.
        if (dao.setting(RestoreKeys.REQUESTER_MEDIA_UNTIL) == null) {
            val until = clock.nowEpochMillis() + RestoreLimits.MEDIA_GRANT_MILLIS
            dao.putSetting(SettingEntity(RestoreKeys.REQUESTER_MEDIA_UNTIL, until.toString()))
        }
    }

    /** A restore message this phone has no state for: the partner's restore is stale, so it is told once. */
    private suspend fun stale(current: Session) {
        if (current.cancelSent) return
        current.cancelSent = true
        send(current, RestoreMessage.Cancel)
    }

    // ---- Source -----------------------------------------------------------------------------------------------------

    /**
     * A round: from the stored cursor, Plan and pages, or Done straight away when nothing is left (the answer to an
     * earlier Done was lost). The Ack watch starts a new round if the requester goes quiet.
     */
    private suspend fun startRound(current: Session) {
        current.unacked.clear()
        current.exhausted = false
        current.sharedPhase = false
        current.sharedExhausted = false
        // The security delay (FR-HIST-6, ADR-103): nothing goes before the stored deadline, whatever the rounds.
        if (!due(current)) return
        current.startOwed = false
        current.startRetries = 0
        current.lockedWatches = 0
        watch(current)
        // The scope is fixed in the transaction before the round's first message, so no later choice applies to a
        // transfer already under way (security review H1). Storage refused: nothing goes, and the watch tries again
        // (never Everything by default, security review M3).
        current.scope = transaction { dao ->
            dao.putSetting(SettingEntity(RestoreKeys.SOURCE_SCOPE_LOCKED, "1"))
            RestoreScopes.stored(dao.setting(RestoreKeys.SOURCE_SCOPE))
        } ?: return
        // The banner offers no change from now on (security re-review L-4).
        publish()
        // The requester learns what it receives before anything else of the round.
        if (current.shared && !send(current, RestoreMessage.Scope(current.scope))) return
        messageRound(current)
    }

    /** The message part of a round: Plan and pages from the stored cursor, or the next phase when none is left. */
    private suspend fun messageRound(current: Session) {
        val stored = transaction { it.setting(RestoreKeys.SOURCE_CURSOR) ?: RESTORE_NEWEST } ?: return
        val before = cursorFor(stored, rowsMedia(current))
        current.before = before
        val remaining = transaction { it.restorable(before, 1, rowsMedia(current)).isNotEmpty() } ?: return
        if (!remaining) {
            current.exhausted = true
            afterMessages(current)
            return
        }
        // Restored media needs the grant its keys derive from (ADR-073 item 2), and only while pages remain, so a
        // grant that ended is never opened again by a round with nothing left (protocol review M1). The watch tries
        // again if storage is locked. A scope without photos, files and stickers opens no grant at all.
        if (rowsMedia(current) && !current.mediaPlanned && !planMedia(current)) return
        givingMedia = rowsMedia(current)
        val total = transaction { givingTotal(it, current.scope, givingMedia) } ?: return
        val plan = RestoreMessage.Plan(total.coerceAtMost(RestoreCodec.MAX_COUNT), current.nextSeq)
        if (!send(current, plan)) return
        pump(current)
    }

    /**
     * Once a session: with restored files to offer, the grant they derive from is opened and MediaPlan describes them
     * (ADR-073 items 2 and 3). A history without any opens no grant and sends nothing. False when it must wait (locked
     * storage, a busy link): the round then waits for the watch.
     */
    private suspend fun planMedia(current: Session): Boolean {
        val partner = current.partner ?: return false
        // Only what the scope gives: MediaPlan never describes files or stickers the person chose not to give, and
        // without any in scope no grant opens (security review L3).
        val scope = current.scope
        val totals = transaction {
            it.restorableMediaIn(true, scope.media, scope.stickers, scope.from ?: 0L, scope.to ?: Long.MAX_VALUE)
        } ?: return false
        if (totals.items > 0) {
            when (grants.ensure(partner, scope)) {
                GrantOpen.Later -> return false
                // Stopped or done for this restore: the items still go, without keys, as files no longer served.
                GrantOpen.Ended -> return true.also { current.mediaPlanned = true }
                GrantOpen.Live -> Unit
            }
            val mediaPlan = RestoreMessage.MediaPlan(
                totals.items.coerceIn(0, RestoreCodec.MAX_COUNT),
                totals.bytes.coerceIn(0, RestoreCodec.MAX_BYTES),
            )
            if (!send(current, mediaPlan)) return false
        }
        current.mediaPlanned = true
        return true
    }

    /**
     * Where a round starts. A cursor stored by a text-only round (an older partner, or a build before restored media)
     * skipped every attachment above it: a media round starts again from the newest, and the requester takes only
     * what it does not hold. A media round's cursor is tagged so.
     */
    private fun cursorFor(stored: String, media: Boolean): String = when {
        stored == RESTORE_NEWEST -> RESTORE_NEWEST
        stored.startsWith(MEDIA_CURSOR) -> stored.removePrefix(MEDIA_CURSOR)
        media -> RESTORE_NEWEST
        else -> stored
    }

    /** Arms the Ack watch for the progress made so far. */
    private fun watch(current: Session) {
        current.watch?.cancel()
        val epoch = current.link.epoch
        val progress = current.progress
        current.watch = scope.launch {
            delay(RestoreLimits.ACK_TIMEOUT_MILLIS)
            events.send(Event.Timeout(epoch, progress))
        }
    }

    /**
     * No Ack since the watch was armed: start a new round from the cursor, a bounded number of times a session. While
     * paused for a call nothing is sent, so the silence is expected and counts no round.
     */
    private suspend fun onTimeout(current: Session, progress: Long) {
        // Storage locked: the watch looks again later rather than ending the rounds for the session (re-review L-3).
        val role = role(current) ?: return lockedTimeout(current)
        current.lockedWatches = 0
        if (role != Role.Source) return
        if (paused || current.progress != progress) return watch(current)
        if (++current.rounds > RestoreLimits.MAX_ROUNDS) {
            current.stopped = true
            return
        }
        startRound(current)
    }

    /**
     * An Ack watch ran out while the role could not be read: the partner changed (the session ends), or storage is
     * locked (the watch is armed again, at most [RestoreLimits.OPEN_ATTEMPTS] times in a row; then the next unlock's
     * refresh starts the round), so a long lock never re-arms it forever (security review L-D).
     */
    private suspend fun lockedTimeout(current: Session) {
        if (partnerChanged(current)) {
            current.stopped = true
            return
        }
        if (++current.lockedWatches > RestoreLimits.OPEN_ATTEMPTS) {
            current.startOwed = true
            return
        }
        watch(current)
    }

    /**
     * Sends pages while fewer than [RestoreLimits.WINDOW] wait for Ack, and no call is active; Done once everything was
     * acknowledged.
     */
    private suspend fun pump(current: Session) {
        if (current.sharedPhase) return pumpShared(current)
        while (mayPage(current)) {
            val before = current.before ?: return
            val marker = transaction(::readMarker) ?: return
            val rows = transaction { it.restorable(before, RestoreLimits.READ_ROWS, rowsMedia(current)) } ?: return
            if (rows.isEmpty()) current.exhausted = true else if (!sendPage(current, rows, marker)) return
        }
        if (current.exhausted && current.unacked.isEmpty()) afterMessages(current)
    }

    /** Whether this round's pages carry attachments and stickers: the partner takes them and the scope gives some. */
    private fun rowsMedia(current: Session): Boolean = current.media && (current.scope.media || current.scope.stickers)

    /**
     * Every message page was acknowledged: the collection phase follows when both phones announced it and the scope
     * gives collections (ADR-103); then SharedDone and Done. Without the phase, Done alone, and the hold stays.
     */
    private suspend fun afterMessages(current: Session) {
        when {
            !current.shared -> sendDone(current)
            current.scope.collections -> startShared(current)
            else -> sendDone(current)
        }
    }

    /** Whether the requester holds everything this round gives, so its answer to Done ends the source's side. */
    private fun finished(current: Session): Boolean = current.unacked.isEmpty() &&
        if (current.shared && current.scope.collections) current.sharedExhausted else current.exhausted

    // ---- Source: shared collections (ADR-103) -----------------------------------------------------------------------

    /** A collection phase round: SharedPlan, then pages from the acknowledged export cursor. */
    private suspend fun startShared(current: Session) {
        val restore = sharedRestore ?: return sendDone(current)
        val total = (restore.collections() as? Outcome.Success)?.value ?: return
        val rank = (restore.rank() as? Outcome.Success)?.value ?: return
        val stored = transaction { it.setting(RestoreKeys.SOURCE_SHARED_CURSOR).orEmpty() } ?: return
        current.sharedPhase = true
        current.sharedExhausted = false
        current.sharedNext = stored.ifEmpty { null }
        current.sharedTotal = total.coerceAtMost(RestoreCodec.MAX_COUNT)
        // The requester's tie-break rank is the opposite of this phone's, so both order equal clocks alike.
        if (!send(current, RestoreMessage.SharedPlan(current.sharedTotal, 1 - rank, current.nextSeq))) return
        pumpShared(current)
    }

    /** Sends export pages while fewer than [RestoreLimits.WINDOW] wait for SharedAck, and no call is active. */
    private suspend fun pumpShared(current: Session) {
        val restore = sharedRestore ?: return
        while (mayShare(current)) {
            val page = (restore.export(current.sharedNext) as? Outcome.Success)?.value ?: return
            if (page.records.isNotEmpty()) {
                val seq = current.nextSeq++
                if (!send(current, RestoreMessage.SharedPage(seq, page.records))) {
                    current.nextSeq = seq
                    return
                }
                current.unacked.addLast(Sent(seq, "", page.records.size, page.next))
            }
            current.sharedNext = page.next
            if (page.done) current.sharedExhausted = true
        }
        if (current.sharedExhausted && current.unacked.isEmpty()) {
            // An empty last page acknowledges nothing: the end is stored here (idempotent).
            transaction { it.putSetting(SettingEntity(RestoreKeys.SOURCE_SHARED_CURSOR, SHARED_END)) } ?: return
            if (!send(current, RestoreMessage.SharedDone(current.sharedTotal))) return
            sendDone(current)
        }
    }

    private fun mayShare(current: Session): Boolean =
        !paused && !current.stopped && !current.sharedExhausted && current.unacked.size < RestoreLimits.WINDOW

    private suspend fun onSharedAck(current: Session, ack: RestoreMessage.SharedAck) {
        val head = current.unacked.firstOrNull()
        if (!current.sharedPhase || head == null || ack.seq < head.seq) return
        val cursor = head.cursor
        if (head.seq != ack.seq || cursor == null) {
            current.stopped = true
            return
        }
        current.unacked.removeFirst()
        if (transaction { it.putSetting(SettingEntity(RestoreKeys.SOURCE_SHARED_CURSOR, cursor)) } == null) {
            current.stopped = true
            return
        }
        current.progress++
        current.rounds = 0
        watch(current)
        pumpShared(current)
    }

    // ---- Source: scope and security delay (ADR-103) -----------------------------------------------------------------

    /**
     * Whether the security delay is over, and no cancel is owed. The deadline is fixed the first time the restore is
     * looked at (the delay chosen in Settings then), so a process death or a changed setting never moves it; until it
     * passes, a timer starts the round and nothing is sent.
     */
    private suspend fun due(current: Session): Boolean {
        if (cancelOwed()) return false
        // Storage refused the read: tried again, never left until the next session (security re-review L-3).
        val deadline = transaction(::deadline) ?: return false.also { retryStart(current) }
        if (deadline.due) return true
        current.startOwed = false
        // Not due means the wall deadline is ahead (it is never before the real time still to wait).
        val wait = (deadline.startsAt - clock.nowEpochMillis()).coerceAtLeast(1L)
        current.watch?.cancel()
        current.starter?.cancel()
        val epoch = current.link.epoch
        current.starter = scope.launch {
            delay(wait)
            events.send(Event.Start(epoch))
        }
        publish()
        return false
    }

    /**
     * The security delay (ADR-103 amendment, security review M4): due once both the stored wall-clock deadline has
     * passed and the delay was waited in real time ([RestoreWait]: the boot clock, never faster than the wall clock),
     * so neither moving the clock forward nor a reboot shortens it. Fixed at the first look with the delay chosen then
     * (a pending decrease counts only once it took effect); the deadline shown only ever moves later. A stored deadline
     * without its wait (a damaged record) waits again what it still names, at most a day. In the caller's
     * transaction, O(1).
     */
    private fun deadline(dao: RestoreDao): Deadline {
        val wall = clock.nowEpochMillis()
        val boot = clock.bootElapsedMillis()
        val stored = dao.setting(RestoreKeys.SOURCE_START_AT)?.toLongOrNull()
        val wait = when (stored) {
            null -> RestoreWait.start(effectiveDelay(dao).millis, boot, wall)
            else -> RestoreWait.decode(dao.setting(RestoreKeys.SOURCE_WAIT))?.advance(boot, wall)
                ?: RestoreWait.start((stored - wall).coerceIn(0L, RestoreDelay.OneDay.millis), boot, wall)
        }
        val startsAt = maxOf(stored ?: Long.MIN_VALUE, wall + wait.remaining)
        val due = wait.done && wall >= startsAt
        // Once due it stays due: nothing more to count, so nothing is written again.
        if (!due || stored == null) {
            dao.putSetting(SettingEntity(RestoreKeys.SOURCE_START_AT, startsAt.toString()))
            dao.putSetting(SettingEntity(RestoreKeys.SOURCE_WAIT, wait.encode()))
        }
        return Deadline(startsAt, due)
    }

    /**
     * The person chose what to give. Kept only while this phone gives a restore and nothing went yet: once the first
     * round fixed the scope (before its first message), a choice is refused and the status says so.
     */
    private suspend fun keepScope(chosen: RestoreScope) {
        val refused = transaction { dao ->
            val giving = dao.setting(RestoreKeys.SOURCE) == dao.verifiedPartner()
            if (giving && scopeOpen(dao)) {
                dao.putSetting(SettingEntity(RestoreKeys.SOURCE_SCOPE, RestoreScopes.encode(chosen)))
            }
            // Refused only when a restore is given and its scope is fixed: the banner says the change was not taken.
            giving && dao.setting(RestoreKeys.SOURCE) != null && !scopeOpen(dao)
        }
        if (refused == true) scopeRefused = true
        publish()
    }

    private fun scopeOpen(dao: RestoreDao): Boolean = dao.setting(RestoreKeys.SOURCE) != null &&
        dao.setting(RestoreKeys.SOURCE_SCOPE_LOCKED) == null &&
        dao.setting(RestoreKeys.SOURCE_CURSOR) == null && dao.setting(RestoreKeys.SOURCE_SHARED_CURSOR) == null

    /**
     * How many messages a round with [scope] gives: text in its dates, with photos, videos, voice notes and files, and
     * stickers, when [media] carries them and the scope gives them. Plan never counts what the person kept back.
     * O(n), once per restore.
     */
    private fun countIn(dao: RestoreDao, scope: RestoreScope, media: Boolean): Long =
        dao.restorableCountIn(media, scope.media, scope.stickers, scope.from ?: 0L, scope.to ?: Long.MAX_VALUE)

    /**
     * [countIn], counted again whenever the scope or the media it counts differ from the kept count (security
     * re-review L-1): O(1) when they match, else O(n). In the caller's transaction.
     */
    private fun givingTotal(dao: RestoreDao, scope: RestoreScope, media: Boolean): Long {
        givingCount?.takeIf { it.scope == scope && it.media == media }?.let { return it.total }
        return countIn(dao, scope, media).also { givingCount = GivingCount(scope, media, it) }
    }

    private fun mayPage(current: Session): Boolean =
        !paused && !current.stopped && !current.exhausted && current.unacked.size < RestoreLimits.WINDOW

    /**
     * Where the source had read up to: chat's read position was reset by the swap, so the one saved then counts, and
     * so does any reading since (ADR-072 amendment item 16).
     */
    private fun readMarker(dao: RestoreDao): String = maxOf(
        dao.setting(RestoreKeys.SOURCE_READ_MARKER).orEmpty(),
        dao.setting(ChatSettingKeys.READ_MARKER).orEmpty(),
    )

    private suspend fun sendDone(current: Session) {
        val sent = transaction { it.setting(RestoreKeys.SOURCE_SENT)?.toLongOrNull() ?: 0L } ?: return
        send(current, RestoreMessage.Done(sent.coerceAtMost(RestoreCodec.MAX_COUNT)))
    }

    /** Sends the next page cut from [rows] and moves past it. False when the send failed (the watch starts over). */
    private suspend fun sendPage(current: Session, rows: List<RestoreRow>, marker: String): Boolean {
        // The restore secret is open only while this page's keys are derived (ADR-073 item 2).
        val partner = current.partner?.takeIf { rowsMedia(current) }
        val secret = partner?.let { grants.secret(it) }
        // A grant that lives but whose secret did not open (storage just locked) must not send held files keyless:
        // the requester would mark them lost for good (protocol review M9). The watch sends the page again.
        if (partner != null && secret == null && transaction { grants.until(it, partner) != null } != false) {
            return false
        }
        val items = try {
            pageOf(rows, marker, secret, current.scope)
        } finally {
            secret?.close()
        }
        val from = current.before
        // Rows too large for any page (never written by Nook) are passed over, not sent.
        current.before = items.lastOrNull()?.id?.text ?: rows.last().id
        if (items.isEmpty()) return true
        val seq = current.nextSeq++
        if (!send(current, RestoreMessage.Page(seq, items))) {
            // Never sent: the same page, with the same number, goes next (protocol re-review, low 2).
            current.before = from
            current.nextSeq = seq
            return false
        }
        current.unacked.addLast(Sent(seq, items.last().id.text, items.size))
        return true
    }

    /**
     * Fills one page up to [RestoreCodec.MAX_MESSAGE], newest first, from [rows] (already newest first). An item whose
     * file this phone holds carries its transfer key: a live offer's own key, else one derived from [secret].
     */
    private fun pageOf(
        rows: List<RestoreRow>,
        marker: String,
        secret: SecretBytes?,
        scope: RestoreScope,
    ): List<RestoreItem> {
        val items = ArrayList<RestoreItem>()
        var size = RestoreCodec.PAGE_OVERHEAD
        for (row in rows) {
            // Outside the chosen scope (ADR-103): passed over like a row no page can hold.
            val item = if (RestoreItems.inScope(row, scope)) itemOf(row, marker, secret) else null
            if (item != null) {
                val itemSize = RestoreCodec.itemSize(item)
                if (size + itemSize > RestoreCodec.MAX_MESSAGE || items.size == RestoreCodec.MAX_PAGE_ITEMS) break
                size += itemSize
                items += item
            }
        }
        return items
    }

    private fun itemOf(row: RestoreRow, marker: String, secret: SecretBytes?): RestoreItem? {
        var derived: ByteArray? = null
        val item = RestoreItems.item(row, marker) { keyOf(it, secret).also { key -> derived = key } }
        // The item holds its own copy: the scratch one is wiped at once (security review L3).
        derived?.fill(0)
        return item
    }

    /**
     * The transfer key a restored item carries (ADR-073 item 2), or null when this phone cannot serve its file: an own
     * item still offered live keeps that offer's key, so either fetch works; a held one gets its derived key. A scratch
     * copy, which the caller wipes.
     */
    private fun keyOf(row: RestoreRow, secret: SecretBytes?): ByteArray? {
        row.liveKey?.let { return it.copyOf() }
        val held = if (row.kind == MessageKind.Sticker) row.stickerHeld else row.attachmentHeld
        if (!held || secret == null) return null
        val id = MessageId.parse(row.id) ?: return null
        val derived = RestoreTransferKeys.derive(secret, id.bytes) as? Outcome.Success ?: return null
        return derived.value.use { key -> key.read { it.copyOf() } }
    }

    private suspend fun onAck(current: Session, ack: RestoreMessage.Ack) {
        val head = current.unacked.firstOrNull()
        // An Ack of an earlier round's page (a new round started meanwhile) changes nothing.
        if (head == null || ack.seq < head.seq) return
        // Acks come in order, for pages this round sent: anything else is out of turn.
        if (head.seq != ack.seq || head.oldest != ack.oldest.text) {
            current.stopped = true
            return
        }
        current.unacked.removeFirst()
        val stored = transaction { dao ->
            val cursor = if (rowsMedia(current)) MEDIA_CURSOR + head.oldest else head.oldest
            dao.putSetting(SettingEntity(RestoreKeys.SOURCE_CURSOR, cursor))
            val sent = (dao.setting(RestoreKeys.SOURCE_SENT)?.toLongOrNull() ?: 0L) + head.count
            dao.putSetting(SettingEntity(RestoreKeys.SOURCE_SENT, sent.toString()))
        }
        if (stored == null) {
            current.stopped = true
            return
        }
        current.progress++
        // The round limit counts silences in a row, so a long restore on a lossy session never runs out of rounds.
        current.rounds = 0
        watch(current)
        publish()
        pump(current)
    }

    /**
     * The requester holds everything: the source's side ends with its own "History restored" line. Changes made since
     * the swap are sent again, because one may have reached the requester before the message it changes was imported
     * (ADR-072 amendment item 17).
     */
    private suspend fun finishSource(current: Session) {
        // The collection phase completed and the requester holds everything. The hold ends here too, but only on the
        // requester's word that its own ended (ADR-103 amendment, security re-review L-2): one that kept its hold (an
        // incomplete import) keeps this one too, so the phones never diverge. Without its word yet, the restore waits
        // for the next round, whose Done the requester answers with the word again.
        if (current.shared && current.scope.collections) {
            val released = current.partnerReleased ?: return
            if (released && release(current) == Release.Later) return
        }
        val finished = transaction { dao ->
            resendChangesSinceSwap(dao)
            dao.deleteSettings(RestoreKeys.SESSION)
            dao.insertMessage(systemLine(SystemLines.RESTORE_DONE))
        }
        if (finished == null) return
        current.watch?.cancel()
        current.link.flushNow()
        givingCount = null
        scopeRefused = false
        publish()
    }

    /**
     * Source, when its restore ends either way: chat sends again the changes made since the swap (ADR-072 amendment
     * item 17). Each is idempotent on the receiver; a no-op on the requester, which has no swap time.
     */
    private fun resendChangesSinceSwap(dao: RestoreDao) {
        val swappedAt = dao.setting(RestoreKeys.SOURCE_SWAPPED_AT)?.toLongOrNull() ?: return
        val sentAt = dao.setting(ChatSettingKeys.CHANGES_SENT_AT)?.toLongOrNull() ?: return
        if (sentAt > swappedAt) dao.putSetting(SettingEntity(ChatSettingKeys.CHANGES_SENT_AT, swappedAt.toString()))
    }

    // ---- Requester --------------------------------------------------------------------------------------------------

    private suspend fun onPlan(current: Session, plan: RestoreMessage.Plan) {
        current.expected = plan.seq
        current.awaitingPlan = false
        transaction { it.putSetting(SettingEntity(RestoreKeys.REQUESTER_TOTAL, plan.messages.toString())) }
        publish()
    }

    private suspend fun onPage(current: Session, page: RestoreMessage.Page) {
        // An earlier round's page, or one after a gap: wait for the round the source starts after its Ack watch.
        if (current.awaitingPlan || page.seq < current.expected) return
        if (page.seq > current.expected) {
            current.awaitingPlan = true
            return
        }
        val imported = transaction { dao -> import(dao, current, page) }
        if (imported == null) {
            // Nothing was stored: no Ack, so the source sends this page again in its next round.
            current.awaitingPlan = true
            return
        }
        current.expected++
        if (imported) mediaChangedFlow.tryEmit(Unit)
        publish()
        send(current, RestoreMessage.Ack(page.seq, page.items.last().id))
    }

    /**
     * Imports one page in the caller's transaction; true when restored files were added. A page sent again after an
     * interruption imports nothing twice and counts only what is new: an item's attachment and sticker rows come only
     * with its newly inserted message, so a message this phone already held keeps its own.
     */
    private fun import(dao: RestoreDao, current: Session, page: RestoreMessage.Page): Boolean? {
        val now = clock.nowEpochMillis()
        // Restored history predates this pairing: anything else is not history and is not taken (security M2).
        val pairedAt = dao.partnerPairedAt() ?: return null
        // A source that never offered restored media sends none; any it sends anyway is not taken.
        val items = page.items.filter { it.id.timeMillis < pairedAt && it.createdAt < pairedAt }
            .filter { current.media || !it.kind.media }
        val messages = items.map { RestoreItems.message(it, now) }
        // A copy imported from an archive gives way to the restored row, which belongs to the current pairing.
        if (messages.isNotEmpty()) dao.dropArchived(messages.map { it.id })
        val ids = dao.importMessages(messages)
        val freshIndexes = items.indices.filter { index -> ids.getOrNull(index)?.let { it != -1L } == true }
        val fresh = freshIndexes.map(items::get)
        val files = freshIndexes.mapNotNull { index ->
            RestoreItems.attachment(items[index])?.let { settledIfHeld(dao, it, messages[index].direction) }
        }
        if (files.isNotEmpty()) dao.importAttachments(files)
        // Files to fetch mark the media phase even if the MediaPlan was lost: the banner, the horizon and MediaDone
        // follow from what was stored, not from one message (protocol re-review 1).
        if (files.any { it.transferState == TransferState.Pending }) markMediaPending(dao)
        for (item in fresh) {
            val sticker = RestoreItems.sticker(item, now) ?: continue
            // Sensitivity is sticky: a sticker already in the library becomes sensitive, never less so.
            if (dao.offerSticker(sticker) == -1L && sticker.sensitive) dao.markStickerSensitive(sticker.hash)
        }
        val done = (dao.setting(RestoreKeys.REQUESTER_DONE)?.toLongOrNull() ?: 0L) + fresh.size
        dao.putSetting(SettingEntity(RestoreKeys.REQUESTER_DONE, done.toString()))
        return files.isNotEmpty()
    }

    /**
     * A restored sticker whose file the library holds already is complete at once, as a live one is (hash first,
     * ADR-070): nothing to fetch, no key kept, no choice to ask for (protocol review L3). O(log n).
     */
    private fun settledIfHeld(dao: RestoreDao, row: AttachmentEntity, direction: Direction): AttachmentEntity {
        if (row.kind != MessageKind.Sticker || !dao.stickerHeld(row.contentHash)) return row
        row.transferKey?.fill(0)
        return row.copy(
            transferState = TransferState.Complete,
            bytesTransferred = row.byteSize,
            transferKey = null,
            failureCode = null,
            accepted = true,
            source = if (direction == Direction.Outgoing) AttachmentSource.Sent else AttachmentSource.Received,
        )
    }

    private suspend fun onDone(current: Session, done: RestoreMessage.Done) {
        var released: Boolean? = null
        if (current.shared) {
            val (wanted, arrived) = transaction { dao ->
                val scope = RestoreScopes.decode(dao.setting(RestoreKeys.REQUESTER_SCOPE)) ?: RestoreScope.EVERYTHING
                scope.collections to (dao.setting(RestoreKeys.REQUESTER_SHARED_DONE) != null)
            } ?: return
            // A Done before SharedDone means SharedDone was lost: wait for the next round, which sends it again.
            if (wanted && !arrived) {
                current.awaitingPlan = true
                return
            }
            if (wanted) {
                when (release(current)) {
                    Release.Later -> return
                    Release.Released -> released = true
                    Release.Kept -> released = false
                }
            }
        }
        val finished = transaction { dao ->
            dao.deleteSettings(RestoreKeys.SESSION)
            dao.insertMessage(systemLine(SystemLines.RESTORE_DONE))
        }
        if (finished == null) return
        publish()
        // The source ends its hold only on this word (security re-review L-2); it goes just before Done.
        released?.let { send(current, RestoreMessage.SharedReleased(it)) }
        send(current, RestoreMessage.Done(done.messages))
        // Restored files may all be fetched already: MediaDone is checked now the text restore is done.
        checkMediaDone(current)
    }

    /** Requester: what the source gives (ADR-103), shown on the banner and deciding whether SharedDone is due. */
    private suspend fun onScope(scope: RestoreScope) {
        transaction { it.putSetting(SettingEntity(RestoreKeys.REQUESTER_SCOPE, RestoreScopes.encode(scope))) }
        publish()
    }

    private suspend fun onSharedPlan(current: Session, plan: RestoreMessage.SharedPlan) {
        current.expected = plan.seq
        current.awaitingPlan = false
        transaction { dao ->
            dao.putSetting(SettingEntity(RestoreKeys.REQUESTER_SHARED_TOTAL, plan.collections.toString()))
            dao.putSetting(SettingEntity(RestoreKeys.REQUESTER_SHARED_RANK, plan.rank.toString()))
        }
        publish()
    }

    /** As [onPage]: in order after a SharedPlan, imported in one transaction through core:shared, then acknowledged. */
    private suspend fun onSharedPage(current: Session, page: RestoreMessage.SharedPage) {
        val restore = sharedRestore ?: return
        if (current.awaitingPlan || page.seq < current.expected) return
        if (page.seq > current.expected) {
            current.awaitingPlan = true
            return
        }
        val started = (restore.import(page.records) as? Outcome.Success)?.value
        if (started == null) {
            // Nothing was stored: no SharedAck, so the source sends this page again in its next round.
            current.awaitingPlan = true
            return
        }
        current.expected++
        if (started > 0) {
            transaction { dao ->
                val received = (dao.setting(RestoreKeys.REQUESTER_SHARED_RECEIVED)?.toLongOrNull() ?: 0L) + started
                dao.putSetting(SettingEntity(RestoreKeys.REQUESTER_SHARED_RECEIVED, received.toString()))
            }
            publish()
        }
        send(current, RestoreMessage.SharedAck(page.seq))
    }

    private suspend fun onSharedDone() {
        transaction { it.putSetting(SettingEntity(RestoreKeys.REQUESTER_SHARED_DONE, "1")) }
    }

    /**
     * Ends the shared hold on this phone after a completed collection phase (ADR-103), with the pairing's tie-break
     * rank: the source keeps its own, the requester takes the one SharedPlan named. [Release.Kept] when an import was
     * incomplete or no rank was named (nothing is lost, and the restore may still end); [Release.Later] when storage
     * refused.
     */
    private suspend fun release(current: Session): Release {
        val restore = sharedRestore ?: return Release.Kept
        val role = role(current) ?: return Release.Later
        val rank = when (role) {
            Role.Source -> (restore.rank() as? Outcome.Success)?.value
            // No rank named (never from an honest source): the hold stays, and the restore still ends.
            else -> transaction { it.setting(RestoreKeys.REQUESTER_SHARED_RANK)?.toIntOrNull() ?: NO_RANK }
        } ?: return Release.Later
        val result = if (rank !in 0..1) {
            Release.Kept
        } else {
            when (val released = restore.release(rank, current.link.rank)) {
                is Outcome.Failure -> Release.Later
                is Outcome.Success -> if (released.value) Release.Released else Release.Kept
            }
        }
        // A requester that keeps its hold drops the owner-written collections it imported, so a share the source
        // withdrew after its export passed never stays here (security review L-B); the restore ends only once done.
        val dropped = result != Release.Kept || role == Role.Source || restore.keep() is Outcome.Success
        return if (dropped) result else Release.Later
    }

    // ---- Both -------------------------------------------------------------------------------------------------------

    /**
     * A "Cancel restore" request: ends the restore once storage takes it. Until then the request stays, and nothing but
     * Cancel is sent (ADR-103 amendment); a request made while this ran is settled at the next event.
     */
    private suspend fun settleCancel() {
        val asked = cancelAsked.get()
        cancelRetry = !cancelLocal(send = true)
        if (cancelRetry) return
        cancelSettled = asked
        if (!cancelOwed()) {
            cancelRequest.clear()
            cancelPendingState.value = false
        }
    }

    /**
     * Before every event: a Cancel storage refused (or one asked for before a process death) is tried first, then a
     * cancelled requester's owed drop of its owner-written collections.
     */
    private suspend fun settleOwed() {
        if (cancelRetry) settleCancel()
        if (keepRetry) settleKeep()
    }

    /**
     * Drops a cancelled requester's owner-written collections when that is owed (ADR-103 amendment C7, the cancel
     * path of security review L-B), and clears the debt once done. Storage refused: tried again before the next
     * event. keep() is idempotent, so a process death between it and the clearing only repeats it. O(c).
     */
    private suspend fun settleKeep() {
        val restore = sharedRestore
        if (restore == null) {
            keepRetry = false
            return
        }
        val owed = transaction { it.setting(RestoreKeys.SHARED_KEEP_OWED) != null } ?: return
        if (owed) {
            if (restore.keep() !is Outcome.Success) return
            transaction { it.deleteSettings(listOf(RestoreKeys.SHARED_KEEP_OWED)) } ?: return
        }
        keepRetry = false
    }

    /**
     * Ends this phone's side; [send]: tell the partner too. A Cancel that cannot be sent now is owed, and goes first
     * in the next session (ADR-072 amendment item 19), so both phones end the restore. False when storage refused
     * (nothing changed).
     */
    private suspend fun cancelLocal(send: Boolean): Boolean {
        val candidate = session?.takeIf { !it.stopped && abandoned != it.link.epoch }
        val candidatePartner = candidate?.partner
        val ended = transaction { dao ->
            // A link opened with an identity that is no longer the partner is no link at all (re-review, low 1). A link
            // that came up while storage was locked is bound to the partner now.
            val verified = dao.verifiedPartner()
            val linked = candidate?.takeIf { verified != null && (candidatePartner ?: verified) == verified }
            val requester = dao.setting(RestoreKeys.REQUESTER) != null
            val had = dao.setting(RestoreKeys.SOURCE) != null || requester
            if (had) {
                // A cancelled requester keeps its hold: its owner-written copies are dropped as on an incomplete
                // import (ADR-103 amendment C7), owed in this transaction so a refusal or process death keeps it.
                if (requester && sharedRestore != null) {
                    dao.putSetting(SettingEntity(RestoreKeys.SHARED_KEEP_OWED, "1"))
                }
                // A deletion may have overtaken its message's page: it is sent again, so a cancel loses none.
                resendChangesSinceSwap(dao)
                // A cancelled restore serves and owes no files: the grant and its keys end with it (ADR-073 item 6),
                // ended for this swap before the swap time goes with the session (security re-review L-A).
                grants.end(dao)
                dao.deleteSettings(RestoreKeys.SESSION)
                dao.deleteSettings(RestoreKeys.REQUESTER_MEDIA)
                // ...and this phone fetches none of them: their keys go, and partial files are shred (protocol M6).
                dao.giveUpRestored(ErrorCode.MEDIA_FILE_UNAVAILABLE.stableId)
                dao.insertMessage(systemLine(SystemLines.RESTORE_CANCELLED))
                if (send && linked == null) dao.putSetting(SettingEntity(RestoreKeys.CANCEL_OWED, "1"))
            }
            had to linked
        } ?: return false
        if (!ended.first) return true
        keepRetry = sharedRestore != null
        settleKeep()
        givingCount = null
        scopeRefused = false
        mediaChangedFlow.tryEmit(Unit)
        givenUpFlow.tryEmit(Unit)
        publish()
        val linked = ended.second ?: return true
        linked.watch?.cancel()
        linked.starter?.cancel()
        linked.mediaCheck?.cancel()
        linked.link.flushNow()
        if (send && !send(linked, RestoreMessage.Cancel)) {
            transaction { it.putSetting(SettingEntity(RestoreKeys.CANCEL_OWED, "1")) }
        }
        linked.stopped = true
        return true
    }

    private suspend fun publish() {
        val next = transaction { dao ->
            delayState.value = effectiveDelay(dao)
            delayChangeState.value = delayChange(dao)
            val partner = dao.verifiedPartner()
            when {
                partner == null -> RestoreStatus.None
                dao.setting(RestoreKeys.SOURCE) == partner -> giving(dao, partner)
                dao.setting(RestoreKeys.REQUESTER) == partner -> RestoreStatus.Receiving(
                    received = dao.setting(RestoreKeys.REQUESTER_DONE)?.toLongOrNull() ?: 0L,
                    total = dao.setting(RestoreKeys.REQUESTER_TOTAL)?.toLongOrNull() ?: 0L,
                    scope = RestoreScopes.decode(dao.setting(RestoreKeys.REQUESTER_SCOPE)),
                    collections = dao.setting(RestoreKeys.REQUESTER_SHARED_TOTAL)?.toLongOrNull() ?: 0L,
                )
                else -> mediaStatus(dao, partner)
            }
        } ?: return
        statusState.value = next
        knownState.value = true
    }

    /** Source: waiting out the security delay, or giving (ADR-103). */
    private fun giving(dao: RestoreDao, partner: String): RestoreStatus {
        // What the rounds give, read as they read it: never shown wider than what goes.
        val scope = RestoreScopes.stored(dao.setting(RestoreKeys.SOURCE_SCOPE))
        // The deadline is fixed the first time the restore is looked at, so the notice can name it at once.
        val deadline = deadline(dao)
        if (!deadline.due) return RestoreStatus.Waiting(deadline.startsAt, scope)
        val total = givingTotal(dao, scope, givingMedia)
        // A media round starts again from the newest, so its count may pass the total.
        val sent = dao.setting(RestoreKeys.SOURCE_SENT)?.toLongOrNull() ?: 0L
        val open = scopeOpen(dao)
        return RestoreStatus.Giving(
            sent.coerceAtMost(total),
            total,
            grants.until(dao, partner),
            scope,
            open,
            scopeRefused && !open,
        )
    }

    /**
     * Outside a text restore: the restored files this phone may fetch, or the grant it serves. Waiting files come
     * first: the person acts on them, while a grant only runs out.
     */
    private fun mediaStatus(dao: RestoreDao, partner: String): RestoreStatus {
        if (dao.setting(RestoreKeys.MEDIA_PENDING) != null) {
            val waiting = dao.restoredWaiting()
            if (waiting > 0) {
                val unaccepted = dao.restoredUnaccepted()
                return RestoreStatus.MediaWaiting(waiting, unaccepted.items, unaccepted.bytes)
            }
        }
        return grants.until(dao, partner)?.let(RestoreStatus::Serving) ?: RestoreStatus.None
    }

    /** A permanent local line: an own, delivered row, so it never becomes the read position sent to the partner. */
    private fun systemLine(code: String): MessageEntity {
        val now = clock.nowEpochMillis()
        return MessageEntity(
            id = MessageId.of(now, random.nextBytes(ID_RANDOM_BYTES)).text,
            direction = Direction.Outgoing,
            kind = MessageKind.System,
            body = code,
            replyTo = null,
            state = MessageState.Delivered,
            failureCode = null,
            createdAt = now,
            sentAt = null,
            deliveredAt = now,
            readAt = null,
            disappearAfterSeconds = null,
            disappearDeadline = null,
            viewOnce = false,
            viewOnceConsumed = false,
            edited = false,
            deleted = false,
            attachmentId = null,
            retryCount = 0,
            nextAttemptAt = null,
        )
    }

    private suspend fun <T> transaction(block: (RestoreDao) -> T): T? =
        (store.transaction(block) as? Outcome.Success)?.value

    /**
     * Sends one message; a busy chat is waited out a few times. A closed link ends this session's restore; a link
     * still busy after that leaves the rest to the Ack watch.
     */
    private suspend fun send(current: Session, message: RestoreMessage): Boolean {
        if (current.stopped) return false
        // A cancel still to settle (storage was locked): nothing but Cancel goes (ADR-103 amendment, fail closed).
        if (cancelOwed() && message != RestoreMessage.Cancel) return false
        val payload = RestoreCodec.encode(message)
        repeat(RestoreLimits.SEND_ATTEMPTS) { attempt ->
            when (current.link.send(payload)) {
                LinkSend.Sent -> return true
                LinkSend.Closed -> return false.also { current.stopped = true }
                LinkSend.Busy -> delay(RestoreLimits.BUSY_WAIT_MILLIS * (attempt + 1))
            }
            if (current.stopped) return false
        }
        return false
    }

    private companion object {
        /** MessageId's random part. */
        const val ID_RANDOM_BYTES = 10

        /** A cursor stored by a round that carried attachments and stickers (ADR-073 item 7). */
        const val MEDIA_CURSOR = "m:"

        /** The export cursor once every collection was acknowledged (core:shared writes the same). */
        const val SHARED_END = "end"

        const val NO_RANK = -1

        val DELAY_PENDING_KEYS = listOf(RestoreKeys.DELAY_PENDING, RestoreKeys.DELAY_PENDING_WAIT)

        /** Up, Down, Open, Timeout, Resync, Pause, Cancel and Refresh beyond the inbound bounds: a few a session. */
        const val EVENT_SLACK = 32

        val TAG = LogTag.of("Restore")
        val FAULT = LogEvent.of("restore.fault")
    }
}

/** Every bound of a restore (ADR-072 item 12). */
object RestoreLimits {
    /** Pages in flight: sent and not acknowledged, or received and not yet imported. */
    const val WINDOW = 4

    /** Other waiting restore messages; past it this session's restore stops and resumes in the next session. */
    const val INBOX = 64

    /** Rows the source reads for one page: enough to fill it with short texts, little to read again for long ones. */
    const val READ_ROWS = 200

    /** The source waits this long after a session starts, so chat's own outbox goes first. */
    const val START_DELAY_MILLIS = 5_000L

    /** While storage is locked, the source tries again this often, this many times. */
    const val OPEN_RETRY_MILLIS = 30_000L
    const val OPEN_ATTEMPTS = 10

    /** Done messages a session tries to answer after its restore ended (security review L-C). */
    const val DONE_ANSWERS = 8

    /** With no Ack for this long the source starts a new round from its cursor, at most [MAX_ROUNDS] a session. */
    const val ACK_TIMEOUT_MILLIS = 60_000L
    const val MAX_ROUNDS = 20

    const val SEND_ATTEMPTS = 8
    const val BUSY_WAIT_MILLIS = 250L

    /**
     * The source serves restored files for this long after the swap (ADR-073 item 6): long enough to fetch a large
     * history over days of short sessions, short enough that a forgotten grant does not linger.
     */
    const val MEDIA_GRANT_MILLIS = 14L * 24 * 60 * 60 * 1000

    /** The requester looks this often for whether every restored file is fetched or given up, so MediaDone can go. */
    const val MEDIA_CHECK_MILLIS = 60_000L

    /** Sessions in which MediaDone is sent, in case one is lost with its link (protocol review M3). */
    const val MEDIA_DONE_SESSIONS = 3
}
