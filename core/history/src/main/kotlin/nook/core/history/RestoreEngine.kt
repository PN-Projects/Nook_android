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
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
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

/** What feature:chat links restore through: its own type, so injection tells it from shared sync and history. */
interface RestoreSyncPort : SharedSyncPort

/** What the restore screens show. Counts are not content. */
sealed interface RestoreStatus {
    data object None : RestoreStatus

    /**
     * Source: giving the history to the partner's new phone; while [servingUntil] is set it may also fetch restored
     * photos and files from this phone, which the person can stop (protocol review M7).
     */
    data class Giving(val sent: Long, val total: Long, val servingUntil: Long? = null) : RestoreStatus

    /** Requester: receiving the history from the partner's phone. */
    data class Receiving(val received: Long, val total: Long) : RestoreStatus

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
    }

    /** One page sent and not yet acknowledged. */
    private class Sent(val seq: Long, val oldest: String, val count: Int)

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

        /** A Done already answered a Done this phone had no restore for (the answer to an earlier one was lost). */
        var doneAnswered = false

        /** The partner announced restored media (Caps bit 21, ADR-073): pages may carry attachments and stickers. */
        val media = ProtocolFeatures.has(link.partnerFeatures, ProtocolFeatures.RESTORE_MEDIA)

        /** Source: MediaPlan went this session. Requester: the MediaDone check runs, and MediaDone went. */
        var mediaPlanned = false
        var mediaCheck: Job? = null
        var mediaDoneSent = false
    }

    private val events = Channel<Event>(RestoreLimits.INBOX + RestoreLimits.WINDOW + EVENT_SLACK)
    private val pagesPending = AtomicInteger(0)
    private val othersPending = AtomicInteger(0)
    private val statusState = MutableStateFlow<RestoreStatus>(RestoreStatus.None)
    private var session: Session? = null
    private var started = false

    /** A call is active: the source sends no pages, and the Ack watch counts no rounds, until it ends. */
    private var paused = false

    /** The latest call state from [pause], read by the actor (protocol re-review M1). */
    private val pauseWanted = AtomicBoolean(false)

    /** Source: how many messages this restore sends, counted once per restore (an O(n) count), for progress. */
    private var givingTotal: Long? = null

    /** Source: whether [givingTotal] counts attachments and stickers, as the partner's restore does. */
    private var givingMedia = false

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

    /** Either side ends the restore (ADR-072 item 11); what was imported stays. Never dropped: it waits for room. */
    fun cancel() = post(Event.Cancel)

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

    /** Never dropped, and a burst of taps launches nothing while the inbox has room (protocol review L9). */
    private fun post(event: Event) {
        if (events.trySend(event).isFailure) scope.launch { events.send(event) }
    }

    override suspend fun serve(messageId: String): RestoreAnswer =
        if (stopOwed) RestoreAnswer.Refused else grants.serve(messageId)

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
        val page = payload.firstOrNull() == RestoreCodec.PAGE_TYPE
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
        when (event) {
            is Event.Up -> {
                session?.let(::close)
                val opened = Session(event.link)
                session = opened
                opened.partner = transaction { it.verifiedPartner() }
                opened.opener = scope.launch {
                    delay(startDelayMillis)
                    // Storage may be locked when the session starts: try again a few times.
                    repeat(RestoreLimits.OPEN_ATTEMPTS) {
                        events.send(Event.Open(event.link.epoch))
                        delay(RestoreLimits.OPEN_RETRY_MILLIS)
                    }
                }
                publish()
            }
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
            Event.StopServing -> {
                stopOwed = transaction(grants::end) == null
                // Not committed: a file being served stops anyway, and no Request is served until it is.
                if (stopOwed) grants.interrupt()
                // The transfer engine stops a file being served now, not at its end (security review M2).
                mediaChangedFlow.tryEmit(Unit)
                publish()
            }
            Event.PauseChanged -> onPause(pauseWanted.get())
            Event.Cancel -> cancelLocal(send = true)
            Event.Refresh -> publish()
        }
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
        if (role == Role.Source) startRound(current)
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
                Role.Source -> if (current.exhausted && current.unacked.isEmpty()) finishSource(current)
                // Finished here already, but the source never got the answer: answer once per session.
                Role.None -> if (!current.doneAnswered) {
                    current.doneAnswered = true
                    send(current, RestoreMessage.Done(message.messages))
                }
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
        watch(current)
        val stored = transaction { it.setting(RestoreKeys.SOURCE_CURSOR) ?: RESTORE_NEWEST } ?: return
        val before = cursorFor(stored, current.media)
        current.before = before
        val remaining = transaction { it.restorable(before, 1, current.media).isNotEmpty() } ?: return
        if (!remaining) {
            current.exhausted = true
            sendDone(current)
            return
        }
        // Restored media needs the grant its keys derive from (ADR-073 item 2), and only while pages remain, so a
        // grant that ended is never opened again by a round with nothing left (protocol review M1). The watch tries
        // again if storage is locked.
        if (current.media && !current.mediaPlanned && !planMedia(current)) return
        if (givingMedia != current.media) givingTotal = null
        givingMedia = current.media
        val total = givingTotal ?: transaction { it.restorableCount(current.media) }?.also { givingTotal = it }
            ?: return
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
        val totals = transaction { it.restorableMedia(true) } ?: return false
        if (totals.items > 0) {
            when (grants.ensure(partner)) {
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
        if (role(current) != Role.Source) return
        if (paused || current.progress != progress) return watch(current)
        if (++current.rounds > RestoreLimits.MAX_ROUNDS) {
            current.stopped = true
            return
        }
        startRound(current)
    }

    /**
     * Sends pages while fewer than [RestoreLimits.WINDOW] wait for Ack, and no call is active; Done once everything was
     * acknowledged.
     */
    private suspend fun pump(current: Session) {
        while (mayPage(current)) {
            val before = current.before ?: return
            val marker = transaction(::readMarker) ?: return
            val rows = transaction { it.restorable(before, RestoreLimits.READ_ROWS, current.media) } ?: return
            if (rows.isEmpty()) current.exhausted = true else if (!sendPage(current, rows, marker)) return
        }
        if (current.exhausted && current.unacked.isEmpty()) sendDone(current)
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
        val partner = current.partner?.takeIf { current.media }
        val secret = partner?.let { grants.secret(it) }
        // A grant that lives but whose secret did not open (storage just locked) must not send held files keyless:
        // the requester would mark them lost for good (protocol review M9). The watch sends the page again.
        if (partner != null && secret == null && transaction { grants.until(it, partner) != null } != false) {
            return false
        }
        val items = try {
            pageOf(rows, marker, secret)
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
    private fun pageOf(rows: List<RestoreRow>, marker: String, secret: SecretBytes?): List<RestoreItem> {
        val items = ArrayList<RestoreItem>()
        var size = RestoreCodec.PAGE_OVERHEAD
        for (row in rows) {
            var derived: ByteArray? = null
            val item = RestoreItems.item(row, marker) { keyOf(it, secret).also { key -> derived = key } }
            // The item holds its own copy: the scratch one is wiped at once (security review L3).
            derived?.fill(0)
            if (item != null) {
                val itemSize = RestoreCodec.itemSize(item)
                if (size + itemSize > RestoreCodec.MAX_MESSAGE || items.size == RestoreCodec.MAX_PAGE_ITEMS) break
                size += itemSize
                items += item
            }
        }
        return items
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
            val cursor = if (current.media) MEDIA_CURSOR + head.oldest else head.oldest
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
        val finished = transaction { dao ->
            resendChangesSinceSwap(dao)
            dao.deleteSettings(RestoreKeys.SESSION)
            dao.insertMessage(systemLine(SystemLines.RESTORE_DONE))
        }
        if (finished == null) return
        current.watch?.cancel()
        current.link.flushNow()
        givingTotal = null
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
        val finished = transaction { dao ->
            dao.deleteSettings(RestoreKeys.SESSION)
            dao.insertMessage(systemLine(SystemLines.RESTORE_DONE))
        }
        if (finished == null) return
        publish()
        send(current, RestoreMessage.Done(done.messages))
        // Restored files may all be fetched already: MediaDone is checked now the text restore is done.
        checkMediaDone(current)
    }

    // ---- Both -------------------------------------------------------------------------------------------------------

    /**
     * Ends this phone's side; [send]: tell the partner too. A Cancel that cannot be sent now is owed, and goes first
     * in the next session (ADR-072 amendment item 19), so both phones end the restore.
     */
    private suspend fun cancelLocal(send: Boolean) {
        val candidate = session?.takeIf { !it.stopped && abandoned != it.link.epoch }
        val candidatePartner = candidate?.partner
        val ended = transaction { dao ->
            // A link opened with an identity that is no longer the partner is no link at all (re-review, low 1). A link
            // that came up while storage was locked is bound to the partner now.
            val verified = dao.verifiedPartner()
            val linked = candidate?.takeIf { verified != null && (candidatePartner ?: verified) == verified }
            val had = dao.setting(RestoreKeys.SOURCE) != null || dao.setting(RestoreKeys.REQUESTER) != null
            if (had) {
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
        }
        if (ended?.first != true) return
        givingTotal = null
        mediaChangedFlow.tryEmit(Unit)
        givenUpFlow.tryEmit(Unit)
        publish()
        val linked = ended.second ?: return
        linked.watch?.cancel()
        linked.mediaCheck?.cancel()
        linked.link.flushNow()
        if (send && !send(linked, RestoreMessage.Cancel)) {
            transaction { it.putSetting(SettingEntity(RestoreKeys.CANCEL_OWED, "1")) }
        }
        linked.stopped = true
    }

    private suspend fun publish() {
        val next = transaction { dao ->
            val partner = dao.verifiedPartner()
            when {
                partner == null -> RestoreStatus.None
                dao.setting(RestoreKeys.SOURCE) == partner -> {
                    val total = givingTotal ?: dao.restorableCount(givingMedia).also { givingTotal = it }
                    // A media round starts again from the newest, so its count may pass the total.
                    val sent = dao.setting(RestoreKeys.SOURCE_SENT)?.toLongOrNull() ?: 0L
                    RestoreStatus.Giving(sent.coerceAtMost(total), total, grants.until(dao, partner))
                }
                dao.setting(RestoreKeys.REQUESTER) == partner -> RestoreStatus.Receiving(
                    received = dao.setting(RestoreKeys.REQUESTER_DONE)?.toLongOrNull() ?: 0L,
                    total = dao.setting(RestoreKeys.REQUESTER_TOTAL)?.toLongOrNull() ?: 0L,
                )
                else -> mediaStatus(dao, partner)
            }
        } ?: return
        statusState.value = next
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
