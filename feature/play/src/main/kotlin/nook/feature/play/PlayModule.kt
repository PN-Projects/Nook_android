package nook.feature.play

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType
import nook.core.storage.StorageSession
import nook.feature.play.daily.AssetDeckSource
import nook.feature.play.daily.DailyCollection
import nook.feature.play.daily.DailyQuestions
import nook.feature.play.daily.PhoneDate
import nook.feature.play.daily.RoomDailyLocalStore
import nook.feature.play.daily.StoredPairingSeed
import nook.feature.play.games.AssetOptionDeckSource
import nook.feature.play.games.AssetRatherDeckSource
import nook.feature.play.games.GameCollection
import nook.feature.play.games.Games
import nook.feature.play.games.RoomGameOpeningStore
import java.time.ZoneId
import javax.inject.Singleton

/** The Play feature's bindings (ADR-095, ADR-099). */
@Module
@InstallIn(SingletonComponent::class)
object PlayModule {
    /** The daily question collection joins the shared engine's registry through the app's multibinding (ADR-088). */
    @Provides
    @IntoSet
    fun dailyType(): SharedType = DailyCollection.sharedType

    /**
     * The daily question, over the one shared collections engine. Started here, so it runs from its first injection
     * (the application) for the life of the process; it works only while content may be shown.
     */
    @Provides
    @Singleton
    fun dailyQuestions(
        @ApplicationContext context: Context,
        engine: SharedEngine,
        session: StorageSession,
        clock: NookClock,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): DailyQuestions {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down.
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        return DailyQuestions(
            engine = engine,
            local = RoomDailyLocalStore(session),
            seeds = StoredPairingSeed(session),
            decks = AssetDeckSource(context, dispatchers.io),
            date = PhoneDate(clock) { ZoneId.systemDefault() },
            random = random,
            contentShown = session.contentShown,
            scope = scope,
            logger = logger,
        ).also { it.start() }
    }

    /** The games' move logs join the shared engine's registry the same way (ADR-099). */
    @Provides
    @IntoSet
    fun gamesType(): SharedType = GameCollection.sharedType

    /**
     * The games, over the one shared collections engine. Started here, so a pick is revealed as soon as both partners
     * have committed whenever Nook is unlocked; it works only while content may be shown.
     */
    @Provides
    @Singleton
    fun games(
        @ApplicationContext context: Context,
        engine: SharedEngine,
        session: StorageSession,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): Games {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down.
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        return Games(
            engine = engine,
            openings = RoomGameOpeningStore(session),
            decks = AssetRatherDeckSource(context, dispatchers.io),
            random = random,
            contentShown = session.contentShown,
            scope = scope,
            logger = logger,
            optionDecks = AssetOptionDeckSource(context, dispatchers.io),
        ).also { it.start() }
    }

    private val TAG = LogTag.of("Play")
    private val FAULT = LogEvent.of("play.scopeFault")
}
