package nook.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency

/**
 * Root project gates and the single "verify" task that runs every milestone gate:
 * build debug and release, unit tests, lint, Detekt with formatting, manifest hardening, forbidden dependencies,
 * module boundaries, hard-coded endpoints and asset licenses. Dependency checksums are verified on every resolution
 * through gradle/verification-metadata.xml.
 */
class RootConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        val boundaries = tasks.register("checkModuleBoundaries", ModuleBoundaryTask::class.java) {
            group = "verification"
            description = "Fails when a feature imports another feature or a core module imports a feature."
            edges.set(provider { collectProjectEdges() })
            report.set(layout.buildDirectory.file("reports/nook/module-boundaries.txt"))
        }

        val endpoints = tasks.register("checkHardcodedEndpoints", HardcodedEndpointTask::class.java) {
            group = "verification"
            description = "Fails when production sources contain a host name outside the egress allowlist."
            sources.from(
                fileTree(rootDir) {
                    // Every shipped source set (main, debug, release, flavors) plus build scripts and text resources.
                    TEXT_EXTENSIONS.forEach { ext ->
                        include("app/src/**/*.$ext", "core/*/src/**/*.$ext", "feature/*/src/**/*.$ext")
                    }
                    include("*.gradle.kts", "gradle.properties", "app/*.gradle.kts", "app/*.pro")
                    include("core/*/*.gradle.kts", "core/*/*.pro", "feature/*/*.gradle.kts", "feature/*/*.pro")
                    // Convention plugins can inject build config fields and resources into every module.
                    include("build-logic/convention/src/main/**/*.kt", "build-logic/*.kts", "build-logic/*/*.kts")
                    // Tests are not shipped and legitimately name example and denied hosts.
                    exclude("**/src/test/**", "**/src/androidTest/**", "**/src/testFixtures/**", "**/build/**")
                    // Bundled licence texts are displayed, never fetched; they cite the licence authors' sites.
                    exclude("**/assets/licenses/**")
                },
            )
            allowList.set(layout.projectDirectory.file("config/egress/allowlist.txt"))
            topLevelDomains.set(layout.projectDirectory.file("config/egress/iana-tlds.txt"))
            nonHostLiterals.set(layout.projectDirectory.file("config/egress/non-host-literals.txt"))
            report.set(layout.buildDirectory.file("reports/nook/hardcoded-endpoints.txt"))
        }

        val forbiddenApis = tasks.register("checkForbiddenApis", ForbiddenApiTask::class.java) {
            group = "verification"
            description = "Fails on banned calls and APIs (logging, blocking, raw networking) in shipped sources."
            sources.from(
                fileTree(rootDir) {
                    include("app/src/**/*.kt", "core/*/src/**/*.kt", "feature/*/src/**/*.kt")
                    include("app/src/**/*.java", "core/*/src/**/*.java", "feature/*/src/**/*.java")
                    exclude("**/src/test/**", "**/src/androidTest/**", "**/src/testFixtures/**", "**/build/**")
                },
            )
            rootPath.set(rootDir.absolutePath)
            rules.set(layout.projectDirectory.file("config/forbidden-apis.txt"))
            report.set(layout.buildDirectory.file("reports/nook/forbidden-apis.txt"))
        }

        val assetsRoot = layout.projectDirectory.dir("core/assets/src/main")
        val licenses = tasks.register("verifyAssetLicenses", AssetLicenseTask::class.java) {
            group = "verification"
            description = "Fails when a shipped asset lacks an approved license entry or a budget is exceeded."
            val tree = fileTree(assetsRoot) {
                include("res/font/**", "res/raw/**", "res/drawable*/**", "res/mipmap*/**", "assets/**")
            }
            assetFiles.from(tree)
            assetRelativePaths.set(
                provider { tree.files.map { it.relativeTo(assetsRoot.asFile).invariantSeparatorsPath }.sorted() },
            )
            licenseManifest.set(layout.projectDirectory.file("assets/LICENSES.tsv"))
            report.set(layout.buildDirectory.file("reports/nook/asset-licenses.txt"))
        }

        registerCoverageSummary()

        // CI's "Unit tests" check (ADR-056): every module's JVM unit tests, without lint or the release build.
        tasks.register("unitTest") {
            group = "verification"
            description = "Runs the JVM unit tests of every module."
            dependsOn(subprojects.filter { it.buildFile.exists() }.map { "${it.path}:nookUnitTest" })
        }

        tasks.register("verify") {
            group = "verification"
            description = "The milestone gate: every build, test, lint, static analysis and policy check."
            dependsOn(boundaries, endpoints, licenses, forbiddenApis)
            dependsOn(":app:assembleDebug", ":app:assembleRelease")
            // Container projects such as ":core" have no build file and no gates.
            dependsOn(subprojects.filter { it.buildFile.exists() }.map { "${it.path}:nookVerify" })
        }
    }

    /** Every declared project dependency in every configuration (api, implementation, ksp, test, *Only, ...). */
    private fun Project.collectProjectEdges(): List<String> = subprojects.flatMap { project ->
        project.configurations.flatMap { configuration ->
            configuration.dependencies.withType(ProjectDependency::class.java)
                .filter { it.path != project.path } // AGP wires a module's own test variants to itself.
                .map { "${project.path}->${it.path}" }
        }
    }.distinct().sorted()

    private companion object {
        val TEXT_EXTENSIONS = listOf("kt", "kts", "java", "xml", "json", "txt", "properties", "pro", "html", "js")
    }
}
