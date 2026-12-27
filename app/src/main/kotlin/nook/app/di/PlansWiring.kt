package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import nook.feature.planner.dates.CoupleHours
import nook.feature.planner.dates.CoupleHoursSource
import nook.feature.together.skies.SkiesModel
import nook.feature.together.skies.SkyBoard
import nook.feature.together.skies.SleepHours
import nook.feature.together.skies.SleepState
import nook.feature.together.skies.ZoneSource

/**
 * The date planner (ADR-110 item 5) reads both people's hours from Two Skies (ADR-092): wired here because features
 * never import each other. Nothing is sent by this: it only reads what each person already chose to share.
 * - This person's sleep hours count only while they share both their local time and their sleep hours (paused sharing
 *   reads off), so "Find a time" works the same on both phones.
 * - The partner's zone and sleep hours are what their phone shares, and an unknown zone reads as not shared.
 */
@Module
@InstallIn(SingletonComponent::class)
object PlansWiring {
    @Provides
    fun coupleHours(
        board: SkyBoard,
        hours: SleepHours,
        sharing: SharingSettings,
        zones: ZoneSource,
    ): CoupleHoursSource = CoupleHoursSource {
        combine(
            board.view,
            hours.state,
            sharing.shared(SharedItem.LocalTime),
            sharing.shared(SharedItem.SleepWindow),
            zones.changes.onStart { emit(Unit) },
        ) { view, sleep, localTime, sleepShared, _ ->
            val partnerZone = view.partner?.zone?.let(SkiesModel::zoneOrNull)
            CoupleHours(
                myZone = zones.now(),
                mySleep = (sleep as? SleepState.Known)?.window?.takeIf { localTime && sleepShared },
                partnerZone = partnerZone,
                partnerSleep = view.partner?.sleep?.takeIf { partnerZone != null },
            )
        }
    }
}
