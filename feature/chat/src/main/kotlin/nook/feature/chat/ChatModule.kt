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
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.rtc.ChatTransport
import nook.core.shared.SharedSyncPort
import nook.core.storage.StorageSession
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
    ): ChatEngine {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down.
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        scope.launch { session.isUnlocked.filter { it }.collect { notifier.load() } }
        return ChatEngine(
            transport = transport,
            store = store,
            pairing = {
                // Ratchet records belong to one verified pairing (ChatRatchet.bind): a new partner starts clean, and
                // nothing from before this pairing reaches them (security review H1).
                val partner = (records.partner() as? Outcome.Success)?.value
                partner?.takeIf { it.verificationState == VerificationState.Verified }?.let {
                    ChatPairing(IdentityFingerprint.of(it.signingPublicKey, it.agreementPublicKey).value, it.pairedAt)
                }
            },
            random = random,
            clock = clock,
            scope = scope,
            shareTypingAndRead = { sharing.shared(SharedItem.TypingAndRead).value },
            onIncoming = notifier::onIncoming,
            logger = logger,
            shared = shared,
        ).also { it.start() }
    }

    private val TAG = LogTag.of("Chat")
    private val FAULT = LogEvent.of("chat.fault")
}
