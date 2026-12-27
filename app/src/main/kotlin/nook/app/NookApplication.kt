package nook.app

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nook.app.network.AndroidNetworkMonitor
import nook.app.perf.DebugChecks
import nook.core.common.platform.DeliveryHold
import nook.core.designsystem.secure.DiscreetMode
import nook.core.designsystem.secure.ScreenCapture
import nook.core.designsystem.secure.SecureWindow
import nook.core.history.RestoreEngine
import nook.core.history.archive.ArchiveStaging
import nook.core.history.buddy.BuddyEngine
import nook.core.signaling.SignalingRuntime
import nook.feature.call.CallCoordinator
import nook.feature.call.CallLifecycle
import nook.feature.call.CallPresence
import nook.feature.call.companion.CompanionLink
import nook.feature.call.companion.CompanionSettings
import nook.feature.call.notes.CallNotes
import nook.feature.call.presence
import nook.feature.chat.ChatNotifier
import nook.feature.chat.TransferEngine
import nook.feature.location.LocationEngine
import nook.feature.lock.AppLockController
import nook.feature.lock.LauncherIcon
import nook.feature.planner.dates.PlanReminders
import nook.feature.planner.widget.CountdownWidgets
import nook.feature.play.daily.DailyQuestions
import nook.feature.play.games.Games
import nook.feature.restore.RestoreDelayNotice
import nook.feature.sealed.SealedReveals
import nook.feature.together.skies.SkyPublisher
import javax.inject.Inject

/** Application root. Holds no state of its own; the dependency graph is assembled by Hilt. */
@HiltAndroidApp
class NookApplication : Application() {
    @Inject
    lateinit var lockController: AppLockController

    @Inject
    lateinit var networkMonitor: AndroidNetworkMonitor

    @Inject
    lateinit var callCoordinator: CallCoordinator

    @Inject
    lateinit var companionSettings: CompanionSettings

    @Inject
    lateinit var restoreEngine: RestoreEngine

    @Inject
    lateinit var transferEngine: TransferEngine

    /** Its choice to hide notifications also holds back the restore's delay notice (ADR-103 amendment). */
    @Inject
    lateinit var chatNotifier: ChatNotifier

    @Inject
    lateinit var buddyEngine: BuddyEngine

    @Inject
    lateinit var archiveStaging: ArchiveStaging

    @Inject
    lateinit var deliveryHold: DeliveryHold

    /**
     * ADR-089: created at launch so sealed letters are checked (and their alarm armed) whenever Nook is unlocked.
     * ADR-111: created just after onCreate on a background thread, not on the start-up path (see [startDeferred]).
     */
    @Inject
    lateinit var sealedReveals: Lazy<SealedReveals>

    /** ADR-092: created at launch so the shared sky follows the person's sharing choices whenever Nook runs. */
    @Inject
    lateinit var skyPublisher: Lazy<SkyPublisher>

    /** ADR-110: injected at launch so date reminders follow every edit whenever Nook is unlocked. */
    @Inject
    lateinit var planReminders: PlanReminders

    /** ADR-095: created at launch so a daily answer is revealed as soon as both partners have committed. */
    @Inject
    lateinit var dailyQuestions: Lazy<DailyQuestions>

    /** ADR-099: created at launch so a game pick is revealed as soon as both partners have committed. */
    @Inject
    lateinit var games: Lazy<Games>

    /**
     * ADR-117 amendment 2 (security re-review N1, checklist item 21): created at every process start, not only when a
     * screen asks for it, so a retained location update an earlier process still owed a clear for is cleared now. It
     * reads only its own ledger (a no-auth Keystore key, so it works while Nook and the phone are locked) and retries
     * with backoff, bounded by each message's own expiry. Created off the main thread (ADR-111).
     */
    @Inject
    lateinit var locationEngine: Lazy<LocationEngine>

    /** ADR-112: a plain-icon switch cut short by a crash is finished at the next start. */
    @Inject
    lateinit var launcherIcon: LauncherIcon

    /** ADR-114: injected at launch so a finished call's note gets its chat line whenever Nook is unlocked. */
    @Inject
    lateinit var callNotes: CallNotes

    /** ADR-114: injected at launch so the home screen widget follows the lock and discreet mode whenever Nook runs. */
    @Inject
    lateinit var countdownWidgets: CountdownWidgets

    override fun attachBaseContext(base: Context) {
        // F9: logging and Netty's leak detector off before content providers or any Netty class can load, so no
        // address reaches logcat.
        SignalingRuntime.install()
        super.attachBaseContext(base)
    }

    override fun onCreate() {
        CrashPolicy.install()
        // ADR-111: StrictMode in debug builds only (main-thread disk and network access, leaks); release: nothing.
        DebugChecks.install()
        super.onCreate()
        // ADR-059: the screenshot choice is known before any activity window exists (blocked until read).
        ScreenCapture.load(this)
        // ADR-098: discreet mode is known before any notification can be posted (neutral until read).
        DiscreetMode.load(this)
        registerActivityLifecycleCallbacks(SecureEveryActivity)
        // ADR-055 (F4): only system components may capture Nook's playback, as the manifest's
        // allowAudioPlaybackCapture="false" already says; set at runtime too, as defence in depth.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(AudioManager::class.java)?.allowedCapturePolicy = AudioAttributes.ALLOW_CAPTURE_BY_SYSTEM
        }
        // FR-SEC-1 and ADR-061, in one observer so the order is fixed (ADR-084; Android calls separate observers of
        // ON_STOP in reverse order of registration):
        // - leaving: the lock first (it starts a delivery hold only while unlocked), then the room connection, which
        //   then sees the hold already running and keeps a linked session for it;
        // - returning: the room connection first, so it is present before the lock ends any hold, then the lock.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    callCoordinator.setForeground(true)
                    lockController.processStarted()
                }

                override fun onStop(owner: LifecycleOwner) {
                    lockController.processStopped()
                    callCoordinator.setForeground(false)
                }
            },
        )
        // ADR-084: leaving Nook with something on its way keeps storage and the session for a bounded grace, in a
        // foreground service with a neutral notification.
        DeliveryLifecycle.install(this, deliveryHold)
        // ADR-077 (security review M-1): a picker trip and its quiet-session hold end when the screen turns off; the
        // timers behind them stop counting while the phone sleeps. Screen-off reaches only a receiver registered at
        // runtime; not exported, as it needs nothing but this system broadcast.
        ContextCompat.registerReceiver(
            this,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != Intent.ACTION_SCREEN_OFF) return
                    lockController.screenOff()
                    callCoordinator.screenOff()
                    // ADR-084: a hold whose keep-alive service has not confirmed ends; a sleeping phone runs no timer.
                    deliveryHold.screenOff()
                }
            },
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // ADR-051: reconnect signaling on a new network and tell the UI whether the phone is online. Opens no
        // connection itself.
        networkMonitor.start()
        // ADR-061: room signaling listens only while Nook is in the foreground (or a call is active), and an active
        // call runs in a foreground service with a neutral notification.
        CallLifecycle.install(this, callCoordinator)
        // CALL_QUALITY.md principle 1 (CLAUDE.md rule 16): a restore sends no pages while a call is active, so bulk
        // history never competes with call audio on the shared connection.
        // ADR-073: restored files wait the same way (a running one stops at its next chunk), and the transfer engine
        // looks for work whenever restored files are imported or accepted.
        val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        background.launch {
            callCoordinator.view.map { it.presence() == CallPresence.InCall }.distinctUntilChanged()
                .collect { inCall ->
                    restoreEngine.pause(inCall)
                    transferEngine.callActive(inCall)
                    // ADR-104: buddy backup neither builds nor moves a blob during a call.
                    buddyEngine.callActive(inCall)
                }
        }
        // ADR-082: an archive copy staged by a process that died mid-import is deleted at every start.
        background.launch(Dispatchers.IO) { archiveStaging.delete() }
        // ADR-112: both launcher entries left enabled (a crash between the two switch calls) are finished toward the
        // person's last choice, so the "Nook" icon never stays while Settings would say the plain icon is on.
        background.launch { launcherIcon.refresh() }
        background.launch { restoreEngine.mediaChanged.collect { transferEngine.wake() } }
        background.launch { restoreEngine.mediaGivenUp.collect { transferEngine.sweepAbandoned() } }
        // ADR-103: while the security delay runs, a notice names the start time and offers "Cancel restore"; a cancel
        // pressed while Nook is locked shows "Cancelling" until the next unlock ends the restore (nothing goes before).
        RestoreDelayNotice.install(
            this,
            restoreEngine.status,
            restoreEngine.statusKnown,
            restoreEngine.cancelPending,
            chatNotifier.hidden,
            restoreEngine::cancel,
            background,
        )
        // ADR-067: the Companion Link, when the person turned it on, runs while Nook is closed.
        CompanionLink.install(this, companionSettings)
        startDeferred(background)
    }

    /**
     * ADR-111: shared-feature engines that only react to stored state are created off the main thread, after the
     * security-relevant set-up above (lock, secure window, screenshot and discreet choices, receivers), so they do
     * not delay the first frame. Each starts its own work on its own background scope, as before; nothing here is
     * security-critical, and none of them touches the main thread while being created.
     */
    private fun startDeferred(background: CoroutineScope) {
        background.launch {
            sealedReveals.get()
            skyPublisher.get()
            dailyQuestions.get()
            games.get()
            // Owed retained-location clears are re-armed from the ledger at once (ADR-117 amendment 2).
            locationEngine.get()
        }
    }

    /**
     * FR-SEC-2 (ADR-059): every activity window gets the secure window policy and is attached to [ScreenCapture], so
     * its secure flag follows the screenshot choice and protected content until the activity is destroyed.
     * On API 29+ the flags are set before the activity's onCreate (flags only: touching the decor view that early
     * would break requestWindowFeature); after onCreate the full policy, including the decor exclusions, is applied.
     * Activities still apply the policy explicitly first, which covers older versions before any content exists.
     */
    private object SecureEveryActivity : ActivityLifecycleCallbacks {
        override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) =
            SecureWindow.applyFlags(activity)

        private val attached = HashMap<Activity, AutoCloseable>()

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            SecureWindow.apply(activity)
            attached[activity] = ScreenCapture.attach(activity.window)
        }

        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityResumed(activity: Activity) = Unit

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) = Unit

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) {
            attached.remove(activity)?.close()
        }
    }
}
