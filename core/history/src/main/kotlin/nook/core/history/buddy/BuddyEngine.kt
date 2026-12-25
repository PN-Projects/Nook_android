package nook.core.history.buddy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.getOrNull
import nook.core.common.result.map
import nook.core.crypto.ConstantTime
import nook.core.crypto.SecretBytes
import nook.core.crypto.buddy.BuddyCipher
import nook.core.crypto.buddy.BuddyHeader
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.TransferChunks
import nook.core.protocol.buddy.BuddyCodec
import nook.core.protocol.buddy.BuddyDeleteReason
import nook.core.protocol.buddy.BuddyMessage
import nook.core.protocol.buddy.BuddyPurpose
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.transfer.AbortReason
import nook.core.protocol.transfer.TransferCodec
import nook.core.protocol.transfer.TransferMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.shared.SharedSyncPort
import nook.core.storage.db.BuddyKeys
import java.io.InputStream
import java.security.MessageDigest

/**
 * What feature:chat links buddy backup through: chat type 16 inside the ratchet, behind Caps bit 30 (ADR-104). Chat
 * zeroes the array it hands to [receive] once that returns (it may hold a transfer key or a return token, L6): a port
 * copies what it keeps.
 */
interface BuddySyncPort : SharedSyncPort

/**
 * How feature:chat's transfer engine hands over the transfer-channel frames of buddy blobs (ADR-104 item 6): the
 * blob moves with the attachment wire (PROTOCOL.md section 7), under ids only this engine knows.
 */
interface BuddyTransfers {
    /** [id] names a blob this phone offers or fetches now. Thread-safe, O(1). */
    fun claims(id: MessageId): Boolean

    /** One authenticated transfer frame of a claimed id, in session [epoch]. Waits while the engine is busy. */
    suspend fun onTransfer(epoch: Int, message: TransferMessage)
}

/** Sends one transfer-channel payload in session [epoch] (TransferTransport.sendTransfer, mapped). */
fun interface BuddyTransferSend {
    suspend fun send(epoch: Int, payload: ByteArray): LinkSend
}

/** What this phone's own backup is doing, for Settings. Sizes and times only; never content. */
sealed interface BuddyOwn {
    data object Off : BuddyOwn

    data class On(
        val parts: Int,
        /** The newest blob built, or null before the first build. */
        val size: Long?,
        val builtAt: Long?,
        /** The partner's phone said it keeps exactly the newest blob. */
        val partnerKeeps: Boolean,
        /** The partner's phone did not take the newest blob (over the cap or no room). */
        val refused: Boolean,
        /** The partner deleted it; nothing is offered until this person asks again. */
        val deleted: Boolean,
        /** The content no longer fits the cap. */
        val tooLarge: Boolean,
    ) : BuddyOwn
}

/** The partner's backup this phone keeps: an opaque size; [orphaned] when it belongs to an earlier pairing. */
data class BuddyKept(val size: Long, val storedAt: Long, val orphaned: Boolean)

/** Bringing a backup back to this (new) phone. */
sealed interface BuddyFetch {
    data object None : BuddyFetch

    /**
     * The partner's phone says it keeps a backup for this phone; the person types the recovery code to ask for it.
     * [wrongCode]: the partner's phone did not accept the code typed last (it returns the backup only on proof of it).
     */
    data class Available(val size: Long, val storedAt: Long, val wrongCode: Boolean = false) : BuddyFetch

    /** Asked for; [received] of [size] bytes so far (0 until the partner offers it). */
    data class Fetching(val received: Long, val size: Long) : BuddyFetch

    /** Here and hash-verified, still opaque: it opens with the key derived from the code typed when asking. */
    data class Ready(val size: Long) : BuddyFetch
}

data class BuddyStatus(
    val own: BuddyOwn = BuddyOwn.Off,
    val kept: BuddyKept? = null,
    val fetch: BuddyFetch = BuddyFetch.None,
)

/**
 * Buddy backup (ADR-104, HISTORY_AND_RESTORE.md section 5). One engine plays every role of one phone:
 *
 * - **Owner.** While on, it builds an encrypted blob of what the person chose (settings that are not secrets, the
 *   private sticker library) under a key derived from the recovery code with Argon2id, at most once a
 *   day and only when the content changed, only on an established session and never during a call; then it offers it
 *   to the partner (chat type 16) unless the partner's phone already keeps that exact blob.
 * - **Keeper.** It fetches an offered blob over the transfer channel into a partial file of sealed chunks, verifies
 *   the SHA-256, stores it in the vault as opaque bytes under its own key, and only then replaces the previous one
 *   (one transaction), so a failed or cut transfer never loses the kept copy. It holds no key that opens the blob,
 *   never parses it, refuses anything over [BuddyLimits.MAX_BLOB_BYTES], keeps one blob per partner, and returns it
 *   when the owner's new phone asks ([BuddyMessage.Fetch]) on a pairing that is the same relationship (or one the
 *   person approved after a re-pairing), and only with the return token derived from the recovery code (its SHA-256
 *   matches the check the Keep offer carried), so no one without the code gets it (security re-review M5).
 * - **Restorer.** The typed code derives the key and the return token; a fetched blob is checked whole (pass one,
 *   nothing written) and only then merged (pass two), never replacing newer local data; a wrong code fails closed.
 *
 * One writer: every input goes through one bounded channel. Memory: one record, one sticker and one 16,000-byte chunk
 * per direction; the snapshot's metadata while a blob is built. Every transfer step is O(chunk).
 */
@Suppress("TooManyFunctions", "LargeClass", "LongParameterList") // One state machine; its steps belong together.
class BuddyEngine(
    private val store: BuddyStore,
    private val transferSend: BuddyTransferSend,
    private val random: SecureRandomSource,
    private val clock: NookClock,
    private val scope: CoroutineScope,
    private val logger: NookLogger? = null,
) : BuddySyncPort, BuddyTransfers {
    private sealed interface Input {
        class Up(val link: SharedLink) : Input
        class Down(val epoch: Int) : Input
        class Message(val epoch: Int, val payload: ByteArray) : Input
        class Transfer(val epoch: Int, val message: TransferMessage) : Input
        class Tick(val epoch: Int) : Input
        class Call(val active: Boolean) : Input
        class Resync(val epoch: Int) : Input
        data object Refresh : Input

        /** Something left the sticker library (or a pack): the own blob may still carry it. */
        data object Removed : Input
        class Run(val block: suspend () -> Outcome<Unit>, val reply: CompletableDeferred<Outcome<Unit>>) : Input
    }

    private enum class Slot(
        val pending: String,
        val partial: String,
        val file: String,
        val blob: String,
        val id: String,
    ) {
        Held(BuddyKeys.HELD_PENDING, BuddyKeys.HELD_PARTIAL, BuddyKeys.HELD_FILE, BuddyKeys.HELD_BLOB, KEPT_ID),
        Fetch(BuddyKeys.FETCH_PENDING, BuddyKeys.FETCH_PARTIAL, BuddyKeys.FETCH_FILE, BuddyKeys.FETCH_BLOB, FETCHED_ID),
    }

    private class Serving(
        val id: MessageId,
        val fileId: String,
        val file: BuddyFile,
        val key: SecretBytes,
        val chunks: Long,
        var next: Long,
        var acked: Long,
        var heardAt: Long,
        var stream: InputStream? = null,
        var streamAt: Long = 0,
    )

    private class Receiving(
        val slot: Slot,
        val pending: Pending,
        val key: SecretBytes,
        val chunks: Long,
        var next: Long,
        var heardAt: Long,
        var sinceAck: Int = 0,
        var asks: Int = 0,
    )

    private class Session(val link: SharedLink) {
        var serving: Serving? = null
        var receiving: Receiving? = null
        var offered = false
        var built = false

        /** When the live Keep offer last went out, whether a Request for it came since, and how often it went again. */
        var offeredAt = 0L
        var requested = false
        var reoffers = 0

        /** Requests per served id in this session (bounded by [MAX_REQUESTS]; at most two ids are ever served). */
        val requests = HashMap<MessageId, Int>()

        /** Fetches refused for a wrong token in this session (bounded by [MAX_FETCH_DENIALS]). */
        var denials = 0

        /** A finish failed on this phone's own storage: receiving resumes at the next session, not every tick. */
        var receivingHeld = false

        /** The next build ignores the daily limit: the person changed what the backup carries. */
        var forced = false
        var checkedAt = 0L
        var tick: Job? = null
        val epoch: Int get() = link.epoch
    }

    private val inputs = Channel<Input>(INPUT_CAPACITY)
    private val statusFlow = MutableStateFlow(BuddyStatus())
    private val restoring = Mutex()
    private var session: Session? = null
    private var callNow = false
    private var tooLarge = false
    private var started = false

    /**
     * A removal from the library not yet compared with the own blob: storage was locked when it came, or this process
     * just started and may have missed one. Checked at the next refresh (security re-review L4).
     */
    private var removalPending = true

    /**
     * The pairing is ending ([beforePairingEnds] ran): nothing is offered, served, received, fetched or returned, on
     * this session or on any session that comes up before the pairing is gone (security re-review M1, third review).
     * Engine-wide, in memory: cleared at the first refresh that reads no pairing, and by a process start (a removal
     * that did not happen leaves the pairing, and buddy backup resumes then).
     */
    private var ending = false

    @Volatile
    private var claimed: Set<MessageId> = emptySet()

    /** What Settings shows; refreshed after every input. */
    val status: StateFlow<BuddyStatus> = statusFlow.asStateFlow()

    fun start() {
        check(!started) { "Invariant: started once" }
        started = true
        scope.launch { for (input in inputs) safely(input) }
        refresh()
    }

    /** Storage unlocked or the partner changed: state is read again. Never blocks. */
    fun refresh() {
        if (inputs.trySend(Input.Refresh).isFailure) scope.launch { inputs.send(Input.Refresh) }
    }

    /** A call started or ended (CLAUDE.md rule 16): blobs neither build nor move during a call. Never blocks. */
    fun callActive(active: Boolean) {
        if (inputs.trySend(Input.Call(active)).isFailure) scope.launch { inputs.send(Input.Call(active)) }
    }

    // ---- SharedSyncPort and BuddyTransfers ------------------------------------------------------------------------

    override fun linkUp(link: SharedLink) {
        // Defence in depth: chat links this port only when the partner announced bit 30 (strict port).
        if (!ProtocolFeatures.has(link.partnerFeatures, ProtocolFeatures.BUDDY)) return
        scope.launch { inputs.send(Input.Up(link)) }
    }

    override fun linkDown(epoch: Int) {
        scope.launch { inputs.send(Input.Down(epoch)) }
    }

    override fun receive(epoch: Int, payload: ByteArray): Boolean {
        val copy = payload.copyOf()
        // The copy may carry a transfer key or a return token: zeroed when handled, or here when it is not taken.
        return inputs.trySend(Input.Message(epoch, copy)).isSuccess.also { if (!it) copy.fill(0) }
    }

    /** Type 16 messages of this session may have been lost: what this phone owes is sent again. Never blocks. */
    override fun resync(epoch: Int) {
        if (inputs.trySend(Input.Resync(epoch)).isFailure) scope.launch { inputs.send(Input.Resync(epoch)) }
    }

    /**
     * Something left the sticker library: a sticker deleted, a pack deleted, a sticker taken out of a pack. If the own
     * blob carried it, the blob is shredded at once and a new one is built at the next session, whatever the daily
     * limit (CLAUDE.md rules 10 and 13). Never blocks.
     */
    fun contentRemoved() {
        if (inputs.trySend(Input.Removed).isFailure) scope.launch { inputs.send(Input.Removed) }
    }

    /**
     * The pairing is about to end (ADR-104 item 9): when this phone's backup is or was kept by the partner and a
     * session is up, the partner's phone is told to delete it (Delete, owner turned off) before the transaction that
     * ends the pairing deletes this phone's buddy state. Waits at most [PAIRING_END_NOTICE_MILLIS]; true when the
     * notice went out or there was nothing to tell. A step queued too long does nothing once its time has passed.
     */
    suspend fun beforePairingEnds(): Boolean {
        val deadline = clock.bootElapsedMillis() + PAIRING_END_NOTICE_MILLIS
        val told = withTimeoutOrNull(PAIRING_END_NOTICE_MILLIS) {
            command {
                val current = session
                // Whatever else happens, nothing offers, serves, receives, fetches or returns again, on this session or
                // on one that comes up before the pairing is gone: no new offer may follow the Delete, and chunks still
                // queued must not store a blob once the pairing is gone (the transaction deletes the pending key;
                // security re-review M1, third review). Always safe, so even when late.
                ending = true
                current?.let {
                    stopServing(it)
                    stopReceiving(it)
                }
                if (clock.bootElapsedMillis() > deadline) return@command failure(ErrorCode.PLATFORM_INTERNAL)
                val own = store.transaction { OwnState.parse(it.get(BuddyKeys.OWN_STATE)) }
                when {
                    own is Outcome.Failure -> own.map { }
                    (own as Outcome.Success).value == null -> Outcome.Unit
                    current == null -> failure(ErrorCode.NETWORK_UNAVAILABLE)
                    else -> {
                        val sent = sendMessage(current, BuddyMessage.Delete(BuddyDeleteReason.OwnerTurnedOff))
                        if (sent) Outcome.Unit else failure(ErrorCode.NETWORK_UNAVAILABLE)
                    }
                }
            }
        }
        return told is Outcome.Success
    }

    override fun claims(id: MessageId): Boolean = id in claimed

    override suspend fun onTransfer(epoch: Int, message: TransferMessage) {
        inputs.send(Input.Transfer(epoch, message))
    }

    // ---- Commands from Settings -------------------------------------------------------------------------------------

    /**
     * Turns buddy backup on with [secret] (a recovery code's symbols, owned by the caller) and what it carries.
     * Derives the key here (Argon2id, about a second) and the return check (SHA-256 of the return token, which every
     * Keep offer carries), seals the key under the vault key bound to the header, and builds the first blob at the
     * next established session. The secret itself is never stored.
     */
    suspend fun enable(secret: SecretBytes, parts: Int): Outcome<Unit> {
        if (parts !in 1..BuddyLimits.ALL_PARTS) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val header = BuddyHeader.fresh(random)
        val (sealedKey, check) = when (val sealed = sealDerived(secret, header)) {
            is Outcome.Failure -> return sealed
            is Outcome.Success -> sealed.value
        }
        return command {
            val state = OwnState.On(parts, header.encoded, sealedKey, Hex.of(check))
            val previous = store.transaction { tx ->
                val old = tx.get(BuddyKeys.OWN_FILE)
                tx.put(BuddyKeys.OWN_STATE, state.encode())
                tx.remove(listOf(BuddyKeys.OWN_FILE, BuddyKeys.OWN_BLOB, BuddyKeys.OWN_OFFER))
                old
            }
            previous.getOrNull()?.let { store.shredFile(it) }
            tooLarge = false
            session?.let { rebuild(it) }
            previous.map { }
        }
    }

    /** What the backup carries from now on; the next build (forced) uses it. */
    suspend fun setParts(parts: Int): Outcome<Unit> = command {
        if (parts !in 1..BuddyLimits.ALL_PARTS) return@command failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val done = store.transaction { tx ->
            val on = OwnState.parse(tx.get(BuddyKeys.OWN_STATE)) as? OwnState.On ?: return@transaction false
            tx.put(BuddyKeys.OWN_STATE, on.copy(parts = parts).encode())
            true
        }
        if (done.getOrNull() == true) session?.let { rebuild(it) }
        done.map { }
    }

    /** Turns buddy backup off: the own blob is shredded and the partner's phone told to delete its copy. */
    suspend fun disable(): Outcome<Unit> = command {
        val old = store.transaction { tx ->
            val file = tx.get(BuddyKeys.OWN_FILE)
            tx.remove(listOf(BuddyKeys.OWN_FILE, BuddyKeys.OWN_BLOB, BuddyKeys.OWN_OFFER, BuddyKeys.OWN_PARTNER))
            tx.put(BuddyKeys.OWN_STATE, OwnState.OffOwed.encode())
            file
        }
        session?.let { stopServing(it) }
        old.getOrNull()?.let { store.shredFile(it) }
        session?.let { tellOff(it) }
        old.map { }
    }

    /** After the partner deleted the copy: offer again. */
    suspend fun sendAgain(): Outcome<Unit> = command {
        val done = store.transaction { tx ->
            val view = PartnerView.parse(tx.get(BuddyKeys.OWN_PARTNER))
            tx.put(BuddyKeys.OWN_PARTNER, view.copy(deleted = false, refusedHash = null).encode())
        }
        session?.let { reoffer(it) }
        done
    }

    /** Keeper: deletes the partner's backup on this phone and tells the partner (now or at the next session). */
    suspend fun deleteKept(): Outcome<Unit> = command {
        val gone = dropKept(owed = session == null)
        session?.let { current ->
            sendMessage(current, BuddyMessage.Delete(BuddyDeleteReason.KeeperDeleted))
            sendHave(current)
        }
        gone
    }

    /** Keeper: a backup kept from an earlier pairing may go to the current partner's phone (after a re-pairing). */
    suspend fun giveBack(): Outcome<Unit> = command {
        val done = store.transaction { tx ->
            val pairing = tx.pairing() ?: return@transaction false
            val kept = StoredBlob.parse(tx.get(BuddyKeys.HELD_BLOB)) ?: return@transaction false
            val now = clock.nowEpochMillis()
            tx.put(BuddyKeys.HELD_BLOB, kept.copy(tag = bindingOf(pairing), orphanedAt = 0, seenAt = now).encode())
            true
        }
        if (done.getOrNull() == true) session?.let { sendHave(it) }
        done.map { }
    }

    /**
     * New phone: asks the partner's phone for this phone's backup (now, or at the next session) with [secret], the
     * typed recovery code's symbols (owned by the caller). The key is derived here against the header the partner's
     * phone described (Argon2id, about a second) and sealed under the vault key; every Fetch carries the return token
     * derived from it, and the partner's phone returns the backup only when that token matches (security re-review
     * M5). STORAGE_NOT_FOUND when the partner's phone described no backup; the header's own errors otherwise.
     */
    suspend fun askBack(secret: SecretBytes): Outcome<Unit> {
        val described = when (val read = store.transaction { PartnerView.parse(it.get(BuddyKeys.OWN_PARTNER)) }) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value.header ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        }
        val header = when (val parsed = BuddyHeader.parse(described)) {
            is Outcome.Failure -> return parsed
            is Outcome.Success -> parsed.value
        }
        val sealedKey = when (val sealed = sealDerived(secret, header)) {
            is Outcome.Failure -> return sealed
            is Outcome.Success -> sealed.value.first
        }
        return command {
            val done = store.transaction { tx ->
                tx.put(BuddyKeys.FETCH_KEY, FetchKey(header.encoded, sealedKey).encode())
                tx.put(BuddyKeys.FETCH_WANTED, "1")
                val view = PartnerView.parse(tx.get(BuddyKeys.OWN_PARTNER))
                tx.put(BuddyKeys.OWN_PARTNER, view.copy(denied = false).encode())
            }
            session?.let { sendFetch(it) }
            done
        }
    }

    /**
     * The key [secret] derives for [header], sealed under the vault key bound to it, and its return check. Argon2id:
     * call off the main thread, never inside the loop. The raw key and token are zeroed before this returns.
     */
    private suspend fun sealDerived(secret: SecretBytes, header: BuddyHeader): Outcome<Pair<ByteArray, ByteArray>> {
        val key = when (val derived = BuddyCipher.deriveKey(secret, header)) {
            is Outcome.Failure -> return derived
            is Outcome.Success -> derived.value
        }
        return key.use { k ->
            val check = when (val token = BuddyCipher.returnToken(k, header)) {
                is Outcome.Failure -> return token
                is Outcome.Success -> token.value.use(BuddyCipher::returnCheck)
            }
            val raw = k.read { it.copyOf() }
            val sealed = try {
                store.sealBuddyKey(header.encoded, raw)
            } finally {
                raw.fill(0)
            }
            sealed.map { it to check }
        }
    }

    /** New phone: forgets a fetched backup it cannot or will not open. */
    suspend fun forgetFetched(): Outcome<Unit> = command {
        session?.let { current -> current.receiving?.takeIf { it.slot == Slot.Fetch }?.let { stopReceiving(current) } }
        clearSlot(Slot.Fetch, wanted = true)
    }

    /**
     * Opens the fetched backup with the key the typed code derived when asking ([askBack]) and merges it (ADR-104
     * item 8): pass one reads and checks the whole blob and writes nothing; pass two reads the same vault copy again
     * and merges settings this phone never set, stickers it lacks and packs it does not have. A blob that is not the
     * one described (another header) fails as STORAGE_ARCHIVE_INVALID, damage and tampering as
     * STORAGE_ARCHIVE_UNREADABLE, before anything is written. On success the fetched copy is shredded.
     */
    suspend fun restore(): Outcome<BuddyMerged> = restoring.withLock {
        val stored = store.transaction { tx ->
            val file = tx.get(BuddyKeys.FETCH_FILE)?.let { StoredBlob.parse(tx.get(BuddyKeys.FETCH_BLOB))?.file(it) }
            file?.let { f -> FetchKey.parse(tx.get(BuddyKeys.FETCH_KEY))?.let { f to it } }
        }
        val (file, wish) = when (stored) {
            is Outcome.Failure -> return@withLock stored
            is Outcome.Success -> stored.value ?: return@withLock failure(ErrorCode.STORAGE_NOT_FOUND)
        }
        val header = when (val parsed = BuddyHeader.parse(wish.header)) {
            is Outcome.Failure -> return@withLock parsed
            is Outcome.Success -> parsed.value
        }
        val key = when (val opened = store.openBuddyKey(wish.header, wish.sealedKey)) {
            is Outcome.Failure -> return@withLock opened
            is Outcome.Success -> opened.value
        }
        key.use { BuddyRestore(store).restore(FETCHED_ID, file, it, header) }.also { result ->
            if (result is Outcome.Success) {
                command {
                    store.transaction { it.put(BuddyKeys.FETCH_RESTORED, Hex.of(file.hash)) }
                    clearSlot(Slot.Fetch, wanted = true)
                }
            }
        }
    }

    private suspend fun rebuild(current: Session) {
        current.built = false
        current.forced = true
        owner(current)
    }

    private suspend fun reoffer(current: Session) {
        current.offered = false
        owner(current)
    }

    private suspend fun command(block: suspend () -> Outcome<Unit>): Outcome<Unit> {
        val reply = CompletableDeferred<Outcome<Unit>>()
        inputs.send(Input.Run(block, reply))
        return withTimeoutOrNull(COMMAND_TIMEOUT_MILLIS) { reply.await() } ?: failure(ErrorCode.PLATFORM_INTERNAL)
    }

    // ---- The loop ---------------------------------------------------------------------------------------------------

    /** Deliberately broad: one bad input must never stop the engine (ENGINEERING_STANDARDS 2.10). */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun safely(input: Input) {
        try {
            handle(input)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            logger?.debug(TAG, FAULT)
            (input as? Input.Run)?.reply?.complete(failure(ErrorCode.PLATFORM_INTERNAL))
        } finally {
            publish()
        }
    }

    private suspend fun handle(input: Input) {
        when (input) {
            is Input.Up -> onUp(input.link)
            is Input.Down -> session?.takeIf { it.epoch == input.epoch }?.let { end(it) }
            is Input.Message -> try {
                session?.takeIf { it.epoch == input.epoch }?.let { onMessage(it, input.payload) }
            } finally {
                input.payload.fill(0)
            }
            is Input.Transfer -> session?.takeIf { it.epoch == input.epoch }?.let { onTransfer(it, input.message) }
            is Input.Tick -> session?.takeIf { it.epoch == input.epoch }?.let { onTick(it) }
            is Input.Call -> onCall(input.active)
            is Input.Resync -> session?.takeIf { it.epoch == input.epoch }?.let { onResync(it) }
            Input.Refresh -> {
                if (ending && store.transaction { it.pairing() == null }.getOrNull() == true) ending = false
                housekeep()
                if (removalPending) onRemoved()
                session?.let { owner(it) }
            }
            Input.Removed -> {
                removalPending = true
                onRemoved()
            }
            is Input.Run -> input.reply.complete(input.block())
        }
    }

    private suspend fun onUp(link: SharedLink) {
        session?.let { end(it) }
        val current = Session(link)
        session = current
        // A session with the partner a kept blob is bound to: its owner is still there (ADR-104 item 9).
        touchKept()
        housekeep()
        if (!sendOwed(current)) return
        owner(current)
        resumeReceiving(current)
        current.tick = scope.launch {
            while (true) {
                delay(TICK_MILLIS)
                inputs.send(Input.Tick(current.epoch))
            }
        }
    }

    /** What this phone owes the partner at a session start or after a resync: false when storage is locked. */
    private suspend fun sendOwed(current: Session): Boolean {
        val owed = store.transaction { tx ->
            Triple(
                OwnState.parse(tx.get(BuddyKeys.OWN_STATE)) == OwnState.OffOwed,
                tx.get(BuddyKeys.HELD_DELETE_OWED) != null,
                tx.get(BuddyKeys.FETCH_WANTED) != null && tx.get(BuddyKeys.FETCH_FILE) == null,
            )
        }.getOrNull() ?: return false
        if (owed.first) tellOff(current)
        if (owed.second && sendMessage(current, BuddyMessage.Delete(BuddyDeleteReason.KeeperDeleted))) {
            store.transaction { it.remove(listOf(BuddyKeys.HELD_DELETE_OWED)) }
        }
        sendHave(current)
        if (owed.third) sendFetch(current)
        return true
    }

    /** Messages may have been lost: everything owed goes again, and the live offer may go again. */
    private suspend fun onResync(current: Session) {
        if (!sendOwed(current)) return
        current.offered = false
        current.reoffers = 0
        owner(current)
        if (current.receiving == null) resumeReceiving(current)
    }

    /** A session with the partner: what this phone keeps or is receiving from that partner is seen now. */
    private suspend fun touchKept() {
        val now = clock.nowEpochMillis()
        store.transaction { tx ->
            val binding = tx.pairing()?.let(::bindingOf) ?: return@transaction
            // A half-received blob came from this pairing (ending one deletes it): its silence limit restarts (M2).
            Pending.parse(tx.get(BuddyKeys.HELD_PENDING))?.takeIf { now > it.seenAt }?.let {
                tx.put(BuddyKeys.HELD_PENDING, it.copy(seenAt = now).encode())
            }
            val kept = StoredBlob.parse(tx.get(BuddyKeys.HELD_BLOB)) ?: return@transaction
            if (kept.tag == binding && now > kept.seenAt) tx.put(BuddyKeys.HELD_BLOB, kept.copy(seenAt = now).encode())
        }
    }

    private fun end(ended: Session) {
        ended.tick?.cancel()
        ended.serving?.let(::closeServing)
        ended.receiving?.key?.close()
        if (session === ended) session = null
    }

    private suspend fun onCall(active: Boolean) {
        callNow = active
        val current = session ?: return
        if (active) {
            // No Abort: the item resumes after the call, from the first chunk the partial file does not hold.
            stopServing(current)
            current.receiving?.let { stopReceiving(current) }
        } else {
            owner(current)
            resumeReceiving(current)
        }
    }

    // ---- Messages ---------------------------------------------------------------------------------------------------

    private suspend fun onMessage(current: Session, payload: ByteArray) {
        val message = when (val decoded = BuddyCodec.decode(payload)) {
            is Outcome.Success -> decoded.value
            // PROTOCOL.md section 16.4: bit 30 means exactly these four messages (a new type, reason or flag needs a
            // new Caps bit), so a type 16 payload that does not decode is authenticated by the ratchet yet malformed,
            // which only a broken or hostile peer sends: the session ends as a security failure (security re-review
            // L1, ENGINEERING_STANDARDS 2.9: no unbounded stream of silently dropped input).
            is Outcome.Failure -> return current.link.abort(security = true)
        }
        try {
            when (message) {
                is BuddyMessage.Offer -> onOffer(current, message)
                is BuddyMessage.Have -> onHave(current, message)
                is BuddyMessage.Delete -> onDelete(current, message.reason)
                is BuddyMessage.Fetch -> onFetch(current, message)
            }
        } finally {
            // A transfer key or a return token: zeroed once handled (security re-review L6).
            (message as? AutoCloseable)?.close()
        }
    }

    /** The partner says what it keeps for this phone. */
    private suspend fun onHave(current: Session, have: BuddyMessage.Have) {
        val waiting = store.transaction { tx ->
            val view = PartnerView.parse(tx.get(BuddyKeys.OWN_PARTNER))
            val own = StoredBlob.parse(tx.get(BuddyKeys.OWN_BLOB))
            val held = have.held
            val refused = if (have.refused) own?.hash else view.refusedHash
            val waiting = tx.get(BuddyKeys.FETCH_WANTED) != null && tx.get(BuddyKeys.FETCH_FILE) == null &&
                tx.get(BuddyKeys.FETCH_PENDING) == null
            // The typed code did not match: the wish and its key go, and the person may type it again. So do they when
            // the keeper has nothing to give: the sealed key never outlives a fetch that can no longer happen.
            val denied = have.denied && waiting
            if (denied || (waiting && held == null)) tx.remove(listOf(BuddyKeys.FETCH_WANTED, BuddyKeys.FETCH_KEY))
            tx.put(
                BuddyKeys.OWN_PARTNER,
                PartnerView(
                    heldHash = held?.let { Hex.of(it.hash) },
                    heldSize = held?.size ?: 0,
                    storedAt = held?.storedAtMillis ?: 0,
                    refusedHash = refused,
                    deleted = view.deleted,
                    header = held?.header,
                    denied = denied || view.denied,
                ).encode(),
            )
            waiting && !denied
        }.getOrNull() == true
        // A wish to fetch meets the keeper's blob (a session start, or after "Give it back"): asked again, once more.
        if (waiting && have.held != null) sendFetch(current)
        owner(current)
    }

    private suspend fun onDelete(current: Session, reason: BuddyDeleteReason) {
        when (reason) {
            // The owner turned it off: the copy this phone keeps for this pairing goes, with any half-received one;
            // nothing is owed back. An orphan of an earlier pairing is not this partner's to delete (re-review M3).
            BuddyDeleteReason.OwnerTurnedOff -> {
                current.receiving?.takeIf { it.slot == Slot.Held }?.let { stopReceiving(current) }
                dropKept(owed = false, boundOnly = true)
                sendHave(current)
            }
            // The partner deleted this phone's backup: no more offers until this person asks again.
            BuddyDeleteReason.KeeperDeleted -> {
                stopServing(current)
                store.transaction { tx ->
                    val view = PartnerView.parse(tx.get(BuddyKeys.OWN_PARTNER))
                    tx.put(BuddyKeys.OWN_PARTNER, view.copy(heldHash = null, heldSize = 0, deleted = true).encode())
                    // A wish to fetch that nothing answered yet can no longer be met: it and its sealed key go.
                    if (tx.get(BuddyKeys.FETCH_FILE) == null && tx.get(BuddyKeys.FETCH_PENDING) == null) {
                        tx.remove(listOf(BuddyKeys.FETCH_WANTED, BuddyKeys.FETCH_KEY))
                    }
                }
            }
        }
    }

    /**
     * The owner's new phone asks for its backup: returned only when this pairing may have it (ADR-104 item 7) and the
     * Fetch proves the recovery code: SHA-256 of its token equals the check the Keep offer carried, compared in
     * constant time (security re-review M5). A wrong token is answered with Have (denied), at most
     * [MAX_FETCH_DENIALS] times a session; later Fetches of the session are ignored.
     */
    private suspend fun onFetch(current: Session, fetch: BuddyMessage.Fetch) {
        if (ending || current.denials >= MAX_FETCH_DENIALS) return
        val offer = store.transaction { tx ->
            val pairing = tx.pairing() ?: return@transaction null
            val name = tx.get(BuddyKeys.HELD_FILE) ?: return@transaction null
            val kept = StoredBlob.parse(tx.get(BuddyKeys.HELD_BLOB)) ?: return@transaction null
            if (kept.tag != bindingOf(pairing)) return@transaction null
            Triple(name, kept, LiveOffer.parse(tx.get(BuddyKeys.HELD_RETURN))?.takeIf { it.hash == kept.hash })
        }.getOrNull()
        if (offer == null) {
            sendHave(current)
            return
        }
        val (name, kept, live) = offer
        if (!proves(kept, fetch)) {
            current.denials++
            sendMessage(current, BuddyMessage.Have(keptHeld(), refused = false, denied = true))
            return
        }
        val ready = live ?: newOffer(kept.hash) ?: return
        if (live == null) store.transaction { it.put(BuddyKeys.HELD_RETURN, ready.encode()) }
        sendOffer(current, ready, BuddyPurpose.Return, kept.file(name), check = null)
    }

    /** SHA-256 of [fetch]'s token equals [kept]'s return check, in constant time; never without a check. O(1). */
    private fun proves(kept: StoredBlob, fetch: BuddyMessage.Fetch): Boolean {
        val check = kept.check?.let(Hex::parse) ?: return false
        val token = fetch.token
        return try {
            ConstantTime.equals(Sha256.digest(token), check)
        } finally {
            token.fill(0)
        }
    }

    /** Sends the Fetch: the return token derived from the sealed key the typed code made. False when it cannot. */
    private suspend fun sendFetch(current: Session): Boolean {
        if (ending) return false // Nothing is asked of a pairing that is ending (third review).
        val wish = store.transaction { FetchKey.parse(it.get(BuddyKeys.FETCH_KEY)) }.getOrNull() ?: return false
        val header = BuddyHeader.parse(wish.header).getOrNull() ?: return false
        val key = store.openBuddyKey(wish.header, wish.sealedKey).getOrNull() ?: return false
        val token = key.use { BuddyCipher.returnToken(it, header).getOrNull() } ?: return false
        val fetch = token.use { t -> t.read { BuddyMessage.Fetch(it) } }
        return try {
            sendMessage(current, fetch)
        } finally {
            fetch.close()
        }
    }

    /** An offered blob: fetched into the slot its purpose names, after every bound is checked. */
    private suspend fun onOffer(current: Session, offer: BuddyMessage.Offer) {
        if (ending) return
        val slot = if (offer.purpose == BuddyPurpose.Keep) Slot.Held else Slot.Fetch
        val accepted = store.transaction { tx ->
            val pairing = tx.pairing()
            when {
                pairing == null -> Accept.No
                slot == Slot.Fetch -> if (tx.get(BuddyKeys.FETCH_WANTED) != null) Accept.Yes else Accept.No
                // An orphan from an earlier pairing is never replaced by a new offer (ADR-104 item 7): it may be the
                // only copy of a lost phone's library. It stays until given back, deleted, or its 30 days end.
                orphaned(tx, pairing) -> Accept.Refuse
                else -> Accept.Yes
            }
        }.getOrNull() ?: return
        if (accepted == Accept.Refuse) sendMessage(current, BuddyMessage.Have(keptHeld(), refused = true))
        if (accepted != Accept.Yes) return
        val room = store.freeBytes() - FREE_MARGIN_BYTES
        if (offer.size > BuddyLimits.MAX_BLOB_BYTES || offer.size * 2 > room) {
            if (slot == Slot.Held) sendMessage(current, BuddyMessage.Have(keptHeld(), refused = true))
            return
        }
        val pending = adoptOffer(slot, offer) ?: return
        startReceiving(current, slot, pending)
    }

    private enum class Accept { Yes, No, Refuse }

    private fun orphaned(tx: BuddyTx, pairing: BuddyPairing): Boolean =
        tx.get(BuddyKeys.HELD_FILE) != null &&
            StoredBlob.parse(tx.get(BuddyKeys.HELD_BLOB))?.let { it.tag != bindingOf(pairing) } == true

    /** The offer as this slot's pending fetch: the same one resumes; a new one replaces it (its partial shredded). */
    private suspend fun adoptOffer(slot: Slot, offer: BuddyMessage.Offer): Pending? {
        val existing = store.transaction { Pending.parse(it.get(slot.pending)) }.getOrNull()
        if (existing?.id == offer.id) return existing
        val key = offer.transferKey
        val sealed = try {
            store.sealTransferKey(label(offer.id), key).getOrNull()
        } finally {
            key.fill(0)
        } ?: return null
        val partial = store.newPartial().getOrNull() ?: return null
        val check = offer.returnCheck?.let(Hex::of)
        val pending = Pending(offer.id, offer.size, Hex.of(offer.hash), sealed, partial, check, clock.nowEpochMillis())
        claimed = claimed + offer.id
        val stored = store.transaction { tx ->
            tx.put(slot.pending, pending.encode())
            tx.put(slot.partial, partial)
        }
        if (stored is Outcome.Failure) {
            store.shredPartial(partial)
            return null
        }
        existing?.let { store.shredPartial(it.partial) }
        return pending
    }

    // ---- Owner ------------------------------------------------------------------------------------------------------

    /** Builds when due and offers when the partner does not keep the newest blob. Never during a call. */
    private suspend fun owner(current: Session) {
        if (callNow || ending) return
        val own = store.transaction { OwnState.parse(it.get(BuddyKeys.OWN_STATE)) as? OwnState.On }.getOrNull()
            ?: return
        if (!current.built) {
            current.built = true
            current.checkedAt = clock.bootElapsedMillis()
            build(own, current.forced)
            current.forced = false
        }
        if (current.offered) return
        val ready = store.transaction { tx ->
            val name = tx.get(BuddyKeys.OWN_FILE) ?: return@transaction null
            val blob = StoredBlob.parse(tx.get(BuddyKeys.OWN_BLOB)) ?: return@transaction null
            val view = PartnerView.parse(tx.get(BuddyKeys.OWN_PARTNER))
            val wanted = !view.deleted && view.heldHash != blob.hash && view.refusedHash != blob.hash
            if (!wanted) return@transaction null
            Triple(name, blob, LiveOffer.parse(tx.get(BuddyKeys.OWN_OFFER))?.takeIf { it.hash == blob.hash })
        }.getOrNull() ?: return
        val (name, blob, live) = ready
        val offer = live ?: newOffer(blob.hash) ?: return
        if (live == null) store.transaction { it.put(BuddyKeys.OWN_OFFER, offer.encode()) }
        val check = Hex.parse(own.check) ?: return
        current.offered = sendOffer(current, offer, BuddyPurpose.Keep, blob.file(name), check)
        if (current.offered) {
            current.offeredAt = clock.bootElapsedMillis()
            current.requested = false
        }
    }

    /**
     * Something left the library. When the own blob no longer matches what it would carry now, it is shredded at once
     * (with its live offer) and the next session builds anew, whatever the daily limit: a deleted sticker must not
     * outlive its deletion in the backup on this phone (CLAUDE.md rule 10). O(n) for n records.
     */
    private suspend fun onRemoved() {
        // Storage locked (or failing): the removal stays pending until the next refresh (security re-review L4).
        val read = store.transaction { tx ->
            val own = OwnState.parse(tx.get(BuddyKeys.OWN_STATE)) as? OwnState.On
            own to StoredBlob.parse(tx.get(BuddyKeys.OWN_BLOB))
        }
        val (own, blob) = (read as? Outcome.Success)?.value ?: return
        if (own == null || blob == null) {
            removalPending = false
            return
        }
        val snapshot = store.snapshot(own.parts).getOrNull() ?: return
        if (fingerprint(own.parts, snapshot) == blob.tag) {
            removalPending = false
            return
        }
        val old = store.transaction { tx ->
            val file = tx.get(BuddyKeys.OWN_FILE)
            tx.remove(listOf(BuddyKeys.OWN_FILE, BuddyKeys.OWN_BLOB, BuddyKeys.OWN_OFFER))
            file
        }
        if (old is Outcome.Failure) return
        removalPending = false
        session?.let { stopServing(it) }
        old.getOrNull()?.let { store.shredFile(it) }
        session?.let { rebuild(it) }
    }

    /**
     * Builds a new blob when none exists, or when a day has passed and the content changed (ADR-104 item 6), or at
     * once when [forced] (the person changed the parts) and the content changed. The fingerprint is SHA-256 over
     * every record the blob would carry but the sticker bytes (identified by their hashes), so an unchanged library
     * costs one metadata read: O(n) for n records.
     */
    private suspend fun build(own: OwnState.On, forced: Boolean) {
        val now = clock.nowEpochMillis()
        val current = store.transaction { tx -> StoredBlob.parse(tx.get(BuddyKeys.OWN_BLOB)) }.getOrNull()
        val due = forced || current == null || now - current.at >= REFRESH_MILLIS
        val snapshot = store.snapshot(own.parts).getOrNull() ?: return
        val fingerprint = fingerprint(own.parts, snapshot)
        if (current != null && (current.tag == fingerprint || !due)) return
        val header = BuddyHeader.parse(own.header).getOrNull() ?: return
        val key = store.openBuddyKey(own.header, own.sealedKey).getOrNull() ?: return
        val written = key.use { k ->
            store.writeFile(OWN_ID, BuddyLimits.MAX_BLOB_BYTES) { out, files ->
                when (val result = BuddyBlobWriter.write(k, header, snapshot, own.parts, now, files, out)) {
                    is Outcome.Failure -> result
                    is Outcome.Success -> Outcome.Unit
                }
            }
        }
        val file = when (written) {
            is Outcome.Success -> written.value
            is Outcome.Failure -> {
                tooLarge = written.error.code == ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED
                return
            }
        }
        tooLarge = false
        val old = store.transaction { tx ->
            val previous = tx.get(BuddyKeys.OWN_FILE)
            tx.put(BuddyKeys.OWN_FILE, file.name)
            tx.put(BuddyKeys.OWN_BLOB, StoredBlob.of(file, now, fingerprint).encode())
            tx.remove(listOf(BuddyKeys.OWN_OFFER))
            previous
        }
        when (old) {
            is Outcome.Success -> old.value?.takeIf { it != file.name }?.let { store.shredFile(it) }
            is Outcome.Failure -> store.shredFile(file.name)
        }
        session?.let {
            stopServing(it)
            it.offered = false
        }
    }

    private fun fingerprint(parts: Int, snapshot: BuddySnapshot): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(parts.toByte())
        val records = snapshot.settings + snapshot.stickers.map { it.record } + snapshot.packs + snapshot.memberships
        records.forEach { record ->
            val bytes = BuddyRecordCodec.encode(record)
            digest.update(BuddyRecordCodec.type(record).toByte())
            digest.update(bytes)
            bytes.fill(0)
        }
        return PARTS_MARK + Hex.of(digest.digest())
    }

    private suspend fun tellOff(current: Session) {
        if (sendMessage(current, BuddyMessage.Delete(BuddyDeleteReason.OwnerTurnedOff))) {
            store.transaction { tx ->
                if (OwnState.parse(tx.get(BuddyKeys.OWN_STATE)) == OwnState.OffOwed) {
                    tx.remove(listOf(BuddyKeys.OWN_STATE))
                }
            }
        }
    }

    // ---- Keeper -----------------------------------------------------------------------------------------------------

    private suspend fun keptHeld(): BuddyMessage.Held? = store.transaction { tx ->
        val kept = StoredBlob.parse(tx.get(BuddyKeys.HELD_BLOB)) ?: return@transaction null
        val pairing = tx.pairing() ?: return@transaction null
        if (tx.get(BuddyKeys.HELD_FILE) == null || kept.tag != bindingOf(pairing)) return@transaction null
        val header = kept.header?.takeIf { it.size == BuddyCodec.HEADER_SIZE } ?: return@transaction null
        val hash = Hex.parse(kept.hash) ?: return@transaction null
        BuddyMessage.Held(kept.size, hash, kept.at.coerceIn(0, MAX_TIME), header)
    }.getOrNull()

    private suspend fun sendHave(current: Session) {
        sendMessage(current, BuddyMessage.Have(keptHeld(), refused = false))
    }

    /**
     * Shreds the kept blob and any pending one. [owed]: the partner is told at the next session. [boundOnly]: the kept
     * blob goes only when it is bound to the current pairing (a Delete from the partner may not destroy an orphan of
     * an earlier pairing, security re-review M3); the half-received one always goes.
     */
    private suspend fun dropKept(owed: Boolean, boundOnly: Boolean = false): Outcome<Unit> {
        val names = store.transaction { tx ->
            val kept = StoredBlob.parse(tx.get(BuddyKeys.HELD_BLOB))
            val binding = tx.pairing()?.let(::bindingOf)
            val keptGoes = !boundOnly || kept == null || kept.tag == binding
            val file = if (keptGoes) tx.get(BuddyKeys.HELD_FILE) else null
            val partial = tx.get(BuddyKeys.HELD_PARTIAL)
            tx.remove(
                if (keptGoes) {
                    BuddyKeys.ENDS_WITH_UNPAIR + BuddyKeys.HELD_RETURN
                } else {
                    listOf(BuddyKeys.HELD_PENDING, BuddyKeys.HELD_PARTIAL)
                },
            )
            if (owed) tx.put(BuddyKeys.HELD_DELETE_OWED, "1")
            file to partial
        }
        names.getOrNull()?.let { (file, partial) ->
            file?.let { store.shredFile(it) }
            partial?.let { store.shredPartial(it) }
        }
        return names.map { }
    }

    /**
     * Orphans and expiry (ADR-104 items 7 and 9): a kept blob whose pairing was replaced is marked orphaned, and
     * shredded [ORPHAN_KEEP_MILLIS] later unless the person gave it back meanwhile; a kept blob whose owner has not
     * connected for [KEEPER_SILENCE_MILLIS] is shredded (after a breakup the owner can no longer reach this phone). A
     * half-received blob (its sealed transfer key and partial file, enough for offline guessing) has the same silence
     * limit whether or not a whole one is kept (security re-review M2), and goes with an orphaned or expired kept blob.
     */
    private suspend fun housekeep() {
        val now = clock.nowEpochMillis()
        val shred = store.transaction { tx ->
            val kept = StoredBlob.parse(tx.get(BuddyKeys.HELD_BLOB))
            val binding = tx.pairing()?.let(::bindingOf)
            val pending = Pending.parse(tx.get(BuddyKeys.HELD_PENDING))
            val file = tx.get(BuddyKeys.HELD_FILE)
            val partial = tx.get(BuddyKeys.HELD_PARTIAL)
            val bound = kept != null && kept.tag == binding
            val keptGoes = when {
                kept == null -> false
                bound -> now - kept.seenAt >= KEEPER_SILENCE_MILLIS
                else -> kept.orphanedAt != 0L && now - kept.orphanedAt >= ORPHAN_KEEP_MILLIS
            }
            val orphanFound = kept != null && !bound && kept.orphanedAt == 0L
            val silent = pending != null && now - pending.seenAt >= KEEPER_SILENCE_MILLIS
            val pendingGoes = keptGoes || orphanFound || silent || (pending == null && partial != null)
            when {
                keptGoes -> tx.remove(BuddyKeys.ENDS_WITH_UNPAIR + BuddyKeys.HELD_RETURN)
                orphanFound -> {
                    tx.put(BuddyKeys.HELD_BLOB, kept.copy(orphanedAt = now).encode())
                    tx.remove(listOf(BuddyKeys.HELD_PENDING, BuddyKeys.HELD_PARTIAL, BuddyKeys.HELD_RETURN))
                }
                pendingGoes -> tx.remove(listOf(BuddyKeys.HELD_PENDING, BuddyKeys.HELD_PARTIAL))
            }
            file.takeIf { keptGoes } to partial.takeIf { pendingGoes }
        }.getOrNull()
        shred?.first?.let { store.shredFile(it) }
        shred?.second?.let { store.shredPartial(it) }
    }

    // ---- Transfers: serving -----------------------------------------------------------------------------------------

    private suspend fun newOffer(hash: String): LiveOffer? {
        val id = MessageId.of(clock.nowEpochMillis(), random.nextBytes(ID_RANDOM_BYTES))
        val key = random.nextBytes(TransferChunks.KEY_SIZE)
        return try {
            store.sealTransferKey(label(id), key).getOrNull()?.let { LiveOffer(id, it, hash) }
                ?.also { claimed = claimed + id }
        } finally {
            key.fill(0)
        }
    }

    /** [check]: the return check a Keep offer carries; null for a Return offer. The key copies are zeroed. */
    private suspend fun sendOffer(
        current: Session,
        offer: LiveOffer,
        purpose: BuddyPurpose,
        file: BuddyFile,
        check: ByteArray?,
    ): Boolean {
        val key = store.openTransferKey(label(offer.id), offer.sealedKey).getOrNull() ?: return false
        val message = key.use { k -> k.read { BuddyMessage.Offer(offer.id, purpose, file.size, file.hash, it, check) } }
        return try {
            sendMessage(current, message)
        } finally {
            message.close()
        }
    }

    /** A Request for an offer this phone holds: serving starts (or restarts) at the asked chunk. */
    private suspend fun onRequest(current: Session, request: TransferMessage.Request) {
        if (callNow) return // No answer: the partner asks again after the call (rule 16).
        if (ending) return abortServing(current, request.id, AbortReason.Unavailable)
        val found = store.transaction { tx ->
            LiveOffer.parse(tx.get(BuddyKeys.OWN_OFFER))?.takeIf { it.id == request.id }?.let { offer ->
                tx.get(BuddyKeys.OWN_FILE)?.let { name ->
                    StoredBlob.parse(tx.get(BuddyKeys.OWN_BLOB))?.takeIf { it.hash == offer.hash }
                        ?.let { Triple(offer, OWN_ID, it.file(name)) }
                }
            } ?: LiveOffer.parse(tx.get(BuddyKeys.HELD_RETURN))?.takeIf { it.id == request.id }?.let { offer ->
                tx.get(BuddyKeys.HELD_FILE)?.let { name ->
                    StoredBlob.parse(tx.get(BuddyKeys.HELD_BLOB))?.takeIf { it.hash == offer.hash }
                        ?.let { Triple(offer, KEPT_ID, it.file(name)) }
                }
            }
        }.getOrNull()
        if (found == null) {
            sendTransfer(current, TransferMessage.Abort(request.id, AbortReason.Unavailable))
            return
        }
        val (offer, fileId, file) = found
        if (!counted(current, request.id, own = fileId == OWN_ID)) return
        val chunks = TransferCodec.chunkCount(file.size)
        if (request.firstChunk !in 0 until chunks) return abortServing(current, request.id, AbortReason.Corrupt)
        val serving = current.serving?.takeIf { it.id == request.id } ?: run {
            stopServing(current)
            val key = store.openTransferKey(label(offer.id), offer.sealedKey).getOrNull() ?: return
            val first = request.firstChunk
            Serving(offer.id, fileId, file, key, chunks, first, first, clock.bootElapsedMillis())
                .also { current.serving = it }
        }
        serving.next = request.firstChunk
        serving.acked = request.firstChunk
        serving.heardAt = clock.bootElapsedMillis()
        pump(current, serving)
    }

    /**
     * A partner may restart an item a few times (stalls, cuts); beyond [MAX_REQUESTS] a Request is ignored, so no peer
     * can make this phone decrypt the blob from the start again and again (ADR-104 item 1).
     */
    private fun counted(current: Session, id: MessageId, own: Boolean): Boolean {
        val asked = (current.requests[id] ?: 0) + 1
        if (asked > MAX_REQUESTS) return false
        current.requests[id] = asked
        if (own) current.requested = true
        return true
    }

    private suspend fun onAck(current: Session, ack: TransferMessage.Ack) {
        val serving = current.serving?.takeIf { it.id == ack.id } ?: return
        if (ack.nextChunk !in serving.acked..serving.next) return
        serving.acked = ack.nextChunk
        serving.heardAt = clock.bootElapsedMillis()
        pump(current, serving)
    }

    /** Sends chunks up to [WINDOW] beyond the last Ack. O(chunk) memory; a full channel waits for the next Ack. */
    private suspend fun pump(current: Session, serving: Serving) {
        while (serving.next < serving.chunks && serving.next < serving.acked + WINDOW && !callNow) {
            val chunk = readChunk(serving) ?: return abortServing(current, serving.id, AbortReason.Unavailable)
            val index = serving.next
            val last = index == serving.chunks - 1
            val sealed = try {
                TransferChunks.seal(serving.key, serving.id.bytes, index, last, chunk).getOrNull()
            } finally {
                chunk.fill(0)
            } ?: return abortServing(current, serving.id, AbortReason.Unavailable)
            when (sendTransfer(current, TransferMessage.Chunk(serving.id, index, last, sealed))) {
                LinkSend.Sent -> serving.next++
                // The next Ack or Request moves it on; a stall shows at the next tick.
                LinkSend.Busy, LinkSend.Closed -> return
            }
        }
    }

    /** Reads chunk [Serving.next] from the vault copy, opening it again when a Request moved back. */
    private suspend fun readChunk(serving: Serving): ByteArray? {
        val offset = serving.next * TransferCodec.CHUNK_SIZE
        if (serving.stream == null || serving.streamAt != offset) {
            serving.stream?.close()
            val opened = store.openFile(serving.fileId, serving.file).getOrNull() ?: return null
            if (opened.skipUpTo(offset) != offset) return null
            serving.stream = opened
            serving.streamAt = offset
        }
        val length = TransferCodec.chunkLength(serving.file.size, serving.next)
        val chunk = ByteArray(length)
        val stream = serving.stream ?: return null
        val whole = try {
            readFully(stream, chunk)
        } catch (_: java.io.IOException) {
            false
        }
        if (!whole) {
            chunk.fill(0)
            return null
        }
        serving.streamAt += length
        return chunk
    }

    private fun InputStream.skipUpTo(count: Long): Long {
        var skipped = 0L
        val buffer = ByteArray(SKIP_BUFFER)
        while (skipped < count) {
            val n = read(buffer, 0, minOf(buffer.size.toLong(), count - skipped).toInt())
            if (n < 0) break
            skipped += n
        }
        buffer.fill(0)
        return skipped
    }

    private suspend fun abortServing(current: Session, id: MessageId, reason: AbortReason) {
        sendTransfer(current, TransferMessage.Abort(id, reason))
        if (current.serving?.id == id) stopServing(current)
    }

    private fun stopServing(current: Session) {
        current.serving?.let(::closeServing)
        current.serving = null
    }

    private fun closeServing(serving: Serving) {
        serving.stream?.close()
        serving.key.close()
    }

    /** The partner stored a blob this phone served: a Keep offer is done (it keeps it), a Return offer ends. */
    private suspend fun onDone(current: Session, done: TransferMessage.Done) {
        store.transaction { tx ->
            LiveOffer.parse(tx.get(BuddyKeys.OWN_OFFER))?.takeIf { it.id == done.id }?.let { offer ->
                val view = PartnerView.parse(tx.get(BuddyKeys.OWN_PARTNER))
                val size = StoredBlob.parse(tx.get(BuddyKeys.OWN_BLOB))?.size ?: 0
                tx.put(BuddyKeys.OWN_PARTNER, view.copy(heldHash = offer.hash, heldSize = size).encode())
                tx.remove(listOf(BuddyKeys.OWN_OFFER))
            }
            LiveOffer.parse(tx.get(BuddyKeys.HELD_RETURN))?.takeIf { it.id == done.id }?.let {
                tx.remove(listOf(BuddyKeys.HELD_RETURN))
            }
        }
        if (current.serving?.id == done.id) stopServing(current)
    }

    // ---- Transfers: receiving ---------------------------------------------------------------------------------------

    private suspend fun resumeReceiving(current: Session) {
        if (callNow || current.receiving != null) return
        for (slot in Slot.entries) {
            val pending = store.transaction { Pending.parse(it.get(slot.pending)) }.getOrNull() ?: continue
            startReceiving(current, slot, pending)
            return
        }
    }

    /** One blob at a time per phone: a new start replaces the running one (its partial file stays for later). */
    private suspend fun startReceiving(current: Session, slot: Slot, pending: Pending) {
        if (callNow || ending) return
        current.receiving?.let { stopReceiving(current) }
        val key = store.openTransferKey(label(pending.id), pending.sealedKey).getOrNull() ?: return
        val held = store.partialHeld(pending.partial, pending.size).getOrNull()
        if (held == null) {
            key.close()
            return
        }
        val chunks = TransferCodec.chunkCount(pending.size)
        val receiving = Receiving(slot, pending, key, chunks, held, clock.bootElapsedMillis())
        current.receiving = receiving
        if (held >= chunks) return finish(current, receiving)
        ask(current, receiving)
    }

    private suspend fun ask(current: Session, receiving: Receiving) {
        receiving.asks++
        receiving.heardAt = clock.bootElapsedMillis()
        sendTransfer(current, TransferMessage.Request(receiving.pending.id, receiving.next))
    }

    private suspend fun onChunk(current: Session, chunk: TransferMessage.Chunk) {
        val receiving = current.receiving?.takeIf { it.pending.id == chunk.id } ?: return
        if (callNow) return stopReceiving(current)
        // Chunks of an earlier stream still in flight after a Request are ignored, never corrupt.
        if (chunk.index != receiving.next) return
        val last = chunk.index == receiving.chunks - 1
        val opened = TransferChunks.open(receiving.key, chunk.id.bytes, chunk.index, last, chunk.sealed)
        if (opened !is Outcome.Success || chunk.last != last) return corrupt(current, receiving)
        opened.value.fill(0)
        val appended = store.appendPartial(receiving.pending.partial, receiving.pending.size, chunk.index, chunk.sealed)
        if (appended is Outcome.Failure) {
            // A chunk of the wrong length is the partner's doing (it holds the key): the item is corrupt, never
            // retried forever (security re-review L3). Anything else is this phone's storage, and resumes.
            return if (appended.error.code == ErrorCode.PROTOCOL_INVALID_FIELD) {
                corrupt(current, receiving)
            } else {
                stopReceiving(current)
            }
        }
        receiving.next++
        receiving.heardAt = clock.bootElapsedMillis()
        receiving.asks = 0
        if (receiving.next >= receiving.chunks) return finish(current, receiving)
        if (++receiving.sinceAck >= ACK_EVERY) {
            receiving.sinceAck = 0
            sendTransfer(current, TransferMessage.Ack(receiving.pending.id, receiving.next))
        }
    }

    /**
     * The whole blob is here: decrypted chunk by chunk straight into the vault under a new key while its SHA-256 is
     * computed; only a match replaces the slot's previous blob, in one transaction, and then the old file is shredded.
     */
    private suspend fun finish(current: Session, receiving: Receiving) {
        val pending = receiving.pending
        val opened = store.openPartial(pending.partial, pending.size, pending.id.bytes, receiving.key)
        val plain = when (opened) {
            is Outcome.Success -> opened.value
            is Outcome.Failure -> return failed(current, receiving, opened.error.code)
        }
        // The blob's header, copied verbatim as it streams by: the keeper hands it back in Have, never reads it.
        val head = ByteArray(BuddyCodec.HEADER_SIZE)
        val written = plain.use { input ->
            store.writeFile(receiving.slot.id, BuddyLimits.MAX_BLOB_BYTES) { out, _ ->
                copyChecked(input, out, head)
            }
        }
        val file = when (written) {
            is Outcome.Success -> written.value
            is Outcome.Failure -> return failed(current, receiving, written.error.code)
        }
        val expected = Hex.parse(pending.hash)
        if (expected == null || file.size != pending.size || !MessageDigest.isEqual(expected, file.hash)) {
            store.shredFile(file.name)
            return corrupt(current, receiving)
        }
        val swapped = swapIn(receiving, file, head)
        head.fill(0)
        if (swapped is Outcome.Failure) {
            store.shredFile(file.name)
            return stopReceiving(current)
        }
        val swap = (swapped as Outcome.Success).value
        if (!swap.stored) {
            store.shredFile(file.name)
            if (swap.previous != pending.partial) store.shredPartial(pending.partial)
            receiving.key.close()
            current.receiving = null
            return
        }
        swap.previous?.takeIf { it != file.name }?.let { store.shredFile(it) }
        store.shredPartial(pending.partial)
        receiving.key.close()
        current.receiving = null
        sendTransfer(current, TransferMessage.Done(pending.id))
        if (receiving.slot == Slot.Held) sendHave(current)
        resumeReceiving(current)
    }

    /**
     * The finishing transaction: stores [file] as the slot's blob only while this very fetch is still the slot's
     * pending one and a pairing is there. A pairing that ended meanwhile deleted the pending key, and its chunks must
     * not come back as a blob (security re-review M1). O(1) store operations.
     */
    private suspend fun swapIn(receiving: Receiving, file: BuddyFile, head: ByteArray): Outcome<Swap> {
        val pending = receiving.pending
        val slot = receiving.slot
        val now = clock.nowEpochMillis()
        return store.transaction { tx ->
            val stored = Pending.parse(tx.get(slot.pending))
            val pairing = tx.pairing()
            val same = stored != null && stored.id == pending.id && stored.partial == pending.partial &&
                stored.hash == pending.hash
            if (!same) return@transaction Swap(stored = false, previous = stored?.partial)
            if (pairing == null) {
                tx.remove(listOf(slot.pending, slot.partial))
                return@transaction Swap(stored = false, previous = null)
            }
            val previous = tx.get(slot.file)
            val blob = StoredBlob.of(file, now, bindingOf(pairing))
            val kept = if (slot == Slot.Held) blob.copy(check = pending.check, header = head.copyOf()) else blob
            tx.put(slot.file, file.name)
            tx.put(slot.blob, kept.encode())
            tx.remove(listOf(slot.pending, slot.partial))
            if (slot == Slot.Fetch) tx.remove(listOf(BuddyKeys.FETCH_WANTED))
            if (slot == Slot.Held) tx.remove(listOf(BuddyKeys.HELD_RETURN))
            Swap(stored = true, previous = previous)
        }
    }

    /** What the finishing transaction did: [stored] the blob, and the slot's previous file (or the pending partial). */
    private class Swap(val stored: Boolean, val previous: String?)

    /**
     * Copies the decrypted partial into the vault file, and its first bytes into [head]. A read that fails is the
     * chunks failing to open (corrupt); a write that fails is this phone's storage (kept for later).
     */
    private fun copyChecked(input: InputStream, out: java.io.OutputStream, head: ByteArray): Outcome<Unit> {
        val buffer = ByteArray(COPY_BUFFER)
        var result: Outcome<Unit>? = null
        var headAt = 0
        while (result == null) {
            val n = readOrNull(input, buffer)
            if (n != null && n > 0 && headAt < head.size) {
                val take = minOf(n, head.size - headAt)
                buffer.copyInto(head, headAt, 0, take)
                headAt += take
            }
            result = when {
                n == null -> failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
                n < 0 -> Outcome.Unit
                writes(out, buffer, n) -> null
                else -> failure(ErrorCode.STORAGE_IO)
            }
        }
        buffer.fill(0)
        return result
    }

    private fun readOrNull(input: InputStream, buffer: ByteArray): Int? = try {
        input.read(buffer)
    } catch (_: java.io.IOException) {
        null
    }

    private fun writes(out: java.io.OutputStream, buffer: ByteArray, count: Int): Boolean = try {
        out.write(buffer, 0, count)
        true
    } catch (_: java.io.IOException) {
        false
    }

    /**
     * A finish that failed, by its typed cause: only what the partner sent (chunks that do not open, a damaged
     * partial) is corrupt; this phone's own trouble (locked, I/O, a full disk) keeps the partial so it resumes, and a
     * full disk on the keeper is answered as refused (no room), not as damage.
     */
    private suspend fun failed(current: Session, receiving: Receiving, code: ErrorCode) {
        when (code) {
            ErrorCode.CRYPTO_AUTHENTICATION_FAILED, ErrorCode.STORAGE_CORRUPT -> corrupt(current, receiving)
            ErrorCode.STORAGE_FULL, ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED -> {
                stopReceiving(current)
                current.receivingHeld = true
                if (receiving.slot == Slot.Held) sendMessage(current, BuddyMessage.Have(keptHeld(), refused = true))
            }
            else -> {
                stopReceiving(current)
                current.receivingHeld = true
            }
        }
    }

    /** A chunk that does not open, or a hash that does not match: this item is dropped; the kept blob stays. */
    private suspend fun corrupt(current: Session, receiving: Receiving) {
        sendTransfer(current, TransferMessage.Abort(receiving.pending.id, AbortReason.Corrupt))
        receiving.key.close()
        current.receiving = null
        clearSlot(receiving.slot, wanted = false)
        if (receiving.slot == Slot.Held) sendMessage(current, BuddyMessage.Have(keptHeld(), refused = true))
    }

    /** Stops receiving; the partial file stays and resumes later. */
    private fun stopReceiving(current: Session) {
        current.receiving?.key?.close()
        current.receiving = null
    }

    /** Forgets a slot's pending fetch (and, with [wanted], the fetched blob and the wish); shreds what it named. */
    private suspend fun clearSlot(slot: Slot, wanted: Boolean): Outcome<Unit> {
        val names = store.transaction { tx ->
            val partial = tx.get(slot.partial)
            val file = if (wanted && slot == Slot.Fetch) tx.get(slot.file) else null
            tx.remove(listOf(slot.pending, slot.partial))
            if (wanted && slot == Slot.Fetch) {
                tx.remove(listOf(slot.file, slot.blob, BuddyKeys.FETCH_WANTED, BuddyKeys.FETCH_KEY))
            }
            partial to file
        }
        names.getOrNull()?.let { (partial, file) ->
            partial?.let { store.shredPartial(it) }
            file?.let { store.shredFile(it) }
        }
        return names.map { }
    }

    private suspend fun onAbort(current: Session, abort: TransferMessage.Abort) {
        if (current.serving?.id == abort.id) stopServing(current)
        val receiving = current.receiving?.takeIf { it.pending.id == abort.id } ?: return
        receiving.key.close()
        current.receiving = null
        clearSlot(receiving.slot, wanted = false)
    }

    private suspend fun onTransfer(current: Session, message: TransferMessage) {
        when (message) {
            is TransferMessage.Request -> onRequest(current, message)
            is TransferMessage.Chunk -> onChunk(current, message)
            is TransferMessage.Ack -> onAck(current, message)
            is TransferMessage.Done -> onDone(current, message)
            is TransferMessage.Abort -> onAbort(current, message)
        }
    }

    /** Stalls: a receiver that heard nothing asks again (at most [MAX_ASKS] times); a silent serve stops. */
    private suspend fun onTick(current: Session) {
        val now = clock.bootElapsedMillis()
        current.receiving?.let { receiving ->
            if (now - receiving.heardAt >= STALL_MILLIS) {
                if (receiving.asks >= MAX_ASKS) stopReceiving(current) else ask(current, receiving)
            }
        }
        current.serving?.let { serving ->
            if (now - serving.heardAt >= SERVE_SILENCE_MILLIS) stopServing(current)
        }
        if (current.receiving == null && !current.receivingHeld) resumeReceiving(current)
        // An offer that met silence (lost before the partner's bits arrived, say) goes again, a few times a session.
        if (unanswered(current, now)) {
            current.reoffers++
            current.offered = false
            owner(current)
        }
        // A session that stays up for days still refreshes at most daily (ADR-104 item 6).
        if (current.built && now - current.checkedAt >= REFRESH_MILLIS) {
            current.built = false
            owner(current)
        }
    }

    /** The live offer went out, nothing asked for it within [STALL_MILLIS], and it may go again this session. */
    private fun unanswered(current: Session, now: Long): Boolean {
        val silent = current.offered && !current.requested && current.serving == null
        val due = now - current.offeredAt >= STALL_MILLIS && current.reoffers < MAX_REOFFERS
        return silent && due && !callNow
    }

    // ---- Sending ----------------------------------------------------------------------------------------------------

    private suspend fun sendMessage(current: Session, message: BuddyMessage): Boolean {
        val bytes = BuddyCodec.encode(message).getOrNull() ?: return false
        return try {
            current.link.send(bytes) == LinkSend.Sent
        } finally {
            bytes.fill(0)
        }
    }

    private suspend fun sendTransfer(current: Session, message: TransferMessage): LinkSend {
        val bytes = TransferCodec.encode(message).getOrNull() ?: return LinkSend.Closed
        return transferSend.send(current.epoch, bytes)
    }

    // ---- Status -----------------------------------------------------------------------------------------------------

    private suspend fun publish() {
        val read = store.transaction { tx ->
            Snapshot(
                own = OwnState.parse(tx.get(BuddyKeys.OWN_STATE)),
                blob = StoredBlob.parse(tx.get(BuddyKeys.OWN_BLOB)),
                view = PartnerView.parse(tx.get(BuddyKeys.OWN_PARTNER)),
                kept = StoredBlob.parse(tx.get(BuddyKeys.HELD_BLOB))?.takeIf { tx.get(BuddyKeys.HELD_FILE) != null },
                binding = tx.pairing()?.let(::bindingOf),
                fetched = tx.get(BuddyKeys.FETCH_FILE)?.let { name ->
                    StoredBlob.parse(tx.get(BuddyKeys.FETCH_BLOB))?.file(name)
                },
                fetching = Pending.parse(tx.get(BuddyKeys.FETCH_PENDING)),
                wanted = tx.get(BuddyKeys.FETCH_WANTED) != null,
                restored = tx.get(BuddyKeys.FETCH_RESTORED),
                ids = setOfNotNull(
                    LiveOffer.parse(tx.get(BuddyKeys.OWN_OFFER))?.id,
                    LiveOffer.parse(tx.get(BuddyKeys.HELD_RETURN))?.id,
                    Pending.parse(tx.get(BuddyKeys.HELD_PENDING))?.id,
                    Pending.parse(tx.get(BuddyKeys.FETCH_PENDING))?.id,
                ),
            )
        }
        val snapshot = (read as? Outcome.Success)?.value ?: run {
            // Locked: nothing is claimed and nothing shows.
            claimed = emptySet()
            statusFlow.value = BuddyStatus()
            return
        }
        claimed = snapshot.ids
        statusFlow.value = BuddyStatus(
            own = ownStatus(snapshot),
            kept = snapshot.kept?.let { BuddyKept(it.size, it.at, orphaned = it.tag != snapshot.binding) },
            fetch = fetchStatus(snapshot),
        )
    }

    private class Snapshot(
        val own: OwnState?,
        val blob: StoredBlob?,
        val view: PartnerView,
        val kept: StoredBlob?,
        val binding: String?,
        val fetched: BuddyFile?,
        val fetching: Pending?,
        val wanted: Boolean,
        val restored: String?,
        val ids: Set<MessageId>,
    )

    private fun ownStatus(snapshot: Snapshot): BuddyOwn {
        val on = snapshot.own as? OwnState.On ?: return BuddyOwn.Off
        val blob = snapshot.blob
        return BuddyOwn.On(
            parts = on.parts,
            size = blob?.size,
            builtAt = blob?.at,
            partnerKeeps = blob != null && snapshot.view.heldHash == blob.hash,
            refused = blob != null && snapshot.view.refusedHash == blob.hash,
            deleted = snapshot.view.deleted,
            tooLarge = tooLarge,
        )
    }

    private fun fetchStatus(snapshot: Snapshot): BuddyFetch {
        snapshot.fetched?.let { return BuddyFetch.Ready(it.size) }
        val receiving = session?.receiving?.takeIf { it.slot == Slot.Fetch }
        if (receiving != null) {
            val done = minOf(receiving.next * TransferCodec.CHUNK_SIZE, receiving.pending.size)
            return BuddyFetch.Fetching(done, receiving.pending.size)
        }
        snapshot.fetching?.let { return BuddyFetch.Fetching(0, it.size) }
        if (snapshot.wanted) return BuddyFetch.Fetching(0, snapshot.view.heldSize)
        val held = snapshot.view.heldHash
        // With the backup on, an older one the keeper gave back (it refused the newest while keeping that one) is
        // offered too, so a re-paired phone can bring back the lost phone's library before sending its own.
        val blob = snapshot.blob
        val offerable = snapshot.own !is OwnState.On ||
            (blob != null && snapshot.view.refusedHash == blob.hash && held != blob.hash)
        // Asking needs the header the keeper described: the return token is derived against it.
        val askable = held != null && snapshot.view.header != null
        if (offerable && askable && held != snapshot.restored) {
            return BuddyFetch.Available(snapshot.view.heldSize, snapshot.view.storedAt, snapshot.view.denied)
        }
        return BuddyFetch.None
    }

    companion object {
        /** Vault binding ids of the three blob slots (the file key's associated data). */
        const val OWN_ID = "buddy.own"
        const val KEPT_ID = "buddy.held"
        const val FETCHED_ID = "buddy.fetch"

        /** At most one build a day while the content changes (ADR-104 item 6). */
        const val REFRESH_MILLIS = 24L * 60 * 60 * 1000

        /** A blob kept from a replaced pairing stays this long for the owner's new phone, then goes. */
        const val ORPHAN_KEEP_MILLIS = 30L * 24 * 60 * 60 * 1000

        /** A kept blob whose owner has not connected this long is shredded (ADR-104 item 9; stated in Settings). */
        const val KEEPER_SILENCE_MILLIS = 90L * 24 * 60 * 60 * 1000

        /** The longest a removal waits for the Delete to go out (within PairingEndingNotice.MAX_WAIT_MILLIS). */
        const val PAIRING_END_NOTICE_MILLIS = 4_000L

        /** Requests answered per served item and session; TransferEngine bounds attachments alike. */
        const val MAX_REQUESTS = 16

        /** Fetches with a wrong token answered per session; later ones are ignored (security re-review M5). */
        const val MAX_FETCH_DENIALS = 4

        /** Times a live offer that met silence goes again in one session. */
        const val MAX_REOFFERS = 3

        /** Room kept free beyond the partial file and the vault copy. */
        const val FREE_MARGIN_BYTES = 64L * 1024 * 1024

        const val WINDOW = 32L
        const val ACK_EVERY = 16
        const val MAX_ASKS = 8
        const val TICK_MILLIS = 10_000L
        const val STALL_MILLIS = 30_000L
        const val SERVE_SILENCE_MILLIS = 60_000L
        private const val INPUT_CAPACITY = 64
        private const val COMMAND_TIMEOUT_MILLIS = 120_000L
        private const val ID_RANDOM_BYTES = 10
        private const val SKIP_BUFFER = 16 * 1024
        private const val COPY_BUFFER = 64 * 1024
        private const val MAX_TIME = BuddyCodec.MAX_TIME
        private const val PARTS_MARK = "f1:"

        private val TAG = LogTag.of("Buddy")
        private val FAULT = LogEvent.of("buddy.fault")

        /** What binds a kept blob to a pairing: the same relationship keeps its pairing time across a restore swap. */
        internal fun bindingOf(pairing: BuddyPairing): String = "p" + pairing.pairedAtMillis

        private fun label(id: MessageId) = "buddy:" + id.text
    }
}
