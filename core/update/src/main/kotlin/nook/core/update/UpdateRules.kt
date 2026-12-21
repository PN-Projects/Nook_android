package nook.core.update

import nook.core.common.egress.EgressEndpoint
import nook.core.common.egress.EgressPolicy
import nook.core.common.egress.EgressPurpose
import nook.core.common.error.ErrorCode
import nook.core.common.error.SafeContext
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.success
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/*
 * Pure update rules (ADR-057): no Android, no I/O, total functions. They mirror the release contract that
 * tools/versioning/version.py and tools/release/make_manifest.py enforce in CI:
 *   tags vMAJOR.MINOR.PATCH, minor and patch 0..99, versionCode = 10000 * major + 100 * minor + patch,
 *   assets "<artifact>-<version>-<abi>.apk", and the plain-text manifest nook-update.txt.
 */

/** `MAJOR.MINOR.PATCH` with minor and patch 0..99, so [versionCode] is strictly increasing. */
data class ReleaseVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<ReleaseVersion> {
    init {
        require(major in 0..MAX_MAJOR && minor in 0..MAX_PART && patch in 0..MAX_PART) { "Invariant: version range" }
    }

    val versionCode: Int get() = major * MAJOR_STEP + minor * MINOR_STEP + patch

    override fun compareTo(other: ReleaseVersion): Int = versionCode.compareTo(other.versionCode)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        const val MAX_MAJOR = 2_000
        const val MAX_PART = 99
        private const val MAJOR_STEP = 10_000
        private const val MINOR_STEP = 100

        // ASCII digits only: \d would also accept other scripts' digits.
        private val PATTERN = Regex("""v?([0-9]{1,4})\.([0-9]{1,2})\.([0-9]{1,2})""")

        /** `1.4.2` or `v1.4.2`; anything else (suffixes, leading signs, out-of-range parts) is null. O(length). */
        fun parse(text: String): ReleaseVersion? {
            if (text.length > MAX_TEXT) return null
            val (a, b, c) = PATTERN.matchEntire(text)?.destructured ?: return null
            val major = a.toInt()
            return if (major <= MAX_MAJOR) ReleaseVersion(major, b.toInt(), c.toInt()) else null
        }

        private const val MAX_TEXT = 16
    }
}

/** One APK listed in the manifest. [fileName] is always exactly `<artifact>-<version>-<abi>.apk`. */
data class ManifestApk(val abi: String, val fileName: String, val sizeBytes: Long, val sha256: String)

/** A parsed `nook-update.txt`. */
data class UpdateManifest(val version: ReleaseVersion, val apks: List<ManifestApk>, val notes: List<String>) {
    /** The first of the phone's ABIs (in preference order) that the release ships, else a universal APK. O(a + n). */
    fun pickApk(supportedAbis: List<String>): ManifestApk? {
        val byAbi = apks.associateBy { it.abi }
        return supportedAbis.firstNotNullOfOrNull { byAbi[it] } ?: byAbi[UNIVERSAL_ABI]
    }

    companion object {
        const val UNIVERSAL_ABI = "universal"
    }
}

/**
 * Parser for the release manifest that CI publishes with every release (tools/release/make_manifest.py):
 *
 * ```
 * format=nook-update/1
 * version=0.1.3
 * apk=universal Nook-0.1.3-universal.apk 10704987 <64 lowercase hex>
 * note=Pairing shows when the phone is offline
 * ```
 *
 * Total: any input gives a manifest or a typed error, never an exception. Bounded: the caller reads at most
 * [MAX_BYTES]; lines, APK entries and notes are capped. The first line must name the format, so a different file
 * (an HTML error page, for example) is refused at once. Unknown keys are ignored, so later versions of the format
 * can add fields. Time O(n) in the text length.
 */
object UpdateManifestParser {
    const val FILE_NAME = "nook-update.txt"
    const val FORMAT = "nook-update/1"
    const val MAX_BYTES = 16 * 1024
    const val MAX_LINE_CHARS = 512
    const val MAX_APKS = 8
    const val MAX_NOTES = 8
    const val MAX_NOTE_CHARS = 200

    /** Largest APK the updater will download. Nook's release APK is about 11 MB; this leaves room, but is bounded. */
    const val MAX_APK_BYTES = 256L * 1024 * 1024

    private val ABI = Regex("[a-z0-9_-]{1,24}")
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val SIZE = Regex("[1-9][0-9]{0,11}")

    fun parse(text: String, artifactName: String): Outcome<UpdateManifest> {
        if (text.length > MAX_BYTES) return invalid(Reason.TooLarge)
        val lines = text.split('\n').map { it.removeSuffix("\r") }
        val first = lines.indexOfFirst { it.isNotBlank() }
        if (first < 0 || lines[first] != "format=$FORMAT") return invalid(Reason.Format)
        val fields = Fields()
        val refused = lines.asSequence().drop(first + 1).filter { it.isNotBlank() }.firstNotNullOfOrNull(fields::take)
        if (refused != null) return invalid(refused)
        val version = fields.version ?: return invalid(Reason.Version)
        val apks = fields.apks.mapNotNull { parseApk(it, version, artifactName) }
        val valid = apks.isNotEmpty() && apks.size == fields.apks.size && apks.distinctBy { it.abi }.size == apks.size
        return if (valid) success(UpdateManifest(version, apks, fields.notes)) else invalid(Reason.Apk)
    }

    /** Collects one manifest's fields; [take] returns why a line makes the whole manifest invalid, or null. */
    private class Fields {
        var version: ReleaseVersion? = null
        val apks = ArrayList<String>()
        val notes = ArrayList<String>()

        fun take(line: String): Reason? {
            if (line.length > MAX_LINE_CHARS) return Reason.LineTooLong
            val value = line.substringAfter('=')
            return when (line.substringBefore('=', missingDelimiterValue = "")) {
                "format" -> Reason.Format
                "version" -> if (version == null) {
                    version = ReleaseVersion.parse(value)
                    if (version == null) Reason.Version else null
                } else {
                    Reason.Version
                }
                "apk" -> if (apks.size < MAX_APKS) null.also { apks += value } else Reason.Apk
                "note" -> null.also { if (notes.size < MAX_NOTES) cleanNote(value)?.let(notes::add) }
                // Unknown keys (and lines without '=') are skipped: newer manifests may carry more fields.
                else -> null
            }
        }
    }

    /** `<abi> <file> <size> <sha256>`, single spaces, file name exactly as CI names it. */
    private fun parseApk(value: String, version: ReleaseVersion, artifactName: String): ManifestApk? {
        val parts = value.split(' ')
        if (parts.size != APK_FIELDS) return null
        val abi = parts[0]
        val file = parts[1]
        val size = parts[2]
        val hash = parts[APK_FIELDS - 1]
        val ok = ABI.matches(abi) && SIZE.matches(size) && SHA256.matches(hash) &&
            file == "$artifactName-$version-$abi.apk"
        val bytes = size.toLongOrNull()?.takeIf { it in 1..MAX_APK_BYTES }
        return if (ok && bytes != null) ManifestApk(abi, file, bytes, hash) else null
    }

    /**
     * Plain text only. A note is dropped when it contains a control character (Cc), an invisible format character
     * (Cf: bidirectional overrides, zero-width characters, the byte-order mark, tag characters), a line or paragraph
     * separator (Zl, Zp), a lone surrogate (Cs) or a private-use character (Co). tools/release/make_manifest.py
     * applies the same categories. Length is capped.
     */
    private fun cleanNote(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > MAX_NOTE_CHARS) return null
        val unsafe = text.codePoints().anyMatch { Character.getType(it).toByte() in UNSAFE_TYPES }
        return if (unsafe) null else text
    }

    private fun invalid(reason: Reason): Outcome<Nothing> =
        failure(ErrorCode.PLATFORM_UPDATE_CHECK_FAILED, SafeContext.Builder().enum("manifest", reason).build())

    /** Why a manifest was refused; content-free, safe to log. */
    enum class Reason { TooLarge, Format, LineTooLong, Version, Apk }

    private const val APK_FIELDS = 4
    private val UNSAFE_TYPES = setOf(
        Character.CONTROL,
        Character.FORMAT,
        Character.LINE_SEPARATOR,
        Character.PARAGRAPH_SEPARATOR,
        Character.SURROGATE,
        Character.PRIVATE_USE,
    )
}

/**
 * Where the updater may connect (ADR-057): HTTPS on the default port to github.com, which redirects release
 * downloads to GitHub's release-asset CDN. Exact host names only, no suffixes: user-content hosts on the same
 * domain (raw.githubusercontent.com and the like) are refused. The same names are the updater's entries in the
 * runtime [EgressPolicy] and in config/egress/allowlist.txt. If GitHub moves release assets to another host, checks
 * fail closed until a release adds it; the person can still update by hand from the releases page.
 */
object ReleaseHosts {
    private const val SITE = "github.com"
    private const val HTTPS_PORT = 443
    private val HOSTS = setOf(SITE, "release-assets.githubusercontent.com", "objects.githubusercontent.com")

    /** The updater's runtime egress entries (HTTPS port only). */
    val egressEndpoints: Set<EgressEndpoint> =
        HOSTS.mapTo(LinkedHashSet()) { EgressEndpoint(it, HTTPS_PORT, EgressPurpose.Update) }

    fun isAllowed(host: String): Boolean = host.lowercase(Locale.ROOT).trimEnd('.') in HOSTS

    /** `https://github.com/<repo>/releases/latest/download/<manifest>`: GitHub redirects it to the newest release. */
    fun manifestUrl(repo: String): String =
        "https://$SITE/$repo/releases/latest/download/${UpdateManifestParser.FILE_NAME}"

    /** Built by the app from validated parts, never taken from the manifest. */
    fun apkUrl(repo: String, version: ReleaseVersion, fileName: String): String =
        "https://$SITE/$repo/releases/download/v$version/$fileName"

    fun releasePageUrl(repo: String, version: ReleaseVersion): String = "https://$SITE/$repo/releases/tag/v$version"

    fun latestReleasePageUrl(repo: String): String = "https://$SITE/$repo/releases/latest"

    /** `owner/name` as GitHub allows it; checked once when the updater is built. */
    fun isValidRepo(repo: String): Boolean = REPO.matches(repo)

    private val REPO = Regex("[A-Za-z0-9-]{1,39}/[A-Za-z0-9._-]{1,100}")
}

/**
 * Redirect rule, applied to every hop by HttpsFetcher (automatic redirects are off). Total: a bad or missing
 * Location, a non-HTTPS scheme, credentials in the URL, a non-default port, a host outside [ReleaseHosts] or too
 * many hops all give null, and the fetch fails closed.
 */
object RedirectPolicy {
    const val MAX_REDIRECTS = 5

    fun check(uri: URI): URI? {
        val ok = uri.scheme.equals("https", ignoreCase = true) && uri.rawUserInfo == null &&
            (uri.port == -1 || uri.port == HTTPS_PORT) && uri.host?.let(ReleaseHosts::isAllowed) == true
        return if (ok) uri else null
    }

    fun next(current: URI, location: String?, hop: Int): URI? {
        if (location.isNullOrBlank() || location.length > MAX_LOCATION || hop >= MAX_REDIRECTS) return null
        val resolved = try {
            current.resolve(URI(location.trim()))
        } catch (_: URISyntaxException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return resolved?.let(::check)
    }

    fun parse(url: String): URI? = try {
        check(URI(url))
    } catch (_: URISyntaxException) {
        null
    }

    private const val HTTPS_PORT = 443
    private const val MAX_LOCATION = 4_096
}

/** When to check and how long "Later" lasts. */
object UpdatePolicy {
    /** At most one automatic check a day. */
    const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
    const val SNOOZE_MS = 3L * 24 * 60 * 60 * 1000

    /** Due when never checked, a day has passed, or the clock went backwards (so a bad clock never blocks checks). */
    fun isCheckDue(now: Long, lastCheck: Long, interval: Long = CHECK_INTERVAL_MS): Boolean =
        lastCheck <= 0 || now < lastCheck || now - lastCheck >= interval

    fun isSnoozed(version: String, snoozedVersion: String, snoozedUntil: Long, now: Long): Boolean =
        version == snoozedVersion && now < snoozedUntil
}

/** Lowercase hex SHA-256 comparison in constant time for equal lengths. */
internal fun sameDigest(a: String, b: String): Boolean =
    java.security.MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))
