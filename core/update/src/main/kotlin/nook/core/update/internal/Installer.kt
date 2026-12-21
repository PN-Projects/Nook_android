package nook.core.update.internal

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import nook.core.common.error.ErrorCode
import nook.core.common.error.SafeContext
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.success
import java.io.File
import java.io.FileInputStream
import java.io.IOException

internal sealed interface InstallStatus {
    data class NeedsConfirmation(val confirm: Intent) : InstallStatus

    data object Success : InstallStatus

    /** The person cancelled Android's confirmation dialog. */
    data object Aborted : InstallStatus

    data class Failure(val status: Int) : InstallStatus
}

internal interface InstallGateway {
    fun canInstall(): Boolean

    fun permissionSettings(): Intent

    /** Writes and commits a PackageInstaller session; the result arrives later as an [InstallStatus]. Blocking. */
    fun install(apk: File): Outcome<Unit>

    fun abandonStaleSessions()
}

internal class PackageInstallerGateway(private val context: Context) : InstallGateway {
    private val installer get() = context.packageManager.packageInstaller

    override fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    override fun permissionSettings(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null))

    override fun install(apk: File): Outcome<Unit> {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            // SECURITY: the person always confirms. Android could let the installer of record update silently;
            // Nook never asks for that, so a compromised release channel cannot install without a visible prompt.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }
        val id = try {
            installer.createSession(params)
        } catch (e: IOException) {
            return failure(ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED, cause = e)
        } catch (e: IllegalStateException) {
            // Too many open sessions, or the installer is unavailable.
            return failure(ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED, cause = e)
        } catch (e: SecurityException) {
            return failure(ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED, cause = e)
        }
        return try {
            writeAndCommit(id, apk)
            success(Unit)
        } catch (e: IOException) {
            // Never leave a half-written session behind.
            abandon(id)
            failure(ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED, cause = e)
        } catch (e: SecurityException) {
            abandon(id)
            failure(ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED, cause = e)
        } catch (e: IllegalStateException) {
            // The session was closed or abandoned underneath us.
            abandon(id)
            failure(ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED, cause = e)
        } catch (e: IllegalArgumentException) {
            abandon(id)
            failure(ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED, cause = e)
        }
    }

    /** Streams the verified file into the session and commits it; the result arrives at [UpdateInstallReceiver]. */
    private fun writeAndCommit(id: Int, apk: File) {
        installer.openSession(id).use { session ->
            FileInputStream(apk).use { input ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    input.copyTo(out, BUFFER_BYTES)
                    session.fsync(out)
                }
            }
            session.commit(statusReceiver(id).intentSender)
        }
    }

    override fun abandonStaleSessions() {
        installer.mySessions.filter { it.appPackageName == context.packageName }.forEach { abandon(it.sessionId) }
    }

    private fun abandon(id: Int) {
        try {
            installer.abandonSession(id)
        } catch (_: SecurityException) {
            // Already finished or not ours any more: nothing to clean up.
        } catch (_: IllegalStateException) {
            // Already committed or abandoned.
        }
    }

    private fun statusReceiver(sessionId: Int): PendingIntent {
        // SECURITY: explicit component and package, so the intent cannot be redirected to another app. MUTABLE is
        // required because the installer adds the status extras; an explicit intent keeps that safe.
        val intent = Intent(context, UpdateInstallReceiver::class.java).setPackage(context.packageName)
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, sessionId, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
    }
}

/**
 * Carries installer results from the receiver to the state machine; bounded, drops when nobody listens. One per
 * process, because Android creates the receiver itself and there is one updater.
 */
internal object InstallStatusBus {
    private val events = MutableSharedFlow<InstallStatus>(extraBufferCapacity = CAPACITY)
    val statuses: SharedFlow<InstallStatus> = events.asSharedFlow()

    fun post(status: InstallStatus) {
        events.tryEmit(status)
    }

    private const val CAPACITY = 8
}

/** Not exported: only Nook's own PendingIntent, handed to PackageInstaller, can reach it. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        InstallStatusBus.post(statusOf(intent))
    }

    internal companion object {
        fun statusOf(intent: Intent): InstallStatus =
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION ->
                    confirmIntent(intent)?.let { InstallStatus.NeedsConfirmation(it) } ?: InstallStatus.Failure(status)
                PackageInstaller.STATUS_SUCCESS -> InstallStatus.Success
                PackageInstaller.STATUS_FAILURE_ABORTED -> InstallStatus.Aborted
                else -> InstallStatus.Failure(status)
            }

        /**
         * Android's own confirmation screen. Defence in depth: only the installer's confirm actions are accepted, and
         * URI-permission grant flags are cleared, so even a malformed status cannot make Nook start an arbitrary
         * activity or grant access to its files.
         */
        private fun confirmIntent(intent: Intent): Intent? {
            val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            } ?: return null
            if (confirm.action !in CONFIRM_ACTIONS) return null
            confirm.flags = confirm.flags and GRANT_FLAGS.inv()
            confirm.clipData = null
            return confirm
        }

        private val CONFIRM_ACTIONS = setOf(
            "android.content.pm.action.CONFIRM_INSTALL",
            "android.content.pm.action.CONFIRM_PERMISSIONS",
        )
        private const val GRANT_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    }
}

/** Typed failure for an installer status code (the status message is free text and never kept). */
internal fun installFailure(status: Int) = nook.core.common.error.NookError(
    ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED,
    SafeContext.Builder().int("status", status).build(),
)
