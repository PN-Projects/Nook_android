package nook.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Asserts the hardening rules of SECURITY_AND_THREAT_MODEL.md section 5 and checklist item 1 on the merged manifest:
 * backups off, cleartext off, network security config present, no exported component beyond the allow-list, no
 * permission beyond the allow-list, no URL scheme or app link, no shared user id, not debuggable in release.
 */
@CacheableTask
abstract class ManifestHardeningTask : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val permissionAllowList: RegularFileProperty

    /** Release uses the strict list only; debug adds the debug-tooling list (Compose preview and test hosts). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val exportedAllowLists: ConfigurableFileCollection

    @get:Input
    abstract val applicationId: Property<String>

    @get:Input
    abstract val releaseVariant: Property<Boolean>

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // Harden the parser itself: no external entities or DTDs.
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        val document = factory.newDocumentBuilder().parse(mergedManifest.get().asFile)
        val violations = mutableListOf<String>()
        val app = document.getElementsByTagName("application").item(0) as? Element
            ?: throw GradleException("Merged manifest has no <application> element")

        fun attr(element: Element, name: String): String? =
            element.getAttributeNS(ANDROID_NS, name).takeIf { element.hasAttributeNS(ANDROID_NS, name) }

        if (attr(app, "allowBackup") != "false") violations += "application android:allowBackup must be false"
        if (attr(app, "fullBackupContent") == null) violations += "application android:fullBackupContent missing"
        if (attr(app, "dataExtractionRules") == null) violations += "application android:dataExtractionRules missing"
        if (attr(app, "usesCleartextTraffic") != "false") {
            violations += "application android:usesCleartextTraffic must be false"
        }
        if (attr(app, "networkSecurityConfig") == null) violations += "application android:networkSecurityConfig missing"
        if (releaseVariant.get() && attr(app, "debuggable") == "true") violations += "release build is debuggable"
        if (document.documentElement.hasAttributeNS(ANDROID_NS, "sharedUserId")) violations += "sharedUserId is forbidden"

        val appId = applicationId.get()
        val allowedPermissions = readList(permissionAllowList.get().asFile).map { it.replace("\${applicationId}", appId) }
        val permissions = document.getElementsByTagName("uses-permission").elements().map { attr(it, "name").orEmpty() }
        permissions.filterNot { it in allowedPermissions }.forEach { violations += "permission not allow-listed: $it" }

        val allowedExported = exportedAllowLists.files.flatMap(::readList).toSet()
        COMPONENT_TAGS.forEach { tag ->
            document.getElementsByTagName(tag).elements().forEach { component ->
                val name = attr(component, "name").orEmpty().let { if (it.startsWith(".")) appId + it else it }
                val exported = attr(component, "exported")
                val hasFilter = component.getElementsByTagName("intent-filter").length > 0
                if (exported == "true" && name !in allowedExported) violations += "$tag exported but not allow-listed: $name"
                if (exported == null && hasFilter) violations += "$tag has an intent filter without explicit exported: $name"
                component.getElementsByTagName("data").elements().forEach { data ->
                    if (attr(data, "scheme") != null || attr(data, "host") != null) {
                        violations += "$tag declares a URL scheme or host (forbidden): $name"
                    }
                }
            }
        }

        val reportFile = report.get().asFile
        reportFile.parentFile.mkdirs()
        if (violations.isNotEmpty()) {
            reportFile.writeText("FAILED\n" + violations.joinToString("\n"))
            throw GradleException("Manifest hardening failed:\n - " + violations.joinToString("\n - "))
        }
        reportFile.writeText("PASSED\npermissions=${permissions.size}\n")
    }

    private fun readList(file: java.io.File): List<String> =
        file.readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }

    private fun org.w3c.dom.NodeList.elements(): List<Element> = (0 until length).mapNotNull { item(it) as? Element }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        val COMPONENT_TAGS = listOf("activity", "activity-alias", "service", "receiver", "provider")
    }
}
