package nook.feature.call

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import nook.core.rtc.quality.DeviceState
import nook.core.rtc.quality.NetworkKind
import nook.core.rtc.quality.Thermal

/**
 * What call quality needs from the phone (CALL_QUALITY.md section 5): the kind of the default network (Wi-Fi, mobile
 * or other), the thermal status and whether the battery is low, plus a signal when the default network changes
 * (handover). Registered only while a call is active ([start] and [stop]), so nothing listens between calls.
 *
 * Privacy (ADR-063, extending ADR-051): reads the default network's transport type only, never its name, address or
 * handle beyond telling one network from the next; battery and heat stay on this phone. None of it is sent, stored
 * or logged. Needs no permission beyond ACCESS_NETWORK_STATE.
 *
 * Callbacks run on the main looper; [start] and [stop] are called there too. O(1) per callback.
 */
class CallDeviceMonitor(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val stateFlow = MutableStateFlow(DeviceState())
    private val changes =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var started = false
    private var network: Long? = null

    val state: StateFlow<DeviceState> = stateFlow.asStateFlow()

    /** The default network changed to another one while started (not the first report). */
    val networkChanges: SharedFlow<Unit> = changes.asSharedFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            // Metered Wi-Fi (another phone's hotspot) rides a cellular link: not Wi-Fi for quality (ADR-078).
            val unmetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val kind = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && unmetered -> NetworkKind.Wifi
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.Other
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.Cellular
                else -> NetworkKind.Other
            }
            stateFlow.update { it.copy(network = kind) }
            val previous = this@CallDeviceMonitor.network
            this@CallDeviceMonitor.network = network.networkHandle
            if (previous != null && previous != network.networkHandle) changes.tryEmit(Unit)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onBattery(intent)
    }

    private val thermalListener: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        PowerManager.OnThermalStatusChangedListener { status -> onThermal(status) }
    } else {
        null
    }

    /** Thread-safe: marshalled to the main looper, like the callbacks. */
    fun start() {
        handler.post(::register)
    }

    fun stop() {
        handler.post(::unregister)
    }

    private fun register() {
        if (started) return
        started = true
        network = null
        context.getSystemService(ConnectivityManager::class.java)?.let { connectivity ->
            runCatching { connectivity.registerDefaultNetworkCallback(networkCallback, handler) }
        }
        ContextCompat.registerReceiver(
            context,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )?.let(::onBattery)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val power = context.getSystemService(PowerManager::class.java)
            val listener = thermalListener as PowerManager.OnThermalStatusChangedListener
            power?.let {
                onThermal(it.currentThermalStatus)
                it.addThermalStatusListener(context.mainExecutor, listener)
            }
        }
    }

    private fun unregister() {
        if (!started) return
        started = false
        context.getSystemService(ConnectivityManager::class.java)?.let { connectivity ->
            runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        }
        runCatching { context.unregisterReceiver(batteryReceiver) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val listener = thermalListener as PowerManager.OnThermalStatusChangedListener
            context.getSystemService(PowerManager::class.java)?.removeThermalStatusListener(listener)
        }
    }

    private fun onBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val charging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val low = !charging && level >= 0 && scale > 0 && level * PERCENT < LOW_BATTERY_PERCENT * scale
        stateFlow.update { it.copy(batteryLow = low) }
    }

    private fun onThermal(status: Int) {
        stateFlow.update { it.copy(thermal = thermalOf(status)) }
    }

    internal companion object {
        /** Below 10 percent the call offers Data Saver (CALL_QUALITY.md section 5). */
        const val LOW_BATTERY_PERCENT = 10
        private const val PERCENT = 100

        /** Moderate lowers the ladder one rung; Severe and above cap it at 360p (section 5). */
        fun thermalOf(status: Int): Thermal = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> Thermal.Normal
            status >= PowerManager.THERMAL_STATUS_SEVERE -> Thermal.Severe
            status >= PowerManager.THERMAL_STATUS_MODERATE -> Thermal.Moderate
            else -> Thermal.Normal
        }
    }
}
