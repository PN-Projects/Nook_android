package nook.feature.chat

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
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
import nook.core.history.HistorySyncPort
import nook.core.history.RestoreMediaGrant
import nook.core.history.RestoreSyncPort
import nook.core.rtc.ChatTransport
import nook.core.rtc.TransferTransport
import nook.core.shared.SharedSyncPort
import nook.core.stickers.StickerLibrary
import nook.core.storage.StorageSession
import nook.core.storage.db.VerificationState
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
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
    ): TransferEngine = TransferEngine(
        transport = transport,
        store = store,
        files = files,
        pairing = { verifiedPairing(records) },
        scope = engineScope(dispatchers, logger),
        logger = logger,
        now = clock::nowEpochMillis,
        restoreGrant = restoreGrant,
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
        random: SecureRandomSource,
        clock: NookClock,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
        sharing: SharingSettings,
        shared: SharedSyncPort,
        history: HistorySyncPort,
        restore: RestoreSyncPort,
        files: AttachmentFiles,
        transfers: TransferEngine,
        stickers: StickerLibrary,
    ): ChatEngine {
        val scope = engineScope(dispatchers, logger)
        scope.launch { session.isUnlocked.filter { it }.collect { notifier.load() } }
        // A new unlock may hold offers that waited while locked.
        scope.launch { session.isUnlocked.filter { it }.collect { transfers.wake() } }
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
            files = files,
            onAttachments = transfers::wake,
            beforeShred = transfers::release,
            releaseStickers = { hashes -> stickers.collect(hashes) },
        ).also { it.start() }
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

    /** Mixes the probe's counters into one progress value (ADR-084). */
    private const val PROGRESS_PRIME = 1_000_003L
    private val NOTHING_OWED = Delivery(owed = false, progress = 0)
    private val FAULT = LogEvent.of("chat.fault")
}
