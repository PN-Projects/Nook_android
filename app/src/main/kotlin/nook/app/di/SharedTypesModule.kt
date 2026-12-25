package nook.app.di

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import nook.core.shared.SharedType

/**
 * Declares the shared collection types multibinding (ADR-088). Each feature that keeps state both partners edit
 * contributes its types with `@Provides @IntoSet` from its own Hilt module (feature:planner's countdowns first), so
 * the app never lists feature types and features never import each other. Declared here so the set may be empty.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SharedTypesModule {
    @Multibinds
    abstract fun sharedTypes(): Set<SharedType>
}
