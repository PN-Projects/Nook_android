package nook.feature.planner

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
import nook.core.designsystem.secure.DiscreetMode
import nook.core.media.VaultLibrary
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType
import nook.core.storage.StorageSession
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import nook.feature.planner.countdown.CountdownStore
import nook.feature.planner.countdown.LocalZone
import nook.feature.planner.countdown.PlannerCollections
import nook.feature.planner.countdown.ZoneSharing
import nook.feature.planner.dates.AlarmReminderScheduler
import nook.feature.planner.dates.DateCollections
import nook.feature.planner.dates.DateStore
import nook.feature.planner.dates.PlanReminders
import nook.feature.planner.lists.ListCollections
import nook.feature.planner.lists.ListStore
import nook.feature.planner.story.RoomStoryDismissals
import nook.feature.planner.story.RoomStoryFacts
import nook.feature.planner.story.StoryCollections
import nook.feature.planner.story.StoryDismissals
import nook.feature.planner.story.StoryFactsSource
import nook.feature.planner.story.StoryPhotos
import nook.feature.planner.story.StoryStore
import nook.feature.planner.story.VaultStoryPhotos
import nook.feature.planner.widget.AppWidgetSurface
import nook.feature.planner.widget.CountdownWidgets
import nook.feature.planner.widget.PreferencesWidgetMemory
import nook.feature.planner.widget.WidgetGate
import java.time.ZoneId
import javax.inject.Singleton

/**
 * The planner's bindings (ADR-088, ADR-094, ADR-110). Its shared collection types join the engine's registry
 * through the app's `Set<SharedType>` multibinding, so the app never lists feature types itself.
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

    /** The date planner (ADR-110): collection type 0x0204. */
    @Provides
    @IntoSet
    fun dateType(): SharedType = DateCollections.type

    @Provides
    @Singleton
    fun dateStore(engine: SharedEngine): DateStore = DateStore(engine)

    /** Our story (ADR-110): collection type 0x0205. */
    @Provides
    @IntoSet
    fun storyType(): SharedType = StoryCollections.type

    @Provides
    @Singleton
    fun storyStore(engine: SharedEngine): StoryStore = StoryStore(engine)

    @Provides
    fun storyFacts(session: StorageSession): StoryFactsSource = RoomStoryFacts(session)

    @Provides
    fun storyDismissals(session: StorageSession): StoryDismissals = RoomStoryDismissals(session)

    @Provides
    fun storyPhotos(library: VaultLibrary): StoryPhotos = VaultStoryPhotos(library)

    /**
     * Date reminders (ADR-110 item 3): started here, so they follow the dates from the first injection (the
     * application) for the life of the process, and only while the shared state is on screen.
     */
    @Provides
    @Singleton
    fun planReminders(
        @ApplicationContext context: Context,
        store: DateStore,
        session: StorageSession,
        clock: NookClock,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): PlanReminders {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down.
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        return PlanReminders(store, session.contentShown, clock, AlarmReminderScheduler(context), scope, logger)
            .also { it.start() }
    }

    private val TAG = LogTag.of("Plans")
    private val FAULT = LogEvent.of("plans.scopeFault")

    /**
     * The privacy-safe countdown widget (ADR-114), one for the process; injected at launch so it follows the lock and
     * discreet mode whenever Nook runs. It reads countdowns only while content shows. Faults are logged without
     * details and never end the app.
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // Dagger provider: each argument is one injected dependency.
    fun countdownWidgets(
        @ApplicationContext context: Context,
        store: CountdownStore,
        session: StorageSession,
        clock: NookClock,
        zone: LocalZone,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): CountdownWidgets {
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default +
                CoroutineExceptionHandler { _, _ -> logger.debug(WIDGET_TAG, WIDGET_FAULT) },
        )
        return CountdownWidgets(
            surface = AppWidgetSurface(context),
            memory = PreferencesWidgetMemory(context),
            countdowns = store.countdowns,
            gate = WidgetGate(session.contentShown, session.contentShownUntil, session.isWiped),
            discreet = DiscreetMode.on,
            clock = clock,
            zone = zone,
            scope = scope,
        ).also { it.start() }
    }

    private val WIDGET_TAG = LogTag.of("CountdownWidget")
    private val WIDGET_FAULT = LogEvent.of("widget.fault")
}
