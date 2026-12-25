package nook.app.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.history.buddy.BuddyEngine
import nook.core.history.buddy.BuddySyncPort
import nook.core.history.buddy.BuddyTransferSend
import nook.core.history.buddy.BuddyTransfers
import nook.core.history.buddy.RoomBuddyStore
import nook.core.rtc.ChatSend
import nook.core.rtc.TransferTransport
import nook.core.shared.LinkSend
import nook.core.stickers.StickerLibrary
import nook.core.storage.StorageSession
import nook.core.storage.partner.PartnerTrust
import javax.inject.Singleton

/**
 * Buddy backup (M6B, ADR-104): one engine plays owner, keeper and restorer. Its offers ride chat's ratchet (type 16,
 * Caps bit 30) and its blobs the session's transfer channel, which the transfer engine shares with it by id.
 */
@Module
@InstallIn(SingletonComponent::class)
object BuddyModule {
    @Provides
    @Singleton
    @Suppress("LongParameterList") // Every argument is a distinct collaborator of the engine.
    fun buddyEngine(
        @ApplicationContext context: Context,
        session: StorageSession,
        transport: TransferTransport,
        trust: PartnerTrust,
        stickers: StickerLibrary,
        dispatchers: DispatcherProvider,
        random: SecureRandomSource,
        clock: NookClock,
        logger: NookLogger,
    ): BuddyEngine {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down.
        val faults = CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) }
        val scope = CoroutineScope(SupervisorJob() + dispatchers.default + faults)
        // Blobs live in the vault: free space is what the system can allocate there; 0 when unknown (fails closed).
        val store = RoomBuddyStore(session, dispatchers, clock, random) {
            ArchiveModule.allocatable(context, context.noBackupFilesDir)
        }
        val send = BuddyTransferSend { epoch, payload ->
            when (transport.sendTransfer(epoch, payload)) {
                ChatSend.Sent -> LinkSend.Sent
                ChatSend.Busy -> LinkSend.Busy
                ChatSend.Closed -> LinkSend.Closed
            }
        }
        return BuddyEngine(store, send, random, clock, scope, logger).also { engine ->
            engine.start()
            // A new partner, a re-pairing or an unlock: state is read again.
            scope.launch { trust.status.collect { engine.refresh() } }
            scope.launch { session.isUnlocked.filter { it }.collect { engine.refresh() } }
            // Something left the sticker library: a blob still carrying it is shredded at once (CLAUDE.md rule 13).
            scope.launch { stickers.removals.drop(1).collect { engine.contentRemoved() } }
        }
    }

    @Provides
    fun buddySyncPort(engine: BuddyEngine): BuddySyncPort = engine

    @Provides
    fun buddyTransfers(engine: BuddyEngine): BuddyTransfers = engine

    private val TAG = LogTag.of("Buddy")
    private val FAULT = LogEvent.of("buddy.fault")
}
