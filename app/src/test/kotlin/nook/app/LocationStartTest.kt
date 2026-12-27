package nook.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ADR-117 amendment 2 (security re-review N1, checklist item 21): the location engine, which owes again the retained
 * clears its ledger keeps, is created at every process start, off the main thread (ADR-111), not only when a screen
 * asks for it. feature:location's LocationRestartTest proves that an engine created that way, with no screen and
 * storage locked, clears what the ledger owes; this checks that the application creates it.
 */
class LocationStartTest {
    private val source = File("src/main/kotlin/nook/app/NookApplication.kt").readText(Charsets.UTF_8)

    @Test
    fun theApplicationCreatesTheLocationEngineAtStartOffTheMainThread() {
        assertTrue(Regex("""lateinit var locationEngine: Lazy<LocationEngine>""").containsMatchIn(source))
        val deferred = source.substringAfter("private fun startDeferred(").substringBefore("\n    }\n")
        assertTrue("in the background start-up work", deferred.contains("background.launch"))
        assertTrue("created there", deferred.contains("locationEngine.get()"))
        val onCreate = source.substringAfter("override fun onCreate()").substringBefore("\n    }\n")
        assertTrue("and that work is started from onCreate", onCreate.contains("startDeferred(background)"))
    }
}
