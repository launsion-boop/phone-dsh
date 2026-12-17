// PdshCard: the one flat card surface.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.ui.press.rowPressed

/**
 * A card: `surface.card`, `radius.card`, `inset.card` padding and a hairline
 * `border.default` outline.
 *
 * Spec:
 * - Purpose: group one self-contained unit of content (Bot cards, approvals,
 *   progress). It replaces `BotCardSurface`; a list of homogeneous rows uses
 *   `PdshSection`, not a stack of cards.
 * - Anatomy: optional header row ([title] `type.listItem` 600 + [tag] slot,
 *   usually a `PdshBadge`), [content] body, optional [actions] footer row
 *   (`PdshButton` small/medium, right aligned, `gap.related` apart).
 * - States: static by default. With [onClick] the whole card is one button
 *   (pressed fill through `rowPressed`, min height `touchTarget`); then the
 *   card must not contain other clickables.
 * - Accessibility: [title] is a heading; a clickable card reads as one node.
 * - Not covered: the Bot tone wash (`BotCardSurface.accentTone`); a tone is a
 *   `PdshBadge` in [tag], never a tinted card.
 */
@Composable
public fun PdshCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    /** Optional glyph before [title] (`icon.small`, `text.primary`), e.g. the device welcome card. */
    leadingIcon: com.phonedsh.ui.icon.PdshIcon? = null,
    tag: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = PdshDs.colors
    val shape = RoundedCornerShape(DsRadius.card)
    val interaction = remember { MutableInteractionSource() }
    val gesture = if (onClick != null) {
        Modifier
            .heightIn(min = DsSize.touchTarget)
            .rowPressed(interaction, enabled = true)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {}
    } else {
        Modifier
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceCard)
            .border(DsSize.hairline, colors.borderDefault, shape)
            .then(gesture)
            .padding(DsSpace.insetCard),
        verticalArrangement = Arrangement.spacedBy(DsSpace.gapRelated),
    ) {
        if (title != null || tag != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DsSpace.gapRelated),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (leadingIcon != null) {
                    com.phonedsh.ui.icon.PdshIconView(
                        icon = leadingIcon,
                        size = DsSize.iconSmall,
                        tint = colors.textPrimary,
                        contentDescription = null,
                    )
                }
                if (title != null) {
                    BasicText(
                        text = pdshLocalize(title),
                        style = PdshDs.type.listItem.copy(color = colors.textPrimary, fontWeight = FontWeight.SemiBold),
                        modifier = Modifier
                            .weight(1f)
                            .semantics { heading() }
                            .testTag(PdshDsTags.CARD_TITLE),
                    )
                } else {
                    Row(Modifier.weight(1f)) {}
                }
                if (tag != null) {
                    Row(Modifier.testTag(PdshDsTags.CARD_TAG)) { tag() }
                }
            }
        }
        content()
        if (actions != null) {
            Row(
                modifier = Modifier.fillMaxWidth().testTag(PdshDsTags.CARD_ACTIONS),
                horizontalArrangement = Arrangement.spacedBy(DsSpace.gapRelated, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                content = actions,
            )
        }
    }
}
