// Token colours and shared Material 3 overlay wrappers (menus, dialogs, sheets).
// SPDX-License-Identifier: MIT
//
// `PdshTheme` bridges `MaterialTheme` and `LocalContentColor` to the single
// `UiTokens` table via [pdshMaterialColorScheme]. Business pages use
// [PdshDropdownMenu], [PdshMenuDivider], [pdshMenuItemColors] and
// [PdshAlertDialog] so corners, surface tones, item inks, divider strokes and
// secondary-window system-bar glyph appearance stay uniform in light and dark
// modes.
package com.phonedsh.ui.theme

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.MenuItemColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.PopupProperties

/** Default corner radius for [PdshDropdownMenu] surfaces. */
public val PDSH_DROPDOWN_MENU_CORNER_DP: Dp = 22.dp

/** Default corner radius for [PdshAlertDialog] surfaces. */
public val PDSH_ALERT_DIALOG_CORNER_DP: Dp = 24.dp

/** The two colours one Material overlay needs. */
@Immutable
internal data class MaterialSurfaceColors(
    val container: Color,
    val content: Color,
)

/**
 * Dialog surface: the input/sheet-card token, with primary text ink.
 * Retained for existing callers that read explicit dialog surface tokens.
 */
internal fun materialDialogColors(tokens: UiTokens): MaterialSurfaceColors =
    MaterialSurfaceColors(container = tokens.colors.input, content = tokens.colors.textPrimary)

/**
 * Sheet surface: the page token, with primary text ink.
 *
 * Kept separate from [materialDialogColors] because the two Material components
 * expose different parameters (`textContentColor` vs `contentColor`) and a
 * future visual change to one must not silently move the other.
 */
internal fun materialSheetColors(tokens: UiTokens): MaterialSurfaceColors =
    MaterialSurfaceColors(container = tokens.colors.page, content = tokens.colors.textPrimary)

/**
 * Synchronises the enclosing Dialog window's status/navigation bar glyph
 * appearance with [darkTheme], preventing secondary windows from flipping light
 * status bar icons to white-on-white.
 */
@Composable
public fun SyncDialogWindowSystemBars(darkTheme: Boolean = LocalUiDarkTheme.current) {
    if (LocalInspectionMode.current) return
    val view = LocalView.current
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        applySystemBarAppearance(window, view, darkTheme)
    }
}

/**
 * Tokenised [MenuItemColors] for Material 3 `DropdownMenuItem` rows.
 *
 * Binds normal text to `textPrimary`, destructive text/icons to `danger`,
 * leading/trailing icons to `textSecondary`, and disabled info headers to
 * `textTertiary` so dark menus never render black text on a dark surface.
 */
@Composable
public fun pdshMenuItemColors(
    tokens: UiTokens = LocalUiTokens.current,
    destructive: Boolean = false,
): MenuItemColors {
    val textInk = if (destructive) tokens.colors.danger else tokens.colors.textPrimary
    val iconInk = if (destructive) tokens.colors.danger else tokens.colors.textSecondary
    return MenuDefaults.itemColors(
        textColor = textInk,
        leadingIconColor = iconInk,
        trailingIconColor = iconInk,
        disabledTextColor = tokens.colors.textTertiary,
        disabledLeadingIconColor = tokens.colors.iconMuted,
        disabledTrailingIconColor = tokens.colors.iconMuted,
    )
}

/** Tokenised horizontal divider for dropdown and context menus. */
@Composable
public fun PdshMenuDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        color = LocalUiTokens.current.colors.borderList,
    )
}

/**
 * Shared dropdown menu surface bound to [UiTokens].
 *
 * Supplies unified rounded corners, `tokens.colors.surface` container fill and
 * `LocalContentColor = tokens.colors.textPrimary` so every menu row inherits
 * high-contrast ink in both light and dark modes.
 */
@Composable
public fun PdshDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    scrollState: ScrollState = rememberScrollState(),
    properties: PopupProperties = PopupProperties(focusable = true),
    shape: Shape = RoundedCornerShape(PDSH_DROPDOWN_MENU_CORNER_DP),
    containerColor: Color = LocalUiTokens.current.colors.surface,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tokens = LocalUiTokens.current
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        offset = offset,
        scrollState = scrollState,
        properties = properties,
        shape = shape,
        containerColor = containerColor,
    ) {
        CompositionLocalProvider(LocalContentColor provides tokens.colors.textPrimary) {
            content()
        }
    }
}

/**
 * Shared custom dialog wrapper that keeps the secondary dialog window's
 * status/navigation bar glyph polarity synchronised with [LocalUiDarkTheme].
 */
@Composable
public fun PdshDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit,
) {
    val darkTheme = LocalUiDarkTheme.current
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = properties,
    ) {
        SyncDialogWindowSystemBars(darkTheme)
        content()
    }
}

/**
 * Shared alert dialog bound to [UiTokens] with automatic dialog-window system
 * bar appearance synchronisation.
 */
@Composable
public fun PdshAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    shape: Shape = RoundedCornerShape(PDSH_ALERT_DIALOG_CORNER_DP),
    containerColor: Color = LocalUiTokens.current.colors.surface,
    iconContentColor: Color = LocalUiTokens.current.colors.textSecondary,
    titleContentColor: Color = LocalUiTokens.current.colors.textPrimary,
    textContentColor: Color = LocalUiTokens.current.colors.textSecondary,
    properties: DialogProperties = DialogProperties(),
) {
    val darkTheme = LocalUiDarkTheme.current
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            SyncDialogWindowSystemBars(darkTheme)
            confirmButton()
        },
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
        properties = properties,
    )
}
