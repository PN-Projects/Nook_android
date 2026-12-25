package nook.app.di

import android.content.Context
import android.os.storage.StorageManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.history.archive.ArchiveExporter
import nook.core.history.archive.ArchiveImporter
import nook.core.history.archive.ArchiveStaging
import nook.core.history.archive.ArchiveStore
import nook.core.history.archive.EarlierHistory
import nook.core.history.archive.FileArchiveStaging
import nook.core.history.archive.RoomArchiveStore
import nook.core.storage.StorageSession
import java.io.File
import java.io.IOException
import javax.inject.Singleton

/** Encrypted archives (ADR-082): export, the two-pass import and the read-only earlier history. */
@Module
@InstallIn(SingletonComponent::class)
object ArchiveModule {
    /** Files stream through the vault; free space is what the system can allocate where the vault lives. */
    @Provides
    @Singleton
    fun archiveStore(
        @ApplicationContext context: Context,
        session: StorageSession,
        dispatchers: DispatcherProvider,
        clock: NookClock,
    ): ArchiveStore = RoomArchiveStore(session, dispatchers, clock) { allocatable(context, context.noBackupFilesDir) }

    @Provides
    fun archiveExporter(store: ArchiveStore, random: SecureRandomSource, clock: NookClock): ArchiveExporter =
        ArchiveExporter(store, random, clock)

    @Provides
    fun archiveImporter(store: ArchiveStore, clock: NookClock): ArchiveImporter = ArchiveImporter(store, clock)

    /**
     * Pass one's staged copy: still encrypted under the archive key, in the never backed up private directory. A copy
     * left behind by a process death is deleted at every start (NookApplication).
     */
    @Provides
    @Singleton
    fun archiveStaging(@ApplicationContext context: Context): ArchiveStaging =
        FileArchiveStaging(File(context.noBackupFilesDir, FileArchiveStaging.NAME))

    @Provides
    fun earlierHistory(session: StorageSession, dispatchers: DispatcherProvider): EarlierHistory =
        EarlierHistory(session, dispatchers)

    /**
     * Bytes the system can make available in [dir]'s volume, clearable caches included; 0 when unknown (fails
     * closed).
     */
    internal fun allocatable(context: Context, dir: File): Long = try {
        val storage = context.getSystemService(StorageManager::class.java)
        storage?.getAllocatableBytes(storage.getUuidForPath(dir)) ?: 0L
    } catch (_: IOException) {
        0L
    }
}
