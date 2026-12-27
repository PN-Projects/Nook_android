package nook.core.storage

import nook.core.storage.db.BuddyKeys
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every way a pairing ends deletes buddy backup's pairing-bound keys (ADR-104 item 9, security re-review L2: a rolled
 * back verification once deleted the partner row but left them). Room's @Transaction bodies are not observable on
 * the JVM, so the DAO source is read (as ChatQueryCoverageTest does); RestoreDaoTest checks the same on SQLite.
 */
class PairingEndsBuddyKeysTest {
    private val source = File("src/main/kotlin/nook/core/storage/db/Daos.kt").readText()

    /** The body of the function [name], or null when it has none (an abstract Room method). */
    private fun body(name: String): String? {
        val start = source.indexOf("suspend fun $name(")
        check(start >= 0) { "no $name" }
        val open = source.indexOf('{', start)
        if (open < 0) return null
        val declaration = source.substring(start + 1, open).replace("\r", "")
        // A blank line, an annotation or another function before the brace: this one is abstract.
        if ("\n\n" in declaration || '@' in declaration || "suspend fun" in declaration) return null
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(open, i + 1)
            }
        }
        error("unbalanced $name")
    }

    @Test
    fun `resetting a pairing deletes the buddy keys that end with it`() {
        assertTrue(body("resetPairingData")!!.contains("BuddyKeys.ENDS_WITH_PAIRING"))
        assertTrue(BuddyKeys.HELD_PENDING in BuddyKeys.ENDS_WITH_PAIRING)
        assertTrue(BuddyKeys.HELD_PARTIAL in BuddyKeys.ENDS_WITH_PAIRING)
        assertTrue(BuddyKeys.FETCH_KEY in BuddyKeys.ENDS_WITH_PAIRING)
        assertTrue(BuddyKeys.OWN_STATE in BuddyKeys.ENDS_WITH_PAIRING)
    }

    @Test
    fun `resetting a pairing deletes the stars, which would name the next partner as the author`() {
        // ADR-108 item 9: RestoreDaoTest checks the same on SQLite.
        assertTrue(body("resetPairingData")!!.contains("deleteStars()"))
    }

    @Test
    fun `every transaction that deletes the partner row resets the pairing, but the restore swap`() {
        val deleting = Regex("suspend fun (\\w+)\\(").findAll(source).map { it.groupValues[1] }.distinct().filter {
            val body = body(it) ?: return@filter false
            body.contains("deletePartner()") || body.contains("deletePartnerWithHash(")
        }.toList()
        assertTrue(deleting.toString(), "rollBackVerification" in deleting && "revoke" in deleting)
        // The restore swap keeps buddy state on purpose: the same relationship keeps its backup (ADR-104 item 7).
        (deleting - "replaceForRestore").forEach { name ->
            assertTrue("$name ends a pairing without resetting it", body(name)!!.contains("resetPairingData("))
        }
    }
}
