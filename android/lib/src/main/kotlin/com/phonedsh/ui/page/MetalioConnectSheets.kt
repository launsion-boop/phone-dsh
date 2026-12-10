// SPDX-License-Identifier: MIT
// Shared models, rows, hardware glyph, and sheet components for MetalioConnectPage.
package com.phonedsh.ui.page

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.theme.LocalUiTokens

public const val DEFAULT_METALIO_DEVICE_NAME: String = "Metalio E-Ink"

@Immutable
public data class MetalioBoundDeviceItem(
    val url: String?,
    val host: String,
    val port: Int,
    val name: String,
    val isOnline: Boolean,
    val isStock: Boolean,
)

@Immutable
public data class MetalioNearbyDeviceItem(
    val name: String,
    val host: String,
    val port: Int,
)

@Immutable
public data class MetalioDeviceDetailsSnapshot(
    val firmwareLabel: String?,
    val sdMounted: Boolean,
    val sdFreeFormatted: String?,
    val installedApps: List<String>,
)

@Immutable
public sealed interface MetalioPairingPhase {
    public data object Starting : MetalioPairingPhase
    public data object Waiting : MetalioPairingPhase
    public data object Approved : MetalioPairingPhase
    public data class Failed(val message: String) : MetalioPairingPhase
}

@Immutable
public data class MetalioPairingTarget(
    val name: String,
    val host: String,
    val port: Int,
)

@Immutable
public data class MetalioConnectFacts(
    val boundDevices: List<MetalioBoundDeviceItem> = emptyList(),
    val nearbyDevices: List<MetalioNearbyDeviceItem> = emptyList(),
    val discovering: Boolean = false,
    val connectingHost: String? = null,
    val activeDetails: MetalioDeviceDetailsSnapshot? = null,
    val pairingTarget: MetalioPairingTarget? = null,
    val pairingPhase: MetalioPairingPhase = MetalioPairingPhase.Starting,
    val lastHost: String = "",
    val pageError: String = "",
)

/** Minimalist Metalio E-Ink hardware glyph matching the v2 connection design. */
@Composable
public fun MetalioHardwareGlyph(
    connected: Boolean,
    size: Dp = 38.dp,
    languageId: String? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val ink = tokens.colors.textPrimary
    val dotColor = if (connected) tokens.colors.success else tokens.colors.warning
    val statusDesc = if (connected) {
        UiStrings.settingsNativeText(languageId, "已连接", "Connected")
    } else {
        UiStrings.settingsNativeText(languageId, "未连接", "Disconnected")
    }
    val corner = size * 0.29f
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
            .background(tokens.colors.page)
            .border(1.dp, tokens.colors.borderList, RoundedCornerShape(corner))
            .semantics { stateDescription = statusDesc },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(size * 0.62f)) {
            val w = this.size.width
            val h = this.size.height
            val bodyW = w * 0.72f
            val bodyH = h * 0.94f
            val bodyLeft = (w - bodyW) / 2f
            val bodyTop = (h - bodyH) / 2f
            drawRoundRect(
                color = ink,
                topLeft = Offset(bodyLeft, bodyTop),
                size = Size(bodyW, bodyH),
                cornerRadius = CornerRadius(3.5.dp.toPx()),
                style = Stroke(width = 1.5.dp.toPx()),
            )
            val screenW = bodyW * 0.68f
            val screenH = bodyH * 0.56f
            val screenLeft = (w - screenW) / 2f
            val screenTop = bodyTop + bodyH * 0.13f
            drawRoundRect(
                color = ink.copy(alpha = 0.6f),
                topLeft = Offset(screenLeft, screenTop),
                size = Size(screenW, screenH),
                cornerRadius = CornerRadius(1.5.dp.toPx()),
                style = Stroke(width = 1.1.dp.toPx()),
            )
            val chinY = bodyTop + bodyH * 0.83f
            drawCircle(
                color = dotColor,
                radius = 1.6.dp.toPx(),
                center = Offset(screenLeft + 1.8.dp.toPx(), chinY),
            )
            drawLine(
                color = ink.copy(alpha = 0.5f),
                start = Offset(screenLeft + screenW * 0.45f, chinY),
                end = Offset(screenLeft + screenW, chinY),
                strokeWidth = 1.4.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

/** Discover-tab entry row opening [MetalioConnectPage] (mirrors iOS `MetalioDiscoverShortcut`). */
@Composable
public fun MetalioDiscoverRow(
    isOnline: Boolean,
    hasBound: Boolean,
    activeHost: String?,
    primaryBoundHost: String?,
    languageId: String?,
    onClick: () -> Unit,
    includeSection: Boolean = true,
    dividerBelow: Boolean = false,
) {
    val tokens = LocalUiTokens.current
    val subtitle = when {
        isOnline -> activeHost.orEmpty()
        !primaryBoundHost.isNullOrBlank() -> primaryBoundHost
        else -> UiStrings.settingsNativeText(
            languageId,
            "局域网免扫码配对与原生应用",
            "Zero-QR LAN pairing & native apps",
        )
    }
    val statusText = when {
        isOnline -> UiStrings.settingsNativeText(languageId, "已连接", "Connected")
        hasBound -> UiStrings.settingsNativeText(languageId, "已配对", "Paired")
        else -> UiStrings.settingsNativeText(languageId, "去连接", "Connect")
    }

    val rowContent: @Composable () -> Unit = {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onClick)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("discover-metalio-connect"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MetalioHardwareGlyph(connected = isOnline, size = 34.dp, languageId = languageId)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = UiStrings.settingsNativeText(languageId, "Metalio 墨水屏", "Metalio E-Ink"),
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = tokens.colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        fontSize = 13.sp,
                        color = tokens.colors.textPlaceholder,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isOnline) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(tokens.colors.success),
                        )
                    }
                    Text(
                        text = statusText,
                        fontSize = 13.sp,
                        fontWeight = if (isOnline) FontWeight.Medium else FontWeight.Normal,
                        color = if (isOnline) tokens.colors.textSecondary else tokens.colors.textPlaceholder,
                    )
                    PdshIconView(
                        icon = PdshIcon.CHEVRON_RIGHT,
                        contentDescription = null,
                        tint = tokens.colors.iconMuted,
                        size = 14.dp,
                    )
                }
            }
            if (dividerBelow) {
                SettingsHairline(modifier = Modifier.padding(start = 62.dp))
            }
        }
    }

    if (includeSection) {
        Column {
            SettingsSectionLabel(
                title = UiStrings.settingsNativeText(languageId, "智能硬件", "Smart hardware"),
            )
            SettingsGroupCard {
                rowContent()
            }
        }
    } else {
        rowContent()
    }
}

/** Page top bar carrying the navigation title for [MetalioConnectPage]. */
@Composable
internal fun MetalioConnectTopBar(
    title: String,
    languageId: String?,
    onBack: () -> Unit,
    trailing: @Composable () -> Unit,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clickable(role = Role.Button, onClick = onBack)
                .testTag("metalio-connect-back"),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(tokens.colors.surface)
                    .border(1.dp, tokens.colors.borderList, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                PdshIconView(
                    icon = PdshIcon.CHEVRON_LEFT,
                    contentDescription = UiStrings.settingsNativeText(languageId, "返回", "Back"),
                    tint = tokens.colors.textPrimary,
                    size = 18.dp,
                )
            }
        }

        Text(
            text = title,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.Center,
            fontSize = 16.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = tokens.colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        trailing()
    }
}

@Composable
internal fun MetalioMoreIconButton(
    languageId: String?,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val moreDesc = UiStrings.settingsNativeText(languageId, "更多", "More")
    Box(
        modifier = Modifier
            .size(48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = moreDesc }
            .testTag("metalio-connect-more"),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(tokens.colors.surface)
                .border(1.dp, tokens.colors.borderList, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.size(16.dp)) {
                val r = 1.4.dp.toPx()
                val cy = size.height / 2f
                val step = size.width / 4f
                for (i in 1..3) {
                    drawCircle(
                        color = tokens.colors.textPrimary,
                        radius = r,
                        center = Offset(step * i, cy),
                    )
                }
            }
        }
    }
}

@Composable
internal fun MetalioInfoIconButton(
    languageId: String?,
    testTag: String,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val infoLabel = UiStrings.settingsNativeText(languageId, "设备详情", "Device details")
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = infoLabel }
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(17.dp)) {
            val stroke = 1.6.dp.toPx()
            val r = (size.minDimension - stroke) / 2f
            drawCircle(
                color = tokens.colors.textPlaceholder,
                radius = r,
                style = Stroke(width = stroke),
            )
            drawCircle(
                color = tokens.colors.textPlaceholder,
                radius = 1.0.dp.toPx(),
                center = Offset(size.width / 2f, size.height * 0.30f),
            )
            drawLine(
                color = tokens.colors.textPlaceholder,
                start = Offset(size.width / 2f, size.height * 0.46f),
                end = Offset(size.width / 2f, size.height * 0.72f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
internal fun MetalioPillButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    loading: Boolean = false,
    testTag: String,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val pillBg = if (primary) tokens.colors.primaryButton else tokens.colors.userBubble
    val pillInk = if (primary) tokens.colors.primaryButtonInk else tokens.colors.textPrimary
    Box(
        modifier = Modifier
            .height(31.dp)
            .clip(CircleShape)
            .background(pillBg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 1.8.dp,
                color = pillInk,
            )
        } else {
            Text(
                text = label,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = pillInk,
            )
        }
    }
}

@Composable
internal fun MetalioSheetButton(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val bg = if (primary) tokens.colors.primaryButton else tokens.colors.userBubble
    val ink = if (primary) tokens.colors.primaryButtonInk else tokens.colors.textPrimary
    Box(
        modifier = modifier
            .height(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = ink,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MetalioDeviceDetailsCard(
    device: MetalioBoundDeviceItem,
    details: MetalioDeviceDetailsSnapshot?,
    languageId: String?,
) {
    val tokens = LocalUiTokens.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(tokens.colors.page),
    ) {
        MetalioDetailRow(
            label = UiStrings.settingsNativeText(languageId, "局域网地址", "LAN address"),
            value = device.host,
            monospace = true,
        )
        val firmwareLabel = details?.firmwareLabel
        if (!firmwareLabel.isNullOrBlank()) {
            HorizontalDivider(color = tokens.colors.borderList, modifier = Modifier.padding(start = 14.dp))
            MetalioDetailRow(
                label = UiStrings.settingsNativeText(languageId, "固件版本", "Firmware"),
                value = firmwareLabel,
                monospace = true,
            )
        }
        if (details != null) {
            HorizontalDivider(color = tokens.colors.borderList, modifier = Modifier.padding(start = 14.dp))
            MetalioDetailRow(
                label = UiStrings.settingsNativeText(languageId, "SD 卡剩余空间", "SD free space"),
                value = if (details.sdMounted && !details.sdFreeFormatted.isNullOrBlank()) {
                    details.sdFreeFormatted
                } else {
                    UiStrings.settingsNativeText(languageId, "未挂载", "Not mounted")
                },
                monospace = false,
            )
            HorizontalDivider(color = tokens.colors.borderList, modifier = Modifier.padding(start = 14.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = UiStrings.settingsNativeText(
                        languageId,
                        "已装应用（${details.installedApps.size}）",
                        "Installed apps (${details.installedApps.size})",
                    ),
                    fontSize = 13.5.sp,
                    color = tokens.colors.textSecondary,
                )
                if (details.installedApps.isEmpty()) {
                    Text(
                        text = UiStrings.settingsNativeText(languageId, "暂无已安装应用", "No apps installed"),
                        fontSize = 12.5.sp,
                        color = tokens.colors.textPlaceholder,
                    )
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        details.installedApps.forEach { appName ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(tokens.colors.surface)
                                    .border(BorderStroke(1.dp, tokens.colors.borderList), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = appName,
                                    fontSize = 12.sp,
                                    color = tokens.colors.textPrimary,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MetalioManualAddressInputField(
    value: String,
    error: String,
    onValueChange: (String) -> Unit,
) {
    val tokens = LocalUiTokens.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        placeholder = {
            Text(
                text = "metalio-000001.local",
                fontFamily = FontFamily.Monospace,
                fontSize = 14.sp,
            )
        },
        textStyle = androidx.compose.ui.text.TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 14.5.sp,
            color = tokens.colors.textPrimary,
        ),
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = tokens.colors.page,
            unfocusedContainerColor = tokens.colors.page,
            focusedBorderColor = tokens.colors.textPrimary,
            unfocusedBorderColor = tokens.colors.borderList,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("metalio-manual-address-input"),
    )
    if (error.isNotBlank()) {
        Text(
            text = error,
            fontSize = 12.5.sp,
            color = tokens.colors.pageDanger,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("metalio-manual-address-error"),
        )
    }
}

@Composable
internal fun MetalioDetailRow(
    label: String,
    value: String,
    monospace: Boolean,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 13.5.sp,
            color = tokens.colors.textSecondary,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            fontSize = if (monospace) 12.sp else 13.5.sp,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            fontWeight = FontWeight.Medium,
            color = tokens.colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
