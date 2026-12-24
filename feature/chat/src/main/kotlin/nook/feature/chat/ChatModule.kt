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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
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
        val alerts = PartnerAlerts(mailbox::send, clock, scope)
        // Whether the partner listens for alerts is kept in the encrypted database: read after each unlock, written
        // whenever a session tells (ADR-083, security review M3).
        // A lock forgets it in memory, so a partner removed and replaced meanwhile is read afresh (review L1).
        scope.launch {
            // Latest only: a quick lock and unlock during the read still forgets first (round 3, L9).
            session.isUnlocked.collectLatest { unlocked ->
                if (!unlocked) return@collectLatest alerts.forget()
                val stored = store.transaction { tx -> tx.setting(ChatSettingKeys.PARTNER_ALERTS) }
                if (stored is Outcome.Success) alerts.remembered(stored.value == ON)
            }
        }
        // One writer, newest value only: two quick sessions never store their answers out of order (review L2).
        // Conflated rather than a StateFlow, so an equal answer after a re-pairing cleared the setting is still
        // written.
        val told = Channel<Boolean>(Channel.CONFLATED)
        scope.launch {
            for (on in told) {
                store.transaction { tx -> tx.putSetting(ChatSettingKeys.PARTNER_ALERTS, if (on) ON else OFF) }
            }
        }
        val partnerAlerts: (Boolean) -> Unit = { on ->
            alerts.listening(on)
            told.trySend(on)
        }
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
            // Only while this person shares it (rule 11, security review round 3 M-B).
            onQueuedApart = { if (sharing.shared(SharedItem.WriteAlerts).value) alerts.queued() },
            onTogether = alerts::together,
            onPartnerAlerts = partnerAlerts,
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
    private val FAULT = LogEvent.of("chat.fault")
    private const val ON = "1"
    private const val OFF = "0"
}
