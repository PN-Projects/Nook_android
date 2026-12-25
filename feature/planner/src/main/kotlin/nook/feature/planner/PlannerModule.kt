package nook.feature.planner

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import nook.feature.planner.countdown.CountdownStore
import nook.feature.planner.countdown.LocalZone
import nook.feature.planner.countdown.PlannerCollections
import nook.feature.planner.countdown.ZoneSharing

import nook.feature.planner.lists.ListCollections
import nook.feature.planner.lists.ListStore
import java.time.ZoneId
import javax.inject.Singleton

/**
 * The planner's bindings (ADR-088, ADR-094). Its shared collection types join the engine's registry through the app's
 * `Set<SharedType>` multibinding, so the app never lists feature types itself.
 */
@Module
@InstallIn(SingletonComponent::class)
object PlannerModule {
    @Provides
    @IntoSet
    fun countdownType(): SharedType = PlannerCollections.countdownType

    @Provides
    @Singleton
    fun countdownStore(engine: SharedEngine): CountdownStore = CountdownStore(engine)

    /** ADR-092: "Local time and time zone" on and sharing not paused; read at save time. */
    @Provides
    fun zoneSharing(sharing: SharingSettings): ZoneSharing =
        ZoneSharing { sharing.shared(SharedItem.LocalTime).value }

    /** Shared lists with templates (ADR-094): collection type 0x0202. */
    @Provides
    @IntoSet
    fun listType(): SharedType = ListCollections.listType

    @Provides
    @Singleton
    fun listStore(engine: SharedEngine): ListStore = ListStore(engine)

    /** Read at every tick, so a time-zone change while travelling shows at once. */
    @Provides
    fun localZone(): LocalZone = LocalZone { ZoneId.systemDefault() }
}
