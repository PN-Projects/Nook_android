package nook.feature.pairing

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the waiting screens say about the connection (ADR-051, TEST_REPORT F2). Before this, a phone with no route
 * to any broker showed the same calm "waiting" text as a phone whose partner simply had not joined yet.
 */
enum class ConnectionNotice {
    None,

    /** The phone has no network that claims internet access. */
    Offline,

    /** Online, but no rendezvous broker connection came up within the grace period. */
    HelpersUnreachable,
}

/** The grace period before "can't reach the helpers": a cold TLS connect to a distant broker can take seconds. */
val HELPER_GRACE: Duration = 20.seconds

/**
 * Combines whether the screen is waiting on the network, whether the phone is online, and whether any broker is
 * connected. "Offline" shows at once; "helpers unreachable" only after [grace] without a connection, and it clears
 * as soon as one connection is up. O(1) per input change; at most one pending timer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun connectionNotices(
    waiting: Flow<Boolean>,
    online: Flow<Boolean>,
    helpersConnected: Flow<Boolean>,
    grace: Duration = HELPER_GRACE,
): Flow<ConnectionNotice> = combine(waiting, online, helpersConnected) { isWaiting, isOnline, connected ->
    when {
        !isWaiting -> Signal.Quiet
        !isOnline -> Signal.Offline
        connected -> Signal.Quiet
        else -> Signal.Pending
    }
}
    .distinctUntilChanged()
    .transformLatest { signal ->
        when (signal) {
            Signal.Quiet -> emit(ConnectionNotice.None)
            Signal.Offline -> emit(ConnectionNotice.Offline)
            Signal.Pending -> {
                emit(ConnectionNotice.None)
                delay(grace)
                emit(ConnectionNotice.HelpersUnreachable)
            }
        }
    }
    .distinctUntilChanged()

/** The phases that need a broker: the invitation is out, the join is in flight, or confirmations are crossing. */
fun PairingPhase.waitsOnHelpers(): Boolean =
    this is PairingPhase.Inviting || this is PairingPhase.Joining || this is PairingPhase.Comparing

private enum class Signal { Quiet, Offline, Pending }
