package nook.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element
import java.io.File
import java.util.UUID
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Software bill of materials of the release APK (ADR-112, threat model section 5 "SBOM generated", section 14 item 4):
 * a CycloneDX 1.5 JSON document listing every external module on the release runtime classpath (plus the desugaring
 * library D8 compiles into the APK), its Maven package URL, the SHA-256 of its binary artifact as pinned in
 * gradle/verification-metadata.xml, and the dependency graph between them.
 *
 * Written by Nook's own task rather than the CycloneDX Gradle plugin: the plugin and its transitive libraries would
 * run inside the release build while the signing key is present (ADR-058), so every new build-time dependency is a
 * risk; this task uses only Gradle's own resolution result and the JDK. Licences are not listed: they are not in the
 * resolved graph, and config/dependencies/allowlist.txt with ADR-011 records them for review instead.
 *
 * The output is deterministic (sorted, no timestamp; the serial number is a name-based UUID of the content), so two
 * builds of the same commit give byte-identical SBOMs. O(V + E) for the graph, O(m) for the metadata file.
 */
@CacheableTask
abstract class CycloneDxSbomTask : DefaultTask() {
    /** Encoded graph from [sbomGraph]: `C g:n:v` per module, `D from to` per edge, `from` = [ROOT_REF] for the app. */
    @get:Input
    abstract val graph: ListProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val verificationMetadata: RegularFileProperty

    @get:Input
    abstract val applicationName: Property<String>

    @get:Input
    abstract val applicationVersion: Property<String>

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun write() {
        val decoded = SbomGraph.decode(graph.get())
        if (decoded.components.isEmpty()) throw GradleException("SBOM: the release runtime classpath resolved empty")
        val hashes = VerificationHashes.read(verificationMetadata.get().asFile)
        val json = CycloneDx.render(applicationName.get(), applicationVersion.get(), decoded, hashes)
        output.get().asFile.apply { parentFile.mkdirs() }.writeText(json, Charsets.UTF_8)
    }

    companion object {
        const val ROOT_REF = "@app"
    }
}

/** External modules ("g:n:v") and edges between them; [ROOT] edges start at the application itself. */
internal data class SbomGraph(val components: Set<String>, val edges: Map<String, Set<String>>) {
    companion object {
        const val ROOT = CycloneDxSbomTask.ROOT_REF

        /** Total: a line of an unknown shape fails the build (it can only come from a change to [sbomGraph]). */
        fun decode(lines: List<String>): SbomGraph {
            val components = sortedSetOf<String>()
            val edges = sortedMapOf<String, MutableSet<String>>()
            lines.forEach { line ->
                val parts = line.split(' ')
                when {
                    parts.size == 2 && parts[0] == "C" -> components += parts[1]
                    parts.size == 3 && parts[0] == "D" -> edges.getOrPut(parts[1]) { sortedSetOf() } += parts[2]
                    else -> throw GradleException("SBOM: malformed graph line '$line'")
                }
            }
            edges.values.flatten().forEach { target ->
                if (target !in components) throw GradleException("SBOM: edge to unknown module $target")
            }
            return SbomGraph(components, edges)
        }
    }
}

/**
 * Walks the resolved graph from [root] (the app's release runtime classpath) and encodes it for [CycloneDxSbomTask].
 * Project modules (core:*, feature:*) are part of the app, so they are looked through: the app depends on every
 * external module that one of its projects declares. Memoised per component, so O(V + E); a project cycle (which
 * Gradle refuses anyway) contributes nothing instead of recursing forever.
 */
internal fun sbomGraph(root: ResolvedComponentResult): List<String> {
    val memo = HashMap<ResolvedComponentResult, Set<ResolvedComponentResult>>()
    val inProgress = HashSet<ResolvedComponentResult>()

    fun externalChildren(component: ResolvedComponentResult): Set<ResolvedComponentResult> {
        memo[component]?.let { return it }
        if (!inProgress.add(component)) return emptySet()
        val out = LinkedHashSet<ResolvedComponentResult>()
        // Constraints (from platforms such as the Compose BOM) only align versions; they are not dependencies.
        val children = component.dependencies.filterIsInstance<ResolvedDependencyResult>()
            .filterNot { it.isConstraint }
            .map { it.selected }
        children.forEach { child ->
            if (child.id is ModuleComponentIdentifier) out += child else out += externalChildren(child)
        }
        inProgress -= component
        memo[component] = out
        return out
    }

    fun coordinates(component: ResolvedComponentResult): String {
        val id = component.id as ModuleComponentIdentifier
        return "${id.group}:${id.module}:${id.version}"
    }

    val lines = ArrayList<String>()
    val seen = HashSet<ResolvedComponentResult>()
    val queue = ArrayDeque<ResolvedComponentResult>()
    externalChildren(root).forEach { child ->
        lines += "D ${CycloneDxSbomTask.ROOT_REF} ${coordinates(child)}"
        queue.addLast(child)
    }
    while (queue.isNotEmpty()) {
        val module = queue.removeFirst()
        if (!seen.add(module)) continue
        lines += "C ${coordinates(module)}"
        externalChildren(module).forEach { child ->
            lines += "D ${coordinates(module)} ${coordinates(child)}"
            queue.addLast(child)
        }
    }
    return lines.distinct().sorted()
}

/** The SHA-256 of each module's binary artifact (AAR or JAR) as pinned in gradle/verification-metadata.xml. */
internal object VerificationHashes {
    private val SHA256 = Regex("[0-9a-f]{64}")

    /** "g:n:v" to the lowercase hex SHA-256 of its primary artifact. O(m) in the file size. */
    fun read(file: File): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        val components = factory.newDocumentBuilder().parse(file).getElementsByTagNameNS("*", "component")
        val out = HashMap<String, String>()
        for (index in 0 until components.length) {
            val component = components.item(index) as? Element ?: continue
            val group = component.getAttribute("group")
            val name = component.getAttribute("name")
            val version = component.getAttribute("version")
            val artifacts = component.getElementsByTagNameNS("*", "artifact").let { list ->
                (0 until list.length).mapNotNull { list.item(it) as? Element }
            }.associate { artifact ->
                val sha = artifact.getElementsByTagNameNS("*", "sha256").item(0) as? Element
                artifact.getAttribute("name") to sha?.getAttribute("value").orEmpty()
            }
            val primary = primaryArtifact(name, version, artifacts.keys) ?: continue
            artifacts[primary]?.takeIf { SHA256.matches(it) }?.let { out["$group:$name:$version"] = it }
        }
        return out
    }

    /** `<name>-<version>.aar`, then `.jar`, then any other AAR, then any other JAR (sources and javadoc excluded). */
    fun primaryArtifact(name: String, version: String, artifacts: Collection<String>): String? {
        val binaries = artifacts.filter { file ->
            (file.endsWith(".aar") || file.endsWith(".jar")) &&
                !file.endsWith("-sources.jar") && !file.endsWith("-javadoc.jar")
        }.sorted()
        return listOf("$name-$version.aar", "$name-$version.jar").firstOrNull { it in binaries }
            ?: binaries.firstOrNull { it.endsWith(".aar") }
            ?: binaries.firstOrNull()
    }
}

/** CycloneDX 1.5 JSON, written by hand (no JSON library in the build); every string goes through [quote]. */
internal object CycloneDx {
    private const val APP_REF = "nook-app"
    private val PURL_SAFE = Regex("[A-Za-z0-9._-]")

    fun render(appName: String, appVersion: String, graph: SbomGraph, hashes: Map<String, String>): String {
        val body = StringBuilder()
        body.append("  \"metadata\": {\n")
        body.append("    \"tools\": {\"components\": [{\"type\": \"application\", \"name\": \"nook-sbom-task\", ")
        body.append("\"version\": \"1\"}]},\n")
        body.append("    \"component\": {\"type\": \"application\", \"bom-ref\": ${quote(APP_REF)}, ")
        body.append("\"name\": ${quote(appName)}, \"version\": ${quote(appVersion)}}\n")
        body.append("  },\n")
        body.append("  \"components\": [\n")
        body.append(
            graph.components.joinToString(",\n") { coordinates ->
                val (group, name, version) = split(coordinates)
                val hash = hashes[coordinates]?.let { ", \"hashes\": [{\"alg\": \"SHA-256\", \"content\": ${quote(it)}}]" }
                "    {\"type\": \"library\", \"bom-ref\": ${quote(purl(coordinates))}, \"group\": ${quote(group)}, " +
                    "\"name\": ${quote(name)}, \"version\": ${quote(version)}, \"scope\": \"required\", " +
                    "\"purl\": ${quote(purl(coordinates))}${hash.orEmpty()}}"
            },
        )
        body.append("\n  ],\n")
        body.append("  \"dependencies\": [\n")
        val refs = listOf(SbomGraph.ROOT) + graph.components
        body.append(
            refs.joinToString(",\n") { from ->
                val ref = if (from == SbomGraph.ROOT) APP_REF else purl(from)
                val targets = graph.edges[from].orEmpty().map(::purl).sorted().joinToString(", ") { quote(it) }
                "    {\"ref\": ${quote(ref)}, \"dependsOn\": [$targets]}"
            },
        )
        body.append("\n  ]\n")
        // A name-based UUID of the content: the same graph always gives the same serial number.
        val serial = UUID.nameUUIDFromBytes(body.toString().toByteArray(Charsets.UTF_8))
        return "{\n  \"bomFormat\": \"CycloneDX\",\n  \"specVersion\": \"1.5\",\n" +
            "  \"serialNumber\": \"urn:uuid:$serial\",\n  \"version\": 1,\n$body}\n"
    }

    /** `pkg:maven/<group>/<name>@<version>`, percent-encoding anything outside the unreserved set (PURL spec). */
    fun purl(coordinates: String): String {
        val (group, name, version) = split(coordinates)
        return "pkg:maven/${encode(group)}/${encode(name)}@${encode(version)}"
    }

    private fun split(coordinates: String): Triple<String, String, String> {
        val parts = coordinates.split(':')
        if (parts.size != COORDINATE_PARTS || parts.any { it.isEmpty() }) {
            throw GradleException("SBOM: not group:name:version: $coordinates")
        }
        return Triple(parts[0], parts[1], parts[2])
    }

    private fun encode(text: String): String = buildString {
        text.toByteArray(Charsets.UTF_8).forEach { byte ->
            val unsigned = byte.toInt() and BYTE_MASK
            val char = unsigned.toChar()
            if (byte >= 0 && PURL_SAFE.matches(char.toString())) append(char) else append("%%%02X".format(unsigned))
        }
    }

    /** A JSON string literal: quotes, backslashes and control characters escaped (RFC 8259 section 7). */
    fun quote(text: String): String = buildString {
        append('"')
        text.forEach { char ->
            when {
                char == '"' -> append("\\\"")
                char == '\\' -> append("\\\\")
                char < ' ' -> append("\\u%04x".format(char.code))
                else -> append(char)
            }
        }
        append('"')
    }

    private const val COORDINATE_PARTS = 3
    private const val BYTE_MASK = 0xFF
}
