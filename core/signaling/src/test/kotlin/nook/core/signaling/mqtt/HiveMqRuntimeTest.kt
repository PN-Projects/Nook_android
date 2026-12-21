package nook.core.signaling.mqtt

import nook.core.signaling.SignalingRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.logging.Level
import java.util.logging.Logger

class HiveMqRuntimeTest {

    @Test
    fun `install silences java util logging for Netty, including loggers renamed by R8`() {
        // Regression (release end-to-end run): only "io.netty" was switched off, but R8 renames Netty's classes, so
        // their loggers ("k72", "la1", ...) escaped and wrote to logcat (CLAUDE.md rule 2).
        HiveMqRuntime.install()
        listOf("io.netty.util.internal.PlatformDependent", "k72", "la1", "a.b.c").forEach { name ->
            assertFalse(name, Logger.getLogger(name).isLoggable(Level.SEVERE))
        }
    }

    @Test
    fun `the public entry point disables Netty's leak detector before Netty loads`() {
        SignalingRuntime.install()
        assertEquals("disabled", System.getProperty(HiveMqRuntime.LEAK_DETECTION_PROPERTY))
    }
}
