// PdshBanner: the one inline notice.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.phonedsh.ui.i18n.pdshText
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView

public enum class PdshBannerVariant { Info, Warning, Danger, Success }

/**
 * An inline notice on `surface.card` with the variant colour on the icon only.
 *
 * Fail-loud: a `Danger` banner must carry a retry/next action ([actionLabel] and
 * [onAction]); building one without it throws instead of showing a dead end.
 * The text region is a polite live region so a banner that appears is announced.
 */
@Composable
public fun PdshBanner(
    body: String,
    modifier: Modifier = Modifier,
    variant: PdshBannerVariant = PdshBannerVariant.Info,
    title: String? = null,
    icon: PdshIcon? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    require(variant != PdshBannerVariant.Danger || (actionLabel != null && onAction != null)) {
        "PdshBanner(Danger) must carry a retry action"
    }
    val colors = PdshDs.colors
    val type = PdshDs.type
    val tint: Color = when (variant) {
        PdshBannerVariant.Info -> colors.textSecondary
        PdshBannerVariant.Warning -> colors.statusWarning
        PdshBannerVariant.Danger -> colors.statusDanger
        PdshBannerVariant.Success -> colors.statusSuccess
    }
    val glyph = icon ?: when (variant) {
        PdshBannerVariant.Info -> PdshIcon.INFO
        PdshBannerVariant.Warning, PdshBannerVariant.Danger -> PdshIcon.WARNING
        PdshBannerVariant.Success -> PdshIcon.CHECK
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surfaceCard, RoundedCornerShape(DsRadius.card))
            .padding(DsSpace.insetCard),
        horizontalArrangement = Arrangement.spacedBy(DsSpace.s10),
        verticalAlignment = Alignment.Top,
    ) {
        PdshIconView(glyph, DsSize.iconSmall, tint, null)
        Column(
            modifier = Modifier
                .weight(1f)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(DsSpace.s2),
        ) {
            if (title != null) {
                BasicText(
                    text = pdshLocalize(title),
                    style = type.listItem.copy(color = colors.textPrimary, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.testTag(PdshDsTags.BANNER_TITLE),
                )
            }
            BasicText(
                text = pdshLocalize(body),
                style = type.secondary.copy(color = colors.textSecondary),
                modifier = Modifier.testTag(PdshDsTags.BANNER_BODY),
            )
            if (actionLabel != null && onAction != null) {
                PdshButton(
                    title = actionLabel,
                    onClick = onAction,
                    variant = PdshButtonVariant.Secondary,
                    size = PdshButtonSize.Small,
                    modifier = Modifier.padding(top = DsSpace.s6).testTag(PdshDsTags.BANNER_ACTION),
                )
            }
        }
        if (onDismiss != null) {
            PdshIconButton(
                icon = PdshIcon.CLOSE,
                contentDescription = pdshText("关闭提示", "Dismiss"),
                onClick = onDismiss,
                size = PdshIconButtonSize.Small,
                modifier = Modifier.size(DsSize.touchTarget).testTag(PdshDsTags.BANNER_DISMISS),
            )
        }
    }
}
