package nook.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Fails when any forbidden library is on the release runtime classpath (CLAUDE.md rule 1, threat model checklist
 * item 10): analytics, crash reporters, Firebase, Play Services, ads and attribution SDKs.
 */
@CacheableTask
abstract class ForbiddenDependencyTask : DefaultTask() {
    @get:Input
    abstract val resolvedComponents: ListProperty<String>

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val offenders = resolvedComponents.get().filter { component ->
            FORBIDDEN_PREFIXES.any { component.startsWith(it) }
        }.distinct().sorted()
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(
            if (offenders.isEmpty()) "PASSED\ncomponents=${resolvedComponents.get().size}\n" else "FAILED\n$offenders\n",
        )
        if (offenders.isNotEmpty()) {
            throw GradleException("Forbidden dependencies on the release classpath:\n - " + offenders.joinToString("\n - "))
        }
    }

    companion object {
        val FORBIDDEN_PREFIXES = listOf(
            "com.google.firebase",
            "com.google.android.gms",
            "com.google.android.play",
            "com.google.android.datatransport",
            "com.google.mlkit",
            "com.crashlytics",
            "io.fabric",
            "io.sentry",
            "com.bugsnag",
            "com.instabug",
            "com.facebook",
            "com.appsflyer",
            "com.adjust",
            "com.branch",
            "io.branch",
            "com.mixpanel",
            "com.amplitude",
            "com.segment",
            "com.onesignal",
            "com.google.ads",
            "com.applovin",
            "com.unity3d.ads",
            "com.squareup.okhttp3:logging-interceptor",
        )
    }
}

/**
 * Enforces ARCHITECTURE.md section 3: features never depend on other features, core modules never depend on
 * features or the app, and only the app assembles features.
 */
@CacheableTask
abstract class ModuleBoundaryTask : DefaultTask() {
    /** Edges formatted as "from->to" using Gradle project paths. */
    @get:Input
    abstract val edges: ListProperty<String>

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val violations = edges.get().mapNotNull { edge ->
            val from = edge.substringBefore("->")
            val to = edge.substringAfter("->")
            when {
                from.startsWith(":feature:") && to.startsWith(":feature:") -> "feature imports feature: $edge"
                from.startsWith(":core:") && to.startsWith(":feature:") -> "core imports feature: $edge"
                from.startsWith(":core:") && to == ":app" -> "core imports app: $edge"
                from != ":app" && to.startsWith(":feature:") -> "only :app may depend on features: $edge"
                else -> null
            }
        }.distinct()
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(
            if (violations.isEmpty()) "PASSED\nedges=${edges.get().size}\n" else "FAILED\n" + violations.joinToString("\n"),
        )
        if (violations.isNotEmpty()) throw GradleException("Module boundary violations:\n - " + violations.joinToString("\n - "))
    }
}

/**
 * Static half of the egress allowlist test (SECURITY_AND_THREAT_MODEL.md section 7): any host name literal in
 * production sources must appear in config/egress/allowlist.txt. The runtime half is the EgressPolicy gate that every
 * network client must pass through, and Detekt's ForbiddenImport rule keeps raw socket and HTTP APIs out of features.
 */
@CacheableTask
abstract class HardcodedEndpointTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val allowList: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val allowed = allowList.get().asFile.readLines().map { it.substringBefore('#').trim().lowercase() }
            .filter { it.isNotEmpty() }.toSet()
        val violations = mutableListOf<String>()
        sources.files.filter { it.isFile }.forEach { file ->
            file.readLines().forEachIndexed { index, line ->
                HOST_IN_STRING.findAll(line).forEach { match ->
                    val host = match.groupValues[1].lowercase()
                    if (host !in allowed && IGNORED_HOSTS.none { host.endsWith(it) }) {
                        violations += "${file.name}:${index + 1}: $host"
                    }
                }
            }
        }
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(
            if (violations.isEmpty()) "PASSED\nfiles=${sources.files.size}\n" else "FAILED\n" + violations.joinToString("\n"),
        )
        if (violations.isNotEmpty()) {
            throw GradleException("Host names not in config/egress/allowlist.txt:\n - " + violations.joinToString("\n - "))
        }
    }

    private companion object {
        /** A quoted string containing something shaped like a host name with a public suffix. */
        val HOST_IN_STRING = Regex(
            """["'](?:[a-z][a-z0-9+.-]*://)?((?:[a-z0-9-]+\.)+(?:com|org|net|io|dev|app|cloud|me|co|info|xyz|ai))(?::\d+)?[/"']""",
            RegexOption.IGNORE_CASE,
        )

        /** XML namespaces and tool schemas are identifiers, never contacted. */
        val IGNORED_HOSTS = listOf("schemas.android.com", "www.w3.org")
    }
}

/**
 * Asset pipeline gate (COUPLE_UI_AND_ASSETS.md section 4 and 5, CLAUDE.md rule 14): every shipped asset has a license
 * entry with an approved license, every entry points at a real file, and the weight budgets hold.
 */
@CacheableTask
abstract class AssetLicenseTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val assetFiles: ConfigurableFileCollection

    @get:Input
    abstract val assetRelativePaths: ListProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val licenseManifest: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val entries = licenseManifest.get().asFile.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val cells = line.split('\t')
                if (cells.size < 3) throw GradleException("Malformed license line (need path<TAB>license<TAB>source): $line")
                cells[0] to cells[1]
            }.toMap()
        val violations = mutableListOf<String>()
        val shipped = assetRelativePaths.get().toSet()
        shipped.filterNot { it in entries }.forEach { violations += "asset without license entry: $it" }
        entries.keys.filterNot { it in shipped }.forEach { violations += "license entry without asset: $it" }
        entries.filterValues { it !in APPROVED_LICENSES }.forEach { (path, license) ->
            violations += "license not approved for $path: $license"
        }
        val totalBytes = assetFiles.files.sumOf { it.length() }
        val fontBytes = assetFiles.files.filter { it.parentFile.name == "font" }.sumOf { it.length() }
        if (totalBytes > TOTAL_BUDGET_BYTES) violations += "asset weight $totalBytes exceeds budget $TOTAL_BUDGET_BYTES"
        if (fontBytes > FONT_BUDGET_BYTES) violations += "font weight $fontBytes exceeds budget $FONT_BUDGET_BYTES"
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(
            if (violations.isEmpty()) {
                "PASSED\nassets=${shipped.size}\ntotalBytes=$totalBytes\nfontBytes=$fontBytes\n"
            } else {
                "FAILED\n" + violations.joinToString("\n")
            },
        )
        if (violations.isNotEmpty()) throw GradleException("Asset license check failed:\n - " + violations.joinToString("\n - "))
    }

    private companion object {
        val APPROVED_LICENSES = setOf("Original-Nook", "OFL-1.1", "CC0-1.0", "Apache-2.0", "MIT", "License-Text")
        const val TOTAL_BUDGET_BYTES = 8L * 1024 * 1024
        const val FONT_BUDGET_BYTES = 1_572_864L
    }
}
