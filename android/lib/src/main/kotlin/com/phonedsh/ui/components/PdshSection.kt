// PdshSection: title + grouped card + footnote.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView

/**
 * A group of related rows. [title] is a heading (`type.secondary`, `text.secondary`,
 * indented [DsSpace.insetSectionLabel] so it lines up with the row content — the
 * same look as the settings chrome's section label), the card is `surface.card` with `radius.listCard` and a
 * 16 side margin, [headerAction] is an optional trailing header slot (e.g. a small
 * text button; clickable content must itself be >= 48 high), [footnote] is `type.secondary` in `text.secondary`, indented like the title (tagged [footnoteTag]). Rows decide their own
 * dividers (`dividerBelow`), the last row passes none.
 */
@Composable
public fun PdshSection(
    modifier: Modifier = Modifier,
    title: String? = null,
    footnote: String? = null,
    footnoteIcon: PdshIcon? = null,
    footnoteTag: String = PdshDsTags.SECTION_FOOTNOTE,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = PdshDs.colors
    val type = PdshDs.type
    Column(modifier = modifier.fillMaxWidth()) {
        if (title != null && headerAction != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = DsSpace.insetSectionLabel, end = DsSpace.insetChrome),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(DsSpace.s8),
            ) {
                BasicText(
                    text = pdshLocalize(title),
                    style = type.secondary.copy(color = colors.textSecondary),
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() }
                        .testTag(PdshDsTags.SECTION_TITLE),
                )
                headerAction()
            }
        } else if (title != null) {
            BasicText(
                text = pdshLocalize(title),
                style = type.secondary.copy(color = colors.textSecondary),
                modifier = Modifier
                    .padding(start = DsSpace.insetSectionLabel, end = DsSpace.insetPage, bottom = DsSpace.gapRelated)
                    .semantics { heading() }
                    .testTag(PdshDsTags.SECTION_TITLE),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = DsSpace.insetChrome)
                .clip(RoundedCornerShape(DsRadius.listCard))
                .background(colors.surfaceCard)
                .testTag(PdshDsTags.SECTION_CARD),
            content = content,
        )
        if (footnote != null) {
            if (footnoteIcon != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = DsSpace.insetSectionLabel, end = DsSpace.insetPage, top = DsSpace.gapRelated)
                        .testTag(footnoteTag),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(DsSpace.s6),
                ) {
                    PdshIconView(
                        icon = footnoteIcon,
                        size = DsSpace.s14,
                        tint = colors.textSecondary,
                        contentDescription = null,
                        modifier = Modifier.padding(top = DsSpace.s2),
                    )
                    BasicText(
                        text = pdshLocalize(footnote),
                        style = type.secondary.copy(color = colors.textSecondary),
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                BasicText(
                    text = pdshLocalize(footnote),
                    style = type.secondary.copy(color = colors.textSecondary),
                    modifier = Modifier
                        .padding(start = DsSpace.insetSectionLabel, end = DsSpace.insetPage, top = DsSpace.gapRelated)
                        .testTag(footnoteTag),
                )
            }
        }
    }
}
