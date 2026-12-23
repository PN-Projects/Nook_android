package nook.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShownNameTest {
    @Test
    fun `characters that hide or reorder a name are removed, supplementary ones included`() {
        // U+202E right-to-left override would show "photo.jpg.exe" as "photo.exe.gpj".
        assertEquals("photo.jpg.exe", shownName("photo\u202E.jpg.exe"))
        // Tag characters (U+E0041, a surrogate pair) are format characters outside the BMP.
        assertEquals("note.txt", shownName("note\uDB40\uDC41.txt"))
        assertEquals("ab", shownName("a\u0000\u2028\u2029\u200Bb"))
        // Ordinary text outside the BMP stays.
        assertEquals("trip \uD83C\uDF0A.jpg", shownName("trip \uD83C\uDF0A.jpg"))
        assertNull(shownName("\u202E\u200E"))
    }
}
