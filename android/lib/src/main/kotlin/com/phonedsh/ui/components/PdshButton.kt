// PdshButton: every text button on a page.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.clickable
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.press.primaryPressed

public enum class PdshButtonVariant { Primary, Secondary, Tertiary, Destructive }

/**
 * `Compact` is the Bot-card button: a 38 pill with the semibold `secondary` label
 * (iOS `BotDeviceWelcomeCard` and Bot card actions: 13.5pt semibold, minHeight 38,
 * Capsule). Use it when two actions share a card row so labels never truncate.
 */
public enum class PdshButtonSize { Large, Medium, Small, Inline, Compact }

/** The visual height of a size; the tappable box is never below [DsSize.touchTarget]. */
public val PdshButtonSize.height: Dp
    get() = when (this) {
        PdshButtonSize.Large -> DsSize.buttonLarge
        PdshButtonSize.Medium -> DsSize.buttonMedium
        PdshButtonSize.Small -> DsSize.buttonSmall
        PdshButtonSize.Inline -> DsSize.buttonInline
        PdshButtonSize.Compact -> DsSize.buttonInline
    }

/**
 * One text button.
 *
 * - `Primary` (fill.primary), `Secondary` (surface.muted), `Tertiary` (no fill) and
 *   `Destructive` (no fill, status.danger ink; never a red block).
 * - `isLoading` keeps the label in layout (invisible) so the width never changes,
 *   shows a spinner over it, and blocks clicks.
 * - `Small`/`Inline` are shorter than 44, so the clickable box around them is 44 high.
 * - Press and disabled follow `interaction.pressed` through `Modifier.primaryPressed`
 *   (content 0.8 while pressed, fill 0.25 when disabled).
 *
 * @param title the already-localised action label; it is also the accessibility label.
 * @param fullWidth fill the available width; defaults to true for [PdshButtonSize.Large].
 */
@Composable
public fun PdshButton(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: PdshButtonVariant = PdshButtonVariant.Primary,
    size: PdshButtonSize = PdshButtonSize.Large,
    icon: PdshIcon? = null,
    isLoading: Boolean = false,
    isEnabled: Boolean = true,
    fullWidth: Boolean = size == PdshButtonSize.Large,
) {
    val colors = PdshDs.colors
    val type = PdshDs.type
    val interaction = remember { MutableInteractionSource() }
    val fill: Color
    val ink: Color
    when (variant) {
        PdshButtonVariant.Primary -> { fill = colors.fillPrimary; ink = colors.inkOnPrimary }
        PdshButtonVariant.Secondary -> { fill = colors.surfaceMuted; ink = colors.textPrimary }
        PdshButtonVariant.Tertiary -> { fill = Color.Transparent; ink = colors.textPrimary }
        PdshButtonVariant.Destructive -> { fill = Color.Transparent; ink = colors.statusDanger }
    }
    val shape = if (size == PdshButtonSize.Inline) {
        RoundedCornerShape(DsRadius.control)
    } else {
        RoundedCornerShape(percent = DsRadius.PILL_PERCENT)
    }
    val labelStyle = when (size) {
        PdshButtonSize.Large, PdshButtonSize.Medium -> type.headline
        PdshButtonSize.Small, PdshButtonSize.Inline, PdshButtonSize.Compact ->
            type.secondary.copy(fontWeight = FontWeight.SemiBold)
    }.copy(color = ink)
    val horizontalPadding = if (size == PdshButtonSize.Inline) DsSpace.s14 else DsSpace.s16
    val visualHeight = size.height
    val loadingLabel = pdshText("正在处理", "Working")
    val active = isEnabled && !isLoading
    // The primary variant keeps its label opaque and fades only the fill (the
    // `HomePrimaryButtonStyle` rule); the other variants have no fill to fade.
    val contentAlpha = if (!isEnabled && variant != PdshButtonVariant.Primary) DsOpacity.disabled else 1f

    Box(
        modifier = modifier
            .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = maxOf(visualHeight, DsSize.touchTarget))
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = active,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics(mergeDescendants = true) {
                if (isLoading) stateDescription = loadingLabel
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
                .height(visualHeight)
                .primaryPressed(interaction, backgroundColor = fill, shape = shape, enabled = isEnabled)
                .padding(horizontal = horizontalPadding),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier.alpha(if (isLoading) 0f else contentAlpha),
                horizontalArrangement = Arrangement.spacedBy(DsSpace.gapIconText, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (icon != null) {
                    PdshIconView(icon, DsSize.iconSmall, ink, null, Modifier.testTag(PdshDsTags.BUTTON_ICON))
                }
                BasicText(
                    text = pdshLocalize(title),
                    style = labelStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag(PdshDsTags.BUTTON_LABEL),
                )
            }
            if (isLoading) {
                // matchParentSize: the spinner is painted over the label's box and
                // never takes part in measurement, so loading cannot change the width.
                Box(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                    DsSpinner(tint = ink, tag = PdshDsTags.BUTTON_SPINNER)
                }
            }
        }
    }
}
