package nook.feature.planner.doodle

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import nook.core.designsystem.color.ColorMath
import nook.core.designsystem.color.PartnerAccent
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDropdownMenu
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.feature.planner.R
import nook.feature.planner.countdown.rememberReduceMotion

/**
 * Shared doodle boards (UX_SPEC.md 3.15, COUPLE_FEATURES.md D6, ADR-115): the boards, and one board open to draw on.
 * Both partners see and draw on the same boards. A board opens in place of the overview, and Back returns to it.
 */
@Composable
fun DoodleScreen(viewModel: DoodleViewModel, onBack: () -> Unit) {
    val boards by viewModel.boards.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf<Int?>(null) }
    LaunchedEffect(open) { viewModel.open(open) }
    val current = open
    if (current == null) {
        Overview(boards, viewModel, onBack = onBack, onOpen = { open = it })
        return
    }
    val close = { open = null }
    BackHandler(onBack = close)
    // Deleted on the other phone while open (or not yet read back after being made here): back to the overview
    // unless it shows up within a moment.
    if (boards.loaded && current !in boards.places) {
        LaunchedEffect(current) {
            delay(MISSING_GRACE_MILLIS)
            close()
        }
    }
    BoardPage(current, viewModel, onBack = close)
}

@Composable
private fun Overview(boards: BoardsUi, viewModel: DoodleViewModel, onBack: () -> Unit, onOpen: (Int) -> Unit) {
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val create = { viewModel.createBoard(onOpen) }
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(R.string.doodle_title),
            onBack = onBack,
            backLabel = stringResource(R.string.doodle_back),
            actions = {
                if (boards.canCreate && boards.places.isNotEmpty()) {
                    NookCompactButton(
                        text = stringResource(R.string.doodle_new),
                        onClick = create,
                        modifier = Modifier.padding(end = Nook.spacing.xs),
                    )
                }
            },
        )
        ProblemBanner(problem, viewModel::dismissProblem, full = R.string.doodle_full_boards)
        if (boards.loaded && boards.places.isEmpty()) {
            NookEmptyState(
                headline = stringResource(R.string.doodle_empty_headline),
                caption = stringResource(R.string.doodle_empty_caption),
                motifDescription = stringResource(R.string.doodle_empty_motif),
                action = stringResource(R.string.doodle_empty_action),
                onAction = create,
            )
            return@Column
        }
        LazyColumn(
            Modifier.fillMaxSize().navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            items(boards.places, key = { it }) { place ->
                NookListRow(
                    title = stringResource(R.string.doodle_board_name, place),
                    icon = NookIcons.Edit,
                    iconTint = Nook.colors.us,
                    onClick = { onOpen(place) },
                    trailing = { NookChevron() },
                    modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH).padding(horizontal = Nook.spacing.xs),
                )
            }
            item(key = "footer") {
                val text = if (boards.canCreate) R.string.doodle_footer else R.string.doodle_full_boards
                Text(
                    text = stringResource(text),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH).padding(Nook.spacing.lg),
                )
            }
        }
    }
}

@Composable
private fun BoardPage(place: Int, viewModel: DoodleViewModel, onBack: () -> Unit) {
    val loaded by viewModel.frame.collectAsStateWithLifecycle()
    val pending by viewModel.pending.collectAsStateWithLifecycle()
    val pen by viewModel.pen.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    // A frame of the board opened before this one is never shown here.
    val frame = loaded?.takeIf { it.snapshot.place == place }
    val total = (frame?.strokes?.size ?: 0) + pending.size
    val canDraw = frame?.snapshot?.canDraw ?: false
    val inks = rememberDoodleInks()
    var confirm by rememberSaveable { mutableStateOf<Confirm?>(null) }
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(R.string.doodle_board_name, place),
            subtitle = if (total == 0) {
                stringResource(R.string.doodle_no_strokes)
            } else {
                pluralStringResource(R.plurals.doodle_strokes, total, total)
            },
            onBack = onBack,
            backLabel = stringResource(R.string.doodle_back),
            actions = {
                NookIconButton(
                    icon = NookIcons.Replay,
                    label = stringResource(R.string.doodle_undo),
                    onClick = viewModel::undo,
                    enabled = frame?.snapshot?.canUndo == true || pending.isNotEmpty(),
                )
                BoardMenu(onClear = { confirm = Confirm.Clear }, onDelete = { confirm = Confirm.Delete })
            },
        )
        ProblemBanner(problem, viewModel::dismissProblem)
        if (frame != null && !canDraw && problem == null) ProblemBanner(DoodleProblem.Full, onDismiss = null)
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(Nook.spacing.md),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .aspectRatio(BoardSpace.ASPECT)
                    .clip(Nook.shapes.card)
                    .background(Nook.colors.surface),
            ) {
                DoodleCanvas(
                    frame = frame,
                    pending = pending,
                    inks = inks,
                    pen = pen,
                    enabled = canDraw,
                    description = if (total == 0) {
                        stringResource(R.string.doodle_canvas_empty)
                    } else {
                        pluralStringResource(R.plurals.doodle_canvas_description, total, total)
                    },
                    onStroke = viewModel::commit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        PenBar(pen, inks, onChoose = viewModel::choose)
    }
    when (confirm) {
        Confirm.Clear -> NookConfirmDialog(
            title = stringResource(R.string.doodle_clear_title),
            body = stringResource(R.string.doodle_clear_body),
            confirmText = stringResource(R.string.doodle_clear),
            dismissText = stringResource(R.string.doodle_keep),
            onConfirm = {
                confirm = null
                viewModel.clear()
            },
            onDismiss = { confirm = null },
            danger = true,
        )
        Confirm.Delete -> NookConfirmDialog(
            title = stringResource(R.string.doodle_delete_title),
            body = stringResource(R.string.doodle_delete_body),
            confirmText = stringResource(R.string.doodle_delete),
            dismissText = stringResource(R.string.doodle_keep),
            onConfirm = {
                confirm = null
                viewModel.deleteBoard(onDone = onBack)
            },
            onDismiss = { confirm = null },
            danger = true,
        )
        null -> Unit
    }
}

private enum class Confirm { Clear, Delete }

@Composable
private fun BoardMenu(onClear: () -> Unit, onDelete: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        NookIconButton(
            icon = NookIcons.More,
            label = stringResource(R.string.doodle_more),
            onClick = { expanded = true },
        )
        NookDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            MenuItem(R.string.doodle_clear) {
                expanded = false
                onClear()
            }
            MenuItem(R.string.doodle_delete) {
                expanded = false
                onDelete()
            }
        }
    }
}

@Composable
private fun MenuItem(label: Int, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label), style = Nook.type.body, color = Nook.colors.danger) },
        onClick = onClick,
        modifier = Modifier.heightIn(min = Nook.spacing.minTouchTarget),
    )
}

/** The pen: three widths, then the inks (scrolling sideways on narrow phones). Every chip is a 48 dp target. */
@Composable
private fun PenBar(pen: Pen, inks: List<Color>, onChoose: (Pen) -> Unit) {
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = Nook.spacing.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            PenWidth.entries.forEach { width ->
                Chip(
                    selected = pen.width == width,
                    label = stringResource(WIDTH_LABELS.getValue(width)),
                    onClick = { onChoose(pen.copy(width = width)) },
                ) {
                    Box(Modifier.size(DOT_SIZES.getValue(width)).clip(CircleShape).background(inks[pen.ink]))
                }
            }
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = Nook.spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
        ) {
            inks.forEachIndexed { index, ink ->
                Chip(
                    selected = pen.ink == index,
                    label = stringResource(INK_LABELS[index]),
                    onClick = { onChoose(pen.copy(ink = index)) },
                ) {
                    Box(Modifier.size(SWATCH).clip(CircleShape).background(ink))
                }
            }
        }
    }
}

/**
 * A choice in the pen bar: a 48 dp round target, read as a radio button with its [label]. The selected one has a ring
 * that grows in over the short duration, or appears at once with reduce motion.
 */
@Composable
private fun Chip(selected: Boolean, label: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    val reduce = rememberReduceMotion()
    val ring by animateDpAsState(
        targetValue = if (selected) RING else 0.dp,
        animationSpec = tween(if (reduce) 0 else Nook.motion.shortMillis),
        label = "pen ring",
    )
    Box(
        Modifier
            .size(Nook.spacing.minTouchTarget)
            .clip(CircleShape)
            .border(ring, Nook.colors.textPrimary, CircleShape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun ProblemBanner(problem: DoodleProblem?, onDismiss: (() -> Unit)?, full: Int = R.string.doodle_full) {
    problem ?: return
    NookBanner(
        text = stringResource(
            when (problem) {
                DoodleProblem.Full -> full
                DoodleProblem.Locked -> R.string.doodle_problem_locked
                DoodleProblem.Failed -> R.string.doodle_problem_other
            },
        ),
        modifier = Modifier.padding(horizontal = Nook.spacing.md),
        action = onDismiss?.let { stringResource(R.string.doodle_problem_dismiss) },
        onAction = onDismiss,
    )
}

/**
 * The design palette's inks (ADR-115 item 4): the primary text tone, then seven of the couple accents
 * (COUPLE_UI_AND_ASSETS.md section 1.2), each raised to 3:1 against the board's surface so every stroke stays visible
 * in every theme. An ink is an index, so both phones draw a stroke in the same named ink, in their own theme.
 */
@Composable
internal fun rememberDoodleInks(): List<Color> {
    val surface = Nook.colors.surface
    val text = Nook.colors.textPrimary
    return remember(surface, text) {
        val background = surface.toArgb() and RGB
        listOf(text) + ACCENTS.map { accent ->
            Color(OPAQUE or (ColorMath.ensureContrast(accent.rgb, background, ColorMath.AA_LARGE) and RGB))
        }
    }
}

private val ACCENTS = listOf(
    PartnerAccent.Ember,
    PartnerAccent.Rose,
    PartnerAccent.Honey,
    PartnerAccent.Sage,
    PartnerAccent.Teal,
    PartnerAccent.Sky,
    PartnerAccent.Lavender,
)
private val INK_LABELS = listOf(
    R.string.doodle_ink_0,
    R.string.doodle_ink_1,
    R.string.doodle_ink_2,
    R.string.doodle_ink_3,
    R.string.doodle_ink_4,
    R.string.doodle_ink_5,
    R.string.doodle_ink_6,
    R.string.doodle_ink_7,
)
private val WIDTH_LABELS = mapOf(
    PenWidth.Fine to R.string.doodle_pen_fine,
    PenWidth.Medium to R.string.doodle_pen_medium,
    PenWidth.Bold to R.string.doodle_pen_bold,
)
private val DOT_SIZES: Map<PenWidth, Dp> =
    mapOf(PenWidth.Fine to 6.dp, PenWidth.Medium to 12.dp, PenWidth.Bold to 20.dp)
private val SWATCH = 32.dp
private val RING = 2.dp
private val PAGE_MAX_WIDTH = 560.dp
private const val RGB = 0xFFFFFF
private const val OPAQUE = -0x1000000
private const val MISSING_GRACE_MILLIS = 1_500L
