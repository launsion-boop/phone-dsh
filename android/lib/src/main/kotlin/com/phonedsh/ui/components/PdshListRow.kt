// PdshListRow: one row of a grouped list.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.clickable
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import com.phonedsh.ui.press.rowPressed
import com.phonedsh.ui.surface.SettingsChevron
import com.phonedsh.ui.surface.SettingsSwitch

public enum class PdshListRowVariant { Navigation, Value, Toggle, Action, Custom }

/**
 * One list row. Variants:
 *
 * - `Navigation`: optional [value] (or [valueContent], which replaces the value text, e.g. a
 *   `PdshBadge` dot) then a chevron; needs [onClick].
 * - `Value`: read-only [value] on the trailing side (clickable only if [onClick] is set).
 * - `Toggle`: a switch bound to [checked]/[onCheckedChange]; the whole row toggles.
 * - `Action`: the title *is* the action; [isDestructive] inks it `status.danger`.
 * - `Custom`: any [trailing] content (a small button, a badge, a check).
 *
 * The row is one accessibility node reading "title, subtitle, value, state"
 * (`stateDescription` overrides the state phrase, [role] the role, e.g. a
 * radio choice). Minimum height is 48 (44 when [compact]). A divider, when
 * [dividerBelow], is drawn over the bottom edge so it never changes the pitch.
 */
@Composable
public fun PdshListRow(
    title: String,
    modifier: Modifier = Modifier,
    variant: PdshListRowVariant = PdshListRowVariant.Navigation,
    subtitle: String? = null,
    value: String? = null,
    valueContent: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    checked: Boolean = false,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    isEnabled: Boolean = true,
    isDestructive: Boolean = false,
    role: Role? = null,
    stateDescription: String? = null,
    compact: Boolean = false,
    dividerBelow: Boolean = false,
    dividerInset: androidx.compose.ui.unit.Dp = DsSpace.s16,
) {
    val colors = PdshDs.colors
    val type = PdshDs.type
    val spokenState = stateDescription?.let { pdshLocalize(it) }
    val interaction = remember { MutableInteractionSource() }
    val titleInk = when {
        !isEnabled -> colors.textTertiary
        variant == PdshListRowVariant.Action && isDestructive -> colors.statusDanger
        else -> colors.textPrimary
    }
    val secondaryInk = if (isEnabled) colors.textSecondary else colors.textTertiary
    val interactive = when (variant) {
        PdshListRowVariant.Toggle -> onCheckedChange != null
        else -> onClick != null
    }

    val pressFeedback = Modifier.rowPressed(interaction, enabled = isEnabled && interactive)
    val gesture = when {
        variant == PdshListRowVariant.Toggle && onCheckedChange != null -> Modifier.toggleable(
            value = checked,
            interactionSource = interaction,
            indication = null,
            enabled = isEnabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        )
        variant != PdshListRowVariant.Toggle && onClick != null -> Modifier.clickable(
            interactionSource = interaction,
            indication = null,
            enabled = isEnabled,
            role = role ?: Role.Button,
            onClick = onClick,
        )
        else -> Modifier
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(pressFeedback)
            .then(gesture)
            .semantics(mergeDescendants = true) {
                if (spokenState != null) this.stateDescription = spokenState
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (compact) DsSize.listRowCompactMin else DsSize.listRowMin)
                .padding(horizontal = DsSpace.s16, vertical = DsSpace.s6),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DsSpace.s12),
        ) {
            if (leading != null) leading()
            Column(modifier = Modifier.weight(1f)) {
                BasicText(
                    text = pdshLocalize(title),
                    style = type.listItem.copy(color = titleInk),
                    modifier = Modifier.testTag(PdshDsTags.ROW_TITLE),
                )
                if (subtitle != null) {
                    BasicText(
                        text = pdshLocalize(subtitle),
                        style = type.caption.copy(color = secondaryInk),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag(PdshDsTags.ROW_SUBTITLE),
                    )
                }
            }
            when (variant) {
                PdshListRowVariant.Navigation -> {
                    if (valueContent != null) valueContent() else if (value != null) RowValue(value, secondaryInk)
                    SettingsChevron(modifier = Modifier.testTag(PdshDsTags.ROW_CHEVRON), tint = colors.iconMuted)
                }
                PdshListRowVariant.Value -> if (value != null) RowValue(value, secondaryInk)
                PdshListRowVariant.Toggle -> SettingsSwitch(
                    checked = checked,
                    enabled = isEnabled,
                    modifier = Modifier.testTag(PdshDsTags.ROW_SWITCH),
                )
                PdshListRowVariant.Action -> Unit
                PdshListRowVariant.Custom -> trailing?.invoke()
            }
        }
        if (dividerBelow) {
            PdshDivider(modifier = Modifier.align(Alignment.BottomCenter), inset = dividerInset)
        }
    }
}

@Composable
private fun RowValue(value: String, ink: androidx.compose.ui.graphics.Color) {
    BasicText(
        text = pdshLocalize(value),
        style = PdshDs.type.listItem.copy(color = ink, fontFeatureSettings = "tnum"),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag(PdshDsTags.ROW_VALUE),
    )
}
