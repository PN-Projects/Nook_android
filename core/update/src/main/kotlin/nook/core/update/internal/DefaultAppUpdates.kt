package nook.core.update.internal

import android.content.Intent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.error.NookError
import nook.core.common.error.SafeContext
import nook.core.common.result.Outcome
import nook.core.update.AppRelease
import nook.core.update.AppUpdates
import nook.core.update.ReleaseApk
import nook.core.update.ReleaseHosts
import nook.core.update.ReleaseVersion
import nook.core.update.UpdateConfig
import nook.core.update.UpdateManifest
import nook.core.update.UpdateManifestParser
import nook.core.update.UpdatePolicy
import nook.core.update.UpdateState
import nook.core.update.sameDigest
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

/** Clock, dispatchers and the long-lived scope; injected so tests control time and threading. */
internal data class UpdateRuntime(
    val now: () -> Long,
    val io: CoroutineDispatcher,
    val serial: CoroutineDispatcher,
    val scope: CoroutineScope,
)

/**
 * The update pipeline as a serial state machine (see [UpdateState] for the transitions).
 *
 * Concurrency: every command and installer status runs on one serial dispatcher, so transitions never interleave.
 * Long work runs in a child job that switches to IO; only download progress is written from IO, through an atomic
 * update that touches the progress of the same release only.
 *
 * Trust: the manifest is fetched from github.com; the APK must have exactly the size and SHA-256 the manifest lists,
 * then the package name, the version code and the signing certificate must match the installed app
 * ([ApkVerification]). Android's installer enforces the signing key again and always asks the person to confirm.
 */
@Suppress("TooManyFunctions") // One small method per command and step keeps every transition readable.
internal class DefaultAppUpdates(
    private val transport: ReleaseTransport,
    private val inspector: ApkInspector,
    private val installer: InstallGateway,
    private val prefs: UpdatePrefs,
    private val config: UpdateConfig,
    private val abis: List<String>,
    private val dir: File,
    runtime: UpdateRuntime,
    private val bus: InstallStatusBus = InstallStatusBus,
) : AppUpdates {

    private val now = runtime.now
    private val io = runtime.io
    private val mutableState = MutableStateFlow<UpdateState>(UpdateState.Idle)

    /**
     * Robustness: every expected failure is typed where it happens. An unexpected exception from a platform call
     * must neither crash the app nor leave the updater stuck in a busy state, so it ends the step as Failed
     * (PLATFORM_INTERNAL, not retryable). Nothing is logged.
     */
    private val unexpected = CoroutineExceptionHandler { _, _ ->
        mutableState.value = UpdateState.Failed(NookError(ErrorCode.PLATFORM_INTERNAL), mutableState.value.release)
    }
    private val scope =
        CoroutineScope(SupervisorJob(runtime.scope.coroutineContext[Job]) + runtime.serial + unexpected)
    private val promptChannel = Channel<AppRelease>(Channel.CONFLATED)
    private val confirmChannel = Channel<Intent>(Channel.CONFLATED)
    private val notice = MutableStateFlow(false)
    private var work: Job? = null

    /** Verified in this process: installing again after a cancelled dialog needs no new download. */
    private var verified: Pair<AppRelease, File>? = null

    override val enabled: Boolean get() = true
    override val currentVersion: String get() = config.versionName
    override val state: StateFlow<UpdateState> = mutableState.asStateFlow()
    override val autoCheck: StateFlow<Boolean> get() = prefs.autoCheck
    override val noticePending: StateFlow<Boolean> = notice.asStateFlow()
    override val prompts: Flow<AppRelease> = promptChannel.receiveAsFlow()
    override val installConfirmations: Flow<Intent> = confirmChannel.receiveAsFlow()
    override val releasesPageUrl: String = ReleaseHosts.latestReleasePageUrl(config.releasesRepo)

    init {
        scope.launch { bus.statuses.collect(::onInstallStatus) }
        scope.launch { housekeeping() }
    }

    override fun checkAutomatically() {
        scope.launch {
            if (isBusy()) return@launch
            val p = prefs.read()
            when {
                !p.autoCheck -> Unit
                // Privacy: the first automatic request waits until the person has seen what it sends.
                !p.noticeSeen -> notice.value = true
                UpdatePolicy.isCheckDue(now(), p.lastCheck) -> check(manual = false, p)
            }
        }
    }

    override fun acknowledgeNotice(autoCheck: Boolean) {
        scope.launch {
            prefs.write { it.copy(noticeSeen = true, autoCheck = autoCheck) }
            notice.value = false
            val p = prefs.read()
            if (autoCheck && !isBusy() && UpdatePolicy.isCheckDue(now(), p.lastCheck)) check(manual = false, p)
        }
    }

    override fun checkNow() {
        scope.launch { if (!isBusy()) check(manual = true, prefs.read()) }
    }

    override fun update() {
        scope.launch {
            val st = mutableState.value
            val release = when (st) {
                is UpdateState.Available, is UpdateState.NeedsInstallPermission, is UpdateState.ReadyToInstall,
                is UpdateState.Installing,
                -> st.release
                // A non-retryable failure (refused signer, no APK, internal) needs a new check, not a retry.
                is UpdateState.Failed -> st.release.takeIf { st.error.retryable }
                else -> null
            } ?: return@launch
            proceed(release)
        }
    }

    override fun later() {
        scope.launch {
            val release = mutableState.value.release ?: return@launch
            prefs.write { it.copy(snoozedVersion = release.version, snoozedUntil = now() + UpdatePolicy.SNOOZE_MS) }
        }
    }

    override fun cancel() {
        scope.launch {
            val st = mutableState.value
            if (st !is UpdateState.Downloading && st !is UpdateState.Verifying) return@launch
            val release = st.release ?: return@launch
            work?.cancelAndJoin()
            work = null
            mutableState.value = UpdateState.Available(release)
        }
    }

    override fun onAppResumed() {
        scope.launch {
            val st = mutableState.value
            if (st is UpdateState.NeedsInstallPermission && installer.canInstall()) proceed(st.release)
        }
    }

    override fun setAutoCheck(enabled: Boolean) {
        scope.launch {
            // Settings shows the same explanation next to the switch, so choosing there counts as seeing it.
            prefs.write { it.copy(autoCheck = enabled, noticeSeen = true) }
            notice.value = false
        }
    }

    override fun installPermissionSettings(): Intent = installer.permissionSettings()

    // ------------------------------------------------------------------------------------------------- check

    private fun isBusy() = when (mutableState.value) {
        UpdateState.Checking, is UpdateState.Downloading, is UpdateState.Verifying, is UpdateState.Installing -> true
        else -> false
    }

    private suspend fun check(manual: Boolean, p: UpdatePrefs.Values) {
        val before = mutableState.value
        mutableState.value = UpdateState.Checking
        val manifest = when (val fetched = fetchManifest()) {
            is Outcome.Failure -> {
                // Offline is not an attempt; anything GitHub answered counts, so a failing endpoint is asked daily.
                if (fetched.error.code !in OFFLINE) prefs.write { it.copy(lastCheck = now()) }
                // Automatic checks fail quietly; only a person who asked sees an error.
                mutableState.value = if (manual) UpdateState.Failed(fetched.error, null) else quiet(before)
                return
            }
            is Outcome.Success -> fetched.value
        }
        prefs.write { it.copy(lastCheck = now()) }
        if (manifest == null || manifest.version.versionCode <= config.versionCode) {
            mutableState.value = UpdateState.UpToDate(config.versionName)
            return
        }
        val release = toRelease(manifest)
        if (release.version == p.refusedVersion) {
            // Refused earlier as not signed with Nook's key: never offered again, and shown only on request.
            mutableState.value = refusedState(release, manual, before)
            return
        }
        mutableState.value = if (verified?.first == release) {
            UpdateState.ReadyToInstall(release)
        } else {
            UpdateState.Available(release)
        }
        if (manual || !UpdatePolicy.isSnoozed(release.version, p.snoozedVersion, p.snoozedUntil, now())) {
            promptChannel.trySend(release)
        }
    }

    /** Success(null): the repository has no release yet. */
    private suspend fun fetchManifest(): Outcome<UpdateManifest?> {
        val url = ReleaseHosts.manifestUrl(config.releasesRepo)
        return when (val text = transport.text(url, UpdateManifestParser.MAX_BYTES)) {
            is Outcome.Failure -> text
            is Outcome.Success -> text.value?.let { UpdateManifestParser.parse(it, config.artifactName) }
                ?: Outcome.Success(null)
        }
    }

    private fun quiet(before: UpdateState) = before.takeUnless { it == UpdateState.Checking } ?: UpdateState.Idle

    private fun refusedState(release: AppRelease, manual: Boolean, before: UpdateState): UpdateState =
        if (manual) UpdateState.Failed(NookError(ErrorCode.PLATFORM_UPDATE_SIGNER_MISMATCH), release) else quiet(before)

    private fun toRelease(m: UpdateManifest): AppRelease {
        val apk = m.pickApk(abis)
        return AppRelease(
            version = m.version.toString(),
            versionCode = m.version.versionCode,
            notes = m.notes,
            pageUrl = ReleaseHosts.releasePageUrl(config.releasesRepo, m.version),
            apk = apk?.let {
                val url = ReleaseHosts.apkUrl(config.releasesRepo, m.version, it.fileName)
                ReleaseApk(it.fileName, url, it.sizeBytes, it.sha256)
            },
        )
    }

    // ------------------------------------------------------------------------------------------------ update

    private fun proceed(release: AppRelease) {
        if (work?.isActive == true) return
        val apk = release.apk ?: run {
            mutableState.value = UpdateState.Failed(NookError(ErrorCode.PLATFORM_UPDATE_NO_APK), release)
            return
        }
        if (!installer.canInstall()) {
            mutableState.value = UpdateState.NeedsInstallPermission(release)
            return
        }
        work = scope.launch {
            // A file verified earlier in this process is hashed again before reuse: it sat on disk since.
            val reused = verified?.takeIf { (r, f) -> r == release && f.exists() }?.second?.let { file ->
                file.takeIf { withContext(io) { verify(it, apk, release) } == null }
            }
            val ready = reused ?: downloadAndVerify(release, apk) ?: return@launch
            install(release, ready)
        }
    }

    private suspend fun downloadAndVerify(release: AppRelease, apk: ReleaseApk): File? {
        val part = File(dir, apk.fileName + PART_SUFFIX)
        val final = File(dir, apk.fileName)
        val prepared = withContext(io) {
            ioOrNull {
                dir.mkdirs()
                dir.listFiles()?.filter { it != part && it != final }?.forEach { it.delete() }
                part.length()
            }
        } ?: return fail(NookError(ErrorCode.STORAGE_IO), release)
        mutableState.value = UpdateState.Downloading(release, prepared, apk.sizeBytes)
        if (!withContext(io) { final.exists() }) {
            val downloaded = transport.download(apk.url, part, apk.sizeBytes) { bytes -> progress(release, bytes) }
            if (downloaded is Outcome.Failure) return fail(downloaded.error, release)
            if (!withContext(io) { part.renameTo(final) }) return fail(NookError(ErrorCode.STORAGE_IO), release)
        }
        mutableState.value = UpdateState.Verifying(release)
        val problem = withContext(io) { verify(final, apk, release) }
        if (problem != null) {
            withContext(io) { final.delete() }
            return fail(problem, release)
        }
        verified = release to final
        mutableState.value = UpdateState.ReadyToInstall(release)
        return final
    }

    /** Size and SHA-256 against the manifest, then package, version and signer against the installed app. */
    private fun verify(file: File, apk: ReleaseApk, release: AppRelease): NookError? {
        val digest = ioOrNull { sha256Of(file) } ?: return NookError(ErrorCode.STORAGE_IO)
        if (file.length() != apk.sizeBytes || !sameDigest(digest, apk.sha256)) {
            return NookError(
                ErrorCode.PLATFORM_UPDATE_VERIFICATION_FAILED,
                SafeContext.Builder().bool("checksum", false).build(),
            )
        }
        val identity = inspector.inspect(file)
        return ApkVerification.check(identity, inspector.installed(), config.applicationId, release.versionCode)
    }

    /** Called from the IO thread; only advances the progress of the same release. */
    private fun progress(release: AppRelease, bytes: Long) = mutableState.update { st ->
        if (st is UpdateState.Downloading && st.release == release && bytes != st.downloadedBytes) {
            st.copy(downloadedBytes = bytes)
        } else {
            st
        }
    }

    private suspend fun install(release: AppRelease, apk: File) {
        mutableState.value = UpdateState.Installing(release)
        val result = withContext(io) {
            installer.abandonStaleSessions()
            installer.install(apk)
        }
        if (result is Outcome.Failure) fail(result.error, release)
    }

    private fun onInstallStatus(status: InstallStatus) {
        val st = mutableState.value
        when (status) {
            is InstallStatus.NeedsConfirmation -> if (st is UpdateState.Installing) {
                confirmChannel.trySend(status.confirm)
            }
            InstallStatus.Success -> {
                verified = null
                mutableState.value = UpdateState.Idle
            }
            InstallStatus.Aborted -> if (st is UpdateState.Installing) {
                mutableState.value = UpdateState.ReadyToInstall(st.release)
            }
            is InstallStatus.Failure -> if (st is UpdateState.Installing || st is UpdateState.ReadyToInstall) {
                verified?.second?.delete()
                verified = null
                mutableState.value = UpdateState.Failed(installFailure(status.status), st.release)
            }
        }
    }

    private suspend fun fail(error: NookError, release: AppRelease): File? {
        mutableState.value = UpdateState.Failed(error, release)
        if (error.code == ErrorCode.PLATFORM_UPDATE_SIGNER_MISMATCH) {
            prefs.write { it.copy(refusedVersion = release.version) }
        }
        return null
    }

    /** At start: drop files for releases not newer than this build, and Nook's own stale installer sessions. */
    private suspend fun housekeeping() = withContext(io) {
        ioOrNull {
            dir.listFiles()?.forEach { f ->
                val v = FILE_VERSION.matchEntire(f.name)?.groupValues?.get(1)?.let(ReleaseVersion::parse)
                if (v == null || v.versionCode <= config.versionCode) f.delete()
            }
        }
        try {
            installer.abandonStaleSessions()
        } catch (_: SecurityException) {
            // Best effort: sessions that are not ours any more need no cleanup.
        }
    }

    private companion object {
        const val PART_SUFFIX = ".part"
        const val BUFFER_BYTES = 64 * 1024
        val OFFLINE = setOf(ErrorCode.NETWORK_UNAVAILABLE, ErrorCode.NETWORK_TIMEOUT)
        val FILE_VERSION = Regex("""[A-Za-z0-9]+-([0-9]+\.[0-9]+\.[0-9]+)-[a-z0-9_-]+\.apk(?:\.part)?""")

        inline fun <T> ioOrNull(block: () -> T): T? = try {
            block()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

        fun sha256Of(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                var n = input.read(buffer)
                while (n >= 0) {
                    md.update(buffer, 0, n)
                    n = input.read(buffer)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/** Every non-official build: no network, no installer, nothing to do. */
internal class DisabledAppUpdates(config: UpdateConfig) : AppUpdates {
    override val enabled: Boolean get() = false
    override val currentVersion: String = config.versionName
    override val state: StateFlow<UpdateState> = MutableStateFlow(UpdateState.Disabled)
    override val autoCheck: StateFlow<Boolean> = MutableStateFlow(false)
    override val noticePending: StateFlow<Boolean> = MutableStateFlow(false)
    override val prompts: Flow<AppRelease> = Channel<AppRelease>().receiveAsFlow()
    override val installConfirmations: Flow<Intent> = Channel<Intent>().receiveAsFlow()
    override val releasesPageUrl: String = ReleaseHosts.latestReleasePageUrl(config.releasesRepo)

    override fun checkAutomatically() = Unit

    override fun checkNow() = Unit

    override fun update() = Unit

    override fun later() = Unit

    override fun cancel() = Unit

    override fun onAppResumed() = Unit

    override fun setAutoCheck(enabled: Boolean) = Unit

    override fun acknowledgeNotice(autoCheck: Boolean) = Unit

    override fun installPermissionSettings(): Intent = Intent()
}
