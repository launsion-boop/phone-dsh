// PdshBadge: a status or label chip that is only read, never tapped.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow

public enum class PdshBadgeVariant { Neutral, Success, Danger, Warning, Dot }

/**
 * A status badge. `Neutral` is `surface.muted` with `text.secondary`; the three
 * status variants sit on a 12% tint of their status colour (danger/warning label
 * in that colour, success label in `text.secondary` for contrast); `Dot` is a dot
 * plus text with no fill, its dot taking [dotTone] (a status variant, default
 * `Success`; `Neutral`/`Dot` give a muted dot).
 *
 * Meaning is carried by [text], never by colour alone.
 */
@Composable
public fun PdshBadge(
    text: String,
    modifier: Modifier = Modifier,
    variant: PdshBadgeVariant = PdshBadgeVariant.Neutral,
    dotTone: PdshBadgeVariant = PdshBadgeVariant.Success,
) {
    val colors = PdshDs.colors
    // Counters and codes in a badge keep their digits the same width.
    val style = PdshDs.type.tag.copy(fontFeatureSettings = "tnum")
    fun statusColor(v: PdshBadgeVariant): Color = when (v) {
        PdshBadgeVariant.Success -> colors.statusSuccess
        PdshBadgeVariant.Danger -> colors.statusDanger
        PdshBadgeVariant.Warning -> colors.statusWarning
        PdshBadgeVariant.Neutral, PdshBadgeVariant.Dot -> colors.iconMuted
    }
    if (variant == PdshBadgeVariant.Dot) {
        Row(
            modifier = modifier
                .defaultMinSize(minHeight = DsSize.badgeHeight)
                .semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(DsSize.statusDot)
                    .background(statusColor(dotTone), CircleShape)
                    .testTag(PdshDsTags.BADGE_DOT),
            )
            BasicText(
                text = pdshLocalize(text),
                style = style.copy(color = colors.textSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = DsSpace.gapIconText).testTag(PdshDsTags.BADGE_LABEL),
            )
        }
        return
    }
    val ink: Color
    val fill: Color
    if (variant == PdshBadgeVariant.Neutral) {
        ink = colors.textSecondary
        fill = colors.surfaceMuted
    } else {
        // `status.success` never writes text (2.1:1 on white), so a
        // success badge keeps the status colour on its tint only and its label in
        // `text.secondary`; danger and warning pass 4.5:1 and keep their ink.
        val tone = statusColor(variant)
        fill = tone.copy(alpha = tone.alpha * DsOpacity.BADGE_TINT)
        ink = if (variant == PdshBadgeVariant.Success) colors.textSecondary else tone
    }
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = DsSize.badgeHeight)
            .background(fill, RoundedCornerShape(DsRadius.chip))
            .padding(horizontal = DsSpace.s10)
            .semantics(mergeDescendants = true) {},
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = pdshLocalize(text),
            style = style.copy(color = ink),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(PdshDsTags.BADGE_LABEL),
        )
    }
}
