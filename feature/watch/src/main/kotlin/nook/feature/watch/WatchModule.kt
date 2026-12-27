package nook.feature.watch

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.crypto.keystore.AndroidKeystoreKeyedHash
import nook.core.media.VaultLibrary
import nook.core.storage.StorageSession
import nook.feature.watch.look.LookPhotos
import nook.feature.watch.look.VaultLookPhotos
import nook.feature.watch.resume.StorageResumeRows
import nook.feature.watch.resume.WatchResume
import javax.inject.Singleton

/** Watch Together's own bindings: the remembered positions (ADR-105). */
@Module
@InstallIn(SingletonComponent::class)
object WatchModule {
    /** The Keystore alias base of the key that names remembered films; deleted by "Forget watch positions". */
    private const val RESUME_KEY_ALIAS = "watch-resume"

    @Provides
    @Singleton
    fun watchResume(session: StorageSession, dispatchers: DispatcherProvider, clock: NookClock): WatchResume =
        WatchResume(
            AndroidKeystoreKeyedHash(RESUME_KEY_ALIAS),
            StorageResumeRows(session, dispatchers),
            clock,
            dispatchers,
        )

    /** Looking at photos together (ADR-118) reads ordinary vault photos only. */
    @Provides
    fun lookPhotos(library: VaultLibrary): LookPhotos = VaultLookPhotos(library)
}
