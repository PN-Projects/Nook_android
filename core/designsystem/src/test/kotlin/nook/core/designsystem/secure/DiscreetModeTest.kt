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
    fun `turning the mode on leaves every owner-managed notification to its owner, quiet or not`() {
        // ADR-102 (security review L-1): only the owner may post again, ordered with its own stop.
        val owned = listOf(
            NoticeText("Nook can ring while closed", null, NotificationCompat.VISIBILITY_SECRET),
            NoticeText("Call in progress", null, NotificationCompat.VISIBILITY_SECRET),
            NoticeText("Keeping your messages safe", null, NotificationCompat.VISIBILITY_SECRET),
            NoticeText("Incoming call", "Open Nook to answer", NotificationCompat.VISIBILITY_PRIVATE),
        )
        owned.forEach { shown ->
            listOf(false, true).forEach { publicVersion ->
                val service = posted(shown, publicVersion, owner = true, foregroundService = true)
                assertFalse(DiscreetNotice.withdraws(true, service, neutral))
                val held = posted(shown, publicVersion, owner = true, ownerAlive = true)
                assertFalse(DiscreetNotice.withdraws(true, held, neutral))
            }
        }
    }

    @Test
    fun `the owner marker alone is not trusted - an orphan left by a dead process is withdrawn`() {
        // Security review L1: a ring posted with notify() outlives its process; a new process holds no owner for it.
        val ring = NoticeText("Incoming call", "Open Nook to answer", NotificationCompat.VISIBILITY_PRIVATE)
        assertTrue(DiscreetNotice.withdraws(true, posted(ring, hasPublicVersion = true, owner = true), neutral))
        assertTrue(
            "a foreground-service flag without the marker is not enough either (fail closed)",
            DiscreetNotice.withdraws(true, posted(ring, foregroundService = true), neutral),
        )
    }

    @Test
    fun `an owned notice is held in this process from its claim until it ends`() {
        val id = 77_001
        val notice = OwnedNotice(id)
        assertFalse(OwnedNotice.isHeld(id))
        notice.claim()
        assertTrue("held before the post, so a snapshot between the two never withdraws it", OwnedNotice.isHeld(id))
        notice.posted(neutral = false)
        assertTrue(OwnedNotice.isHeld(id))
        notice.ended()
        assertFalse(OwnedNotice.isHeld(id))
        notice.posted(neutral = true)
        assertTrue(OwnedNotice.isHeld(id))
        notice.ended()
        notice.ended()
        assertFalse(OwnedNotice.isHeld(id))
    }

    @Test
    fun `turning the mode on withdraws every notification no owner re-posts, never posting one`() {
        // Integration review L5: re-posting one cancelled meanwhile on another thread would alert again.
        val alerts = listOf(
            NoticeText("New message", null, NotificationCompat.VISIBILITY_PRIVATE),
            NoticeText("Something for you", null, NotificationCompat.VISIBILITY_PRIVATE),
            // An unmarked ongoing notice: withdrawn too (fail closed); Android keeps a service's own anyway.
            NoticeText("Call in progress", null, NotificationCompat.VISIBILITY_SECRET),
        )
        alerts.forEach { shown ->
            assertTrue(DiscreetNotice.withdraws(true, posted(shown), neutral))
            assertTrue(DiscreetNotice.withdraws(true, posted(shown, hasPublicVersion = true), neutral))
        }
    }

    @Test
    fun `nothing is touched when it is already neutral or the mode turns off`() {
        val neutralShown = NoticeText(neutral, null, NotificationCompat.VISIBILITY_SECRET)
        listOf(false, true).forEach { owner ->
            val shape = posted(neutralShown, owner = owner, ownerAlive = owner)
            assertFalse(DiscreetNotice.withdraws(true, shape, neutral))
        }
        assertTrue(
            "a separate lock-screen version is removed",
            DiscreetNotice.withdraws(true, posted(neutralShown, hasPublicVersion = true), neutral),
        )
        val ordinary = NoticeText("New message", null, NotificationCompat.VISIBILITY_PRIVATE)
        listOf(false, true).forEach { publicVersion ->
            listOf(false, true).forEach { owner ->
                val shape = posted(ordinary, publicVersion, owner)
                assertFalse("off applies from the next post", DiscreetNotice.withdraws(false, shape, neutral))
            }
        }
    }

    @Test
    fun `property - a notice carrying a name is withdrawn unless a known owner re-posts it`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val name = randomName(random)
            val shown = posted(
                NoticeText("$name is calling", "From $name".takeIf { random.nextBoolean() }, random.nextInt(-1, 2)),
                hasPublicVersion = random.nextBoolean(),
                owner = random.nextBoolean(),
                foregroundService = random.nextBoolean(),
                ownerAlive = random.nextBoolean(),
            )
            val ownerKeeps = shown.ownerReposts && (shown.foregroundService || shown.ownerAlive)
            assertEquals(!ownerKeeps, DiscreetNotice.withdraws(true, shown, neutral))
        }
    }

    @Test
    fun `an owner re-posts only with the mode on, while it still shows the notice, built ordinary`() {
        // ADR-102: never after its stop, so a re-post never creates a notice nobody owns.
        listOf(false, true).forEach { discreet ->
            listOf(false, true).forEach { showing ->
                listOf(false, true).forEach { shownNeutral ->
                    assertEquals(
                        discreet && showing && !shownNeutral,
                        DiscreetNotice.ownerReposts(discreet, showing, shownNeutral),
                    )
                }
            }
        }
    }

    @Test
    fun `an owned notice is re-posted once after the switch and never after its owner ended it`() {
        val notice = OwnedNotice(77_002)
        assertFalse("nothing posted yet", notice.needsRepost(discreet = true))
        notice.posted(neutral = false)
        assertFalse("mode off: nothing to do", notice.needsRepost(discreet = false))
        assertTrue("the switch turned on after the post", notice.needsRepost(discreet = true))
        notice.posted(neutral = true)
        assertFalse("the re-post was neutral", notice.needsRepost(discreet = true))
        notice.posted(neutral = false)
        notice.ended()
        assertFalse("the service stopped: never posted again", notice.needsRepost(discreet = true))
        notice.ended()
        assertFalse("ending twice is harmless", notice.isShowing)
        notice.posted(neutral = true)
        assertTrue(notice.isShowing)
        assertTrue(notice.isNeutral)
        assertFalse("built neutral: nothing to do", notice.needsRepost(discreet = true))
    }

    @Test
    fun `property - over random post, end and switch sequences a re-post only ever follows a post`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val notice = OwnedNotice(77_003)
            var showing = false
            var neutralBuilt = false
            var discreet = random.nextBoolean()
            repeat(random.nextInt(1, 20)) {
                when (random.nextInt(4)) {
                    0 -> {
                        notice.posted(discreet)
                        showing = true
                        neutralBuilt = discreet
                    }
                    1 -> {
                        notice.ended()
                        showing = false
                    }
                    2 -> discreet = !discreet
                    else -> if (notice.needsRepost(discreet)) {
                        assertTrue("a re-post only while the owner shows it", showing)
                        assertTrue(discreet && !neutralBuilt)
                        notice.posted(neutral = true)
                        neutralBuilt = true
                    }
                }
                if (!showing) assertFalse(notice.needsRepost(discreet))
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

    private fun posted(
        text: NoticeText,
        hasPublicVersion: Boolean = false,
        owner: Boolean = false,
        foregroundService: Boolean = false,
        ownerAlive: Boolean = false,
    ) = PostedNotice(text, hasPublicVersion, owner, foregroundService, ownerAlive)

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
