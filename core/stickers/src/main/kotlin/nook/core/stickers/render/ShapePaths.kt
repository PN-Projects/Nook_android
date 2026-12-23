package nook.core.stickers.render

import android.graphics.Path
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Vector shapes shared by the editor's crop masks and the built-in sticker art. All O(1) to build. */
object ShapePaths {
    /** A heart centred on [cx], [cy], [r] from the centre to its sides. */
    fun heart(cx: Float, cy: Float, r: Float): Path = Path().apply {
        val top = cy - r * HEART_DIP
        moveTo(cx, cy + r)
        cubicTo(
            cx - r * HEART_SIDE,
            cy + r * HEART_LOW,
            cx - r * HEART_WIDE,
            cy - r * HEART_HIGH,
            cx - r * HEART_MID,
            top - r * HEART_LOBE
        )
        cubicTo(cx - r * HEART_INNER, top - r * HEART_TOP, cx, top - r * HEART_NOTCH, cx, top)
        cubicTo(
            cx,
            top - r * HEART_NOTCH,
            cx + r * HEART_INNER,
            top - r * HEART_TOP,
            cx + r * HEART_MID,
            top - r * HEART_LOBE
        )
        cubicTo(cx + r * HEART_WIDE, cy - r * HEART_HIGH, cx + r * HEART_SIDE, cy + r * HEART_LOW, cx, cy + r)
        close()
    }

    /** A [points]-pointed star with outer radius [outer] and inner radius [inner]. */
    fun star(cx: Float, cy: Float, outer: Float, inner: Float, points: Int = STAR_POINTS): Path = Path().apply {
        for (i in 0 until points * 2) {
            val radius = if (i % 2 == 0) outer else inner
            val angle = -PI / 2 + PI * i / points
            val x = cx + (cos(angle) * radius).toFloat()
            val y = cy + (sin(angle) * radius).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }

    /** A crescent moon: a circle with a smaller offset circle cut out. */
    fun crescent(cx: Float, cy: Float, r: Float): Path {
        val moon = Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }
        val bite = Path().apply {
            addCircle(
                cx + r * MOON_BITE_X,
                cy - r * MOON_BITE_Y,
                r * MOON_BITE_R,
                Path.Direction.CW
            )
        }
        moon.op(bite, Path.Op.DIFFERENCE)
        return moon
    }

    /** Lips: an upper bow and a lower curve, closed. */
    fun lips(cx: Float, cy: Float, w: Float): Path = Path().apply {
        val h = w * LIPS_HEIGHT
        moveTo(cx - w, cy)
        cubicTo(cx - w * LIPS_UPPER, cy - h * 2, cx - w * LIPS_BOW, cy - h * 2, cx, cy - h * LIPS_DIP)
        cubicTo(cx + w * LIPS_BOW, cy - h * 2, cx + w * LIPS_UPPER, cy - h * 2, cx + w, cy)
        cubicTo(cx + w * LIPS_LOWER, cy + h * 2 * LIPS_FULL, cx - w * LIPS_LOWER, cy + h * 2 * LIPS_FULL, cx - w, cy)
        close()
    }

    /** A soft cloud of three bumps on a flat base. */
    fun cloud(cx: Float, cy: Float, w: Float): Path = Path().apply {
        addCircle(cx - w * CLOUD_SIDE, cy, w * CLOUD_SMALL, Path.Direction.CW)
        addCircle(cx, cy - w * CLOUD_RISE, w * CLOUD_BIG, Path.Direction.CW)
        addCircle(cx + w * CLOUD_SIDE, cy, w * CLOUD_SMALL, Path.Direction.CW)
        addRect(cx - w * CLOUD_SIDE, cy, cx + w * CLOUD_SIDE, cy + w * CLOUD_SMALL, Path.Direction.CW)
    }

    /** An envelope outline: the body and the flap's V. */
    fun envelope(cx: Float, cy: Float, w: Float): Path = Path().apply {
        val h = w * ENVELOPE_RATIO
        addRect(cx - w, cy - h, cx + w, cy + h, Path.Direction.CW)
        moveTo(cx - w, cy - h)
        lineTo(cx, cy + h * ENVELOPE_FLAP)
        lineTo(cx + w, cy - h)
    }

    /** A small aeroplane seen from above, nose up. */
    fun plane(cx: Float, cy: Float, s: Float): Path = Path().apply {
        moveTo(cx, cy - s)
        lineTo(cx + s * PLANE_BODY, cy - s * PLANE_SHOULDER)
        lineTo(cx + s * PLANE_BODY, cy - s * PLANE_WING_ROOT)
        lineTo(cx + s, cy + s * PLANE_WING_TIP)
        lineTo(cx + s * PLANE_BODY, cy + s * PLANE_WING_BACK)
        lineTo(cx + s * PLANE_BODY, cy + s * PLANE_TAIL_ROOT)
        lineTo(cx + s * PLANE_TAIL, cy + s)
        lineTo(cx - s * PLANE_TAIL, cy + s)
        lineTo(cx - s * PLANE_BODY, cy + s * PLANE_TAIL_ROOT)
        lineTo(cx - s * PLANE_BODY, cy + s * PLANE_WING_BACK)
        lineTo(cx - s, cy + s * PLANE_WING_TIP)
        lineTo(cx - s * PLANE_BODY, cy - s * PLANE_WING_ROOT)
        lineTo(cx - s * PLANE_BODY, cy - s * PLANE_SHOULDER)
        close()
    }

    /** A person's silhouette: head and rounded shoulders. */
    fun person(cx: Float, cy: Float, s: Float): Path = Path().apply {
        addCircle(cx, cy - s * PERSON_HEAD_Y, s * PERSON_HEAD, Path.Direction.CW)
        addRoundRect(
            cx - s * PERSON_BODY,
            cy - s * PERSON_SHOULDER,
            cx + s * PERSON_BODY,
            cy + s,
            s * PERSON_BODY,
            s * PERSON_BODY,
            Path.Direction.CW,
        )
    }

    private const val STAR_POINTS = 5
    private const val HEART_DIP = 0.45f
    private const val HEART_SIDE = 0.55f
    private const val HEART_LOW = 0.55f
    private const val HEART_WIDE = 1.15f
    private const val HEART_HIGH = 0.2f
    private const val HEART_MID = 0.55f
    private const val HEART_LOBE = 0.42f
    private const val HEART_INNER = 0.2f
    private const val HEART_TOP = 0.5f
    private const val HEART_NOTCH = 0.2f
    private const val MOON_BITE_X = 0.45f
    private const val MOON_BITE_Y = 0.25f
    private const val MOON_BITE_R = 0.85f
    private const val LIPS_HEIGHT = 0.22f
    private const val LIPS_UPPER = 0.55f
    private const val LIPS_BOW = 0.2f
    private const val LIPS_DIP = 0.9f
    private const val LIPS_LOWER = 0.45f
    private const val LIPS_FULL = 1.1f
    private const val CLOUD_SIDE = 0.55f
    private const val CLOUD_SMALL = 0.42f
    private const val CLOUD_BIG = 0.6f
    private const val CLOUD_RISE = 0.2f
    private const val ENVELOPE_RATIO = 0.65f
    private const val ENVELOPE_FLAP = 0.1f
    private const val PLANE_BODY = 0.12f
    private const val PLANE_SHOULDER = 0.75f
    private const val PLANE_WING_ROOT = 0.15f
    private const val PLANE_WING_TIP = 0.25f
    private const val PLANE_WING_BACK = 0.2f
    private const val PLANE_TAIL_ROOT = 0.7f
    private const val PLANE_TAIL = 0.4f
    private const val PERSON_HEAD = 0.32f
    private const val PERSON_HEAD_Y = 0.55f
    private const val PERSON_BODY = 0.5f
    private const val PERSON_SHOULDER = 0.1f
}
