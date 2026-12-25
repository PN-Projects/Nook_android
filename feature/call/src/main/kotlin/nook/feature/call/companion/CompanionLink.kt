package nook.feature.call.companion

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import nook.core.signaling.mailbox.MailboxHealth

/**
 * Whether the Companion Link is on (ADR-067). Off by default. Kept in plain app preferences, outside the encrypted
 * database, because the choice must be readable before unlock to start the link; it is a single flag with no content,
 * and the phone wipe deletes every preference file.
 */
class CompanionSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val state = MutableStateFlow(preferences.getBoolean(ENABLED, false))
    private val dismissed = MutableStateFlow(preferences.getBoolean(OFFER_DISMISSED, false))
    private val texts = MutableStateFlow(earlyTextsSupported && preferences.getBoolean(EARLY_TEXTS, false))

    val enabled: StateFlow<Boolean> = state.asStateFlow()

    /** The person said "Not now" to the conversation's offer (ADR-083); Settings keeps the switch. */
    val offerDismissed: StateFlow<Boolean> = dismissed.asStateFlow()

    fun setEnabled(on: Boolean) {
        preferences.edit { putBoolean(ENABLED, on) }
        state.value = on
    }

    /**
     * "Receive short messages while Nook is closed" (ADR-086): off by default, because kept messages wait under a key
     * that needs no unlock. Read with [enabled]: it does nothing while the link is off.
     */
    val earlyTexts: StateFlow<Boolean> = texts.asStateFlow()

    fun setEarlyTexts(on: Boolean) {
        val kept = on && earlyTextsSupported
        preferences.edit { putBoolean(EARLY_TEXTS, kept) }
        texts.value = kept
    }

    fun dismissOffer() {
        preferences.edit { putBoolean(OFFER_DISMISSED, true) }
        dismissed.value = true
    }

    companion object {
        private const val FILE = "nook_companion"
        private const val ENABLED = "enabled"
        private const val OFFER_DISMISSED = "offer_dismissed"
        private const val EARLY_TEXTS = "early_texts"

        /**
         * ADR-086: the kept messages' private key must be unusable while the device is locked, which Android offers
         * from API 28. Below it the switch is never shown and never on: no weaker fallback (security review round 2,
         * M-3).
         */
        val earlyTextsSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
    }
}

/**
 * What Settings shows about the link (ADR-067): the mailbox's health and the phone's battery use while the link runs.
 * The battery figure is the whole phone's drain from the charge counter, not Nook's share alone, and only over
 * stretches without charging; null until an hour of such data exists.
 */
data class CompanionStatus(
    val running: Boolean = false,
    val mailbox: MailboxHealth = MailboxHealth(),
    val brokersConnected: Int = 0,
    val brokersTotal: Int = 0,
    /** Percent of the battery per hour, phone-wide, while the link ran and the phone was not charging. */
    val batteryPercentPerHour: Double? = null,
)

/** In-process status shared by the service (writer) and Settings (reader). */
object CompanionState {
    private val state = MutableStateFlow(CompanionStatus())
    val status: StateFlow<CompanionStatus> = state.asStateFlow()

    internal fun update(transform: (CompanionStatus) -> CompanionStatus) = state.update(transform)
}

/**
 * Battery drain over the link's running time, from the charge counter (microampere-hours). A sample while charging
 * (or a counter that rose) restarts the stretch. O(1) memory.
 */
internal class BatteryMeter(private val battery: BatteryManager?) {
    private var startCharge = 0L
    private var startMillis = 0L
    private var lastCharge = 0L

    /** The drain in percent per hour since the stretch began, or null when not yet meaningful. */
    fun sample(nowMillis: Long): Double? {
        val manager = battery ?: return null
        val charge = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val percent = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (charge <= 0 || percent !in 1..FULL_PERCENT) return null
        if (startMillis == 0L || manager.isCharging || charge > lastCharge) {
            startCharge = charge
            startMillis = nowMillis
            lastCharge = charge
            return null
        }
        lastCharge = charge
        val hours = (nowMillis - startMillis) / MILLIS_PER_HOUR
        if (hours < 1.0) return null
        val full = charge.toDouble() * FULL_PERCENT / percent
        return (startCharge - charge) / full * FULL_PERCENT / hours
    }

    private companion object {
        const val FULL_PERCENT = 100
        const val MILLIS_PER_HOUR = 3_600_000.0
    }
}

/**
 * Connects the Companion Link to the process (ADR-067): starts [CompanionService] whenever Nook comes to the
 * foreground with the link on (Android allows starting it then) and stops it when the link is turned off.
 */
object CompanionLink {
    fun install(context: Context, settings: CompanionSettings) {
        val app = context.applicationContext
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    if (settings.enabled.value) start(app)
                }
            },
        )
    }

    /** Turns the link on or off from Settings (Nook is in the foreground then). */
    fun setEnabled(context: Context, settings: CompanionSettings, on: Boolean) {
        settings.setEnabled(on)
        val app = context.applicationContext
        if (on) start(app) else app.stopService(Intent(app, CompanionService::class.java))
    }

    /** From the boot receiver (ADR-083): Android allows a foreground service to start from these broadcasts. */
    internal fun startFromSystem(context: Context) = start(context.applicationContext)

    private fun start(context: Context) {
        try {
            ContextCompat.startForegroundService(context, Intent(context, CompanionService::class.java))
        } catch (_: IllegalStateException) {
            // Refused from the background (ForegroundServiceStartNotAllowedException): tried again at the next start.
        } catch (_: SecurityException) {
            // A permission was revoked: Settings shows the link as not running.
        }
    }
}
