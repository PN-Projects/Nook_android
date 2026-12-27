package nook.feature.settings

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import nook.core.common.platform.DispatcherProvider
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import java.security.MessageDigest
import javax.inject.Inject

/** The official release signer's certificate SHA-256 (lowercase hex, or empty), supplied by the app (ADR-112). */
data class ReleaseSigner(val pinnedSha256: String)

/** Whether the running copy carries the official release signer (ADR-112). */
enum class SignerCheck {
    /** Signed by the pinned official certificate. */
    Official,

    /** Signed by another certificate: a debug or self-built copy, or one that is not Nook's. */
    Other,

    /** This build carries no pinned fingerprint to compare with. */
    NoPin,

    /** Android did not tell Nook its own signer. */
    Unknown,
}

/** What Settings > About shows (ADR-112). [fingerprints]: the current signers' SHA-256, lowercase hex, sorted. */
data class AboutInfo(val fingerprints: List<String>, val check: SignerCheck)

/** Pure helpers for the About section (ADR-112). O(n) in the hex length. */
object SignerFingerprint {
    private val SHA256 = Regex("[0-9a-f]{64}")
    private const val GROUP = 4

    /**
     * [signers] are the certificates signing the running copy now (null if Android would not say). Official only when
     * the pin is a well-formed SHA-256 and it is the one and only signer: the release pipeline signs with exactly one
     * key, so a copy with several signers is never an official build. Anything malformed fails closed.
     */
    fun check(signers: Set<String>?, pinnedSha256: String): SignerCheck = when {
        signers.isNullOrEmpty() -> SignerCheck.Unknown
        !SHA256.matches(pinnedSha256) -> SignerCheck.NoPin
        signers == setOf(pinnedSha256) -> SignerCheck.Official
        else -> SignerCheck.Other
    }

    fun about(signers: Set<String>?, pinnedSha256: String): AboutInfo =
        AboutInfo(signers.orEmpty().sorted(), check(signers, pinnedSha256))

    /** "c5616f5d3a5c..." as "c561 6f5d 3a5c ...": the same lowercase hex apksigner prints, in groups of four. */
    fun grouped(hex: String): String = hex.chunked(GROUP).joinToString(" ")

    /** SHA-256 of a certificate's DER encoding, lowercase hex, as apksigner's "certificate SHA-256 digest". */
    fun sha256(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
}

/**
 * Reads the certificates signing the installed copy of this app through PackageManager: the APK contents signers, or
 * with APK Signature Scheme v3 rotation the newest certificate of the lineage. Any failure gives null (shown as
 * "couldn't read"), never a guess. One binder call; run off the main thread.
 */
class InstalledSigners @Inject constructor(@ApplicationContext private val context: Context) {
    // Whatever PackageManager throws for its own package must give "couldn't read", never crash Settings.
    @Suppress("TooGenericExceptionCaught")
    fun read(): Set<String>? = try {
        signers(info(context.packageManager, context.packageName))?.map { SignerFingerprint.sha256(it.toByteArray()) }
            ?.toSet()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    @Suppress("DEPRECATION")
    private fun info(pm: PackageManager, name: String): PackageInfo {
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(name, PackageManager.PackageInfoFlags.of(flag.toLong()))
        } else {
            pm.getPackageInfo(name, flag)
        }
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): List<Signature>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return info.signatures?.toList()
        val signing = info.signingInfo ?: return null
        if (signing.hasMultipleSigners()) return signing.apkContentsSigners?.toList()
        // The history is oldest first; its last entry is the certificate signing now.
        return signing.signingCertificateHistory?.lastOrNull()?.let(::listOf)
    }
}

/** Settings > About's state: read once, off the main thread (ADR-112). */
@HiltViewModel
class AboutViewModel @Inject constructor(
    signers: InstalledSigners,
    signer: ReleaseSigner,
    dispatchers: DispatcherProvider,
) : ViewModel() {
    val about: StateFlow<AboutInfo?> = flow {
        emit(SignerFingerprint.about(signers.read(), signer.pinnedSha256))
    }.flowOn(dispatchers.io)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
}

/**
 * Settings > About (threat model section 5: "release APK signature fingerprint shown in Settings"; ADR-112): the
 * signing certificate of the copy that is running and whether it is the official one. Plain text the person can
 * compare with docs/INSTALL.md and SECURITY.md. A copy that is not Nook's could show anything here, so the footer
 * points to the check before installing.
 */
@Composable
fun AboutSection(viewModel: AboutViewModel) {
    val about by viewModel.about.collectAsStateWithLifecycle()
    NookGroup(
        header = stringResource(R.string.settings_about_section),
        footer = stringResource(R.string.settings_about_footer),
    ) {
        val info = about
        val fingerprint = info?.fingerprints?.joinToString("\n") { SignerFingerprint.grouped(it) }
        NookListRow(
            title = stringResource(R.string.settings_about_signer),
            supporting = fingerprint?.takeIf { it.isNotEmpty() } ?: stringResource(R.string.settings_about_reading),
            icon = NookIcons.Shield,
        )
        if (info != null) {
            val official = info.check == SignerCheck.Official
            NookListRow(
                title = stringResource(checkText(info.check)),
                icon = if (official) NookIcons.CheckCircle else NookIcons.Info,
                iconTint = if (official) Nook.colors.success else Nook.colors.textPrimary,
            )
        }
    }
}

internal fun checkText(check: SignerCheck): Int = when (check) {
    SignerCheck.Official -> R.string.settings_about_official
    SignerCheck.Other -> R.string.settings_about_other
    SignerCheck.NoPin -> R.string.settings_about_no_pin
    SignerCheck.Unknown -> R.string.settings_about_unknown
}
