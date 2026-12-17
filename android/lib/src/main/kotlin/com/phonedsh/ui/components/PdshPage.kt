// PdshPage: the page frame and navigation bar.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.theme.LocalUiTokens

/**
 * A page: `bg.page`, a navigation bar, a scrolling content column and an optional
 * pinned bottom action.
 *
 * The bar is a 44 `Filled` [PdshIconButton] back control at the start (only when
 * [onBack] is set), the title in `type.navTitle` centred, and up to two trailing
 * [actions]. [embedded] drops the bar for a page that is a tab body whose shell
 * already drew one. Content blocks are separated by `gap.paragraph`; the bottom
 * action sits above the keyboard and the navigation bar.
 */
@Composable
public fun PdshPage(
    title: String?,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
    bottomAction: (@Composable () -> Unit)? = null,
    embedded: Boolean = false,
    rootTag: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = PdshDs.colors
    val geometry = LocalUiTokens.current.geometry
    Column(
        modifier = modifier
            .then(if (rootTag != null) Modifier.testTag(rootTag) else Modifier)
            .testTag(PdshDsTags.PAGE_ROOT)
            .fillMaxSize()
            .background(colors.bgPage)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        if (!embedded) {
            // Shared with the settings bar: the title never slides under a side control.
            com.phonedsh.ui.surface.PdshBarLayout(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .defaultMinSize(minHeight = geometry.pageHeaderMinHeight)
                    .padding(horizontal = geometry.pageOuterMarginH),
                leading = {
                    if (onBack != null) {
                        PdshIconButton(
                            icon = PdshIcon.CHEVRON_LEFT,
                            contentDescription = pdshText("返回", "Back"),
                            onClick = onBack,
                            variant = PdshIconButtonVariant.Filled,
                        )
                    }
                },
                title = {
                    if (title != null) {
                        BasicText(
                            text = pdshLocalize(title),
                            style = PdshDs.type.navTitle.copy(color = colors.textPrimary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                },
                trailing = {
                    if (actions != null) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(DsSpace.s8),
                            verticalAlignment = Alignment.CenterVertically,
                            content = actions,
                        )
                    }
                },
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .then(if (bottomAction == null) Modifier.navigationBarsPadding() else Modifier)
                .verticalScroll(rememberScrollState())
                .padding(top = DsSpace.s16, bottom = DsSpace.s16),
            verticalArrangement = Arrangement.spacedBy(DsSpace.gapParagraph),
            content = content,
        )
        if (bottomAction != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .navigationBarsPadding()
                    .padding(horizontal = DsSpace.insetPage, vertical = DsSpace.s12)
                    .testTag(PdshDsTags.PAGE_BOTTOM_ACTION),
            ) { bottomAction() }
        }
    }
}
