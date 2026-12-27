package nook.feature.intimacy

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import nook.core.common.log.LogEvent
import nook.core.common.log.LogLevel
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.SecureRandomSource
import nook.core.crypto.keystore.AndroidKeystoreKeyWrapper
import nook.core.crypto.keystore.WrappingPolicy
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType
import nook.core.storage.StorageSession
import nook.feature.intimacy.call.IntimacyCallPort
import nook.feature.intimacy.call.NoIntimacyCall
import nook.feature.intimacy.media.IntimacyMediaPort
import nook.feature.intimacy.store.IntimacyVault
import java.io.File
import java.util.Optional
import javax.inject.Singleton

/** Intimacy Mode's bindings (ADR-109). Only this module can build its vault; nothing else gets a path or a key. */
@Module
@InstallIn(SingletonComponent::class)
object IntimacyModule {
    /** The mode's collection types join the shared engine's registry through the app's multibinding (ADR-088). */
    @Provides
    @ElementsIntoSet
    fun intimacyTypes(): Set<SharedType> = IntimacyCollections.sharedTypes.toSet()

    /**
     * The space, started at its first injection (the application) for the life of the process. Its key is wrapped
     * under a Keystore key of its own that needs a fresh strong biometric or device credential within
     * [AUTH_SECONDS] of every use (ADR-109 item 1); it is separate from the database and vault keys.
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // Dagger provider: each argument is one injected dependency.
    fun intimacySpace(
        @ApplicationContext context: Context,
        engine: SharedEngine,
        session: StorageSession,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
        callPort: Optional<IntimacyCallPort>,
        // Required, not optional: the gallery must honour "Pause incoming media" (FR-MEDIA-6, ADR-121 item 2).
        mediaPort: IntimacyMediaPort,
    ): IntimacySpace {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by name only and never takes the app down.
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ ->
                if (logger.isEnabled(LogLevel.Warn)) logger.log(LogLevel.Warn, TAG, FAULT)
            },
        )
        val wrapper = AndroidKeystoreKeyWrapper(
            KEY_ALIAS,
            WrappingPolicy(requireUserAuthentication = true, authValiditySeconds = AUTH_SECONDS),
        )
        val vault = IntimacyVault(File(context.filesDir, IntimacyVault.DIRECTORY), wrapper, random)
        // contentShown locks the section; isUnlocked (storage open, sealed writes allowed) sends the lock's pause.
        return IntimacySpace(
            engine,
            vault,
            session.contentShown,
            session.isUnlocked,
            random,
            scope,
            dispatchers.io,
            logger,
            // ADR-121: the app supplies feature:call's Private call; without it no Intimacy call can start.
            callPort.orElse(NoIntimacyCall),
            mediaPort,
        ).also { it.start() }
    }

    private const val KEY_ALIAS = "intimacy"

    /** Seconds the Keystore key stays usable after the prompt: long enough to unwrap once, short enough to be fresh. */
    private const val AUTH_SECONDS = 15
    private val TAG = LogTag.of("Intimacy")
    private val FAULT = LogEvent.of("intimacy.scopeFault")
}

/** The call Intimacy Call Mode uses is optional: the app binds feature:call's (ADR-121 item 1). */
@Module
@InstallIn(SingletonComponent::class)
interface IntimacyCallBindings {
    @BindsOptionalOf
    fun callPort(): IntimacyCallPort
}
