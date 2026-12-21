package nook.buildlogic

import com.android.build.api.dsl.CommonExtension
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.configure
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/*
 * Unit-test coverage (ADR-053, TEST_REPORT F7), opt-in with `-Pnook.coverage` so the normal build never resolves
 * or runs the JaCoCo agent. JaCoCo is a test-time tool: it is never on a shipped classpath, which the release
 * dependency allowlist keeps checking. Targets are in TESTING_STRATEGY.md; the summary reports, it does not gate.
 */

internal const val COVERAGE_PROPERTY = "nook.coverage"

/** Per-module task name the root `coverageReport` collects. */
internal const val MODULE_COVERAGE_TASK = "nookCoverage"

private fun Project.hasUnitTests(): Boolean = file("src/test").exists()

internal fun Project.coverageRequested(): Boolean = providers.gradleProperty(COVERAGE_PROPERTY).isPresent

private fun Project.jacocoVersion(): String = libs.findVersion("jacoco").orElseThrow {
    IllegalStateException("Missing version 'jacoco' in gradle/libs.versions.toml")
}.requiredVersion

/** Pure Kotlin modules: the Gradle JaCoCo plugin on the `test` task. */
internal fun Project.configureJvmCoverage() {
    if (!coverageRequested()) return
    pluginManager.apply("jacoco")
    extensions.configure<JacocoPluginExtension> { toolVersion = jacocoVersion() }
    val report = tasks.named("jacocoTestReport", JacocoReport::class.java) {
        dependsOn("test")
        reports {
            xml.required.set(true)
            html.required.set(true)
        }
    }
    tasks.register(MODULE_COVERAGE_TASK) { dependsOn(report) }
}

/** Android modules: AGP's own JaCoCo instrumentation of the debug unit tests. */
internal fun Project.configureAndroidCoverage(extension: CommonExtension) {
    if (!coverageRequested()) return
    // AGP fails the report when no unit test ran; such modules are listed as untested by the summary instead.
    if (!hasUnitTests()) {
        tasks.register(MODULE_COVERAGE_TASK)
        return
    }
    extension.testCoverage.jacocoVersion = jacocoVersion()
    extension.buildTypes.configureEach { if (name == "debug") enableUnitTestCoverage = true }
    tasks.register(MODULE_COVERAGE_TASK) { dependsOn("createDebugUnitTestCoverageReport") }
}

/**
 * Collects the JaCoCo XML reports into one Markdown table (line and branch coverage per module). O(report size).
 * The XML is JaCoCo's own build output; external DTDs and entities are still refused (OWASP XXE prevention).
 */
abstract class CoverageSummaryTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val reports: ConfigurableFileCollection

    @get:org.gradle.api.tasks.Input
    abstract val rootPath: org.gradle.api.provider.Property<String>

    /** Modules with no unit tests at all: shown as such, never as 0 %, so the gap stays visible. */
    @get:org.gradle.api.tasks.Input
    abstract val untested: org.gradle.api.provider.ListProperty<String>

    @get:OutputFile
    abstract val summary: RegularFileProperty

    @TaskAction
    fun summarize() {
        val root = File(rootPath.get())
        val rows = reports.files.sortedBy { it.path }.map { file ->
            val module = file.relativeTo(root).invariantSeparatorsPath.substringBefore("/build/").replace('/', ':')
            val counters = counters(file)
            Triple(":$module", counters["LINE"], counters["BRANCH"])
        }
        val text = buildString {
            appendLine("# Unit-test coverage (JaCoCo)")
            appendLine()
            appendLine("| Module | Lines | Branches |")
            appendLine("|---|---|---|")
            rows.forEach { (module, line, branch) -> appendLine("| $module | ${percent(line)} | ${percent(branch)} |") }
            untested.get().sorted().forEach { appendLine("| $it | no unit tests | no unit tests |") }
        }
        summary.get().asFile.apply { parentFile.mkdirs() }.writeText(text)
        logger.lifecycle(text)
    }

    /** The report-level counters only (direct children of <report>), as covered to total. */
    private fun counters(file: File): Map<String, Pair<Long, Long>> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isExpandEntityReferences = false
        }
        val report = factory.newDocumentBuilder().parse(file).documentElement
        val children = report.childNodes
        return (0 until children.length).mapNotNull { children.item(it) as? Element }
            .filter { it.tagName == "counter" }
            .associate { counter ->
                val missed = counter.getAttribute("missed").toLong()
                val covered = counter.getAttribute("covered").toLong()
                counter.getAttribute("type") to (covered to covered + missed)
            }
    }

    private fun percent(value: Pair<Long, Long>?): String {
        if (value == null || value.second == 0L) return "n/a"
        val (covered, total) = value
        return "%.1f %% (%d/%d)".format(java.util.Locale.ROOT, covered * PERCENT / total, covered, total)
    }

    private companion object {
        const val PERCENT = 100.0
    }
}

/** Root task: runs every module's coverage task, then writes build/reports/nook/coverage.md. */
internal fun Project.registerCoverageSummary() {
    if (!coverageRequested()) return
    tasks.register("coverageReport", CoverageSummaryTask::class.java) {
        group = "verification"
        description = "Unit-test coverage per module (run with -P$COVERAGE_PROPERTY)."
        dependsOn(subprojects.filter { it.buildFile.exists() }.map { "${it.path}:$MODULE_COVERAGE_TASK" })
        rootPath.set(rootDir.absolutePath)
        untested.set(
            subprojects.filter { it.buildFile.exists() && !it.hasUnitTests() }.map { it.path },
        )
        reports.from(
            fileTree(rootDir) {
                include("**/build/reports/jacoco/test/jacocoTestReport.xml", "**/build/reports/coverage/test/debug/report.xml")
                exclude("build-logic/**")
            },
        )
        summary.set(layout.buildDirectory.file("reports/nook/coverage.md"))
    }
}
