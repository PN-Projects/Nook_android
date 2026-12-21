package nook.core.update

import android.content.Intent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nook.core.common.error.NookError

/*
 * In-app updates from this project's GitHub Releases (ADR-057).
 *
 * NETWORK BOUNDARY: the updater talks only to github.com and GitHub's asset CDN, over HTTPS with the platform trust
 * store, through internal/HttpsFetcher.kt, the one file allowed an HTTP client (config/forbidden-apis.txt). It never
 * sends anything about the person or their partner: the requests carry a fixed User-Agent with the app version only.
 * Official CI builds turn it on; every other build (debug, local release, forks) has [UpdateState.Disabled] and makes
 * no update request at all.
 */

/** Identity of the running build, supplied by the app module from its BuildConfig. */
data class UpdateConfig(
    /** True only for official release builds made by CI (-PnookOfficialBuild=true). */
    val enabled: Boolean,
    val versionName: String,
    val versionCode: Int,
    val applicationId: String,
    /** `owner/name` of the public repository whose releases are checked; not a secret. */
    val releasesRepo: String,
    /** File-name prefix of the release APKs, for example "Nook" in `Nook-0.1.3-universal.apk`. */
    val artifactName: String,
)

data class ReleaseApk(val fileName: String, val url: String, val sizeBytes: Long, val sha256: String)

/** A release newer than the running build. */
data class AppRelease(
    val version: String,
    val versionCode: Int,
    /** Short plain-text lines from the release notes; at most [UpdateManifestParser.MAX_NOTES]. */
    val notes: List<String>,
    val pageUrl: String,
    /** Null when the release has no APK for this phone's ABIs. */
    val apk: ReleaseApk?,
)

/**
 * The updater's state machine:
 *
 *   Idle/UpToDate/Failed --check--> Checking --> UpToDate | Available | Failed (manual checks only)
 *   Available --update--> NeedsInstallPermission (until allowed; continues on resume)
 *             --> Downloading --> Verifying --> ReadyToInstall --> Installing
 *   Installing --> (Android replaces the app) | ReadyToInstall (dialog cancelled) | Failed
 *   Downloading --cancel--> Available (the partial file is kept and resumed next time)
 */
sealed interface UpdateState {
    val release: AppRelease? get() = null

    /** This build does not update itself (not an official CI release). */
    data object Disabled : UpdateState

    data object Idle : UpdateState

    data object Checking : UpdateState

    data class UpToDate(val currentVersion: String) : UpdateState

    data class Available(override val release: AppRelease) : UpdateState

    data class NeedsInstallPermission(override val release: AppRelease) : UpdateState

    data class Downloading(override val release: AppRelease, val downloadedBytes: Long, val totalBytes: Long) :
        UpdateState {
        val percent: Int get() = if (totalBytes <= 0) 0 else ((downloadedBytes * PERCENT) / totalBytes).toInt()
    }

    data class Verifying(override val release: AppRelease) : UpdateState

    data class ReadyToInstall(override val release: AppRelease) : UpdateState

    data class Installing(override val release: AppRelease) : UpdateState

    /** [error] is typed and content-free; the UI maps its code to copy. */
    data class Failed(val error: NookError, override val release: AppRelease?) : UpdateState

    private companion object {
        const val PERCENT = 100L
    }
}

/** The only entry point the UI uses: it never touches the network, files or the installer itself. */
interface AppUpdates {
    val enabled: Boolean
    val currentVersion: String
    val state: StateFlow<UpdateState>

    /** Whether the daily automatic check is on (default on; Settings can turn it off). */
    val autoCheck: StateFlow<Boolean>

    /**
     * True when an automatic check is due but the person has not yet been told what it sends: the UI shows the
     * one-time notice, and nothing is requested until [acknowledgeNotice] (ADR-057).
     */
    val noticePending: StateFlow<Boolean>

    /** A release the person should be shown (the update card). */
    val prompts: Flow<AppRelease>

    /** Android's install confirmation screens; the foreground activity must start these. */
    val installConfirmations: Flow<Intent>

    val releasesPageUrl: String

    /** App start or unlock: honours the notice, the switch and the one-day interval. */
    fun checkAutomatically()

    /** Settings: always checks now and prompts when an update exists. */
    fun checkNow()

    /** The next step: permission, then download, verify and install. */
    fun update()

    /** Snooze this release for three days. */
    fun later()

    /** Stop the download and keep the partial file. */
    fun cancel()

    /** Continues after "Install unknown apps" was allowed in system settings. */
    fun onAppResumed()

    fun setAutoCheck(enabled: Boolean)

    /** The person read the notice and chose whether daily checks stay on; checks now if on and due. */
    fun acknowledgeNotice(autoCheck: Boolean)

    /** System settings screen where the person can allow Nook to install its updates. */
    fun installPermissionSettings(): Intent
}
