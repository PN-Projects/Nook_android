package nook.feature.chat.pins

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.storage.db.MarkedMessage
import nook.core.storage.db.MessageKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Starred messages (ADR-108): this phone only, bounded, and never a message its sender did not want kept. */
class StarStoreTest {
    private val random = Random(108)
    private val marks = MemoryMarkStore()
    private var now = 1L
    private val stars = StarStore(marks) { now++ }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun message(createdAt: Long = 1_000): String = add { marked(it, createdAt = createdAt) }

    private fun add(configure: (String) -> MarkedMessage): String = messageId(random).also { marks.put(configure(it)) }

    @Test
    fun `a star is kept, listed newest message first, and starring twice changes nothing`() = runTest {
        val older = message(createdAt = 10)
        val newer = message(createdAt = 20)
        assertTrue(stars.star(older).isSuccess)
        assertTrue(stars.star(newer).isSuccess)
        assertTrue(stars.star(newer).isSuccess)
        assertEquals(2, marks.starCount)
        assertEquals(listOf(newer, older), stars.starred.first().map { it.message.id })
        assertEquals(setOf(older, newer), stars.starredIds.first())
        assertTrue(stars.unstar(listOf(older, "not starred")).isSuccess)
        assertEquals(listOf(newer), stars.starred.first().map { it.message.id })
    }

    @Test
    fun `an earlier partner's message cannot be starred and is never listed`() = runTest {
        // Review L5: the Starred page would name the current partner as its author.
        val earlier = add { marked(it, thisPairing = false, mine = false) }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, stars.star(earlier).code())
        val kept = message()
        assertTrue(stars.star(kept).isSuccess)
        // A star of a message that turned out to be an earlier pairing's (as the database reads it) is not listed.
        marks.put(marks.messages.value.getValue(kept).copy(thisPairing = false))
        assertTrue(stars.starred.first().isEmpty())
    }

    @Test
    fun `protected, view-once, disappearing, deleted and system messages cannot be starred`() = runTest {
        listOf(
            add { marked(it, protected = true) },
            add { marked(it, viewOnce = true, kind = MessageKind.Photo) },
            add { marked(it, disappears = true) },
            add { marked(it, deleted = true) },
            add { marked(it, kind = MessageKind.System) },
        ).forEach { assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, stars.star(it).code()) }
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, stars.star(add { marked(it, archived = true) }).code())
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, stars.star(messageId(random)).code())
        assertEquals(0, marks.starCount)
    }

    @Test
    fun `at most a thousand stars, and a starred message stays starred at the bound`() = runTest {
        val ids = List(StarStore.MAX_STARS) { message() }
        ids.forEach { assertTrue(stars.star(it).isSuccess) }
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, stars.star(message()).code())
        assertTrue(stars.star(ids.first()).isSuccess)
        assertEquals(StarStore.MAX_STARS, marks.starCount)
        stars.unstar(listOf(ids.first()))
        assertTrue(stars.star(message()).isSuccess)
        assertEquals(StarStore.MAX_STARS, marks.starCount)
    }

    @Test
    fun `a deleted message drops out of the list, and a locked store refuses`() = runTest {
        val id = message()
        stars.star(id)
        marks.delete(id)
        assertTrue(stars.starred.first().isEmpty())
        marks.locked = true
        assertEquals(ErrorCode.STORAGE_LOCKED, stars.star(message()).code())
        assertEquals(ErrorCode.STORAGE_LOCKED, stars.unstar(listOf(id)).code())
    }
}
