// PdshTextField: every single-line input.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.surface.SecretVisualTransformation
import com.phonedsh.ui.surface.secretInputSemantics

public enum class PdshKeyboard { Text, Phone, Number, Password, Url }

/**
 * A single-line text field.
 *
 * Anatomy: optional [label], a [DsSize.textField]-high box (`radius.control`,
 * `bg.page`, hairline border, 16 start / 8 end padding), an optional
 * [trailingAction] inside the box (a `PdshButton` with `Inline` size), and an
 * optional helper or error line. Border states: rest `border.default`, focused
 * `text.primary` at 60%, error `status.danger`, disabled keeps rest border with
 * tertiary ink. The placeholder is one line and ellipsised.
 *
 * Secure fields ([isSecure] or [PdshKeyboard.Password]) mask the text, mark the
 * node as a password for accessibility, turn off autocorrect, and add a
 * show/hide toggle. A visible [label] is required unless [labelledExternally] says a
 * heading above the field names it; placeholder-only fields are rejected. The spoken label is [label], else [placeholder]; an error is
 * a polite live region plus the semantics `error`.
 */
@Composable
public fun PdshTextField(
    text: String,
    onTextChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    label: String? = null,
    keyboard: PdshKeyboard = PdshKeyboard.Text,
    isSecure: Boolean = keyboard == PdshKeyboard.Password,
    monospace: Boolean = false,
    trailingAction: (@Composable () -> Unit)? = null,
    helper: String? = null,
    error: String? = null,
    isEnabled: Boolean = true,
    labelledExternally: Boolean = false,
) {
    // an input needs a visible title or an external label; the
    // placeholder colour is below 4.5:1 and cannot carry the field's purpose.
    require(label != null || labelledExternally) {
        "PdshTextField needs a visible label (or labelledExternally = true when a heading above it names it)"
    }
    val colors = PdshDs.colors
    val type = PdshDs.type
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var revealed by remember { mutableStateOf(false) }
    val masked = isSecure && !revealed
    val borderColor = when {
        error != null -> colors.statusDanger
        focused && isEnabled -> colors.textPrimary.copy(alpha = colors.textPrimary.alpha * DsOpacity.FOCUS_BORDER)
        else -> colors.borderDefault
    }
    val ink = if (isEnabled) colors.textPrimary else colors.textTertiary
    val fieldStyle = type.callout.copy(
        color = ink,
        fontFamily = if (monospace) FontFamily.Monospace else type.callout.fontFamily,
    )
    val spoken = pdshLocalize(label ?: placeholder)
    val spokenError = error?.let { pdshLocalize(it) }
    val keyboardType = when (keyboard) {
        PdshKeyboard.Text -> KeyboardType.Text
        PdshKeyboard.Phone -> KeyboardType.Phone
        PdshKeyboard.Number -> KeyboardType.Number
        PdshKeyboard.Password -> KeyboardType.Password
        PdshKeyboard.Url -> KeyboardType.Uri
    }
    val secret = isSecure || keyboard == PdshKeyboard.Password
    val showLabel = pdshText("显示", "Show")
    val hideLabel = pdshText("隐藏", "Hide")

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(DsSpace.s6)) {
        if (label != null) {
            BasicText(
                text = pdshLocalize(label),
                style = type.listItem.copy(color = colors.textPrimary, fontWeight = FontWeight.SemiBold),
                modifier = Modifier.testTag(PdshDsTags.FIELD_LABEL),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = DsSize.textField)
                .background(colors.bgPage, RoundedCornerShape(DsRadius.control))
                .border(DsSize.hairline, borderColor, RoundedCornerShape(DsRadius.control))
                .padding(start = DsSpace.s16, end = DsSpace.s8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DsSpace.s8),
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                BasicTextField(
                    value = text,
                    onValueChange = onTextChange,
                    enabled = isEnabled,
                    singleLine = true,
                    interactionSource = interaction,
                    textStyle = fieldStyle,
                    cursorBrush = SolidColor(colors.textPrimary),
                    visualTransformation = if (masked) SecretVisualTransformation else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = keyboardType,
                        autoCorrectEnabled = !secret,
                        capitalization = if (secret || keyboard == PdshKeyboard.Url) KeyboardCapitalization.None else KeyboardCapitalization.Sentences,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (secret) Modifier.secretInputSemantics() else Modifier)
                        .semantics {
                            contentDescription = spoken
                            if (spokenError != null) this.error(spokenError)
                        }
                        .testTag(PdshDsTags.FIELD_INPUT),
                )
                if (text.isEmpty()) {
                    BasicText(
                        text = pdshLocalize(placeholder),
                        style = fieldStyle.copy(color = colors.textPlaceholder),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag(PdshDsTags.FIELD_PLACEHOLDER),
                    )
                }
            }
            if (secret) {
                PdshButton(
                    title = if (revealed) hideLabel else showLabel,
                    onClick = { revealed = !revealed },
                    variant = PdshButtonVariant.Tertiary,
                    size = PdshButtonSize.Small,
                    fullWidth = false,
                    isEnabled = isEnabled,
                    modifier = Modifier.testTag(PdshDsTags.FIELD_SECURE_TOGGLE),
                )
            }
            if (trailingAction != null) {
                Box(modifier = Modifier.testTag(PdshDsTags.FIELD_TRAILING)) { trailingAction() }
            }
        }
        if (error != null) {
            BasicText(
                text = pdshLocalize(error),
                style = type.caption.copy(color = colors.statusDanger),
                modifier = Modifier
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag(PdshDsTags.FIELD_ERROR),
            )
        } else if (helper != null) {
            BasicText(
                text = pdshLocalize(helper),
                style = type.caption.copy(color = colors.textSecondary),
                modifier = Modifier.testTag(PdshDsTags.FIELD_HELPER),
            )
        }
    }
}
