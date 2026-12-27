package nook.feature.location

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nook.core.designsystem.theme.Nook
import nook.core.location.GeoMath
import nook.core.location.GeoPoint
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The radar (LOCATION_SHARING.md section 5's fallback, the only view in part 1): no map tiles, no network. This phone
 * at the centre, the partner at their distance and bearing with their accuracy circle and the in-memory trail. Needs
 * this phone's own position ([me]); without it the screen says why ([why]) instead. Honours reduced motion.
 */
@Composable
internal fun LocationRadar(share: PartnerShare, me: GeoPoint?, why: String?) {
    val fix = LocationDisplay.radar(me, share.point)
    Column(
        Modifier.fillMaxWidth().padding(Nook.spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        if (fix == null || me == null || why != null) {
            Note(why ?: stringResource(R.string.location_radar_waiting))
            return@Column
        }
        val distance = distanceText(fix.distanceMeters)
        val direction = compassText(LocationDisplay.compassPoint(fix.bearingDegrees))
        val label = stringResource(R.string.location_distance, distance, direction)
        RadarCanvas(share, me, fix, Modifier.semantics { contentDescription = label })
        Text(text = label, style = Nook.type.body, color = Nook.colors.textPrimary)
    }
}

@Composable
private fun RadarCanvas(share: PartnerShare, me: GeoPoint, fix: RadarFix, modifier: Modifier) {
    val scale = LocationDisplay.scaleMeters(fix.distanceMeters, share.accuracyMeters)
    val spec = if (Nook.motion.reduceMotion) snap() else tween<Float>(Nook.motion.mediumMillis)
    val radius by animateFloatAsState((fix.distanceMeters / scale).toFloat(), spec, label = "radarRadius")
    val bearing by animateFloatAsState(fix.bearingDegrees.toFloat(), spec, label = "radarBearing")
    val ring = Nook.colors.hairline
    val mine = Nook.colors.mine
    val partner = Nook.colors.partner
    Canvas(modifier.widthIn(max = RADAR_MAX.dp).fillMaxWidth().aspectRatio(1f)) {
        val outer = min(size.width, size.height) / 2f - PADDING.dp.toPx()
        RING_FRACTIONS.forEach { drawCircle(ring, outer * it, center, style = Stroke(RING_STROKE.dp.toPx())) }
        share.trail.dropLast(1).forEach { point ->
            val at = GeoMath.distanceMeters(me, point) / scale
            if (at <= 1.0) {
                val spot = place(at.toFloat(), bearingTo(me, point), outer)
                drawCircle(partner.copy(alpha = TRAIL_ALPHA), TRAIL_DOT.dp.toPx(), spot)
            }
        }
        val spot = place(radius.coerceAtMost(1f), bearing, outer)
        val accuracy = (share.accuracyMeters / scale * outer).toFloat().coerceAtMost(outer)
        drawCircle(partner.copy(alpha = ACCURACY_ALPHA), accuracy, spot)
        drawCircle(partner, DOT.dp.toPx(), spot)
        drawCircle(mine, DOT.dp.toPx(), center)
    }
}

private fun bearingTo(me: GeoPoint, point: GeoPoint): Float = GeoMath.bearingDegrees(me, point).toFloat()

/** The point at [fraction] of the radius [outer] in compass direction [bearing] (0 up, clockwise). */
private fun DrawScope.place(fraction: Float, bearing: Float, outer: Float): Offset {
    val radians = Math.toRadians(bearing.toDouble())
    return Offset(
        center.x + (sin(radians) * fraction * outer).toFloat(),
        center.y - (cos(radians) * fraction * outer).toFloat(),
    )
}

@Composable
internal fun compassText(point: Int): String = stringResource(COMPASS.getOrElse(point) { COMPASS.first() })

/** The eight compass points, in [LocationDisplay.compassPoint]'s order. */
private val COMPASS = listOf(
    R.string.location_compass_n,
    R.string.location_compass_ne,
    R.string.location_compass_e,
    R.string.location_compass_se,
    R.string.location_compass_s,
    R.string.location_compass_sw,
    R.string.location_compass_w,
    R.string.location_compass_nw,
)

private const val RADAR_MAX = 320
private const val PADDING = 12
private const val RING_STROKE = 1
private const val DOT = 6
private const val TRAIL_DOT = 2.5f
private const val TRAIL_ALPHA = 0.35f
private const val ACCURACY_ALPHA = 0.18f
private val RING_FRACTIONS = listOf(1f / 3, 2f / 3, 1f)
