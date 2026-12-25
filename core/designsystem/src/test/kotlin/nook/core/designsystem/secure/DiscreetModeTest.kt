package nook.core.designsystem.secure

import androidx.core.app.NotificationCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** FR-SEC-5 and ADR-098: under discreet mode a notification says only the neutral title, whatever it was given. */
class DiscreetModeTest {
    private val neutral = "New activity"

    @Test
    fun `discreet content never carries a name, a body or a lock-screen version`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val name = randomName(random)
            val visibility = listOf(
                NotificationCompat.VISIBILITY_PUBLIC,
                NotificationCompat.VISIBILITY_PRIVATE,
                NotificationCompat.VISIBILITY_SECRET,
            ).random(random)
            val ordinary = NoticeText("$name sent you a photo", "From $name, just now", visibility)
            val shown = DiscreetNotice.content(discreet = true, ordinary = ordinary, neutralTitle = neutral)
            assertEquals(neutral, shown.title)
            assertNull(shown.text)
            assertEquals(NotificationCompat.VISIBILITY_SECRET, shown.visibility)
            assertFalse(shown.toString().contains(name))
        }
    }

    @Test
    fun `with discreet mode off the ordinary, already neutral text is kept as it is`() {
        val ordinary = NoticeText("New message", null, NotificationCompat.VISIBILITY_PRIVATE)
        assertEquals(ordinary, DiscreetNotice.content(discreet = false, ordinary = ordinary, neutralTitle = neutral))
    }

    @Test
    fun `the secure flag is needed for the recents thumbnail only below Android 13`() {
        assertTrue(DiscreetMode.hidesRecentsWithSecureFlag(discreet = true, sdk = 26))
        assertTrue(DiscreetMode.hidesRecentsWithSecureFlag(discreet = true, sdk = 32))
        assertFalse("Android 13+ never takes one (ADR-059)", DiscreetMode.hidesRecentsWithSecureFlag(true, 33))
        assertFalse(DiscreetMode.hidesRecentsWithSecureFlag(discreet = false, sdk = 26))
    }

    @Test
    fun `before the choice is read notifications are neutral (fail closed)`() {
        // load() never runs in a JVM test.
        assertTrue(DiscreetMode.on.value)
        assertEquals(DiscreetMode.DEFAULT_ON, DiscreetMode.choice.value)
        assertFalse("off unless the person turns it on", DiscreetMode.DEFAULT_ON)
    }

    private fun randomName(random: Random): String {
        val letters = "abcdefghijklmnopqrstuvwxyzAÉØßżЖ李"
        // Starts with a letter the neutral output cannot contain, so a match can only be a leak.
        return "Ж" + String(CharArray(random.nextInt(2, 16)) { letters[random.nextInt(letters.length)] })
    }

    private companion object {
        const val SEED = 98L
        const val RUNS = 500
    }
}
