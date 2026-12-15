// SPDX-License-Identifier: MIT
package com.phonedsh.ui.page

import androidx.compose.foundation.Canvas
import com.phonedsh.ui.i18n.localizedDescription
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.surface.SettingsNavBar
import com.phonedsh.ui.theme.LocalUiTokens

/** The circular back control and inline title used by these product pages. */
@Composable
internal fun ProductNavigationBar(
    title: String,
    onBack: () -> Unit,
    leadingInset: Dp = com.phonedsh.ui.HomeMetrics.navTop / 2,
    topOffset: Dp = LocalUiTokens.current.spacing.iconText,
) {
    SettingsNavBar(title = title, modifier = Modifier.padding(top = topOffset), leading = {
        val ink = LocalUiTokens.current.colors.textPrimary
        Box(Modifier.padding(start = leadingInset).size(com.phonedsh.ui.HomeMetrics.navButton).clip(CircleShape)
            .background(LocalUiTokens.current.colors.surface)
            .clickable(role = Role.Button, onClick = onBack)
            .localizedDescription(UiStrings.BACK), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(com.phonedsh.ui.HomeMetrics.contentInset)) {
                val path = Path().apply {
                    moveTo(size.width * .64f, size.height * .15f)
                    lineTo(size.width * .3f, size.height * .5f)
                    lineTo(size.width * .64f, size.height * .85f)
                }
                val strokeWidth = (com.phonedsh.ui.HomeMetrics.NAV_TOP_PT * 0.3f).dp
                drawPath(path, ink, style = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round))
            }
        }
    })
}
