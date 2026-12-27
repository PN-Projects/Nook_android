package nook.feature.location

import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nook.core.designsystem.component.BannerTone
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookDangerButton
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import kotlin.math.min

/**
 * Find each other (FR-LOC-8, ADR-117) on the Location screen: ask, answer, and while it runs the direction arrow, the
 * distance, warmer or colder, and one Stop that ends it for both. No coordinate is ever shown. The haptic on each
 * change of distance honours reduce motion (the theme's and the system's animator scale).
 */
@Composable
internal fun FindSection(state: LocationState, viewModel: LocationViewModel) {
    val find = state.find
    val own = state.own
    // Offered only where it can start: connected to a partner whose Nook supports it, and nothing shared yet.
    val offered = find == null && own == null && state.interrupted == null && state.reachable && state.partnerMailbox
    if (!offered && find == null) return
    NookGroup(header = stringResource(R.string.location_find)) {
        when (find?.stage) {
            null -> NookListRow(
                title = stringResource(R.string.location_find_start),
                supporting = stringResource(R.string.location_find_hint),
                icon = LocationIcons.Pin,
                onClick = viewModel::inviteFind,
            )
            FindView.Stage.Asking -> Waiting(stringResource(R.string.location_find_asking), viewModel)
            FindView.Stage.Asked -> Asked(viewModel)
            FindView.Stage.Declined -> {
                NookListRow(title = stringResource(R.string.location_find_declined))
                Row(Modifier.padding(Nook.spacing.md)) {
                    NookCompactButton(stringResource(R.string.location_ended_ok), viewModel::dismissFind)
                }
            }
            FindView.Stage.Active -> Guide(find, viewModel)
        }
    }
}

@Composable
private fun Waiting(text: String, viewModel: LocationViewModel) {
    NookListRow(title = text, icon = LocationIcons.Pin)
    Row(Modifier.padding(Nook.spacing.md)) {
        NookQuietButton(stringResource(R.string.location_find_stop), viewModel::stopFind)
    }
}

@Composable
private fun Asked(viewModel: LocationViewModel) {
    NookBanner(
        text = stringResource(R.string.location_find_asked_hint),
        title = stringResource(R.string.location_find_asked),
        tone = BannerTone.Warning,
        icon = LocationIcons.Pin,
    )
    Row(
        Modifier.padding(Nook.spacing.md),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        NookCompactButton(stringResource(R.string.location_find_agree), { viewModel.answerFind(true) })
        NookQuietButton(stringResource(R.string.location_decline), { viewModel.answerFind(false) })
    }
}

@Composable
private fun Guide(find: FindView, viewModel: LocationViewModel) {
    val reduceMotion = rememberFindReduceMotion()
    val view = LocalView.current
    // One haptic per change of distance, warmer or colder; none under reduce motion.
    LaunchedEffect(find.reading) {
        if (find.reading == 0 || reduceMotion) return@LaunchedEffect
        view.performHapticFeedback(hapticFor(find.trend))
    }
    Column(
        Modifier.fillMaxWidth().padding(Nook.spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        find.endsAtMillis?.let { Note(stringResource(R.string.location_find_until, timeText(it))) }
        val distance = find.distanceMeters
        val bearing = find.bearingDegrees
        if (distance == null || bearing == null) {
            Note(stringResource(R.string.location_find_waiting))
        } else {
            val direction = compassText(LocationDisplay.compassPoint(bearing))
            val label = stringResource(R.string.location_find_arrow, direction)
            FindArrow(bearing, reduceMotion, Modifier.semantics { contentDescription = label })
            Text(
                text = stringResource(R.string.location_find_distance, distanceText(distance)),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
            )
            when (find.trend) {
                FindTrend.Warmer -> Note(stringResource(R.string.location_find_warmer))
                FindTrend.Colder -> Note(stringResource(R.string.location_find_colder))
                FindTrend.Steady -> Unit
            }
            Note(stringResource(R.string.location_find_note))
        }
        NookDangerButton(stringResource(R.string.location_find_stop), viewModel::stopFind)
    }
}

/** An arrow pointing [bearingDegrees] clockwise from north (up), in a ring marked N; turns at once on reduce motion. */
@Composable
private fun FindArrow(bearingDegrees: Double, reduceMotion: Boolean, modifier: Modifier) {
    val spec = if (reduceMotion) snap() else tween<Float>(Nook.motion.mediumMillis)
    val angle by animateFloatAsState(bearingDegrees.toFloat(), spec, label = "findBearing")
    val ring = Nook.colors.hairline
    val arrow = Nook.colors.us
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.location_find_north), style = Nook.type.label, color = Nook.colors.textSecondary)
        Canvas(modifier.size(ARROW_SIZE.dp)) {
            val radius = min(size.width, size.height) / 2f
            drawCircle(ring, radius - STROKE.dp.toPx(), center, style = Stroke(STROKE.dp.toPx()))
            rotate(angle, center) {
                val tip = Offset(center.x, center.y - radius * TIP)
                val path = Path().apply {
                    moveTo(tip.x, tip.y)
                    lineTo(center.x + radius * WING, center.y + radius * TAIL)
                    lineTo(center.x, center.y + radius * NOTCH)
                    lineTo(center.x - radius * WING, center.y + radius * TAIL)
                    close()
                }
                drawPath(path, arrow)
            }
        }
    }
}

/** Warmer: a confirming tap; colder: a rejecting one (Android 11 and later), else a light tick and a long press. */
private fun hapticFor(trend: FindTrend): Int = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && trend == FindTrend.Warmer -> HapticFeedbackConstants.CONFIRM
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> HapticFeedbackConstants.REJECT
    trend == FindTrend.Warmer -> HapticFeedbackConstants.CLOCK_TICK
    else -> HapticFeedbackConstants.LONG_PRESS
}

/** Reduce motion from the theme, or the system's animator scale set to off. */
@Composable
private fun rememberFindReduceMotion(): Boolean {
    val themed = Nook.motion.reduceMotion
    val context = LocalContext.current
    val system = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    return themed || system
}

private const val ARROW_SIZE = 160
private const val STROKE = 2
private const val TIP = 0.8f
private const val WING = 0.35f
private const val TAIL = 0.55f
private const val NOTCH = 0.25f
