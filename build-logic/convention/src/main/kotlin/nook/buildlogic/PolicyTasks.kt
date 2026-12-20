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
 * Release dependency policy (CLAUDE.md rule 1, threat model checklist item 10). Two layers:
 * 1. Allowlist: every module on the release runtime classpath must be listed (group:module, no version; versions are
 *    pinned by the catalog and checksums by gradle/verification-metadata.xml) in config/dependencies/allowlist.txt,
 *    which is reviewed together with ADR-011. A new transitive dependency therefore fails the build until reviewed.
 * 2. Denylist: tracking, crash-reporting, Play Services and ads groups are rejected even if someone allow-lists them.
 */
@CacheableTask
abstract class ForbiddenDependencyTask : DefaultTask() {
    @get:Input
    abstract val resolvedComponents: ListProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val allowList: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val allowed = allowList.get().asFile.readLines().map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }.toSet()
        val modules = resolvedComponents.get().map { it.substringBeforeLast(':') }.distinct().sorted()
        val forbidden = modules.filter { module -> FORBIDDEN_PREFIXES.any { module.startsWith(it) } }
        val unlisted = modules.filterNot { it in allowed }
        val violations = forbidden.map { "forbidden: $it" } + unlisted.map { "not in allowlist: $it" }
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(
            if (violations.isEmpty()) "PASSED\nmodules=${modules.size}\n" else "FAILED\n" + violations.joinToString("\n"),
        )
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Release dependency policy failed (config/dependencies/allowlist.txt):\n - " +
                    violations.joinToString("\n - "),
            )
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
            "org.acra",
            "com.huawei.hms",
            "com.huawei.agconnect",
            "io.opentelemetry",
            "com.newrelic",
            "com.datadoghq",
            "com.microsoft.appcenter",
            "com.google.android.recaptcha",
            "com.google.android.ump",
            "com.yandex",
            "com.flurry",
            "com.kochava",
            "io.embrace",
            "com.heapanalytics",
            "com.posthog",
            "com.smartlook",
            "io.bitdrift",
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
 * Static half of the egress allowlist test (SECURITY_AND_THREAT_MODEL.md section 7): any host name, IP literal or URL
 * host in shipped sources must appear in config/egress/allowlist.txt.
 *
 * Detection: Kotlin, Java and Gradle files are scanned inside string literals (including the fragments around
 * templates, so `"${'$'}{x}.evil.com"` is caught); XML and other text resources are scanned whole. A host is any
 * dotted name whose last label is a real top-level domain from the IANA root zone list (config/egress/iana-tlds.txt),
 * which also catches hosts after `?`, `#` or `user@`. IPv4 and bracketed IPv6 literals are always violations.
 *
 * Residual risk: names assembled at runtime from non-literal parts cannot be found statically; the runtime
 * EgressPolicy gate and the instrumented zero-egress test cover that case.
 */
@CacheableTask
abstract class HardcodedEndpointTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val allowList: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val topLevelDomains: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val nonHostLiterals: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val allowed = readList(allowList.get().asFile).map { it.lowercase() }.toSet()
        val ignored = readList(nonHostLiterals.get().asFile).map { it.lowercase() }.toSet()
        val tlds = readList(topLevelDomains.get().asFile).map { it.lowercase() }.toSet()
        if (tlds.size < MIN_TLD_COUNT) throw GradleException("TLD list looks truncated: ${tlds.size} entries")

        val violations = mutableListOf<String>()
        sources.files.filter { it.isFile }.sortedBy { it.path }.forEach { file ->
            val text = scannable(file)
            val regions = if (file.extension in CODE_EXTENSIONS) STRING_LITERAL.findAll(text).map { it.range } else {
                sequenceOf(text.indices)
            }
            regions.forEach { range ->
                val fragment = text.substring(range)
                val line = { offset: Int -> text.substring(0, range.first + offset).count { it == '\n' } + 1 }
                HOST.findAll(fragment).forEach { match ->
                    val host = match.value.lowercase().trimEnd('.')
                    val isHost = host.substringAfterLast('.') in tlds
                    if (isHost && host !in allowed && host !in ignored && !isIgnoredSuffix(host)) {
                        violations += "${file.name}:${line(match.range.first)}: host $host"
                    }
                }
                (IPV4.findAll(fragment) + IPV6_URL.findAll(fragment)).forEach { match ->
                    if (match.value.lowercase() !in allowed && match.value !in ignored) {
                        violations += "${file.name}:${line(match.range.first)}: IP literal ${match.value}"
                    }
                }
            }
        }
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(
            if (violations.isEmpty()) "PASSED\nfiles=${sources.files.size}\n" else "FAILED\n" + violations.joinToString("\n"),
        )
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Host names or IP literals outside config/egress/allowlist.txt " +
                    "(identifiers go in non-host-literals.txt with a reason):\n - " + violations.joinToString("\n - "),
            )
        }
    }

    /**
     * The parts of [file] that can carry an endpoint, with everything else blanked (newlines kept, so line numbers
     * stay right): string templates in code, comments in XML and R8 rules, and keys in properties files.
     */
    private fun scannable(file: java.io.File): String {
        val text = file.readText()
        val blank = { match: MatchResult -> match.value.map { if (it == '\n') '\n' else ' ' }.joinToString("") }
        return when (file.extension) {
            // Comments are blanked first, so example hosts in documentation are not reported.
            in CODE_EXTENSIONS -> TEMPLATE.replace(ForbiddenApiTask.blankCommentsAndStrings(text, keepStrings = true), blank)
            "xml", "html" -> XML_COMMENT.replace(text, blank)
            "pro" -> HASH_COMMENT.replace(text, blank)
            // java.util.Properties handles `key=value`, `key: value`, `key value` and continuation lines exactly as
            // Gradle reads them; only values are scanned (one per line; reported line numbers count entries, not file lines).
            "properties" -> java.util.Properties().apply { file.reader().use(::load) }
                .values.joinToString("\n") { it.toString() }
            else -> text
        }
    }

    private fun isIgnoredSuffix(host: String): Boolean =
        IGNORED_SUFFIXES.any { host == it || host.endsWith(".$it") }

    private fun readList(file: java.io.File): List<String> =
        file.readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }

    private companion object {
        const val MIN_TLD_COUNT = 1000
        val CODE_EXTENSIONS = setOf("kt", "kts", "java")
        val TEMPLATE = Regex("""\$\{[^}\n]*}""")
        val XML_COMMENT = Regex("""<!--[\s\S]*?-->""")
        val HASH_COMMENT = Regex("""#[^\n]*""")

        /** Kotlin raw strings first, then ordinary strings with escapes; char literals cannot hold a host. */
        val STRING_LITERAL = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\"")

        /** Dotted name; the last label is checked against the IANA list. Underscores are not part of a host. */
        val HOST = Regex("""(?<![A-Za-z0-9_-])(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+(?:[A-Za-z]{2,63}|[Xx][Nn]--[A-Za-z0-9-]{1,59})(?![A-Za-z0-9_-])""")
        val IPV4 = Regex("""(?<![0-9.])(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?![0-9.])""")
        val IPV6_URL = Regex("""\[[0-9A-Fa-f.]*:[0-9A-Fa-f:.]*]""")

        /** XML namespaces and tool schemas are identifiers, never contacted (matched on a dot boundary). */
        val IGNORED_SUFFIXES = listOf("schemas.android.com", "www.w3.org")
    }
}

/**
 * Forbidden API gate (CLAUDE.md rules 1 and 2, ENGINEERING_STANDARDS.md). Detekt 1.23 cannot type-resolve Kotlin 2.4
 * code, so its ForbiddenMethodCall rule is inactive; this syntactic scan enforces the bans instead. Comments and string
 * literals are blanked first (keeping line numbers), so fully qualified uses such as `java.net.Socket(...)` are found
 * and documentation that merely mentions an API is not. Cost: O(total source size).
 */
@CacheableTask
abstract class ForbiddenApiTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val rootPath: org.gradle.api.provider.Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val rules: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val parsed = rules.get().asFile.readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line ->
                val cells = line.split('\t')
                if (cells.size != RULE_CELLS) throw GradleException("Malformed forbidden API rule: $line")
                Rule(Regex(cells[0]), cells[1], cells[2].split(',').map { it.trim() }.filter { it != "-" && it.isNotEmpty() })
            }
        val root = java.io.File(rootPath.get())
        val violations = mutableListOf<String>()
        sources.files.filter { it.isFile }.sortedBy { it.path }.forEach { file ->
            val relative = file.relativeTo(root).invariantSeparatorsPath
            val code = blankCommentsAndStrings(file.readText())
            parsed.filter { rule -> rule.exemptPrefixes.none { relative.startsWith(it) } }.forEach { rule ->
                rule.pattern.findAll(code).forEach { match ->
                    val line = code.substring(0, match.range.first).count { it == '\n' } + 1
                    violations += "$relative:$line: ${match.value.trim()} (${rule.reason})"
                }
            }
        }
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(
            if (violations.isEmpty()) "PASSED\nfiles=${sources.files.size}\n" else "FAILED\n" + violations.joinToString("\n"),
        )
        if (violations.isNotEmpty()) throw GradleException("Forbidden API use:\n - " + violations.joinToString("\n - "))
    }

    private data class Rule(val pattern: Regex, val reason: String, val exemptPrefixes: List<String>)

    internal companion object {
        const val RULE_CELLS = 3

        /**
         * Replaces comments and string or char literal contents with spaces, preserving newlines, but keeps the code
         * inside string templates (`${'$'}{...}`) visible so `"${'$'}{java.net.Socket(h, p)}"` is still found. O(n).
         */
        fun blankCommentsAndStrings(text: String, keepStrings: Boolean = false): String {
            val out = StringBuilder(text.length)
            var i = 0
            fun blankUntil(until: Int) {
                while (i < until && i < text.length) {
                    out.append(if (text[i] == '\n') '\n' else ' ')
                    i++
                }
            }
            while (i < text.length) {
                when {
                    text.startsWith("//", i) -> blankUntil(text.indexOf('\n', i).let { if (it < 0) text.length else it })
                    text.startsWith("/*", i) -> blankUntil(text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 })
                    text.startsWith(RAW_QUOTE, i) -> i = copyString(text, i, RAW_QUOTE, out, keepStrings)
                    text[i] == '"' -> i = copyString(text, i, "\"", out, keepStrings)
                    text[i] == '\'' && keepStrings -> endOfChar(text, i).let { end -> out.append(text, i, end); i = end }
                    text[i] == '\'' -> blankUntil(endOfChar(text, i))
                    else -> out.append(text[i++])
                }
            }
            return out.toString()
        }

        private const val RAW_QUOTE = "\"\"\""

        /**
         * Copies one string literal starting at [start] verbatim when [keep], otherwise blanks it with template blocks
         * copied as code. Returns the end.
         */
        private fun copyString(text: String, start: Int, quote: String, out: StringBuilder, keep: Boolean): Int {
            if (keep) {
                val end = endOfString(text, start, quote)
                out.append(text, start, end)
                return end
            }
            repeat(quote.length) { out.append(' ') }
            var j = start + quote.length
            val raw = quote == RAW_QUOTE
            while (j < text.length) {
                when {
                    text.startsWith(quote, j) -> {
                        repeat(quote.length) { out.append(' ') }
                        return j + quote.length
                    }
                    !raw && text[j] == '\n' -> return j // unterminated: let the main loop continue
                    !raw && text[j] == '\\' && j + 1 < text.length -> {
                        out.append("  ")
                        j += 2
                    }
                    text.startsWith("${'$'}{", j) -> {
                        out.append("  ")
                        j += 2
                        var depth = 1
                        while (j < text.length && depth > 0) {
                            when (text[j]) {
                                '{' -> depth++
                                '}' -> depth--
                            }
                            out.append(if (depth == 0) ' ' else text[j])
                            j++
                        }
                    }
                    else -> {
                        out.append(if (text[j] == '\n') '\n' else ' ')
                        j++
                    }
                }
            }
            return j
        }

        private fun endOfString(text: String, start: Int, quote: String): Int {
            var j = start + quote.length
            while (j < text.length) {
                when {
                    text.startsWith(quote, j) -> return j + quote.length
                    quote.length == 1 && text[j] == '\n' -> return j
                    quote.length == 1 && text[j] == '\\' -> j += 2
                    else -> j++
                }
            }
            return text.length
        }

        private fun endOfChar(text: String, start: Int): Int {
            var j = start + 1
            while (j < text.length && text[j] != '\'' && text[j] != '\n') j += if (text[j] == '\\') 2 else 1
            return minOf(j + 1, text.length)
        }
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
