package nook.core.designsystem.motion

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * The system's "Remove animations" choice (ADR-122). Android has no separate reduce-motion switch: the accessibility
 * setting sets the animator duration scale to 0, as does the developer option. Pure, so the rule is a JVM test.
 */
object ReduceMotion {
    /** True when the animator duration scale is 0 (animations removed). A missing or unreadable value is 1. */
    fun fromAnimatorScale(scale: Float): Boolean = scale == 0f

    /** Reads the current scale; 1 when the setting cannot be read. O(1). */
    fun read(resolver: ContentResolver): Boolean = fromAnimatorScale(
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f),
    )
}

/**
 * Whether the system asks for reduced motion, kept current while composed: a change in the accessibility settings
 * reaches the open screen without a restart. One observer per call site (the app root calls it once and passes it to
 * `NookTheme`, so every `Nook.motion.reduceMotion` follows the system). The observer is unregistered on dispose.
 */
@Composable
fun rememberSystemReduceMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    var reduce by remember(resolver) { mutableStateOf(ReduceMotion.read(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduce = ReduceMotion.read(resolver)
            }
        }
        resolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
            false,
            observer,
        )
        // Read again: the value may have changed between the first read and the registration.
        reduce = ReduceMotion.read(resolver)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return reduce
}
