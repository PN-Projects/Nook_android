package nook.feature.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.TransferChunks
import nook.core.history.RestoreAnswer
import nook.core.history.RestoreMediaGrant
import nook.core.history.RestoreServe
import nook.core.history.buddy.BuddyTransfers
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.transfer.AbortReason
import nook.core.protocol.transfer.DecodedTransfer
import nook.core.protocol.transfer.TransferCodec
import nook.core.protocol.transfer.TransferMessage
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.PartnerFeatures
import nook.core.rtc.TransferInbound
import nook.core.rtc.TransferTransport
import nook.core.stickers.webp.WebPContainer
import nook.core.stickers.webp.WebPInfo
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageKind
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.StickerSource
import nook.core.storage.db.TransferState
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Progress of the transfer running now in one direction, for the screen; never names a file. */
data class TransferProgress(val messageId: String, val done: Long, val total: Long)

/**
 * Moves attachment files on the transfer channel (PROTOCOL.md section 7, ADR-068). The offer, with the content hash
 * and the transfer key, travels in the chat ratchet (ChatEngine); this engine moves the sealed chunks.
 *
 * - **The receiver pulls**, one item at a time, in the protocol's order (voice notes, photos, videos, files, oldest
 *   first), and only accepted items while incoming media is not paused (FR-MEDIA-6). It appends chunks still sealed
 *   to a partial file, so a disconnect or a restart resumes from the first chunk not held.
 * - **No plaintext file:** the complete partial file is decrypted as a stream into the vault under a new per-file key
 *   while its SHA-256 is computed; a mismatch with the offer is corrupt. Only then is Done sent and the transfer key
 *   dropped (the sender drops its copy on Done).
 * - **The sender** answers a Request with at most [WINDOW] chunks beyond the last Ack, reading the vault file one chunk
 *   at a time. A chunk the channel had no room for is kept and offered again, never sealed twice. During a call the
 *   session manager paces the channel below the media (rule 16).
 * - **Failures:** an authenticated but wrong payload fails only its item (Abort, corrupt); a payload that fails the
 *   session layer ended the session before it got here. A locked store pauses everything until the next session.
 *
 * One writer: every input goes through one bounded channel ([INPUT_CAPACITY]). Memory is O(chunk) per direction.
 */
// One state machine on one single-writer channel, like ChatEngine; its handlers are small and private.
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass")
class TransferEngine(
    private val transport: TransferTransport,
    private val store: ChatStore,
    private val files: AttachmentFiles,
    /** The verified partner's pairing; nothing of an earlier pairing is ever served (security review H1). */
    private val pairing: suspend () -> ChatPairing?,
    private val scope: CoroutineScope,
    private val logger: NookLogger? = null,
    /** Wall-clock milliseconds, for the delivered time a Done implies. */
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Serves restored items' files to the partner's new phone (ADR-073 item 5); null: this phone serves none. It
     * never changes this phone's own rows: a restored item fails or finishes only on the phone fetching it.
     */
    private val restoreGrant: RestoreMediaGrant? = null,
    /**
     * Buddy backup blobs (ADR-104): frames of the ids it claims go to it, not to chat's items. It runs its own
     * transfers over this channel; null: this phone moves none.
     */
    private val buddy: BuddyTransfers? = null,
) {
    private sealed interface Input {
        class Link(val link: ChatLink?) : Input

        class Features(val features: PartnerFeatures?) : Input

        class Frame(val inbound: TransferInbound) : Input

        data object Wake : Input

        /** Restored files were given up: their partial files are shredded, with or without a session. */
        data object Sweep : Input

        class Pump(val session: Session) : Input

        /** Every [TICK] while something moves: finds stalls (a lost Request or Ack, a sender that stopped). */
        class Tick(val session: Session) : Input

        class Command(val command: TransferCommand, val reply: CompletableDeferred<Outcome<Unit>>) : Input
    }

    /**
     * Requests served for one item since its Acks last reached [highest], the furthest any Ack went. [sentFurthest]:
     * one past the furthest chunk this phone sealed for it in this session; progress the partner claims beyond it was
     * never sent, so it buys no new reads (protocol review round 3, M3).
     */
    private class RequestCount {
        var served = 0
        var highest = 0L
        var sentFurthest = 0L

        /** Chunks sealed for this item in this session, at most SEAL_COPIES copies plus MAX_REPEATS windows. */
        var sealed = 0L
    }

    private class Receiving(
        val id: MessageId,
        val attachmentId: String,
        val size: Long,
        val partial: String,
        val key: SecretBytes,
        contentHash: ByteArray,
        var next: Long,
        /** A sticker: checked as canonical WebP and kept by the sticker library, not the attachment row (ADR-070). */
        val sticker: Boolean,
        /** A restored item (ADR-073): it waits while a call is active, and stops at its next chunk when one starts. */
        val restore: Boolean,
    ) {
        val contentHash: ByteArray = contentHash.copyOf()
        val total = TransferCodec.chunkCount(size)
        var unacked = 0

        /** Ticks with no chunk; at [RECEIVE_IDLE_TICKS] the item is asked for again, at most [MAX_ASKS] times. */
        var idleTicks = 0
        var asks = 0

        /**
         * A Request was just sent: chunks of an earlier stream may still be in flight, past what this side holds (it
         * dropped some while paused). Until the chunk it asked for arrives, any other index is ignored, never corrupt
         * (protocol re-review H1). The channel is ordered, so that chunk ends the overlap exactly.
         */
        var resync = false
    }

    private class Sending(
        val id: MessageId,
        val attachmentId: String,
        val size: Long,
        val key: SecretBytes,
        val source: ChunkSource,
        var next: Long,
        /** A restored item served under the grant: this phone's own row is never written (ADR-073 item 5). */
        val restore: Boolean,
        /** The grant it is served under: when that ends (a new generation, or its time), the stream stops. */
        val grantGeneration: Long,
        val until: Long,
    ) {
        val total = TransferCodec.chunkCount(size)
        var acked = next

        /** Ticks with no Ack or Request; at [SEND_IDLE_TICKS] this side stops serving (the partner asks again). */
        var idleTicks = 0

        /** A sealed chunk the channel had no room for: offered again as is. */
        var pending: ByteArray? = null
    }

    private class Session(val link: ChatLink) {
        var features: Long = 0
        var receiving: Receiving? = null
        var sending: Sending? = null

        /** Items that cannot start in this session (no space, storage trouble): bounded by [MAX_SKIPPED]. */
        val skipped = HashSet<String>()

        /**
         * Items that stalled, resting before they are asked for again (ADR-084): a stall is usually the path, not the
         * item, so it is retried with exponential back-off instead of waiting for the next session. Bounded by
         * [MAX_SKIPPED]; past [MAX_RESTS] rounds an item is skipped for the session as before.
         */
        val resting = HashMap<String, Rest>()

        /** Ticks seen by this session: the clock resting items wait on. */
        var ticks = 0L
        var malformed = 0
        var halted = false
        var pumpQueued = false
        var tickQueued = false

        /** The owed Done messages were sent again in this session. */
        var doneResent = false

        /**
         * Requests per item without progress: bounds the reads and seals small messages can cause (security L1). Only
         * items this phone really serves are counted, at most [MAX_REQUEST_IDS] per session, and none is ever
         * forgotten within it: Requests for made-up ids cannot push a real item's count out and reset its budget
         * (round 4, M1). Past the cap, a new item waits for the next session.
         */
        val requests = HashMap<MessageId, RequestCount>()

        val epoch: Int get() = link.epoch
        val allowed: Boolean get() = !halted && ProtocolFeatures.has(features, ProtocolFeatures.ATTACHMENTS)
    }

    private class Rest(val rounds: Int, val until: Long)

    private enum class Begin { Started, Finished, Skip }

    private val inputs = Channel<Input>(INPUT_CAPACITY)

    /** Wakes never get lost to a full input channel: they collapse into one, sent on with back-pressure. */
    private val wakes = Channel<Unit>(Channel.CONFLATED)

    /**
     * The pause setting as the person last set it, read on every chunk without a query (security re-review M1).
     * Written only by [mediaPaused], after the setting is stored; the stored setting stays the truth for starting.
     */
    @Volatile
    private var pausedNow = false

    /** A call is active: restored items wait (ADR-073 item 7, CLAUDE.md rule 16). Written only by [callActive]. */
    @Volatile
    private var callNow = false
    private var session: Session? = null

    /** Ids moving now, read by [release] from other coroutines; written only by the loop. */
    @Volatile
    private var activeIds: Set<String> = emptySet()

    /** Features that arrived before their session's link. */
    private var announced: PartnerFeatures? = null
    private var started = false
    private val incomingState = MutableStateFlow<TransferProgress?>(null)
    private val outgoingState = MutableStateFlow<TransferProgress?>(null)

    /** The item being received now, in chunks. */
    val incoming: StateFlow<TransferProgress?> = incomingState.asStateFlow()

    /** The item being sent now, in chunks the partner acknowledged. */
    val outgoing: StateFlow<TransferProgress?> = outgoingState.asStateFlow()

    private val activityCount = AtomicLong()

    @Volatile
    private var finishingNow = false

    /**
     * Changes with every chunk sealed for sending, received or acknowledged (ADR-084, the delivery hold's progress):
     * finer than [outgoing], which moves only on an Ack every 16 chunks (protocol review M3).
     */
    val activity: Long get() = activityCount.get()

    /** A received file is being completed into the vault: local work bounded by its size, no partner stretches it. */
    val finishing: Boolean get() = finishingNow

    fun start() {
        check(!started) { "Invariant: started once" }
        started = true
        scope.launch {
            transport.link.distinctUntilChangedBy { it?.epoch }.collect { inputs.send(Input.Link(it)) }
        }
        scope.launch { transport.partnerFeatures.collect { inputs.send(Input.Features(it)) } }
        scope.launch { transport.transferInbound.collect { inputs.send(Input.Frame(it)) } }
        scope.launch { for (wake in wakes) inputs.send(Input.Wake) }
        scope.launch { for (input in inputs) safely(input) }
        // Partial files of items given up while this process was gone.
        sweepAbandoned()
    }

    /**
     * Restored files were given up (Cancel, or past the source's grant): their partial files are shredded now, even
     * with no session up (security re-review L-C). Never blocks.
     */
    fun sweepAbandoned() {
        if (inputs.trySend(Input.Sweep).isFailure) scope.launch { inputs.send(Input.Sweep) }
    }

    /** Something changed in storage (a new offer, a setting): look for work. Never blocks, never lost. */
    fun wake() {
        wakes.trySend(Unit)
    }

    /**
     * The person paused or resumed incoming media (FR-MEDIA-6). Takes effect on the next chunk, even before the
     * wake that follows is handled.
     */
    fun mediaPaused(paused: Boolean) {
        pausedNow = paused
        wake()
    }

    /**
     * A call started or ended. Restored items, bulk with no one waiting on them, do not start during a call, and a
     * running one stops at its next chunk, its partial file kept; live offers go on, paced below the media.
     */
    fun callActive(active: Boolean) {
        callNow = active
        wake()
    }

    /** Fetch this offer (the person tapped it). */
    suspend fun accept(messageId: String): Outcome<Unit> = command(TransferCommand.Accept(messageId))

    /** Refuse this offer: the partner is told, the key and thumbnail are shredded (PROTOCOL.md section 7). */
    suspend fun decline(messageId: String): Outcome<Unit> = command(TransferCommand.Decline(messageId))

    /** Stop sending an own item: it fails on both phones. */
    suspend fun cancel(messageId: String): Outcome<Unit> = command(TransferCommand.Cancel(messageId))

    /**
     * Message [messageId] was deleted or expired and its attachment is about to be crypto-shredded (FR-MEDIA-8):
     * whatever is moving for it stops first, so no stream reads a file being shredded. The wait is bounded, so the
     * caller (the chat engine's single writer) can never be held up by this one.
     */
    suspend fun release(messageId: String) {
        // Most deleted messages move nothing: no wait at all for them (protocol review M1).
        if (messageId !in activeIds) return
        withTimeoutOrNull(RELEASE_WAIT) { command(TransferCommand.Release(messageId)) }
    }

    private suspend fun command(command: TransferCommand): Outcome<Unit> {
        val reply = CompletableDeferred<Outcome<Unit>>()
        inputs.send(Input.Command(command, reply))
        return reply.await()
    }

    /** Deliberately broad: one bad input must never stop transfers (ENGINEERING_STANDARDS 2.10). */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun safely(input: Input) {
        try {
            val before = session?.receiving
            handle(input)
            session?.let { current ->
                // Looking for work costs a query: only when it may have changed, not on every chunk (protocol M4).
                val ended = before != null && current.receiving == null
                val looks = input !is Input.Frame && input !is Input.Pump && input !is Input.Tick
                if (current.receiving == null && (ended || looks)) startNext(current)
                resendDone(current)
                val moving = current.receiving != null || current.sending != null
                if (moving || current.resting.values.any { it.until > current.ticks }) scheduleTick(current)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            logger?.debug(TAG, FAULT)
            (input as? Input.Command)?.reply?.complete(failure(ErrorCode.PLATFORM_INTERNAL))
        } finally {
            publishActive()
        }
    }

    /** What [release] waits for; published as soon as an item starts moving, not only after the input. */
    private fun publishActive() {
        activeIds = session?.let { setOfNotNull(it.receiving?.id?.text, it.sending?.id?.text) }.orEmpty()
    }

    private suspend fun handle(input: Input) {
        when (input) {
            is Input.Link -> onLink(input.link)
            is Input.Features -> onFeatures(input.features)
            is Input.Frame -> sessionFor(input.inbound.epoch)?.let { onFrame(it, input.inbound) }
            Input.Wake -> session?.let {
                pauseIfAsked(it)
                it.receiving?.takeIf { receiving -> receiving.restore && callNow }
                    ?.let { receiving -> stopReceiving(it, receiving, skip = false) }
                yieldToLive(it)
                it.sending?.let { sending ->
                    when {
                        grantEnded(sending) -> endRestoreStream(it, sending)
                        // Rule 16 on the serving side too: no Abort, so the item resumes after the call.
                        sending.restore && callNow -> stopSending(it, sending, null)
                    }
                }
            }
            Input.Sweep -> shredAbandoned(session)
            // Keyed by the session object, so a session rebuilt with the same epoch never runs two chains.
            is Input.Pump -> session?.takeIf { it === input.session }?.let {
                it.pumpQueued = false
                pump(it)
            }
            is Input.Tick -> session?.takeIf { it === input.session }?.let {
                it.tickQueued = false
                onTick(it)
            }
            is Input.Command -> {
                input.reply.complete(onCommand(input.command))
                // A live offer just accepted goes before a restored item already running (protocol review M5).
                session?.let { yieldToLive(it) }
            }
        }
    }

    /**
     * A restored item gives way to an accepted live offer (ADR-073 item 7): it stops, its partial file kept, and the
     * next start takes the live one. One short indexed read, only while a restored item runs.
     */
    private suspend fun yieldToLive(current: Session) {
        val receiving = current.receiving?.takeIf { it.restore } ?: return
        val live = store.transaction { it.transfers.waitingIncoming(1) }
        // Only a live item that can start now: one resting after a stall does not stop the restored item (review M4).
        if ((live as? Outcome.Success)?.value?.any { ready(current, it.id) } == true) {
            stopReceiving(current, receiving, skip = false)
        }
    }

    /**
     * Restored items given up whose partial files remain: each is shredded, a running one stopped first, and its name
     * cleared once the file is gone (a name that cannot be shredded stays for the next sweep; the startup sweep
     * shreds any file no row names). [MAX_SHRED] per pass, another pass queued while a full one cleared something.
     * Runs only after a give-up and at start, not on every wake: the query reads the unaccepted restored rows, O(m).
     */
    private suspend fun shredAbandoned(current: Session?) {
        val abandoned = (store.transaction { it.transfers.abandonedPartials(MAX_SHRED) } as? Outcome.Success)?.value
        var cleared = 0
        abandoned.orEmpty().forEach { row ->
            current?.receiving?.takeIf { it.attachmentId == row.id }?.let { stopReceiving(current, it) }
            val name = row.partialFileName ?: return@forEach
            val shred = files.shredPartial(name)
            val gone = shred is Outcome.Success || (shred as Outcome.Failure).error.code == ErrorCode.STORAGE_NOT_FOUND
            if (gone && store.transaction { it.transfers.clearPartial(row.id) } is Outcome.Success) cleared++
        }
        if (abandoned.orEmpty().size == MAX_SHRED && cleared > 0) sweepAbandoned()
    }
    // ---- Sessions ---------------------------------------------------------------------------------------------------

    private fun onLink(link: ChatLink?) {
        // The same session again (a frame brought it in first): nothing changes.
        if (link != null && session?.epoch == link.epoch) return
        // A late "ended" for the session before the one a frame already brought in (protocol re-review L4).
        if (link == null && session != null && transport.link.value?.epoch == session?.epoch) return
        session?.let(::close)
        session = link?.let(::Session)?.also { fresh ->
            val known = announced?.takeIf { it.epoch == fresh.epoch }
                ?: transport.partnerFeatures.value?.takeIf { it.epoch == fresh.epoch }
            known?.let { fresh.features = it.features }
        }
    }

    /**
     * The session a frame belongs to. Link, features and frames come through separate flows, so a frame of the session
     * that is up now brings its link in first (protocol review H1): an early Request is never dropped.
     */
    private fun sessionFor(epoch: Int): Session? {
        session?.takeIf { it.epoch == epoch }?.let { return it }
        val known = transport.link.value?.takeIf { it.epoch == epoch } ?: return null
        onLink(known)
        return session?.takeIf { it.epoch == epoch }
    }

    private fun onFeatures(features: PartnerFeatures?) {
        announced = features
        val current = session ?: return
        if (features?.epoch == current.epoch) current.features = features.features
    }

    /** The session ended: keys are zeroed and the vault file closed; partial files stay for the resume. */
    private fun close(ended: Session) {
        ended.receiving?.key?.close()
        ended.receiving = null
        ended.sending?.let(::closeSending)
        ended.sending = null
        ended.halted = true
        incomingState.value = null
        outgoingState.value = null
    }

    private fun closeSending(sending: Sending) {
        sending.key.close()
        sending.source.close()
        sending.pending = null
        outgoingState.value = null
    }

    // ---- Receiving --------------------------------------------------------------------------------------------------

    /** Starts the next accepted item, if any, unless one is running or incoming media is paused. */
    private suspend fun startNext(current: Session) {
        if (!current.allowed || current.receiving != null) return
        if (storedPause()) return
        // Items finished at once (a sticker already held) do not use up the starts: a burst of them must not hold
        // back the item behind it (protocol review M6A M5). Each finish removes its row, so the loop is bounded by
        // the waiting items plus MAX_STARTS.
        var starts = 0
        while (starts < MAX_STARTS) {
            if (current.skipped.size >= MAX_SKIPPED) return
            val candidate = nextCandidate(current) ?: return
            when (begin(current, candidate)) {
                Begin.Started -> return
                Begin.Finished -> if (candidate.kind != MessageKind.Sticker) starts++
                Begin.Skip -> {
                    current.skipped += candidate.id
                    starts++
                }
            }
        }
    }

    /**
     * Live offers first, then restored items the person chose, newest first, and those only outside a call
     * (ADR-073 item 7). Two short indexed reads at most.
     */
    private suspend fun nextCandidate(current: Session): AttachmentEntity? {
        val live = store.transaction { it.transfers.waitingIncoming(CANDIDATES) }
        (live as? Outcome.Success)?.value?.firstOrNull { ready(current, it.id) }?.let { return it }
        if (callNow) return null
        val restored = store.transaction { it.transfers.waitingRestored(CANDIDATES) }
        return (restored as? Outcome.Success)?.value?.firstOrNull { ready(current, it.id) }
    }

    /** Neither skipped for this session nor resting after a stall. O(1). */
    private fun ready(current: Session, id: String): Boolean {
        if (id in current.skipped) return false
        val rest = current.resting[id] ?: return true
        return rest.until <= current.ticks
    }

    private suspend fun begin(current: Session, row: AttachmentEntity): Begin {
        val id = MessageId.parse(row.messageId)
        if (id == null || row.byteSize !in 1..MAX_SIZE) {
            return failItem(current, row, id, ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        if (alreadyHeld(current, row, id)) return Begin.Finished
        val key = when (val opened = transferKey(row)) {
            is Outcome.Success -> opened.value
            // Locked: tried again later. Anything else: the stored key is unusable, so the item cannot finish.
            is Outcome.Failure -> return if (opened.error.code == ErrorCode.STORAGE_LOCKED) {
                Begin.Skip
            } else {
                failItem(current, row, id, opened.error.code)
            }
        }
        val partial = row.partialFileName?.let { held(it, row.byteSize) } ?: newPartial(row, key)
        if (partial == null) {
            key.close()
            return Begin.Skip
        }
        return start(current, row, id, key, partial)
    }

    /** The partial file is ready: resume from its first missing chunk, or finish if a restart cut completion short. */
    private suspend fun start(
        current: Session,
        row: AttachmentEntity,
        id: MessageId,
        key: SecretBytes,
        partial: Pair<String, Long>,
    ): Begin {
        val sticker = row.kind == MessageKind.Sticker
        val restore = row.source == AttachmentSource.Restored
        val receiving =
            Receiving(id, row.id, row.byteSize, partial.first, key, row.contentHash, partial.second, sticker, restore)
        current.receiving = receiving
        publishActive()
        incomingState.value = TransferProgress(row.messageId, receiving.next, receiving.total)
        if (receiving.next == receiving.total) {
            // Every chunk was stored before a restart cut the completion short.
            finish(current, receiving)
            return Begin.Finished
        }
        receiving.resync = true
        // Back from a rest (ADR-084): this Request is the round's only one, so the item stays within the sender's
        // budget of Requests without progress (1 + MAX_ASKS + MAX_RESTS <= MAX_REPEATS; protocol review H3).
        if (row.id in current.resting) receiving.asks = MAX_ASKS
        if (control(current, TransferMessage.Request(id, receiving.next)) != ChatSend.Sent) {
            stopReceiving(current, receiving)
            return Begin.Skip
        }
        return Begin.Started
    }

    /**
     * Hash first (ADR-070, STICKERS.md section 8): a sticker this phone already holds completes at once and the
     * partner is told Done, so not one byte of it crosses the network again.
     */
    private suspend fun alreadyHeld(current: Session, row: AttachmentEntity, id: MessageId): Boolean {
        if (row.kind != MessageKind.Sticker) return false
        val done = store.transaction { tx ->
            tx.stickers.find(row.contentHash)?.vaultFileName != null &&
                tx.transfers.completeSticker(row.id).also { done ->
                    if (done) oweDone(tx, id, row.source == AttachmentSource.Restored)
                }
        }
        if ((done as? Outcome.Success)?.value != true) return false
        row.partialFileName?.let { files.shredPartial(it) }
        // One attempt, never holding the loop (ADR-069 point 13): the Done is owed and goes again next session.
        control(current, TransferMessage.Done(id), patient = false)
        return true
    }

    /**
     * The transfer key of an incoming item: sealed under the vault key once its partial file exists (ADR-069 point
     * 9), as the offer brought it before that.
     */
    private suspend fun transferKey(row: AttachmentEntity): Outcome<SecretBytes> {
        val stored = row.transferKey ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        if (row.partialFileName != null) return files.openTransferKey(row.id, stored)
        if (stored.size != TransferChunks.KEY_SIZE) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return Outcome.Success(SecretBytes.copyOf(stored))
    }

    /**
     * The item cannot finish here: it fails, and the sender is told so it lets go of its key (security L8). Rare,
     * once per item, so it waits for room like any other Abort.
     */
    private suspend fun failItem(current: Session, row: AttachmentEntity, id: MessageId?, code: ErrorCode): Begin {
        store.transaction { it.transfers.fail(row.id, code.stableId, false) }
        row.partialFileName?.let { files.shredPartial(it) }
        if (id != null && current.allowed) control(current, TransferMessage.Abort(id, AbortReason.Corrupt))
        return Begin.Skip
    }

    /** The partial file and the whole chunks it holds; a lost one starts over. */
    private suspend fun held(name: String, size: Long): Pair<String, Long>? =
        when (val held = files.chunksHeld(name, size)) {
            is Outcome.Success -> name to held.value
            is Outcome.Failure -> null
        }

    /** A new partial file, only with room for it and the vault copy (PROTOCOL.md section 7, Space). */
    private suspend fun newPartial(row: AttachmentEntity, key: SecretBytes): Pair<String, Long>? {
        if (files.usableSpace() < row.byteSize * 2 + SPACE_RESERVE) {
            store.transaction { it.transfers.waiting(row.id, ErrorCode.STORAGE_FULL.stableId) }
            return null
        }
        // From the first sealed chunk on disk, the database holds the key only sealed under the vault key.
        val sealed = (files.sealTransferKey(row.id, key) as? Outcome.Success)?.value ?: return null
        val name = (files.createPartial() as? Outcome.Success)?.value ?: return null
        val recorded = store.transaction { it.transfers.startIncoming(row.id, name, sealed) }
        if ((recorded as? Outcome.Success)?.value != true) {
            files.shredPartial(name)
            return null
        }
        return name to 0L
    }

    private suspend fun onChunk(current: Session, chunk: TransferMessage.Chunk) {
        // Chunks of an item this phone stopped (declined, failed) may still be in flight: ignored.
        val receiving = current.receiving?.takeIf { it.id == chunk.id } ?: return
        val index = chunk.index
        // A chunk already held (one still in flight when this side asked again): ignored, not corrupt.
        if (index < receiving.next) return
        if (receiving.resync) {
            if (index != receiving.next) return
            receiving.resync = false
        }
        if (pausedNow || receiving.restore && callNow) return stopReceiving(current, receiving, skip = false)
        receiving.idleTicks = 0
        receiving.asks = 0
        val expectedLast = index == receiving.total - 1
        val fits = index == receiving.next && chunk.last == expectedLast &&
            chunk.sealed.size == TransferCodec.chunkLength(receiving.size, index) + TransferChunks.TAG_SIZE
        val opened = if (fits) {
            TransferChunks.open(receiving.key, receiving.id.bytes, index, chunk.last, chunk.sealed)
        } else {
            null
        }
        if (opened !is Outcome.Success) return abortIncoming(current, receiving, AbortReason.Corrupt)
        opened.value.fill(0)
        // Synced only before an Ack: a chunk lost to a crash is simply asked for again (protocol M4).
        val sync = receiving.unacked + 1 >= ACK_EVERY
        when (val appended = files.append(receiving.partial, receiving.size, index, chunk.sealed, sync)) {
            is Outcome.Failure -> return if (appended.error.code == ErrorCode.PROTOCOL_INVALID_FIELD) {
                abortIncoming(current, receiving, AbortReason.Corrupt)
            } else {
                // Storage trouble (locked, full, I/O) is this phone's: the item resumes later, nothing fails.
                stopReceiving(current, receiving)
            }
            is Outcome.Success -> Unit
        }
        receiving.next++
        receiving.unacked++
        activityCount.incrementAndGet()
        incomingState.value = TransferProgress(chunk.id.text, receiving.next, receiving.total)
        if (chunk.last) return finish(current, receiving)
        if (receiving.unacked >= ACK_EVERY) {
            val done = receiving.next * TransferCodec.CHUNK_SIZE
            store.transaction { it.transfers.progress(receiving.attachmentId, done) }
            // An Ack with no room is tried again with the next chunk and at every check (protocol M2).
            ack(current, receiving)
        }
    }

    private suspend fun ack(current: Session, receiving: Receiving) {
        if (control(current, TransferMessage.Ack(receiving.id, receiving.next), patient = false) == ChatSend.Sent) {
            receiving.unacked = 0
        }
    }

    /** Decrypts into the vault while hashing; only a matching hash completes the item (PROTOCOL.md section 7). */
    private suspend fun finish(current: Session, receiving: Receiving) {
        finishingNow = true
        val stored = try {
            files.complete(
                receiving.attachmentId,
                receiving.partial,
                receiving.size,
                receiving.id.bytes,
                receiving.key,
            )
        } finally {
            finishingNow = false
            activityCount.incrementAndGet()
        }
        val file = when (stored) {
            is Outcome.Success -> stored.value
            is Outcome.Failure -> return when {
                stored.error.code == ErrorCode.STORAGE_LOCKED -> stopReceiving(current, receiving)
                files.usableSpace() < receiving.size + SPACE_RESERVE -> {
                    store.transaction { it.transfers.waiting(receiving.attachmentId, ErrorCode.STORAGE_FULL.stableId) }
                    stopReceiving(current, receiving)
                }
                else -> abortIncoming(current, receiving, AbortReason.Corrupt)
            }
        }
        if (file.byteSize != receiving.size || !MessageDigest.isEqual(file.contentHash, receiving.contentHash)) {
            files.shredVaultFile(file.fileName)
            return abortIncoming(current, receiving, AbortReason.Corrupt)
        }
        if (receiving.sticker) return finishSticker(current, receiving, file)
        val completed = store.transaction { tx ->
            tx.transfers.completeIncoming(receiving.attachmentId, file.fileName, file.wrappedFileKey)
                .also { done -> if (done) oweDone(tx, receiving.id, receiving.restore) }
        }
        val kept = when ((completed as? Outcome.Success)?.value) {
            // Declined or deleted meanwhile: the new file has no row to name it, and no Done is owed (protocol L1).
            false -> false.also { files.shredVaultFile(file.fileName) }
            // Locked mid-way: the vault file is an orphan the sweeper takes; the partial file resumes.
            null -> return stopReceiving(current, receiving)
            true -> true
        }
        files.shredPartial(receiving.partial)
        receiving.key.close()
        current.receiving = null
        // Finished: its rest rounds no longer count against the 64 resting slots (protocol review L3).
        current.resting.remove(receiving.attachmentId)
        incomingState.value = null
        if (kept) control(current, TransferMessage.Done(receiving.id))
    }

    /**
     * A sticker's bytes, now in the vault under its hash, are read back (at most 1.5 MiB) and must be a canonical
     * WebP that matches what the offer described; then the sticker library takes the file, with the description read
     * from the bytes (ADR-070). A sticker held already keeps its file and the new copy is shredded.
     */
    private suspend fun finishSticker(current: Session, receiving: Receiving, file: StoredAttachment) {
        val info = when (val read = stickerInfo(receiving, file)) {
            is Outcome.Failure -> {
                // Local storage trouble pauses the item, never counts as corrupt (ADR-068 point 7; protocol review
                // M6A L1). Locked: the vault file is an orphan the sweeper takes. The partial file resumes either way.
                if (read.error.code != ErrorCode.STORAGE_LOCKED) files.shredVaultFile(file.fileName)
                return stopReceiving(current, receiving)
            }
            is Outcome.Success -> read.value ?: run {
                files.shredVaultFile(file.fileName)
                return abortIncoming(current, receiving, AbortReason.Corrupt)
            }
        }
        val completed = store.transaction { tx -> adopt(tx, receiving, file, info) }
        val adopted = when (completed) {
            is Outcome.Success -> completed.value
            is Outcome.Failure -> return stopReceiving(current, receiving)
        }
        if (adopted != Adopted.Kept) files.shredVaultFile(file.fileName)
        if (adopted == Adopted.Mismatch) return abortIncoming(current, receiving, AbortReason.Corrupt)
        files.shredPartial(receiving.partial)
        receiving.key.close()
        current.receiving = null
        incomingState.value = null
        if (adopted != Adopted.Gone) control(current, TransferMessage.Done(receiving.id))
    }

    /**
     * One transaction: the attachment completes, Done is owed, and the library takes the file. A message deleted
     * meanwhile is Gone, not corrupt (protocol review M6A M1). A library row deleted since the offer comes back from
     * the bytes, so the Done this phone owes is true (M6A M2); it is sensitive if the message was protected.
     */
    private fun adopt(tx: ChatTx, receiving: Receiving, file: StoredAttachment, info: WebPInfo): Adopted {
        val offered = tx.transfers.find(receiving.attachmentId) ?: return Adopted.Gone
        if (!matches(offered, info)) return Adopted.Mismatch
        if (!tx.transfers.completeSticker(receiving.attachmentId)) return Adopted.Gone
        oweDone(tx, receiving.id, receiving.restore)
        val described = StickerEntity(
            hash = receiving.contentHash, fileId = null, vaultFileName = null, wrappedFileKey = null,
            animated = info.animated, width = info.width, height = info.height, frames = info.frames,
            durationMs = info.durationMs, byteSize = file.byteSize.toInt(),
            sensitive = tx.find(receiving.id.text)?.captureProtected == true,
            source = StickerSource.Received, createdAt = now(),
        )
        if (tx.stickers.find(receiving.contentHash) == null) tx.stickers.offered(described)
        val kept = tx.stickers.attachFile(
            described.copy(
                fileId = receiving.attachmentId,
                vaultFileName = file.fileName,
                wrappedFileKey = file.wrappedFileKey,
            ),
        )
        return if (kept) Adopted.Kept else Adopted.Held
    }

    private enum class Adopted { Kept, Held, Gone, Mismatch }

    /**
     * The plaintext is read whole (bounded by the sticker cap), inspected, then wiped. Success(null) when the bytes
     * are not a valid sticker (corrupt); Failure only for local storage trouble.
     */
    private suspend fun stickerInfo(receiving: Receiving, file: StoredAttachment): Outcome<WebPInfo?> {
        if (file.byteSize > ChatCodec.MAX_STICKER_BYTES) return Outcome.Success(null)
        val source = when (val opened = files.openSource(receiving.attachmentId, file.fileName, file.wrappedFileKey)) {
            is Outcome.Success -> opened.value
            is Outcome.Failure -> return opened
        }
        val bytes = source.use { it.read(0, file.byteSize.toInt()) }
        return when (bytes) {
            is Outcome.Failure -> bytes
            is Outcome.Success -> try {
                Outcome.Success((WebPContainer.inspect(bytes.value) as? Outcome.Success)?.value)
            } finally {
                bytes.value.fill(0)
            }
        }
    }

    /** The bytes are what the offer said: size, dimensions, and duration (zero for a still). */
    private fun matches(offered: AttachmentEntity, info: WebPInfo): Boolean =
        offered.width == info.width && offered.height == info.height &&
            (offered.durationMs ?: 0L) == info.durationMs.toLong() && info.animated == (offered.durationMs != null)

    /**
     * Done is owed until it has gone out in [DONE_SESSIONS] sessions (protocol review H2): a Done lost with a session
     * would otherwise leave the sender holding the transfer key and a view-once copy. A repeat is harmless (the sender
     * ignores Done for an item it no longer sends). At most [MAX_OWED] are kept, the newest.
     */
    /**
     * A restored item's Done is sent once and never owed: the source holds no offer for it (only its rare own live
     * offer), and a history of them must not push a live item's owed Done out of the bounded list (protocol
     * re-review 2).
     */
    private fun oweDone(tx: ChatTx, id: MessageId, restored: Boolean) {
        if (restored) return
        val owed = owed(tx.setting(ChatSettingKeys.TRANSFER_DONE_OWED)).filter { it.first != id.text } + (id.text to 0)
        tx.putSetting(ChatSettingKeys.TRANSFER_DONE_OWED, format(owed.takeLast(MAX_OWED)))
    }

    /** Sends every owed Done once per session, then counts that session. */
    private suspend fun resendDone(current: Session) {
        if (current.doneResent || !current.allowed) return
        val since = pairing()?.pairedAtMillis ?: return
        current.doneResent = true
        // Only items of this pairing still on this phone (protocol re-review M4).
        val owed = (
            store.transaction { tx ->
                // ADR-072 amendment item 13: restored rows predate the pairing time and still belong to it.
                owed(tx.setting(ChatSettingKeys.TRANSFER_DONE_OWED)).filter { (id, _) -> tx.ofThisPairing(id, since) }
            } as? Outcome.Success
            )?.value.orEmpty()
        // One attempt each, no waiting: an unsent Done simply stays owed (protocol re-review L3).
        val sent = owed.filter { (id, _) ->
            val parsed = MessageId.parse(id) ?: return@filter false
            control(current, TransferMessage.Done(parsed), patient = false) == ChatSend.Sent
        }.map { it.first }.toSet()
        store.transaction { tx ->
            // Read again: an item finished while these went out is kept with its own count.
            val now = owed(tx.setting(ChatSettingKeys.TRANSFER_DONE_OWED))
                .filter { (id, _) -> tx.ofThisPairing(id, since) }
                .map { (id, count) -> if (id in sent) id to count + 1 else id to count }
                .filter { it.second < DONE_SESSIONS }
            tx.putSetting(ChatSettingKeys.TRANSFER_DONE_OWED, format(now))
        }
    }

    private fun owed(stored: String?): List<Pair<String, Int>> = stored.orEmpty().split(',').mapNotNull { entry ->
        val id = entry.substringBefore(':').takeIf { MessageId.parse(it) != null } ?: return@mapNotNull null
        val count = entry.substringAfter(':', "").toIntOrNull()?.takeIf { it in 0..DONE_SESSIONS }
        count?.let { id to it }
    }.take(MAX_OWED)

    private fun format(owed: List<Pair<String, Int>>): String = owed.joinToString(",") { "${it.first}:${it.second}" }

    /** The item fails on this phone: the transfer key and partial file are shredded and the sender is told. */
    private suspend fun abortIncoming(current: Session, receiving: Receiving, reason: AbortReason) {
        logger?.debug(TAG, ABORTED) { listOf(LogField.Name("reason", reason)) }
        // Corrupt chunks and hash mismatches count with malformed messages (protocol L5).
        if (reason == AbortReason.Corrupt && ++current.malformed >= MAX_MALFORMED) halt(current)
        store.transaction { it.transfers.fail(receiving.attachmentId, abortCode(reason), false) }
        current.resting.remove(receiving.attachmentId)
        files.shredPartial(receiving.partial)
        receiving.key.close()
        current.receiving = null
        current.skipped += receiving.attachmentId
        incomingState.value = null
        control(current, TransferMessage.Abort(receiving.id, reason))
    }

    /**
     * Paused on this phone (storage trouble, or the channel closed): the item resumes in a later session, or in this
     * one if not [skip]ped. The sender stops serving it on its own idle tick.
     */
    private fun stopReceiving(current: Session, receiving: Receiving, skip: Boolean = true) {
        receiving.key.close()
        current.receiving = null
        if (skip) current.skipped += receiving.attachmentId
        incomingState.value = null
    }

    /** Incoming media was paused: the running item stops too, its partial file kept (security review M2). */
    private suspend fun pauseIfAsked(current: Session) {
        val receiving = current.receiving ?: return
        if (storedPause()) stopReceiving(current, receiving, skip = false)
    }

    /**
     * The stored setting is the truth; the flag follows it here, so a flag left wrong by a view model that went away
     * mid-toggle is repaired by the next wake (protocol re-review round 3, M2). [mediaPaused] wakes the loop after
     * every toggle, so this always runs after the latest write.
     */
    private suspend fun storedPause(): Boolean {
        val paused = setting(ChatSettingKeys.MEDIA_PAUSED) == ON
        pausedNow = paused
        return paused
    }

    /**
     * Stalls: an item that stopped arriving is asked for again, then rests with back-off and is tried again in this
     * session ([rest]); after [MAX_RESTS] rounds it is given up for this session.
     */
    private suspend fun onTick(current: Session) {
        current.ticks++
        // A rest ends on this tick: its item may start again. At most MAX_SKIPPED rests to look at: O(64).
        val before = current.receiving
        if (current.resting.values.any { it.until == current.ticks }) {
            // A live item back from its rest goes before a restored one that runs meanwhile (protocol review L1).
            if (before == null) startNext(current) else yieldToLive(current)
        }
        // An item begun on this tick counts its idle checks from the next one (protocol review round 3, L1).
        current.receiving?.takeIf { it === before }?.let { receiving ->
            // During a call the channel is paced below the media (rule 16): a slow item is not a stalled one.
            val idle = if (current.link.call) RECEIVE_IDLE_TICKS * CALL_PATIENCE else RECEIVE_IDLE_TICKS
            // An Ack that found no room is owed: tried again on every check, since no chunk may come to carry it.
            if (receiving.unacked >= ACK_EVERY) ack(current, receiving)
            if (++receiving.idleTicks < idle) return@let
            if (receiving.asks >= MAX_ASKS) return@let rest(current, receiving)
            receiving.resync = true
            when (control(current, TransferMessage.Request(receiving.id, receiving.next), patient = false)) {
                ChatSend.Sent -> {
                    receiving.idleTicks = 0
                    receiving.asks++
                    receiving.unacked = 0
                }
                // No room now (this phone's own sending fills the channel): asked again at the next check, without
                // spending an ask (protocol re-review round 3, M1).
                ChatSend.Busy -> receiving.idleTicks = idle - 1
                ChatSend.Closed -> stopReceiving(current, receiving)
            }
        }
        current.sending?.let { sending ->
            // A sender held back by a full channel is not idle (protocol re-review M2).
            if (sending.pending != null) {
                sending.idleTicks = 0
            } else if (++sending.idleTicks >= SEND_IDLE_TICKS) {
                stopSending(current, sending, null)
            }
        }
    }

    /**
     * A stalled item rests for 1, 2, 4, ... ticks (at most [MAX_REST_TICKS]) and is then asked for again from its
     * first missing chunk; its partial file is kept. Past [MAX_RESTS] rounds, or with [MAX_SKIPPED] items resting
     * already, it is skipped for this session. O(1).
     */
    private fun rest(current: Session, receiving: Receiving) {
        val id = receiving.attachmentId
        val rounds = (current.resting[id]?.rounds ?: 0) + 1
        if (rounds > MAX_RESTS || (id !in current.resting && current.resting.size >= MAX_SKIPPED)) {
            current.resting.remove(id)
            return stopReceiving(current, receiving)
        }
        val wait = (1L shl (rounds - 1)).coerceAtMost(MAX_REST_TICKS)
        current.resting[id] = Rest(rounds, current.ticks + wait)
        stopReceiving(current, receiving, skip = false)
    }

    private fun scheduleTick(current: Session) {
        if (current.tickQueued) return
        current.tickQueued = true
        scope.launch {
            delay(TICK)
            inputs.send(Input.Tick(current))
        }
    }

    // ---- Sending ----------------------------------------------------------------------------------------------------

    private suspend fun onRequest(current: Session, request: TransferMessage.Request) {
        val existing = current.requests[request.id]
        if (existing != null && existing.served >= MAX_REPEATS) return
        if (existing == null && current.requests.size >= MAX_REQUEST_IDS) return
        val ready = when (val found = sendable(request)) {
            is Lookup.Ready -> found.sendable
            // Storage locked, or a restored item during a call: no answer, so the partner asks again later and
            // nothing fails for good (protocol review H1, security review L5).
            Lookup.Later -> return
            Lookup.Refused -> {
                control(current, TransferMessage.Abort(request.id, AbortReason.Unavailable))
                return
            }
        }
        val counted = existing ?: RequestCount().also { current.requests[request.id] = it }
        counted.served++
        // A Request from further than any Ack went is new ground too: chunks that arrived without an Ack (fewer than
        // 16 before a stall) are held by the partner. It resets the count like an Ack past the furthest, so a rest
        // round after partial progress is served (protocol review L2), but only up to what this phone really sealed
        // in this session (round 3, M3). Each reset needs strictly more chunks actually delivered, so the reads per
        // item and session stay within MAX_REPEATS windows past what was sent, O(size) in all.
        if (request.firstChunk > counted.highest && request.firstChunk <= minOf(ready.total, counted.sentFurthest)) {
            counted.highest = request.firstChunk
            counted.served = 1
        }
        try {
            serve(current, request, ready)
        } finally {
            // A restored item's key was derived for this request only; a live offer's is the row's own.
            if (ready.restore) ready.key.fill(0)
        }
    }

    private suspend fun serve(current: Session, request: TransferMessage.Request, ready: Sendable) {
        val row = ready.row
        current.sending?.let(::closeSending)
        current.sending = null
        val source = when (val opened = files.openSource(ready.fileId, ready.fileName, ready.wrapped)) {
            is Outcome.Success -> opened.value
            is Outcome.Failure -> {
                // Locked: the partner asks again next session. Anything else: the file is gone.
                if (opened.error.code != ErrorCode.STORAGE_LOCKED) {
                    if (!ready.restore) {
                        store.transaction {
                            it.transfers.fail(
                                row.id,
                                opened.error.code.stableId,
                                false
                            )
                        }
                    }
                    control(current, TransferMessage.Abort(request.id, AbortReason.Unavailable))
                }
                return
            }
        }
        val key = SecretBytes.copyOf(ready.key)
        current.sending = Sending(
            request.id,
            row.id,
            row.byteSize,
            key,
            source,
            request.firstChunk,
            ready.restore,
            ready.grantGeneration,
            ready.until,
        )
        publishActive()
        if (!ready.restore) {
            store.transaction { it.transfers.progress(row.id, request.firstChunk * TransferCodec.CHUNK_SIZE) }
        }
        outgoingState.value = TransferProgress(row.messageId, request.firstChunk, ready.total)
        pump(current)
    }

    /** What a Request finds. */
    private sealed interface Lookup {
        class Ready(val sendable: Sendable) : Lookup

        /** Never servable: the partner is told (Abort). */
        data object Refused : Lookup

        /** Not now: no answer. */
        data object Later : Lookup
    }

    /** What a Request needs: an own item still to send, with its file and keys, asked from a chunk it has. */
    private suspend fun sendable(request: TransferMessage.Request): Lookup {
        val row = when (val own = ownAttachment(request.id)) {
            is Outcome.Failure -> return Lookup.Later
            is Outcome.Success -> own.value ?: return restoreSendable(request)
        }
        val total = chunksOf(row, request)
        val key = row.transferKey?.takeIf { it.size == TransferChunks.KEY_SIZE }
        return when {
            total == null || key == null -> Lookup.Refused
            row.kind == MessageKind.Sticker -> stickerSendable(row, key, total, null)
            else -> fileSendable(row, key, total, null)
        }
    }

    /** An attachment's own vault file, when this phone holds it. */
    private fun fileSendable(row: AttachmentEntity, key: ByteArray, total: Long, terms: RestoreTerms?): Lookup {
        val fileName = row.vaultFileName ?: return Lookup.Refused
        val wrapped = row.wrappedFileKey ?: return Lookup.Refused
        return Lookup.Ready(Sendable(row, row.id, fileName, wrapped, key, total, terms))
    }

    /** The item's chunk count, when [request] starts inside it. */
    private fun chunksOf(row: AttachmentEntity, request: TransferMessage.Request): Long? =
        row.byteSize.takeIf { it in 1..MAX_SIZE }?.let(TransferCodec::chunkCount)?.takeIf { request.firstChunk < it }

    /**
     * A restored item the partner's new phone asks for (ADR-073 item 5): served only while the grant is live, for a
     * restorable item of this pairing whose file this phone holds, under the key derived for it alone.
     */
    private suspend fun restoreSendable(request: TransferMessage.Request): Lookup {
        val grant = restoreGrant ?: return Lookup.Refused
        // Rule 16 on this side too: no restored file is read or sealed during a call (security review L5).
        if (callNow) return Lookup.Later
        // Read before the grant is asked, so an end that comes between them still stops this stream.
        val generation = grant.generation
        val served = when (val answer = grant.serve(request.id.text)) {
            is RestoreAnswer.Serve -> answer.serve
            RestoreAnswer.Refused -> return Lookup.Refused
            RestoreAnswer.Later -> return Lookup.Later
        }
        val key = served.key.use { secret -> secret.read { it.copyOf() } }
        val ready = restoreReady(request, served, key, RestoreTerms(generation, served.until))
        if (ready !is Lookup.Ready) key.fill(0)
        return ready
    }

    /** The grant a restored item is served under: its generation then, and its end. */
    private class RestoreTerms(val generation: Long, val until: Long)

    private suspend fun restoreReady(
        request: TransferMessage.Request,
        served: RestoreServe,
        key: ByteArray,
        terms: RestoreTerms,
    ): Lookup {
        val row = when (val found = store.transaction { it.transfers.find(served.attachmentId) }) {
            is Outcome.Failure -> return Lookup.Later
            is Outcome.Success -> found.value?.takeIf { it.contentHash.contentEquals(served.contentHash) }
        }
        val total = row?.let { chunksOf(it, request) } ?: return Lookup.Refused
        return if (served.sticker) stickerSendable(row, key, total, terms) else fileSendable(row, key, total, terms)
    }

    /**
     * The sticker library holds a sticker's file (ADR-070); the message's row names it by hash. A live offer whose
     * sticker was deleted fails; a restored one only goes unserved.
     */
    private suspend fun stickerSendable(
        row: AttachmentEntity,
        key: ByteArray,
        total: Long,
        restore: RestoreTerms?,
    ): Lookup {
        val found = store.transaction { it.stickers.find(row.contentHash) }
        if (found !is Outcome.Success) return Lookup.Later
        val sticker = found.value?.takeIf { it.byteSize.toLong() == row.byteSize }
        val fileId = sticker?.fileId
        val fileName = sticker?.vaultFileName
        val wrapped = sticker?.wrappedFileKey
        if (fileId == null || fileName == null || wrapped == null) {
            // Deleted from the library: this item can never be served, so it fails and drops its transfer key
            // (ADR-069: the key lives until Done or Abort; protocol review M6A M3). The caller sends Abort.
            if (restore == null) {
                store.transaction { it.transfers.fail(row.id, ErrorCode.STORAGE_NOT_FOUND.stableId, false) }
            }
            return Lookup.Refused
        }
        return Lookup.Ready(Sendable(row, fileId, fileName, wrapped, key, total, restore))
    }

    private class Sendable(
        val row: AttachmentEntity,
        /** What the vault file's key is bound to: the attachment id, or a sticker's own file id. */
        val fileId: String,
        val fileName: String,
        val wrapped: ByteArray,
        val key: ByteArray,
        val total: Long,
        /** Served under the restore grant ([restoreSendable]), on these terms; null for an own live offer. */
        terms: RestoreTerms?,
    ) {
        val restore = terms != null
        val grantGeneration = terms?.generation ?: 0L
        val until = terms?.until ?: Long.MAX_VALUE

        override fun toString(): String = "Sendable(redacted)"
    }

    /**
     * Own item [id] still to send, of this pairing; null for anything else; a failure when that cannot be told now
     * (storage locked), so no Abort fails it on the partner's phone for good (protocol review H1).
     */
    private suspend fun ownAttachment(id: MessageId): Outcome<AttachmentEntity?> {
        val since = pairing()?.pairedAtMillis ?: return failure(ErrorCode.STORAGE_LOCKED)
        val found = store.transaction { tx ->
            tx.find(id.text)?.takeIf { it.direction == Direction.Outgoing && tx.ofThisPairing(it.id, since) }
                ?.attachmentId?.let(tx.transfers::find)
        }
        return when (found) {
            is Outcome.Failure -> found
            is Outcome.Success -> Outcome.Success(
                found.value?.takeIf {
                    it.source == AttachmentSource.Sent && it.messageId == id.text && it.transferState in ACTIVE
                },
            )
        }
    }

    /** The grant [sending] is served under ended (MediaDone, Stop, Cancel, its time): protocol review M4. */
    private fun grantEnded(sending: Sending): Boolean =
        sending.restore && (restoreGrant?.generation != sending.grantGeneration || now() >= sending.until)

    /** Stops a restored stream whose grant ended: the partner's phone is told; nothing here changes. */
    private suspend fun endRestoreStream(current: Session, sending: Sending) =
        stopSending(current, sending, ErrorCode.MEDIA_FILE_UNAVAILABLE)

    /** Fills the window: reads, seals and sends chunks until [WINDOW] are unacknowledged or the channel is full. */
    private suspend fun pump(current: Session) {
        val sending = current.sending ?: return
        while (sending.next < sending.total && sending.next - sending.acked < WINDOW) {
            // Before every chunk: a grant that ended lets no further chunk go (protocol review M4), and no restored
            // chunk goes during a call (rule 16; stopped without Abort, so it resumes after). O(1).
            if (grantEnded(sending)) return endRestoreStream(current, sending)
            if (sending.restore && callNow) return stopSending(current, sending, null)
            val payload = sending.pending ?: seal(current, sending) ?: return
            when (transport.sendTransfer(current.epoch, payload)) {
                ChatSend.Sent -> {
                    sending.pending = null
                    sending.next++
                }
                ChatSend.Busy -> {
                    sending.pending = payload
                    return schedulePump(current)
                }
                ChatSend.Closed -> return
            }
        }
    }

    private suspend fun seal(current: Session, sending: Sending): ByteArray? {
        val index = sending.next
        val counted = current.requests[sending.id]
        // Whatever Requests and Acks claim, one item never costs more than a few copies of itself per session: past
        // the budget it waits for the next session (protocol review round 3, M3). O(1).
        if (counted != null && counted.sealed >= SEAL_COPIES * sending.total + MAX_REPEATS * WINDOW) {
            stopSending(current, sending, null)
            return null
        }
        val last = index == sending.total - 1
        val read = sending.source.read(index * TransferCodec.CHUNK_SIZE, TransferCodec.chunkLength(sending.size, index))
        val plain = when (read) {
            is Outcome.Success -> read.value
            is Outcome.Failure -> {
                stopSending(
                    current,
                    sending,
                    if (read.error.code == ErrorCode.STORAGE_LOCKED) null else read.error.code
                )
                return null
            }
        }
        val sealed = try {
            TransferChunks.seal(sending.key, sending.id.bytes, index, last, plain)
        } finally {
            plain.fill(0)
        }
        val chunk = (sealed as? Outcome.Success)?.value?.let { TransferMessage.Chunk(sending.id, index, last, it) }
        val encoded = chunk?.let { (TransferCodec.encode(it) as? Outcome.Success)?.value }
        // Never a silent stall (protocol L3): an item that cannot be sealed fails on both phones.
        if (encoded == null) {
            stopSending(current, sending, ErrorCode.PLATFORM_INTERNAL)
        } else {
            activityCount.incrementAndGet()
            counted?.let {
                it.sealed++
                it.sentFurthest = maxOf(it.sentFurthest, index + 1)
            }
        }
        return encoded
    }

    /** Stops serving [sending]; with [code] the item fails on both phones (its file can no longer be read). */
    private suspend fun stopSending(current: Session, sending: Sending, code: ErrorCode?) {
        closeSending(sending)
        if (current.sending === sending) current.sending = null
        if (code == null) return
        // A restored item fails on the phone fetching it only: this phone's own copy stays as it is.
        if (!sending.restore) store.transaction { it.transfers.fail(sending.attachmentId, code.stableId, false) }
        control(current, TransferMessage.Abort(sending.id, AbortReason.Unavailable))
    }

    private fun schedulePump(current: Session) {
        if (current.pumpQueued) return
        current.pumpQueued = true
        scope.launch {
            delay(PUMP_RETRY)
            inputs.send(Input.Pump(current))
        }
    }

    private suspend fun onAck(current: Session, ack: TransferMessage.Ack) {
        val sending = current.sending?.takeIf { it.id == ack.id } ?: return
        // An Ack never moves back, nor past the file. One past what this stream sent comes from chunks of the stream
        // before a Request rewound it: the partner holds them, so sending jumps ahead (protocol re-review L1).
        if (ack.nextChunk <= sending.acked || ack.nextChunk > sending.total) return
        if (ack.nextChunk > sending.next) {
            sending.next = ack.nextChunk
            sending.pending = null
        }
        sending.acked = ack.nextChunk
        sending.idleTicks = 0
        // Only new ground resets the count: Request(0), Ack(1) over and over cannot buy more reads (round 3, L3).
        current.requests[ack.id]?.let { counted ->
            // Only chunks this phone sealed in this session count as new ground (round 3, M3).
            if (ack.nextChunk > counted.highest && ack.nextChunk <= counted.sentFurthest) {
                counted.highest = ack.nextChunk
                counted.served = 0
            }
        }
        if (!sending.restore) {
            store.transaction { it.transfers.progress(sending.attachmentId, sending.acked * TransferCodec.CHUNK_SIZE) }
        }
        activityCount.incrementAndGet()
        outgoingState.value = TransferProgress(ack.id.text, sending.acked, sending.total)
        pump(current)
    }

    /** The partner stored the file and its hash matched: the transfer key goes; a view-once item leaves this phone. */
    private suspend fun onDone(current: Session, done: TransferMessage.Done) {
        current.sending?.takeIf { it.id == done.id }?.let {
            closeSending(it)
            current.sending = null
        }
        val row = (ownAttachment(done.id) as? Outcome.Success)?.value ?: return
        val since = pairing()?.pairedAtMillis ?: return
        store.transaction { tx ->
            // Done means the partner stored the offer too: a lost Delivered never leaves the message to fail when
            // the outbox finds its key gone (protocol review M6A H1). Delivered moves only Queued, Sending, Sent.
            if (tx.transfers.completeOutgoing(row.id)) tx.markDelivered(listOf(row.messageId), now(), since)
        }
        val viewOnce = store.transaction { it.find(done.id.text)?.viewOnce == true }
        if ((viewOnce as? Outcome.Success)?.value == true) files.shredAttachment(row.id)
    }

    // ---- Both directions --------------------------------------------------------------------------------------------

    private suspend fun onFrame(current: Session, inbound: TransferInbound) {
        if (current.halted) return
        when (val decoded = TransferCodec.decode(inbound.plaintext, current.link.partnerMinor)) {
            is Outcome.Failure -> onMalformed(current)
            is Outcome.Success -> when (val value = decoded.value) {
                is DecodedTransfer.IgnoredUnknown -> Unit
                is DecodedTransfer.Message -> if (buddy?.claims(value.message.id) == true) {
                    // A buddy blob's frame: authenticated by the session, handled by buddy backup (ADR-104).
                    buddy.onTransfer(current.link.epoch, value.message)
                } else {
                    onMessage(current, value.message)
                }
            }
        }
    }

    private suspend fun onMessage(current: Session, message: TransferMessage) {
        when (message) {
            is TransferMessage.Request -> onRequest(current, message)
            is TransferMessage.Chunk -> onChunk(current, message)
            is TransferMessage.Ack -> onAck(current, message)
            is TransferMessage.Done -> onDone(current, message)
            is TransferMessage.Abort -> onAbort(current, message)
        }
    }

    /**
     * Authenticated by the session but not a transfer message: the item being received fails (its chunks can no
     * longer be trusted to line up). Many in one session stop transfers until the next one.
     */
    private suspend fun onMalformed(current: Session) {
        logger?.debug(TAG, MALFORMED)
        // The abort counts it (protocol L5); with nothing being received it is counted here.
        val receiving = current.receiving ?: return run { if (++current.malformed >= MAX_MALFORMED) halt(current) }
        abortIncoming(current, receiving, AbortReason.Corrupt)
    }

    private fun halt(current: Session) {
        current.sending?.let(::closeSending)
        current.sending = null
        current.halted = true
    }

    /** The partner stopped an item: it fails here, whichever way it was going. */
    private suspend fun onAbort(current: Session, abort: TransferMessage.Abort) {
        val code = abortCode(abort.reason)
        current.receiving?.takeIf { it.id == abort.id }?.let {
            store.transaction { tx -> tx.transfers.fail(it.attachmentId, code, false) }
            files.shredPartial(it.partial)
            stopReceiving(current, it)
            return
        }
        current.sending?.takeIf { it.id == abort.id }?.let {
            closeSending(it)
            current.sending = null
        }
        val since = pairing()?.pairedAtMillis ?: return
        val partial = store.transaction { tx ->
            val message = tx.find(abort.id.text)?.takeIf { tx.ofThisPairing(it.id, since) }
                ?: return@transaction null
            val row = message.attachmentId?.let(tx.transfers::find) ?: return@transaction null
            row.partialFileName.also { tx.transfers.fail(row.id, code, false) }
        }
        (partial as? Outcome.Success)?.value?.let { files.shredPartial(it) }
    }

    private suspend fun onCommand(command: TransferCommand): Outcome<Unit> {
        if (command is TransferCommand.Release) return releaseActive(command.messageId)
        val since = pairing()?.pairedAtMillis ?: return failure(ErrorCode.PEER_NO_PARTNER)
        val found = store.transaction { tx ->
            tx.find(command.messageId)?.takeIf { tx.ofThisPairing(it.id, since) }?.let { message ->
                message.attachmentId?.let(tx.transfers::find)?.let { message.direction to it }
            }
        }
        val (direction, row) = when (found) {
            is Outcome.Failure -> return found
            is Outcome.Success -> found.value ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        }
        val id = MessageId.parse(command.messageId) ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        // A restored item is fetched like an offer whichever of the two wrote it (ADR-073 item 4).
        val restored = row.source == AttachmentSource.Restored
        val fetched = direction == Direction.Incoming || restored
        return when (command) {
            is TransferCommand.Accept -> if (fetched) {
                session?.skipped?.remove(row.id)
                done(store.transaction { it.transfers.accept(row.id) })
            } else {
                failure(ErrorCode.STORAGE_NOT_FOUND)
            }
            is TransferCommand.Decline -> if (fetched) {
                stop(id, row, AbortReason.Declined, dropThumbnail = true)
            } else {
                failure(ErrorCode.STORAGE_NOT_FOUND)
            }
            is TransferCommand.Cancel -> if (direction == Direction.Outgoing && !restored) {
                stop(id, row, AbortReason.Cancelled, dropThumbnail = false)
            } else {
                failure(ErrorCode.STORAGE_NOT_FOUND)
            }
        }
    }

    /** Drops the running transfer of [messageId], if any; the partner is told, so its side stops waiting. */
    private suspend fun releaseActive(messageId: String): Outcome<Unit> {
        val current = session ?: return Outcome.Unit
        current.receiving?.takeIf { it.id.text == messageId }?.let { receiving ->
            stopReceiving(current, receiving)
            if (current.allowed) control(current, TransferMessage.Abort(receiving.id, AbortReason.Declined))
        }
        current.sending?.takeIf { it.id.text == messageId }?.let { sending ->
            closeSending(sending)
            current.sending = null
            if (current.allowed) control(current, TransferMessage.Abort(sending.id, AbortReason.Cancelled))
        }
        return Outcome.Unit
    }

    /** Ends an item on this phone and tells the partner if a session is up (best effort otherwise). */
    private suspend fun stop(
        id: MessageId,
        row: AttachmentEntity,
        reason: AbortReason,
        dropThumbnail: Boolean
    ): Outcome<Unit> {
        val current = session
        current?.receiving?.takeIf { it.id == id }?.let { stopReceiving(current, it) }
        current?.sending?.takeIf { it.id == id }?.let {
            closeSending(it)
            current.sending = null
        }
        val failed = store.transaction { it.transfers.fail(row.id, abortCode(reason), dropThumbnail) }
        if (failed is Outcome.Failure) return failed
        row.partialFileName?.let { files.shredPartial(it) }
        if (current?.allowed == true) control(current, TransferMessage.Abort(id, reason))
        return if ((failed as Outcome.Success).value) Outcome.Unit else failure(ErrorCode.STORAGE_NOT_FOUND)
    }

    private fun done(outcome: Outcome<Boolean>): Outcome<Unit> = when (outcome) {
        is Outcome.Failure -> outcome
        is Outcome.Success -> if (outcome.value) Outcome.Unit else failure(ErrorCode.STORAGE_NOT_FOUND)
    }

    /**
     * Sends a small control message, waiting a little for room when [patient] (up to 5 s); a session that ended is
     * Closed. Messages that are tried again anyway (Acks, owed Dones, stall Requests) make one attempt only, so the
     * loop is never held up by a full channel (protocol re-review L3).
     */
    private suspend fun control(current: Session, message: TransferMessage, patient: Boolean = true): ChatSend {
        val payload = (TransferCodec.encode(message) as? Outcome.Success)?.value ?: return ChatSend.Closed
        repeat(if (patient) CONTROL_ATTEMPTS else 1) {
            val result = transport.sendTransfer(current.epoch, payload)
            if (result != ChatSend.Busy) return result
            delay(PUMP_RETRY)
        }
        return ChatSend.Busy
    }

    private suspend fun setting(key: String): String? =
        (store.transaction { it.setting(key) } as? Outcome.Success)?.value

    companion object {
        const val INPUT_CAPACITY = 256

        /**
         * At most this long for [release] of an item that is moving. The loop usually answers within one chunk's work,
         * but not while it decrypts a finished file into the vault; then the shred goes ahead and the open file fails
         * closed (an authentication or I/O error), never reading a shredded key.
         */
        val RELEASE_WAIT = 2.seconds

        /** Chunks in flight beyond the last Ack (PROTOCOL.md section 7). */
        const val WINDOW = 64

        /** The receiver acknowledges every this many chunks, well inside the window. */
        const val ACK_EVERY = 16

        /** Room kept free beyond the partial and vault copies. */
        const val SPACE_RESERVE = 64L * 1024 * 1024
        private const val CANDIDATES = 16

        /** Abandoned partial files shredded per wake (protocol review M6). */
        private const val MAX_SHRED = 8
        private const val MAX_STARTS = 8
        private const val MAX_SKIPPED = 64
        private const val MAX_MALFORMED = 8
        private const val CONTROL_ATTEMPTS = 100
        private const val RECEIVE_IDLE_TICKS = 3
        private const val SEND_IDLE_TICKS = 6
        private const val MAX_ASKS = 3

        /** Rounds of rest a stalled item gets in one session (ADR-084), and the longest rest, in ticks. */
        private const val MAX_RESTS = 4
        private const val MAX_REST_TICKS = 8L

        init {
            // Every Request of an item's rounds is served: the first, its asks, and one per rest (review H3).
            check(1 + MAX_ASKS + MAX_RESTS <= MAX_REPEATS) { "Invariant: rests fit the sender's Request budget" }
        }
        private const val MAX_REPEATS = 8

        /** Whole copies of an item one session may seal, on top of [MAX_REPEATS] windows for retries. */
        private const val SEAL_COPIES = 4
        private const val MAX_REQUEST_IDS = 64
        private const val CALL_PATIENCE = 3
        private const val DONE_SESSIONS = 4
        private const val MAX_OWED = 32
        private val TICK = 10.seconds
        private const val MAX_SIZE = 1L shl 31
        private const val ON = "1"
        private val PUMP_RETRY = 50.milliseconds
        private val ACTIVE = setOf(TransferState.Pending, TransferState.Transferring)
        private val TAG = LogTag.of("Transfer")
        private val FAULT = LogEvent.of("transfer.fault")
        private val ABORTED = LogEvent.of("transfer.aborted")
        private val MALFORMED = LogEvent.of("transfer.malformed")

        /** An abort reason as stored in failure_code: negative, so it never collides with an ErrorCode number. */
        fun abortCode(reason: AbortReason): Int = -reason.id
    }
}

/** What the person asked transfers to do. */
sealed interface TransferCommand {
    val messageId: String

    class Accept(override val messageId: String) : TransferCommand

    class Decline(override val messageId: String) : TransferCommand

    class Cancel(override val messageId: String) : TransferCommand

    /** The message is gone: stop moving its file (no state change; the caller shreds the attachment). */
    class Release(override val messageId: String) : TransferCommand
}
