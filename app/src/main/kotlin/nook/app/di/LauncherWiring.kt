package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.app.BuildConfig
import nook.app.MainActivity
import nook.feature.lock.LauncherAliases
import nook.feature.settings.ReleaseSigner

/**
 * ADR-112: the app owns the manifest, so it tells feature:lock the names of the two launcher aliases of MainActivity
 * (AndroidManifest.xml; LauncherManifestTest pins them), and tells feature:settings the official signer's pinned
 * certificate SHA-256 (config/release/signing-cert-sha256.txt, through BuildConfig) for Settings > About.
 */
@Module
@InstallIn(SingletonComponent::class)
object LauncherWiring {
    @Provides
    fun launcherAliases(): LauncherAliases {
        val pkg = MainActivity::class.java.name.substringBeforeLast('.')
        return LauncherAliases(standard = "$pkg.Launcher", discreet = "$pkg.DiscreetLauncher")
    }

    @Provides
    fun releaseSigner(): ReleaseSigner = ReleaseSigner(pinnedSha256 = BuildConfig.SIGNING_CERT_SHA256)
}
