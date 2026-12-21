package nook.core.update.internal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.success
import nook.core.update.AppRelease
import nook.core.update.UpdateConfig
import nook.core.update.UpdatePolicy
import nook.core.update.UpdateState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultAppUpdatesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /**
     * Updater scopes for this test. Not the test's backgroundScope: advanceUntilIdle does not wait for background
     * work, so transitions would race the assertions. Cancelled after each test.
     */
    private val jobs = mutableListOf<Job>()

    @After
    fun cancelScopes() = jobs.forEach { it.cancel() }

    private fun scope(dispatcher: TestDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob().also(jobs::add) + dispatcher)

    private val apkBytes = ByteArray(200_000) { (it * 31).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) }
    private val official = "a1".repeat(32)
    private val config = UpdateConfig(
        enabled = true,
        versionName = "0.1.0",
        versionCode = 100,
        applicationId = "app.nook.together",
        releasesRepo = "PN-Projects/Nook_android",
        artifactName = "Nook",
    )

    private fun manifest(version: String = "0.1.3", hash: String = sha, abi: String = "universal") = listOf(
        "format=nook-update/1",
        "version=$version",
        "apk=$abi Nook-$version-$abi.apk ${apkBytes.size} $hash",
        "note=Faster pairing",
    ).joinToString("\n")

    private class FakeTransport(var manifest: Outcome<String?>, val bytes: ByteArray) : ReleaseTransport {
        var downloads = 0
        var hang = false
        val urls = mutableListOf<String>()

        override suspend fun text(url: String, maxBytes: Int): Outcome<String?> = manifest.also { urls += url }

        override suspend fun download(
            url: String,
            target: File,
            expectedSize: Long,
            onProgress: (Long) -> Unit,
        ): Outcome<Unit> {
            urls += url
            downloads++
            if (hang) awaitCancellation()
            target.writeBytes(bytes)
            onProgress(bytes.size.toLong())
            return success(Unit)
        }
    }

    private inner class FakeInspector : ApkInspector {
        var apkSigners = setOf(official)

        override fun inspect(apk: File) = ApkIdentity("app.nook.together", 103, apkSigners, apkSigners)

        override fun installed() = ApkIdentity("app.nook.together", 100, setOf(official), setOf(official))
    }

    private class FakeInstaller : InstallGateway {
        var allowed = true
        var explode = false
        val installed = mutableListOf<File>()

        override fun canInstall() = allowed

        override fun permissionSettings() = throw UnsupportedOperationException("not used")

        override fun install(apk: File): Outcome<Unit> {
            check(!explode) { "platform failure the gateway did not expect" }
            return success(Unit).also { installed += apk }
        }

        override fun abandonStaleSessions() = Unit
    }

    private class FakePrefs(initial: UpdatePrefs.Values = UpdatePrefs.Values(noticeSeen = true)) : UpdatePrefs {
        var values = initial
        private val flow = MutableStateFlow(initial.autoCheck)
        override val autoCheck: StateFlow<Boolean> = flow

        override suspend fun read() = values

        override suspend fun write(transform: (UpdatePrefs.Values) -> UpdatePrefs.Values) {
            values = transform(values)
            flow.value = values.autoCheck
        }
    }

    private inner class Harness(scope: TestScope, prefs: FakePrefs = FakePrefs(), manifest: Outcome<String?>) {
        val transport = FakeTransport(manifest, apkBytes)
        val inspector = FakeInspector()
        val installer = FakeInstaller()
        val prefs = prefs
        val dir: File = tmp.newFolder()
        var now = 1_000_000L
        val prompts = mutableListOf<AppRelease>()
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val updates = DefaultAppUpdates(
            transport = transport,
            inspector = inspector,
            installer = installer,
            prefs = prefs,
            config = config,
            abis = listOf("arm64-v8a"),
            dir = dir,
            runtime = UpdateRuntime({ now }, dispatcher, dispatcher, scope(dispatcher)),
        )

        init {
            scope(dispatcher).launch { updates.prompts.collect { prompts += it } }
        }

        val state get() = updates.state.value
    }

    private fun TestScope.harness(manifest: Outcome<String?> = success(manifest()), prefs: FakePrefs = FakePrefs()) =
        Harness(this, prefs, manifest).also { advanceUntilIdle() }

    @Test
    fun `an automatic check finds a newer release, prompts once and records the check`() = runTest {
        val h = harness()
        h.updates.checkAutomatically()
        advanceUntilIdle()
        val st = h.state as UpdateState.Available
        assertEquals("0.1.3", st.release.version)
        assertEquals(listOf("Faster pairing"), st.release.notes)
        assertEquals(
            "https://github.com/PN-Projects/Nook_android/releases/download/v0.1.3/Nook-0.1.3-universal.apk",
            st.release.apk?.url
        )
        assertEquals(1, h.prompts.size)
        assertEquals(h.now, h.prefs.values.lastCheck)
        assertEquals(
            listOf("https://github.com/PN-Projects/Nook_android/releases/latest/download/nook-update.txt"),
            h.transport.urls
        )
    }

    @Test
    fun `automatic checks honour the switch and the daily interval`() = runTest {
        val off = harness(prefs = FakePrefs(UpdatePrefs.Values(autoCheck = false, noticeSeen = true)))
        off.updates.checkAutomatically()
        advanceUntilIdle()
        assertTrue(off.transport.urls.isEmpty())

        val recent = harness(prefs = FakePrefs(UpdatePrefs.Values(lastCheck = 999_999, noticeSeen = true)))
        recent.updates.checkAutomatically()
        advanceUntilIdle()
        assertTrue(recent.transport.urls.isEmpty())
    }

    @Test
    fun `no automatic request is made before the person has seen the notice`() = runTest {
        val h = harness(prefs = FakePrefs(UpdatePrefs.Values()))
        h.updates.checkAutomatically()
        advanceUntilIdle()
        assertTrue(h.transport.urls.isEmpty())
        assertTrue(h.updates.noticePending.value)

        h.updates.acknowledgeNotice(autoCheck = true)
        advanceUntilIdle()
        assertFalse(h.updates.noticePending.value)
        assertTrue(h.prefs.values.noticeSeen)
        assertEquals(1, h.transport.urls.size)
        assertTrue(h.state is UpdateState.Available)
    }

    @Test
    fun `turning checks off in the notice makes no request, now or later`() = runTest {
        val h = harness(prefs = FakePrefs(UpdatePrefs.Values()))
        h.updates.checkAutomatically()
        advanceUntilIdle()
        h.updates.acknowledgeNotice(autoCheck = false)
        advanceUntilIdle()
        h.updates.checkAutomatically()
        advanceUntilIdle()
        assertTrue(h.transport.urls.isEmpty())
        assertFalse(h.prefs.values.autoCheck)
        assertFalse(h.updates.noticePending.value)
    }

    @Test
    fun `choosing in Settings counts as seeing the notice`() = runTest {
        val h = harness(prefs = FakePrefs(UpdatePrefs.Values()))
        h.updates.setAutoCheck(true)
        advanceUntilIdle()
        assertTrue(h.prefs.values.noticeSeen)
        h.updates.checkAutomatically()
        advanceUntilIdle()
        assertEquals(1, h.transport.urls.size)
    }

    @Test
    fun `same or older versions and an empty repository are up to date`() = runTest {
        listOf(success(manifest(version = "0.1.0")), success(null)).forEach { m ->
            val h = harness(manifest = m)
            h.updates.checkNow()
            advanceUntilIdle()
            assertEquals(UpdateState.UpToDate("0.1.0"), h.state)
            assertTrue(h.prompts.isEmpty())
        }
    }

    @Test
    fun `automatic failures are quiet, manual ones are shown, and offline is not counted as a check`() = runTest {
        val auto = harness(manifest = failure(ErrorCode.NETWORK_UNAVAILABLE))
        auto.updates.checkAutomatically()
        advanceUntilIdle()
        assertEquals(UpdateState.Idle, auto.state)
        assertEquals(0L, auto.prefs.values.lastCheck)

        val manual = harness(manifest = success("<html>rate limited</html>"))
        manual.updates.checkNow()
        advanceUntilIdle()
        assertEquals(ErrorCode.PLATFORM_UPDATE_CHECK_FAILED, (manual.state as UpdateState.Failed).error.code)
        assertEquals(manual.now, manual.prefs.values.lastCheck)
    }

    @Test
    fun `a snoozed release is not offered automatically but is on a manual check`() = runTest {
        val h = harness()
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.later()
        advanceUntilIdle()
        assertEquals("0.1.3", h.prefs.values.snoozedVersion)
        h.prefs.values = h.prefs.values.copy(lastCheck = 0)
        h.updates.checkAutomatically()
        advanceUntilIdle()
        assertEquals(1, h.prompts.size)
        h.updates.checkNow()
        advanceUntilIdle()
        assertEquals(2, h.prompts.size)
        h.now += UpdatePolicy.SNOOZE_MS
        h.prefs.values = h.prefs.values.copy(lastCheck = 0)
        h.updates.checkAutomatically()
        advanceUntilIdle()
        assertEquals(3, h.prompts.size)
    }

    @Test
    fun `update downloads, verifies and hands the APK to the installer, and success returns to idle`() = runTest {
        val h = harness()
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.update()
        advanceUntilIdle()
        assertTrue(h.state is UpdateState.Installing)
        assertEquals(1, h.installer.installed.size)
        assertEquals(apkBytes.size.toLong(), h.installer.installed.single().length())
        InstallStatusBus.post(InstallStatus.Success)
        advanceUntilIdle()
        assertEquals(UpdateState.Idle, h.state)
    }

    @Test
    fun `without install permission the update waits and continues on resume`() = runTest {
        val h = harness()
        h.installer.allowed = false
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.update()
        advanceUntilIdle()
        assertTrue(h.state is UpdateState.NeedsInstallPermission)
        assertEquals(0, h.transport.downloads)
        h.updates.onAppResumed()
        advanceUntilIdle()
        assertTrue(h.state is UpdateState.NeedsInstallPermission)
        h.installer.allowed = true
        h.updates.onAppResumed()
        advanceUntilIdle()
        assertTrue(h.state is UpdateState.Installing)
    }

    @Test
    fun `a checksum mismatch fails closed and deletes the download`() = runTest {
        val h = harness(manifest = success(manifest(hash = "00".repeat(32))))
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.update()
        advanceUntilIdle()
        assertEquals(ErrorCode.PLATFORM_UPDATE_VERIFICATION_FAILED, (h.state as UpdateState.Failed).error.code)
        assertTrue(h.installer.installed.isEmpty())
        assertTrue(h.dir.listFiles().orEmpty().none { it.name.endsWith(".apk") })
    }

    @Test
    fun `an APK signed with another key is refused before the installer`() = runTest {
        val h = harness()
        h.inspector.apkSigners = setOf("c3".repeat(32))
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.update()
        advanceUntilIdle()
        assertEquals(ErrorCode.PLATFORM_UPDATE_SIGNER_MISMATCH, (h.state as UpdateState.Failed).error.code)
        assertTrue(h.installer.installed.isEmpty())
        assertEquals("0.1.3", h.prefs.values.refusedVersion)
    }

    @Test
    fun `a refused release is never offered again`() = runTest {
        val h = harness(prefs = FakePrefs(UpdatePrefs.Values(noticeSeen = true, refusedVersion = "0.1.3")))
        h.updates.checkAutomatically()
        advanceUntilIdle()
        assertTrue(h.prompts.isEmpty())
        assertFalse(h.state is UpdateState.Available)

        h.updates.checkNow()
        advanceUntilIdle()
        assertTrue(h.prompts.isEmpty())
        assertEquals(ErrorCode.PLATFORM_UPDATE_SIGNER_MISMATCH, (h.state as UpdateState.Failed).error.code)
        h.updates.update()
        advanceUntilIdle()
        assertEquals(0, h.transport.downloads)
    }

    @Test
    fun `an unexpected platform exception ends the step as failed instead of crashing or sticking`() = runTest {
        val h = harness()
        h.installer.explode = true
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.update()
        advanceUntilIdle()
        assertEquals(ErrorCode.PLATFORM_INTERNAL, (h.state as UpdateState.Failed).error.code)
        // Not busy: a new check runs, and the file verified before the failure can be installed again.
        h.updates.checkNow()
        advanceUntilIdle()
        assertTrue(h.state is UpdateState.ReadyToInstall)
        h.installer.explode = false
        h.updates.update()
        advanceUntilIdle()
        assertEquals(1, h.installer.installed.size)
    }

    @Test
    fun `a cancelled install dialog can be retried without downloading again`() = runTest {
        val h = harness()
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.update()
        advanceUntilIdle()
        InstallStatusBus.post(InstallStatus.Aborted)
        advanceUntilIdle()
        assertTrue(h.state is UpdateState.ReadyToInstall)
        h.updates.update()
        advanceUntilIdle()
        assertTrue(h.state is UpdateState.Installing)
        assertEquals(1, h.transport.downloads)
        assertEquals(2, h.installer.installed.size)
    }

    @Test
    fun `an installer failure is typed and drops the verified file`() = runTest {
        val h = harness()
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.update()
        advanceUntilIdle()
        InstallStatusBus.post(InstallStatus.Failure(STATUS_FAILURE_CONFLICT))
        advanceUntilIdle()
        val failed = h.state as UpdateState.Failed
        assertEquals(ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED, failed.error.code)
        assertTrue(failed.error.retryable)
    }

    @Test
    fun `cancelling a download returns to available`() = runTest {
        val h = harness()
        h.transport.hang = true
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.update()
        advanceUntilIdle()
        assertTrue(h.state is UpdateState.Downloading)
        h.updates.cancel()
        advanceUntilIdle()
        assertTrue(h.state is UpdateState.Available)
        assertTrue(h.installer.installed.isEmpty())
    }

    @Test
    fun `a release without an APK for this phone says so`() = runTest {
        val h = harness(manifest = success(manifest(abi = "x86_64")))
        h.updates.checkNow()
        advanceUntilIdle()
        h.updates.update()
        advanceUntilIdle()
        assertEquals(ErrorCode.PLATFORM_UPDATE_NO_APK, (h.state as UpdateState.Failed).error.code)
        assertFalse(ErrorCode.PLATFORM_UPDATE_NO_APK.retryable)
    }

    @Test
    fun `start-up housekeeping removes downloads that are not newer than this build`() = runTest {
        val dir = tmp.newFolder()
        val old = File(dir, "Nook-0.1.0-universal.apk").apply { writeText("x") }
        val stray = File(dir, "notes.txt").apply { writeText("x") }
        val newer = File(dir, "Nook-0.1.3-universal.apk.part").apply { writeText("x") }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtime = UpdateRuntime({ 0L }, dispatcher, dispatcher, scope(dispatcher))
        val transport = FakeTransport(success(null), apkBytes)
        DefaultAppUpdates(
            transport = transport,
            inspector = FakeInspector(),
            installer = FakeInstaller(),
            prefs = FakePrefs(),
            config = config,
            abis = listOf("arm64-v8a"),
            dir = dir,
            runtime = runtime,
        )
        advanceUntilIdle()
        assertFalse(old.exists())
        assertFalse(stray.exists())
        assertTrue(newer.exists())
    }

    private companion object {
        const val STATUS_FAILURE_CONFLICT = 5
    }
}
