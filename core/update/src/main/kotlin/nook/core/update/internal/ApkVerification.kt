package nook.core.update.internal

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import nook.core.common.error.ErrorCode
import nook.core.common.error.NookError
import nook.core.common.error.SafeContext
import java.io.File
import java.security.MessageDigest

/** [signers]: every certificate, including rotated past ones; [currentSigners]: the ones signing now. SHA-256 hex. */
internal data class ApkIdentity(
    val packageName: String,
    val versionCode: Long,
    val signers: Set<String>,
    val currentSigners: Set<String>,
)

internal interface ApkInspector {
    fun inspect(apk: File): ApkIdentity?

    fun installed(): ApkIdentity?
}

/**
 * SECURITY: the identity rules applied before an APK reaches Android's installer, after its SHA-256 matched the
 * manifest. Pure, so every branch is unit-tested. Android enforces the same-signer rule again at install time;
 * checking here first gives a clear message and never hands a foreign APK to the installer.
 */
internal object ApkVerification {
    enum class Reason { Unreadable, Package, Version, InstalledUnreadable, Unsigned }

    /** Null when the APK may go to the installer. The signer rule allows APK Signature Scheme v3 key rotation. O(s). */
    fun check(apk: ApkIdentity?, installed: ApkIdentity?, packageName: String, versionCode: Int): NookError? = when {
        apk == null -> refused(Reason.Unreadable)
        apk.packageName != packageName -> refused(Reason.Package)
        apk.versionCode != versionCode.toLong() -> refused(Reason.Version)
        installed == null || installed.currentSigners.isEmpty() -> refused(Reason.InstalledUnreadable)
        apk.currentSigners.isEmpty() -> refused(Reason.Unsigned)
        // Not a bad download: this copy is not an official build, so retrying cannot help.
        !apk.signers.containsAll(installed.currentSigners) -> NookError(ErrorCode.PLATFORM_UPDATE_SIGNER_MISMATCH)
        else -> null
    }

    private fun refused(reason: Reason) = NookError(
        ErrorCode.PLATFORM_UPDATE_VERIFICATION_FAILED,
        SafeContext.Builder().enum("apk", reason).build(),
    )
}

/** Reads package name, version code and signing certificates through PackageManager. Any failure gives null. */
internal class AndroidApkInspector(private val pm: PackageManager, private val packageName: String) : ApkInspector {
    @Suppress("DEPRECATION")
    private val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        PackageManager.GET_SIGNATURES
    }

    override fun inspect(apk: File): ApkIdentity? = readOrNull { archiveInfo(apk.absolutePath)?.let(::identityOf) }

    override fun installed(): ApkIdentity? = readOrNull { identityOf(installedInfo()) }

    // The archive parser reads downloaded bytes inside Nook's process; whatever it throws on a malformed file must
    // fail verification (closed), never crash the app. Reached only after the size and SHA-256 matched the manifest.
    @Suppress("TooGenericExceptionCaught")
    private inline fun readOrNull(block: () -> ApkIdentity?): ApkIdentity? = try {
        block()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun archiveInfo(path: String): PackageInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flag.toLong()))
    } else {
        @Suppress("DEPRECATION")
        pm.getPackageArchiveInfo(path, flag)
    }

    private fun installedInfo(): PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flag.toLong()))
    } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(packageName, flag)
    }

    private fun identityOf(info: PackageInfo): ApkIdentity {
        val (all, current) = signersOf(info)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        return ApkIdentity(info.packageName, code, all.map(::sha256).toSet(), current.map(::sha256).toSet())
    }

    private fun signersOf(info: PackageInfo): Pair<List<Signature>, List<Signature>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            val signatures = info.signatures.orEmpty().toList()
            return signatures to signatures
        }
        val signing = info.signingInfo ?: return emptyList<Signature>() to emptyList()
        if (signing.hasMultipleSigners()) {
            val signers = signing.apkContentsSigners.orEmpty().toList()
            return signers to signers
        }
        // The history is oldest first; its last entry is the certificate signing now.
        val history = signing.signingCertificateHistory.orEmpty().toList()
        return history to listOfNotNull(history.lastOrNull())
    }

    private fun sha256(signature: Signature): String =
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
}
