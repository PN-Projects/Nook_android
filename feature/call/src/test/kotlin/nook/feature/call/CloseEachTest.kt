package nook.feature.call

import org.junit.Assert.assertEquals
import org.junit.Test

/** A fault while tearing down must never skip zeroing the secrets that come later in the list. */
class CloseEachTest {
    @Test
    fun aThrowingStepNeverSkipsTheStepsAfterIt() {
        val closed = mutableListOf<String>()
        closeEach(
            listOf(
                { closed += "relay" },
                { error("channel close failed") },
                { closed += "keyring" },
                { closed += "keys" },
            ),
        )
        assertEquals(listOf("relay", "keyring", "keys"), closed)
    }
}
