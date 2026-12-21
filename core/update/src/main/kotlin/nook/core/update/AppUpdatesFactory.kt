package nook.core.update

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import nook.core.common.egress.EgressPolicy
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.update.internal.AndroidApkInspector
import nook.core.update.internal.DefaultAppUpdates
import nook.core.update.internal.DisabledAppUpdates
import nook.core.update.internal.HttpsFetcher
import nook.core.update.internal.InstallStatusBus
import nook.core.update.internal.PackageInstallerGateway
import nook.core.update.internal.SharedUpdatePrefs
import nook.core.update.internal.UpdateRuntime
import java.io.File

/** Builds the one updater; called once by the app's dependency graph (a singleton there). */
object AppUpdatesFactory {
    /** [egress] must hold [ReleaseHosts.egressEndpoints] when [UpdateConfig.enabled]; every hop is authorised. */
    fun create(
        context: Context,
        config: UpdateConfig,
        egress: EgressPolicy,
        dispatchers: DispatcherProvider,
        clock: NookClock,
    ): AppUpdates {
        // Fail closed: a non-official build, or a malformed repository name, never makes an update request.
        if (!config.enabled || !ReleaseHosts.isValidRepo(config.releasesRepo)) return DisabledAppUpdates(config)
        val app = context.applicationContext
        return DefaultAppUpdates(
            transport = HttpsFetcher(
                userAgent = "${config.artifactName}-Android/${config.versionName}",
                io = dispatchers.io,
                egress = egress,
            ),
            inspector = AndroidApkInspector(app.packageManager, app.packageName),
            installer = PackageInstallerGateway(app),
            bus = InstallStatusBus,
            prefs = SharedUpdatePrefs(app, dispatchers.io),
            config = config,
            abis = Build.SUPPORTED_ABIS.toList(),
            // App-private and excluded from backups; never shared or world-readable.
            dir = File(app.noBackupFilesDir, "updates"),
            runtime = UpdateRuntime(
                now = clock::nowEpochMillis,
                io = dispatchers.io,
                serial = dispatchers.serial("nook-updates"),
                scope = CoroutineScope(SupervisorJob()),
            ),
        )
    }
}
