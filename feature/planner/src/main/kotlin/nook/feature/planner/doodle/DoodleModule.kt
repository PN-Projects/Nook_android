package nook.feature.planner.doodle

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType
import javax.inject.Singleton

/**
 * Shared doodle boards (ADR-115): collection type 0x0206 joins the engine's registry through the app's
 * `Set<SharedType>` multibinding (ADR-088), so the app never lists feature types itself. A module of its own, so the
 * planner's other bindings are untouched.
 */
@Module
@InstallIn(SingletonComponent::class)
object DoodleModule {
    @Provides
    @IntoSet
    fun boardType(): SharedType = DoodleCollections.boardType

    @Provides
    @Singleton
    fun doodleStore(engine: SharedEngine): DoodleStore = DoodleStore(engine)
}
