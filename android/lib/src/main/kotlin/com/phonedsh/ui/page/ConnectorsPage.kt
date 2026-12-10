// SPDX-License-Identifier: MIT
//
// ConnectorsPage: the 发现 page (`examples/probe-app/PhoneDSHProbe/ConnectorsPage.swift`).
//
// Split into two tabs directly under the navigation bar:
//   - Left:  设备 (Devices) — 小智Link, Bluetooth peripherals, Mac/PC (PCLink),
//            Android TV / ADB, and SSH hosts, each with step-by-step
//            onboarding/connection guidance, live status, and a direct jump
//            into its setup page.
//   - Right: 连接器 (Connectors) — Gmail, QQ Mail, NetEase Mail, GitHub,
//            Tencent Docs, Web search, and Custom MCP servers, plus Plugins
//            and tools.
// Phone data (calendar, contacts…) is a permission, not a device or connector,
// and lives in 我的 › 手机权限.
package com.phonedsh.ui.page

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.phonedsh.lib.R
import com.phonedsh.ui.ConnectorsMetrics
import com.phonedsh.ui.HomeMetrics
import com.phonedsh.ui.SettingsMetrics
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.surface.HomePrimaryAction
import com.phonedsh.ui.surface.SettingsCardGap
import com.phonedsh.ui.surface.SettingsChevron
import com.phonedsh.ui.surface.SettingsGroupCard
import com.phonedsh.ui.surface.SettingsHairline
import com.phonedsh.ui.surface.SettingsNavBar
import com.phonedsh.ui.surface.SettingsSectionLabel
import com.phonedsh.ui.surface.settingsLabelStyle
import com.phonedsh.ui.theme.LocalUiDarkTheme
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/** Two top-level tabs under 发现: left = 设备, right = 连接器. */
public enum class DiscoverTab {
    DEVICES,
    CONNECTORS,
    ;

    internal fun title(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(languageId, "设备", "Devices")
        CONNECTORS -> UiStrings.settingsNativeText(languageId, "连接器", "Connectors")
    }
}

/** One hardware or remote device entry under 发现 › 设备 (mirrors iOS `DiscoverDevice`). */
public enum class DiscoverDevice(
    internal val icon: PdshIcon,
    internal val accentColor: Color,
) {
    XIAOZHI_LINK(PdshIcon.WAVEFORM, Color(0xFF30B0C7)),
    BLUETOOTH_PERIPHERALS(PdshIcon.DEVICE_RADIO, Color(0xFF298FEB)),
    COMPUTER(PdshIcon.DESKTOP_COMPUTER, Color(0xFF409473)),
    ANDROID_TV(PdshIcon.DEVICE, Color(0xFFE67D2E)),
    SSH_HOST(PdshIcon.TERMINAL, Color(0xFF70707A)),
    ;

    public companion object {
        public val featuredHardware: List<DiscoverDevice> = listOf(XIAOZHI_LINK)
        public val moreDevices: List<DiscoverDevice> = listOf(BLUETOOTH_PERIPHERALS, COMPUTER, ANDROID_TV, SSH_HOST)
    }

    internal data class GuideStep(
        val number: Int,
        val title: String,
        val detail: String,
    )

    internal fun title(languageId: String?): String = when (this) {
        XIAOZHI_LINK -> UiStrings.settingsNativeText(languageId, "小智Link", "XiaoZhi Link")
        BLUETOOTH_PERIPHERALS -> UiStrings.settingsNativeText(languageId, "蓝牙外设", "Bluetooth peripherals")
        COMPUTER -> UiStrings.settingsNativeText(languageId, "电脑（Mac / PC）", "Computer (Mac / PC)")
        ANDROID_TV -> UiStrings.settingsNativeText(languageId, "Android 电视 / 设备", "Android TV / Device")
        SSH_HOST -> UiStrings.settingsNativeText(languageId, "SSH 主机", "SSH hosts")
    }

    internal fun subtitle(languageId: String?): String = when (this) {
        XIAOZHI_LINK -> UiStrings.settingsNativeText(
            languageId,
            "语音唤醒、灯效控制与硬件协同",
            "Voice wake, lighting & hardware companion",
        )
        BLUETOOTH_PERIPHERALS -> UiStrings.settingsNativeText(
            languageId,
            "标准 GATT 与 PDSH Link 蓝牙外设",
            "Standard GATT & PDSH Link Bluetooth devices",
        )
        COMPUTER -> UiStrings.settingsNativeText(
            languageId,
            "扫码配对 PCLink，远程操作电脑工作区",
            "Scan QR to pair PCLink and work on your computer",
        )
        ANDROID_TV -> UiStrings.settingsNativeText(
            languageId,
            "局域网自动发现电视或无线 ADB 控制",
            "Auto-discover LAN TVs or connect over wireless ADB",
        )
        SSH_HOST -> UiStrings.settingsNativeText(
            languageId,
            "连接 Linux / macOS 远程服务器执行命令",
            "Run commands and transfer files on remote hosts",
        )
    }

    internal fun transportTag(languageId: String?): String = when (this) {
        XIAOZHI_LINK -> UiStrings.settingsNativeText(languageId, "蓝牙 + USB-C", "BLE + USB-C")
        BLUETOOTH_PERIPHERALS -> UiStrings.settingsNativeText(languageId, "蓝牙 BLE", "Bluetooth BLE")
        COMPUTER -> UiStrings.settingsNativeText(languageId, "扫码配对 · PCLink", "QR Pair · PCLink")
        ANDROID_TV -> UiStrings.settingsNativeText(languageId, "局域网无线 ADB", "LAN Wireless ADB")
        SSH_HOST -> UiStrings.settingsNativeText(languageId, "SSH 密钥 / 密码", "SSH Key / Password")
    }

    internal fun primaryActionTitle(languageId: String?): String = when (this) {
        XIAOZHI_LINK -> UiStrings.settingsNativeText(languageId, "打开蓝牙扫描并连接", "Scan & connect via Bluetooth")
        BLUETOOTH_PERIPHERALS -> UiStrings.settingsNativeText(languageId, "扫描附近蓝牙设备", "Scan nearby Bluetooth devices")
        COMPUTER -> UiStrings.settingsNativeText(languageId, "前往电脑配对与管理", "Pair or manage computer")
        ANDROID_TV -> UiStrings.settingsNativeText(languageId, "扫描局域网电视 / ADB", "Scan LAN TVs / ADB")
        SSH_HOST -> UiStrings.settingsNativeText(languageId, "管理 SSH 主机", "Manage SSH hosts")
    }

    internal fun guideSteps(languageId: String?): List<GuideStep> {
        fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
        return when (this) {
            XIAOZHI_LINK -> listOf(
                GuideStep(
                    1,
                    t("给小智Link 上电并开启蓝牙", "Power on XiaoZhi Link & Bluetooth"),
                    t(
                        "用 USB-C 给板子上电，确认指示灯亮起，并开启手机蓝牙与附近设备权限。",
                        "Power the board over USB-C, confirm the indicator lights up, and keep Bluetooth on.",
                    ),
                ),
                GuideStep(
                    2,
                    t("蓝牙扫描并连接板子", "Scan and connect over Bluetooth"),
                    t(
                        "点击上方按钮进入蓝牙页扫描，选择以 PhoneAgent- 开头的设备连接。连上后会自动创建「小智Link」专属 Bot 并开启控制能力。",
                        "Open Bluetooth Devices, tap Scan, and connect to PhoneAgent-xxxx to create its dedicated XiaoZhi Link Bot.",
                    ),
                ),
                GuideStep(
                    3,
                    t("语音唤醒与协同操控", "Voice wake & companion control"),
                    t(
                        "连接成功后可对板子说「你好小智」唤醒对话，或在设备详情中查看灯效与工具状态。",
                        "Once connected, use the wake word on the board or inspect its lighting and Link tools.",
                    ),
                ),
            )
            BLUETOOTH_PERIPHERALS -> listOf(
                GuideStep(
                    1,
                    t("开启外设广播", "Put peripheral in advertising mode"),
                    t(
                        "打开外设电源并靠近手机；支持标准 GATT（心率、电量、温湿度、提醒）及 PDSH Link 设备。",
                        "Power on nearby standard GATT (battery, heart rate, temperature, alert) or PDSH Link devices.",
                    ),
                ),
                GuideStep(
                    2,
                    t("扫描并点按连接", "Scan and tap to connect"),
                    t(
                        "在蓝牙设备页点「扫描」，点击发现的设备建立连接。",
                        "Tap Scan on Bluetooth Devices and select your peripheral.",
                    ),
                ),
                GuideStep(
                    3,
                    t("按需授权与打开面板", "Grant access & open device panel"),
                    t(
                        "连接后可在设备详情页开启「允许读取 / 提醒」或打开控制面板，并自动生成设备 Bot。",
                        "Grant read/alert permissions or open the device panel from the detail screen.",
                    ),
                ),
            )
            COMPUTER -> listOf(
                GuideStep(
                    1,
                    t("在电脑端启动 PCLink", "Start PCLink on your computer"),
                    t(
                        "在 Mac 或 PC 终端安装并启动 pclink，终端会展示配对二维码。",
                        "Install and start pclink on your Mac or PC to show the pairing QR code.",
                    ),
                ),
                GuideStep(
                    2,
                    t("手机扫码完成加密配对", "Scan QR code to pair"),
                    t(
                        "进入「已连接的电脑」点击配对并扫描二维码，完成端到端加密握手。",
                        "Open Connected Computer, tap Pair, and scan the QR code.",
                    ),
                ),
                GuideStep(
                    3,
                    t("切换电脑工作区远程协作", "Switch to computer workspace"),
                    t(
                        "配对完成后在左侧栏切换到电脑端，即可远程查看并操作电脑上的 DSH 会话。",
                        "Switch to your computer workspace in the left drawer to run desktop DSH tasks.",
                    ),
                ),
            )
            ANDROID_TV -> listOf(
                GuideStep(
                    1,
                    t("同局域网并开启无线调试", "Join same Wi-Fi & enable ADB"),
                    t(
                        "确保手机与电视 / Android 设备连在同一 Wi-Fi，并在开发者选项中开启「网络 ADB / 无线调试」。",
                        "Connect to the same Wi-Fi and enable Network ADB / Wireless Debugging in Developer Options.",
                    ),
                ),
                GuideStep(
                    2,
                    t("扫描发现并允许授权", "Scan & tap Allow on the TV"),
                    t(
                        "进入设置页扫描局域网设备，点击「连接」并在电视屏幕上点「允许调试」。",
                        "Scan your LAN, tap Connect, and accept the debugging prompt on the TV.",
                    ),
                ),
            )
            SSH_HOST -> listOf(
                GuideStep(
                    1,
                    t("准备远程主机凭据", "Prepare host credentials"),
                    t(
                        "确认 Linux / macOS 主机已开启 SSH 服务，准备好主机地址、端口（默认 22）、用户名与私钥或密码。",
                        "Ensure SSH is enabled on the target host and have address, port (22), username, and key/password ready.",
                    ),
                ),
                GuideStep(
                    2,
                    t("新增主机并测试连接", "Add host & test connectivity"),
                    t(
                        "在 SSH 主机页添加连接（密钥仅存本机 Android 密钥库），测试通过后即可在对话中使用。",
                        "Save the host in SSH Settings (credentials stay in Android Keystore) and verify connectivity.",
                    ),
                ),
            )
        }
    }

    internal fun tips(languageId: String?): List<String> {
        fun t(zh: String, en: String): String = UiStrings.settingsNativeText(languageId, zh, en)
        return when (this) {
            XIAOZHI_LINK -> listOf(
                t(
                    "若扫描不到 PhoneAgent 设备，请重新插拔板子电源并确认手机已授予附近蓝牙设备权限。",
                    "If PhoneAgent does not appear, replug power and verify Nearby Devices Bluetooth permission.",
                ),
            )
            BLUETOOTH_PERIPHERALS -> listOf(
                t(
                    "未知能力的附近设备默认折叠在「其他附近设备」中，已连接或已识别能力的设备会置顶展示。",
                    "Unknown nearby peripherals stay folded under Other Nearby Devices.",
                ),
            )
            COMPUTER -> listOf(
                t(
                    "同一时间最多绑定一台电脑；如需更换电脑，请先在「已连接的电脑」中解除当前配对。",
                    "Only one computer can be paired at a time; unpair first to switch.",
                ),
            )
            ANDROID_TV -> listOf(
                t(
                    "若局域网未自动发现，可在页面下方手动输入电视 IP 和 5555 端口测试连接。",
                    "If LAN discovery misses the TV, enter its IP and port 5555 manually.",
                ),
            )
            SSH_HOST -> listOf(
                t(
                    "优先推荐使用 Ed25519 / RSA 私钥登录，更安全且免去密码交互。",
                    "Ed25519 or RSA private keys are recommended over passwords.",
                ),
            )
        }
    }
}

/** Live device status projected from host facts for 发现 › 设备. */
@Immutable
public data class DiscoverDeviceStatusSummary(
    public val bluetoothDevices: List<BluetoothDeviceFact> = emptyList(),
    public val connectedComputerValue: String? = null,
    public val connectedComputerName: String? = null,
    public val connectedComputerOnline: Boolean? = null,
    public val xiaozhiVoiceArmed: Boolean = false,
    public val xiaozhiBotBound: Boolean = false,
    public val androidAdb: AndroidAdbFacts = AndroidAdbFacts(),
    public val sshConnections: List<SSHConnectionFact> = emptyList(),
) {
    internal val connectedBluetooth: List<BluetoothDeviceFact>
        get() = bluetoothDevices.filter {
            it.phase == BluetoothDevicePhase.CONNECTED || it.state == "已连接"
        }

    internal val xiaozhiBoard: BluetoothDeviceFact?
        get() = bluetoothDevices.firstOrNull { it.name.startsWith("PhoneAgent") }

    internal val xiaozhiConnected: Boolean
        get() = connectedBluetooth.any { it.name.startsWith("PhoneAgent") }
}

/** Connection phase for MCP/mail connectors in 发现 › 连接器 (`ConnectorsPage.swift:560-566`). */
public enum class DiscoverConnectorPhase {
    NOT_CONNECTED,
    CONNECTING,
    NEEDS_REAUTH,
    CONNECTED,
}

/** One entry of the 连接器 group (`DiscoverConnector`, `ConnectorsPage.swift`). */
public enum class DiscoverConnector(
    /** The tile's glyph ink, the baseline's per-connector tint. */
    internal val tint: Color,
) {
    GMAIL(Color(0xFFEB4236)),
    QQ_MAIL(Color(0xFF1287F2)),
    NETEASE_MAIL(Color(0xFFD9292E)),
    GITHUB(Color(0xFF21262E)),
    TENCENT_DOCS(Color(0xFF1E6FFF)),
    DEVICES(Color(0xFF30B0C7)),
    WEB_SEARCH(Color(0xFF33C759)),
    MCP(Color.Unspecified),
    ;

    public companion object {
        /** Software/account connectors shown in the right-hand「连接器」tab. */
        public val connectorTabEntries: List<DiscoverConnector> = listOf(
            GMAIL,
            QQ_MAIL,
            NETEASE_MAIL,
            GITHUB,
            TENCENT_DOCS,
            WEB_SEARCH,
            MCP,
        )
    }

    /** Theme-aware glyph tint so dark monochrome marks stay legible in dark mode (BUG-AND-726). */
    internal fun resolvedTint(darkTheme: Boolean, fallback: Color): Color = when {
        tint == Color.Unspecified -> fallback
        this == GITHUB && darkTheme -> fallback
        else -> tint
    }

    internal fun title(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(languageId, "设备", "Devices")
        WEB_SEARCH -> UiStrings.settingsNativeText(languageId, "网页搜索", "Web search")
        MCP -> UiStrings.settingsNativeText(languageId, "自定义 MCP 服务", "Custom MCP server")
        GMAIL -> "Gmail"
        GITHUB -> "GitHub"
        QQ_MAIL -> UiStrings.settingsNativeText(languageId, "QQ 邮箱", "QQ Mail")
        NETEASE_MAIL -> UiStrings.settingsNativeText(languageId, "网易邮箱", "NetEase Mail")
        TENCENT_DOCS -> UiStrings.settingsNativeText(languageId, "腾讯文档", "Tencent Docs")
    }

    /** The mail provider id behind a mailbox row (`MailProvider.id`), else `null`. */
    public val mailProviderId: String?
        get() = when (this) {
            QQ_MAIL -> "qq"
            NETEASE_MAIL -> "netease"
            else -> null
        }

    internal fun subtitle(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(languageId, "通过蓝牙连接外设", "Peripherals over Bluetooth")
        WEB_SEARCH -> UiStrings.settingsNativeText(languageId, "让 DSH 搜索和读取网页", "Let DSH search and read the web")
        MCP -> UiStrings.settingsNativeText(languageId, "添加你自己的服务地址", "Add your own server")
        GMAIL -> UiStrings.settingsNativeText(languageId, "连接账号、搜索和阅读邮件", "Connect an account, search and read mail")
        GITHUB -> UiStrings.settingsNativeText(languageId, "浏览已授权的仓库", "Browse authorized repositories")
        QQ_MAIL -> UiStrings.settingsNativeText(languageId, "用授权码登录，在对话里收发邮件", "Sign in with an authorization code to read and send mail in chat")
        NETEASE_MAIL -> UiStrings.settingsNativeText(languageId, "163、126、yeah.net，在对话里收发邮件", "163, 126 and yeah.net mail in chat")
        TENCENT_DOCS -> UiStrings.settingsNativeText(languageId, "在对话里查找、阅读和编辑文档", "Find, read and edit documents in chat")
    }

    /** Default action word when not connected (`ConnectorsPage.swift:553-582`). */
    internal fun pillTitle(languageId: String?): String = when (this) {
        DEVICES -> UiStrings.settingsNativeText(languageId, "未连接", "Not connected")
        GMAIL, GITHUB -> UiStrings.settingsNativeText(languageId, "打开", "Open")
        WEB_SEARCH -> UiStrings.settingsNativeText(languageId, "已启用", "Active")
        MCP -> UiStrings.settingsNativeText(languageId, "配置", "Set up")
        QQ_MAIL, NETEASE_MAIL, TENCENT_DOCS -> UiStrings.settingsNativeText(languageId, "连接", "Connect")
    }
}

/** Test tags of the 发现 page. */
public object ConnectorsPageTags {
    public const val ROOT: String = "pdsh.connectors.root"
    public const val BACK: String = "pdsh.connectors.back"
    public const val TAB_DEVICES: String = "pdsh.connectors.tab.devices"
    public const val TAB_CONNECTORS: String = "pdsh.connectors.tab.connectors"
    public const val LIST: String = "pdsh.connectors.list"
    public const val ROW_PREFIX: String = "pdsh.connectors.row."
    public const val DEVICE_ROW_PREFIX: String = "pdsh.connectors.device."
    public const val DEVICE_GUIDE_ROOT: String = "pdsh.connectors.deviceGuide.root"
    public const val DEVICE_GUIDE_PRIMARY: String = "pdsh.connectors.deviceGuide.primary"
    public const val PLUGINS_TOOLS: String = "pdsh.connectors.pluginsTools"
    public const val SHEET: String = "pdsh.connectors.sheet"
    public const val SHEET_ACTION: String = "pdsh.connectors.sheet.action"
}

/**
 * The 发现 page: top segmented tab switcher (left = 设备, right = 连接器).
 *
 * @param onOpen a connector row was tapped; the host pushes that connector's
 *   setup page directly.
 * @param onOpenPluginsTools 更多 › 插件与工具 (`NativeConfigurationPage`).
 * @param languageId the stored language preference, for the bilingual copy.
 * @param connected Connectors with a saved account; their pill reads 已连接.
 */
@Composable
public fun ConnectorsPage(
    onOpen: (DiscoverConnector) -> Unit,
    onOpenPluginsTools: () -> Unit,
    modifier: Modifier = Modifier,
    languageId: String? = null,
    connected: Set<DiscoverConnector> = emptySet(),
    /** Optional host-provided Metalio hardware discovery section (设备 tab, #253). */
    metalioDiscoverRow: (@Composable () -> Unit)? = null,
    connectorPhases: Map<DiscoverConnector, DiscoverConnectorPhase> = emptyMap(),
    onBack: (() -> Unit)? = null,
    deviceStatus: DiscoverDeviceStatusSummary = DiscoverDeviceStatusSummary(),
    onOpenDevice: (DiscoverDevice) -> Unit = { onOpen(DiscoverConnector.DEVICES) },
    initialTab: DiscoverTab = DiscoverTab.DEVICES,
) {
    val tokens = LocalUiTokens.current
    var selectedTab by rememberSaveable { mutableStateOf(initialTab) }
    var selectedDeviceName by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedDevice = selectedDeviceName?.let { name ->
        DiscoverDevice.entries.firstOrNull { it.name == name }
    }

    BackHandler(enabled = selectedDevice != null) {
        selectedDeviceName = null
    }

    if (selectedDevice != null) {
        DiscoverDeviceGuideView(
            device = selectedDevice,
            deviceStatus = deviceStatus,
            languageId = languageId,
            onBack = { selectedDeviceName = null },
            onPrimaryAction = { onOpenDevice(selectedDevice) },
            modifier = modifier,
        )
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .testTag(ConnectorsPageTags.ROOT),
    ) {
        SettingsNavBar(
            title = UiStrings.settingsNativeText(languageId, "发现", "Discover"),
            onBack = onBack,
            backTag = ConnectorsPageTags.BACK,
        )
        DiscoverSegmentedTabBar(
            selectedTab = selectedTab,
            languageId = languageId,
            onSelect = { selectedTab = it },
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag(ConnectorsPageTags.LIST),
            contentPadding = PaddingValues(
                top = HomeMetrics.navTop,
                bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
                    ConnectorsMetrics.listBottom.coerceAtLeast(HomeMetrics.composerIcon),
            ),
            verticalArrangement = Arrangement.spacedBy(SettingsCardGap),
        ) {
            if (selectedTab == DiscoverTab.DEVICES) {
                // Metalio open-device LAN pairing (#253) belongs to the 设备 tab:
                // its own host-provided section sits above 智能硬件, exactly where
                // iOS renders `MetalioDiscoverShortcut()` after `DevicePanelShortcuts()`.
                if (metalioDiscoverRow != null) {
                    item(key = "metalio_hardware") {
                        metalioDiscoverRow()
                    }
                }
                item(key = "smart_hardware") {
                    Column {
                        SettingsSectionLabel(
                            title = UiStrings.settingsNativeText(languageId, "智能硬件", "Smart hardware"),
                        )
                        SettingsGroupCard {
                            Column(Modifier.fillMaxWidth().padding(vertical = HomeMetrics.navTop / 2)) {
                                DiscoverDevice.featuredHardware.forEach { device ->
                                    DiscoverDeviceRow(
                                        device = device,
                                        badge = deviceBadge(device, deviceStatus, languageId),
                                        languageId = languageId,
                                        onClick = { selectedDeviceName = device.name },
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "more_devices") {
                    Column {
                        SettingsSectionLabel(
                            title = UiStrings.settingsNativeText(languageId, "更多设备", "More devices"),
                        )
                        SettingsGroupCard {
                            Column(Modifier.fillMaxWidth().padding(vertical = HomeMetrics.navTop / 2)) {
                                DiscoverDevice.moreDevices.forEach { device ->
                                    DiscoverDeviceRow(
                                        device = device,
                                        badge = deviceBadge(device, deviceStatus, languageId),
                                        languageId = languageId,
                                        onClick = { selectedDeviceName = device.name },
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "onboarding_hints") {
                    Column {
                        SettingsSectionLabel(
                            title = UiStrings.settingsNativeText(languageId, "接入提示", "Quick start"),
                        )
                        SettingsGroupCard {
                            DiscoverOnboardingHintsCard(languageId = languageId)
                        }
                    }
                }
            } else {
                item(key = "connectors") {
                    Column {
                        SettingsSectionLabel(title = UiStrings.settingsNativeText(languageId, "连接器", "Connectors"))
                        SettingsGroupCard {
                            Column(Modifier.fillMaxWidth().padding(vertical = HomeMetrics.navTop / 2)) {
                                DiscoverConnector.connectorTabEntries.forEach { connector ->
                                    ConnectorRow(
                                        connector = connector,
                                        badge = connectorStatusBadge(
                                            connector = connector,
                                            connected = connected,
                                            phases = connectorPhases,
                                            deviceStatus = deviceStatus,
                                            languageId = languageId,
                                        ),
                                        languageId = languageId,
                                        dividerBelow = false,
                                        onSelect = { onOpen(connector) },
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "more") {
                    Column {
                        SettingsSectionLabel(title = UiStrings.settingsNativeText(languageId, "更多", "More"))
                        SettingsGroupCard {
                            Column(Modifier.fillMaxWidth().padding(vertical = HomeMetrics.navTop / 2)) {
                                ConnectorLinkRow(
                                    label = UiStrings.settingsNativeText(languageId, "插件与工具", "Plugins and tools"),
                                    icon = PdshIcon.PUZZLE,
                                    onClick = onOpenPluginsTools,
                                    modifier = Modifier.testTag(ConnectorsPageTags.PLUGINS_TOOLS),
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
private fun DiscoverSegmentedTabBar(
    selectedTab: DiscoverTab,
    languageId: String?,
    onSelect: (DiscoverTab) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val trackShape = RoundedCornerShape(tokens.radius.codeBlock)
    val segmentShape = RoundedCornerShape(tokens.radius.codeBlock - tokens.spacing.codeBlockOuterInsetV)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = tokens.geometry.pageOuterMarginH, vertical = HomeMetrics.navTop)
            .clip(trackShape)
            .background(tokens.colors.userBubble)
            .border(tokens.stroke.hairline, tokens.colors.borderList, trackShape)
            .padding(tokens.spacing.codeBlockOuterInsetV),
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.codeBlockOuterInsetV),
    ) {
        DiscoverTab.entries.forEach { tab ->
            val isSelected = tab == selectedTab
            val tag = if (tab == DiscoverTab.DEVICES) {
                ConnectorsPageTags.TAB_DEVICES
            } else {
                ConnectorsPageTags.TAB_CONNECTORS
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(SettingsMetrics.segmentedHeight)
                    .clip(segmentShape)
                    .background(if (isSelected) tokens.colors.surface else Color.Transparent)
                    .then(
                        if (isSelected) {
                            Modifier.border(tokens.stroke.hairline, tokens.colors.borderList, segmentShape)
                        } else {
                            Modifier
                        },
                    )
                    .clickable(role = Role.Tab, onClick = { onSelect(tab) })
                    .semantics { selected = isSelected }
                    .testTag(tag),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = tab.title(languageId),
                    style = type.listItem.copy(
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (isSelected) tokens.colors.textPrimary else tokens.colors.textSecondary,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

internal data class DeviceStatusBadge(
    val active: Boolean,
    val text: String,
)

private fun deviceBadge(
    device: DiscoverDevice,
    status: DiscoverDeviceStatusSummary,
    languageId: String?,
): DeviceStatusBadge = when (device) {
    DiscoverDevice.XIAOZHI_LINK -> if (status.xiaozhiConnected) {
        DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连接", "Connected"))
    } else {
        DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "去接入", "Set up"))
    }
    DiscoverDevice.BLUETOOTH_PERIPHERALS -> {
        val count = status.connectedBluetooth.size
        if (count > 0) {
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连 $count 台", "$count connected"))
        } else {
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "去扫描", "Scan"))
        }
    }
    DiscoverDevice.COMPUTER -> {
        val summary = status.connectedComputerValue?.trim().orEmpty()
        when {
            summary.isEmpty() || summary == "未配对" || summary.equals("Not paired", ignoreCase = true) ->
                DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "未配对", "Not paired"))
            summary == "离线" || summary.equals("Offline", ignoreCase = true) ->
                DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "离线", "Offline"))
            else -> DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "在线", "Online"))
        }
    }
    DiscoverDevice.ANDROID_TV -> if (status.androidAdb.enabled && status.androidAdb.host.isNotBlank()) {
        DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已配置", "Configured"))
    } else {
        DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "去发现", "Discover"))
    }
    DiscoverDevice.SSH_HOST -> {
        val count = status.sshConnections.size
        if (count > 0) {
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已配 $count 台", "$count saved"))
        } else {
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "未配置", "Set up"))
        }
    }
}

@Composable
private fun DiscoverDeviceIcon(
    device: DiscoverDevice,
    size: Dp,
) {
    com.phonedsh.ui.icon.HardwareAvatar(
        spec = com.phonedsh.ui.icon.HardwareAvatarSpec.forDiscoverDevice(device),
        size = size,
        circular = false,
    )
}

@Composable
private fun DiscoverDeviceRow(
    device: DiscoverDevice,
    badge: DeviceStatusBadge,
    languageId: String?,
    onClick: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .testTag(ConnectorsPageTags.DEVICE_ROW_PREFIX + device.name.lowercase())
            .semantics(mergeDescendants = true) {}
            .padding(
                horizontal = SettingsMetrics.ROW_CONTENT_INSET_PT.dp,
                vertical = tokens.spacing.cardInset,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
    ) {
        DiscoverDeviceIcon(device = device, size = HomeMetrics.sendButton)
        Column(
            modifier = Modifier.weight(1f).padding(end = tokens.geometry.bubbleBadgeGap),
            verticalArrangement = Arrangement.spacedBy(tokens.spacing.codeBlockOuterInsetV),
        ) {
            BasicText(
                text = device.title(languageId),
                style = type.body.copy(color = tokens.colors.textPrimary, fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = device.subtitle(languageId),
                style = type.caption.copy(
                    color = tokens.colors.textPlaceholder,
                    fontSize = ConnectorsMetrics.subtitleSize,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        StatusBadgeTrailing(badge = badge)
    }
}

@Composable
private fun StatusBadgeTrailing(badge: DeviceStatusBadge) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.geometry.bubbleBadgeGap),
    ) {
        if (badge.active) {
            Box(
                modifier = Modifier
                    .size(ConnectorsMetrics.statusDotSize)
                    .clip(CircleShape)
                    .background(tokens.colors.success),
            )
        }
        BasicText(
            text = badge.text,
            style = type.caption.copy(
                color = if (badge.active) tokens.colors.textSecondary else tokens.colors.textPlaceholder,
                fontSize = ConnectorsMetrics.subtitleSize,
                fontWeight = if (badge.active) FontWeight.Medium else FontWeight.Normal,
            ),
            maxLines = 1,
        )
        SettingsChevron(tint = tokens.colors.iconMuted)
    }
}

internal fun connectorStatusBadge(
    connector: DiscoverConnector,
    connected: Set<DiscoverConnector>,
    phases: Map<DiscoverConnector, DiscoverConnectorPhase>,
    deviceStatus: DiscoverDeviceStatusSummary,
    languageId: String?,
): DeviceStatusBadge {
    if (connector.mailProviderId != null) {
        val isConnected = connector in connected || phases[connector] == DiscoverConnectorPhase.CONNECTED
        return if (isConnected) {
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连接", "Connected"))
        } else {
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "连接", "Connect"))
        }
    }
    if (connector == DiscoverConnector.TENCENT_DOCS) {
        val phase = phases[connector]
            ?: if (connector in connected) DiscoverConnectorPhase.CONNECTED else DiscoverConnectorPhase.NOT_CONNECTED
        return when (phase) {
            DiscoverConnectorPhase.CONNECTED ->
                DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连接", "Connected"))
            DiscoverConnectorPhase.CONNECTING ->
                DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "连接中", "Connecting"))
            DiscoverConnectorPhase.NEEDS_REAUTH ->
                DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "重新连接", "Reconnect"))
            DiscoverConnectorPhase.NOT_CONNECTED ->
                DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "连接", "Connect"))
        }
    }
    return when (connector) {
        DiscoverConnector.DEVICES -> {
            val count = deviceStatus.connectedBluetooth.size
            if (count > 0) {
                DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连 $count 台", "$count connected"))
            } else {
                DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "未连接", "Not connected"))
            }
        }
        DiscoverConnector.WEB_SEARCH ->
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已启用", "Active"))
        DiscoverConnector.MCP -> if (connector in connected) {
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连接", "Connected"))
        } else {
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "配置", "Set up"))
        }
        DiscoverConnector.GMAIL, DiscoverConnector.GITHUB -> if (connector in connected) {
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连接", "Connected"))
        } else {
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "打开", "Open"))
        }
        DiscoverConnector.QQ_MAIL, DiscoverConnector.NETEASE_MAIL, DiscoverConnector.TENCENT_DOCS ->
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "打开", "Open"))
    }
}

@Composable
private fun DiscoverOnboardingHintsCard(languageId: String?) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val hints = listOf(
        Triple(
            PdshIcon.WAVEFORM,
            DiscoverDevice.XIAOZHI_LINK.accentColor,
            UiStrings.settingsNativeText(
                languageId,
                "小智Link：通电后点进去扫蓝牙连接 PhoneAgent-xxxx，连上后自动创建专属 Bot。",
                "XiaoZhi Link: power on and connect to PhoneAgent-xxxx over Bluetooth to auto-create its Bot.",
            ),
        ),
        Triple(
            PdshIcon.DESKTOP_COMPUTER,
            DiscoverDevice.COMPUTER.accentColor,
            UiStrings.settingsNativeText(
                languageId,
                "电脑 / 电视 / SSH：点选对应设备查看分步接入指引，支持扫码配对电脑与局域网发现电视。",
                "Computer / TV / SSH: tap any device for step-by-step setup, QR pairing, or LAN discovery.",
            ),
        ),
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = SettingsMetrics.ROW_CONTENT_INSET_PT.dp,
                vertical = tokens.spacing.cardInset,
            ),
        verticalArrangement = Arrangement.spacedBy(ConnectorsMetrics.aboutHeaderTop),
    ) {
        hints.forEach { (icon, tint, text) ->
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(ConnectorsMetrics.aboutHeaderTop),
            ) {
                PdshIconView(
                    icon = icon,
                    size = HomeMetrics.chromeInset,
                    tint = tint,
                    contentDescription = null,
                    modifier = Modifier.padding(top = tokens.spacing.codeBlockOuterInsetV),
                )
                BasicText(
                    text = text,
                    style = type.secondary.copy(
                        color = tokens.colors.textSecondary,
                    ),
                )
            }
        }
    }
}

@Composable
private fun DiscoverDeviceGuideView(
    device: DiscoverDevice,
    deviceStatus: DiscoverDeviceStatusSummary,
    languageId: String?,
    onBack: () -> Unit,
    onPrimaryAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val badge = guideLiveSummary(device, deviceStatus, languageId)
    val statusRows = deviceStatusRows(device, deviceStatus, languageId)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .testTag(ConnectorsPageTags.DEVICE_GUIDE_ROOT),
    ) {
        SettingsNavBar(
            title = device.title(languageId),
            onBack = onBack,
            backTag = ConnectorsPageTags.BACK,
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = tokens.spacing.cardInset,
                bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
                    ConnectorsMetrics.sheetBodyTop,
            ),
            verticalArrangement = Arrangement.spacedBy(SettingsCardGap),
        ) {
            item(key = "hero") {
                SettingsGroupCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = HomeMetrics.contentInset, vertical = HomeMetrics.contentInset),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
                    ) {
                        DiscoverDeviceIcon(device = device, size = HomeMetrics.homePrimaryButtonHeight)
                        BasicText(
                            text = device.title(languageId),
                            style = type.headline.copy(
                                fontWeight = FontWeight.Bold,
                                color = tokens.colors.textPrimary,
                            ),
                        )
                        BasicText(
                            text = device.subtitle(languageId),
                            style = type.listItem.copy(
                                color = tokens.colors.textPlaceholder,
                                textAlign = TextAlign.Center,
                            ),
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(HomeMetrics.navTop),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                text = device.transportTag(languageId),
                                style = type.tagLabel.copy(
                                    color = tokens.colors.textSecondary,
                                ),
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(tokens.colors.userBubble)
                                    .border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape)
                                    .padding(
                                        horizontal = tokens.spacing.badgeInsetH,
                                        vertical = tokens.spacing.badgeInsetV,
                                    ),
                            )
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(tokens.colors.userBubble)
                                    .border(tokens.stroke.hairline, tokens.colors.borderList, CircleShape)
                                    .padding(
                                        horizontal = tokens.spacing.badgeInsetH,
                                        vertical = tokens.spacing.badgeInsetV,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(tokens.geometry.bubbleBadgeGap),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(ConnectorsMetrics.statusDotSize)
                                        .clip(CircleShape)
                                        .background(if (badge.active) tokens.colors.success else tokens.colors.iconMuted),
                                )
                                BasicText(
                                    text = badge.text,
                                    style = type.tagLabel.copy(
                                        fontWeight = FontWeight.Medium,
                                        color = if (badge.active) tokens.colors.textPrimary else tokens.colors.textSecondary,
                                    ),
                                )
                            }
                        }
                        HomePrimaryAction(
                            label = device.primaryActionTitle(languageId),
                            onClick = onPrimaryAction,
                            tag = ConnectorsPageTags.DEVICE_GUIDE_PRIMARY,
                            modifier = Modifier.padding(top = ConnectorsMetrics.aboutRowSpacing),
                        )
                    }
                }
            }

            if (statusRows.isNotEmpty()) {
                item(key = "status") {
                    Column {
                        SettingsSectionLabel(
                            title = UiStrings.settingsNativeText(languageId, "当前连接状态", "Current status"),
                        )
                        SettingsGroupCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        horizontal = SettingsMetrics.ROW_CONTENT_INSET_PT.dp,
                                        vertical = tokens.spacing.cardInset,
                                    ),
                                verticalArrangement = Arrangement.spacedBy(ConnectorsMetrics.aboutHeaderTop),
                            ) {
                                statusRows.forEach { (label, value, highlight) ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        BasicText(
                                            text = label,
                                            style = type.processBody.copy(color = tokens.colors.textPrimary),
                                            modifier = Modifier.weight(1f),
                                        )
                                        BasicText(
                                            text = value,
                                            style = type.listItem.copy(
                                                fontWeight = if (highlight) FontWeight.Medium else FontWeight.Normal,
                                                color = if (highlight) tokens.colors.success else tokens.colors.textSecondary,
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "steps") {
                Column {
                    SettingsSectionLabel(
                        title = UiStrings.settingsNativeText(languageId, "如何接入与连接", "How to onboard & connect"),
                    )
                    SettingsGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = SettingsMetrics.ROW_CONTENT_INSET_PT.dp,
                                    vertical = ConnectorsMetrics.sheetBodySpacing,
                                ),
                            verticalArrangement = Arrangement.spacedBy(ConnectorsMetrics.sheetBodySpacing),
                        ) {
                            device.guideSteps(languageId).forEach { step ->
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(HomeMetrics.composerIcon)
                                            .clip(CircleShape)
                                            .background(device.accentColor),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        BasicText(
                                            text = step.number.toString(),
                                            style = type.secondary.copy(
                                                fontWeight = FontWeight.Bold,
                                                color = tokens.colors.onAccent,
                                            ),
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(ConnectorsMetrics.aboutRowSpacing),
                                    ) {
                                        BasicText(
                                            text = step.title,
                                            style = type.processBody.copy(
                                                fontWeight = FontWeight.SemiBold,
                                                color = tokens.colors.textPrimary,
                                            ),
                                        )
                                        BasicText(
                                            text = step.detail,
                                            style = type.secondary.copy(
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

            item(key = "tips") {
                Column {
                    SettingsSectionLabel(
                        title = UiStrings.settingsNativeText(languageId, "连接提示", "Connection tips"),
                    )
                    SettingsGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = SettingsMetrics.ROW_CONTENT_INSET_PT.dp,
                                    vertical = ConnectorsMetrics.sheetBodySpacing,
                                ),
                            verticalArrangement = Arrangement.spacedBy(ConnectorsMetrics.aboutHeaderTop),
                        ) {
                            device.tips(languageId).forEach { tip ->
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(ConnectorsMetrics.aboutHeaderTop),
                                ) {
                                    PdshIconView(
                                        icon = PdshIcon.INFO,
                                        size = HomeMetrics.chromeInset,
                                        tint = tokens.colors.warning,
                                        contentDescription = null,
                                        modifier = Modifier.padding(top = tokens.spacing.codeBlockOuterInsetV),
                                    )
                                    BasicText(
                                        text = tip,
                                        style = type.secondary.copy(
                                            color = tokens.colors.textSecondary,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (device == DiscoverDevice.XIAOZHI_LINK) {
                item(key = "guide.moreTools") {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsSectionLabel(
                            title = UiStrings.settingsNativeText(languageId, "更多工具", "More tools"),
                        )
                        SettingsGroupCard {
                            InfoRow(
                                title = UiStrings.settingsNativeText(
                                    languageId,
                                    "USB 固件更新（DEBUG）",
                                    "USB firmware update (DEBUG)",
                                ),
                                value = null,
                                onClick = { onPrimaryAction() },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun resolveComputerPeer(status: DiscoverDeviceStatusSummary): Pair<String, Boolean>? {
    val explicitName = status.connectedComputerName?.trim()?.takeIf(String::isNotEmpty)
    if (explicitName != null) {
        val online = status.connectedComputerOnline ?: run {
            val raw = status.connectedComputerValue?.trim().orEmpty()
            raw.isNotEmpty() && raw != "未配对" && raw != "离线" &&
                !raw.equals("Not paired", ignoreCase = true) &&
                !raw.equals("Offline", ignoreCase = true) &&
                !raw.startsWith("离线")
        }
        return explicitName to online
    }
    val summary = status.connectedComputerValue?.trim().orEmpty()
    if (summary.isEmpty() || summary == "未配对" || summary.equals("Not paired", ignoreCase = true)) {
        return null
    }
    val parts = summary.split("·").map { it.trim() }.filter { it.isNotEmpty() }
    val online = status.connectedComputerOnline ?: (
        summary != "离线" &&
            !summary.equals("Offline", ignoreCase = true) &&
            !summary.startsWith("离线") &&
            !summary.startsWith("Offline", ignoreCase = true)
        )
    val peerName = when {
        parts.size >= 2 -> parts.drop(1).joinToString(" · ")
        summary in setOf("在线", "离线", "Online", "Offline") -> summary
        else -> summary
    }
    return peerName to online
}

internal fun guideLiveSummary(
    device: DiscoverDevice,
    status: DiscoverDeviceStatusSummary,
    languageId: String?,
): DeviceStatusBadge = when (device) {
    DiscoverDevice.XIAOZHI_LINK -> if (status.xiaozhiConnected || status.xiaozhiVoiceArmed) {
        DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连接", "Connected"))
    } else {
        DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "未连接", "Not connected"))
    }
    DiscoverDevice.BLUETOOTH_PERIPHERALS -> {
        val count = status.connectedBluetooth.size
        if (count > 0) {
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连接 $count 台", "$count connected"))
        } else {
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "未连接", "Not connected"))
        }
    }
    DiscoverDevice.COMPUTER -> {
        val peer = resolveComputerPeer(status)
        if (peer == null) {
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "未配对", "Not paired"))
        } else {
            val (peerName, online) = peer
            val bareState = peerName in setOf("在线", "离线", "Online", "Offline")
            if (online) {
                val label = if (bareState) {
                    UiStrings.settingsNativeText(languageId, "在线", "Online")
                } else {
                    UiStrings.settingsNativeText(languageId, "在线 · $peerName", "Online · $peerName")
                }
                DeviceStatusBadge(true, label)
            } else {
                val label = if (bareState) {
                    UiStrings.settingsNativeText(languageId, "离线", "Offline")
                } else {
                    UiStrings.settingsNativeText(languageId, "离线 · $peerName", "Offline · $peerName")
                }
                DeviceStatusBadge(false, label)
            }
        }
    }
    DiscoverDevice.ANDROID_TV -> if (status.androidAdb.enabled && status.androidAdb.host.isNotBlank()) {
        DeviceStatusBadge(true, "${status.androidAdb.host}:${status.androidAdb.port}")
    } else {
        DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "未配置", "Not configured"))
    }
    DiscoverDevice.SSH_HOST -> {
        val count = status.sshConnections.size
        if (count > 0) {
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已保存 $count 台主机", "$count hosts saved"))
        } else {
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "未配置", "Not configured"))
        }
    }
}

internal fun deviceStatusRows(
    device: DiscoverDevice,
    status: DiscoverDeviceStatusSummary,
    languageId: String?,
): List<Triple<String, String, Boolean>> = when (device) {
    DiscoverDevice.XIAOZHI_LINK -> buildList {
        status.xiaozhiBoard?.let { board ->
            add(
                Triple(
                    UiStrings.settingsNativeText(languageId, "蓝牙设备", "BLE device"),
                    "${board.name} · ${board.state}",
                    board.phase == BluetoothDevicePhase.CONNECTED || board.state == "已连接",
                ),
            )
        }
        add(
            Triple(
                UiStrings.settingsNativeText(languageId, "语音唤醒通道", "Voice wake link"),
                if (status.xiaozhiVoiceArmed) {
                    UiStrings.settingsNativeText(languageId, "监听中", "Listening")
                } else {
                    UiStrings.settingsNativeText(languageId, "未连接", "Not connected")
                },
                status.xiaozhiVoiceArmed,
            ),
        )
        val botBound = status.xiaozhiBotBound || status.xiaozhiConnected
        add(
            Triple(
                UiStrings.settingsNativeText(languageId, "专属设备 Bot", "Device Bot"),
                if (botBound) {
                    UiStrings.settingsNativeText(languageId, "已绑定", "Bound")
                } else {
                    UiStrings.settingsNativeText(languageId, "连接后自动创建", "Auto-created on connect")
                },
                botBound,
            ),
        )
    }
    DiscoverDevice.BLUETOOTH_PERIPHERALS -> status.connectedBluetooth.take(4).map { dev ->
        Triple(dev.name, UiStrings.settingsNativeText(languageId, "已连接", "Connected"), true)
    }
    DiscoverDevice.COMPUTER -> buildList {
        val peer = resolveComputerPeer(status)
        if (peer != null) {
            val (peerName, online) = peer
            add(Triple(UiStrings.settingsNativeText(languageId, "电脑名称", "Computer"), peerName, false))
            add(
                Triple(
                    UiStrings.settingsNativeText(languageId, "状态", "Status"),
                    if (online) {
                        UiStrings.settingsNativeText(languageId, "在线", "Online")
                    } else {
                        UiStrings.settingsNativeText(languageId, "离线", "Offline")
                    },
                    online,
                ),
            )
        }
    }
    DiscoverDevice.ANDROID_TV -> buildList {
        if (status.androidAdb.host.isNotBlank()) {
            add(
                Triple(
                    UiStrings.settingsNativeText(languageId, "目标地址", "Endpoint"),
                    "${status.androidAdb.host}:${status.androidAdb.port}",
                    status.androidAdb.enabled,
                ),
            )
            add(
                Triple(
                    UiStrings.settingsNativeText(languageId, "控制开关", "Control"),
                    if (status.androidAdb.enabled) {
                        UiStrings.settingsNativeText(languageId, "已开启", "Enabled")
                    } else {
                        UiStrings.settingsNativeText(languageId, "已关闭", "Disabled")
                    },
                    status.androidAdb.enabled,
                ),
            )
        }
    }
    DiscoverDevice.SSH_HOST -> status.sshConnections.take(3).map { conn ->
        val label = conn.alias.ifBlank { conn.host }
        Triple(label, "${conn.username}@${conn.host}:${conn.port}", false)
    }
}

/** Connector artwork on a transparent tile matching the decluttered Discover layout. */
@Composable
private fun ConnectorTile(
    connector: DiscoverConnector,
    size: Dp,
) {
    val tokens = LocalUiTokens.current
    val darkTheme = LocalUiDarkTheme.current
    val iconSize = size * ConnectorsMetrics.TILE_GLYPH_RATIO
    Box(
        modifier = Modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        when (connector) {
            DiscoverConnector.GMAIL -> Image(
                painter = painterResource(R.drawable.connector_gmail),
                contentDescription = null,
                modifier = Modifier.size(iconSize),
            )
            DiscoverConnector.MCP -> Image(
                painter = painterResource(R.drawable.connector_mcp),
                contentDescription = null,
                modifier = Modifier.size(iconSize),
                colorFilter = ColorFilter.tint(connector.resolvedTint(darkTheme, tokens.colors.textPrimary)),
            )
            DiscoverConnector.GITHUB -> PdshIconView(
                PdshIcon.GITHUB_MARK,
                iconSize,
                connector.resolvedTint(darkTheme, tokens.colors.textPrimary),
                null,
            )
            // The published QQ Mail artwork is the full app icon; Tencent Docs is a transparent mark.
            DiscoverConnector.QQ_MAIL -> Image(
                painter = painterResource(R.drawable.connector_qq_mail),
                contentDescription = null,
                modifier = Modifier.size(size * 0.62f).clip(RoundedCornerShape(size * 0.62f * 0.225f)),
            )
            DiscoverConnector.TENCENT_DOCS -> Image(
                painter = painterResource(R.drawable.connector_tencent_docs),
                contentDescription = null,
                modifier = Modifier.size(size * 0.68f),
            )
            DiscoverConnector.NETEASE_MAIL -> Image(
                painter = painterResource(R.drawable.connector_netease_mail),
                contentDescription = null,
                modifier = Modifier.size(size * 0.56f),
            )
            DiscoverConnector.DEVICES -> PdshIconView(
                PdshIcon.DEVICE_RADIO,
                iconSize,
                connector.resolvedTint(darkTheme, tokens.colors.textPrimary),
                null,
            )
            DiscoverConnector.WEB_SEARCH -> PdshIconView(
                PdshIcon.GLOBE,
                iconSize,
                connector.resolvedTint(darkTheme, tokens.colors.textPrimary),
                null,
            )
        }
    }
}

/** One 连接器 row: tile, Medium name + 1-line subtitle, and trailing status badge + chevron (`connectorRow(_:)`). */
@Composable
private fun ConnectorRow(
    connector: DiscoverConnector,
    badge: DeviceStatusBadge,
    languageId: String?,
    dividerBelow: Boolean,
    onSelect: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onSelect)
                .testTag(ConnectorsPageTags.ROW_PREFIX + connector.name.lowercase())
                .semantics(mergeDescendants = true) {}
                .padding(horizontal = SettingsMetrics.ROW_CONTENT_INSET_PT.dp, vertical = tokens.spacing.cardInset),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
        ) {
            ConnectorTile(connector, HomeMetrics.sendButton)
            Column(
                modifier = Modifier.weight(1f).padding(end = HomeMetrics.navTop),
                verticalArrangement = Arrangement.spacedBy(tokens.spacing.codeBlockOuterInsetV),
            ) {
                BasicText(
                    text = connector.title(languageId),
                    style = type.body.copy(color = tokens.colors.textPrimary, fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    text = connector.subtitle(languageId),
                    style = type.caption.copy(color = tokens.colors.textPlaceholder, fontSize = ConnectorsMetrics.subtitleSize),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            StatusBadgeTrailing(badge = badge)
        }
        if (dividerBelow) {
            SettingsHairline(Modifier.align(Alignment.BottomCenter).padding(start = ConnectorsMetrics.rowSeparatorInset))
        }
    }
}

/** A plain navigation row inside a card: icon, label, chevron. */
@Composable
private fun ConnectorLinkRow(
    label: String,
    icon: PdshIcon,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SettingsMetrics.GROUPED_LIST_MIN_ROW_HEIGHT_PT.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = tokens.geometry.pageOuterMarginH),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(HomeMetrics.composerIcon),
            contentAlignment = Alignment.Center,
        ) {
            PdshIconView(
                icon = icon,
                size = HomeMetrics.processIcon,
                tint = tokens.colors.textPrimary,
                contentDescription = null,
            )
        }
        BasicText(
            text = label,
            style = settingsLabelStyle().copy(color = tokens.colors.textPrimary),
            modifier = Modifier.weight(1f).padding(start = tokens.spacing.iconText, end = tokens.spacing.cardInset),
        )
        SettingsChevron(tint = tokens.colors.textPlaceholder)
    }
}
