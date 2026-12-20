package nook.app

import android.app.Activity
import android.app.Application
import android.os.Bundle
import dagger.hilt.android.HiltAndroidApp
import nook.core.designsystem.secure.SecureWindow

/** Application root. Holds no state of its own; the dependency graph is assembled by Hilt. */
@HiltAndroidApp
class NookApplication : Application() {
    override fun onCreate() {
        CrashPolicy.install()
        super.onCreate()
        registerActivityLifecycleCallbacks(SecureEveryActivity)
    }

    /**
     * Safety net for FR-SEC-2: every activity gets the secure window policy even if it forgets to apply it itself.
     * On API 29+ the flags are set before the activity's onCreate (flags only: touching the decor view that early
     * would break requestWindowFeature); after onCreate the full policy, including the decor exclusions, is applied.
     * Activities still apply the policy explicitly first, which covers older versions before any content exists.
     */
    private object SecureEveryActivity : ActivityLifecycleCallbacks {
        override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) = SecureWindow.apply(
            activity
        )

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = SecureWindow.apply(activity)

        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityResumed(activity: Activity) = Unit

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) = Unit

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
