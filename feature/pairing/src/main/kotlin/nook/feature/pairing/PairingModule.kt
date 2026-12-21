package nook.feature.pairing

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import nook.core.common.log.NookLogger
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.signaling.BrokerFanout
import nook.core.storage.StorageSession
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.partner.PartnerTrust
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object PairingModule {
    /**
     * The one pairing coordinator, bound to the storage lock for the life of the process: it runs only while storage
     * is unlocked (ADR-043 item 11). Its pairing state is wrapped by the Keystore "identity" key (ADR-045 item 5).
     */
    @Provides
    @Singleton
    // Every argument is a distinct collaborator of the coordinator.
    @Suppress("LongParameterList")
    fun pairingCoordinator(
        session: StorageSession,
        records: PartnerRecords,
        identities: IdentityStore,
        fanout: BrokerFanout,
        trust: PartnerTrust,
        clock: NookClock,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): PairingCoordinator {
        val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
        return PairingCoordinator(
            records = records,
            identities = identities,
            wrapper = session.identityWrapper,
            fanout = fanout,
            trust = trust,
            clock = clock,
            random = random,
            scope = scope,
            logger = logger,
        ).also { it.bind(session.isUnlocked) }
    }
}
