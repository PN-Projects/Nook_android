package nook.feature.chat

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.Delivery
import nook.core.common.platform.DeliveryProbe
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.designsystem.secure.CaptureWatch
import nook.core.history.HistorySyncPort
import nook.core.history.RestoreMediaGrant
import nook.core.history.RestoreSyncPort
import nook.core.history.buddy.BuddySyncPort
import nook.core.history.buddy.BuddyTransfers
import nook.core.protocol.chat.MessageId
import nook.core.rtc.ChatTransport
import nook.core.rtc.TransferTransport
import nook.core.shared.SharedEngine
import nook.core.shared.SharedSyncPort
import nook.core.shared.SharedType
import nook.core.shared.TogetherSyncPort
import nook.core.signaling.mailbox.EarlyInbox
import nook.core.signaling.mailbox.Mailbox
import nook.core.signaling.mailbox.PartnerAlerts
import nook.core.signaling.mailbox.WaitingNotice
import nook.core.stickers.StickerLibrary
import nook.core.storage.StorageSession
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.VerificationState
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import nook.feature.chat.callnote.CallNoteReader
import nook.feature.chat.callnote.RoomCallNoteReader
import nook.feature.chat.pins.ChatMarkHooks
import nook.feature.chat.pins.MarkStore
import nook.feature.chat.pins.PinCollections
import nook.feature.chat.pins.PinStore
import nook.feature.chat.pins.RoomMarkStore
import nook.feature.chat.pins.StarStore
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object ChatModule {
    @Provides
    @Singleton
    fun chatStore(session: StorageSession, dispatchers: DispatcherProvider): ChatStore =
        RoomChatStore(session, dispatchers)

    @Provides
    @Singleton
    fun chatHistory(session: StorageSession): ChatHistory = ChatHistory(session)

    /** Chat pins (ADR-108): shared collection type 0x0203, joined to the engine's registry like every feature's. */
    @Provides
    @IntoSet
    fun pinType(): SharedType = PinCollections.pinType

    @Provides
    @Singleton
    fun markStore(session: StorageSession, dispatchers: DispatcherProvider): MarkStore =
        RoomMarkStore(session, dispatchers)

    @Provides
    @Singleton
    fun pinStore(engine: SharedEngine, marks: MarkStore, clock: NookClock): PinStore =
        PinStore(engine, marks, clock::nowEpochMillis)

    /** Call notes (ADR-114): read and deleted from the chat's "Call note" line; this phone only. */
    @Provides
    @Singleton
    fun callNoteReader(session: StorageSession, dispatchers: DispatcherProvider): CallNoteReader =
        RoomCallNoteReader(session, dispatchers)

    /** Starred messages (ADR-108): this phone only. */
    @Provides
    @Singleton
    fun starStore(marks: MarkStore, clock: NookClock): StarStore = StarStore(marks, clock::nowEpochMillis)

    @Provides
    @Singleton
    fun chatMarkHooks(pins: PinStore, marks: MarkStore, stars: StarStore): ChatMarkHooks =
        ChatMarkHooks(pins, marks, stars)

    @Provides
    @Singleton
    fun attachmentFiles(session: StorageSession, dispatchers: DispatcherProvider): AttachmentFiles =
        VaultAttachmentFiles(session, dispatchers)

    /** The one transfer engine (ADR-068): it follows the same session's transfer channel. */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // Every argument is a distinct collaborator of the engine.
    fun transferEngine(
        transport: TransferTransport,
        store: ChatStore,
        files: AttachmentFiles,
        records: PartnerRecords,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
        clock: NookClock,
        restoreGrant: RestoreMediaGrant,
        buddy: BuddyTransfers,
    ): TransferEngine = TransferEngine(
        transport = transport,
        store = store,
        files = files,
        pairing = { verifiedPairing(records) },
        scope = engineScope(dispatchers, logger),
        logger = logger,
        now = clock::nowEpochMillis,
        restoreGrant = restoreGrant,
        buddy = buddy,
    ).also { it.start() }

    /**
     * ADR-084: what is on its way while the phones are linked: own messages the partner has not stored, own files it
     * has not finished fetching, and accepted files still arriving. One indexed COUNT, O(log n + k) for k
     * undelivered, plus the transfer engine's in-memory state. Progress is what moves: the chunks of the files in
     * flight and the outbox's size, so a hold whose delivery stands still ends (DeliveryHold.STALL_MILLIS). A locked
     * store or no link answers nothing owed. A restore stream served or fetched counts as moving like any file.
     */
    @Provides
    fun deliveryProbe(transport: ChatTransport, store: ChatStore, transfers: TransferEngine): DeliveryProbe {
        val finishTicks = AtomicLong()
        return DeliveryProbe {
            if (transport.link.value == null) return@DeliveryProbe NOTHING_OWED
            // A count only: no message body is read behind the lock screen (security review L2).
            val messages = (store.transaction { tx -> tx.undeliveredCount() } as? Outcome.Success)?.value
                ?: return@DeliveryProbe NOTHING_OWED
            // Only what moves now is owed (review H1): an own file the partner is fetching in this session, a file
            // arriving, or one being completed into the vault. An offer the partner has not asked for, or an item
            // paused, skipped or resting, is not, so leaving Nook with only those changes nothing.
            val finishing = transfers.finishing
            val moving = transfers.outgoing.value != null || transfers.incoming.value != null || finishing
            // Progress: every chunk sealed, received or acknowledged, every message stored by the partner, and each
            // probe while a file is being completed (local work no partner can stretch).
            val ticks = if (finishing) finishTicks.incrementAndGet() else finishTicks.get()
            val progress = (transfers.activity * PROGRESS_PRIME + messages) * PROGRESS_PRIME + ticks
            Delivery(owed = messages > 0 || moving, progress = progress)
        }
    }

    @Provides
    @Singleton
    fun chatNotifier(@ApplicationContext context: Context, store: ChatStore): ChatNotifier =
        ChatNotifier(context, store)

    /** The Companion Link's "something waits" alert shows the chat's own neutral notification (ADR-083). */
    @Provides
    @Singleton
    fun waitingNotice(notifier: ChatNotifier): WaitingNotice = WaitingNotice(notifier::onWaiting)

    /** The one chat engine for the life of the process; it follows the room connection's chat pipe. */
    @Provides
    @Singleton
    // Every argument is a distinct collaborator of the engine.
    @Suppress("LongParameterList")
    fun chatEngine(
        transport: ChatTransport,
        store: ChatStore,
        records: PartnerRecords,
        session: StorageSession,
        notifier: ChatNotifier,
        mailbox: Mailbox,
        early: EarlyInbox,
        random: SecureRandomSource,
        clock: NookClock,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
        sharing: SharingSettings,
        shared: SharedSyncPort,
        history: HistorySyncPort,
        restore: RestoreSyncPort,
        together: TogetherSyncPort,
        buddy: BuddySyncPort,
        files: AttachmentFiles,
        transfers: TransferEngine,
        stickers: StickerLibrary,
        markHooks: ChatMarkHooks,
    ): ChatEngine {
        val scope = engineScope(dispatchers, logger)
        scope.launch { session.isUnlocked.filter { it }.collect { notifier.load() } }
        // A new unlock may hold offers that waited while locked.
        scope.launch { session.isUnlocked.filter { it }.collect { transfers.wake() } }
        val alerts = PartnerAlerts(
            mailbox::send,
            clock,
            scope,
            textsAllowed = { earlyTextsShared(sharing) },
            alertsAllowed = { sharing.shared(SharedItem.WriteAlerts).value },
        )
        // Turning either switch off (or locking, which reads both as off) takes back every text not yet sent.
        scope.launch {
            combine(sharing.shared(SharedItem.WriteAlerts), sharing.shared(SharedItem.EarlyTexts)) { a, b -> a && b }
                .collect { allowed -> if (!allowed) alerts.withdrawAll() }
        }
        // Whether the partner listens for alerts is kept in the encrypted database: read after each unlock, written
        // whenever a session tells (ADR-083, security review M3).
        // A lock forgets it in memory, so a partner removed and replaced meanwhile is read afresh (review L1).
        scope.launch {
            // Latest only: a quick lock and unlock during the read still forgets first (round 3, L9).
            session.isUnlocked.collectLatest { unlocked ->
                if (!unlocked) return@collectLatest alerts.forget()
                val stored = store.transaction { tx -> tx.setting(ChatSettingKeys.PARTNER_ALERTS) }
                if (stored is Outcome.Success) {
                    val texts = stored.value == TEXTS
                    alerts.remembered(stored.value == ON || texts, texts)
                }
            }
        }
        val partnerAlerts = partnerAlertsWriter(alerts, store, scope)
        return ChatEngine(
            transport = transport,
            store = store,
            pairing = { verifiedPairing(records) },
            random = random,
            clock = clock,
            scope = scope,
            shareTypingAndRead = { sharing.shared(SharedItem.TypingAndRead).value },
            onIncoming = notifier::onIncoming,
            logger = logger,
            shared = shared,
            history = history,
            restore = restore,
            together = together,
            files = files,
            onAttachments = transfers::wake,
            beforeShred = transfers::release,
            releaseStickers = { hashes -> stickers.collect(hashes) },
            // Only while this person shares it (rule 11, security review round 3 M-B).
            // The text itself only while this person also shares texts (ADR-086, security review H2).
            onQueuedApart = { text ->
                if (sharing.shared(SharedItem.WriteAlerts).value) {
                    alerts.queued(text?.takeIf { earlyTextsShared(sharing) })
                }
            },
            onTogether = alerts::together,
            onPartnerAlerts = partnerAlerts,
            // An edited or deleted message is no longer sent early (protocol review M3).
            onOwnChanged = { id -> MessageId.parse(id)?.let { alerts.withdraw(it.bytes) } },
            // Capture notices only while content shows: never behind the lock screen (integration review L2).
            contentShown = { session.contentShown.value },
            buddy = buddy,
            onGone = markHooks.forgetter(scope), // ADR-108: pins and stars follow their message.
        ).also { engine ->
            engine.start()
            markHooks.keep(scope, engine::announcePins)
            moveEarlyIn(engine, early, records, session, scope)
            // ADR-101: screenshots and recordings Android reports become a rate-limited note for the partner.
            // Dropped while content is hidden: a lock or panic closing protected views queues nothing (review L2).
            scope.launch {
                CaptureNotices(clock, shown = { session.contentShown.value }) { kind -> engine.noteCapture(kind) }
                    .follow(CaptureWatch.events)
            }
        }
    }

    /**
     * What the partner says about alerts: applied to [alerts] at once and stored in the encrypted database. One
     * writer, newest value only: two quick sessions never store their answers out of order (review L2). Conflated
     * rather than a StateFlow, so an equal answer after a re-pairing cleared the setting is still written.
     */
    private fun partnerAlertsWriter(
        alerts: PartnerAlerts,
        store: ChatStore,
        scope: CoroutineScope,
    ): (Boolean, Boolean) -> Unit {
        val told = Channel<String>(Channel.CONFLATED)
        scope.launch {
            for (value in told) {
                store.transaction { tx -> tx.putSetting(ChatSettingKeys.PARTNER_ALERTS, value) }
            }
        }
        return { on, texts ->
            alerts.listening(on, texts)
            told.trySend(
                when {
                    !on -> OFF
                    texts -> TEXTS
                    else -> ON
                },
            )
        }
    }

    private fun earlyTextsShared(sharing: SharingSettings): Boolean =
        sharing.shared(SharedItem.WriteAlerts).value && sharing.shared(SharedItem.EarlyTexts).value

    /**
     * ADR-086: short messages the Companion Link kept move into the chat after each unlock and whenever one more is
     * kept while unlocked; each moved message is then forgotten, and the record shredded once empty. A failure leaves
     * them for the next try (a few, with back-off); the chat ratchet delivers them anyway. Unlocked, it also makes the
     * keys for the next spell apart, bound to this pairing (protocol review M6, security review M3).
     */
    private fun moveEarlyIn(
        engine: ChatEngine,
        early: EarlyInbox,
        records: PartnerRecords,
        session: StorageSession,
        scope: CoroutineScope,
    ) {
        scope.launch {
            combine(session.isUnlocked, early.changed, early.enabled) { unlocked, _, on -> unlocked && on }
                .filter { it }
                .collectLatest {
                    val pairing = verifiedPairing(records) ?: return@collectLatest
                    val binding = EarlyInbox.bindingOf(pairing.digest, pairing.pairedAtMillis)
                    for (attempt in 0 until EARLY_TRIES) {
                        if (moveEarlyOnce(engine, early, binding)) break
                        if (attempt < EARLY_TRIES - 1) delay(EARLY_BACKOFF_MILLIS shl attempt)
                    }
                }
        }
    }

    /** One try: true when done (moved, nothing kept, or shredded), false to try again later. */
    private suspend fun moveEarlyOnce(engine: ChatEngine, early: EarlyInbox, binding: ByteArray): Boolean {
        if (early.prepare(binding) is Outcome.Failure) return false
        val kept = when (val taken = early.take(binding)) {
            is Outcome.Failure -> return false
            is Outcome.Success -> taken.value
        }
        if (kept.isEmpty()) return true
        return when (val moved = engine.receiveEarly(kept)) {
            // A record that cannot be trimmed is shredded and made again: the chat already holds what it kept, and the
            // next spell apart is kept too (protocol review round 3, L-F).
            is Outcome.Success -> early.remove(kept) is Outcome.Success ||
                (early.wipe() is Outcome.Success && early.prepare(binding) is Outcome.Success)
            // A partner whose identity changed: nothing it sent early is trusted.
            is Outcome.Failure -> if (moved.error.code == ErrorCode.CRYPTO_IDENTITY_CHANGED) {
                early.wipe()
                true
            } else {
                false
            }
        }
    }

    /** ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down. */
    private fun engineScope(dispatchers: DispatcherProvider, logger: NookLogger) = CoroutineScope(
        SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
    )

    /**
     * Ratchet records belong to one verified pairing (ChatRatchet.bind): a new partner starts clean, and nothing from
     * before this pairing reaches them (security review H1).
     */
    private suspend fun verifiedPairing(records: PartnerRecords): ChatPairing? {
        val partner = (records.partner() as? Outcome.Success)?.value
        return partner?.takeIf { it.verificationState == VerificationState.Verified }?.let {
            ChatPairing(IdentityFingerprint.of(it.signingPublicKey, it.agreementPublicKey).value, it.pairedAt)
        }
    }

    private val TAG = LogTag.of("Chat")

    /** Moving kept texts in: tries, and the first wait (doubling) between them. */
    private const val EARLY_TRIES = 4
    private const val EARLY_BACKOFF_MILLIS = 2_000L

    /** Mixes the probe's counters into one progress value (ADR-084). */
    private const val PROGRESS_PRIME = 1_000_003L
    private val NOTHING_OWED = Delivery(owed = false, progress = 0)
    private val FAULT = LogEvent.of("chat.fault")
    private const val ON = "1"
    private const val OFF = "0"

    /** The partner's link is on and keeps short messages (ADR-086). */
    private const val TEXTS = "2"
}
