package nook.core.storage

import nook.core.storage.db.MessageState
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Queries that list message states by hand must list every state: a missed one would hide rows. Room's @Query is not
 * kept at run time, so the DAO source is read (Gradle runs unit tests in the module directory).
 */
class ChatQueryCoverageTest {
    @Test
    fun theNewestOwnIdentifierQueryCoversEveryMessageState() {
        val source = File("src/main/kotlin/nook/core/storage/db/ChatDaos.kt").readText()
        val end = source.indexOf("fun newestOutgoingId(")
        val start = source.lastIndexOf("@Query(", end)
        val listed = Regex("state = '(\\w+)'").findAll(source.substring(start, end)).map { it.groupValues[1] }.toSet()
        assertEquals(MessageState.entries.map { it.name }.toSet(), listed)
    }
}
