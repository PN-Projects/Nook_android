package nook.feature.lock

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fully qualified class names of the two launcher aliases of the main activity (app module, AndroidManifest.xml,
 * ADR-112). Supplied by the app, which owns the manifest; this feature never names app classes itself.
 */
data class LauncherAliases(val standard: String, val discreet: String)

/** Which launcher entry the home screen shows (ADR-112). */
enum class LauncherEntry { Standard, Discreet }

/** A component's enabled state as PackageManager reports it, without Android types (for the pure plan). */
enum class ComponentState { Default, Enabled, Disabled }

/**
 * What the home screen shows now (ADR-112).
 * - [Standard], [Discreet]: exactly that alias is enabled.
 * - [Incomplete]: both or neither are enabled (a switch cut short). Never shown as on: the plain icon is on only when
 *   the "Nook" entry is really gone.
 * - [Unknown]: Android would not say.
 */
enum class LauncherReading { Standard, Discreet, Incomplete, Unknown }

/**
 * The pure rules of the launcher switch (ADR-112). O(1).
 *
 * - [current]: each alias counts as enabled by its manifest default when Default (`.Launcher` on, `.DiscreetLauncher`
 *   off). Discreet only when the neutral alias is enabled and the ordinary one disabled; any mixed state is
 *   [LauncherReading.Incomplete], so a half-done switch never reads as the stronger state.
 * - [steps]: the entry to show is enabled first and the other disabled second, so the launcher never has no entry for
 *   Nook, not even for a moment or after a crash between the two calls.
 * - [repair]: a mixed state is finished toward the target the person last chose, or the ordinary entry if none was
 *   recorded (the manifest default; the switch then reads off, which is what the home screen shows).
 */
object LauncherAliasPlan {
    fun current(standard: ComponentState, discreet: ComponentState): LauncherReading {
        val standardOn = standard != ComponentState.Disabled
        val discreetOn = discreet == ComponentState.Enabled
        return when {
            discreetOn && !standardOn -> LauncherReading.Discreet
            standardOn && !discreetOn -> LauncherReading.Standard
            else -> LauncherReading.Incomplete
        }
    }

    fun steps(target: LauncherEntry): List<Pair<LauncherEntry, Boolean>> {
        val other = if (target == LauncherEntry.Discreet) LauncherEntry.Standard else LauncherEntry.Discreet
        return listOf(target to true, other to false)
    }

    /** The target to re-apply for [reading], or null when there is nothing to finish. */
    fun repair(reading: LauncherReading, intended: LauncherEntry?): LauncherEntry? =
        if (reading == LauncherReading.Incomplete) intended ?: LauncherEntry.Standard else null

    /** PackageManager's COMPONENT_ENABLED_STATE_* values; anything else (disabled by the user or until used) is off. */
    fun state(value: Int): ComponentState = when (value) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> ComponentState.Default
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> ComponentState.Enabled
        else -> ComponentState.Disabled
    }
}

/** The two aliases' enabled states (PackageManager in the app; a fake in tests). Each call may throw. */
interface LauncherComponents {
    fun state(which: LauncherEntry): ComponentState

    fun set(which: LauncherEntry, enabled: Boolean)
}

/** The entry the person last asked for, kept only so a switch cut short can be finished (ADR-112). */
interface LauncherIntent {
    fun get(): LauncherEntry?

    fun set(target: LauncherEntry)
}

/**
 * The neutral launcher label and icon (FR-SEC-5, ADR-112): switches which alias of the main activity the home screen
 * shows. The truth is PackageManager's (it survives updates and is cleared by uninstalling); the only thing stored here
 * is the person's last choice, in an app-private preferences file, so a switch cut short by a crash is finished on the
 * next start. Nothing is ever sent to the partner. Changing it does not touch the secure-window rules, notifications or
 * any data; it only changes the label and icon on this phone's home screen.
 *
 * Every binder call and the preferences write run on the io dispatcher, serialized by one mutex; at most four binder
 * calls per operation. [current] is null until the first [refresh].
 */
@Singleton
class LauncherIcon @Inject constructor(
    private val components: LauncherComponents,
    private val intended: LauncherIntent,
    private val dispatchers: DispatcherProvider,
) {
    private val mutex = Mutex()
    private val reading = MutableStateFlow<LauncherReading?>(null)

    val current: StateFlow<LauncherReading?> = reading.asStateFlow()

    /** Reads what the home screen shows and finishes a switch cut short (at app start and when Settings opens). */
    suspend fun refresh() {
        withContext(dispatchers.io) {
            mutex.withLock {
                val now = read()
                val target = LauncherAliasPlan.repair(now, guarded { intended.get() })
                if (target != null) apply(target)
                reading.value = if (target == null) now else read()
            }
        }
    }

    /**
     * Shows [target] on the home screen. False if it did not fully happen (Android refused or failed); [current] then
     * says what the home screen really shows, and the next [refresh] finishes it toward [target].
     */
    suspend fun show(target: LauncherEntry): Boolean = withContext(dispatchers.io) {
        mutex.withLock {
            // Recorded first: a crash between the two binder calls below is finished toward this choice on next start.
            guarded { intended.set(target) }
            val done = apply(target)
            val now = read()
            reading.value = now
            done && now == target.reading()
        }
    }

    private fun apply(target: LauncherEntry): Boolean = guarded {
        LauncherAliasPlan.steps(target).forEach { (which, enabled) -> components.set(which, enabled) }
    } != null

    private fun read(): LauncherReading = guarded {
        LauncherAliasPlan.current(components.state(LauncherEntry.Standard), components.state(LauncherEntry.Discreet))
    } ?: LauncherReading.Unknown

    private fun LauncherEntry.reading(): LauncherReading =
        if (this == LauncherEntry.Discreet) LauncherReading.Discreet else LauncherReading.Standard

    /**
     * PackageManager throws SecurityException or IllegalArgumentException for a refused or unknown component, and any
     * other RuntimeException for a binder failure; none may crash Settings or the app start. Null on any of them.
     */
    @Suppress("TooGenericExceptionCaught")
    private inline fun <T : Any> guarded(block: () -> T?): T? = try {
        block()
    } catch (_: RuntimeException) {
        null
    }
}

/** [LauncherComponents] through PackageManager. Binder calls; LauncherIcon runs them off the main thread. */
class AndroidLauncherComponents @Inject constructor(
    @ApplicationContext context: Context,
    private val aliases: LauncherAliases,
) : LauncherComponents {
    private val app = context.applicationContext

    override fun state(which: LauncherEntry): ComponentState =
        LauncherAliasPlan.state(app.packageManager.getComponentEnabledSetting(component(which)))

    override fun set(which: LauncherEntry, enabled: Boolean) {
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        // DONT_KILL_APP: Nook stays open; the launcher picks up the change on its own.
        app.packageManager.setComponentEnabledSetting(component(which), state, PackageManager.DONT_KILL_APP)
    }

    private fun component(which: LauncherEntry): ComponentName =
        ComponentName(app, if (which == LauncherEntry.Discreet) aliases.discreet else aliases.standard)
}

/**
 * [LauncherIntent] in an app-private preferences file, written synchronously and deleted by a wipe with every
 * preferences file. One short string; not personal data, and the same fact PackageManager already holds.
 */
class PreferencesLauncherIntent @Inject constructor(@ApplicationContext context: Context) : LauncherIntent {
    private val preferences by lazy { context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE) }

    override fun get(): LauncherEntry? =
        preferences.getString(KEY, null)?.let { name -> LauncherEntry.entries.firstOrNull { it.name == name } }

    override fun set(target: LauncherEntry) {
        preferences.edit(commit = true) { putString(KEY, target.name) }
    }

    private companion object {
        const val FILE = "nook_launcher"
        const val KEY = "intended_entry"
    }
}

/** The Settings row's view of [LauncherIcon] (ADR-112). */
@HiltViewModel
class LauncherIconViewModel @Inject constructor(private val icon: LauncherIcon) : ViewModel() {
    private val failedState = MutableStateFlow(false)

    val current: StateFlow<LauncherReading?> = icon.current
    val failed: StateFlow<Boolean> = failedState.asStateFlow()

    init {
        viewModelScope.launch { icon.refresh() }
    }

    fun setNeutral(on: Boolean) {
        failedState.value = false
        viewModelScope.launch {
            failedState.value = !icon.show(if (on) LauncherEntry.Discreet else LauncherEntry.Standard)
        }
    }
}
