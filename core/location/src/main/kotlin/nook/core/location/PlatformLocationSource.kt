package nook.core.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlin.math.ceil

/**
 * [LocationSource] over android.location.LocationManager with the GPS and network providers only (ADR-106 item 3):
 * no fused provider, which on many phones is backed by Play Services. Registered on the main looper and removed when
 * the flow is cancelled, whatever ends it. Positions are never logged or kept here.
 */
class PlatformLocationSource(context: Context) : LocationSource {
    private val app = context.applicationContext
    private val manager: LocationManager? = app.getSystemService(LocationManager::class.java)

    override fun access(): SourceAccess {
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        return when {
            !fine && !coarse -> SourceAccess.Denied
            !enabled() -> SourceAccess.Off
            fine -> SourceAccess.Precise
            else -> SourceAccess.ApproximateOnly
        }
    }

    override fun updates(intervalMillis: Long): Flow<SourceEvent> = callbackFlow {
        val platform = manager
        if (platform == null || access() == SourceAccess.Denied) {
            trySend(SourceEvent.Denied)
            close()
            return@callbackFlow
        }
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                // A fix without finite coordinates is no position at all: dropped, never turned into one.
                if (location.latitude.isFinite() && location.longitude.isFinite()) {
                    trySend(SourceEvent.Fix(convert(location)))
                }
            }

            override fun onProviderEnabled(provider: String) {
                trySend(SourceEvent.On)
            }

            override fun onProviderDisabled(provider: String) {
                if (!enabled()) trySend(SourceEvent.Off)
            }

            @Deprecated("Called only below Android 10; the provider callbacks above say the same.")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        val registered = providers().count { provider -> register(platform, provider, intervalMillis, listener) }
        when {
            registered == 0 && access() == SourceAccess.Denied -> {
                trySend(SourceEvent.Denied)
                close()
            }
            !enabled() -> trySend(SourceEvent.Off)
        }
        awaitClose { runCatching { platform.removeUpdates(listener) } }
    }.conflate()

    /** GPS needs precise permission; the network provider works with either. Only providers this phone has. */
    private fun providers(): List<String> {
        val all = runCatching { manager?.allProviders.orEmpty() }.getOrDefault(emptyList())
        val wanted = buildList {
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        return wanted.filter { it in all }
    }

    // Permission is checked by access() before registering, and a withdrawn one is caught as SecurityException.
    @SuppressLint("MissingPermission")
    private fun register(manager: LocationManager, provider: String, interval: Long, listener: LocationListener) =
        try {
            manager.requestLocationUpdates(provider, interval, 0f, listener, Looper.getMainLooper())
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }

    private fun enabled(): Boolean {
        val location = manager ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                location.isLocationEnabled
            } else {
                location.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
        }.getOrDefault(false)
    }

    private fun granted(permission: String): Boolean =
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L

        fun convert(fix: Location): LocationFix {
            val accuracy =
                if (fix.hasAccuracy()) ceil(fix.accuracy.toDouble()).toInt() else LocationFix.MAX_ACCURACY_METERS
            return LocationFix(
                point = GeoPoint.of(fix.latitude, fix.longitude),
                accuracyMeters = accuracy.coerceIn(LocationFix.MIN_ACCURACY_METERS, LocationFix.MAX_ACCURACY_METERS),
                elapsedMillis = fix.elapsedRealtimeNanos / NANOS_PER_MILLI,
                speedMetersPerSecond = if (fix.hasSpeed()) fix.speed else null,
            )
        }
    }
}

/** [BatterySource] from the platform's BatteryManager (no broadcast receiver, no permission). O(1). */
class PlatformBatterySource(context: Context) : BatterySource {
    private val manager: BatteryManager? = context.applicationContext.getSystemService(BatteryManager::class.java)

    override fun read(): BatteryState {
        val battery = manager ?: return BatteryState(percent = null, charging = false)
        val percent = runCatching { battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrNull()
        return BatteryState(
            percent = percent?.takeIf { it in 0..FULL },
            charging = runCatching { battery.isCharging }.getOrDefault(false),
        )
    }

    private companion object {
        const val FULL = 100
    }
}
