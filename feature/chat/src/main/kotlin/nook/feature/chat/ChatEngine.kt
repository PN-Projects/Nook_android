package nook.feature.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.AttachmentKind
import nook.core.protocol.chat.CaptureKind
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.ChatEnvelope
import nook.core.protocol.chat.ChatFrame
import nook.core.protocol.chat.ChatFrames
import nook.core.protocol.chat.ChatMessage
import nook.core.protocol.chat.ChatReassembler
import nook.core.protocol.chat.DecodedChat
import nook.core.protocol.chat.DecodedChatFrame
import nook.core.protocol.chat.MessageId
import nook.core.protocol.chat.RatchetBundle
import nook.core.protocol.chat.ReceiptKind
import nook.core.protocol.mailbox.SmallText
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.text.StrictUtf8
import nook.core.ratchet.ChatRatchet
import nook.core.ratchet.Decrypted
import nook.core.rtc.ChatInbound
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.ChatTransport
import nook.core.rtc.PartnerFeatures
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.shared.SharedSyncPort
import nook.core.signaling.mailbox.EarlyText
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.Author
import nook.core.storage.db.CallNoteLimits
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.ReactionEntity
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.StickerSource
import nook.core.storage.db.SystemLines
import nook.core.storage.db.TransferState
import nook.feature.chat.pins.PinAnnouncer
import nook.feature.chat.pins.PinForget
import nook.feature.chat.pins.PinLimits
import nook.feature.chat.pins.PinLineWindow
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The pairing chat belongs to: [digest] binds the ratchet records to the verified partner's identity, and nothing
 * created before [pairedAtMillis] (a previous partner's messages) is ever sent to, changed by or acknowledged to this
 * partner (security review H1).
 */
class ChatPairing(digest: ByteArray, val pairedAtMillis: Long) {
    val digest: ByteArray = digest.copyOf()
}

/**
 * The chat engine (M5): one writer for everything chat does, so ratchet state, the outbox and the history never race.
 *
 * - **Sessions:** on every confirmed Nook session ([ChatTransport.link]) both phones send a fresh ratchet bundle. The
 *   offerer starts a post-quantum ratchet session (PQXDH, ADR-064) when it has none or the partner asks for one; the
 *   bundle exchange is itself sealed under the Nook session, so only the paired partner's phone can take part.
 *   Nothing but the bundle is sent before the partner's bundle arrives: the partner sends it only once its own side
 *   of the session is confirmed, so no burst can overtake its confirmation.
 * - **Delivered means persisted** (rule 17): an incoming message is decrypted and stored in one transaction, and only
 *   then acknowledged; an outgoing one is Delivered only when that acknowledgement arrives, and Read only after it
 *   was Delivered. Anything not Delivered is sent again on the next session (the partner applies it once).
 * - **Edits, deletions and reactions** are best effort (FR-CHAT-2): kept with their change time and sent on each
 *   session after the last one handed over; the latest change wins on both phones.
 * - **Fail closed:** a malformed or spliced frame, an envelope that does not parse and a message from the same minor
 *   that does not decode can only come from a broken or hostile peer, so the session ends as a security failure
 *   (ADR-060). A ratchet message that fails authentication is dropped; a few in a row ask for a new ratchet session,
 *   and [MAX_AUTH_FAILURES] in one session end it. A different ratchet identity is a safety notice ([securityAlert]),
 *   never accepted.
 * - **Sharing:** typing and read receipts are sent only while the person shares them (rule 11).
 *
 * Every input goes through one bounded channel ([INPUT_CAPACITY]); a slow store back-pressures the transport, whose
 * own bound then ends the session rather than losing a message silently. Failures are typed and counted, never
 * logged with content.
 */
// One state machine on one single-writer channel; its handlers are small and private. Splitting it would share its
// mutable session state across classes, which the single-writer design exists to avoid.
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass")
class ChatEngine(
    private val transport: ChatTransport,
    private val store: ChatStore,
    /** The verified partner's pairing; null while locked or unpaired (then chat waits). */
    private val pairing: suspend () -> ChatPairing?,
    private val random: SecureRandomSource,
    private val clock: NookClock,
    private val scope: CoroutineScope,
    /** Whether this person shares typing and read receipts (COUPLE_FEATURES.md section 4). Read on every use. */
    private val shareTypingAndRead: () -> Boolean,
    /** Called with the number of new incoming messages stored (for the neutral notification). */
    private val onIncoming: (Int) -> Unit = {},
    private val logger: NookLogger? = null,
    /** Shared collections sync, carried inside this ratchet (ADR-066); null: not part of this build. */
    private val shared: SharedSyncPort? = null,
    /** History mirror checks, carried inside this ratchet (ADR-071); null: not part of this build. */
    private val history: SharedSyncPort? = null,
    /** Partner-assisted restore, carried inside this ratchet (ADR-072); null: not part of this build. */
    private val restore: SharedSyncPort? = null,
    /** Pulses and "Can you talk?", carried inside this ratchet (ADR-087); null: not part of this build. */
    private val together: SharedSyncPort? = null,
    /** The files behind attachments, for crypto-shredding consumed and expired items (M6); null in text-only tests. */
    private val files: AttachmentFiles? = null,
    /** Called after an attachment offer is stored, so transfers look for work (M6). */
    private val onAttachments: () -> Unit = {},
    /** Called with a message id before its attachment is shredded, so a transfer of it stops first (FR-MEDIA-8). */
    private val beforeShred: suspend (String) -> Unit = {},
    /**
     * Called after a message is removed: a sticker no pack, favourite or message names any more is crypto-shredded
     * then (ADR-070), so a disappearing sticker really disappears.
     */
    private val releaseStickers: suspend (List<ByteArray>) -> Unit = {},
    /**
     * A new message was stored while there is no link: the partner's closed Nook can be told (ADR-083). With the
     * message itself when it is plain text the sender did not protect, so it may reach a closed Nook (ADR-086).
     */
    private val onQueuedApart: (SmallText?) -> Unit = {},
    /** Called when the link becomes ready: the spell apart is over (ADR-083). */
    private val onTogether: () -> Unit = {},
    /**
     * The partner's features arrived: whether its Companion Link is on (ProtocolFeatures.ALERTS, ADR-083) and whether
     * it keeps short messages (SMALL_CHAT, ADR-086).
     */
    private val onPartnerAlerts: (alerts: Boolean, texts: Boolean) -> Unit = { _, _ -> },
    /** This person edited or deleted their own message [id]: an early copy not yet sent is withdrawn (ADR-086). */
    private val onOwnChanged: (String) -> Unit = {},
    /**
     * Whether content shows now (StorageSession.contentShown: unlocked and not veiled, ADR-084). Read on every own
     * capture notice, which is refused while false; false by default, so a notice fails closed (integration review L2).
     */
    private val contentShown: () -> Boolean = { false },
    /** Buddy backup offers and answers, carried inside this ratchet (ADR-104); null: not part of this build. */
    private val buddy: SharedSyncPort? = null,
    /**
     * ADR-108: messages deleted for both (by either phone) or removed when they disappeared, once the change committed:
     * their pins and stars go too. Identifiers only, never content.
     */
    private val onGone: (List<String>) -> Unit = {},
) {
    private sealed interface Input {
        class Link(val link: ChatLink?) : Input

        class Frame(val inbound: ChatInbound) : Input

        class Command(val command: ChatCommand, val reply: CompletableDeferred<Outcome<String>>) : Input

        data object Flush : Input

        class Features(val features: PartnerFeatures?) : Input

        class PortOut(
            val port: RatchetPort,
            val epoch: Int,
            val payload: ByteArray,
            val reply: CompletableDeferred<LinkSend>,
        ) : Input {
            /** Exactly one of the loop and a timed-out sender claims it, so a message given up on never leaves. */
            val claimed = AtomicBoolean(false)
        }

        class PortAbort(val port: RatchetPort, val epoch: Int, val security: Boolean) : Input

        /** A history repair put own messages back in the outbox: walk it from the start (ADR-071). */
        class Resend(val epoch: Int, val after: String) : Input

        /** Disappearing messages past their deadline are removed (DATA_MODEL.md section 5). */
        data object Sweep : Input
    }

    /** Per Nook session; discarded with it. */
    private class LinkState(
        val link: ChatLink,
        val pairing: ChatPairing,
        val hasSession: Boolean,
        /** Chat opened part-way through the session (it was locked): frames before this point were not read. */
        val late: Boolean,
    ) {
        val reassembler = ChatReassembler()

        /** Late: the partner may be part-way through an envelope, so pieces are skipped until one starts. */
        var resync = late

        /** The partner's bundle arrived: the partner is ready, and (offerer) the ratchet session is settled. */
        var ready = false
        var halted = false
        var bundlesSent = 0
        var bundlesReceived = 0
        var restarts = 0

        /** A new ratchet session was asked for and has not formed yet: never asked again meanwhile (protocol M3). */
        var wantRestart = false
        var resent = false
        var authFailuresInRow = 0
        var authFailures = 0
        var busyRounds = 0

        /** Highest own identifier handed to this session (the outbox cursor). */
        var sentUpTo = ""
        var lastTypingSent: Long? = null
        var flushRetry: Job? = null

        /**
         * The outbox cursor before the first attachment offer passed over for want of the partner's feature bits;
         * the outbox goes back to it when they arrive, so only rows from there on are offered again (protocol L9).
         */
        var heldOffersFrom: String? = null

        /** A view-once notice or the timer waits for the partner's feature bits. */
        var heldNotices = false

        val since: Long get() = pairing.pairedAtMillis
    }

    /** How one message fared. */
    private enum class Tx { Sent, Unsendable, Busy, Closed }

    private val inputs = Channel<Input>(INPUT_CAPACITY)
    private val typingState = MutableStateFlow(false)
    private val alertState = MutableStateFlow(false)
    private val moreState = MutableStateFlow(false)
    private var state: LinkState? = null

    /** Frames of a session whose link is not known yet (it ended, or is being replaced): bounded. */
    private val early = ArrayDeque<ChatInbound>()
    private var earlyOverflow: Int? = null

    /** The newest session whose link was seen: frames of older ones are never parked (security review L2). */
    private var newestEpoch = Int.MIN_VALUE

    /** A session whose frames arrived while chat could not open in it (locked, unpaired): it opens late. */
    private var missedEpoch: Int? = null
    private var linkRetry: Job? = null
    private var typingExpiry: Job? = null

    /** One timer for the earliest disappearing deadline: no wake-ups while nothing is due (battery). */
    private var sweepJob: Job? = null
    private var sweepAt: Long? = null
    private var lastId: MessageId? = null
    private var started = false

    /** The partner's feature bits for the newest session it announced them in. */
    private var partnerFeatures: PartnerFeatures? = null

    /** When the newest partner capture line of each kind was stored (ADR-101): at most two entries. */
    private val captureShownAt = EnumMap<CaptureKind, Long>(CaptureKind::class.java)

    /** Shared sync, history checks, restore and together signals: each is linked to one session at a time. */
    private val ports: List<RatchetPort> = listOfNotNull(
        shared?.let { RatchetPort(it, ProtocolFeatures.SHARED_SYNC, ChatMessage::Shared) },
        history?.let { RatchetPort(it, ProtocolFeatures.HISTORY, ChatMessage::History, strict = true) },
        restore?.let { RatchetPort(it, ProtocolFeatures.RESTORE, ChatMessage::Restore, strict = true) },
        together?.let { RatchetPort(it, ProtocolFeatures.TOGETHER, ChatMessage::Together) },
        // Strict: type 16 goes only to a partner that announced Caps bit 30 in this session (ADR-104).
        buddy?.let { RatchetPort(it, ProtocolFeatures.BUDDY, ChatMessage::Buddy, strict = true) },
    )

    /** The partner is typing (cleared after [TYPING_TIMEOUT] without a refresh, or when the session ends). */
    val partnerTyping: StateFlow<Boolean> = typingState.asStateFlow()

    /** A ratchet identity that differs from the pinned one arrived: shown as a safety notice, never ignored. */
    val securityAlert: StateFlow<Boolean> = alertState.asStateFlow()

    /**
     * A message that reached this closed Nook early said more waits for the next session (ADR-086, flag bit 1); false
     * again once the partner's phone is ready on a link.
     */
    val moreWaiting: StateFlow<Boolean> = moreState.asStateFlow()

    /** Starts following the transport. Call once. */
    fun start() {
        check(!started) { "Invariant: started once" }
        started = true
        scope.launch {
            transport.link.distinctUntilChangedBy { it?.epoch }.collect { inputs.send(Input.Link(it)) }
        }
        scope.launch { transport.inbound.collect { inputs.send(Input.Frame(it)) } }
        scope.launch { transport.partnerFeatures.collect { inputs.send(Input.Features(it)) } }
        scope.launch { for (input in inputs) safely(input) }
        scope.launch { inputs.send(Input.Sweep) }
    }

    /** Deliberately broad: one bad input must never stop chat (ENGINEERING_STANDARDS 2.10). */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun safely(input: Input) {
        try {
            handle(input)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            logger?.debug(TAG, FAULT)
            (input as? Input.Command)?.reply?.complete(failure(ErrorCode.PLATFORM_INTERNAL))
            (input as? Input.PortOut)?.takeIf { it.claimed.get() }?.reply?.complete(LinkSend.Closed)
        }
        ports.forEach(::linkPort)
    }

    /** Queues a text for the partner; the identifier, or a typed error (empty, too long, not UTF-8, locked). */
    suspend fun send(body: String, replyTo: String? = null, captureProtected: Boolean = false): Outcome<String> =
        command(ChatCommand.Send(body, replyTo, captureProtected))

    suspend fun edit(id: String, body: String): Outcome<String> = command(ChatCommand.Edit(id, body))

    /** Own message: deleted for both (best effort). Partner's message: deleted on this phone only. */
    suspend fun delete(id: String): Outcome<String> = command(ChatCommand.Delete(id))

    /** An empty [emoji] removes this phone's reaction. */
    suspend fun react(id: String, emoji: String): Outcome<String> = command(ChatCommand.React(id, emoji))

    suspend fun typing(active: Boolean): Outcome<String> = command(ChatCommand.Typing(active))

    /** Sharing of typing was just turned off: a "typing" the partner may still show is withdrawn, once. */
    suspend fun stopTyping(): Outcome<String> = command(ChatCommand.StopTyping)

    /** Everything received so far has been seen (the chat is open at the newest message). */
    suspend fun markRead(): Outcome<String> = command(ChatCommand.MarkRead)

    /**
     * Short messages that reached this closed Nook early (ADR-086): stored as the partner's own messages, exactly as
     * the chat ratchet stores them, in one transaction; one already stored is skipped. The count stored, or a typed
     * error (locked, no verified partner, the identity-changed alert). Safe to repeat.
     */
    suspend fun receiveEarly(texts: List<EarlyText>): Outcome<Int> =
        when (val stored = command(ChatCommand.Early(texts))) {
            is Outcome.Failure -> stored
            is Outcome.Success -> Outcome.Success(stored.value.toIntOrNull() ?: 0)
        }

    /**
     * Offers a file already in the vault to the partner (M6). Refused unless the partner is verified and their
     * identity is unchanged (FR-MEDIA-5); the offer itself waits in the outbox for a confirmed session.
     */
    suspend fun sendAttachment(draft: AttachmentDraft): Outcome<String> = command(ChatCommand.SendAttachment(draft))

    /**
     * Sends a sticker from the library by its content hash (ADR-070): hash first, so a partner who already holds it
     * fetches nothing. A sensitive sticker is always capture-protected.
     */
    suspend fun sendSticker(
        hash: ByteArray,
        replyTo: String? = null,
        captureProtected: Boolean = false
    ): Outcome<String> =
        command(ChatCommand.SendSticker(hash, replyTo, captureProtected))

    /**
     * A partner's view-once item is being opened (FR-MEDIA-7): it is consumed now, before anything is shown, and the
     * partner told, so a lock, a crash or a closed screen can never let it open twice (security review H2). Its file
     * stays only for the viewer that is opening it; [shredViewOnce] removes it when that closes, and the sweep after
     * every unlock removes any the viewer could not.
     */
    suspend fun consumeViewOnce(id: String): Outcome<String> = command(ChatCommand.ConsumeViewOnce(id))

    /** Crypto-shreds the file of a view-once item already consumed; nothing for any other message. */
    suspend fun shredViewOnce(id: String): Outcome<String> = command(ChatCommand.ShredViewOnce(id))

    /** The chat's disappearing timer for new messages, in seconds (0: off); both phones use the latest. */
    suspend fun setDisappearTimer(seconds: Int): Outcome<String> = command(ChatCommand.SetDisappearTimer(seconds))

    /**
     * This phone noticed a screenshot or a screen recording of Nook while nothing on screen was protected (ADR-101,
     * FR-MEDIA-11): a chat line here, and a best-effort notice to the partner. The line's id, or an empty id when one
     * of this kind still waits for the partner (nothing new is queued), or a typed error (locked, unpaired).
     */
    suspend fun noteCapture(kind: CaptureKind): Outcome<String> = command(ChatCommand.NoteCapture(kind))

    /** ADR-108: this person pinned a message: "You pinned a message", a local line that is never sent. */
    suspend fun notePinned(): Outcome<String> = command(ChatCommand.NotePinned)

    /**
     * ADR-114: a local "Call note" line for each call note whose call has ended and that has no line yet (at most
     * [CallNoteLimits.LINES_PER_PASS] at once), each tied to its note in the same transaction, so a crash never leaves
     * a line without its note or writes one twice. Never sent. The result is the number of lines written. The caller
     * runs it only while no call is active, so a note still being written gets its line after its call.
     */
    suspend fun lineCallNotes(): Outcome<String> = command(ChatCommand.LineCallNotes)

    /**
     * ADR-108: the partner's pins present now (message identifiers). Each one not announced before gets a local line,
     * "[Partner] pinned a message" (at most [PinAnnouncer.MAX_LINES] at once); the result is the number of lines.
     */
    suspend fun announcePins(partnerPins: List<String>): Outcome<String> =
        command(ChatCommand.AnnouncePins(partnerPins))

    private suspend fun command(command: ChatCommand): Outcome<String> {
        val reply = CompletableDeferred<Outcome<String>>()
        inputs.send(Input.Command(command, reply))
        return reply.await()
    }

    private suspend fun handle(input: Input) {
        when (input) {
            is Input.Link -> onLink(input.link)
            is Input.Frame -> onFrame(input.inbound)
            is Input.Command -> input.reply.complete(onCommand(input.command))
            Input.Flush -> flush()
            is Input.Features -> onFeatures(input.features)
            Input.Sweep -> sweepExpired()
            is Input.PortOut -> if (input.claimed.compareAndSet(false, true)) {
                var result = LinkSend.Closed
                try {
                    result = sendPort(input.port, input.epoch, input.payload)
                } finally {
                    input.reply.complete(result)
                }
            }
            is Input.PortAbort -> if (input.port.epoch == input.epoch) {
                abort(input.epoch, if (input.security) ErrorCode.PROTOCOL_MALFORMED else OVERFLOW, input.security)
            }
            is Input.Resend -> state?.takeIf { it.link.epoch == input.epoch }?.let { current ->
                // Never forward: only the rows from the oldest one put back are read again.
                current.sentUpTo = minOf(current.sentUpTo, input.after)
                flush()
            }
        }
    }

    // ---- Ratchet ports: shared collections sync (ADR-066) and history checks (ADR-071) ------------------------------

    /**
     * One feature carried inside this ratchet: its [port], the Caps [feature] bit that gates it, and the chat message
     * that wraps its payload. [epoch] is the session it is linked to, if any.
     */
    private class RatchetPort(
        val port: SharedSyncPort,
        val feature: Long,
        val wrap: (ByteArray) -> ChatMessage,
        /** Accepted only on a session whose partner bits announced [feature] (history checks, ADR-071). */
        val strict: Boolean = false,
    ) {
        var epoch: Int? = null
    }

    /**
     * Keeps a port linked to the session whose ratchet is ready, while the partner announced the feature in it;
     * unlinks it when that session ends or halts. Runs after every input. O(1).
     */
    private fun linkPort(plug: RatchetPort) {
        val current = state?.takeIf { it.ready && !it.halted }
        plug.epoch?.let { epoch ->
            if (current?.link?.epoch == epoch) return
            plug.port.linkDown(epoch)
            plug.epoch = null
        }
        val announced = partnerFeatures?.takeIf { it.epoch == current?.link?.epoch }?.features ?: return
        if (current != null && ProtocolFeatures.has(announced, plug.feature)) startPort(plug, current)
    }

    private fun startPort(plug: RatchetPort, current: LinkState) {
        plug.epoch = current.link.epoch
        val features = partnerFeatures?.takeIf { it.epoch == current.link.epoch }?.features ?: 0L
        plug.port.linkUp(ChatPortLink(plug, current.link.epoch, if (current.link.offerer) 0 else 1, features))
    }

    /**
     * A port's message from the partner, authenticated by the ratchet. Its sending proves the partner read this
     * phone's feature bit, so the port links now even if the partner's own bits have not arrived yet. A strict port
     * (history checks) is accepted only once linked by the partner's own bits.
     */
    private fun onPort(current: LinkState, plug: RatchetPort?, payload: ByteArray) {
        plug ?: return // Never announced, so never sent by an honest partner: ignored.
        if (plug.strict && plug.epoch != current.link.epoch) return // The partner's bits never announced it: dropped.
        if (plug.epoch != current.link.epoch) {
            plug.epoch?.let(plug.port::linkDown)
            startPort(plug, current)
        }
        if (!plug.port.receive(current.link.epoch, payload)) {
            // More waiting than the window allows: a bound of this phone's, so the session ends plainly.
            abort(current.link.epoch, OVERFLOW, security = false)
        }
    }

    /**
     * The partner started a new session ([firstContact]): what this phone sent may be lost, so it goes again, once.
     * The ports start over before the frame's own port message is handed over, so a resync never discards it
     * (protocol re-review L1). True when this frame started it over.
     */
    private fun startOver(current: LinkState, firstContact: Boolean): Boolean {
        if (!firstContact || current.resent) return false
        current.resent = true
        current.sentUpTo = ""
        resyncPorts(current)
        return true
    }

    /** Port messages of this session may have been lost: each port starts over (bounded there). */
    private fun resyncPorts(current: LinkState) {
        ports.forEach { plug -> if (plug.epoch == current.link.epoch) plug.port.resync(current.link.epoch) }
    }

    private suspend fun sendPort(plug: RatchetPort, epoch: Int, payload: ByteArray): LinkSend {
        val current = state?.takeIf { it.link.epoch == epoch && plug.epoch == epoch && !it.halted }
            ?: return LinkSend.Closed
        if (!current.ready) return LinkSend.Busy
        val message = plug.wrap(payload)
        val sent = try {
            transmit(current, message)
        } finally {
            forget(message)
        }
        return when (sent) {
            Tx.Sent -> LinkSend.Sent
            Tx.Busy -> LinkSend.Busy
            Tx.Unsendable, Tx.Closed -> LinkSend.Closed
        }
    }

    /** A port's view of one session: sends queue behind chat's own work on this engine's single loop. */
    private inner class ChatPortLink(
        private val plug: RatchetPort,
        override val epoch: Int,
        override val rank: Int,
        override val partnerFeatures: Long,
    ) : SharedLink {
        override suspend fun send(payload: ByteArray): LinkSend {
            val reply = CompletableDeferred<LinkSend>()
            val out = Input.PortOut(plug, epoch, payload, reply)
            val answer = withTimeoutOrNull(SHARED_SEND_TIMEOUT) {
                inputs.send(out)
                reply.await()
            }
            // Given up on: Busy only if the loop never took it; if it did, its answer always comes (never twice sent).
            return answer ?: if (out.claimed.compareAndSet(false, true)) LinkSend.Busy else reply.await()
        }

        override fun abort(security: Boolean) {
            inputs.trySend(Input.PortAbort(plug, epoch, security))
        }

        override fun outboxChanged(after: String) {
            // Dropped only while the inbox is full; the next session walks the whole outbox anyway.
            inputs.trySend(Input.Resend(epoch, after))
        }

        override fun flushNow() {
            // Dropped only while the inbox is full; the next flush sends the same.
            inputs.trySend(Input.Flush)
        }
    }

    // ---- Sessions --------------------------------------------------------------------------------------------------

    private suspend fun onLink(link: ChatLink?) {
        // The same session can arrive twice (a frame brought it in ahead of its link update): once is enough.
        if (link != null && state?.link?.epoch == link.epoch) return
        state?.flushRetry?.cancel()
        state = null
        setTyping(false)
        if (link == null) return
        sweepExpired()
        newestEpoch = maxOf(newestEpoch, link.epoch)
        // A partner without chat (an older minor) drops chat frames: nothing is sent at all (PROTOCOL.md section 10).
        if (link.partnerMinor < CHAT_MINOR) return
        if (earlyOverflow == link.epoch) {
            // A bound of this phone's own, not the partner's doing: no safety notice (security review L2).
            earlyOverflow = null
            return abort(link.epoch, OVERFLOW, security = false)
        }
        openLink(link)
    }

    /** Binds the ratchet to the pairing and sends this phone's bundle; nothing at all while locked or unpaired. */
    private suspend fun openLink(link: ChatLink) {
        // Locked (the pairing cannot be read yet): tried again while this session lasts, so chat opens late, not never.
        val bound = pairing() ?: return retryLinkWhenUnlocked(link)
        val opened = store.transaction { tx ->
            tx.requeueSending()
            if (lastId == null) lastId = tx.newestOutgoing()?.let(MessageId::parse)
            val ratchet = ratchet(tx)
            ratchet.bind(bound.digest)
            ratchet.hasSession() to ratchet.bundle()
        }
        val (hasSession, bundle) = when (opened) {
            is Outcome.Failure -> return retryLinkWhenUnlocked(link)
            is Outcome.Success -> opened.value
        }
        val late = missedEpoch == link.epoch
        val current = LinkState(link, bound, hasSession, late)
        state = current
        linkRetry?.cancel()
        val waiting = early.filter { it.epoch == link.epoch }
        early.clear()
        waiting.forEach { onFrame(it) }
        if (state !== current) return
        val own = (bundle as? Outcome.Success)?.value ?: return
        // Without a session here, or opened late (the partner's bundle may have been missed), this phone asks for a
        // new session: the partner answers with a fresh bundle, and the session that forms tells both phones that the
        // other is ready. Nothing is sent under a session one side cannot read (protocol review N-M1, N-M4).
        val ask = late || !hasSession
        val sent = sendBundle(current, if (ask) own.copy(needSession = true) else own)
        current.wantRestart = ask && sent
    }

    /** Storage was locked when the session came up (security review L7): tried again while it lasts, by one job. */
    private fun retryLinkWhenUnlocked(link: ChatLink) {
        if (linkRetry?.isActive == true) return
        linkRetry = scope.launch {
            delay(LINK_RETRY)
            if (transport.link.value?.epoch == link.epoch && state == null) inputs.send(Input.Link(link))
        }
    }

    /** A bundle waits for room like a fragment does, and counts only once it has left (protocol review N-M2). */
    private suspend fun sendBundle(current: LinkState, bundle: RatchetBundle): Boolean {
        val sent = send(current, ChatFrames.encode(ChatFrame.Bundle(bundle)), patient = true) == ChatSend.Sent
        if (sent) current.bundlesSent++
        return sent
    }

    /** A fresh bundle, built only when the per-session budget allows one more (protocol review M3). */
    private suspend fun freshBundle(current: LinkState): RatchetBundle? {
        if (current.bundlesSent >= MAX_BUNDLES) return null
        val fresh = store.transaction { ratchet(it).bundle() }
        return ((fresh as? Outcome.Success)?.value as? Outcome.Success)?.value
    }

    /** Asks the partner for a new ratchet session (theirs or ours is gone): once until one forms, bounded. */
    private suspend fun requestSession(current: LinkState) {
        if (current.wantRestart) return
        val bundle = freshBundle(current) ?: return
        current.wantRestart = sendBundle(current, bundle.copy(needSession = true))
    }

    private suspend fun onBundle(current: LinkState, bundle: RatchetBundle) {
        current.bundlesReceived++
        if (!current.link.offerer) return onBundleAsResponder(current, bundle)
        if (current.restarts >= MAX_BUNDLES || current.bundlesReceived > MAX_BUNDLES * 2) return
        val started = store.transaction { tx ->
            val ratchet = ratchet(tx)
            if (ratchet.hasSession() && !bundle.needSession && !current.wantRestart) {
                Outcome.Success(false)
            } else {
                when (val start = ratchet.start(bundle)) {
                    is Outcome.Failure -> start
                    is Outcome.Success -> Outcome.Success(true)
                }
            }
        }
        when (val result = (started as? Outcome.Success)?.value) {
            null -> logger?.debug(TAG, START_FAILED) // Storage locked: the next session tries again.
            is Outcome.Failure -> onStartFailure(current, result.error.code)
            is Outcome.Success -> if (result.value) {
                current.restarts++
                current.wantRestart = false
                markReady(current)
                current.sentUpTo = "" // Everything undelivered goes again under the new session.
                resyncPorts(current)
                // The first message establishes the session on the partner's phone even with an empty outbox.
                transmit(current, ChatMessage.Typing(false))
                flush()
            } else if (!current.ready) {
                markReady(current)
                flush()
            }
        }
    }

    /**
     * The offerer starts sessions. Its first bundle answers this phone's and says the partner is ready; with a session
     * already here, chat flows at once. A later bundle asking for a session means the offerer needs fresh pre-keys
     * from this phone (each bundle's one-time keys work once).
     */
    private suspend fun onBundleAsResponder(current: LinkState, bundle: RatchetBundle) {
        if (current.bundlesReceived > MAX_BUNDLES) return
        // The offerer has no usable session (it lost its state, or opened late): its next message forms a new one,
        // and readiness waits for that, never for the old session it cannot read (protocol review N-M1).
        if (bundle.needSession) {
            freshBundle(current)?.let { sendBundle(current, it) }
            return
        }
        if (current.bundlesReceived == 1 && current.hasSession && !current.ready) {
            markReady(current)
            flush()
        }
    }

    /** A different ratchet identity is a safety notice and stops chat on this session; anything else is poison. */
    private fun onStartFailure(current: LinkState, code: ErrorCode) {
        logger?.debug(TAG, START_FAILED) { listOf(LogField.Code("code", code)) }
        if (code == ErrorCode.CRYPTO_IDENTITY_CHANGED) {
            alertState.value = true
            current.halted = true
            current.ready = false
        } else {
            abort(current.link.epoch, code)
        }
    }

    /**
     * Ends chat in session [epoch]: nothing more is read from or sent to it. [security]: the partner's input could only
     * come from a broken or hostile phone, which ends the session as a security failure (ADR-060).
     */
    private fun abort(epoch: Int, code: ErrorCode, security: Boolean = true) {
        logger?.debug(TAG, ABORTED) { listOf(LogField.Code("code", code)) }
        state?.takeIf { it.link.epoch == epoch }?.let {
            it.halted = true
            it.ready = false
            it.flushRetry?.cancel()
        }
        transport.abortChat(epoch, security)
    }

    // ---- Receiving -------------------------------------------------------------------------------------------------

    private suspend fun onFrame(inbound: ChatInbound) {
        var current = state?.takeIf { it.link.epoch == inbound.epoch }
        if (current == null) {
            // Link and frames come through two flows: a frame of the session that is up now brings its link in first
            // (protocol review M1), so frames are never parked behind a link update that is already known.
            val known = transport.link.value?.takeIf { it.epoch == inbound.epoch } ?: return park(inbound)
            onLink(known)
            // Chat is off on this session (locked, unpaired, an older partner): nothing is acknowledged, so the
            // partner sends it again on a later session.
            current = state?.takeIf { it.link.epoch == inbound.epoch }
            if (current == null) {
                missedEpoch = known.epoch
                return
            }
        }
        if (current.halted) return
        val decoded = ChatFrames.decode(inbound.plaintext, current.link.partnerMinor)
        val frame = when (decoded) {
            is Outcome.Failure -> return abort(current.link.epoch, decoded.error.code)
            is Outcome.Success -> (decoded.value as? DecodedChatFrame.Frame)?.frame ?: return
        }
        when (frame) {
            is ChatFrame.Bundle -> onBundle(current, frame.bundle)
            is ChatFrame.Fragment -> {
                // The rest of an envelope that began before chat opened here: the partner sends it again.
                if (current.resync && !frame.first) return
                current.resync = false
                when (val whole = current.reassembler.accept(frame)) {
                    is Outcome.Failure -> abort(current.link.epoch, whole.error.code)
                    is Outcome.Success -> whole.value?.let { onEnvelope(current, it) }
                }
            }
        }
    }

    /** A frame of a newer session than the one known: kept until its link arrives, never beyond [MAX_EARLY]. */
    private fun park(inbound: ChatInbound) {
        if (inbound.epoch <= newestEpoch) return
        if (early.size < MAX_EARLY) {
            early.addLast(inbound)
        } else {
            // A lost frame would be a silent gap: that session is ended when it shows up instead.
            earlyOverflow = inbound.epoch
            early.clear()
        }
    }

    private data class Received(
        val delivered: String? = null,
        val stored: Boolean = false,
        val typing: Boolean? = null,
        val firstContact: Boolean = false,
        /** A message for a ratchet port: (feature bit, payload). */
        val port: Pair<Long, ByteArray>? = null,
        val offer: Boolean = false,
        /** The disappearing deadline of what was stored, for the sweeper's timer. */
        val deadline: Long? = null,
        /** A message the partner deleted that had an attachment: (message id, attachment id), to crypto-shred. */
        val removed: Pair<String, String>? = null,
        /** A partner capture line was stored (ADR-101): its kind, noted once the transaction committed. */
        val capture: CaptureKind? = null,
        /** A message the partner deleted for both (ADR-108): its pins and stars go once the transaction committed. */
        val gone: String? = null,
    )

    /** What one opened envelope turned out to be. */
    private sealed interface Opened {
        class Applied(val received: Received) : Opened

        class Refused(val code: ErrorCode) : Opened

        /** Authenticated, but not a message this minor can read: poison (PROTOCOL.md section 6.1). */
        class Malformed(val code: ErrorCode) : Opened
    }

    /** Decodes and applies one decrypted plaintext; a buddy message's plaintext is zeroed after (ADR-104 L6). */
    private fun applyOpened(tx: ChatTx, opened: Decrypted, minor: Int, now: Long, since: Long): Opened =
        when (val decoded = ChatCodec.decode(opened.plaintext, minor)) {
            is Outcome.Failure -> Opened.Malformed(decoded.error.code)
            is Outcome.Success -> {
                val message = (decoded.value as? DecodedChat.Message)?.message
                val applied = message?.let { applyNoted(tx, it, now, since) } ?: Received()
                // It may hold a transfer key or a return token: the message keeps its own copy until the port has it.
                if (message is ChatMessage.Buddy) opened.plaintext.fill(0)
                Opened.Applied(applied.copy(firstContact = opened.firstContact))
            }
        }

    private suspend fun onEnvelope(current: LinkState, bytes: ByteArray) {
        val envelope = when (val parsed = ChatEnvelope.decode(bytes)) {
            is Outcome.Failure -> return abort(current.link.epoch, parsed.error.code)
            is Outcome.Success -> parsed.value
        }
        val now = clock.nowEpochMillis()
        val minor = current.link.partnerMinor
        val outcome = store.transaction { tx ->
            when (val opened = ratchet(tx).decrypt(envelope)) {
                is Outcome.Failure -> Opened.Refused(opened.error.code)
                is Outcome.Success -> applyOpened(tx, opened.value, minor, now, current.since)
            }
        }
        val received = when (val result = (outcome as? Outcome.Success)?.value) {
            // Storage locked: the partner sends chat again; the ports start over to recover what this frame held.
            null -> return resyncPorts(current)
            is Opened.Refused -> return onDecryptFailure(current, result.code).also {
                if (result.code != ErrorCode.CRYPTO_RATCHET_DUPLICATE) resyncPorts(current)
            }
            is Opened.Malformed -> return abort(current.link.epoch, result.code)
            is Opened.Applied -> result.received
        }
        current.authFailuresInRow = 0
        if (!current.ready) {
            markReady(current)
            flush()
        }
        val fresh = startOver(current, received.firstContact)
        received.typing?.let(::setTyping)
        received.port?.let { (feature, payload) ->
            onPort(current, ports.firstOrNull { it.feature == feature }, payload)
            // The buddy port copies what it keeps; this copy may hold a transfer key or a return token (ADR-104 L6).
            if (feature == ProtocolFeatures.BUDDY) payload.fill(0)
        }
        received.delivered?.let { id ->
            transmit(current, ChatMessage.Receipt(ReceiptKind.Delivered, listOf(id.toId())))
        }
        if (received.stored) {
            setTyping(false)
            onIncoming(1)
            noteCaptureShown(received, now)
        }
        if (received.offer) onAttachments()
        received.removed?.let { (message, attachment) -> shredFor(message, attachment) }
        received.gone?.let { id -> guardedCallback { onGone(listOf(id)) } }
        received.deadline?.let(::armSweep)
        if (received.firstContact) {
            current.wantRestart = false
            // What this phone sent under the old session may be lost: it goes again, once.
            if (fresh) flush()
        }
    }

    /** A partner capture line was stored (ADR-101): later ones of its kind within a minute add no line. */
    private fun noteCaptureShown(received: Received, now: Long) {
        received.capture?.let { captureShownAt[it] = now }
    }

    private suspend fun onDecryptFailure(current: LinkState, code: ErrorCode) {
        logger?.debug(TAG, DROPPED) { listOf(LogField.Code("code", code)) }
        when (code) {
            ErrorCode.CRYPTO_RATCHET_DUPLICATE -> Unit
            // The offerer that started a session in this Nook session waits: the partner's phone re-sends once it
            // reads the new session's first message. Otherwise ask for a new session (bounded).
            ErrorCode.CRYPTO_RATCHET_NO_SESSION -> if (!(current.link.offerer && current.restarts > 0)) {
                requestSession(current)
            }
            ErrorCode.CRYPTO_IDENTITY_CHANGED -> {
                alertState.value = true
                current.halted = true
                current.ready = false
            }
            else -> onAuthFailure(current)
        }
    }

    /**
     * Sessions that cross (both phones restarting at once) produce a few honest authentication failures, so one never
     * ends anything. A run of them means the two ratchets are out of step: a new session is asked for (protocol M11).
     * Many in one Nook session can only be a broken or hostile peer: the session ends (security review M1).
     */
    private suspend fun onAuthFailure(current: LinkState) {
        current.authFailures++
        current.authFailuresInRow++
        if (current.authFailures >= MAX_AUTH_FAILURES) return abort(current.link.epoch, AUTH_FAILED)
        if (current.authFailuresInRow >= AUTH_FAILURES_BEFORE_RESTART) requestSession(current)
    }

    /** Applies one authenticated message inside the transaction; returns what to do after it commits. */
    /** [apply], noting a read gap for anything stored below the read marker (ADR-086). */
    private fun applyNoted(tx: ChatTx, message: ChatMessage, now: Long, since: Long): Received =
        apply(tx, message, now, since).also { applied ->
            if (applied.stored) applied.delivered?.let { id -> noteReadGap(tx, id) }
        }

    private fun applyText(tx: ChatTx, message: ChatMessage.Text, now: Long, since: Long): Received {
        val row = incoming(message, now, since)
        val stored = tx.insert(row)
        // ADR-086: an early copy of this message (a SmallChat) yields to the ratchet's, which the sender sealed.
        val corrected = !stored && tx.confirmText(row)
        if (corrected) logger?.debug(TAG, EARLY_CORRECTED)
        val armed = stored || corrected
        return Received(delivered = message.id.text, stored = stored, deadline = row.disappearDeadline.takeIf { armed })
    }

    private fun apply(tx: ChatTx, message: ChatMessage, now: Long, since: Long): Received = when (message) {
        is ChatMessage.Text -> applyText(tx, message, now, since)
        is ChatMessage.Edit -> Received().also {
            if (ofThisPairing(tx, message.target, since)) {
                tx.edit(message.target.text, Direction.Incoming, message.body, message.editedAtMillis)
            }
        }
        is ChatMessage.Delete -> {
            val target = message.target.text
            // ADR-086: an early copy of it still waiting on this phone is never stored after this.
            withdraw(tx, target)
            val gone = ofThisPairing(tx, message.target, since) &&
                tx.delete(target, Direction.Incoming, message.atMillis)
            Received(
                removed = if (gone) tx.find(target)?.attachmentId?.let { target to it } else null,
                gone = target.takeIf { gone },
            )
        }
        is ChatMessage.Reaction -> Received().also { applyReaction(tx, message, since) }
        is ChatMessage.Receipt -> Received().also {
            when (message.kind) {
                ReceiptKind.Delivered -> tx.markDelivered(message.ids.map { it.text }, now, since)
                ReceiptKind.Read -> message.ids.firstOrNull()?.let { tx.markReadUpTo(it.text, now, since) }
            }
        }
        is ChatMessage.Typing -> Received(typing = message.active)
        is ChatMessage.Shared -> Received(port = ProtocolFeatures.SHARED_SYNC to message.payload)
        is ChatMessage.History -> Received(port = ProtocolFeatures.HISTORY to message.payload)
        is ChatMessage.Restore -> Received(port = ProtocolFeatures.RESTORE to message.payload)
        is ChatMessage.Together -> Received(port = ProtocolFeatures.TOGETHER to message.payload)
        is ChatMessage.Buddy -> Received(port = ProtocolFeatures.BUDDY to message.payload)
        is ChatMessage.Attachment -> {
            val row = incomingOffer(message, now, since)
            val stored = tx.insert(row)
            // The attachment row is named by the message id: own items use 32 hex digits, so names never collide.
            if (stored) tx.transfers.insert(offerRow(message, row.createdAt, autoAccept(tx)))
            val deadline = row.disappearDeadline.takeIf { stored }
            Received(delivered = message.id.text, stored = stored, offer = stored, deadline = deadline)
        }
        is ChatMessage.ViewOnceOpened -> viewOnceOpened(tx, message.target, now, since)
        is ChatMessage.DisappearTimer -> Received().also { applyTimer(tx, message, now) }
        is ChatMessage.Sticker -> receiveSticker(tx, message, now, since)
        is ChatMessage.CaptureNotice -> receiveCapture(tx, message, now, since)
    }

    /**
     * ADR-101: the partner's phone noticed a capture. Stored as an incoming System line under the sender's id and
     * acknowledged like a message (a duplicate is acknowledged again, never shown twice). A notice of a kind whose
     * last line is less than [CAPTURE_COALESCE] old is acknowledged without a new line, so a flood is one line.
     * O(log n).
     */
    private fun receiveCapture(tx: ChatTx, message: ChatMessage.CaptureNotice, now: Long, since: Long): Received {
        val last = captureShownAt[message.kind]
        if (last != null && now - last in 0 until CAPTURE_COALESCE.inWholeMilliseconds) {
            return Received(delivered = message.id.text)
        }
        val row = MessageEntity(
            id = message.id.text,
            direction = Direction.Incoming,
            kind = MessageKind.System,
            body = message.kind.lineCode(),
            replyTo = null,
            state = MessageState.Delivered,
            failureCode = null,
            createdAt = createdAt(message.id, now, since),
            sentAt = message.sentAtMillis,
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
        val stored = tx.insert(row)
        return Received(delivered = message.id.text, stored = stored, capture = message.kind.takeIf { stored })
    }

    /**
     * A sticker is stored and acknowledged like an attachment offer, and fetched without a tap: it is small, and a
     * sticker this phone already holds costs nothing (the transfer engine answers Done at once, hash first). Tags are
     * normalized here, never trusted.
     */
    private fun receiveSticker(tx: ChatTx, message: ChatMessage.Sticker, now: Long, since: Long): Received {
        val protected = message.captureProtected || message.sensitive
        val row = MessageEntity(
            id = message.id.text,
            direction = Direction.Incoming,
            kind = MessageKind.Sticker,
            body = null,
            replyTo = message.replyTo?.text,
            state = MessageState.Delivered,
            failureCode = null,
            createdAt = createdAt(message.id, now, since),
            sentAt = message.sentAtMillis,
            deliveredAt = now,
            readAt = null,
            disappearAfterSeconds = message.disappearAfterSeconds.takeIf { it > 0 },
            disappearDeadline = deadline(message.disappearAfterSeconds, now),
            viewOnce = false,
            viewOnceConsumed = false,
            edited = false,
            deleted = false,
            attachmentId = message.id.text,
            retryCount = 0,
            nextAttemptAt = null,
            captureProtected = protected,
        )
        val stored = tx.insert(row)
        if (stored) {
            tx.stickers.offered(offeredSticker(message, now))
            tx.transfers.insert(stickerOfferRow(message, row.createdAt))
        }
        val deadline = row.disappearDeadline.takeIf { stored }
        return Received(delivered = message.id.text, stored = stored, offer = stored, deadline = deadline)
    }

    private fun offeredSticker(message: ChatMessage.Sticker, now: Long) = StickerEntity(
        hash = message.contentHash,
        fileId = null,
        vaultFileName = null,
        wrappedFileKey = null,
        animated = message.animated,
        width = message.width,
        height = message.height,
        frames = message.frames,
        durationMs = message.durationMillis,
        byteSize = message.size,
        sensitive = message.sensitive,
        source = StickerSource.Received,
        createdAt = now,
    )

    private fun stickerOfferRow(message: ChatMessage.Sticker, createdAt: Long) = AttachmentEntity(
        id = message.id.text,
        messageId = message.id.text,
        kind = MessageKind.Sticker,
        vaultFileName = null,
        displayName = null,
        byteSize = message.size.toLong(),
        mimeType = STICKER_TYPE,
        contentHash = message.contentHash,
        wrappedFileKey = null,
        thumbnail = null,
        width = message.width,
        height = message.height,
        durationMs = message.durationMillis.toLong().takeIf { it > 0 },
        transferState = TransferState.Pending,
        bytesTransferred = 0,
        source = AttachmentSource.Received,
        savedToVault = false,
        exported = false,
        createdAt = createdAt,
        transferKey = message.transferKey,
        accepted = true,
    )

    /**
     * The partner opened this phone's view-once item. Opened there means it arrived whole: this phone's copy goes even
     * if the transfer's Done was lost (protocol review H2), so a view-once item never stays on the sender's phone.
     */
    private fun viewOnceOpened(tx: ChatTx, target: MessageId, now: Long, since: Long): Received {
        val id = target.text
        val own = ofThisPairing(tx, target, since) &&
            tx.find(id)?.let { it.direction == Direction.Outgoing && it.viewOnce } == true
        if (!own) return Received()
        tx.consumeViewOnce(id, Direction.Outgoing, now)
        return Received(removed = tx.find(id)?.attachmentId?.let { id to it })
    }

    /** Offers are fetched without a tap only when the person chose that and has not paused incoming media. */
    private fun autoAccept(tx: ChatTx): Boolean =
        tx.setting(ChatSettingKeys.AUTO_ACCEPT_MEDIA) == ON && tx.setting(ChatSettingKeys.MEDIA_PAUSED) != ON

    /** The latest timer change wins on both phones; one from a clock far ahead is held to now plus a little. */
    private fun applyTimer(tx: ChatTx, message: ChatMessage.DisappearTimer, now: Long) {
        val at = minOf(message.atMillis, now + MAX_CLOCK_AHEAD_MILLIS)
        val current = tx.setting(ChatSettingKeys.DISAPPEAR_AT)?.toLongOrNull() ?: Long.MIN_VALUE
        if (at <= current) return
        tx.putSetting(ChatSettingKeys.DISAPPEAR_SECONDS, message.seconds.toString())
        tx.putSetting(ChatSettingKeys.DISAPPEAR_AT, at.toString())
        // Received, so never echoed back.
        tx.putSetting(ChatSettingKeys.DISAPPEAR_SENT_AT, at.toString())
    }

    /**
     * The sender's clock orders the conversation: a clock far ahead is held to now plus a little, and nothing sorts
     * before this pairing began (it could otherwise pose as a previous partner's message).
     */
    private fun createdAt(id: MessageId, now: Long, since: Long): Long =
        maxOf(since, minOf(id.timeMillis, now + MAX_CLOCK_AHEAD_MILLIS))

    /** A disappearing message received now goes [seconds] from now (ADR-068); 0 is off. */
    private fun deadline(
        seconds: Int,
        from: Long
    ): Long? = if (seconds > 0) from + seconds * MILLIS_PER_SECOND else null

    private fun incomingOffer(message: ChatMessage.Attachment, now: Long, since: Long) = MessageEntity(
        id = message.id.text,
        direction = Direction.Incoming,
        kind = message.kind.toMessageKind(),
        body = message.caption.ifEmpty { null },
        replyTo = message.replyTo?.text,
        state = MessageState.Delivered,
        failureCode = null,
        createdAt = createdAt(message.id, now, since),
        sentAt = message.sentAtMillis,
        deliveredAt = now,
        readAt = null,
        disappearAfterSeconds = message.disappearAfterSeconds.takeIf { it > 0 },
        disappearDeadline = deadline(message.disappearAfterSeconds, now),
        viewOnce = message.viewOnce,
        viewOnceConsumed = false,
        edited = false,
        deleted = false,
        attachmentId = message.id.text,
        retryCount = 0,
        nextAttemptAt = null,
        // View-once is always protected (the codec refuses anything else).
        captureProtected = message.captureProtected || message.viewOnce,
    )

    private fun offerRow(message: ChatMessage.Attachment, createdAt: Long, accepted: Boolean) = AttachmentEntity(
        id = message.id.text,
        messageId = message.id.text,
        kind = message.kind.toMessageKind(),
        vaultFileName = null,
        // Format characters (bidi overrides among them) could disguise an extension on export: never kept (L7).
        displayName = shownName(message.name),
        byteSize = message.size,
        mimeType = message.mediaType,
        contentHash = message.contentHash,
        wrappedFileKey = null,
        // A view-once item shows nothing before it is opened, not even a blurred thumbnail.
        thumbnail = message.thumbnail.takeIf { it.isNotEmpty() && !message.viewOnce },
        width = message.width.takeIf { it > 0 },
        height = message.height.takeIf { it > 0 },
        durationMs = message.durationMillis.takeIf { it > 0 },
        transferState = TransferState.Pending,
        bytesTransferred = 0,
        source = AttachmentSource.Received,
        savedToVault = false,
        exported = false,
        createdAt = createdAt,
        transferKey = message.transferKey,
        accepted = accepted,
    )

    /**
     * A reply target only when it is a message of this pairing (ADR-082 security review H1): never a message brought
     * back from an archive or an earlier partner's, whose identifier would tell the partner when it was written.
     */
    private fun replyOf(tx: ChatTx, target: String?, since: Long): String? =
        target?.let(MessageId::parse)?.takeIf { ofThisPairing(tx, it, since) }?.text

    /**
     * The partner may change only messages of this pairing: never a previous partner's (security review H1). Restored
     * messages count, though their times predate the restore pairing (ADR-072 amendment item 13).
     */
    private fun ofThisPairing(
        tx: ChatTx,
        target: MessageId,
        since: Long
    ): Boolean = tx.ofThisPairing(target.text, since)

    /**
     * One reaction per person per message, the latest wins; a reaction to a message not stored here, or to a System
     * line (immutable, ADR-101), is dropped.
     */
    private fun applyReaction(tx: ChatTx, message: ChatMessage.Reaction, since: Long) {
        val target = message.target.text
        if (!ofThisPairing(tx, message.target, since)) return
        if (tx.find(target)?.kind == MessageKind.System) return
        val existing = tx.reaction(target, Author.Partner)
        if (existing == null || existing.time < message.atMillis) {
            tx.putReaction(ReactionEntity(target, Author.Partner, message.emoji, message.atMillis))
        }
    }

    private fun incoming(message: ChatMessage.Text, now: Long, since: Long) = MessageEntity(
        id = message.id.text,
        direction = Direction.Incoming,
        kind = MessageKind.Text,
        body = message.body,
        replyTo = message.replyTo?.text,
        state = MessageState.Delivered,
        failureCode = null,
        createdAt = createdAt(message.id, now, since),
        sentAt = message.sentAtMillis,
        deliveredAt = now,
        readAt = null,
        disappearAfterSeconds = message.disappearAfterSeconds.takeIf { it > 0 },
        disappearDeadline = deadline(message.disappearAfterSeconds, now),
        viewOnce = false,
        viewOnceConsumed = false,
        edited = false,
        deleted = false,
        attachmentId = null,
        retryCount = 0,
        nextAttemptAt = null,
        captureProtected = message.captureProtected,
    )

    private fun setTyping(active: Boolean) {
        typingExpiry?.cancel()
        typingState.value = active
        if (active) {
            typingExpiry = scope.launch {
                delay(TYPING_TIMEOUT)
                typingState.value = false
            }
        }
    }

    // ---- Commands --------------------------------------------------------------------------------------------------

    private suspend fun onCommand(command: ChatCommand): Outcome<String> = when (command) {
        is ChatCommand.Send -> queue(command)
        is ChatCommand.Edit -> {
            val body = command.body.trim()
            if (!fits(body, ChatCodec.MAX_TEXT_BYTES)) {
                failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            } else {
                local(command.id) { tx, at -> tx.edit(command.id, Direction.Outgoing, body, at) }
                    .also { if (it is Outcome.Success) guardedCallback { onOwnChanged(command.id) } }
            }
        }
        is ChatCommand.Delete -> deleteMessage(command.id).also {
            if (it is Outcome.Success) {
                guardedCallback { onOwnChanged(command.id) }
                guardedCallback { onGone(listOf(command.id)) }
            }
        }
        is ChatCommand.React -> if (command.emoji.isNotEmpty() && !fits(command.emoji, ChatCodec.MAX_EMOJI_BYTES)) {
            failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        } else {
            local(command.id) { tx, at ->
                (tx.find(command.id)?.let { it.kind != MessageKind.System } == true).also { ok ->
                    if (ok) tx.putReaction(ReactionEntity(command.id, Author.Me, command.emoji, at))
                }
            }
        }
        is ChatCommand.Typing -> sendTyping(command.active)
        ChatCommand.StopTyping -> withdrawTyping()
        ChatCommand.MarkRead -> applyRead()
        is ChatCommand.SendAttachment -> queueAttachment(command.draft)
        is ChatCommand.SendSticker -> queueSticker(command)
        is ChatCommand.ConsumeViewOnce -> consume(command.id)
        is ChatCommand.ShredViewOnce -> shredConsumed(command.id)
        is ChatCommand.SetDisappearTimer -> setTimer(command.seconds)
        is ChatCommand.Early -> storeEarly(command.texts)
        is ChatCommand.NoteCapture -> queueCapture(command.kind)
        ChatCommand.NotePinned -> {
            val now = clock.nowEpochMillis()
            store.transaction { tx -> insertLocalLine(tx, SystemLines.PIN_MINE, now) }
        }
        is ChatCommand.AnnouncePins -> announcePartnerPins(command.ids)
        ChatCommand.LineCallNotes -> lineCallNotesNow()
    }

    /**
     * ADR-108: a line only this phone shows, stored as an own Delivered System row: never in the outbox (only Queued,
     * Sending and Sent rows are), never sent, never counted as unread or waiting, never in the history checks. Like
     * the restore lines, it shows only on an own row, so a partner can never make one appear. O(log n).
     */
    private fun insertLocalLine(tx: ChatTx, code: String, now: Long): String {
        if (lastId == null) lastId = tx.newestOutgoing()?.let(MessageId::parse)
        val row = outgoingRow(nextId(now), code, null, captureProtected = false, disappearSeconds = 0)
            .copy(kind = MessageKind.System, state = MessageState.Delivered, deliveredAt = now)
        tx.insert(row)
        return row.id
    }

    /**
     * ADR-114: one local line per finished call note, tied to it in the same transaction. A line whose note could not
     * be tied (gone meanwhile) is removed again, so no line ever opens nothing. O(k log n) for k ≤
     * [CallNoteLimits.LINES_PER_PASS] notes.
     */
    private suspend fun lineCallNotesNow(): Outcome<String> {
        val now = clock.nowEpochMillis()
        return store.transaction { tx ->
            tx.unlinkedCallNotes(CallNoteLimits.LINES_PER_PASS).count { note ->
                val line = insertLocalLine(tx, SystemLines.CALL_NOTE, now)
                tx.linkCallNote(note, line).also { tied -> if (!tied) tx.remove(line) }
            }.toString()
        }
    }

    /**
     * ADR-108: lines for the partner's new pins, and what was announced, in one transaction: a crash between the two
     * never repeats a line. Only pins of a message this phone holds in the current pairing count (amendment, security
     * review H1 and L2): a pin naming an earlier partner's message, an imported archive row, a system line, a deleted
     * message or one not here is ignored, so a partner can never make lines appear for messages that do not exist.
     * Lines are bounded per window ([PinLineWindow]). O(p log n + k log n) for p ≤ [PinLimits.READ] pins read and
     * k ≤ [PinAnnouncer.MAX_LINES] lines.
     */
    private suspend fun announcePartnerPins(ids: List<String>): Outcome<String> {
        if (ids.isEmpty()) return Outcome.Success("0")
        val since = pairing()?.pairedAtMillis ?: return Outcome.Success("0")
        val now = clock.nowEpochMillis()
        return store.transaction { tx ->
            val held = ids.asSequence().take(PinLimits.READ).filter { id -> heldPinnable(tx, id, since) }.toList()
            val before = PinAnnouncer.decode(tx.setting(ChatSettingKeys.PINS_ANNOUNCED))
            val window = PinLineWindow.at(tx.setting(ChatSettingKeys.PIN_LINES), now)
            val next = PinAnnouncer.next(before, held, window.budget)
            repeat(next.lines) { insertLocalLine(tx, SystemLines.PIN_PARTNER, now) }
            if (next.lines > 0) tx.putSetting(ChatSettingKeys.PIN_LINES, window.plus(next.lines).encode())
            if (next.remembered != before) {
                tx.putSetting(ChatSettingKeys.PINS_ANNOUNCED, PinAnnouncer.encode(next.remembered))
            }
            next.lines.toString()
        }
    }

    /** A message of this pairing on this phone that may be pinned (MarkRules.pinnable's rule, in the transaction). */
    private fun heldPinnable(tx: ChatTx, id: String, since: Long): Boolean {
        val target = MessageId.parse(id)?.takeIf { it.text == id } ?: return false
        val row = tx.find(id) ?: return false
        return row.kind != MessageKind.System && !row.deleted && !row.archived && ofThisPairing(tx, target, since)
    }

    /**
     * ADR-101: an own capture notice, stored as a System line and queued for the partner as chat type 15 like any own
     * message (re-sent until the partner says it is stored). At most one of each kind waits: while one has not
     * reached the partner, a new one adds nothing. It never alerts a closed Nook (ADR-083): it is not something the
     * person wrote. O(log n + k), k the own messages still waiting.
     *
     * Refused with STORAGE_LOCKED unless [contentShown], checked first and again inside the transaction: a capture
     * raised while a lock or panic closes protected views stores nothing, whatever the thread timing (integration
     * review L2). A refused notice is dropped, never kept for later.
     */
    private suspend fun queueCapture(kind: CaptureKind): Outcome<String> {
        if (!contentShown()) return failure(ErrorCode.STORAGE_LOCKED)
        if (alertState.value) return failure(ErrorCode.CRYPTO_IDENTITY_CHANGED)
        val paired = pairing() ?: return failure(ErrorCode.PEER_NO_PARTNER)
        val now = maxOf(clock.nowEpochMillis(), paired.pairedAtMillis)
        val code = kind.lineCode()
        val stored = store.transaction { tx ->
            if (!contentShown()) return@transaction null
            if (tx.noticeWaiting(code)) return@transaction ""
            if (lastId == null) lastId = tx.newestOutgoing()?.let(MessageId::parse)
            val row = outgoingRow(nextId(now), code, null, captureProtected = false, disappearSeconds = 0)
                .copy(kind = MessageKind.System)
            tx.insert(row)
            row.id
        }
        val id = when (stored) {
            is Outcome.Failure -> return stored
            is Outcome.Success -> stored.value ?: return failure(ErrorCode.STORAGE_LOCKED)
        }
        if (id.isNotEmpty()) requestFlush()
        return Outcome.Success(id)
    }

    /**
     * ADR-086: each kept message as the ratchet's Text would be stored (same row, same pairing scope); O(n) inserts in
     * one transaction. Never while the partner's identity changed.
     */
    private suspend fun storeEarly(texts: List<EarlyText>): Outcome<String> {
        if (alertState.value) return failure(ErrorCode.CRYPTO_IDENTITY_CHANGED)
        val since = pairing()?.pairedAtMillis ?: return failure(ErrorCode.PEER_NO_PARTNER)
        val now = clock.nowEpochMillis()
        val stored = store.transaction { tx ->
            val withdrawn = withdrawnIds(tx).toHashSet()
            texts.mapNotNull { early -> early.asChat() }
                // Never one the partner deleted since, nor one from before this pairing (reviews H1, L2).
                .filter { message -> message.id.text !in withdrawn && message.id.timeMillis >= since }
                // Insert only: an early copy never changes a row, so a ratchet copy stored first stays the message
                // (security review round 2, M-1).
                .filter { message ->
                    tx.insert(incoming(message, now, since)).also { new -> if (new) noteReadGap(tx, message.id.text) }
                }
                .map { message -> message.id }
        }
        val inserted = when (stored) {
            is Outcome.Failure -> return stored
            is Outcome.Success -> stored.value.toHashSet()
        }
        if (inserted.isNotEmpty()) onIncoming(inserted.size)
        // The sender said something earlier waits for the next session (bit 1): the chat says so until then, only
        // from a message actually stored and only while the phones are apart (protocol review round 3, L-B).
        val more = texts.any { it.text.earlierWaiting && MessageId.fromBytes(it.text.id) in inserted }
        if (more && state?.ready != true) moreState.value = true
        return Outcome.Success(inserted.size.toString())
    }

    /** The ids of [ChatSettingKeys.WITHDRAWN_IDS]: O(k) for k ≤ [MAX_WITHDRAWN]. */
    private fun withdrawnIds(tx: ChatTx): List<String> =
        tx.setting(ChatSettingKeys.WITHDRAWN_IDS)?.split(WITHDRAWN_SEPARATOR)?.filter { it.isNotEmpty() }.orEmpty()

    /** Remembers [id] as deleted by the partner, keeping the newest [MAX_WITHDRAWN] (ADR-086, security review H1). */
    private fun withdraw(tx: ChatTx, id: String) {
        val ids = withdrawnIds(tx)
        if (id in ids) return
        val kept = (ids + id).takeLast(MAX_WITHDRAWN)
        tx.putSetting(ChatSettingKeys.WITHDRAWN_IDS, kept.joinToString(WITHDRAWN_SEPARATOR.toString()))
    }

    /** A kept message as the chat ratchet delivers it; null for an id that does not parse. */
    private fun EarlyText.asChat(): ChatMessage.Text? {
        val id = MessageId.fromBytes(text.id) ?: return null
        return ChatMessage.Text(
            id = id,
            // The id's time, as the ratchet copy's row is created at, rather than when the frame went (review L1).
            sentAtMillis = id.timeMillis,
            captureProtected = false,
            replyTo = text.replyTo?.let(MessageId::fromBytes),
            disappearAfterSeconds = 0,
            body = text.body,
        )
    }

    /**
     * Text the wire accepts: non-empty, valid UTF-8 (a lone surrogate from a keyboard has none, protocol review M4)
     * and within [max] bytes. Checked before anything is stored, so a message never sits Sent that cannot be sent.
     */
    private fun fits(text: String, max: Int): Boolean {
        val bytes = StrictUtf8.encode(text) ?: return false
        return bytes.size in 1..max
    }

    private suspend fun queue(command: ChatCommand.Send): Outcome<String> {
        val body = command.body.trim()
        if (body.isEmpty()) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val bytes = StrictUtf8.encode(body) ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        if (bytes.size > ChatCodec.MAX_TEXT_BYTES) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        val replyTo = command.replyTo?.takeIf { MessageId.parse(it) != null }
        val paired = pairing() ?: return failure(ErrorCode.PEER_NO_PARTNER)
        // Never before the pairing began, even after the clock stepped back: such a message would read as one of an
        // earlier pairing and never be sent.
        val now = maxOf(clock.nowEpochMillis(), paired.pairedAtMillis)
        val stored = store.transaction { tx ->
            // Own identifiers only ever increase, across restarts and clock steps too (protocol review M9).
            if (lastId == null) lastId = tx.newestOutgoing()?.let(MessageId::parse)
            val reply = replyOf(tx, replyTo, paired.pairedAtMillis)
            val row = outgoingRow(nextId(now), body, reply, command.captureProtected, timer(tx))
            tx.insert(row)
            row
        }
        val row = when (stored) {
            is Outcome.Failure -> return stored
            is Outcome.Success -> stored.value
        }
        row.disappearDeadline?.let(::armSweep)
        storedNew(row.earlyCopy())
        return Outcome.Success(row.id)
    }

    /**
     * ADR-086: only plain text, by an allow-list: a text row with no attachment, no capture protection, no timer and
     * not view-once may reach a closed Nook.
     */
    private fun MessageEntity.earlyCopy(): SmallText? {
        val plain = kind == MessageKind.Text && attachmentId == null && !viewOnce && !captureProtected &&
            disappearAfterSeconds == null
        if (!plain) return null
        val text = body ?: return null
        val id = MessageId.parse(this.id) ?: return null
        return SmallText(id.bytes, replyTo?.let(MessageId::parse)?.bytes, text)
    }

    /** The chat's disappearing timer now, in seconds (0: off). */
    private fun timer(tx: ChatTx): Int =
        tx.setting(ChatSettingKeys.DISAPPEAR_SECONDS)?.toIntOrNull()?.coerceIn(0, ChatCodec.MAX_DISAPPEAR_SECONDS) ?: 0

    private fun outgoingRow(
        id: MessageId,
        body: String?,
        replyTo: String?,
        captureProtected: Boolean,
        disappearSeconds: Int,
    ) = MessageEntity(
        id = id.text,
        direction = Direction.Outgoing,
        kind = MessageKind.Text,
        body = body,
        replyTo = replyTo,
        state = MessageState.Queued,
        failureCode = null,
        createdAt = id.timeMillis,
        sentAt = null,
        deliveredAt = null,
        readAt = null,
        disappearAfterSeconds = disappearSeconds.takeIf { it > 0 },
        // The sender's copy goes the same time after it was written as the partner's after it arrived.
        disappearDeadline = deadline(disappearSeconds, id.timeMillis),
        viewOnce = false,
        viewOnceConsumed = false,
        edited = false,
        deleted = false,
        attachmentId = null,
        retryCount = 0,
        nextAttemptAt = null,
        captureProtected = captureProtected,
    )

    /**
     * An offer for a file the media pipeline already stripped and wrote into the vault (FR-MEDIA-1, FR-MEDIA-2). The
     * message and attachment rows are written in one transaction with a fresh transfer key (ADR-068); the codec's own
     * bounds are checked first, so an offer never sits in the outbox that cannot be sent.
     */
    private suspend fun queueAttachment(draft: AttachmentDraft): Outcome<String> {
        // FR-MEDIA-5: never to a partner whose identity changed, never without a verified partner.
        if (alertState.value) return failure(ErrorCode.CRYPTO_IDENTITY_CHANGED)
        if (!OWN_ATTACHMENT_ID.matches(draft.attachmentId)) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val paired = pairing() ?: return failure(ErrorCode.PEER_NO_PARTNER)
        val replyTo = draft.replyTo?.let(MessageId::parse)
        val probe = draft.offer(MessageId.of(0, ByteArray(ID_RANDOM_BYTES)), 0, replyTo, ByteArray(TRANSFER_KEY_BYTES))
        if (ChatCodec.encode(probe) is Outcome.Failure) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val now = maxOf(clock.nowEpochMillis(), paired.pairedAtMillis)
        val stored = store.transaction { tx ->
            if (lastId == null) lastId = tx.newestOutgoing()?.let(MessageId::parse)
            val id = nextId(now)
            val reply = replyOf(tx, replyTo?.text, paired.pairedAtMillis)
            val row = outgoingRow(id, draft.caption.ifEmpty { null }, reply, draft.protected, timer(tx))
                .copy(kind = draft.kind.toMessageKind(), attachmentId = draft.attachmentId, viewOnce = draft.viewOnce)
            tx.insert(row)
            tx.transfers.insert(draft.row(id, random.nextBytes(TRANSFER_KEY_BYTES)))
            row
        }
        val row = when (stored) {
            is Outcome.Failure -> return stored
            is Outcome.Success -> stored.value
        }
        row.disappearDeadline?.let(::armSweep)
        storedNew()
        return Outcome.Success(row.id)
    }

    /**
     * Queues a sticker from the library: the message and an attachment row without a file (the sticker row holds it)
     * with a fresh transfer key, in one transaction, and the sticker's use counted for recents (ADR-070).
     */
    private suspend fun queueSticker(command: ChatCommand.SendSticker): Outcome<String> {
        if (alertState.value) return failure(ErrorCode.CRYPTO_IDENTITY_CHANGED)
        val paired = pairing() ?: return failure(ErrorCode.PEER_NO_PARTNER)
        val replyTo = command.replyTo?.let { MessageId.parse(it) ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD) }
        val now = maxOf(clock.nowEpochMillis(), paired.pairedAtMillis)
        val attachmentId = random.nextBytes(ATTACHMENT_ID_BYTES).joinToString("") { "%02x".format(it) }
        val stored = store.transaction { tx ->
            val sticker = tx.stickers.find(command.hash)?.takeIf { it.vaultFileName != null }
                ?: return@transaction null
            if (lastId == null) lastId = tx.newestOutgoing()?.let(MessageId::parse)
            val id = nextId(now)
            val protected = command.captureProtected || sticker.sensitive
            val row = outgoingRow(id, null, replyOf(tx, replyTo?.text, paired.pairedAtMillis), protected, timer(tx))
                .copy(kind = MessageKind.Sticker, attachmentId = attachmentId)
            tx.insert(row)
            tx.transfers.insert(ownStickerRow(attachmentId, id, sticker, random.nextBytes(TRANSFER_KEY_BYTES), now))
            tx.stickers.markUsed(command.hash, now)
            row
        }
        val row = when (stored) {
            is Outcome.Failure -> return stored
            is Outcome.Success -> stored.value ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        }
        row.disappearDeadline?.let(::armSweep)
        storedNew()
        return Outcome.Success(row.id)
    }

    private fun ownStickerRow(attachmentId: String, id: MessageId, sticker: StickerEntity, key: ByteArray, now: Long) =
        AttachmentEntity(
            id = attachmentId,
            messageId = id.text,
            kind = MessageKind.Sticker,
            vaultFileName = null,
            displayName = null,
            byteSize = sticker.byteSize.toLong(),
            mimeType = STICKER_TYPE,
            contentHash = sticker.hash,
            wrappedFileKey = null,
            thumbnail = null,
            width = sticker.width,
            height = sticker.height,
            durationMs = sticker.durationMs.toLong().takeIf { it > 0 },
            transferState = TransferState.Pending,
            bytesTransferred = 0,
            source = AttachmentSource.Sent,
            savedToVault = false,
            exported = false,
            createdAt = now,
            transferKey = key,
        )

    /**
     * The person is opening a view-once item (FR-MEDIA-7): marked consumed with its caption gone and the notice queued
     * for the partner like an edit (best effort). The file goes with [shredConsumed].
     */
    private suspend fun consume(id: String): Outcome<String> {
        val now = clock.nowEpochMillis()
        val consumed = store.transaction { tx ->
            val row = tx.find(id)?.takeIf { it.direction == Direction.Incoming && it.viewOnce && !it.viewOnceConsumed }
                ?: return@transaction null
            // Only a copy that is fully here can be opened, so only that one can be used up (security re-review L2).
            row.attachmentId?.let(tx.transfers::find)?.takeIf { it.transferState == TransferState.Complete }
                ?: return@transaction null
            val at = maxOf(now, (tx.setting(ChatSettingKeys.LAST_CHANGE_AT)?.toLongOrNull() ?: Long.MIN_VALUE) + 1)
            tx.consumeViewOnce(id, Direction.Incoming, at)
            tx.putSetting(ChatSettingKeys.LAST_CHANGE_AT, at.toString())
            true
        }
        when (consumed) {
            is Outcome.Failure -> return consumed
            is Outcome.Success -> consumed.value ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        }
        requestFlush()
        return Outcome.Success(id)
    }

    private suspend fun shredConsumed(id: String): Outcome<String> {
        val found = store.transaction { tx ->
            tx.find(id)?.takeIf { it.viewOnce && it.viewOnceConsumed }?.attachmentId
                ?.takeIf { tx.transfers.find(it) != null }
        }
        val attachment = when (found) {
            is Outcome.Failure -> return found
            is Outcome.Success -> found.value ?: return Outcome.Success(id)
        }
        beforeShred(id)
        return when (val shredded = files?.shredAttachment(attachment)) {
            is Outcome.Failure -> shredded
            else -> Outcome.Success(id)
        }
    }

    /** Deletes [id] for both phones; an attachment it had is crypto-shredded here at once (FR-MEDIA-8). */
    private suspend fun deleteMessage(id: String): Outcome<String> {
        var attachment: String? = null
        val deleted = local(id) { tx, at ->
            val found = tx.find(id)?.attachmentId
            (tx.delete(id, Direction.Outgoing, at) || tx.delete(id, Direction.Incoming, at))
                .also { if (it) attachment = found }
        }
        attachment?.let { shredFor(id, it) }
        return deleted
    }

    /**
     * Stops any transfer of [messageId]'s file, then crypto-shreds [attachmentId] (row, key, file, partial). A
     * sticker's hash goes to [collected] when given, else straight to the library, which shreds the sticker if
     * nothing else names it: O(log n) per hash, never a library scan (protocol review M6A M4).
     */
    private suspend fun shredFor(messageId: String, attachmentId: String, collected: MutableList<ByteArray>? = null) {
        val hash = (
            store.transaction { tx ->
                tx.transfers.find(attachmentId)?.takeIf { it.kind == MessageKind.Sticker }?.contentHash
            } as? Outcome.Success
            )?.value
        beforeShred(messageId)
        files?.shredAttachment(attachmentId)
        if (hash == null) return
        if (collected != null) collected += hash else releaseStickers(listOf(hash))
    }

    /** A new timer for messages written from now on; the partner adopts it if it is the latest. */
    private suspend fun setTimer(seconds: Int): Outcome<String> {
        if (seconds !in 0..ChatCodec.MAX_DISAPPEAR_SECONDS) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val now = clock.nowEpochMillis()
        val done = store.transaction { tx ->
            val at = maxOf(now, (tx.setting(ChatSettingKeys.DISAPPEAR_AT)?.toLongOrNull() ?: Long.MIN_VALUE) + 1)
            tx.putSetting(ChatSettingKeys.DISAPPEAR_SECONDS, seconds.toString())
            tx.putSetting(ChatSettingKeys.DISAPPEAR_AT, at.toString())
        }
        if (done is Outcome.Failure) return done
        requestFlush()
        return Outcome.Success(seconds.toString())
    }

    /**
     * Removes disappearing messages past their deadline, in bounded batches: attachments are crypto-shredded first,
     * then the rows go and the write-ahead log is truncated (DATA_MODEL.md section 5). Runs at start, on every
     * session and when the earliest deadline comes ([armSweep]). O(k log n) for k expired messages.
     */
    private suspend fun sweepExpired() {
        sweepJob?.cancel()
        sweepJob = null
        sweepAt = null
        var removed = 0
        var rounds = 0
        var more = true
        val stickers = ArrayList<ByteArray>()
        // At most MAX_SWEEP_PAGES pages of identifiers, handed on once (ADR-108: their pins go too).
        val gone = ArrayList<String>()
        while (more && rounds++ < MAX_SWEEP_PAGES) {
            val page = (store.transaction { it.expired(clock.nowEpochMillis(), PAGE) } as? Outcome.Success)?.value
                .orEmpty()
            for (row in page) {
                row.attachmentId?.let { shredFor(row.id, it, stickers) }
                if ((store.transaction { tx -> removeExpired(tx, row.id) } as? Outcome.Success)?.value == true) {
                    removed++
                    gone += row.id
                }
            }
            // A short page (or a locked store) means nothing more is due now.
            more = page.size == PAGE
        }
        if (removed > 0) {
            // Once per sweep, for the stickers of the removed messages only (ADR-070): bounded by the sweep's pages.
            if (stickers.isNotEmpty()) releaseStickers(stickers)
            files?.checkpoint()
            guardedCallback { onGone(gone) }
        }
        // Locked: nothing is armed; the next session or unlock sweeps again.
        (store.transaction { it.nextDeadline() } as? Outcome.Success)?.value?.let(::armSweep)
    }

    /**
     * Removes one expired message. A pinned one is noted in [ChatSettingKeys.PINS_TO_FORGET] in the same transaction
     * (ADR-108 amendment, review L1), so its pin goes even when the unpin after this sweep is lost to a lock or a
     * process death: the pin keeper drains the note until the unpin went through. O(log n + 64).
     */
    private fun removeExpired(tx: ChatTx, id: String): Boolean {
        val pinned = tx.pinned(id)
        val removed = tx.remove(id)
        if (removed && pinned) {
            tx.putSetting(ChatSettingKeys.PINS_TO_FORGET, PinForget.add(tx.setting(ChatSettingKeys.PINS_TO_FORGET), id))
        }
        return removed
    }

    /** Wakes the sweeper at [deadline] unless it is due earlier already; waits are capped for clock changes. */
    private fun armSweep(deadline: Long) {
        val armed = sweepAt
        if (armed != null && armed <= deadline) return
        sweepAt = deadline
        sweepJob?.cancel()
        val wait = (deadline - clock.nowEpochMillis()).coerceIn(0L, MAX_SWEEP_WAIT.inWholeMilliseconds)
        sweepJob = scope.launch {
            delay(wait)
            inputs.send(Input.Sweep)
        }
    }

    /**
     * The partner's feature bits. Offers held back for want of them go now, if it announced attachments. Notices
     * waiting for the answer go on either way: sent if it did, skipped if it did not (protocol re-review M3), so the
     * changes behind them are never held for the whole session.
     */
    private fun onFeatures(features: PartnerFeatures?) {
        partnerFeatures = features
        features?.let {
            val on = ProtocolFeatures.has(it.features, ProtocolFeatures.ALERTS)
            val texts = on && ProtocolFeatures.has(it.features, ProtocolFeatures.SMALL_CHAT)
            guardedCallback { onPartnerAlerts(on, texts) }
        }
        val current = state ?: return
        val announced = attachmentsAnnounced(current) ?: return
        // ADR-101: capture notices wait like offers, for their own bit.
        val reopened = announced || captureAnnounced(current)
        val rewind = current.heldOffersFrom.takeIf { reopened }
        if (rewind == null && !current.heldNotices) return
        if (reopened) current.heldOffersFrom = null
        current.heldNotices = false
        // Never forward: a rewind only ever re-reads rows (protocol re-review L2).
        rewind?.let { current.sentUpTo = minOf(current.sentUpTo, it) }
        requestFlush()
    }

    private fun attachmentsAllowed(current: LinkState): Boolean = attachmentsAnnounced(current) == true

    /** The partner announced capture notices in this session (Caps bit 28, ADR-101); false until its bits arrive. */
    private fun captureAnnounced(current: LinkState): Boolean =
        partnerFeatures?.takeIf { it.epoch == current.link.epoch }?.features
            ?.let { ProtocolFeatures.has(it, ProtocolFeatures.CAPTURE_NOTICE) } == true

    /** Text always; a sticker only to a partner that announced stickers too (chat type 11, ADR-070). */
    private fun allowed(current: LinkState, kind: MessageKind): Boolean = when (kind) {
        MessageKind.Text -> true
        // ADR-101: a capture notice only to a partner that announced the feature (chat type 15).
        MessageKind.System -> captureAnnounced(current)
        MessageKind.Sticker -> attachmentsAllowed(current) && partnerFeatures?.takeIf { it.epoch == current.link.epoch }
            ?.features?.let { ProtocolFeatures.has(it, ProtocolFeatures.STICKERS) } == true
        else -> attachmentsAllowed(current)
    }

    /**
     * Whether the partner announced attachments in this session; null until its features arrive. Chat types 8 to 10
     * (offers, view-once notices, the timer) go only to a partner that did: an older one would end the session on an
     * unknown type (protocol review H3).
     */
    private fun attachmentsAnnounced(current: LinkState): Boolean? {
        val announced = partnerFeatures?.takeIf { it.epoch == current.link.epoch }?.features ?: return null
        return ProtocolFeatures.has(announced, ProtocolFeatures.ATTACHMENTS)
    }

    /**
     * A local change (edit, delete, reaction) at a strictly increasing time, kept across restarts (security review
     * L1), then sent if a session is up.
     */
    private suspend fun local(id: String, change: (ChatTx, Long) -> Boolean): Outcome<String> {
        val now = clock.nowEpochMillis()
        val done = store.transaction { tx ->
            val last = tx.setting(ChatSettingKeys.LAST_CHANGE_AT)?.toLongOrNull() ?: Long.MIN_VALUE
            val at = maxOf(now, last + 1)
            change(tx, at).also { changed -> if (changed) tx.putSetting(ChatSettingKeys.LAST_CHANGE_AT, at.toString()) }
        }
        return when (done) {
            is Outcome.Failure -> done
            is Outcome.Success -> if (done.value) {
                requestFlush()
                Outcome.Success(id)
            } else {
                failure(ErrorCode.STORAGE_NOT_FOUND)
            }
        }
    }

    private suspend fun sendTyping(active: Boolean): Outcome<String> {
        val current = state?.takeIf { it.ready && !it.halted } ?: return Outcome.Success("")
        if (!shareTypingAndRead()) return Outcome.Success("")
        val now = clock.bootElapsedMillis()
        // At most one "typing" every TYPING_REFRESH; "stopped" always goes at once.
        val last = current.lastTypingSent
        if (active && last != null && now - last < TYPING_REFRESH.inWholeMilliseconds) return Outcome.Success("")
        current.lastTypingSent = if (active) now else null
        transmit(current, ChatMessage.Typing(active))
        return Outcome.Success("")
    }

    /** Only a "typing" this session actually sent is withdrawn: nothing new is shared by turning sharing off. */
    private suspend fun withdrawTyping(): Outcome<String> {
        val current = state?.takeIf { it.ready && !it.halted && it.lastTypingSent != null }
            ?: return Outcome.Success("")
        current.lastTypingSent = null
        transmit(current, ChatMessage.Typing(false))
        return Outcome.Success("")
    }

    /**
     * A message stored after a newer one was read (an early copy read first, ADR-086) sits below the read marker
     * unseen: the marker is not sent while it covers it, so Read is never claimed for what the person did not see
     * (protocol review round 2, H1). The next read closes the gap. O(1).
     */
    private fun noteReadGap(tx: ChatTx, id: String) {
        if (id >= tx.setting(ChatSettingKeys.READ_MARKER).orEmpty()) return
        val gap = tx.setting(ChatSettingKeys.READ_GAP).orEmpty()
        if (gap.isEmpty() || id < gap) tx.putSetting(ChatSettingKeys.READ_GAP, id)
    }

    /** Remembers what was seen (for the unread count); the receipt goes only while read receipts are shared. */
    private suspend fun applyRead(): Outcome<String> {
        val since = pairing()?.pairedAtMillis ?: return Outcome.Success("")
        val newest = store.transaction { tx ->
            val id = tx.newestIncoming(since) ?: return@transaction null
            val marker = tx.setting(ChatSettingKeys.READ_MARKER).orEmpty()
            if (id > marker) tx.putSetting(ChatSettingKeys.READ_MARKER, id)
            // Everything stored is seen now: a gap below the marker is closed.
            tx.putSetting(ChatSettingKeys.READ_GAP, "")
            // Read while receipts are not shared stays unshared, even after sharing is turned on (security review L5).
            if (!shareTypingAndRead() && id > tx.setting(ChatSettingKeys.READ_MARKER_SENT).orEmpty()) {
                tx.putSetting(ChatSettingKeys.READ_MARKER_SENT, id)
            }
            id
        }
        if (newest is Outcome.Failure) return newest
        requestFlush()
        return Outcome.Success((newest as Outcome.Success).value.orEmpty())
    }

    private fun nextId(now: Long): MessageId {
        val fresh = MessageId.of(now, random.nextBytes(ID_RANDOM_BYTES))
        val previous = lastId
        val id = if (previous != null && fresh <= previous) MessageId.successor(previous) ?: fresh else fresh
        lastId = id
        return id
    }

    /** Sending runs after the command has answered, so the screen never waits for a whole flush (protocol L5). */
    private fun requestFlush() {
        if (state?.ready == true) scope.launch { inputs.send(Input.Flush) }
    }

    /**
     * A new message of this person's is stored: it goes over the link now, or, with no link, the partner's closed Nook
     * is told that something waits (ADR-083; content-free, coalesced by the alert policy).
     */
    private fun storedNew(text: SmallText? = null) {
        when {
            state?.ready == true -> requestFlush()
            // A link that is not ready yet (a handshake under way, a partner that never gets ready) still alerts: the
            // message may wait for a later meeting. Never while the partner's identity changed (security alert).
            !alertState.value -> guardedCallback { onQueuedApart(text) }
        }
    }

    /** The partner is ready on this link: messages flow directly, so a spell apart is over (ADR-083). */
    private fun markReady(current: LinkState) {
        current.ready = true
        moreState.value = false
        guardedCallback(onTogether)
    }

    /** The alert policy's failures never reach the engine's loop (protocol review, Lows). */
    @Suppress("TooGenericExceptionCaught")
    private fun guardedCallback(callback: () -> Unit) {
        try {
            callback()
        } catch (_: RuntimeException) {
            // An alert not sent is the only consequence: the message itself is stored and waits for the session.
        }
    }

    // ---- Sending ---------------------------------------------------------------------------------------------------

    /** Sends the outbox, then edits, deletions and reactions, then the read marker. Stops at the first refusal. */
    private suspend fun flush() {
        val current = state?.takeIf { it.ready && !it.halted } ?: return
        current.flushRetry?.cancel()
        val outcome = flushOutbox(current).andThen { flushChanges(current) }.andThen { flushRead(current) }
            .andThen { flushTimer(current) }
        if (outcome != Tx.Busy) {
            current.busyRounds = 0
            return
        }
        if (state !== current) return
        // A full channel backs off (100 ms doubling to 5 s) instead of re-sealing the head message every few seconds.
        val wait = minOf(BUSY_RETRY * (1 shl current.busyRounds.coerceAtMost(MAX_BUSY_DOUBLINGS)), MAX_BUSY_WAIT)
        current.busyRounds++
        current.flushRetry = scope.launch {
            delay(wait)
            inputs.send(Input.Flush)
        }
    }

    private suspend inline fun Tx.andThen(next: () -> Tx): Tx = if (this == Tx.Sent) next() else this

    private suspend fun flushOutbox(current: LinkState): Tx {
        while (true) {
            val page = store.transaction { tx ->
                tx.undelivered(current.sentUpTo, PAGE).map { row ->
                    val attachment = row.attachmentId?.let(tx.transfers::find)
                    row to attachment?.let { outgoingAttachment(tx, it) }
                }
            }
            val rows = (page as? Outcome.Success)?.value ?: return Tx.Closed
            if (rows.isEmpty()) return Tx.Sent
            for ((row, attachment) in rows) {
                flushRow(current, row, attachment)?.let { return it }
                // Always past each row, sent or skipped, so no row can hold the outbox (protocol review H2).
                current.sentUpTo = row.id
            }
        }
    }

    /** One outbox row: sent, skipped or failed (null, go on), or the channel's Busy or Closed (stop here). */
    private suspend fun flushRow(current: LinkState, row: MessageEntity, attachment: Outgoing?): Tx? {
        if (!allowed(current, row.kind)) {
            // A partner that has not announced attachments: the offer waits, it does not fail.
            if (current.heldOffersFrom == null) current.heldOffersFrom = current.sentUpTo
            return null
        }
        if (attachment?.row?.transferState == TransferState.Complete) {
            // The partner's Done proves it stored the offer, even when its Delivered was lost (protocol review M6A
            // H1): delivered, never sent again and never failed.
            store.transaction { it.markDelivered(listOf(row.id), clock.nowEpochMillis(), current.since) }
            return null
        }
        val message = outgoing(row, attachment, current.since)
        when (val result = message?.let { transmit(current, it) } ?: Tx.Unsendable) {
            Tx.Sent -> store.transaction { it.markSent(row.id, clock.nowEpochMillis()) }
            Tx.Unsendable -> store.transaction { tx ->
                tx.markFailed(row.id, UNSENDABLE.stableId)
                // The offer never goes, so its transfer key must not stay behind (protocol review M6A M3).
                row.attachmentId?.let { tx.transfers.fail(it, UNSENDABLE.stableId, dropThumbnail = false) }
            }
            Tx.Busy, Tx.Closed -> return result
        }
        return null
    }

    /** An own attachment row with what its offer needs from the sticker library (stickers only). */
    private class Outgoing(val row: AttachmentEntity, val sticker: StickerEntity?, val tags: List<String>)

    private fun outgoingAttachment(tx: ChatTx, row: AttachmentEntity): Outgoing {
        if (row.kind != MessageKind.Sticker) return Outgoing(row, null, emptyList())
        return Outgoing(row, tx.stickers.find(row.contentHash), tx.stickers.tags(row.contentHash))
    }

    /** Null for a row that must not or cannot go to this partner. */
    private fun outgoing(row: MessageEntity, attachment: Outgoing?, since: Long): ChatMessage? {
        if (row.createdAt < since) return null
        val id = MessageId.parse(row.id) ?: return null
        if (row.kind == MessageKind.Sticker) return attachment?.let { stickerOffer(row, id, it) }
        if (row.kind == MessageKind.System) {
            val kind = captureKindOf(row.body) ?: return null
            return ChatMessage.CaptureNotice(id, row.sentAt ?: row.createdAt, kind)
        }
        if (row.kind != MessageKind.Text) return attachment?.let { offer(row, id, it.row) }
        val body = row.body ?: return null
        return ChatMessage.Text(
            id = id,
            sentAtMillis = row.sentAt ?: row.createdAt,
            captureProtected = row.captureProtected,
            replyTo = row.replyTo?.let(MessageId::parse),
            disappearAfterSeconds = row.disappearAfterSeconds ?: 0,
            body = body,
        )
    }

    /** The sticker message for an own sticker still to send; null once its key or its sticker is gone. */
    private fun stickerOffer(row: MessageEntity, id: MessageId, outgoing: Outgoing): ChatMessage.Sticker? {
        val key = outgoing.row.transferKey ?: return null
        val sticker = outgoing.sticker ?: return null
        return ChatMessage.Sticker(
            id = id,
            sentAtMillis = row.sentAt ?: row.createdAt,
            captureProtected = row.captureProtected || sticker.sensitive,
            sensitive = sticker.sensitive,
            replyTo = row.replyTo?.let(MessageId::parse),
            disappearAfterSeconds = row.disappearAfterSeconds ?: 0,
            animated = sticker.animated,
            size = sticker.byteSize,
            contentHash = sticker.hash,
            transferKey = key,
            width = sticker.width,
            height = sticker.height,
            frames = sticker.frames,
            durationMillis = sticker.durationMs,
            tags = outgoing.tags,
        )
    }

    /** The offer for an own attachment still to send; null once its transfer key is gone (cancelled, failed). */
    private fun offer(row: MessageEntity, id: MessageId, attachment: AttachmentEntity): ChatMessage.Attachment? {
        val key = attachment.transferKey ?: return null
        return ChatMessage.Attachment(
            id = id,
            sentAtMillis = row.sentAt ?: row.createdAt,
            captureProtected = row.captureProtected || row.viewOnce,
            viewOnce = row.viewOnce,
            replyTo = row.replyTo?.let(MessageId::parse),
            disappearAfterSeconds = row.disappearAfterSeconds ?: 0,
            kind = attachment.kind.toAttachmentKind() ?: return null,
            size = attachment.byteSize,
            mediaType = attachment.mimeType,
            contentHash = attachment.contentHash,
            transferKey = key,
            width = attachment.width ?: 0,
            height = attachment.height ?: 0,
            durationMillis = attachment.durationMs ?: 0,
            thumbnail = if (row.viewOnce) ByteArray(0) else attachment.thumbnail ?: ByteArray(0),
            caption = row.body.orEmpty(),
            name = attachment.displayName.orEmpty(),
        )
    }

    /**
     * Own edits, deletions and reaction changes after the last one handed over, oldest first. Changes to messages of
     * an earlier pairing are passed over; a change that cannot be encoded moves the marker past it (security L2).
     */
    private suspend fun flushChanges(current: LinkState): Tx {
        while (true) {
            val page = store.transaction { tx ->
                val since = tx.setting(ChatSettingKeys.CHANGES_SENT_AT)?.toLongOrNull() ?: Long.MIN_VALUE
                val changes = tx.changedSince(since, PAGE)
                val reactions = tx.myReactionsSince(since, PAGE)
                val views = tx.consumedSince(since, PAGE)
                // A full page may stop before another list's newest change: send only up to the earliest cut-off.
                val cutoff = minOf(
                    changes.takeIf { it.size == PAGE }?.last()?.editedAt ?: Long.MAX_VALUE,
                    reactions.takeIf { it.size == PAGE }?.last()?.time ?: Long.MAX_VALUE,
                    views.takeIf { it.size == PAGE }?.last()?.editedAt ?: Long.MAX_VALUE,
                )
                val ops = (changes.mapNotNull(::change) + reactions.mapNotNull(::reaction) + views.mapNotNull(::view))
                    .filter { it.at <= cutoff }
                    .sortedBy { it.at }
                ops.map { op -> op.copy(current = ofThisPairing(tx, op.target, current.since)) }
            }
            val ops = (page as? Outcome.Success)?.value ?: return Tx.Closed
            if (ops.isEmpty()) return Tx.Sent
            for (op in ops) {
                val gated = op.message is ChatMessage.ViewOnceOpened
                val announced = attachmentsAnnounced(current)
                if (gated && announced == null) {
                    // Features not here yet: the rest waits behind this notice, in order, until they are.
                    current.heldNotices = true
                    return Tx.Sent
                }
                val result = if (op.current && (!gated || announced == true)) {
                    transmit(current, op.message)
                } else {
                    Tx.Unsendable
                }
                if (result == Tx.Busy || result == Tx.Closed) return result
                store.transaction { it.putSetting(ChatSettingKeys.CHANGES_SENT_AT, op.at.toString()) }
            }
        }
    }

    private data class Change(
        val at: Long,
        val target: MessageId,
        val message: ChatMessage,
        val current: Boolean = true,
    )

    private fun change(row: MessageEntity): Change? {
        val target = MessageId.parse(row.id) ?: return null
        val at = row.editedAt ?: return null
        if (row.deleted) return Change(at, target, ChatMessage.Delete(target, at))
        return Change(at, target, ChatMessage.Edit(target, at, row.body ?: return null))
    }

    private fun view(row: MessageEntity): Change? {
        val target = MessageId.parse(row.id) ?: return null
        val at = row.editedAt ?: return null
        return Change(at, target, ChatMessage.ViewOnceOpened(target, at))
    }

    private fun reaction(row: ReactionEntity): Change? {
        val target = MessageId.parse(row.messageId) ?: return null
        return Change(row.time, target, ChatMessage.Reaction(target, row.time, row.emoji))
    }

    /** The read marker, only while read receipts are shared (rule 11) and only for this pairing's messages. */
    private suspend fun flushRead(current: LinkState): Tx {
        if (!shareTypingAndRead()) return Tx.Sent
        val markers = store.transaction { tx ->
            val marker = tx.setting(ChatSettingKeys.READ_MARKER)
            val sent = tx.setting(ChatSettingKeys.READ_MARKER_SENT).orEmpty()
            val gap = tx.setting(ChatSettingKeys.READ_GAP).orEmpty()
            marker?.takeIf { it > sent && (tx.find(it)?.createdAt ?: Long.MIN_VALUE) >= current.since }
                ?.takeIf { gap.isEmpty() || it < gap }
        }
        val id = ((markers as? Outcome.Success) ?: return Tx.Closed).value?.let(MessageId::parse) ?: return Tx.Sent
        val result = transmit(current, ChatMessage.Receipt(ReceiptKind.Read, listOf(id)))
        if (result == Tx.Sent) store.transaction { it.putSetting(ChatSettingKeys.READ_MARKER_SENT, id.text) }
        return if (result == Tx.Unsendable) Tx.Sent else result
    }

    /** The disappearing timer, when this phone changed it after the last one handed over or received. */
    private suspend fun flushTimer(current: LinkState): Tx {
        if (!attachmentsAllowed(current)) {
            // Kept, not marked sent: it goes once a partner with the timer (M6) is connected.
            current.heldNotices = true
            return Tx.Sent
        }
        val pending = store.transaction { tx ->
            val at = tx.setting(ChatSettingKeys.DISAPPEAR_AT)?.toLongOrNull() ?: return@transaction null
            val sent = tx.setting(ChatSettingKeys.DISAPPEAR_SENT_AT)?.toLongOrNull() ?: Long.MIN_VALUE
            if (at <= sent) return@transaction null
            ChatMessage.DisappearTimer(timer(tx), at)
        }
        val message = ((pending as? Outcome.Success) ?: return Tx.Closed).value ?: return Tx.Sent
        val result = transmit(current, message)
        if (result == Tx.Sent || result == Tx.Unsendable) {
            store.transaction { it.putSetting(ChatSettingKeys.DISAPPEAR_SENT_AT, message.atMillis.toString()) }
        }
        return if (result == Tx.Unsendable) Tx.Sent else result
    }

    /**
     * Pads, encrypts (the ratchet advances inside a transaction) and sends one message in as many fragments as it
     * needs. Before the first fragment leaves, Busy is retried for up to [BUSY_PATIENCE] and then reported; once it
     * has left, the rest is sent whatever the wait (until the session closes), because a partial envelope followed by
     * another would be refused by the partner as a splice and end the session (PROTOCOL.md section 6.1).
     */
    private suspend fun transmit(current: LinkState, message: ChatMessage): Tx {
        val padded = (ChatCodec.encode(message) as? Outcome.Success)?.value ?: return Tx.Unsendable
        val sealed = store.transaction { ratchet(it).encrypt(padded) }
        if (message is ChatMessage.Buddy) padded.fill(0) // May hold a transfer key or a return token (ADR-104 L6).
        val envelope = ((sealed as? Outcome.Success)?.value as? Outcome.Success)?.value ?: return Tx.Closed
        ChatFrames.fragments(envelope.encode()).forEachIndexed { index, fragment ->
            val result = send(current, ChatFrames.encode(fragment), patient = index > 0)
            if (result == ChatSend.Sent) return@forEachIndexed
            // Part of an envelope left: anything more in this session would be read as a splice, so chat ends here
            // (plainly: a quiet session is replaced, a call goes on) and the rest goes in the next session.
            if (index > 0) abort(current.link.epoch, ErrorCode.PEER_CONNECTION_FAILED, security = false)
            return if (result == ChatSend.Busy) Tx.Busy else Tx.Closed
        }
        return Tx.Sent
    }

    private suspend fun send(current: LinkState, frame: ByteArray, patient: Boolean): ChatSend {
        var attempts = 0
        while (true) {
            val result = transport.sendChat(current.link.epoch, frame)
            if (result != ChatSend.Busy) return result
            if (!patient && ++attempts >= BUSY_ATTEMPTS) return ChatSend.Busy
            delay(BUSY_RETRY)
        }
    }

    private fun ratchet(tx: ChatTx) = ChatRatchet(tx.records, random, clock)

    /**
     * Zeroes the copy a port message made of a buddy payload once it is encrypted or refused: it may hold a transfer
     * key or a return token (ADR-104 L6). Other port payloads hold no secret of their own. O(n) in its size.
     */
    private fun forget(message: ChatMessage) {
        if (message is ChatMessage.Buddy) message.payload.fill(0)
    }

    private fun String.toId(): MessageId = checkNotNull(MessageId.parse(this)) { "Invariant: stored ids parse" }

    companion object {
        const val INPUT_CAPACITY = 256
        const val PAGE = 64
        const val MAX_BUNDLES = 4
        const val MAX_EARLY = 32

        /** The first protocol minor that carries chat (ADR-065). */
        const val CHAT_MINOR = 1

        /** Authentication failures in a row before a new ratchet session is asked for. */
        const val AUTH_FAILURES_BEFORE_RESTART = 3

        /** Authentication failures in one Nook session that end it. */
        const val MAX_AUTH_FAILURES = 8
        val TYPING_TIMEOUT = 6.seconds
        val TYPING_REFRESH = 3.seconds

        /** How long the first fragment of a message waits for room in the channel. */
        val BUSY_PATIENCE = 5.seconds
        private val BUSY_RETRY = 100.milliseconds
        private val BUSY_ATTEMPTS = (BUSY_PATIENCE / BUSY_RETRY).toInt()
        private const val MAX_BUSY_DOUBLINGS = 6
        private val MAX_BUSY_WAIT = 5.seconds
        private val LINK_RETRY = 2.seconds
        private val SHARED_SEND_TIMEOUT = 30.seconds
        private const val ID_RANDOM_BYTES = 10
        private const val MAX_CLOCK_AHEAD_MILLIS = 60_000L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val TRANSFER_KEY_BYTES = 32
        private const val ATTACHMENT_ID_BYTES = 16
        private const val STICKER_TYPE = "image/webp"
        private const val MAX_SWEEP_PAGES = 16
        private const val ON = "1"
        private val MAX_SWEEP_WAIT = 1.hours

        /** Partner capture notices of one kind closer than this to the last line shown add no line (ADR-101). */
        val CAPTURE_COALESCE = 1.minutes

        /** Names this phone gives its own attachments (the media pipeline's); received ones use the message id. */
        private val OWN_ATTACHMENT_ID = Regex("[0-9a-f]{32}")
        private val UNSENDABLE = ErrorCode.PROTOCOL_INVALID_FIELD
        private val OVERFLOW = ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
        private val AUTH_FAILED = ErrorCode.CRYPTO_AUTHENTICATION_FAILED
        private val TAG = LogTag.of("Chat")
        private val FAULT = LogEvent.of("chat.fault")
        private val DROPPED = LogEvent.of("chat.dropped")
        private val EARLY_CORRECTED = LogEvent.of("chat.early_corrected")

        /** The partner's deleted ids remembered against a late early copy (ADR-086). */
        private const val MAX_WITHDRAWN = 128
        private const val WITHDRAWN_SEPARATOR = ','
        private val ABORTED = LogEvent.of("chat.aborted")
        private val START_FAILED = LogEvent.of("chat.start_failed")
    }
}

/** What the person asked chat to do. */
sealed interface ChatCommand {
    class Send(val body: String, val replyTo: String?, val captureProtected: Boolean) : ChatCommand {
        override fun toString(): String = "Send(redacted)"
    }

    class Edit(val id: String, val body: String) : ChatCommand {
        override fun toString(): String = "Edit(redacted)"
    }

    class Delete(val id: String) : ChatCommand

    class React(val id: String, val emoji: String) : ChatCommand {
        override fun toString(): String = "React(redacted)"
    }

    class Typing(val active: Boolean) : ChatCommand

    data object StopTyping : ChatCommand

    data object MarkRead : ChatCommand

    /** Short messages kept by the Companion Link (ADR-086), stored as the partner's. */
    class Early(val texts: List<EarlyText>) : ChatCommand {
        override fun toString(): String = "Early(${texts.size})"
    }

    class SendAttachment(val draft: AttachmentDraft) : ChatCommand {
        override fun toString(): String = "SendAttachment(redacted)"
    }

    class SendSticker(hash: ByteArray, val replyTo: String?, val captureProtected: Boolean) : ChatCommand {
        val hash: ByteArray = hash.copyOf()

        override fun toString(): String = "SendSticker(redacted)"
    }

    class ConsumeViewOnce(val id: String) : ChatCommand

    class ShredViewOnce(val id: String) : ChatCommand

    class SetDisappearTimer(val seconds: Int) : ChatCommand

    /** This phone noticed a screenshot or screen recording (ADR-101). */
    class NoteCapture(val kind: CaptureKind) : ChatCommand

    /** This person pinned a message (ADR-108): a local line. */
    data object NotePinned : ChatCommand

    /** Call notes whose call ended (ADR-114): a local line for each, tied to its note. */
    data object LineCallNotes : ChatCommand

    /** The partner's pins present now (ADR-108): local lines for new ones. */
    class AnnouncePins(ids: List<String>) : ChatCommand {
        val ids: List<String> = ids.toList()
    }
}

/** The chat line code (SystemLines) for a capture of [this] kind (ADR-101). */
internal fun CaptureKind.lineCode(): String = when (this) {
    CaptureKind.Screenshot -> SystemLines.CAPTURE_SCREENSHOT
    CaptureKind.Recording -> SystemLines.CAPTURE_RECORDING
}

/** The capture kind a chat line code names, or null for any other line (ADR-101). */
internal fun captureKindOf(code: String?): CaptureKind? = CaptureKind.entries.firstOrNull { it.lineCode() == code }

/**
 * An item the media pipeline wrote into the vault under [attachmentId] (32 lower-case hex digits), metadata already
 * stripped (FR-MEDIA-2), ready to offer. [thumbnail] is the tiny blurred preview (at most 4 KiB; none for view-once).
 */
@Suppress("LongParameterList") // One field per offer field (PROTOCOL.md section 6.2).
class AttachmentDraft(
    val attachmentId: String,
    val kind: AttachmentKind,
    val file: StoredAttachment,
    val mediaType: String,
    val width: Int,
    val height: Int,
    val durationMillis: Long,
    thumbnail: ByteArray,
    val caption: String,
    val name: String,
    val captureProtected: Boolean,
    val viewOnce: Boolean,
    val replyTo: String?,
) {
    val thumbnail: ByteArray = thumbnail.copyOf()

    /** View-once is always protected from screenshots (FR-MEDIA-19). */
    val protected: Boolean get() = captureProtected || viewOnce

    internal fun offer(id: MessageId, sentAt: Long, replyTo: MessageId?, key: ByteArray) = ChatMessage.Attachment(
        id = id,
        sentAtMillis = sentAt,
        captureProtected = protected,
        viewOnce = viewOnce,
        replyTo = replyTo,
        disappearAfterSeconds = 0,
        kind = kind,
        size = file.byteSize,
        mediaType = mediaType,
        contentHash = file.contentHash,
        transferKey = key,
        width = width,
        height = height,
        durationMillis = durationMillis,
        thumbnail = if (viewOnce) ByteArray(0) else thumbnail,
        caption = caption,
        name = name,
    )

    internal fun row(id: MessageId, transferKey: ByteArray) = AttachmentEntity(
        id = attachmentId,
        messageId = id.text,
        kind = kind.toMessageKind(),
        vaultFileName = file.fileName,
        displayName = name.ifEmpty { null },
        byteSize = file.byteSize,
        mimeType = mediaType,
        contentHash = file.contentHash,
        wrappedFileKey = file.wrappedFileKey,
        thumbnail = thumbnail.takeIf { it.isNotEmpty() && !viewOnce },
        width = width.takeIf { it > 0 },
        height = height.takeIf { it > 0 },
        durationMs = durationMillis.takeIf { it > 0 },
        transferState = TransferState.Pending,
        bytesTransferred = 0,
        source = AttachmentSource.Sent,
        savedToVault = true,
        exported = false,
        createdAt = id.timeMillis,
        transferKey = transferKey,
        accepted = true,
    )

    override fun toString(): String = "AttachmentDraft($kind, size=${file.byteSize})"
}

internal fun AttachmentKind.toMessageKind(): MessageKind = when (this) {
    AttachmentKind.Photo -> MessageKind.Photo
    AttachmentKind.Video -> MessageKind.Video
    AttachmentKind.VoiceNote -> MessageKind.VoiceNote
    AttachmentKind.File -> MessageKind.File
}

internal fun MessageKind.toAttachmentKind(): AttachmentKind? = when (this) {
    MessageKind.Photo -> AttachmentKind.Photo
    MessageKind.Video -> AttachmentKind.Video
    MessageKind.VoiceNote -> AttachmentKind.VoiceNote
    MessageKind.File -> AttachmentKind.File
    MessageKind.Text, MessageKind.System, MessageKind.Sticker -> null
}

/** Character types never kept in a received file name: they can hide or reorder what the name shows (L7). */
private val HIDDEN_TYPES = setOf(
    Character.FORMAT.toInt(),
    Character.CONTROL.toInt(),
    Character.LINE_SEPARATOR.toInt(),
    Character.PARAGRAPH_SEPARATOR.toInt(),
)

/**
 * A received name as shown and exported: format (bidi overrides, tag characters), control and line-breaking code
 * points removed. Works on code points, so supplementary ones such as tag characters are caught too (protocol
 * re-review L6). O(n) in the name, bounded by the codec.
 */
internal fun shownName(name: String): String? {
    val kept = StringBuilder(name.length)
    var at = 0
    while (at < name.length) {
        val point = name.codePointAt(at)
        if (Character.getType(point) !in HIDDEN_TYPES) kept.appendCodePoint(point)
        at += Character.charCount(point)
    }
    return kept.toString().ifEmpty { null }
}
