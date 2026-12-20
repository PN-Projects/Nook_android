package nook.app

import android.app.Application
import dagger.hilt.android.HiltAndroidApp

/** Application root. Holds no state of its own; the dependency graph is assembled by Hilt. */
@HiltAndroidApp
class NookApplication : Application()
