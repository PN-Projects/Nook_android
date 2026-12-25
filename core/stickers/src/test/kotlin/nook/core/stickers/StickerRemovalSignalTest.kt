package nook.core.stickers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Whatever takes a sticker out of a pack or deletes a pack tells buddy backup (ADR-104 item 6, security re-review L5:
 * moving and merging once took stickers out without a word). StickerLibrary needs the encrypted database, so its
 * source is read (as core:storage's ChatQueryCoverageTest does) and the decision is checked directly.
 */
class StickerRemovalSignalTest {
    private val source = File("src/main/kotlin/nook/core/stickers/StickerLibrary.kt").readText().replace("\r", "")

    /** The public function [name]'s text, from its declaration to the next declaration at the same indent. */
    private fun function(name: String): String {
        val start = source.indexOf("    suspend fun $name(")
        check(start >= 0) { "no $name" }
        val next = Regex("\n    (?:/\\*\\*|suspend fun |fun |private |internal |override |val |var |companion )")
            .find(source, start + 1)?.range?.first ?: source.length
        return source.substring(start, next)
    }

    @Test
    fun `every function that takes stickers out of a pack signals a removal`() {
        val removing = Regex("\n    suspend fun (\\w+)\\(").findAll(source).map { it.groupValues[1] }.distinct()
            .filter { name ->
                val text = function(name)
                "deleteMembership(" in text || ".deletePack(" in text || "dao.delete(" in text
            }.toList()
        assertTrue(removing.toString(), listOf("moveToPack", "mergePacks", "removeFromPack").all { it in removing })
        removing.forEach { name ->
            val text = function(name)
            // A collection signals through collected(), which bumps the removal count unless nothing went.
            val signals = "removed()" in text || "also(::collected)" in text
            assertTrue("$name takes stickers out without telling buddy backup", signals)
        }
    }

    @Test
    fun `a move or merge is a removal when it took something out or deleted the pack`() {
        assertTrue(StickerLibrary.tookOut(moved = 1, packDeleted = false))
        assertTrue(StickerLibrary.tookOut(moved = 0, packDeleted = true))
        assertFalse(StickerLibrary.tookOut(moved = 0, packDeleted = false))
    }
}
