// PdshDialog: confirm / blocking message.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import com.phonedsh.ui.i18n.BasicText
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.window.DialogProperties
import com.phonedsh.ui.theme.PdshAlertDialog

/**
 * A confirmation dialog.
 *
 * Spec:
 * - Single implementation: delegates to `PdshAlertDialog` (theme package: token
 *   container, window system-bar sync); only the content is ds.
 * - Anatomy: [title] says the consequence (`type.headline`), optional [message]
 *   (`type.secondary`, `text.secondary`), a [dismissLabel] button (Tertiary)
 *   and a [confirmLabel] button (Primary, or `Destructive` when
 *   [isDestructive]: ink `status.danger`, never a red block). Both are
 *   `PdshButton` Medium, so each is >= 48 dp.
 * - A dismiss button is mandatory: a dialog is never a dead end, and the
 *   destructive default focus is Cancel.
 * - States: confirm default / loading ([isLoading]: spinner, width kept, and
 *   outside-tap / back dismissal is blocked while the request runs) / disabled.
 * - Accessibility: title is a heading; buttons read their labels.
 */
@Composable
public fun PdshDialog(
    title: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    dismissLabel: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    message: String? = null,
    isDestructive: Boolean = false,
    isLoading: Boolean = false,
    isConfirmEnabled: Boolean = true,
) {
    val colors = PdshDs.colors
    PdshAlertDialog(
        onDismissRequest = { if (!isLoading) onDismiss() },
        modifier = modifier,
        properties = DialogProperties(dismissOnBackPress = !isLoading, dismissOnClickOutside = !isLoading),
        title = {
            BasicText(
                text = pdshLocalize(title),
                style = PdshDs.type.headline.copy(color = colors.textPrimary, fontWeight = FontWeight.SemiBold),
                modifier = Modifier.semantics { heading() }.testTag(PdshDsTags.DIALOG_TITLE),
            )
        },
        text = message?.let {
            {
                BasicText(
                    text = pdshLocalize(it),
                    style = PdshDs.type.secondary.copy(color = colors.textSecondary),
                    modifier = Modifier.testTag(PdshDsTags.DIALOG_MESSAGE),
                )
            }
        },
        dismissButton = {
            PdshButton(
                title = dismissLabel,
                onClick = onDismiss,
                variant = PdshButtonVariant.Tertiary,
                size = PdshButtonSize.Medium,
                fullWidth = false,
                isEnabled = !isLoading,
                modifier = Modifier.testTag(PdshDsTags.DIALOG_DISMISS),
            )
        },
        confirmButton = {
            PdshButton(
                title = confirmLabel,
                onClick = onConfirm,
                variant = if (isDestructive) PdshButtonVariant.Destructive else PdshButtonVariant.Primary,
                size = PdshButtonSize.Medium,
                fullWidth = false,
                isLoading = isLoading,
                isEnabled = isConfirmEnabled,
                modifier = Modifier.testTag(PdshDsTags.DIALOG_CONFIRM),
            )
        },
    )
}
