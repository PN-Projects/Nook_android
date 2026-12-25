package nook.feature.lock

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Listens for a deliberate shake while composed, the screen is started and the person turned "Shake to lock" on
 * (FR-SEC-6, ADR-098 item 3), and runs the panic lock when one comes. Compose it only inside the unlocked app: the
 * lock gate removes it with everything else, so the accelerometer is never read behind the lock screen or while
 * Nook is not on screen. The accelerometer needs no permission; samples never leave this listener.
 */
@Composable
fun ShakeToLock(panic: PanicLock, settings: PanicSettings) {
    val enabled by settings.shakeToLock.collectAsStateWithLifecycle()
    if (!enabled) return
    val context = LocalContext.current
    LifecycleStartEffect(panic) {
        val listening = ShakeListener.start(context, panic)
        // Stopped (Nook left the screen) or disposed (the lock gate removed the app): listening ends either way.
        onStopOrDispose { listening?.close() }
    }
}

/** The accelerometer side of [ShakeToLock]; samples go to a [ShakeDetector] on the main thread. */
private class ShakeListener(
    private val sensors: SensorManager,
    private val panic: PanicLock,
) : SensorEventListener, AutoCloseable {
    private val detector = ShakeDetector()
    private val main = Handler(Looper.getMainLooper())

    override fun onSensorChanged(event: SensorEvent) {
        if (event.values.size < AXES) return
        val (x, y, z) = Triple(event.values[0], event.values[1], event.values[2])
        if (detector.onSample(x, y, z, event.timestamp)) panic.trigger(PanicTrigger.Shake)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun close() {
        sensors.unregisterListener(this)
        detector.reset()
    }

    companion object {
        private const val AXES = 3

        /** Null when the phone has no accelerometer: the switch then simply does nothing. */
        fun start(context: Context, panic: PanicLock): ShakeListener? {
            val sensors = context.getSystemService(SensorManager::class.java) ?: return null
            val accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return null
            val listener = ShakeListener(sensors, panic)
            // UI rate (about 60 ms): enough for a shake, light on the battery, no high-rate permission needed.
            sensors.registerListener(listener, accelerometer, SensorManager.SENSOR_DELAY_UI, listener.main)
            return listener
        }
    }
}
