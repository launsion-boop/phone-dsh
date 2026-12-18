// SPDX-License-Identifier: MIT
// Pure stateless P09 UI page for Metalio E-Ink LAN pairing & device management (mirrors MetalioConnectPage.swift).
package com.phonedsh.ui.page

import com.phonedsh.ui.MetalioConnectMetrics
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import com.phonedsh.ui.i18n.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.surface.SettingsCardGap
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.theme.LocalUiTokens

/**
 * Clean v2 connection & device management page for Metalio E-Ink (Android P09 parity with iOS):
 * - "我的墨水屏" (bound devices, hidden when empty): `[ⓘ] [去对话 / 连接]`
 * - "附近的设备" (auto NSD LAN discovery, excludes bound devices): `[配对]`
 * - Focused bottom sheets for on-device tap pairing, device details (`ⓘ`), and manual LAN address (`···`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun MetalioConnectPage(
    facts: MetalioConnectFacts,
    languageId: String?,
    onBack: () -> Unit,
    onRescan: () -> Unit,
    onOpenChat: (MetalioBoundDeviceItem) -> Unit,
    onConnectBound: (MetalioBoundDeviceItem) -> Unit,
    onDisconnect: () -> Unit,
    onForgetDevice: (MetalioBoundDeviceItem) -> Unit,
    onStartPairing: (name: String, host: String, port: Int) -> Unit,
    onCancelPairing: () -> Unit,
    onDismissPairing: () -> Unit,
    validateManualAddress: (String) -> Pair<String, Int>?,
    /** Enroll a pasted `pdsh-enroll-v1` bundle (native host-only path; never an LLM argument). */
    onConnectEnrollmentJson: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    var detailDevice by remember { mutableStateOf<MetalioBoundDeviceItem?>(null) }
    var confirmForget by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    var showManualSheet by remember { mutableStateOf(false) }
    var manualAddress by remember { mutableStateOf(facts.lastHost.ifBlank { "metalio-" }) }
    var manualError by remember { mutableStateOf("") }
    var showHelpDialog by remember { mutableStateOf(false) }

    val busy = facts.connectingHost != null || facts.pairingTarget != null

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .testTag("metalio-connect-page"),
    ) {
        MetalioConnectTopBar(
            title = UiStrings.settingsNativeText(languageId, "Metalio 墨水屏", "Metalio E-Ink"),
            languageId = languageId,
            onBack = onBack,
            trailing = {
                Box {
                    MetalioMoreIconButton(
                        languageId = languageId,
                        onClick = { menuExpanded = true },
                    )

                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = tokens.colors.surface,
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = UiStrings.settingsNativeText(languageId, "手动输入局域网地址", "Enter LAN address"),
                                    color = tokens.colors.textPrimary,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                manualError = ""
                                if (manualAddress.isBlank()) {
                                    manualAddress = facts.lastHost.ifBlank { "metalio-" }
                                }
                                showManualSheet = true
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = UiStrings.settingsNativeText(languageId, "连接说明", "Connection help"),
                                    color = tokens.colors.textSecondary,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                showHelpDialog = true
                            },
                        )
                    }
                }
            },
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(top = MetalioConnectMetrics.metalioConnectPaddingTop, bottom = MetalioConnectMetrics.metalioConnectPaddingBottom),
            verticalArrangement = Arrangement.spacedBy(SettingsCardGap),
        ) {
            // Section 1: My Bound Metalio Devices (hidden when empty)
            if (facts.boundDevices.isNotEmpty()) {
                item(key = "bound_metalio") {
                    Column {
                        SettingsSectionLabel(
                            title = UiStrings.settingsNativeText(languageId, "我的墨水屏", "My Metalio"),
                        )
                        SettingsGroupCard {
                            facts.boundDevices.forEachIndexed { idx, dev ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = MetalioConnectMetrics.metalioConnectPaddingH, vertical = MetalioConnectMetrics.metalioConnectPaddingV),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing),
                                ) {
                                    MetalioHardwareGlyph(
                                        connected = dev.isOnline,
                                        size = MetalioConnectMetrics.metalioConnectSize,
                                        languageId = languageId,
                                    )
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing2),
                                    ) {
                                        Text(
                                            text = dev.name,
                                            fontSize = MetalioConnectMetrics.metalioConnectTextSize,
                                            fontWeight = FontWeight.SemiBold,
                                            color = tokens.colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing5),
                                        ) {
                                            if (dev.isOnline) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(MetalioConnectMetrics.metalioConnectSize7)
                                                        .clip(CircleShape)
                                                        .background(tokens.colors.success),
                                                )
                                                Text(
                                                    text = UiStrings.settingsNativeText(languageId, "已连接", "Connected"),
                                                    fontSize = MetalioConnectMetrics.metalioConnectTextSize12_5,
                                                    color = tokens.colors.textSecondary,
                                                )
                                            } else {
                                                Text(
                                                    text = UiStrings.settingsNativeText(languageId, "未连接", "Disconnected"),
                                                    fontSize = MetalioConnectMetrics.metalioConnectTextSize12_5,
                                                    color = tokens.colors.textPlaceholder,
                                                )
                                            }
                                        }
                                    }

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing6),
                                    ) {
                                        // `ⓘ` strictly on the LEFT of 去对话 / 连接
                                        MetalioInfoIconButton(
                                            languageId = languageId,
                                            testTag = "metalio-bound-info-${dev.host}",
                                            onClick = {
                                                confirmForget = false
                                                detailDevice = dev
                                            },
                                        )
                                        if (dev.isOnline) {
                                            MetalioPillButton(
                                                label = UiStrings.settingsNativeText(languageId, "去对话", "Chat"),
                                                primary = false,
                                                enabled = true,
                                                loading = false,
                                                testTag = "metalio-bound-primary-${dev.host}",
                                                onClick = { onOpenChat(dev) },
                                            )
                                        } else {
                                            MetalioPillButton(
                                                label = UiStrings.settingsNativeText(languageId, "连接", "Connect"),
                                                primary = true,
                                                enabled = !busy,
                                                loading = facts.connectingHost == dev.host,
                                                testTag = "metalio-bound-primary-${dev.host}",
                                                onClick = { onConnectBound(dev) },
                                            )
                                        }
                                    }
                                }
                                if (idx != facts.boundDevices.lastIndex) {
                                    SettingsHairline(modifier = Modifier.padding(start = MetalioConnectMetrics.metalioConnectPaddingStart))
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Nearby Unbound Devices
            item(key = "nearby_metalio") {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = MetalioConnectMetrics.metalioConnectPaddingEnd),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            SettingsSectionLabel(
                                title = UiStrings.settingsNativeText(languageId, "附近的设备", "Nearby devices"),
                            )
                        }
                        if (facts.discovering) {
                            Row(
                                modifier = Modifier.padding(end = MetalioConnectMetrics.metalioConnectPaddingEnd12),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing5),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(MetalioConnectMetrics.metalioConnectSize12),
                                    strokeWidth = MetalioConnectMetrics.metalioConnectStroke,
                                    color = tokens.colors.textSecondary,
                                )
                                Text(
                                    text = UiStrings.settingsNativeText(languageId, "扫描中", "Scanning"),
                                    fontSize = MetalioConnectMetrics.metalioConnectTextSize12_5,
                                    fontWeight = FontWeight.Medium,
                                    color = tokens.colors.textSecondary,
                                )
                            }
                        } else {
                            TextButton(
                                onClick = onRescan,
                                modifier = Modifier
                                    .defaultMinSize(minWidth = MetalioConnectMetrics.metalioConnectMinWidth, minHeight = MetalioConnectMetrics.metalioConnectMinHeight)
                                    .testTag("metalio-connect-rescan"),
                                contentPadding = PaddingValues(horizontal = MetalioConnectMetrics.metalioConnectPaddingH12, vertical = MetalioConnectMetrics.metalioConnectPaddingV6),
                            ) {
                                Text(
                                    text = UiStrings.settingsNativeText(languageId, "重新扫描", "Rescan"),
                                    fontSize = MetalioConnectMetrics.metalioConnectTextSize12_5,
                                    fontWeight = FontWeight.Medium,
                                    color = tokens.colors.textSecondary,
                                )
                            }
                        }
                    }

                    SettingsGroupCard {
                        if (facts.nearbyDevices.isEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MetalioConnectMetrics.metalioConnectPaddingH18, vertical = MetalioConnectMetrics.metalioConnectPaddingV20),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing6),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing8),
                                ) {
                                    if (facts.discovering) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(MetalioConnectMetrics.metalioConnectSize14),
                                            strokeWidth = MetalioConnectMetrics.metalioConnectStroke1_8,
                                            color = tokens.colors.textSecondary,
                                        )
                                    }
                                    Text(
                                        text = if (facts.discovering) {
                                            UiStrings.settingsNativeText(
                                                languageId,
                                                "正在搜索局域网内的墨水屏…",
                                                "Searching for Metalio on Wi-Fi…",
                                            )
                                        } else {
                                            UiStrings.settingsNativeText(
                                                languageId,
                                                "未发现附近的墨水屏",
                                                "No nearby Metalio found",
                                            )
                                        },
                                        fontSize = MetalioConnectMetrics.metalioConnectTextSize14,
                                        fontWeight = FontWeight.Medium,
                                        color = tokens.colors.textSecondary,
                                    )
                                }
                                Text(
                                    text = UiStrings.settingsNativeText(
                                        languageId,
                                        "请确保墨水屏已开机并解锁，并与手机连接同一 Wi-Fi",
                                        "Make sure Metalio is powered on, unlocked, and on the same Wi-Fi network",
                                    ),
                                    fontSize = MetalioConnectMetrics.metalioConnectTextSize12_5,
                                    color = tokens.colors.textPlaceholder,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        } else {
                            facts.nearbyDevices.forEachIndexed { idx, dev ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = MetalioConnectMetrics.metalioConnectPaddingH, vertical = MetalioConnectMetrics.metalioConnectPaddingV),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing),
                                ) {
                                    MetalioHardwareGlyph(
                                        connected = false,
                                        size = MetalioConnectMetrics.metalioConnectSize,
                                        languageId = languageId,
                                    )
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing2),
                                    ) {
                                        Text(
                                            text = dev.name.ifBlank { DEFAULT_METALIO_DEVICE_NAME },
                                            fontSize = MetalioConnectMetrics.metalioConnectTextSize,
                                            fontWeight = FontWeight.SemiBold,
                                            color = tokens.colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (dev.port == 443) dev.host else "${dev.host}:${dev.port}",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = MetalioConnectMetrics.metalioConnectTextSize11_5,
                                            color = tokens.colors.textPlaceholder,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    MetalioPillButton(
                                        label = UiStrings.settingsNativeText(languageId, "配对", "Pair"),
                                        primary = true,
                                        enabled = !busy,
                                        loading = false,
                                        testTag = "metalio-nearby-pair-${dev.host}",
                                        onClick = {
                                            onStartPairing(
                                                dev.name.ifBlank { DEFAULT_METALIO_DEVICE_NAME },
                                                dev.host,
                                                dev.port,
                                            )
                                        },
                                    )
                                }
                                if (idx != facts.nearbyDevices.lastIndex) {
                                    SettingsHairline(modifier = Modifier.padding(start = MetalioConnectMetrics.metalioConnectPaddingStart))
                                }
                            }
                        }
                    }

                    if (facts.pageError.isNotBlank()) {
                        Text(
                            text = facts.pageError,
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize13,
                            color = tokens.colors.pageDanger,
                            modifier = Modifier
                                .padding(horizontal = MetalioConnectMetrics.metalioConnectPaddingH22, vertical = MetalioConnectMetrics.metalioConnectPaddingV8)
                                .testTag("metalio-connect-error"),
                        )
                    }
                }
            }
        }
    }

    // Sheet 1: Focused on-device tap pairing sheet
    val activeTarget = facts.pairingTarget
    if (activeTarget != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = {
                if (facts.pairingPhase !is MetalioPairingPhase.Approved) {
                    onCancelPairing()
                }
                onDismissPairing()
            },
            sheetState = sheetState,
            containerColor = tokens.colors.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = MetalioConnectMetrics.metalioConnectPaddingH20, vertical = MetalioConnectMetrics.metalioConnectPaddingV8),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing14),
            ) {
                when (val phase = facts.pairingPhase) {
                    MetalioPairingPhase.Approved -> {
                        Box(
                            modifier = Modifier
                                .size(MetalioConnectMetrics.metalioConnectSize48)
                                .clip(RoundedCornerShape(MetalioConnectMetrics.metalioConnectRadius))
                                .background(tokens.colors.success.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "✓",
                                fontSize = MetalioConnectMetrics.metalioConnectTextSize24,
                                fontWeight = FontWeight.Bold,
                                color = tokens.colors.success,
                            )
                        }
                        Text(
                            text = UiStrings.settingsNativeText(languageId, "配对成功", "Paired"),
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize18,
                            fontWeight = FontWeight.Bold,
                            color = tokens.colors.textPrimary,
                        )
                        Text(
                            text = UiStrings.settingsNativeText(
                                languageId,
                                "正在进入 ${activeTarget.name} 对话…",
                                "Opening ${activeTarget.name} chat…",
                            ),
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize13_5,
                            color = tokens.colors.textPlaceholder,
                        )
                        Spacer(Modifier.height(MetalioConnectMetrics.metalioConnectHeight))
                    }
                    is MetalioPairingPhase.Failed -> {
                        Text(
                            text = UiStrings.settingsNativeText(languageId, "未完成配对", "Pairing Failed"),
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize18,
                            fontWeight = FontWeight.Bold,
                            color = tokens.colors.textPrimary,
                        )
                        Text(
                            text = activeTarget.name,
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize13,
                            color = tokens.colors.textPlaceholder,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(MetalioConnectMetrics.metalioConnectRadius12))
                                .background(tokens.colors.pageDanger.copy(alpha = 0.08f))
                                .padding(horizontal = MetalioConnectMetrics.metalioConnectPaddingH, vertical = MetalioConnectMetrics.metalioConnectPaddingV),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = phase.message,
                                fontSize = MetalioConnectMetrics.metalioConnectTextSize13_5,
                                color = tokens.colors.pageDanger,
                                textAlign = TextAlign.Center,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing10),
                        ) {
                            MetalioSheetButton(
                                label = UiStrings.settingsNativeText(languageId, "关闭", "Close"),
                                primary = false,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    onCancelPairing()
                                    onDismissPairing()
                                },
                            )
                            MetalioSheetButton(
                                label = UiStrings.settingsNativeText(languageId, "重新配对", "Retry"),
                                primary = true,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    onStartPairing(activeTarget.name, activeTarget.host, activeTarget.port)
                                },
                            )
                        }
                        Spacer(Modifier.height(MetalioConnectMetrics.metalioConnectHeight10))
                    }
                    MetalioPairingPhase.Starting, is MetalioPairingPhase.Waiting -> {
                        Text(
                            text = UiStrings.settingsNativeText(languageId, "在墨水屏上允许", "Approve on Metalio"),
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize18,
                            fontWeight = FontWeight.Bold,
                            color = tokens.colors.textPrimary,
                        )
                        Text(
                            text = "${activeTarget.name} · ${activeTarget.host}",
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize12_5,
                            color = tokens.colors.textPlaceholder,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )

                        if (phase is MetalioPairingPhase.Waiting) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(MetalioConnectMetrics.metalioConnectRadius16))
                                    .background(tokens.colors.page)
                                    .padding(vertical = MetalioConnectMetrics.metalioConnectPaddingV18, horizontal = MetalioConnectMetrics.metalioConnectPaddingH16)
                                    .testTag("metalio-pairing-waiting"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = UiStrings.settingsNativeText(
                                        languageId,
                                        "墨水屏会显示这台手机的名称与来源 IP",
                                        "Metalio shows this phone's name and source IP",
                                    ),
                                    fontSize = MetalioConnectMetrics.metalioConnectTextSize14,
                                    color = tokens.colors.textPrimary,
                                    textAlign = TextAlign.Center,
                                )
                            }
                            Text(
                                text = UiStrings.settingsNativeText(
                                    languageId,
                                    "请在设备本机点击「允许」",
                                    "Verify this code on Metalio and tap \"Allow\"",
                                ),
                                fontSize = MetalioConnectMetrics.metalioConnectTextSize14,
                                color = tokens.colors.textPrimary,
                                textAlign = TextAlign.Center,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing7),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(MetalioConnectMetrics.metalioConnectSize13),
                                    strokeWidth = MetalioConnectMetrics.metalioConnectStroke1_8,
                                    color = tokens.colors.textPlaceholder,
                                )
                                Text(
                                    text = UiStrings.settingsNativeText(
                                        languageId,
                                        "等待墨水屏确认…",
                                        "Waiting for Metalio confirmation…",
                                    ),
                                    fontSize = MetalioConnectMetrics.metalioConnectTextSize12_5,
                                    color = tokens.colors.textPlaceholder,
                                )
                            }
                        } else {
                            Column(
                                modifier = Modifier.padding(vertical = MetalioConnectMetrics.metalioConnectPaddingV22),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing10),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(MetalioConnectMetrics.metalioConnectSize22),
                                    strokeWidth = MetalioConnectMetrics.metalioConnectStroke2,
                                    color = tokens.colors.textSecondary,
                                )
                                Text(
                                    text = UiStrings.settingsNativeText(languageId, "正在发起配对…", "Starting pairing…"),
                                    fontSize = MetalioConnectMetrics.metalioConnectTextSize13_5,
                                    color = tokens.colors.textSecondary,
                                )
                            }
                        }

                        MetalioSheetButton(
                            label = UiStrings.settingsNativeText(languageId, "取消", "Cancel"),
                            primary = false,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                onCancelPairing()
                                onDismissPairing()
                            },
                        )
                        Spacer(Modifier.height(MetalioConnectMetrics.metalioConnectHeight10))
                    }
                }
            }
        }
    }

    // Sheet 2: Device Details (`ⓘ`)
    val activeDetail = detailDevice
    if (activeDetail != null) {
        val liveDetail = facts.boundDevices.firstOrNull { it.host.equals(activeDetail.host, ignoreCase = true) }
            ?: activeDetail
        val liveDetails = if (liveDetail.isOnline) facts.activeDetails else null
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

        ModalBottomSheet(
            onDismissRequest = {
                detailDevice = null
                confirmForget = false
            },
            sheetState = sheetState,
            containerColor = tokens.colors.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = MetalioConnectMetrics.metalioConnectPaddingH20, vertical = MetalioConnectMetrics.metalioConnectPaddingV8),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing14),
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing4),
                ) {
                    Text(
                        text = liveDetail.name,
                        fontSize = MetalioConnectMetrics.metalioConnectTextSize18,
                        fontWeight = FontWeight.Bold,
                        color = tokens.colors.textPrimary,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing5),
                    ) {
                        if (liveDetail.isOnline) {
                            Box(
                                modifier = Modifier
                                    .size(MetalioConnectMetrics.metalioConnectSize7)
                                    .clip(CircleShape)
                                    .background(tokens.colors.success),
                            )
                        }
                        val statusStr = if (liveDetail.isOnline) {
                            UiStrings.settingsNativeText(languageId, "已连接", "Connected")
                        } else {
                            UiStrings.settingsNativeText(languageId, "未连接", "Disconnected")
                        }
                        val linkStr = if (liveDetail.isStock) {
                            UiStrings.settingsNativeText(languageId, "无线传输", "Wi-Fi Transfer")
                        } else {
                            UiStrings.settingsNativeText(languageId, "本地加密通道", "Encrypted LAN")
                        }
                        Text(
                            text = "$statusStr · $linkStr",
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize13,
                            color = tokens.colors.textPlaceholder,
                        )
                    }
                }

                MetalioDeviceDetailsCard(
                    device = liveDetail,
                    details = liveDetails,
                    languageId = languageId,
                )

                if (liveDetail.isOnline) {
                    MetalioSheetButton(
                        label = UiStrings.settingsNativeText(languageId, "断开连接", "Disconnect"),
                        primary = false,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            onDisconnect()
                            detailDevice = null
                            confirmForget = false
                        },
                    )
                } else {
                    MetalioSheetButton(
                        label = UiStrings.settingsNativeText(languageId, "立即连接", "Connect Now"),
                        primary = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            detailDevice = null
                            confirmForget = false
                            onConnectBound(liveDetail)
                        },
                    )
                }

                if (confirmForget) {
                    TextButton(
                        onClick = {
                            onForgetDevice(liveDetail)
                            detailDevice = null
                            confirmForget = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = UiStrings.settingsNativeText(
                                languageId,
                                "再次点击确认忘记此设备",
                                "Tap again to forget this device",
                            ),
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize14,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.pageDanger,
                        )
                    }
                } else {
                    TextButton(
                        onClick = { confirmForget = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = UiStrings.settingsNativeText(languageId, "忘记此设备", "Forget This Device"),
                            fontSize = MetalioConnectMetrics.metalioConnectTextSize14,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.pageDanger,
                        )
                    }
                }
                Spacer(Modifier.height(MetalioConnectMetrics.metalioConnectHeight8))
            }
        }
    }

    // Sheet 3: Manual LAN Address Sheet (`···`)
    if (showManualSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showManualSheet = false },
            sheetState = sheetState,
            containerColor = tokens.colors.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = MetalioConnectMetrics.metalioConnectPaddingH20, vertical = MetalioConnectMetrics.metalioConnectPaddingV8),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing),
            ) {
                Text(
                    text = UiStrings.settingsNativeText(languageId, "手动输入地址", "Enter LAN Address"),
                    fontSize = MetalioConnectMetrics.metalioConnectTextSize18,
                    fontWeight = FontWeight.Bold,
                    color = tokens.colors.textPrimary,
                )
                Text(
                    text = UiStrings.settingsNativeText(
                        languageId,
                        "当局域网无法自动发现设备时使用",
                        "Use when LAN auto-discovery cannot find Metalio",
                    ),
                    fontSize = MetalioConnectMetrics.metalioConnectTextSize13,
                    color = tokens.colors.textPlaceholder,
                )
                MetalioManualAddressInputField(
                    value = manualAddress,
                    error = manualError,
                    onValueChange = {
                        manualAddress = it
                        manualError = ""
                    },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MetalioConnectMetrics.metalioConnectSpacing10),
                ) {
                    MetalioSheetButton(
                        label = UiStrings.settingsNativeText(languageId, "取消", "Cancel"),
                        primary = false,
                        modifier = Modifier.weight(1f),
                        onClick = { showManualSheet = false },
                    )
                    MetalioSheetButton(
                        label = UiStrings.settingsNativeText(languageId, "发起配对", "Start Pairing"),
                        primary = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("metalio-manual-submit"),
                        onClick = {
                            if (manualAddress.trim().startsWith("{")) {
                                showManualSheet = false
                                onConnectEnrollmentJson(manualAddress.trim())
                                return@MetalioSheetButton
                            }
                            val parsed = validateManualAddress(manualAddress)
                            if (parsed == null) {
                                manualError = UiStrings.settingsNativeText(
                                    languageId,
                                    "请输入有效的局域网主机名（如 metalio-000001.local）",
                                    "Enter a valid LAN hostname (e.g. metalio-000001.local)",
                                )
                            } else {
                                showManualSheet = false
                                onStartPairing(DEFAULT_METALIO_DEVICE_NAME, parsed.first, parsed.second)
                            }
                        },
                    )
                }
                Spacer(Modifier.height(MetalioConnectMetrics.metalioConnectHeight10))
            }
        }
    }

    if (showHelpDialog) {
        AlertDialog(
            onDismissRequest = { showHelpDialog = false },
            containerColor = tokens.colors.surface,
            title = {
                Text(
                    text = UiStrings.settingsNativeText(languageId, "连接说明", "Connection Help"),
                    color = tokens.colors.textPrimary,
                )
            },
            text = {
                Text(
                    text = UiStrings.settingsNativeText(
                        languageId,
                        "确保墨水屏已开机并与手机连接同一 Wi-Fi，无需打开墨水屏的传输页面，本页会自动发现附近的设备。",
                        "Make sure Metalio is powered on and on the same Wi-Fi network as your phone — no need to open its transfer screen.",
                    ),
                    color = tokens.colors.textSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = { showHelpDialog = false }) {
                    Text(
                        text = UiStrings.settingsNativeText(languageId, "知道了", "Got it"),
                        color = tokens.colors.textPrimary,
                    )
                }
            },
        )
    }
}
