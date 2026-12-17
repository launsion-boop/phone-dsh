// PdshChip: a selectable filter chip or a one-shot prompt chip.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.border
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.press.primaryPressed

/** `Filter` toggles a selection; `Action` runs once (Bot welcome prompt chips). */
public enum class PdshChipVariant { Filter, Action }

/**
 * A pill chip, single line with a trailing ellipsis.
 *
 * Spec:
 * - Purpose: pick a filter value (`Filter`, keeps [selected]) or fire a suggested
 *   prompt (`Action`, never selected). Not a status label: use `PdshBadge`.
 * - Anatomy: optional [icon] (`icon.small`), label (`type.secondary` 600), pill
 *   shape (`radius.pill`) on a visual height of `button.small`; the tappable box
 *   is padded to `touchTarget` (48) so two stacked chips never overlap targets.
 * - Fill: Filter unselected `surface.muted` / `text.primary`; Filter selected
 *   `fill.primary` / `ink.onPrimary`; Action `surface.card` + hairline
 *   `border.default` / `text.primary`.
 * - States: default, pressed (`motion.press`, content 0.8 through
 *   `primaryPressed`), selected (Filter), disabled (fill 0.25, label 0.25).
 * - Accessibility: the label is the spoken text; Filter exposes `selected`;
 *   role is Button.
 * - Do not give the chip `fillMaxWidth` inside a flow row; it wraps its label.
 */
@Composable
public fun PdshChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: PdshChipVariant = PdshChipVariant.Filter,
    selected: Boolean = false,
    icon: PdshIcon? = null,
    isEnabled: Boolean = true,
) {
    val colors = PdshDs.colors
    val interaction = remember { MutableInteractionSource() }
    val isSelected = variant == PdshChipVariant.Filter && selected
    val fill: Color = when {
        isSelected -> colors.fillPrimary
        variant == PdshChipVariant.Action -> colors.surfaceCard
        else -> colors.surfaceMuted
    }
    val ink: Color = if (isSelected) colors.inkOnPrimary else colors.textPrimary
    val shape = RoundedCornerShape(percent = DsRadius.PILL_PERCENT)
    Box(
        modifier = modifier
            .heightIn(min = DsSize.touchTarget)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = isEnabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics(mergeDescendants = true) {
                if (variant == PdshChipVariant.Filter) this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = DsSize.buttonSmall)
                .primaryPressed(interaction, backgroundColor = fill, shape = shape, enabled = isEnabled)
                .then(
                    if (variant == PdshChipVariant.Action) {
                        Modifier.border(DsSize.hairline, colors.borderDefault, shape)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = DsSpace.s14),
            horizontalArrangement = Arrangement.spacedBy(DsSpace.gapIconText, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                PdshIconView(icon, DsSize.iconSmall, ink, null, Modifier.testTag(PdshDsTags.CHIP_ICON))
            }
            BasicText(
                text = pdshLocalize(label),
                style = PdshDs.type.secondary.copy(color = ink, fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag(PdshDsTags.CHIP_LABEL),
            )
        }
    }
}
