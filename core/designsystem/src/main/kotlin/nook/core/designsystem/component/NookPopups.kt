// ADR-097 amendment M1: the one file allowed the raw dialog and popup composables, mirroring config/forbidden-apis.txt,
// which exempts this file alone. Every other file in Nook goes through the wrappers below.
@file:Suppress("ForbiddenImport")

package nook.core.designsystem.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.DatePickerColors
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MenuDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.PopupProperties
import nook.core.designsystem.pip.DialogWindows
import nook.core.designsystem.pip.LocalPictureInPicture

/*
 * Every dialog and popup window in Nook (ADR-097 amendment M1). A dialog or popup is a window of its own, which the
 * activity's picture-in-picture layers cannot blank, so each wrapper:
 * - composes nothing while the activity is in picture in picture ([LocalPictureInPicture]): a dialog that would open
 *   then never gets a window;
 * - holds a [DialogWindows] handle for as long as its window can exist, so picture in picture is refused meanwhile,
 *   and a window that opens while one is open is closed at once (the activity and its task finish; the dialog may
 *   draw in the small window for a frame or two before the recomposition removes it).
 *
 * Parameters and defaults are those of the wrapped composables, so a call site changes only the name. O(1) each.
 */

/** Holds a [DialogWindows] handle while composed; taken before the window shows and released after it is gone. */
@Composable
private fun DialogWindowPresence() {
    DisposableEffect(Unit) {
        val handle = DialogWindows.present()
        onDispose { handle.close() }
    }
}

/** `androidx.compose.ui.window.Dialog`, never in picture in picture and counted in [DialogWindows]. */
@Composable
fun NookDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit,
) {
    if (LocalPictureInPicture.current) return
    // Before the dialog: effects run in order, so the handle is held before the window shows and released after the
    // dialog's own effect dismissed it.
    DialogWindowPresence()
    Dialog(onDismissRequest = onDismissRequest, properties = properties, content = content)
}

/** Material 3 `AlertDialog`, never in picture in picture and counted in [DialogWindows]. */
@Suppress("LongParameterList") // The wrapped composable's own parameters, unchanged.
@Composable
fun NookAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    icon: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = AlertDialogDefaults.containerColor,
    iconContentColor: Color = AlertDialogDefaults.iconContentColor,
    titleContentColor: Color = AlertDialogDefaults.titleContentColor,
    textContentColor: Color = AlertDialogDefaults.textContentColor,
    tonalElevation: Dp = AlertDialogDefaults.TonalElevation,
    properties: DialogProperties = DialogProperties(),
) {
    if (LocalPictureInPicture.current) return
    DialogWindowPresence()
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = modifier,
        dismissButton = dismissButton,
        icon = icon,
        title = title,
        text = text,
        shape = shape,
        containerColor = containerColor,
        iconContentColor = iconContentColor,
        titleContentColor = titleContentColor,
        textContentColor = textContentColor,
        tonalElevation = tonalElevation,
        properties = properties,
    )
}

/** Material 3 `DatePickerDialog`, never in picture in picture and counted in [DialogWindows]. */
@Suppress("LongParameterList") // The wrapped composable's own parameters, unchanged.
@Composable
fun NookDatePickerDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    shape: Shape = DatePickerDefaults.shape,
    tonalElevation: Dp = DatePickerDefaults.TonalElevation,
    colors: DatePickerColors = DatePickerDefaults.colors(),
    properties: DialogProperties = DialogProperties(usePlatformDefaultWidth = false),
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalPictureInPicture.current) return
    DialogWindowPresence()
    DatePickerDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = modifier,
        dismissButton = dismissButton,
        shape = shape,
        tonalElevation = tonalElevation,
        colors = colors,
        properties = properties,
        content = content,
    )
}

/**
 * Material 3 `DropdownMenu`, never in picture in picture and counted in [DialogWindows]. The menu's popup exists while
 * [expanded] and through its exit animation, so the handle is held while [expanded] and also from inside the popup's
 * own content, which is composed exactly while the popup exists.
 */
@Suppress("LongParameterList") // The wrapped composable's own parameters, unchanged.
@Composable
fun NookDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    scrollState: ScrollState = rememberScrollState(),
    properties: PopupProperties = PopupProperties(focusable = true),
    shape: Shape = MenuDefaults.shape,
    containerColor: Color = MenuDefaults.containerColor,
    tonalElevation: Dp = MenuDefaults.TonalElevation,
    shadowElevation: Dp = MenuDefaults.ShadowElevation,
    border: BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalPictureInPicture.current) return
    if (expanded) DialogWindowPresence()
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        offset = offset,
        scrollState = scrollState,
        properties = properties,
        shape = shape,
        containerColor = containerColor,
        tonalElevation = tonalElevation,
        shadowElevation = shadowElevation,
        border = border,
    ) {
        DialogWindowPresence()
        content()
    }
}
