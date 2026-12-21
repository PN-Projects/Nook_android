package nook.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nook.core.common.platform.NetworkChangeGate
import nook.core.common.platform.NetworkStatus
import nook.core.common.platform.NookClock
import nook.core.common.platform.ReconnectLimiter
import nook.core.signaling.BrokerFanout
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Follows the default network (ADR-051, TEST_REPORT F3): signaling reconnects at once when the phone gets a new or
 * newly validated network, instead of waiting out a back-off or breaker cool-down of up to five minutes earned
 * while offline; and the UI learns whether the phone is online at all (F2).
 *
 * Privacy: reads only the internet and validated capabilities of the default network. Network names, types,
 * addresses and handles never leave this class and are never logged. Needs ACCESS_NETWORK_STATE, a normal
 * install-time permission that grants no location (ADR-051).
 *
 * One callback for the process lifetime; [start] is idempotent.
 */
@Singleton
class AndroidNetworkMonitor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fanout: BrokerFanout,
    private val clock: NookClock,
) : NetworkStatus {
    private val gate = NetworkChangeGate()
    private val limiter = ReconnectLimiter()
    private val state = MutableStateFlow(false)
    private var started = false

    // Callbacks and deferred reconnects all run on the main looper, so the gate and limiter need no locks.
    private val handler = Handler(Looper.getMainLooper())
    private val reconnect = Runnable { fanout.reconnectNow() }

    override val online: StateFlow<Boolean> = state.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val wanted = gate.onCapabilities(
                handle = network.networkHandle,
                hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            )
            state.value = gate.online
            if (wanted) schedule()
        }

        override fun onLost(network: Network) {
            gate.onLost(network.networkHandle)
            state.value = gate.online
        }
    }

    /** Now, or later when paced or when the flapping budget is spent; nothing when one is already pending (ADR-051). */
    private fun schedule() {
        val delayNanos = limiter.request(clock.monotonicNanos()) ?: return
        if (delayNanos == 0L) {
            fanout.reconnectNow()
        } else {
            handler.postDelayed(reconnect, (delayNanos + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI)
        }
    }

    /** Registers the default-network callback once. Called from Application.onCreate. */
    @Synchronized
    fun start() {
        if (started) return
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: run {
            // No connectivity service (not expected on a phone): stay "online" so the UI never blames the network
            // it cannot see; the broker supervisors still retry on their own schedule.
            state.value = true
            return
        }
        started = true
        // The callback reports the current default network right after registering, so no separate initial query.
        connectivity.registerDefaultNetworkCallback(callback, handler)
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
