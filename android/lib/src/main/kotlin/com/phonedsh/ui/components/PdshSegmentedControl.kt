// PdshSegmentedControl: pick one of 2..5 peers.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign

/** One segment: the visible, already-localised [label] (also its spoken text). */
public data class PdshSegment(public val label: String, public val isEnabled: Boolean = true)

/**
 * A segmented control (the Discover tab bar's look: `surface.muted` track with a
 * hairline, the selected segment lifted onto `surface.card`).
 *
 * Spec:
 * - Purpose: switch between peer views or one-of-N values, 2 to 5 segments, short
 *   labels. More options or long labels: a `PdshMenu` or a list.
 * - Anatomy: track (`radius.control`, inset `space.2`) containing equal-width
 *   segments; segment visual min height `segmentedHeight` (32) grows with
 *   large type; every segment is a tappable box of at least `touchTarget` (48).
 * - States: selected (`surface.card` + hairline, `text.primary` 600),
 *   unselected (`text.secondary` 500), pressed (`motion.press` is carried by
 *   the selection change itself), disabled (`text.tertiary`).
 * - Accessibility: the group is a selectable group; each segment is Role.Tab
 *   with `selected`. Colour is never the only selected cue: weight and the
 *   lifted card change too.
 * - Reduced motion: no animation exists to remove.
 */
@Composable
public fun PdshSegmentedControl(
    segments: List<PdshSegment>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    require(segments.size in 2..5) { "PdshSegmentedControl takes 2..5 segments, got ${segments.size}" }
    val colors = PdshDs.colors
    val trackShape = RoundedCornerShape(DsRadius.control)
    val segmentShape = RoundedCornerShape(DsRadius.control - DsSpace.s2)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = DsSize.touchTarget),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(trackShape)
                .background(colors.surfaceMuted)
                .border(DsSize.hairline, colors.borderDefault, trackShape)
                .padding(DsSpace.s2)
                .selectableGroup()
                .testTag(PdshDsTags.SEGMENT_TRACK),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(DsSpace.s2),
        ) {
            segments.forEachIndexed { index, segment ->
                val isSelected = index == selectedIndex
                val ink: Color = when {
                    !segment.isEnabled -> colors.textTertiary
                    isSelected -> colors.textPrimary
                    else -> colors.textSecondary
                }
                // The tappable box is the full-height cell; the lifted visual sits inside it.
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = DsSize.touchTarget - DsSpace.s2 * 2)
                        .selectable(
                            selected = isSelected,
                            enabled = segment.isEnabled,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Tab,
                            onClick = { onSelect(index) },
                        )
                        .testTag(PdshDsTags.segment(index)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = DsSize.segmentedHeight)
                            .clip(segmentShape)
                            .background(if (isSelected) colors.surfaceCard else Color.Transparent)
                            .then(
                                if (isSelected) {
                                    Modifier.border(DsSize.hairline, colors.borderDefault, segmentShape)
                                } else {
                                    Modifier
                                },
                            )
                            .padding(horizontal = DsSpace.s8),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = pdshLocalize(segment.label),
                            style = PdshDs.type.listItem.copy(
                                color = ink,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                textAlign = TextAlign.Center,
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
