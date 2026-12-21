package nook.app.di

import android.content.Context
import android.os.SystemClock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import nook.app.network.AndroidNetworkMonitor
import nook.core.common.egress.EgressPolicy
import nook.core.common.platform.DefaultDispatcherProvider
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.platform.NetworkStatus
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.platform.SystemNookClock
import nook.core.common.result.getOrElse
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.signaling.BrokerFanout
import nook.core.signaling.Brokers
import nook.core.storage.StorageSession
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.partner.PartnerTrust
import nook.core.storage.partner.RoomPartnerRecords
import javax.inject.Inject
import javax.inject.Singleton

/** Android clock: boot-elapsed time keeps counting through deep sleep, which sealed-item tamper checks rely on. */
class AndroidNookClock @Inject constructor() : SystemNookClock() {
    override fun bootElapsedMillis(): Long = SystemClock.elapsedRealtime()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class CoreBindings {
    @Binds
    @Singleton
    abstract fun dispatchers(impl: DefaultDispatcherProvider): DispatcherProvider

    @Binds
    @Singleton
    abstract fun clock(impl: AndroidNookClock): NookClock

    @Binds
    @Singleton
    abstract fun random(impl: JvmSecureRandomSource): SecureRandomSource

    /** Coarse online flag for the UI (ADR-051); the same monitor triggers signaling reconnects. */
    @Binds
    abstract fun networkStatus(impl: AndroidNetworkMonitor): NetworkStatus
}

@Module
@InstallIn(SingletonComponent::class)
object CoreProviders {
    /**
     * The runtime egress gate (FR-SEC-8): exactly the configured rendezvous brokers for now. STUN and TURN endpoints
     * join with the peer session (M4), and user overrides with the settings milestone.
     */
    @Provides
    @Singleton
    fun egressPolicy(): EgressPolicy = EgressPolicy(Brokers.defaults.toSet())

    /**
     * Multi-broker signaling (ADR-041). Built here, started by the peer session (M4) only while signaling is needed.
     * Hostname verification is HiveMQ's own on every API level (see HiveMqTransport).
     */
    @Provides
    @Singleton
    fun brokerFanout(policy: EgressPolicy, clock: NookClock, random: SecureRandomSource): BrokerFanout {
        val brokers = Brokers.mqttBrokers(Brokers.defaults, policy, random)
        val allowed = brokers.getOrElse { error("Invariant: default brokers are allowed by the default policy") }
        return BrokerFanout(allowed, clock, random)
    }

    /** The one storage session: database and vault keys live here between unlock and lock (ADR-036). */
    @Provides
    @Singleton
    fun storageSession(
        @ApplicationContext context: Context,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
    ): StorageSession = StorageSession(context, random, dispatchers)

    /** Partner, identity and pairing rows in the encrypted database (ADR-045). */
    @Provides
    @Singleton
    fun partnerRecords(session: StorageSession): PartnerRecords = RoomPartnerRecords(session)

    /** The one trust policy every feature checks (ADR-045 item 2). */
    @Provides
    @Singleton
    fun partnerTrust(records: PartnerRecords): PartnerTrust = PartnerTrust(records)

    /** The long-term identity, wrapped by the Keystore "identity" key (ADR-045 item 5). */
    @Provides
    @Singleton
    fun identityStore(
        records: PartnerRecords,
        session: StorageSession,
        random: SecureRandomSource,
        clock: NookClock,
    ): IdentityStore = IdentityStore(records, IdentityKeyManager(session.identityWrapper, random, clock))
}
