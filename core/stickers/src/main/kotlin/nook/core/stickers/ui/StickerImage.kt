package nook.core.stickers.ui

import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import nook.core.common.result.Outcome
import nook.core.stickers.StickerHash

/**
 * One sticker, decoded from bounded memory only. A sensitive sticker is never decoded until [revealed]: a plain card
 * stands in, so nothing of it is on screen or in memory before the person asks (STICKERS.md section 5 rule 2).
 * Animation runs only while the screen is resumed, reduce-motion is off and a slot of [budget] is free; otherwise the
 * still frame shows (STICKERS.md section 6).
 */
@Composable
fun StickerImage(
    hash: StickerHash,
    cache: StickerCache,
    budget: AnimationBudget,
    animated: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 160.dp,
    sensitive: Boolean = false,
    revealed: Boolean = true,
    description: String = "Sticker",
) {
    if (sensitive && !revealed) {
        SensitiveCard(modifier.size(size))
        return
    }
    val sidePx = with(LocalDensity.current) { size.roundToPx() }
    var drawable by remember(hash, sidePx) { mutableStateOf<Drawable?>(null) }
    LaunchedEffect(hash, sidePx) {
        drawable = (cache.drawable(hash, sidePx, animated) as? Outcome.Success)?.value
    }
    val context = LocalContext.current
    val reduceMotion = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val shown = drawable
    val play = animated && !reduceMotion && lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    DisposableEffect(shown, play) {
        val animatable = shown as? Animatable
        val holds = animatable != null && play && budget.tryAcquire()
        if (holds) animatable.start() else animatable?.stop()
        onDispose {
            animatable?.stop()
            if (holds) budget.release()
        }
    }
    Box(modifier.size(size).semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        if (shown != null) {
            AndroidView(
                factory = { ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
                update = { it.setImageDrawable(shown) },
                modifier = Modifier.size(size),
            )
        }
    }
}

/** The stand-in for a sensitive sticker not yet revealed: no pixel of it is decoded. */
@Composable
private fun SensitiveCard(modifier: Modifier) {
    Box(
        modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(20.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "Sensitive sticker\nTap to view",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
