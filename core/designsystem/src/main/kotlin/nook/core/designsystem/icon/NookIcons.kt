package nook.core.designsystem.icon

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Nook's own line icon family (COUPLE_UI_AND_ASSETS.md section 3.1, ADR-074): a 24 dp grid, a 1.75 dp stroke, rounded
 * caps and joins, drawn here as vector paths (no raster, no downloaded or third-party icon set; license entry
 * "nook-icons" in assets/LICENSES.tsv). Each icon is built once, on first use. Tint comes from the caller.
 */
object NookIcons {
    // Navigation and chrome.
    val Back: ImageVector by lazy { line("Back", "M15 5l-7 7 7 7") }
    val Close: ImageVector by lazy { line("Close", "M6 6l12 12M18 6L6 18") }
    val More: ImageVector by lazy {
        filled(
            "More",
            "M12 4.25a1.5 1.5 0 1 1 0 3a1.5 1.5 0 1 1 0-3zM12 10.5a1.5 1.5 0 1 1 0 3a1.5 1.5 0 1 1 0-3z " +
                "M12 16.75a1.5 1.5 0 1 1 0 3a1.5 1.5 0 1 1 0-3z"
        )
    }
    val Search: ImageVector by lazy {
        line("Search", "M10.5 4a6.5 6.5 0 1 0 0 13a6.5 6.5 0 1 0 0-13zM15.5 15.5l4.5 4.5")
    }
    val ArrowDown: ImageVector by lazy { line("ArrowDown", "M12 5v14M6 13l6 6 6-6") }
    val Home: ImageVector by lazy { line("Home", "M4 11l8-6.5 8 6.5M6.5 9.5V19h11V9.5M10 19v-4.5h4V19") }
    val Chat: ImageVector by lazy {
        line("Chat", "M4.5 6.5a2 2 0 0 1 2-2h11a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H11l-4.5 3.5v-3.5a2 2 0 0 1-2-2z")
    }
    val Settings: ImageVector by lazy {
        line("Settings", "M4 7h9M17 7h3M15 5v4M4 17h3M11 17h9M9 15v4M4 12h5M13 12h7M11 10v4")
    }
    val Vault: ImageVector by lazy {
        line(
            "Vault",
            "M5.5 5.5h13a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2v-9a2 2 0 0 1 2-2z " +
                "M3.5 14.5l4.5-4 4 3.5 3-2.5 5 4M15.5 8.5a1 1 0 1 1 0 2a1 1 0 1 1 0-2z",
        )
    }

    // Calls.
    val Phone: ImageVector by lazy {
        line(
            "Phone",
            "M6.5 3.5h3l1.5 4-2 1.5a11 11 0 0 0 6 6l1.5-2 4 1.5v3a2 2 0 0 1-2 2A16 16 0 0 1 4.5 5.5a2 2 0 0 1 2-2z",
        )
    }
    val CallEnd: ImageVector by lazy {
        filled("CallEnd", "M2.5 14.2c5.3-5.6 13.7-5.6 19 0l-2.6 2.9-3.6-1.4v-2.8a10 10 0 0 0-6.6 0v2.8l-3.6 1.4z")
    }
    val Video: ImageVector by lazy {
        line("Video", "M3.5 7.5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-8a2 2 0 0 1-2-2zM15.5 10.5l5-3v9l-5-3")
    }
    val VideoOff: ImageVector by lazy {
        line(
            "VideoOff",
            "M8 5.5h5.5a2 2 0 0 1 2 2v5.5M15.5 16.5a2 2 0 0 1-2 2h-8a2 2 0 0 1-2-2v-9a2 2 0 0 1 1.5-1.9 " +
                "M15.5 10.5l5-3v9l-3-1.8M3 3l18 18",
        )
    }
    val Mic: ImageVector by lazy {
        line("Mic", "M12 3.5a3 3 0 0 1 3 3v5a3 3 0 0 1-6 0v-5a3 3 0 0 1 3-3zM6 11.5a6 6 0 0 0 12 0M12 17.5v3")
    }
    val MicOff: ImageVector by lazy {
        line(
            "MicOff",
            "M9 6.5a3 3 0 0 1 6 0v5c0 .5-.1 1-.4 1.4M9 9.5v2a3 3 0 0 0 4.6 2.5M6 11.5a6 6 0 0 0 9.6 4.8 " +
                "M18 11.5c0 .9-.2 1.8-.6 2.6M12 17.5v3M4 4l16 16",
        )
    }
    val FlipCamera: ImageVector by lazy {
        line(
            "FlipCamera",
            "M4 8.5a2 2 0 0 1 2-2h2l1.5-2h5l1.5 2h2a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2z " +
                "M9 13a3 3 0 0 1 5.2-2M15 13a3 3 0 0 1-5.2 2M14.5 9.3v1.7h-1.7M9.5 16.7V15h1.7",
        )
    }
    val Speaker: ImageVector by lazy {
        line("Speaker", "M4 9.5h3l4.5-4v13l-4.5-4H4zM15 9a4 4 0 0 1 0 6M17.5 6.5a7.5 7.5 0 0 1 0 11")
    }
    val SpeakerOff: ImageVector by lazy { line("SpeakerOff", "M4 9.5h3l4.5-4v13l-4.5-4H4zM15.5 9.5l5 5M20.5 9.5l-5 5") }
    val Camera: ImageVector by lazy {
        line(
            "Camera",
            "M4 8.5a2 2 0 0 1 2-2h2l1.5-2h5l1.5 2h2a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2z " +
                "M12 10a3 3 0 1 0 0 6a3 3 0 1 0 0-6z",
        )
    }

    // Chat.
    val Send: ImageVector by lazy { filled("Send", "M3.5 11.6L20.5 4l-6.2 16.5-3-6.8zM11.3 13.7l4.4-5.2") }
    val Attach: ImageVector by lazy {
        line(
            "Attach",
            "M16.5 7.5l-7.5 7.5a2 2 0 0 0 2.8 2.8l8-8a4 4 0 0 0-5.7-5.6l-8.2 8.2a6 6 0 0 0 8.5 8.5l6.1-6.1",
        )
    }
    val Sticker: ImageVector by lazy {
        line(
            "Sticker",
            "M20.5 12.5a8.5 8.5 0 1 1-9-9M20.5 12.5h-4a5 5 0 0 1-5-5v-4M20.5 12.5l-9-9M8.5 14.5a4.5 4.5 0 0 0 6 1.3",
        )
    }
    val Check: ImageVector by lazy { line("Check", "M5 12.5l4.5 4.5L19 7.5") }
    val DoubleCheck: ImageVector by lazy { line("DoubleCheck", "M2.5 12.5l4.5 4.5 9-9.5M11.5 16.5l.5.5 9-9.5") }
    val Clock: ImageVector by lazy { line("Clock", "M12 3.5a8.5 8.5 0 1 0 0 17a8.5 8.5 0 1 0 0-17zM12 7.5V12l3 2") }
    val Reply: ImageVector by lazy { line("Reply", "M10 6.5L4.5 12l5.5 5.5M4.5 12h9a6 6 0 0 1 6 6v.5") }
    val Copy: ImageVector by lazy {
        line(
            "Copy",
            "M9 8.5h9a1 1 0 0 1 1 1v9a1 1 0 0 1-1 1H9a1 1 0 0 1-1-1v-9a1 1 0 0 1 1-1z " +
                "M16 8.5V5.5a1 1 0 0 0-1-1H6a1 1 0 0 0-1 1v9a1 1 0 0 0 1 1h2",
        )
    }
    val Edit: ImageVector by lazy { line("Edit", "M4.5 19.5l1-4 10-10a2.1 2.1 0 0 1 3 3l-10 10zM14 7l3 3") }
    val Delete: ImageVector by lazy {
        line(
            "Delete",
            "M4.5 7h15M9.5 7V5a1 1 0 0 1 1-1h3a1 1 0 0 1 1 1v2M6.5 7l1 12a1.5 1.5 0 0 0 1.5 1.5h6 " +
                "a1.5 1.5 0 0 0 1.5-1.5l1-12M10 11v6M14 11v6",
        )
    }
    val Timer: ImageVector by lazy {
        line("Timer", "M12 7a6.5 6.5 0 1 0 0 13a6.5 6.5 0 1 0 0-13zM12 10.5v3M10 3.5h4M18 6.5L19.5 5")
    }

    /** A crescent: Sleep call (ADR-096). */
    val Moon: ImageVector by lazy { line("Moon", "M19.5 14.5A8 8 0 0 1 9.5 4.5a8 8 0 1 0 10 10z") }
    val File: ImageVector by lazy {
        line(
            "File",
            "M7 3.5h6.5L18 8v11a1.5 1.5 0 0 1-1.5 1.5h-9.5A1.5 1.5 0 0 1 5.5 19V5A1.5 1.5 0 0 1 7 3.5zM13.5 3.5V8H18",
        )
    }
    val Image: ImageVector get() = Vault
    val Alert: ImageVector by lazy { line("Alert", "M12 4l8.5 15h-17zM12 10v4M12 16.5v.5") }
    val Lock: ImageVector by lazy {
        line(
            "Lock",
            "M6.5 11h11a1.5 1.5 0 0 1 1.5 1.5v6a1.5 1.5 0 0 1-1.5 1.5h-11 " +
                "A1.5 1.5 0 0 1 5 18.5v-6A1.5 1.5 0 0 1 6.5 11zM8.5 11V8a3.5 3.5 0 0 1 7 0v3",
        )
    }
    val Shield: ImageVector by lazy {
        line("Shield", "M12 3.5l7 2.5v5.5c0 4.5-3 7.5-7 9-4-1.5-7-4.5-7-9V6zM9 12l2 2 4-4")
    }
    val Heart: ImageVector by lazy {
        line("Heart", "M12 19.5s-7.5-4.5-7.5-10a4 4 0 0 1 7.5-2 4 4 0 0 1 7.5 2c0 5.5-7.5 10-7.5 10z")
    }
    val Envelope: ImageVector by lazy {
        line(
            "Envelope",
            "M5 6h14a1.5 1.5 0 0 1 1.5 1.5v9A1.5 1.5 0 0 1 19 18H5a1.5 1.5 0 0 1-1.5-1.5v-9A1.5 1.5 0 0 1 5 6z " +
                "M4 7l8 6.5L20 7",
        )
    }
    val EyeOff: ImageVector by lazy {
        line(
            "EyeOff",
            "M10 5.7A9.5 9.5 0 0 1 21 12c-.6 1.2-1.4 2.3-2.4 3.2M14.1 14.1A3 3 0 0 1 9.9 9.9 " +
                "M6.6 6.6C4.9 7.7 3.7 9.3 3 12c1.6 3.6 5 6 9 6 1.6 0 3.1-.4 4.4-1.1M3 3l18 18",
        )
    }

    // Watch together and media.
    val Watch: ImageVector by lazy {
        line(
            "Watch",
            "M4.5 5.5h15a1 1 0 0 1 1 1v11a1 1 0 0 1-1 1h-15a1 1 0 0 1-1-1v-11a1 1 0 0 1 1-1zM10 9.5v5l4.5-2.5z"
        )
    }
    val Play: ImageVector by lazy {
        filled("Play", "M8 5.2v13.6a.8.8 0 0 0 1.2.7l10.6-6.8a.8.8 0 0 0 0-1.4L9.2 4.5A.8.8 0 0 0 8 5.2z")
    }
    val Pause: ImageVector by lazy {
        filled(
            "Pause",
            "M7 5h3a.5.5 0 0 1 .5.5v13a.5.5 0 0 1-.5.5H7a.5.5 0 0 1-.5-.5v-13A.5.5 0 0 1 7 5z " +
                "M14 5h3a.5.5 0 0 1 .5.5v13a.5.5 0 0 1-.5.5h-3a.5.5 0 0 1-.5-.5v-13A.5.5 0 0 1 14 5z"
        )
    }
    val Replay: ImageVector by lazy { line("Replay", "M5 12a7 7 0 1 0 2.1-5M5 4v4h4") }
    val Forward: ImageVector by lazy { line("Forward", "M19 12a7 7 0 1 1-2.1-5M19 4v4h-4") }
    val Subtitles: ImageVector by lazy {
        line(
            "Subtitles",
            "M4.5 5.5h15a1 1 0 0 1 1 1v11a1 1 0 0 1-1 1h-15a1 1 0 0 1-1-1v-11a1 1 0 0 1 1-1zM7 14.5h4M13.5 14.5H17 " +
                "M7 11h10",
        )
    }
    val Fullscreen: ImageVector by lazy { line("Fullscreen", "M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5") }
    val FullscreenExit: ImageVector by lazy { line("FullscreenExit", "M9 4v5H4M20 9h-5V4M15 20v-5h5M4 15h5v5") }
    val Brightness: ImageVector by lazy {
        line(
            "Brightness",
            "M12 8a4 4 0 1 0 0 8a4 4 0 1 0 0-8zM12 2.5v2M12 19.5v2M2.5 12h2M19.5 12h2 " +
                "M5.3 5.3l1.4 1.4M17.3 17.3l1.4 1.4M5.3 18.7l1.4-1.4M17.3 6.7l1.4-1.4",
        )
    }
    val Speed: ImageVector by lazy { line("Speed", "M4.5 17a8 8 0 1 1 15 0M12 13l4-4.5M12 12.2a.8.8 0 1 1 0 1.6") }
    val AspectRatio: ImageVector by lazy {
        line(
            "AspectRatio",
            "M4.5 5.5h15a1 1 0 0 1 1 1v11a1 1 0 0 1-1 1h-15a1 1 0 0 1-1-1v-11a1 1 0 0 1 1-1zM7 10V8.5h2.5 " +
                "M17 14v1.5h-2.5",
        )
    }

    // ---- ADR-085: messenger polish --------------------------------------------------------------------------------
    val ChevronRight: ImageVector by lazy { line("ChevronRight", "M9.5 5.5l6.5 6.5-6.5 6.5") }
    val Info: ImageVector by lazy {
        line("Info", "M12 3.5a8.5 8.5 0 1 0 0 17a8.5 8.5 0 1 0 0-17zM12 11v5.5M12 7.5v.5")
    }
    val Smile: ImageVector by lazy {
        line(
            "Smile",
            "M12 3.5a8.5 8.5 0 1 0 0 17a8.5 8.5 0 1 0 0-17zM8.5 14a4.2 4.2 0 0 0 7 0M9 9.5v.5M15 9.5v.5",
        )
    }
    val Download: ImageVector by lazy { line("Download", "M12 4v11M7 10.5l5 5 5-5M5 19.5h14") }
    val Retry: ImageVector by lazy { line("Retry", "M19 12a7 7 0 1 1-2.1-5M19 4v4h-4") }
    val CheckCircle: ImageVector by lazy {
        line("CheckCircle", "M12 3.5a8.5 8.5 0 1 0 0 17a8.5 8.5 0 1 0 0-17zM8 12.3l2.7 2.7L16 9.5")
    }
    val Volume: ImageVector by lazy {
        line("Volume", "M4 9.5h3l4.5-4v13l-4.5-4H4zM15 9a4 4 0 0 1 0 6M17.5 6.5a7.5 7.5 0 0 1 0 11")
    }
    val Unlock: ImageVector by lazy {
        line("Unlock", "M6 10.5h12v9H6zM8.5 10.5V7.5a3.5 3.5 0 0 1 6.8-1.2M12 14v2")
    }
    val AudioTrack: ImageVector by lazy {
        line(
            "AudioTrack",
            "M9 17.5V6l10-2v11.5M9 17.5a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0" +
                "M19 15.5a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0",
        )
    }

    // ---- ADR-108: pinned and starred messages ---------------------------------------------------------------------
    val Pin: ImageVector by lazy { line("Pin", "M9 4h6M10 4v5l-3 4h10l-3-4V4M12 13v7") }
    val Star: ImageVector by lazy { line("Star", STAR_PATH) }
    val StarFilled: ImageVector by lazy { filled("StarFilled", STAR_PATH) }
    val Rows: ImageVector by lazy { line("Rows", "M9 7h10.5M9 12h10.5M9 17h10.5M4.5 7h1M4.5 12h1M4.5 17h1") }

    private fun line(name: String, path: String): ImageVector =
        ImageVector.Builder(name = name, defaultWidth = SIZE.dp, defaultHeight = SIZE.dp, SIZE, SIZE)
            .addPath(
                pathData = addPathNodes(path),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ).build()

    private fun filled(name: String, path: String): ImageVector =
        ImageVector.Builder(name = name, defaultWidth = SIZE.dp, defaultHeight = SIZE.dp, SIZE, SIZE)
            .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.Black))
            .build()

    private const val STAR_PATH =
        "M12 4l2.4 4.9 5.4.8-3.9 3.8.9 5.4L12 16.4l-4.8 2.5.9-5.4-3.9-3.8 5.4-.8z"
    private const val SIZE = 24f
    private const val STROKE = 1.75f
}
