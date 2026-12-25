package nook.core.designsystem.secure

import androidx.core.app.NotificationCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
    fun `turning the mode on re-posts ongoing notifications in place in the neutral form`() {
        // Security review M: a notification posted before the switch keeps no ordinary wording.
        val ongoing = listOf(
            NoticeText("Nook can ring while closed", null, NotificationCompat.VISIBILITY_SECRET),
            NoticeText("Call in progress", null, NotificationCompat.VISIBILITY_SECRET),
            NoticeText("Keeping your messages safe", null, NotificationCompat.VISIBILITY_SECRET),
        )
        ongoing.forEach { shown ->
            val service = posted(shown, ongoing = true, foregroundService = true)
            assertEquals(neutralRepost, DiscreetNotice.neutralize(true, service, quiet = false, neutralTitle = neutral))
            val plain = posted(shown, ongoing = true, foregroundService = false)
            assertEquals(neutralRepost, DiscreetNotice.neutralize(true, plain, quiet = false, neutralTitle = neutral))
        }
    }

    @Test
    fun `turning the mode on withdraws every notification that is not ongoing, never re-alerting it`() {
        // Integration review L5: re-posting one cancelled meanwhile on another thread would alert again.
        val alerts = listOf(
            NoticeText("New message", null, NotificationCompat.VISIBILITY_PRIVATE),
            NoticeText("Something for you", null, NotificationCompat.VISIBILITY_PRIVATE),
        )
        listOf(false, true).forEach { quiet ->
            alerts.forEach { shown ->
                assertEquals(NeutralizeAction.Cancel, DiscreetNotice.neutralize(true, posted(shown), quiet, neutral))
            }
            // The Companion ring: a call-category alert with a full-screen intent and a lock-screen version.
            val ring = posted(
                NoticeText("Incoming call", "Open Nook to answer", NotificationCompat.VISIBILITY_PRIVATE),
                hasPublicVersion = true,
            )
            assertEquals(NeutralizeAction.Cancel, DiscreetNotice.neutralize(true, ring, quiet, neutral))
        }
    }

    @Test
    fun `while quiet only a foreground-service notification is re-posted, any other ongoing one is withdrawn`() {
        // ADR-096: a Private call posts nothing. Android keeps a foreground-service notice while its service runs.
        val shown = NoticeText("Call in progress", null, NotificationCompat.VISIBILITY_SECRET)
        assertEquals(
            neutralRepost,
            DiscreetNotice.neutralize(true, posted(shown, ongoing = true, foregroundService = true), true, neutral),
        )
        assertEquals(
            "flag set without the ongoing flag still counts as a service notice",
            neutralRepost,
            DiscreetNotice.neutralize(true, posted(shown, foregroundService = true), true, neutral),
        )
        assertEquals(
            NeutralizeAction.Cancel,
            DiscreetNotice.neutralize(true, posted(shown, ongoing = true), quiet = true, neutralTitle = neutral),
        )
    }

    @Test
    fun `nothing is touched when it is already neutral or the mode turns off`() {
        val neutralShown = NoticeText(neutral, null, NotificationCompat.VISIBILITY_SECRET)
        allShapes(neutralShown).forEach { (shape, quiet) ->
            assertEquals(NeutralizeAction.Keep, DiscreetNotice.neutralize(true, shape, quiet, neutral))
        }
        val withPublic = posted(neutralShown, hasPublicVersion = true, ongoing = true)
        assertEquals(
            "a separate lock-screen version is removed",
            neutralRepost,
            DiscreetNotice.neutralize(true, withPublic, quiet = false, neutralTitle = neutral),
        )
        val ordinary = NoticeText("New message", null, NotificationCompat.VISIBILITY_PRIVATE)
        allShapes(ordinary).forEach { (shape, quiet) ->
            val action = DiscreetNotice.neutralize(false, shape, quiet, neutral)
            assertEquals("off applies from the next post", NeutralizeAction.Keep, action)
        }
    }

    @Test
    fun `property - a re-post is neutral and only for an ongoing notice, never while quiet unless a service`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val name = randomName(random)
            val shown = posted(
                NoticeText("$name is calling", "From $name".takeIf { random.nextBoolean() }, random.nextInt(-1, 2)),
                hasPublicVersion = random.nextBoolean(),
                ongoing = random.nextBoolean(),
                foregroundService = random.nextBoolean(),
            )
            val quiet = random.nextBoolean()
            when (val action = DiscreetNotice.neutralize(true, shown, quiet, neutral)) {
                is NeutralizeAction.Repost -> {
                    assertEquals(neutralRepost, action)
                    assertFalse(action.toString().contains(name))
                    assertTrue(shown.foregroundService || (shown.ongoing && !quiet))
                }
                NeutralizeAction.Cancel -> assertFalse(shown.foregroundService || (shown.ongoing && !quiet))
                NeutralizeAction.Keep -> fail("a notice carrying a name is never kept under discreet mode")
            }
        }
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

    private val neutralRepost = NeutralizeAction.Repost(NoticeText(neutral, null, NotificationCompat.VISIBILITY_SECRET))

    private fun posted(
        text: NoticeText,
        hasPublicVersion: Boolean = false,
        ongoing: Boolean = false,
        foregroundService: Boolean = false,
    ) = PostedNotice(text, hasPublicVersion, ongoing, foregroundService)

    /** Every flag combination, quiet or not, without a lock-screen version. */
    private fun allShapes(text: NoticeText): List<Pair<PostedNotice, Boolean>> =
        listOf(false, true).flatMap { ongoing ->
            listOf(false, true).flatMap { service ->
                listOf(false, true).map { quiet -> posted(text, false, ongoing, service) to quiet }
            }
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
