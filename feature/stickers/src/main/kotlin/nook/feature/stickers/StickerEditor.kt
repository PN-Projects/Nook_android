package nook.feature.stickers

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.RangeSliderState
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.stickers.StickerHash
import nook.core.stickers.convert.PlayMode
import nook.core.stickers.convert.Timeline
import nook.core.stickers.edit.MaskOp
import nook.core.stickers.edit.Outline
import nook.core.stickers.edit.Overlay
import nook.core.stickers.edit.StickerEdit
import nook.core.stickers.edit.StickerShape
import nook.core.stickers.edit.Stroke
import nook.core.stickers.edit.TextFont
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.drawscope.Stroke as DrawStroke

private enum class Tool { Move, Erase, Restore, Lasso, Draw, Text }

/**
 * The sticker editor (STICKERS.md section 1.3) as a full-screen dialog that always blocks capture: its source may be
 * a private photo. [onSaved] gets the new sticker with what the person chose: [send] it, [file] it into a pack, or
 * both (Send, Save to pack, Send and save). Without [canSend] (opened from the vault) only Save to pack is offered.
 */
@Composable
fun StickerEditor(
    viewModel: StickerEditorViewModel,
    request: EditorRequest,
    onSaved: (hash: StickerHash, send: Boolean, file: Boolean) -> Unit,
    onClose: () -> Unit,
    canSend: Boolean = true,
) {
    LaunchedEffect(request) { viewModel.start(request) }
    DisposableEffect(viewModel) { onDispose { viewModel.close() } }
    val phase by viewModel.phase.collectAsStateWithLifecycle()
    LaunchedEffect(phase) { (phase as? EditorPhase.Saved)?.let { onSaved(it.hash, it.send, it.file) } }
    NookDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        ProtectFromCapture()
        Column(
            Modifier
                .fillMaxSize()
                .background(Nook.colors.background)
                .padding(Nook.spacing.sm)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.stickers_editor),
                    style = Nook.type.title,
                    color = Nook.colors.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                NookQuietButton(stringResource(R.string.stickers_close), onClose)
            }
            when (val shown = phase) {
                EditorPhase.Loading, is EditorPhase.Saved -> Caption(stringResource(R.string.stickers_converting))
                EditorPhase.Editing -> Editing(viewModel)
                EditorPhase.Converting -> Caption(stringResource(R.string.stickers_converting))
                is EditorPhase.Result -> ResultView(viewModel, shown, canSend)
                is EditorPhase.Failed -> Failed(shown.code, viewModel, onClose)
            }
        }
    }
}

@Composable
private fun Editing(viewModel: StickerEditorViewModel) {
    val edit by viewModel.edit.collectAsStateWithLifecycle()
    val preview by viewModel.preview.collectAsStateWithLifecycle()
    val undoRedo by viewModel.canUndoRedo.collectAsStateWithLifecycle()
    val gif by viewModel.gif.collectAsStateWithLifecycle()
    var tool by remember { mutableStateOf(Tool.Move) }
    var color by remember { mutableStateOf(SWATCHES.first()) }
    var textAt by remember { mutableStateOf<Offset?>(null) }
    EditCanvas(preview, edit, tool, color, viewModel, onTextAt = { textAt = it })
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)
    ) {
        Tool.entries.forEach { entry -> Chip(stringResource(entry.label()), tool == entry) { tool = entry } }
    }
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)
    ) {
        StickerShape.entries.forEach { shape ->
            Chip(stringResource(shape.label()), edit.shape == shape) { viewModel.push(edit.copy(shape = shape)) }
        }
    }
    // ADR-122: the swatches grew to 48 dp targets, so the row scrolls on narrow phones like the chip rows above.
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)
    ) {
        Chip(stringResource(R.string.stickers_tool_outline), edit.outline != null) {
            viewModel.push(edit.copy(outline = if (edit.outline == null) Outline() else null))
        }
        SWATCHES.forEachIndexed { index, swatch ->
            Swatch(swatch, stringResource(SWATCH_NAMES[index]), swatch == color) { color = swatch }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookQuietButton(stringResource(R.string.stickers_undo), viewModel::undo, enabled = undoRedo.first)
        NookQuietButton(stringResource(R.string.stickers_redo), viewModel::redo, enabled = undoRedo.second)
    }
    if (gif != null) TimelineControls(viewModel)
    textAt?.let { at ->
        TextEntry(color, onAdd = { text, font ->
            viewModel.push(edit.withOverlay(Overlay(text, x = at.x, y = at.y, color = color.toArgb(), font = font)))
            textAt = null
        }, onCancel = { textAt = null })
    }
    NookPrimaryButton(stringResource(R.string.stickers_next), viewModel::convert, modifier = Modifier.fillMaxWidth())
}

/**
 * The canvas: the rendered preview, and gestures in canvas fractions. Move pinches, drags and turns the source;
 * brushes collect one stroke per drag (shown live, applied on release); Text places words where tapped.
 */
@Composable
private fun EditCanvas(
    preview: androidx.compose.ui.graphics.ImageBitmap?,
    edit: StickerEdit,
    tool: Tool,
    color: Color,
    viewModel: StickerEditorViewModel,
    onTextAt: (Offset) -> Unit,
) {
    var size by remember { mutableStateOf(IntSize(1, 1)) }
    val points = remember { mutableStateListOf<Offset>() }
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .background(Nook.colors.surface, Nook.shapes.card)
            .border(1.dp, Nook.colors.hairline, Nook.shapes.card)
            .onSizeChanged { size = it }
            .pointerInput(tool, edit, color) {
                val side = size.width.coerceAtLeast(1).toFloat()
                when (tool) {
                    Tool.Move -> moveGestures(edit, side, viewModel)
                    Tool.Text -> detectTapGestures { onTextAt(Offset(it.x / side, it.y / side)) }
                    else -> detectDragGestures(
                        onDragStart = { points.clear().also { _ -> points += it } },
                        onDrag = { change, _ ->
                            if (points.size < Stroke.MAX_POINTS) points += change.position
                        },
                        onDragEnd = {
                            viewModel.push(apply(edit, tool, points.toList(), side, color))
                            points.clear()
                        },
                        onDragCancel = { points.clear() },
                    )
                }
            },
    ) {
        preview?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize()) }
        Canvas(Modifier.fillMaxSize()) {
            if (points.size > 1) {
                val path = Path().apply {
                    moveTo(points[0].x, points[0].y)
                    points.drop(1).forEach { lineTo(it.x, it.y) }
                }
                drawPath(path, color = if (tool == Tool.Draw) color else Color.White, style = DrawStroke(width = 6f))
            }
        }
    }
}

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.moveGestures(
    edit: StickerEdit,
    side: Float,
    viewModel: StickerEditorViewModel,
) = awaitEachGesture {
    awaitFirstDown(requireUnconsumed = false)
    var placement = edit.placement
    do {
        val event = awaitPointerEvent()
        val pan = event.calculatePan()
        placement = placement.copy(
            scale = (placement.scale * event.calculateZoom()).coerceIn(MIN_SCALE, MAX_SCALE),
            rotation = placement.rotation + event.calculateRotation(),
            offsetX = (placement.offsetX + pan.x / side).coerceIn(-1f, 1f),
            offsetY = (placement.offsetY + pan.y / side).coerceIn(-1f, 1f),
        )
        viewModel.preview(edit.copy(placement = placement))
        event.changes.forEach { it.consume() }
    } while (event.changes.any { it.pressed })
    viewModel.push(edit.copy(placement = placement))
}

private fun apply(edit: StickerEdit, tool: Tool, points: List<Offset>, side: Float, color: Color): StickerEdit {
    if (points.isEmpty()) return edit
    val flat = FloatArray(points.size * 2)
    points.forEachIndexed { i, p ->
        flat[2 * i] = (p.x / side).coerceIn(0f, 1f)
        flat[2 * i + 1] = (p.y / side).coerceIn(0f, 1f)
    }
    return when (tool) {
        Tool.Erase -> edit.withMask(MaskOp.Erase(Stroke(flat, ERASE_WIDTH, 0)))
        Tool.Restore -> edit.withMask(MaskOp.Restore(Stroke(flat, ERASE_WIDTH, 0)))
        Tool.Lasso -> edit.withMask(MaskOp.Lasso(Stroke(flat, ERASE_WIDTH, 0)))
        Tool.Draw -> edit.withDoodle(Stroke(flat, DRAW_WIDTH, color.toArgb()))
        Tool.Move, Tool.Text -> edit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimelineControls(viewModel: StickerEditorViewModel) {
    val timeline by viewModel.timeline.collectAsStateWithLifecycle()
    val estimate by viewModel.estimate.collectAsStateWithLifecycle()
    val total = viewModel.gifDurationMillis.coerceAtLeast(1).toFloat()
    Caption(stringResource(R.string.stickers_trim))
    val trim = remember(total) { RangeSliderState(0f, total, 0, 0f..total) }
    RangeSlider(
        state = trim,
        onValueChange = { range ->
            trim.startValue = range.start
            trim.endValue = range.endInclusive
        },
        onValueChangeFinished = {
            val now = viewModel.timeline.value
            viewModel.setTimeline(
                now.copy(trimStartMs = trim.startValue.roundToInt(), trimEndMs = trim.endValue.roundToInt())
            )
        },
    )
    Caption(stringResource(R.string.stickers_speed, "%.2f".format(timeline.speed)))
    val speed = remember { SliderState(1f, 0, Timeline.MIN_SPEED..Timeline.MAX_SPEED) }
    Slider(
        state = speed,
        onValueChange = { speed.value = it },
        onValueChangeFinished = { viewModel.setTimeline(viewModel.timeline.value.copy(speed = speed.value)) },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)) {
        FPS.forEach { fps ->
            Chip(
                stringResource(R.string.stickers_fps, fps),
                timeline.fps == fps
            ) { viewModel.setTimeline(timeline.copy(fps = fps)) }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)) {
        PlayMode.entries.forEach { mode ->
            Chip(
                stringResource(mode.label()),
                timeline.mode == mode
            ) { viewModel.setTimeline(timeline.copy(mode = mode)) }
        }
    }
    estimate?.let { bytes ->
        Caption(stringResource(R.string.stickers_size_estimate, bytes / KILO))
        if (bytes > NEAR_LIMIT) Caption(stringResource(R.string.stickers_size_near_limit))
    }
}

@Composable
private fun ResultView(viewModel: StickerEditorViewModel, result: EditorPhase.Result, canSend: Boolean) {
    val sensitive by viewModel.sensitive.collectAsStateWithLifecycle()
    val tags = rememberTextFieldState()
    val bytes = result.sticker.bytes
    val drawable = remember(result) { decode(bytes) }
    DisposableEffect(drawable) {
        (drawable as? Animatable)?.start()
        onDispose { (drawable as? Animatable)?.stop() }
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        drawable?.let { shown ->
            AndroidView(
                factory = { ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
                update = { it.setImageDrawable(shown) },
                modifier = Modifier.size(RESULT_SIZE),
            )
        }
    }
    Caption(stringResource(R.string.stickers_size, (bytes.size + KILO - 1) / KILO))
    NookTextField(tags, stringResource(R.string.stickers_tags), MAX_TAGS_TEXT)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.stickers_mark_sensitive),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = sensitive, onCheckedChange = viewModel::setSensitive)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        if (canSend) {
            NookPrimaryButton(
                stringResource(R.string.stickers_send),
                { viewModel.save(tags.text.toString(), send = true, file = false) }
            )
        }
        NookQuietButton(stringResource(R.string.stickers_save_to_pack), {
            viewModel.save(tags.text.toString(), send = false, file = true)
        })
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        if (canSend) {
            NookQuietButton(stringResource(R.string.stickers_send_and_save), {
                viewModel.save(tags.text.toString(), send = true, file = true)
            })
        }
        NookQuietButton(stringResource(R.string.stickers_back_to_edit), viewModel::backToEditing)
    }
}

// Sized by its view, not by a screen density, like the chat's sticker cache.
@android.annotation.SuppressLint("UseKtx")
private fun unscaled(bitmap: android.graphics.Bitmap): Drawable = BitmapDrawable(null, bitmap)

/** The result exactly as the partner's phone plays it: the platform decoder over the canonical bytes, in memory. */
private fun decode(bytes: ByteArray): Drawable? = try {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
    } else {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { unscaled(it) }
    }
} catch (_: java.io.IOException) {
    null
}

@Composable
private fun Failed(code: ErrorCode, viewModel: StickerEditorViewModel, onClose: () -> Unit) {
    val message = when (code) {
        ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED -> R.string.stickers_too_big
        ErrorCode.MEDIA_UNSUPPORTED_FORMAT, ErrorCode.MEDIA_DECODER_FAILURE -> R.string.stickers_unsupported
        else -> R.string.stickers_failed
    }
    Caption(stringResource(message))
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        if (code == ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED) {
            NookPrimaryButton(stringResource(R.string.stickers_back_to_edit), viewModel::backToEditing)
        }
        NookQuietButton(stringResource(R.string.stickers_close), onClose)
    }
}

@Composable
private fun TextEntry(color: Color, onAdd: (String, TextFont) -> Unit, onCancel: () -> Unit) {
    val text = rememberTextFieldState()
    var font by remember { mutableStateOf(TextFont.Hand) }
    Column(
        Modifier.fillMaxWidth().background(Nook.colors.surfaceRaised, Nook.shapes.card).padding(Nook.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
    ) {
        NookTextField(text, stringResource(R.string.stickers_text_hint), Overlay.MAX_CHARS)
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)) {
            TextFont.entries.forEach { entry -> Chip(stringResource(entry.label()), font == entry) { font = entry } }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            NookPrimaryButton(stringResource(R.string.stickers_add_text), {
                val words = text.text.toString().trim()
                if (words.isNotEmpty()) onAdd(words, font)
            })
            NookQuietButton(stringResource(R.string.stickers_cancel), onCancel)
        }
        Box(Modifier.size(SWATCH).background(color, CircleShape))
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label, style = Nook.type.label, maxLines = 1) })
}

/**
 * A drawing colour (ADR-122): a 28 dp dot inside a 48 dp target, named for TalkBack and read as selected, since the
 * colour alone says nothing to someone who cannot see it.
 */
@Composable
private fun Swatch(color: Color, name: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(Nook.spacing.minTouchTarget)
            .clip(CircleShape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = name },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(SWATCH)
                .background(color, CircleShape)
                .border(if (selected) 3.dp else 1.dp, Nook.colors.textPrimary, CircleShape),
        )
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

private fun Tool.label(): Int = when (this) {
    Tool.Move -> R.string.stickers_tool_move
    Tool.Erase -> R.string.stickers_tool_erase
    Tool.Restore -> R.string.stickers_tool_restore
    Tool.Lasso -> R.string.stickers_tool_lasso
    Tool.Draw -> R.string.stickers_tool_draw
    Tool.Text -> R.string.stickers_tool_text
}

private fun StickerShape.label(): Int = when (this) {
    StickerShape.Free -> R.string.stickers_shape_free
    StickerShape.Square -> R.string.stickers_shape_square
    StickerShape.Circle -> R.string.stickers_shape_circle
    StickerShape.RoundedSquare -> R.string.stickers_shape_rounded
    StickerShape.Heart -> R.string.stickers_shape_heart
    StickerShape.Star -> R.string.stickers_shape_star
}

private fun TextFont.label(): Int = when (this) {
    TextFont.Sans -> R.string.stickers_font_sans
    TextFont.Serif -> R.string.stickers_font_serif
    TextFont.Hand -> R.string.stickers_font_hand
}

private fun PlayMode.label(): Int = when (this) {
    PlayMode.Loop -> R.string.stickers_mode_loop
    PlayMode.Reverse -> R.string.stickers_mode_reverse
    PlayMode.Boomerang -> R.string.stickers_mode_boomerang
}

private val SWATCHES = listOf(
    Color.White,
    Color.Black,
    Color(0xFFE8517A),
    Color(0xFFF5C451),
    Color(0xFF7DB7E8),
    Color(0xFF7B4B94),
)

/** The swatches' names, in the order of [SWATCHES]. */
private val SWATCH_NAMES = listOf(
    R.string.stickers_color_white,
    R.string.stickers_color_black,
    R.string.stickers_color_rose,
    R.string.stickers_color_yellow,
    R.string.stickers_color_blue,
    R.string.stickers_color_plum,
)
private val FPS = listOf(10, 15, 20)
private val RESULT_SIZE = 220.dp
private val SWATCH = 28.dp
private const val MIN_SCALE = 0.2f
private const val MAX_SCALE = 8f
private const val ERASE_WIDTH = 0.06f
private const val DRAW_WIDTH = 0.02f
private const val KILO = 1024
private const val NEAR_LIMIT = 1_200 * 1024
private const val MAX_TAGS_TEXT = 100
