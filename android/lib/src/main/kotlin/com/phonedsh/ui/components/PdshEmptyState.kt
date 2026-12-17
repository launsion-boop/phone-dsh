// PdshEmptyState: nothing to show, and what to do next.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.layout.Arrangement
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView

public enum class PdshEmptyStateVariant { Empty, NoResults, Error, Offline }

/**
 * An empty region, centred in the space it is given.
 *
 * `Error` requires [onAction] (retry) and `NoResults` offers "clear filters" when
 * [onAction] is set; labels default per variant and may be overridden by
 * [actionLabel]. [artwork] replaces the default icon (an avatar, a fish).
 */
@Composable
public fun PdshEmptyState(
    title: String,
    modifier: Modifier = Modifier,
    variant: PdshEmptyStateVariant = PdshEmptyStateVariant.Empty,
    body: String? = null,
    icon: PdshIcon? = null,
    artwork: (@Composable () -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    require(variant != PdshEmptyStateVariant.Error || onAction != null) {
        "PdshEmptyState(Error) must carry a retry action"
    }
    val colors = PdshDs.colors
    val type = PdshDs.type
    val glyph = icon ?: when (variant) {
        PdshEmptyStateVariant.Empty -> PdshIcon.TRAY
        PdshEmptyStateVariant.NoResults -> PdshIcon.SEARCH
        PdshEmptyStateVariant.Error -> PdshIcon.WARNING
        PdshEmptyStateVariant.Offline -> PdshIcon.NETWORK
    }
    val label = actionLabel ?: when (variant) {
        PdshEmptyStateVariant.NoResults -> pdshText("清除筛选", "Clear Filters")
        PdshEmptyStateVariant.Error -> pdshText("重试", "Retry")
        PdshEmptyStateVariant.Offline -> pdshText("重试", "Retry")
        PdshEmptyStateVariant.Empty -> ""
    }
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = DsSize.emptyStateMaxWidth),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(DsSpace.s8),
        ) {
            if (artwork != null) artwork() else PdshIconView(glyph, DsSize.emptyStateIcon, colors.iconMuted, null)
            BasicText(
                text = pdshLocalize(title),
                style = type.headline.copy(color = colors.textPrimary, textAlign = TextAlign.Center),
                modifier = Modifier.semantics { heading() }.testTag(PdshDsTags.EMPTY_TITLE),
            )
            if (body != null) {
                BasicText(
                    text = pdshLocalize(body),
                    style = type.secondary.copy(color = colors.textSecondary, textAlign = TextAlign.Center),
                    modifier = Modifier.testTag(PdshDsTags.EMPTY_BODY),
                )
            }
            if (onAction != null && label.isNotEmpty()) {
                PdshButton(
                    title = label,
                    onClick = onAction,
                    variant = PdshButtonVariant.Secondary,
                    size = PdshButtonSize.Medium,
                    fullWidth = false,
                    modifier = Modifier.testTag(PdshDsTags.EMPTY_ACTION),
                )
            }
        }
    }
}
