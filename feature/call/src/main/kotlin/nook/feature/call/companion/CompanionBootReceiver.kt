package nook.feature.call.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Starts the Companion Link again after a reboot or an update of Nook, when the person turned it on (ADR-083), so a
 * call rings and a message alerts without opening Nook first. The receiving mailbox tier is readable after the first
 * unlock since boot, which is when Android sends these broadcasts.
 *
 * Security: not exported (security review L1). The system delivers its own broadcasts to a non-exported receiver, so
 * no other app can reach it at all; any other action is ignored anyway. It only starts the link the person already
 * turned on; it carries nothing.
 */
class CompanionBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        val settings = CompanionSettings(context)
        if (settings.enabled.value) CompanionLink.startFromSystem(context)
    }

    private companion object {
        val ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
