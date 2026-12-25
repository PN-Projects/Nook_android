package nook.feature.together.skies

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import java.time.Instant
import java.time.ZoneId

/** This phone's time zone: read [now] at any moment; [changes] fires when the person's zone may have changed. */
interface ZoneSource {
    fun now(): ZoneId

    val changes: Flow<Unit>
}

/**
 * The system zone, with a change signal from the system's own time-zone broadcast (no polling). The broadcast can
 * arrive before the process's default zone is updated, so each one fires twice: at once and again after
 * [SETTLE_MILLIS]; readers are idempotent, so the second costs nothing when the first already saw the new zone.
 * The receiver is not exported and registered only while someone collects.
 */
class SystemZoneSource(private val context: Context) : ZoneSource {
    override fun now(): ZoneId = ZoneId.systemDefault()

    override val changes: Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_TIMEZONE_CHANGED) return
                trySend(Unit)
                launch {
                    delay(SETTLE_MILLIS)
                    trySend(Unit)
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_TIMEZONE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        awaitClose { runCatching { context.unregisterReceiver(receiver) } }
    }.conflate()

    private companion object {
        const val SETTLE_MILLIS = 1_000L
    }
}

/**
 * The current instant at once and then at every minute boundary of [clock], for clocks on screen: one wake-up a
 * minute, aligned so the minute shown changes when the phone's own clock does (no busy loop). Collected only while
 * the screen shows it.
 */
fun minuteTicks(clock: NookClock): Flow<Instant> = flow {
    while (true) {
        val now = clock.nowEpochMillis()
        emit(Instant.ofEpochMilli(now))
        // Between 1 and 60,000 ms: never zero, so a clock standing still cannot spin this loop.
        delay(MINUTE_MILLIS - Math.floorMod(now, MINUTE_MILLIS))
    }
}

private const val MINUTE_MILLIS = 60_000L
