package nook.core.common.error

import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.common.result.catching
import nook.core.common.result.flatMap
import nook.core.common.result.map
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

class ErrorTaxonomyTest {

    @Test
    fun `stable ids are unique and inside their family range`() {
        val ids = ErrorCode.entries.map { it.stableId }
        assertEquals("duplicate stable ids", ids.size, ids.toSet().size)
        ErrorCode.entries.forEach { code ->
            assertTrue("${code.name} outside ${code.family}", code.stableId in code.family.idRange)
        }
    }

    @Test
    fun `every family has at least one code`() {
        val used = ErrorCode.entries.map { it.family }.toSet()
        assertEquals(ErrorFamily.entries.toSet(), used)
    }

    @Test
    fun `error string never includes the cause message`() {
        val error = ErrorCode.STORAGE_IO.toError(cause = IOException("/data/user/0/secret-file-name.jpg"))
        assertFalse(error.toString().contains("secret"))
        assertTrue(error.toString().contains("E4000"))
    }

    @Test
    fun `safe context is bounded and rejects free-form keys`() {
        val context = safeContext { repeat(20) { int("k$it", it) } }
        assertEquals(SafeContext.MAX_ENTRIES, context.size)
        val rejected = runCatching { safeContext { int("not a key!", 1) } }
        assertTrue(rejected.isFailure)
    }

    @Test
    fun `catching converts only the declared exception type`() {
        val handled = catching<IOException, Int>(ErrorCode.STORAGE_IO) { throw IOException("disk") }
        assertEquals(ErrorCode.STORAGE_IO, (handled as Outcome.Failure).error.code)

        val unexpected = runCatching {
            catching<IOException, Int>(ErrorCode.STORAGE_IO) { throw IllegalStateException("bug") }
        }
        assertTrue(unexpected.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `catching never swallows cancellation`() = runTest {
        val result = runCatching {
            catching<Exception, Int>(ErrorCode.STORAGE_IO) { throw CancellationException("cancelled") }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `map and flatMap short-circuit on failure`() {
        val failed: Outcome<Int> = Outcome.Failure(ErrorCode.PROTOCOL_MALFORMED.toError())
        var called = false
        val mapped = failed.map {
            called = true
            it + 1
        }.flatMap { Outcome.Success(it * 2) }
        assertFalse(called)
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, (mapped as Outcome.Failure).error.code)
        assertEquals(Outcome.Success(6), Outcome.Success(2).map { it + 1 }.flatMap { Outcome.Success(it * 2) })
    }
}
