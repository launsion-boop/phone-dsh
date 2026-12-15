// Bluetooth devices: two-level HomeSpec UI aligned with iOS BluetoothDevicesPage.
// SPDX-License-Identifier: MIT
//
// Authority: `examples/probe-app/PhoneDSHProbe/BluetoothDevicesPage.swift` (BUG-AND-757).
// Contract: `spec/ui/v1/pages/bluetooth-devices.json`; behaviour:
// `spec/device/v1/android-ble-discovery.md` and `android-standard-gatt.md`.
//
// Level 1 (`BluetoothDevicesListPage`): inline SettingsNavBar with trailing scan/stop capsule,
// actionable warning banner, compact operation feedback, grouped 「我的设备」/「发现的设备」,
// quiet empty state, and collapsed 「其他附近设备（N）」.
// Level 2 (`BluetoothDeviceDetailPage`): connection overview, operation result, standard GATT
// read/alert grants, quick read & Immediate Alert tests, collapsed connection logs, and
// bottom centered red 「断开连接」, wired into `PdshBackLevel`.
package com.phonedsh.ui.page

import androidx.compose.animation.AnimatedContent
import com.phonedsh.ui.i18n.pdshLocalize
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.ZeroCornerSize
import com.phonedsh.ui.i18n.BasicText
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.disclosure.PdshChevron
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.nav.PdshBackLevel
import com.phonedsh.ui.nav.RouteBackLevel
import com.phonedsh.ui.surface.SettingsCardMargin
import com.phonedsh.ui.surface.SettingsCardRadius
import com.phonedsh.ui.surface.SettingsChevron
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsNavBar
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.SettingsSwitch
import com.phonedsh.ui.surface.settingsFootnoteStyle
import com.phonedsh.ui.surface.settingsLabelStyle
import com.phonedsh.ui.surface.settingsValueStyle
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/** Where one device's connection stands; the page never infers it from text. */
public enum class BluetoothDevicePhase { IDLE, CONNECTING, CONNECTED, UNAVAILABLE }

/**
 * One scanned or connected peripheral. [id] is the scan's random opaque id, never
 * a platform address; [name] and [rssi] are untrusted advertisement data.
 */
@Immutable
public data class BluetoothDeviceFact(
    public val id: String,
    public val name: String,
    public val rssi: Int,
    public val phase: BluetoothDevicePhase = BluetoothDevicePhase.IDLE,
    public val state: String = "未连接",
    /** Discovered standard profiles by wire name (`battery`, `alert`, …). */
    public val profiles: List<String> = emptyList(),
    public val readings: Map<String, String> = emptyMap(),
    public val allowRead: Boolean = false,
    public val allowAlert: Boolean = false,
    public val events: List<String> = emptyList(),
) {
    override fun toString(): String = "BluetoothDeviceFact(redacted, phase=$phase)"

    /**
     * Visible in the main list when connecting/connected, carrying discovered
     * capabilities, matching a priority hardware board prefix, or advertising
     * a real non-fallback device name. Only unnamed beacons with no known
     * profiles are collapsed into「其他附近设备」.
     */
    public val visibleByDefault: Boolean
        get() = phase != BluetoothDevicePhase.IDLE ||
            profiles.isNotEmpty() ||
            isPriorityBoardName(name) ||
            (name.isNotBlank() && name != UNNAMED_BLE_DEVICE)
}

/** The page's whole input, owned by the host. */
@Immutable
public data class BluetoothFacts(
    /** False when the host has no Bluetooth adapter wired (the page stays read-only). */
    public val available: Boolean = false,
    public val status: String = "蓝牙不可用",
    public val scanning: Boolean = false,
    public val devices: List<BluetoothDeviceFact> = emptyList(),
    /** The last read / alert / connection result or failure. */
    public val message: String = "",
) {
    override fun toString(): String = "BluetoothFacts(available=$available, scanning=$scanning, devices=${devices.size})"
}

// ---------------------------------------------------------------------------
// Pure display & partition helpers
// ---------------------------------------------------------------------------

internal data class BluetoothDisplayPartition(
    val myDevices: List<BluetoothDeviceFact>,
    val discovered: List<BluetoothDeviceFact>,
    val other: List<BluetoothDeviceFact>,
)

internal fun isPriorityBoardName(name: String): Boolean {
    val lower = name.trim().lowercase()
    if (lower.isEmpty()) return false
    return lower.startsWith("pdsh") ||
        lower.startsWith("phoneagent") ||
        lower.startsWith("tonolink") ||
        lower.startsWith("xiaozhi") ||
        lower.contains("小智")
}

/**
 * Surfaces actionable Bluetooth warnings/errors (bluetooth off, permission denied,
 * unsupported, scan failure, cleanup required, busy, host inactive) while
 * suppressing routine idle/ready/scanning status lines from the main list.
 */
internal fun statusAlertMessage(status: String): String? {
    val trimmed = status.trim()
    if (trimmed.isEmpty()) return null
    val routine = trimmed == "打开此页后可扫描" ||
        trimmed == "蓝牙不可用" ||
        trimmed == "可以扫描附近 BLE 设备" ||
        trimmed == "等待蓝牙扫描授权" ||
        trimmed == "正在启动扫描" ||
        trimmed.startsWith("正在扫描") ||
        trimmed == "正在停止扫描" ||
        trimmed.startsWith("扫描已停止") ||
        trimmed == "点击扫描以请求蓝牙权限" ||
        trimmed == "正在初始化蓝牙" ||
        trimmed == "蓝牙已就绪，请点击扫描"
    return if (routine) null else trimmed
}

internal fun signalLabel(rssi: Int): String? {
    if (rssi == 0 || rssi == 127) return null
    val strength = when {
        rssi >= -60 -> "信号强"
        rssi >= -78 -> "信号中"
        else -> "信号弱"
    }
    return "$strength ($rssi dBm)"
}

internal fun connectedSummary(device: BluetoothDeviceFact): String {
    val parts = mutableListOf(device.state)
    when {
        device.profiles.isNotEmpty() -> parts.add("${device.profiles.size} 项能力")
        device.phase == BluetoothDevicePhase.CONNECTED -> parts.add("点按查看详情与授权")
        else -> signalLabel(device.rssi)?.let { parts.add(it) }
    }
    return parts.joinToString(" · ")
}

internal fun discoveredSubtitle(device: BluetoothDeviceFact): String {
    val parts = mutableListOf<String>()
    if (isPriorityBoardName(device.name)) {
        parts.add("Link 硬件")
    } else if (device.profiles.isNotEmpty()) {
        parts.add("${device.profiles.size} 项能力")
    }
    val signal = signalLabel(device.rssi)
    if (signal != null) {
        parts.add(signal)
    } else if (parts.isEmpty()) {
        parts.add(device.state.ifBlank { "未连接" })
    }
    return parts.joinToString(" · ")
}

private fun rssiSortRank(rssi: Int): Int =
    if (rssi != 0 && rssi != 127) rssi else Int.MIN_VALUE

private fun discoveredTier(device: BluetoothDeviceFact): Int = when {
    isPriorityBoardName(device.name) -> 0
    device.profiles.isNotEmpty() -> 1
    else -> 2
}

private fun myDevicePhaseRank(phase: BluetoothDevicePhase): Int = when (phase) {
    BluetoothDevicePhase.CONNECTED -> 0
    BluetoothDevicePhase.CONNECTING -> 1
    BluetoothDevicePhase.UNAVAILABLE -> 2
    BluetoothDevicePhase.IDLE -> 3
}

internal fun partitionBluetoothDevices(devices: List<BluetoothDeviceFact>): BluetoothDisplayPartition {
    val myDevices = devices
        .filter { it.phase != BluetoothDevicePhase.IDLE }
        .sortedWith(
            compareBy<BluetoothDeviceFact> { myDevicePhaseRank(it.phase) }
                .thenBy { if (isPriorityBoardName(it.name)) 0 else 1 }
                .thenByDescending { rssiSortRank(it.rssi) }
                .thenBy { it.name.lowercase() },
        )
    val idle = devices.filter { it.phase == BluetoothDevicePhase.IDLE }
    val discovered = idle
        .filter { it.visibleByDefault }
        .sortedWith(
            compareBy<BluetoothDeviceFact> { discoveredTier(it) }
                .thenByDescending { rssiSortRank(it.rssi) }
                .thenBy { it.name.lowercase() },
        )
    val other = idle
        .filterNot { it.visibleByDefault }
        .sortedWith(
            compareByDescending<BluetoothDeviceFact> { rssiSortRank(it.rssi) }
                .thenBy { it.id },
        )
    return BluetoothDisplayPartition(
        myDevices = myDevices,
        discovered = discovered,
        other = other,
    )
}

// ---------------------------------------------------------------------------
// Page Entry: Two-level container with RouteBackLevel & GPU push/pop motion
// ---------------------------------------------------------------------------

private val BluetoothNavEase = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

@Composable
public fun BluetoothDevicesPage(
    facts: BluetoothFacts,
    onBack: () -> Unit,
    onScan: (start: Boolean) -> Unit,
    onConnect: (id: String) -> Unit,
    onDisconnect: (id: String) -> Unit,
    onGrantRead: (id: String, enabled: Boolean) -> Unit,
    onGrantAlert: (id: String, enabled: Boolean) -> Unit,
    onRead: (id: String, profile: String) -> Unit,
    onAlert: (id: String, level: Int) -> Unit,
    modifier: Modifier = Modifier,
    backLevel: PdshBackLevel? = null,
) {
    var showOtherDevices by remember { mutableStateOf(false) }
    var selectedDeviceId by remember { mutableStateOf<String?>(null) }

    RouteBackLevel(
        backLevel,
        enabled = selectedDeviceId != null,
        onBack = { selectedDeviceId = null },
    )

    AnimatedContent(
        targetState = selectedDeviceId,
        modifier = modifier.fillMaxSize(),
        transitionSpec = {
            val isPush = initialState == null && targetState != null
            val isPop = initialState != null && targetState == null
            when {
                isPush -> {
                    val enter = slideInHorizontally(
                        animationSpec = tween(280, easing = BluetoothNavEase),
                        initialOffsetX = { fullWidth -> fullWidth },
                    )
                    val exit = slideOutHorizontally(
                        animationSpec = tween(280, easing = BluetoothNavEase),
                        targetOffsetX = { fullWidth -> -(fullWidth / 4) },
                    ) + fadeOut(
                        animationSpec = tween(280, easing = BluetoothNavEase),
                        targetAlpha = 0.92f,
                    )
                    ContentTransform(
                        targetContentEnter = enter,
                        initialContentExit = exit,
                        targetContentZIndex = 1f,
                        sizeTransform = SizeTransform(clip = true),
                    )
                }
                isPop -> {
                    val enter = slideInHorizontally(
                        animationSpec = tween(260, easing = BluetoothNavEase),
                        initialOffsetX = { fullWidth -> -(fullWidth / 4) },
                    ) + fadeIn(
                        animationSpec = tween(260, easing = BluetoothNavEase),
                        initialAlpha = 0.92f,
                    )
                    val exit = slideOutHorizontally(
                        animationSpec = tween(260, easing = BluetoothNavEase),
                        targetOffsetX = { fullWidth -> fullWidth },
                    )
                    ContentTransform(
                        targetContentEnter = enter,
                        initialContentExit = exit,
                        targetContentZIndex = 0f,
                        sizeTransform = SizeTransform(clip = true),
                    )
                }
                else -> (EnterTransition.None togetherWith ExitTransition.None)
                    .using(SizeTransform(clip = true))
            }
        },
        label = "BluetoothTwoLevelNav",
    ) { detailId ->
        if (detailId == null) {
            val tokens = LocalUiTokens.current
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(tokens.colors.page)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .testTag(UiPageTags.BLUETOOTH_ROOT),
            ) {
                SettingsNavBar(
                    title = "蓝牙设备",
                    onBack = onBack,
                    trailing = {
                        ScanToolbarCapsule(
                            scanning = facts.scanning,
                            enabled = facts.available,
                            onClick = { onScan(!facts.scanning) },
                        )
                    },
                )
                BluetoothDevicesListContent(
                    facts = facts,
                    showOtherDevices = showOtherDevices,
                    onToggleOtherDevices = { showOtherDevices = !showOtherDevices },
                    onScan = onScan,
                    onConnect = onConnect,
                    onOpenDetail = { selectedDeviceId = it },
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            val selectedDevice = facts.devices.firstOrNull { it.id == detailId }
            BluetoothDeviceDetailPage(
                device = selectedDevice,
                message = facts.message,
                onBack = { selectedDeviceId = null },
                onConnect = onConnect,
                onDisconnect = { id ->
                    onDisconnect(id)
                    selectedDeviceId = null
                },
                onGrantRead = onGrantRead,
                onGrantAlert = onGrantAlert,
                onRead = onRead,
                onAlert = onAlert,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Level 1: BluetoothDevicesListPage
// ---------------------------------------------------------------------------

@Composable
private fun BluetoothDevicesListContent(
    facts: BluetoothFacts,
    showOtherDevices: Boolean,
    onToggleOtherDevices: () -> Unit,
    onScan: (start: Boolean) -> Unit,
    onConnect: (id: String) -> Unit,
    onOpenDetail: (id: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val partition = remember(facts.devices) { partitionBluetoothDevices(facts.devices) }
    val alertMessage = remember(facts.status) { statusAlertMessage(facts.status) }
    var showAdvancedTools by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .testTag(UiPageTags.BLUETOOTH_LIST),
        contentPadding = PaddingValues(top = tokens.spacing.cardInset, bottom = HomeMetrics.bubbleRadius),
    ) {
            if (alertMessage != null) {
                item(key = "ble.status.alert") {
                    Column(modifier = Modifier.padding(bottom = HomeMetrics.paragraphGap)) {
                        SettingsSectionLabel(
                            title = com.phonedsh.ui.i18n.pdshText("蓝牙状态", "Bluetooth status"),
                            indent = HomeMetrics.contentInset,
                        )
                        SettingsGroupCard {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(BLUETOOTH_STATUS_ALERT_TAG)
                                    .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.cardInset),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(tokens.spacing.badgeInsetH),
                            ) {
                                PdshIconView(
                                    icon = PdshIcon.WARNING,
                                    size = HomeMetrics.processIcon,
                                    tint = tokens.colors.pageWarning,
                                    contentDescription = null,
                                )
                                BasicText(
                                    text = alertMessage,
                                    style = type.listItem.copy(
                                        fontWeight = FontWeight.Medium,
                                        color = tokens.colors.pageWarning,
                                    ),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            if (facts.message.isNotBlank()) {
                item(key = "ble.message") {
                    Box(modifier = Modifier.padding(bottom = HomeMetrics.paragraphGap)) {
                        SettingsGroupCard {
                            BasicText(
                                text = facts.message,
                                style = type.listItem.copy(
                                    color = tokens.colors.textPrimary,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(BLUETOOTH_MESSAGE_TAG)
                                    .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.cardInset),
                            )
                        }
                    }
                }
            }

            if (partition.myDevices.isNotEmpty()) {
                item(key = "ble.section.my.header") {
                    SettingsSectionLabel(title = "我的设备", indent = HomeMetrics.contentInset)
                }
                itemsIndexed(
                    items = partition.myDevices,
                    key = { _, device -> "ble.my.${device.id}" },
                ) { index, device ->
                    val isLast = index == partition.myDevices.lastIndex
                    GroupedLazyRowBox(
                        isFirst = index == 0,
                        isLast = isLast,
                        bottomGap = if (isLast) HomeMetrics.paragraphGap else null,
                    ) {
                        MyDeviceRow(
                            device = device,
                            onClick = { onOpenDetail(device.id) },
                        )
                    }
                }
            }

            if (partition.discovered.isNotEmpty()) {
                item(key = "ble.section.discovered.header") {
                    SettingsSectionLabel(title = "发现的设备", indent = HomeMetrics.contentInset)
                }
                itemsIndexed(
                    items = partition.discovered,
                    key = { _, device -> "ble.disc.${device.id}" },
                ) { index, device ->
                    val isLast = index == partition.discovered.lastIndex
                    GroupedLazyRowBox(
                        isFirst = index == 0,
                        isLast = isLast,
                        bottomGap = if (isLast) HomeMetrics.paragraphGap else null,
                    ) {
                        DiscoveredDeviceRow(
                            device = device,
                            connectTag = if (index == 0) {
                                UiPageTags.BLUETOOTH_CONNECT
                            } else {
                                "${UiPageTags.BLUETOOTH_CONNECT}.${device.id}"
                            },
                            onConnect = { onConnect(device.id) },
                        )
                    }
                }
            } else if (partition.myDevices.isEmpty()) {
                item(key = "ble.section.empty") {
                    Box(modifier = Modifier.padding(bottom = HomeMetrics.paragraphGap)) {
                        BluetoothEmptyCard(
                            available = facts.available,
                            scanning = facts.scanning,
                            onStartScan = { onScan(true) },
                        )
                    }
                }
            }

            if (partition.other.isNotEmpty()) {
                val primaryConnectOccupied = partition.discovered.isNotEmpty()
                item(key = "ble.section.other.header") {
                    GroupedLazyRowBox(
                        isFirst = true,
                        isLast = !showOtherDevices,
                        bottomGap = if (!showOtherDevices) HomeMetrics.paragraphGap else null,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = HomeMetrics.homePrimaryButtonHeight)
                                .clickable(role = Role.Button, onClick = onToggleOtherDevices)
                                .testTag(BLUETOOTH_OTHER_DISCLOSURE_TAG)
                                .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
                        ) {
                            DeviceIconBadge(
                                icon = PdshIcon.DEVICE_RADIO,
                                tint = tokens.colors.textSecondary,
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(tokens.spacing.codeBlockOuterInsetV),
                            ) {
                                BasicText(
                                    text = pdshLocalize(UiStrings.BLE_OTHER_DEVICES_COUNT).format(partition.other.size),
                                    style = type.processBody.copy(
                                        fontWeight = FontWeight.Medium,
                                        color = tokens.colors.textPrimary,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                BasicText(
                                    text = "未识别到已知设备能力",
                                    style = type.caption.copy(
                                        color = tokens.colors.textSecondary,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            PdshChevron(
                                expanded = showOtherDevices,
                                tint = tokens.colors.textPlaceholder,
                            )
                        }
                    }
                }
                if (showOtherDevices) {
                    itemsIndexed(
                        items = partition.other,
                        key = { _, device -> "ble.other.${device.id}" },
                    ) { index, device ->
                        val isLast = index == partition.other.lastIndex
                        GroupedLazyRowBox(
                            isFirst = false,
                            isLast = isLast,
                            bottomGap = if (isLast) HomeMetrics.paragraphGap else null,
                        ) {
                            DiscoveredDeviceRow(
                                device = device,
                                connectTag = if (!primaryConnectOccupied && index == 0) {
                                    UiPageTags.BLUETOOTH_CONNECT
                                } else {
                                    "${UiPageTags.BLUETOOTH_CONNECT}.${device.id}"
                                },
                                onConnect = { onConnect(device.id) },
                            )
                        }
                    }
                }
            }

            item(key = "ble.section.advanced") {
                SettingsGroupCard {
                    com.phonedsh.ui.disclosure.PdshDisclosure(
                        expanded = showAdvancedTools,
                        onToggle = { showAdvancedTools = !showAdvancedTools },
                        tag = "pdsh.bluetooth.advanced.disclosure",
                        header = {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
                                    .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
                            ) {
                                BasicText(
                                    text = "高级与遗留检查",
                                    style = type.processBody.copy(
                                        fontWeight = FontWeight.Medium,
                                        color = tokens.colors.textPrimary,
                                    ),
                                    modifier = Modifier.weight(1f),
                                )
                                PdshChevron(
                                    expanded = showAdvancedTools,
                                    tint = tokens.colors.textPlaceholder,
                                )
                            }
                        },
                        body = {
                            BasicText(
                                text = "暂未挂载遗留检查项。",
                                style = settingsFootnoteStyle().copy(color = tokens.colors.textSecondary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = HomeMetrics.chromeInset,
                                        end = HomeMetrics.chromeInset,
                                        bottom = tokens.spacing.cardInset,
                                    ),
                            )
                        },
                    )
                }
            }
        }
}

@Composable
private fun GroupedLazyRowBox(
    isFirst: Boolean,
    isLast: Boolean,
    bottomGap: Dp? = null,
    content: @Composable () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val radius = CornerSize(SettingsCardRadius)
    val shape = RoundedCornerShape(
        topStart = if (isFirst) radius else ZeroCornerSize,
        topEnd = if (isFirst) radius else ZeroCornerSize,
        bottomStart = if (isLast) radius else ZeroCornerSize,
        bottomEnd = if (isLast) radius else ZeroCornerSize,
    )
    var mod = Modifier
        .fillMaxWidth()
        .padding(horizontal = SettingsCardMargin)
    if (bottomGap != null) {
        mod = mod.padding(bottom = bottomGap)
    }
    mod = mod.background(tokens.colors.surface, shape)
    if (isFirst) {
        mod = mod.padding(top = tokens.spacing.jsonChevronGap)
    }
    if (isLast) {
        mod = mod.padding(bottom = tokens.spacing.jsonChevronGap)
    }
    Column(modifier = mod) {
        content()
    }
}

@Composable
private fun ScanToolbarCapsule(
    scanning: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val description = if (scanning) "停止扫描" else "扫描附近 BLE 设备"
    val bg = if (enabled) tokens.colors.userBubble else tokens.colors.userBubble.copy(alpha = 0.5f)
    val ink = if (enabled) tokens.colors.textPrimary else tokens.colors.tertiary
    Row(
        modifier = Modifier
            .height(tokens.spacing.codeExpandHeight)
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .testTag(UiPageTags.BLUETOOTH_SCAN)
            .padding(horizontal = tokens.spacing.cardInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.iconText),
    ) {
        if (scanning) {
            CircularProgressIndicator(
                modifier = Modifier.size(tokens.spacing.cardInset),
                strokeWidth = tokens.spacing.codeBlockOuterInsetV,
                color = ink,
            )
            BasicText(
                text = "停止",
                style = type.listItem.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                ),
                maxLines = 1,
            )
        } else {
            BasicText(
                text = "扫描",
                style = type.listItem.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun DeviceIconBadge(
    icon: PdshIcon,
    tint: Color,
) {
    val tokens = LocalUiTokens.current
    Box(
        modifier = Modifier
            .size(HomeMetrics.sendButton)
            .clip(CircleShape)
            .background(tokens.colors.userBubble),
        contentAlignment = Alignment.Center,
    ) {
        PdshIconView(
            icon = icon,
            size = HomeMetrics.chromeInset,
            tint = tint,
            contentDescription = null,
        )
    }
}

@Composable
private fun MyDeviceRow(
    device: BluetoothDeviceFact,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val unavailable = device.phase == BluetoothDevicePhase.UNAVAILABLE
    val badgeIcon = if (isPriorityBoardName(device.name)) PdshIcon.CPU else PdshIcon.DEVICE_RADIO
    val badgeTint = if (device.phase == BluetoothDevicePhase.CONNECTED) {
        tokens.colors.homeSuccess
    } else {
        tokens.colors.pageWarning
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = HomeMetrics.homePrimaryButtonHeight)
            .then(
                if (unavailable) {
                    Modifier
                } else {
                    Modifier.clickable(role = Role.Button, onClick = onClick)
                },
            )
            .testTag("pdsh.bluetooth.device.${device.id}")
            .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
    ) {
        DeviceIconBadge(icon = badgeIcon, tint = badgeTint)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(tokens.spacing.codeBlockOuterInsetV),
        ) {
            BasicText(
                text = device.name,
                style = settingsLabelStyle().copy(
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textPrimary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = connectedSummary(device),
                style = settingsFootnoteStyle().copy(
                    color = if (unavailable) tokens.colors.pageWarning else tokens.colors.textSecondary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!unavailable) {
            SettingsChevron(tint = tokens.colors.textPlaceholder)
        }
    }
}

@Composable
private fun DiscoveredDeviceRow(
    device: BluetoothDeviceFact,
    connectTag: String,
    onConnect: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val priority = isPriorityBoardName(device.name)
    val badgeIcon = if (priority) PdshIcon.CPU else PdshIcon.DEVICE_RADIO
    val badgeTint = if (priority) tokens.colors.textPrimary else tokens.colors.textSecondary
    val connectDesc = "连接 ${device.name}"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = HomeMetrics.homePrimaryButtonHeight)
            .clickable(role = Role.Button, onClick = onConnect)
            .testTag("pdsh.bluetooth.device.${device.id}")
            .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
    ) {
        DeviceIconBadge(icon = badgeIcon, tint = badgeTint)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(tokens.spacing.codeBlockOuterInsetV),
        ) {
            BasicText(
                text = device.name,
                style = settingsLabelStyle().copy(
                    fontWeight = FontWeight.Medium,
                    color = tokens.colors.textPrimary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = discoveredSubtitle(device),
                style = settingsFootnoteStyle().copy(
                    color = tokens.colors.textSecondary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .height(tokens.spacing.codeExpandHeight)
                .clip(CircleShape)
                .background(tokens.colors.userBubble)
                .clickable(role = Role.Button, onClick = onConnect)
                .semantics { contentDescription = connectDesc }
                .testTag(connectTag)
                .padding(horizontal = tokens.spacing.cardInset),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "连接",
                style = type.listItem.copy(
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textPrimary,
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun BluetoothEmptyCard(
    available: Boolean,
    scanning: Boolean,
    onStartScan: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    SettingsGroupCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(BLUETOOTH_EMPTY_TAG)
                .padding(horizontal = HomeMetrics.bubbleRadius, vertical = tokens.spacing.codeWrapButton),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(tokens.spacing.badgeInsetH),
        ) {
            if (scanning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(HomeMetrics.composerIcon),
                    strokeWidth = tokens.spacing.codeBlockOuterInsetV,
                    color = tokens.colors.textSecondary,
                )
                BasicText(
                    text = "正在寻找附近的蓝牙设备…",
                    style = type.processBody.copy(
                        fontWeight = FontWeight.Medium,
                        color = tokens.colors.textSecondary,
                        textAlign = TextAlign.Center,
                    ),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(HomeMetrics.navButton)
                        .clip(CircleShape)
                        .background(tokens.colors.userBubble),
                    contentAlignment = Alignment.Center,
                ) {
                    PdshIconView(
                        icon = PdshIcon.DEVICE_RADIO,
                        size = HomeMetrics.contentInset,
                        tint = tokens.colors.textSecondary,
                        contentDescription = null,
                    )
                }
                BasicText(
                    text = if (available) "暂未发现可连接的硬件" else "蓝牙暂不可用",
                    style = type.processBody.copy(
                        fontWeight = FontWeight.Medium,
                        color = tokens.colors.textPrimary,
                        textAlign = TextAlign.Center,
                    ),
                )
                BasicText(
                    text = if (available) {
                        "点右上角「扫描」查找附近 BLE 设备"
                    } else {
                        "打开本页并启用蓝牙后可扫描附近 BLE 设备"
                    },
                    style = settingsFootnoteStyle().copy(
                        color = tokens.colors.textSecondary,
                        textAlign = TextAlign.Center,
                    ),
                )
                if (available) {
                    Box(
                        modifier = Modifier
                            .padding(top = tokens.spacing.jsonChevronGap)
                            .height(tokens.spacing.codeHeaderHeight)
                            .clip(CircleShape)
                            .background(tokens.colors.userBubble)
                            .clickable(role = Role.Button, onClick = onStartScan)
                            .testTag(BLUETOOTH_EMPTY_SCAN_TAG)
                            .padding(horizontal = HomeMetrics.chromeInset),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "开始扫描",
                            style = type.listItem.copy(
                                fontWeight = FontWeight.SemiBold,
                                color = tokens.colors.textPrimary,
                            ),
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Level 2: BluetoothDeviceDetailPage
// ---------------------------------------------------------------------------

@Composable
private fun BluetoothDeviceDetailPage(
    device: BluetoothDeviceFact?,
    message: String,
    onBack: () -> Unit,
    onConnect: (id: String) -> Unit,
    onDisconnect: (id: String) -> Unit,
    onGrantRead: (id: String, enabled: Boolean) -> Unit,
    onGrantAlert: (id: String, enabled: Boolean) -> Unit,
    onRead: (id: String, profile: String) -> Unit,
    onAlert: (id: String, level: Int) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    var showLogs by remember(device?.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .testTag(BLUETOOTH_DETAIL_ROOT_TAG),
    ) {
        SettingsNavBar(
            title = device?.name ?: "设备详情",
            onBack = onBack,
        )
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .navigationBarsPadding()
                .testTag(BLUETOOTH_DETAIL_LIST_TAG),
            contentPadding = PaddingValues(top = tokens.spacing.cardInset, bottom = HomeMetrics.bubbleRadius),
            verticalArrangement = Arrangement.spacedBy(HomeMetrics.paragraphGap),
        ) {
            if (device == null) {
                item(key = "detail.missing") {
                    SettingsGroupCard {
                        BasicText(
                            text = "该设备已不在当前列表中，请返回蓝牙设备页重新扫描。",
                            style = type.listItem.copy(
                                color = tokens.colors.textSecondary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = HomeMetrics.chromeInset, vertical = HomeMetrics.chromeInset),
                        )
                    }
                }
            } else if (device.phase == BluetoothDevicePhase.UNAVAILABLE) {
                item(key = "detail.unavailable") {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsSectionLabel(title = "当前状态", indent = HomeMetrics.contentInset)
                        SettingsGroupCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.cardInset),
                                verticalArrangement = Arrangement.spacedBy(tokens.spacing.jsonChevronGap),
                            ) {
                                BasicText(
                                    text = device.state,
                                    style = settingsLabelStyle().copy(
                                        fontWeight = FontWeight.SemiBold,
                                        color = tokens.colors.pageWarning,
                                    ),
                                )
                                signalLabel(device.rssi)?.let { signal ->
                                    BasicText(
                                        text = signal,
                                        style = settingsFootnoteStyle().copy(color = tokens.colors.textSecondary),
                                    )
                                }
                            }
                        }
                    }
                }
            } else if (device.phase == BluetoothDevicePhase.IDLE) {
                item(key = "detail.idle") {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsSectionLabel(title = "当前状态", indent = HomeMetrics.contentInset)
                        SettingsGroupCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = tokens.spacing.jsonChevronGap),
                            ) {
                                DetailKeyValueRow(label = "状态", value = device.state)
                                signalLabel(device.rssi)?.let { signal ->
                                    DetailKeyValueRow(label = "信号", value = signal)
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
                                        .clickable(role = Role.Button) { onConnect(device.id) }
                                        .testTag(UiPageTags.BLUETOOTH_CONNECT)
                                        .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.cardInset),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    BasicText(
                                        text = "连接并发现设备能力",
                                        style = settingsLabelStyle().copy(
                                            fontWeight = FontWeight.Medium,
                                            color = tokens.colors.textPrimary,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                val isConnected = device.phase == BluetoothDevicePhase.CONNECTED

                // 1. Overview card
                item(key = "detail.overview") {
                    SettingsGroupCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.cardInset),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(tokens.spacing.badgeInsetH)
                                    .clip(CircleShape)
                                    .background(if (isConnected) tokens.colors.homeSuccess else tokens.colors.pageWarning),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(tokens.spacing.codeBlockOuterInsetV),
                            ) {
                                BasicText(
                                    text = device.state,
                                    style = settingsLabelStyle().copy(
                                        fontWeight = FontWeight.SemiBold,
                                        color = tokens.colors.textPrimary,
                                    ),
                                )
                                signalLabel(device.rssi)?.let { signal ->
                                    BasicText(
                                        text = signal,
                                        style = settingsFootnoteStyle().copy(
                                            color = tokens.colors.textSecondary,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }

                // 2. Operation result card
                if (message.isNotBlank()) {
                    item(key = "detail.result") {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            SettingsSectionLabel(title = "操作结果", indent = HomeMetrics.contentInset)
                            SettingsGroupCard {
                                BasicText(
                                    text = message,
                                    style = type.listItem.copy(
                                        color = tokens.colors.textPrimary,
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(BLUETOOTH_DETAIL_RESULT_TAG)
                                        .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.cardInset),
                                )
                            }
                        }
                    }
                }

                // 3. Grants card
                item(key = "detail.grants") {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsSectionLabel(title = "Agent 能力与工具授权", indent = HomeMetrics.contentInset)
                        SettingsGroupCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = tokens.spacing.jsonChevronGap),
                            ) {
                                DetailGrantRow(
                                    label = "允许读取标准数据",
                                    checked = device.allowRead,
                                    enabled = isConnected,
                                    tag = UiPageTags.BLUETOOTH_GRANT_READ,
                                    onToggle = { onGrantRead(device.id, it) },
                                )
                                if ("alert" in device.profiles) {
                                    DetailGrantRow(
                                        label = "允许提醒控制（蜂鸣 / 震动）",
                                        checked = device.allowAlert,
                                        enabled = isConnected,
                                        tag = UiPageTags.BLUETOOTH_GRANT_ALERT,
                                        onToggle = { onGrantAlert(device.id, it) },
                                    )
                                }
                                if (isConnected && device.profiles.isEmpty()) {
                                    BasicText(
                                        text = "尚未发现可用标准能力；厂商私有服务需要专用适配器。",
                                        style = settingsFootnoteStyle().copy(
                                            color = tokens.colors.textSecondary,
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
                                    )
                                }
                            }
                        }
                        BasicText(
                            text = "每次连接需单独授权 Agent 读取或提醒控制；仅用于当前页面的读取与提醒测试。",
                            style = type.caption.copy(
                                color = tokens.colors.textPlaceholder,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = HomeMetrics.contentInset, vertical = HomeMetrics.disclosureGap),
                        )
                    }
                }

                // 4. Quick read & alert tests card
                if (device.profiles.isNotEmpty()) {
                    item(key = "detail.quick-tests") {
                        val readableProfiles = device.profiles.filter { it != "alert" }
                        val hasAlert = "alert" in device.profiles
                        Column(modifier = Modifier.fillMaxWidth()) {
                            SettingsSectionLabel(title = "快捷读取与提醒测试", indent = HomeMetrics.contentInset)
                            SettingsGroupCard {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = tokens.spacing.jsonChevronGap),
                                ) {
                                    readableProfiles.forEach { profile ->
                                        val reading = device.readings[profile]
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
                                                .clickable(enabled = device.allowRead, role = Role.Button) {
                                                    onRead(device.id, profile)
                                                }
                                                .testTag("${UiPageTags.BLUETOOTH_READ}.$profile")
                                                .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.badgeInsetH),
                                        ) {
                                            BasicText(
                                                text = pdshLocalize(UiStrings.BLE_READ_PROFILE).format(profile),
                                                style = settingsLabelStyle().copy(
                                                    color = if (device.allowRead) {
                                                        tokens.colors.textPrimary
                                                    } else {
                                                        tokens.colors.tertiary
                                                    },
                                                ),
                                                modifier = Modifier.weight(1f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            BasicText(
                                                text = reading ?: "点击读取",
                                                style = type.listItem.copy(
                                                    color = when {
                                                        reading != null -> tokens.colors.textSecondary
                                                        device.allowRead -> tokens.colors.textPlaceholder
                                                        else -> tokens.colors.tertiary
                                                    },
                                                ),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (hasAlert) {
                                        DetailAlertLevelRow(
                                            label = "停止提醒",
                                            enabled = device.allowAlert,
                                            tag = "pdsh.bluetooth.alert.0",
                                            onClick = { onAlert(device.id, 0) },
                                        )
                                        DetailAlertLevelRow(
                                            label = "轻度提醒",
                                            enabled = device.allowAlert,
                                            tag = "pdsh.bluetooth.alert.1",
                                            onClick = { onAlert(device.id, 1) },
                                        )
                                        DetailAlertLevelRow(
                                            label = "高度提醒",
                                            enabled = device.allowAlert,
                                            tag = "pdsh.bluetooth.alert.2",
                                            onClick = { onAlert(device.id, 2) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 5. Collapsed connection logs card
                if (device.events.isNotEmpty()) {
                    item(key = "detail.logs") {
                        SettingsGroupCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = tokens.spacing.jsonChevronGap),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
                                        .clickable(role = Role.Button) { showLogs = !showLogs }
                                        .testTag(BLUETOOTH_LOGS_DISCLOSURE_TAG)
                                        .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(HomeMetrics.disclosureGap),
                                ) {
                                    BasicText(
                                        text = "连接日志（${device.events.size}）",
                                        style = type.processBody.copy(
                                            color = tokens.colors.textSecondary,
                                        ),
                                        modifier = Modifier.weight(1f),
                                    )
                                    PdshChevron(
                                        expanded = showLogs,
                                        tint = tokens.colors.textPlaceholder,
                                    )
                                }
                                if (showLogs) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(
                                                start = HomeMetrics.chromeInset,
                                                end = HomeMetrics.chromeInset,
                                                bottom = tokens.spacing.cardInset,
                                            ),
                                        verticalArrangement = Arrangement.spacedBy(tokens.spacing.jsonChevronGap),
                                    ) {
                                        device.events.forEach { event ->
                                            BasicText(
                                                text = event,
                                                style = type.caption.copy(
                                                    fontFamily = FontFamily.Monospace,
                                                    color = tokens.colors.textSecondary,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 6. Bottom centered red Disconnect card
                item(key = "detail.disconnect") {
                    SettingsGroupCard {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
                                .clickable(role = Role.Button) { onDisconnect(device.id) }
                                .testTag(UiPageTags.BLUETOOTH_DISCONNECT)
                                .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.cardInset),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "断开连接",
                                style = type.processBody.copy(
                                    fontWeight = FontWeight.Medium,
                                    color = tokens.colors.danger,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailAlertLevelRow(
    label: String,
    enabled: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag)
            .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            style = settingsLabelStyle().copy(
                color = if (enabled) {
                    tokens.colors.textPrimary
                } else {
                    tokens.colors.tertiary
                },
            ),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DetailGrantRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    tag: String,
    onToggle: (Boolean) -> Unit,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = HomeMetrics.homePrimaryButtonHeight)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onToggle,
            )
            .testTag(tag)
            .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.badgeInsetH),
    ) {
        BasicText(
            text = label,
            style = settingsLabelStyle().copy(
                color = if (enabled) tokens.colors.textPrimary else tokens.colors.tertiary,
            ),
            modifier = Modifier.weight(1f),
        )
        SettingsSwitch(checked = checked, enabled = enabled)
    }
}

@Composable
private fun DetailKeyValueRow(
    label: String,
    value: String,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = HomeMetrics.defaultMinListRowHeight)
            .padding(horizontal = HomeMetrics.chromeInset, vertical = tokens.spacing.badgeInsetH),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.badgeInsetH),
    ) {
        BasicText(
            text = label,
            style = settingsLabelStyle().copy(color = tokens.colors.textPrimary),
        )
        Spacer(modifier = Modifier.weight(1f))
        BasicText(
            text = value,
            style = settingsValueStyle().copy(color = tokens.colors.textSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal const val UNNAMED_BLE_DEVICE: String = "未命名 BLE 设备"
internal const val BLUETOOTH_STATUS_ALERT_TAG: String = "pdsh.bluetooth.status.alert"
internal const val BLUETOOTH_MESSAGE_TAG: String = "pdsh.bluetooth.message"
internal const val BLUETOOTH_EMPTY_TAG: String = "pdsh.bluetooth.empty"
internal const val BLUETOOTH_EMPTY_SCAN_TAG: String = "pdsh.bluetooth.empty.scan"
internal const val BLUETOOTH_OTHER_DISCLOSURE_TAG: String = "pdsh.bluetooth.other.disclosure"
internal const val BLUETOOTH_DETAIL_ROOT_TAG: String = "pdsh.bluetooth.detail.root"
internal const val BLUETOOTH_DETAIL_LIST_TAG: String = "pdsh.bluetooth.detail.list"
internal const val BLUETOOTH_DETAIL_RESULT_TAG: String = "pdsh.bluetooth.detail.result"
internal const val BLUETOOTH_LOGS_DISCLOSURE_TAG: String = "pdsh.bluetooth.logs.disclosure"
