// Picture coordinates are fractions of the canvas, written as literals on purpose (see Ink.kt, ADR-070); each
// pack function is one list of drawings, so its length is the pack size, not branching logic.
@file:Suppress("MagicNumber", "LongMethod")

package nook.core.stickers.builtin

import android.graphics.Path
import android.graphics.RectF
import nook.core.stickers.builtin.Palette.BLUSH
import nook.core.stickers.builtin.Palette.BROWN
import nook.core.stickers.builtin.Palette.CORAL
import nook.core.stickers.builtin.Palette.CREAM
import nook.core.stickers.builtin.Palette.GOLD
import nook.core.stickers.builtin.Palette.INK
import nook.core.stickers.builtin.Palette.LILAC
import nook.core.stickers.builtin.Palette.MINT
import nook.core.stickers.builtin.Palette.NIGHT
import nook.core.stickers.builtin.Palette.PEACH
import nook.core.stickers.builtin.Palette.PLUM
import nook.core.stickers.builtin.Palette.RED
import nook.core.stickers.builtin.Palette.ROSE
import nook.core.stickers.builtin.Palette.SKY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** One built-in sticker: tags for search, and a drawing as a function of the phase (0 until 1; 0 for a still). */
internal class BuiltInSticker(
    val tags: List<String>,
    val frames: Int = 1,
    val frameMillis: Int = FRAME_MILLIS,
    val draw: Ink.(Float) -> Unit,
) {
    companion object {
        const val FRAMES = 16
        const val FRAME_MILLIS = 100
    }
}

internal class BuiltInPack(val name: String, val stickers: List<BuiltInSticker>)

/**
 * The starter packs of COUPLE_UI_AND_ASSETS.md section 3.7, as original vector drawings in code (Original-Nook,
 * ADR-070): nothing is downloaded, nothing is a third-party asset, and every sticker goes through the same converter
 * and limits as one the couple makes. [VERSION] changes whenever a drawing changes, so phones install the new set.
 */
internal object BuiltInCatalog {
    const val VERSION = 1

    val packs: List<BuiltInPack> by lazy {
        listOf(
            BuiltInPack("Hearts and Kisses", heartsAndKisses()),
            BuiltInPack("Cuddles", cuddles()),
            BuiltInPack("Good Morning and Good Night", morningAndNight()),
            BuiltInPack("Miss You", missYou()),
            BuiltInPack("Typographic Love Notes", loveNotes()),
            BuiltInPack("Together Apart", togetherApart()),
        )
    }

    // ---- Motion ---------------------------------------------------------------------------------------------------

    private fun wave(t: Float, shift: Float = 0f): Float = sin(2.0 * PI * (t + shift)).toFloat()

    private fun pulse(t: Float, depth: Float = 0.08f): Float = 1f + depth * wave(t)

    private fun animated(vararg tags: String, draw: Ink.(Float) -> Unit) =
        BuiltInSticker(tags.toList(), BuiltInSticker.FRAMES, BuiltInSticker.FRAME_MILLIS, draw)

    private fun still(vararg tags: String, draw: Ink.(Float) -> Unit) = BuiltInSticker(tags.toList(), draw = draw)

    // ---- Hearts and Kisses: 24 static -----------------------------------------------------------------------------

    private fun heartsAndKisses(): List<BuiltInSticker> {
        val solid = Palette.HEARTS.map { color ->
            still("❤️", "heart", "love") {
                heart(0.5f, 0.52f, 0.36f, color)
                circle(0.36f, 0.36f, 0.05f, 0x66FFFFFF, border = 0f)
            }
        }
        return solid + listOf(
            still("💕", "hearts", "us") {
                heart(0.4f, 0.45f, 0.26f, BLUSH)
                heart(0.6f, 0.58f, 0.26f, ROSE)
            },
            still("💘", "arrow", "crush") {
                line(0.15f, 0.8f, 0.85f, 0.22f, GOLD, 0.035f)
                heart(0.5f, 0.52f, 0.3f, RED)
                line(0.5f, 0.52f, 0.85f, 0.22f, GOLD, 0.035f)
                star(0.86f, 0.2f, 0.06f, GOLD)
            },
            still("💗", "hearts", "stack") {
                heart(0.5f, 0.7f, 0.2f, ROSE)
                heart(0.5f, 0.45f, 0.16f, CORAL)
                heart(0.5f, 0.24f, 0.12f, BLUSH)
            },
            still("🤍", "heart", "soft") {
                circle(0.5f, 0.5f, 0.42f, ROSE)
                heart(0.5f, 0.53f, 0.24f, CREAM, border = 0f)
            },
            still("💋", "kiss", "lips") { lips(0.5f, 0.5f, 0.36f, RED) },
            still("💋", "kiss", "smooch") { lips(0.5f, 0.5f, 0.36f, ROSE) },
            still("💋", "kiss", "mwah") { lips(0.5f, 0.5f, 0.36f, PLUM) },
            still("😘", "kiss", "heart") {
                lips(0.44f, 0.58f, 0.3f, RED)
                heart(0.75f, 0.28f, 0.14f, ROSE)
            },
            still("💌", "letter", "love") {
                envelope(0.5f, 0.52f, 0.36f, CREAM, BLUSH)
                heart(0.5f, 0.56f, 0.1f, ROSE)
            },
            still("💌", "letter", "note") {
                envelope(0.5f, 0.52f, 0.36f, LILAC, PLUM)
                heart(0.5f, 0.56f, 0.1f, GOLD)
            },
            still("💍", "ring", "forever") { ring(0.5f, 0.6f, SKY) },
            still("💍", "rings", "us") {
                ring(0.4f, 0.62f, GOLD, band = 0.18f, gem = false)
                ring(0.6f, 0.62f, GOLD, band = 0.18f, gem = false)
            },
            still("🎈", "balloon", "heart") {
                path(
                    Path().apply {
                        moveTo(x(0.5f), x(0.68f))
                        quadTo(x(0.42f), x(0.8f), x(0.52f), x(0.95f))
                    },
                    INK, 0.012f
                )
                heart(0.5f, 0.38f, 0.3f, RED)
            },
            still("✨", "sparkle", "heart") {
                heart(0.5f, 0.55f, 0.3f, ROSE)
                star(0.2f, 0.22f, 0.08f, GOLD)
                star(0.82f, 0.3f, 0.06f, GOLD)
                star(0.78f, 0.82f, 0.05f, GOLD)
            },
            still("xoxo", "hugs", "kisses") {
                heart(0.5f, 0.5f, 0.38f, CORAL)
                words("xoxo", 0.5f, 0.46f, 0.2f, Ink.WHITE, maxWidth = 0.5f)
            },
            still("you", "heart", "love") {
                heart(0.5f, 0.5f, 0.38f, PLUM)
                words("you", 0.5f, 0.46f, 0.22f, Ink.WHITE, maxWidth = 0.5f)
            },
        )
    }

    private fun Ink.ring(cx: Float, cy: Float, gemColor: Int, band: Float = 0.22f, gem: Boolean = true) {
        val path = Path().apply { addCircle(x(cx), x(cy), x(band), Path.Direction.CW) }
        path(path, Ink.WHITE, 0.09f)
        path(path, GOLD, 0.05f)
        if (gem) {
            val top = cy - band
            shape(
                Path().apply {
                    moveTo(x(cx), x(top + 0.02f))
                    lineTo(x(cx - 0.1f), x(top - 0.08f))
                    lineTo(x(cx - 0.05f), x(top - 0.16f))
                    lineTo(x(cx + 0.05f), x(top - 0.16f))
                    lineTo(x(cx + 0.1f), x(top - 0.08f))
                    close()
                },
                gemColor
            )
        }
    }

    // ---- Cuddles: 12 animated ---------------------------------------------------------------------------------------

    private fun cuddles(): List<BuiltInSticker> {
        val pairs = listOf(ROSE to PLUM, CORAL to SKY, GOLD to MINT)
        return pairs.flatMap { (one, two) ->
            listOf(
                animated("🤗", "hug", "cuddle") { t ->
                    val lean = 4f * wave(t)
                    around(0.5f, 0.9f, lean) {
                        person(0.38f, 0.62f, 0.26f, one)
                        person(0.62f, 0.62f, 0.26f, two)
                    }
                    heart(0.5f, 0.2f, 0.1f * pulse(t, 0.2f), RED)
                },
                animated("🥰", "head pat", "there there") { t ->
                    person(0.5f, 0.64f, 0.3f, one)
                    val handX = 0.5f + 0.1f * wave(t)
                    circle(handX, 0.33f - 0.02f * abs(wave(t)), 0.08f, PEACH)
                    heart(0.82f, 0.25f, 0.07f, two)
                },
                animated("🤝", "holding hands", "together") { t ->
                    val swing = 6f * wave(t)
                    around(0.5f, 0.75f, swing) {
                        line(0.36f, 0.66f, 0.64f, 0.66f, INK, 0.03f)
                        person(0.3f, 0.6f, 0.22f, one)
                        person(0.7f, 0.6f, 0.22f, two)
                    }
                },
                animated("😚", "forehead kiss", "gentle") { t ->
                    val close = 0.06f * (1f + wave(t)) / 2f
                    circle(0.32f + close, 0.55f, 0.17f, one)
                    circle(0.68f - close, 0.5f, 0.19f, two)
                    if (close > 0.045f) heart(0.5f, 0.24f, 0.09f, RED)
                },
            )
        }
    }

    // ---- Good Morning and Good Night: 8 static, 8 animated ----------------------------------------------------------

    private fun morningAndNight(): List<BuiltInSticker> = listOf(
        still("☀️", "good morning", "sun") {
            sun(0.5f, 0.4f, 0.2f, 0f)
            words("good morning", 0.5f, 0.82f, 0.15f, CORAL)
        },
        still("☕", "coffee", "morning") {
            cup(0.5f, 0.55f)
            words("morning!", 0.5f, 0.88f, 0.13f, BROWN)
        },
        still("🌙", "good night", "moon") {
            moon(0.48f, 0.4f, 0.22f, GOLD)
            star(0.78f, 0.2f, 0.05f, GOLD)
            words("good night", 0.5f, 0.82f, 0.15f, NIGHT)
        },
        still("☁️", "night", "cloud") {
            moon(0.6f, 0.36f, 0.18f, GOLD)
            cloud(0.45f, 0.6f, 0.3f, CREAM)
        },
        still("💤", "sweet dreams", "stars") {
            words("sweet dreams", 0.5f, 0.55f, 0.16f, PLUM)
            star(0.2f, 0.3f, 0.05f, GOLD)
            star(0.8f, 0.28f, 0.06f, GOLD)
            star(0.7f, 0.78f, 0.04f, GOLD)
        },
        still("😴", "sleepy", "zzz") {
            cloud(0.5f, 0.62f, 0.32f, LILAC)
            words("zzz", 0.72f, 0.26f, 0.18f, NIGHT)
        },
        still("🌅", "rise and shine", "sun") {
            sun(0.5f, 0.42f, 0.18f, 15f)
            words("rise & shine", 0.5f, 0.84f, 0.14f, CORAL)
        },
        still("🛏️", "bed", "sleep") {
            round(0.15f, 0.5f, 0.85f, 0.72f, 0.06f, SKY)
            round(0.2f, 0.4f, 0.45f, 0.54f, 0.06f, CREAM)
            heart(0.68f, 0.32f, 0.1f, ROSE)
        },
        animated("🌄", "sunrise", "good morning") { t ->
            val rise = 0.72f - 0.3f * t
            sun(0.5f, rise, 0.17f, 45f * t)
            round(0.08f, 0.7f, 0.92f, 0.86f, 0.08f, MINT)
        },
        animated("☕", "coffee", "steam") { t ->
            cup(0.5f, 0.62f)
            for (i in 0..2) {
                val y = 0.38f - 0.12f * ((t + i / 3f) % 1f)
                val curl = 0.03f * wave(t, i / 3f)
                line(0.42f + i * 0.08f + curl, y, 0.42f + i * 0.08f - curl, y - 0.08f, Ink.WHITE, 0.03f)
                line(0.42f + i * 0.08f + curl, y, 0.42f + i * 0.08f - curl, y - 0.08f, BROWN, 0.015f)
            }
        },
        animated("✨", "stars", "good night") { t ->
            moon(0.48f, 0.52f, 0.24f, GOLD)
            listOf(0.18f to 0.2f, 0.82f to 0.24f, 0.8f to 0.78f, 0.2f to 0.8f).forEachIndexed { i, (sx, sy) ->
                star(sx, sy, 0.06f * pulse(t + i / 4f, 0.45f), GOLD)
            }
        },
        animated("💤", "zzz", "sleepy") { t ->
            cloud(0.42f, 0.7f, 0.28f, LILAC)
            for (i in 0..2) {
                val p = (t + i / 3f) % 1f
                words("z", 0.6f + 0.2f * p, 0.5f - 0.35f * p, 0.08f + 0.08f * p, NIGHT)
            }
        },
        animated("🌞", "sunny", "hello") { t ->
            sun(0.5f, 0.5f, 0.24f, 360f / 8f * t)
        },
        animated("🌜", "moon", "dreamy") { t ->
            around(0.5f, 0.5f, 10f * wave(t)) { moon(0.5f, 0.5f, 0.3f, GOLD) }
            star(0.82f, 0.22f, 0.05f, GOLD)
        },
        animated("🌠", "shooting star", "wish") { t ->
            val p = t
            line(0.15f + 0.6f * p, 0.15f + 0.4f * p, 0.05f + 0.6f * p, 0.08f + 0.4f * p, GOLD, 0.02f)
            star(0.15f + 0.6f * p, 0.15f + 0.4f * p, 0.08f, GOLD)
            moon(0.75f, 0.75f, 0.14f, CREAM)
        },
        animated("🌻", "good morning", "love") { t ->
            sun(0.5f, 0.45f, 0.24f * pulse(t, 0.06f), 0f)
            heart(0.5f, 0.46f, 0.11f, ROSE, border = 0f)
            words("morning love", 0.5f, 0.86f, 0.13f, CORAL)
        },
    )

    private fun Ink.sun(cx: Float, cy: Float, r: Float, turn: Float) {
        around(cx, cy, turn) {
            for (i in 0 until 8) {
                val angle = 2.0 * PI * i / 8
                val inner = r * 1.25f
                val outer = r * 1.65f
                line(
                    cx + (cos(angle) * inner).toFloat(),
                    cy + (sin(angle) * inner).toFloat(),
                    cx + (cos(angle) * outer).toFloat(),
                    cy + (sin(angle) * outer).toFloat(),
                    GOLD,
                    0.045f,
                )
            }
        }
        circle(cx, cy, r, GOLD)
    }

    private fun Ink.cup(cx: Float, cy: Float) {
        val handle = Path().apply { addCircle(x(cx + 0.2f), x(cy), x(0.08f), Path.Direction.CW) }
        path(handle, Ink.WHITE, 0.08f)
        path(handle, CREAM, 0.035f)
        shape(
            Path().apply {
                moveTo(x(cx - 0.22f), x(cy - 0.14f))
                lineTo(x(cx + 0.22f), x(cy - 0.14f))
                lineTo(x(cx + 0.17f), x(cy + 0.16f))
                quadTo(x(cx), x(cy + 0.22f), x(cx - 0.17f), x(cy + 0.16f))
                close()
            },
            CREAM
        )
        heart(cx, cy, 0.07f, ROSE, border = 0f)
    }

    // ---- Miss You: 6 static, 6 animated ---------------------------------------------------------------------------

    private fun missYou(): List<BuiltInSticker> = listOf(
        still("🪟", "waiting", "window") {
            round(0.2f, 0.18f, 0.8f, 0.82f, 0.05f, SKY)
            line(0.5f, 0.2f, 0.5f, 0.8f, CREAM, 0.03f)
            line(0.22f, 0.5f, 0.78f, 0.5f, CREAM, 0.03f)
            heart(0.66f, 0.36f, 0.08f, ROSE, border = 0f)
        },
        still("🥺", "miss you", "words") {
            heart(0.5f, 0.48f, 0.38f, BLUSH)
            words("miss you", 0.5f, 0.46f, 0.18f, RED, maxWidth = 0.6f)
        },
        still("✉️", "letter", "thinking of you") {
            envelope(0.5f, 0.5f, 0.36f, CREAM, ROSE)
            heart(0.78f, 0.2f, 0.09f, RED)
        },
        still("📱", "call me", "phone") {
            round(0.32f, 0.12f, 0.68f, 0.88f, 0.06f, INK)
            round(0.35f, 0.18f, 0.65f, 0.8f, 0.03f, SKY, border = 0f)
            heart(0.5f, 0.5f, 0.1f, ROSE, border = 0f)
        },
        still("💞", "far apart", "distance") {
            heart(0.22f, 0.55f, 0.13f, ROSE)
            heart(0.78f, 0.45f, 0.13f, PLUM)
            line(0.36f, 0.53f, 0.64f, 0.47f, INK, 0.018f, dashed = true)
        },
        still("📅", "soon", "calendar") {
            round(0.2f, 0.22f, 0.8f, 0.82f, 0.05f, CREAM)
            round(0.2f, 0.22f, 0.8f, 0.36f, 0.05f, ROSE, border = 0f)
            heart(0.5f, 0.58f, 0.13f, RED, border = 0f)
        },
        animated("⏳", "countdown", "soon") { t ->
            val lit = (t * 4).toInt()
            for (i in 0..2) heart(0.22f + i * 0.28f, 0.5f, 0.12f, if (i < lit) RED else BLUSH)
        },
        animated("✈️", "flying to you", "plane") { t ->
            val arc = Path().apply {
                moveTo(x(0.12f), x(0.75f))
                quadTo(x(0.5f), x(0.05f), x(0.88f), x(0.75f))
            }
            path(arc, INK, 0.014f, dashed = true)
            heart(0.88f, 0.78f, 0.08f, ROSE)
            val p = t
            val px = (1 - p) * (1 - p) * 0.12f + 2 * (1 - p) * p * 0.5f + p * p * 0.88f
            val py = (1 - p) * (1 - p) * 0.75f + 2 * (1 - p) * p * 0.05f + p * p * 0.75f
            val heading = (90f - 70f * (1 - 2 * p))
            plane(px, py, 0.1f, heading, SKY)
        },
        animated("💓", "heartbeat", "pulse") { t ->
            val beat = Path()
            val offset = t
            for (i in 0..40) {
                val u = i / 40f
                val phase = (u + offset) % 1f
                val y = 0.55f - when {
                    phase in 0.4f..0.45f -> 0.25f * (phase - 0.4f) / 0.05f
                    phase in 0.45f..0.5f -> 0.25f - 0.4f * (phase - 0.45f) / 0.05f
                    phase in 0.5f..0.55f -> -0.15f + 0.15f * (phase - 0.5f) / 0.05f
                    else -> 0f
                }
                if (i == 0) beat.moveTo(x(0.08f + 0.84f * u), x(y)) else beat.lineTo(x(0.08f + 0.84f * u), x(y))
            }
            path(beat, Ink.WHITE, 0.06f)
            path(beat, RED, 0.03f)
        },
        animated("❤️", "beating heart", "love") { t ->
            val beat = if (t < 0.5f) 1f + 0.12f * sin(4 * PI * t).toFloat() else 1f
            heart(0.5f, 0.52f, 0.34f * beat, RED)
        },
        animated("🥺", "miss you", "bounce") { t ->
            "miss you".forEachIndexed { i, ch ->
                val y = 0.5f - 0.05f * abs(wave(t, i / 8f))
                words(ch.toString(), 0.14f + i * 0.103f, y, 0.2f, ROSE)
            }
        },
        animated("💌", "on its way", "letter") { t ->
            val y = 0.6f - 0.08f * wave(t)
            around(0.5f, y, 6f * wave(t, 0.25f)) {
                envelope(0.5f, y, 0.3f, CREAM, ROSE)
                heart(0.5f, y + 0.04f, 0.08f, RED)
            }
        },
    )

    // ---- Typographic Love Notes: 16 static --------------------------------------------------------------------------

    private fun loveNotes(): List<BuiltInSticker> {
        val notes = listOf(
            "thinking of you", "mine", "come here", "miss you", "love you", "always", "you & me", "hold me",
            "morning, love", "sweet dreams", "proud of you", "kiss kiss", "call me?", "can't wait", "home is you",
            "forever",
        )
        val colors = intArrayOf(ROSE, PLUM, CORAL, RED, NIGHT, BROWN, ROSE, PLUM)
        return notes.mapIndexed { i, note ->
            still(note, "note", "words") {
                words(note, 0.5f, 0.5f, if (note.length <= 6) 0.3f else 0.2f, colors[i % colors.size])
                if (i % 3 == 0) heart(0.84f, 0.26f, 0.06f, RED)
            }
        }
    }

    // ---- Together Apart: 8 static, 4 animated -----------------------------------------------------------------------

    private fun togetherApart(): List<BuiltInSticker> = listOf(
        still("🌗", "two skies", "time zones") {
            val day = Path().apply { addArc(RectF(x(0.1f), x(0.1f), x(0.9f), x(0.9f)), 90f, 180f) }
            val night = Path().apply { addArc(RectF(x(0.1f), x(0.1f), x(0.9f), x(0.9f)), -90f, 180f) }
            shape(day, SKY)
            shape(night, NIGHT)
            circle(0.3f, 0.4f, 0.09f, GOLD, border = 0f)
            moon(0.7f, 0.42f, 0.1f, CREAM)
            heart(0.5f, 0.68f, 0.09f, ROSE)
        },
        still("📹", "video call", "see you") {
            round(0.14f, 0.2f, 0.86f, 0.8f, 0.06f, INK)
            person(0.36f, 0.56f, 0.15f, CORAL)
            person(0.64f, 0.56f, 0.15f, SKY)
            heart(0.5f, 0.32f, 0.07f, ROSE, border = 0f)
        },
        still("🕰️", "time zones", "clocks") {
            clock(0.3f, 0.5f, 0.17f, 2f, CREAM)
            clock(0.7f, 0.5f, 0.17f, 9f, LILAC)
            heart(0.5f, 0.78f, 0.07f, ROSE)
        },
        still("📬", "mailbox", "letters") {
            round(0.25f, 0.35f, 0.75f, 0.68f, 0.12f, ROSE)
            line(0.5f, 0.68f, 0.5f, 0.9f, BROWN, 0.05f)
            heart(0.5f, 0.5f, 0.08f, CREAM, border = 0f)
        },
        still("📍", "miles apart", "map") {
            val arc = Path().apply {
                moveTo(x(0.22f), x(0.6f))
                quadTo(x(0.5f), x(0.2f), x(0.78f), x(0.6f))
            }
            path(arc, INK, 0.016f, dashed = true)
            pin(0.22f, 0.66f, ROSE)
            pin(0.78f, 0.66f, PLUM)
        },
        still("🌍", "world", "us") {
            circle(0.5f, 0.5f, 0.36f, SKY)
            cloud(0.4f, 0.42f, 0.12f, MINT)
            cloud(0.62f, 0.62f, 0.1f, MINT)
            heart(0.62f, 0.34f, 0.08f, ROSE)
        },
        still("🌕", "same moon", "together") {
            moon(0.5f, 0.38f, 0.2f, GOLD)
            words("same moon", 0.5f, 0.82f, 0.15f, NIGHT)
        },
        still("🧳", "visit", "suitcase") {
            round(0.22f, 0.34f, 0.78f, 0.82f, 0.06f, CORAL)
            round(0.4f, 0.22f, 0.6f, 0.36f, 0.03f, BROWN)
            heart(0.5f, 0.58f, 0.1f, CREAM, border = 0f)
        },
        animated("💗", "sending love", "distance") { t ->
            line(0.24f, 0.5f, 0.76f, 0.5f, INK, 0.014f, dashed = true)
            pin(0.16f, 0.58f, ROSE)
            pin(0.84f, 0.58f, PLUM)
            heart(0.24f + 0.52f * t, 0.42f - 0.05f * abs(wave(t)), 0.07f, RED)
        },
        animated("🌐", "around the world", "plane") { t ->
            circle(0.5f, 0.5f, 0.27f, SKY)
            heart(0.5f, 0.5f, 0.09f, ROSE, border = 0f)
            val angle = 2.0 * PI * t
            val px = 0.5f + (cos(angle) * 0.38f).toFloat()
            val py = 0.5f + (sin(angle) * 0.38f).toFloat()
            plane(px, py, 0.08f, (angle * 180 / PI).toFloat() + 180f, CORAL)
        },
        animated("📲", "texting", "phones") { t ->
            round(0.08f, 0.25f, 0.32f, 0.8f, 0.04f, INK)
            round(0.68f, 0.25f, 0.92f, 0.8f, 0.04f, INK)
            val p = if (t < 0.5f) t * 2 else 2 - t * 2
            heart(0.24f + 0.52f * p, 0.48f - 0.12f * sin(PI * p).toFloat(), 0.07f, RED)
        },
        animated("💞", "closer", "together") { t ->
            val gap = 0.12f * (1f + wave(t)) / 2f
            heart(0.4f - gap, 0.52f, 0.18f, ROSE)
            heart(0.6f + gap, 0.52f, 0.18f, PLUM)
        },
    )

    private fun Ink.clock(cx: Float, cy: Float, r: Float, hour: Float, face: Int) {
        circle(cx, cy, r, face)
        val angle = 2.0 * PI * hour / 12 - PI / 2
        line(cx, cy, cx + (cos(angle) * r * 0.55f).toFloat(), cy + (sin(angle) * r * 0.55f).toFloat(), INK, 0.025f)
        line(cx, cy, cx, cy - r * 0.75f, INK, 0.018f)
    }

    private fun Ink.pin(cx: Float, cy: Float, color: Int) {
        shape(
            Path().apply {
                moveTo(x(cx), x(cy + 0.12f))
                cubicTo(x(cx - 0.14f), x(cy - 0.02f), x(cx - 0.08f), x(cy - 0.16f), x(cx), x(cy - 0.16f))
                cubicTo(x(cx + 0.08f), x(cy - 0.16f), x(cx + 0.14f), x(cy - 0.02f), x(cx), x(cy + 0.12f))
                close()
            },
            color
        )
        circle(cx, cy - 0.06f, 0.035f, CREAM, border = 0f)
    }
}
