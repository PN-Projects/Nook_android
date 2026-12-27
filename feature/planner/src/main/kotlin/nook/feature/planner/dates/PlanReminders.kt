package nook.feature.planner.dates

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import java.util.TreeSet

/**
 * Where reminder instants go: the app arms one local alarm for the soonest and keeps the rest for after a reboot
 * (ADR-110 item 3). Never blocks; called on a background dispatcher.
 */
fun interface ReminderScheduler {
    fun plan(upcoming: List<Long>, now: Long)
}

/** The reminder plan, pure. */
object ReminderPlan {
    /** At most this many upcoming reminders are kept (and mirrored for a reboot). */
    const val MAX_UPCOMING = 16

    /**
     * The [max] soonest reminder instants after [now] over every date, distinct and sorted. Each date offers at most
     * [max] of its own; a sorted set capped at [max] keeps the soonest. O(n · m log m) for n dates and m = [max].
     */
    fun upcoming(dates: List<PlanDate>, now: Long, max: Int = MAX_UPCOMING): List<Long> {
        val soonest = TreeSet<Long>()
        for (date in dates) {
            for (at in DateTimes.reminders(date, now, max)) {
                if (soonest.size >= max && at >= soonest.last()) break
                soonest += at
                if (soonest.size > max) soonest.pollLast()
            }
        }
        return soonest.toList()
    }
}

/**
 * Keeps the reminder alarm equal to the dates (FR-LD-10, ADR-110 item 3). While the shared state is on screen
 * (unlocked), every change of the dates (this phone's edit, or the partner's arriving) and an hourly tick (weekly
 * dates roll on) re-plan; the scheduler re-arms when the plan differs from what it keeps. While locked nothing is
 * planned, and the alarm armed before keeps its instants.
 *
 * The change feed only wakes a pass; the pass plans from [DateStore.read], a transactional read that fails typed
 * while locked or on a database fault (ADR-110 amendment, security review). The feed itself reads as empty in both
 * cases, and a lock wakes it on the same change of [contentShown] that stops this loop, so planning from the feed could
 * erase every armed reminder just as the phone goes into a pocket. A pass also re-checks [contentShown] around the
 * read, as SealedReveals does. A failed read is retried a few times and otherwise left to the next change or tick; a
 * fault inside a pass is logged by code only and never ends the loop (ENGINEERING_STANDARDS 2.10).
 *
 * Cost per pass: one bounded read, then O(n · m log m) for n ≤ [DateLimits.MAX_SHOWN] dates and
 * m = [ReminderPlan.MAX_UPCOMING].
 */
class PlanReminders(
    private val store: DateStore,
    private val contentShown: StateFlow<Boolean>,
    private val clock: NookClock,
    private val scheduler: ReminderScheduler,
    private val scope: CoroutineScope,
    private val logger: NookLogger? = null,
) {
    private val ticks = flow {
        while (true) {
            emit(Unit)
            delay(TICK_MILLIS)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        scope.launch {
            contentShown.flatMapLatest { shown ->
                if (shown) combine(store.listing, ticks) { _, _ -> Unit } else emptyFlow()
            }.collectLatest { replan() }
        }
    }

    /** Up to [MAX_ATTEMPTS] passes, [RETRY_MILLIS] apart, until one settles. A newer wake cancels the wait. */
    private suspend fun replan() {
        repeat(MAX_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(RETRY_MILLIS)
            if (pass()) return
        }
    }

    /** One pass; true once settled (planned from storage, or nothing to do because the content is not shown). */
    private suspend fun pass(): Boolean {
        // Content went away (a lock or the delivery-hold veil): touch nothing, so the armed alarm stays as it is.
        if (!contentShown.value) return true
        return try {
            when (val read = store.read()) {
                // Locked under the pass, or a database fault: never plan from a listing that did not load.
                is Outcome.Failure -> {
                    logger?.debug(TAG, UNREAD)
                    false
                }
                is Outcome.Success -> {
                    if (contentShown.value) {
                        val now = clock.nowEpochMillis()
                        scheduler.plan(ReminderPlan.upcoming(read.value.entries.map { it.date }, now), now)
                        logger?.debug(TAG, PLANNED)
                    }
                    true
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") fault: RuntimeException) {
            // ENGINEERING_STANDARDS 2.10: logged by code only (a Keystore or AlarmManager fault); the loop goes on.
            logger?.debug(TAG, FAULT)
            false
        }
    }

    companion object {
        /** Weekly dates roll on: re-plan at least this often while unlocked. */
        const val TICK_MILLIS = 60L * 60 * 1000

        /** A pass whose read failed is tried again this often, at most [MAX_ATTEMPTS] times per wake. */
        const val RETRY_MILLIS = 15_000L
        const val MAX_ATTEMPTS = 3
        private val TAG = LogTag.of("Plans")
        private val PLANNED = LogEvent.of("plans.remindersPlanned")
        private val UNREAD = LogEvent.of("plans.remindersUnread")
        private val FAULT = LogEvent.of("plans.remindersFault")
    }
}
