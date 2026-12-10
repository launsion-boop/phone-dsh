// Shared top-right dual-action header pill ("connect device + more") (BUG-AND-702).
// SPDX-License-Identifier: MIT
//
// Unifies the floating capsule shared by `ChatHeader` and `BotHeader`: strict
// Capsule clipping on the outer pill, two equal 44dp halves clipped to their
// respective end caps, and a shared online-device status indicator + overflow
// menu anchor slot.
package com.phonedsh.ui.surface

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.theme.LocalUiTokens

/**
 * Floating 92x44dp dual-action capsule hosting the device-connection button on
 * the leading half and the overflow menu trigger on the trailing half.
 */
@Composable
public fun PdshHeaderActionPill(
    hasOnlineDevices: Boolean,
    onDeviceClick: () -> Unit,
    onMenuClick: () -> Unit,
    modifier: Modifier = Modifier,
    deviceTestTag: String? = null,
    menuTestTag: String? = null,
    leadingIcon: PdshIcon = PdshIcon.DEVICE_RADIO,
    trailingIcon: PdshIcon = PdshIcon.CHAT_MORE,
    leadingContentDescription: String? = null,
    showOnlineDot: Boolean = hasOnlineDevices,
    deviceIconSize: Dp = 17.dp,
    menuIconSize: Dp = 17.dp,
    deviceDotSize: Dp = 8.dp,
    deviceDotInset: Dp = 7.dp,
    deviceDotBorder: Dp = 1.5.dp,
    menuContentDescription: String = "更多",
    menuContent: @Composable BoxScope.() -> Unit = {},
) {
    val tokens = LocalUiTokens.current
    val capsuleShape = RoundedCornerShape(percent = 50)
    val shadowColor = Color.Black.copy(alpha = tokens.shadow.floatingOpacity)
    val resolvedLeadingDescription = leadingContentDescription ?: if (hasOnlineDevices) {
        "连接设备，有在线设备"
    } else {
        "连接设备"
    }

    // The outer Row's uniform capsule `.clip(capsuleShape)` clips both 46x44 halves'
    // outer semicircle corners (including their 6% PdshPressIndication overlays) while
    // keeping their center seam straight. Avoid inner asymmetric half-capsule `.clip`
    // layers: Compose's OutlineResolver checks non-uniform RoundRects via Path.op(Intersect),
    // which returns empty in Robolectric and marks hit-test `isInLayer = false`, letting a
    // full-height `pointerInput` sibling behind `PdshChatScaffold`'s `topChrome` steal taps.
    Row(
        modifier = modifier
            .size(width = HomeMetrics.navPillWidth, height = HomeMetrics.navButton)
            .shadow(
                elevation = tokens.shadow.floatingRadius,
                shape = capsuleShape,
                clip = false,
                ambientColor = shadowColor,
                spotColor = shadowColor,
            )
            .clip(capsuleShape)
            .background(tokens.colors.surface, capsuleShape)
            .border(tokens.stroke.hairline, tokens.colors.borderList, capsuleShape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clickable(role = Role.Button, onClick = onDeviceClick)
                .semantics {
                    contentDescription = resolvedLeadingDescription
                }
                .then(if (deviceTestTag != null) Modifier.testTag(deviceTestTag) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            PdshIconView(
                icon = leadingIcon,
                size = deviceIconSize,
                tint = tokens.colors.primaryButton,
                contentDescription = null,
            )
            if (showOnlineDot) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = deviceDotInset, end = deviceDotInset)
                        .size(deviceDotSize)
                        .clip(CircleShape)
                        .background(tokens.colors.homeSuccess)
                        .border(deviceDotBorder, tokens.colors.surface, CircleShape),
                )
            }
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(role = Role.Button, onClick = onMenuClick)
                    .semantics { contentDescription = menuContentDescription }
                    .then(if (menuTestTag != null) Modifier.testTag(menuTestTag) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                PdshIconView(
                    icon = trailingIcon,
                    size = menuIconSize,
                    tint = tokens.colors.primaryButton,
                    contentDescription = null,
                )
            }
            menuContent()
        }
    }
}
