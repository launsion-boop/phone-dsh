// PdshMenu: dropdown and long-press context menu.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.material3.DropdownMenuItem
import com.phonedsh.ui.i18n.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpOffset
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.theme.PdshDropdownMenu
import com.phonedsh.ui.theme.PdshMenuDivider
import com.phonedsh.ui.theme.pdshMenuItemColors

/** One menu row. [isInfo] rows are explanatory text with no action. */
public data class PdshMenuItem(
    public val label: String,
    public val onClick: () -> Unit = {},
    public val icon: PdshIcon? = null,
    public val isDestructive: Boolean = false,
    public val isEnabled: Boolean = true,
    public val dividerBefore: Boolean = false,
    public val isInfo: Boolean = false,
)

/**
 * A popup menu of [items] anchored to its parent box.
 *
 * Spec:
 * - Single implementation: `PdshDropdownMenu` (token surface, ink) and
 *   `pdshMenuItemColors`; the contract-driven long-press menu
 *   (`PdshContextMenu`, interaction.md section 3) uses the same two pieces.
 * - Anatomy: rows >= 48 dp high, `type.body` label, optional leading icon,
 *   hairline divider before a row, destructive rows in `status.danger`.
 * - Behaviour: choosing a row closes the menu first, then runs its action once.
 * - Accessibility: rows are menu items with their label; info rows are plain text.
 * - Use for "more actions on one item", up to about 7 rows.
 */
@Composable
public fun PdshMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    items: List<PdshMenuItem>,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(DsSpace.s0, DsSpace.s0),
) {
    PdshDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.testTag(PdshDsTags.MENU),
        offset = offset,
    ) {
        items.forEachIndexed { index, item ->
            if (item.dividerBefore) PdshMenuDivider(Modifier.testTag(PdshDsTags.MENU_DIVIDER))
            if (item.isInfo) {
                BasicText(
                    text = pdshLocalize(item.label),
                    style = PdshDs.type.secondary.copy(color = PdshDs.colors.textSecondary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = DsSize.touchTarget)
                        .padding(horizontal = DsSpace.s16, vertical = DsSpace.s12)
                        .testTag(PdshDsTags.menuItem(index)),
                )
            } else {
                DropdownMenuItem(
                    text = { Text(pdshLocalize(item.label), style = PdshDs.type.body) },
                    leadingIcon = item.icon?.let { icon ->
                        {
                            PdshIconView(
                                icon, DsSize.iconSmall,
                                if (item.isDestructive) PdshDs.colors.statusDanger else PdshDs.colors.textSecondary,
                                null,
                            )
                        }
                    },
                    enabled = item.isEnabled,
                    colors = pdshMenuItemColors(destructive = item.isDestructive),
                    onClick = {
                        onDismissRequest()
                        item.onClick()
                    },
                    modifier = Modifier.testTag(PdshDsTags.menuItem(index)),
                )
            }
        }
    }
}

/**
 * Context-menu variant: wraps [content]; a long press opens a [PdshMenu] on the
 * same box (anchored to the pressed row) and a tap runs [onClick]. The anchor is
 * a `Role.Button` only when [onClick] is set. Long press is not the only path to
 * an action: callers must keep each action reachable elsewhere or add a
 * "more" icon button that opens [PdshMenu] directly.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
public fun PdshMenuAnchor(
    items: List<PdshMenuItem>,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .testTag(PdshDsTags.MENU_ANCHOR)
            .combinedClickable(
                role = if (onClick != null) Role.Button else null,
                onClick = { onClick?.invoke() },
                onLongClick = { if (items.isNotEmpty()) expanded = true },
            ),
        contentAlignment = Alignment.TopStart,
    ) {
        content()
        PdshMenu(expanded = expanded, onDismissRequest = { expanded = false }, items = items)
    }
}
