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

import com.phonedsh.ui.surface.SettingsFootnoteRow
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.phonedsh.lib.R
import com.phonedsh.ui.ConnectorsMetrics
import com.phonedsh.ui.DiscoverMetrics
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
    METALIO_EINK(PdshIcon.DEVICE, Color(0xFF384052)),
    BLUETOOTH_PERIPHERALS(PdshIcon.DEVICE_RADIO, Color(0xFF298FEB)),
    COMPUTER(PdshIcon.DESKTOP_COMPUTER, Color(0xFF409473)),
    ANDROID_TV(PdshIcon.DEVICE, Color(0xFFE67D2E)),
    SSH_HOST(PdshIcon.TERMINAL, Color(0xFF70707A)),
    ;

    public companion object {
        public val featuredHardware: List<DiscoverDevice> = listOf(XIAOZHI_LINK, METALIO_EINK, ANDROID_TV)
        public val moreDevices: List<DiscoverDevice> = listOf(BLUETOOTH_PERIPHERALS, COMPUTER, SSH_HOST)
    }

    /** Hardware with one dedicated Bot per physical unit (1 hardware <-> 1 Bot). */
    public val isMultiHardwareCategory: Boolean
        get() = this == XIAOZHI_LINK || this == ANDROID_TV || this == METALIO_EINK

    public val isMetalio: Boolean
        get() = this == METALIO_EINK

    internal data class GuideStep(
        val number: Int,
        val title: String,
        val detail: String,
    )

    internal fun title(languageId: String?): String = when (this) {
        XIAOZHI_LINK -> UiStrings.settingsNativeText(languageId, "小智Link", "XiaoZhi Link")
        METALIO_EINK -> UiStrings.settingsNativeText(languageId, "Metalio 墨水屏", "Metalio E-Ink 4 Plus")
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
        METALIO_EINK -> UiStrings.settingsNativeText(
            languageId,
            "对话写应用无线安装",
            "Write & install e-ink apps wirelessly",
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
        METALIO_EINK -> UiStrings.settingsNativeText(languageId, "局域网自动发现 · Open-Device HTTPS", "LAN Auto-Discovery · Open-Device HTTPS")
        BLUETOOTH_PERIPHERALS -> UiStrings.settingsNativeText(languageId, "蓝牙 BLE", "Bluetooth BLE")
        COMPUTER -> UiStrings.settingsNativeText(languageId, "扫码配对 · PCLink", "QR Pair · PCLink")
        ANDROID_TV -> UiStrings.settingsNativeText(languageId, "局域网无线 ADB", "LAN Wireless ADB")
        SSH_HOST -> UiStrings.settingsNativeText(languageId, "SSH 密钥 / 密码", "SSH Key / Password")
    }

    internal fun primaryActionTitle(languageId: String?): String = when (this) {
        XIAOZHI_LINK -> UiStrings.settingsNativeText(languageId, "蓝牙扫描并连接新设备", "Scan & connect a new device")
        METALIO_EINK -> UiStrings.settingsNativeText(languageId, "连接 Metalio 墨水屏", "Connect Metalio E-Ink")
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
            METALIO_EINK -> listOf(
                GuideStep(
                    1,
                    t("唤醒墨水屏并连上同一 Wi-Fi", "Wake Metalio and join the same Wi-Fi"),
                    t(
                        "墨水屏唤醒、处于开机状态即可，无需打开任何传输页面，也无需扫码；手机会自动发现附近的 Metalio 设备。",
                        "Just wake the Metalio on the same Wi-Fi. No transfer page or QR scan is needed; the phone finds it automatically.",
                    ),
                ),
                GuideStep(
                    2,
                    t("在「附近的设备」点选并在墨水屏点「允许」", "Tap it under Nearby devices, then Allow on the Metalio screen"),
                    t(
                        "点选发现的墨水屏后，墨水屏会弹出配对请求，在设备端点「允许」即可完成 TLS 证书固定并进入「Metalio 墨水屏」对话；不会显示任何验证码。",
                        "Tap the discovered unit, then tap Allow on the device to pin TLS and open its Bot. The app never shows a verification code.",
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
            METALIO_EINK -> listOf(
                t(
                    "每台 Metalio 墨水屏都会绑定一台专属 Bot；重新连接只会更新这台设备，不会重复创建。",
                    "Each Metalio E-Ink unit gets its own Bot; reconnecting updates that unit instead of creating a duplicate.",
                ),
                t(
                    "配对时请在墨水屏本地确认「允许」，App 不会显示任何验证码。",
                    "Confirm Allow on the device itself — the app never shows a verification code.",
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
    /** Live bound Metalio units: online flag and the count of bound MetaBot units. */
    public val metalioOnline: Boolean = false,
    public val metalioBoundCount: Int = 0,
    /** Bound unit counts for the 1 hardware <-> 1 Bot categories. */
    public val xiaozhiBoundCount: Int = 0,
    public val androidTvBoundCount: Int = 0,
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
/** One bound hardware unit: exactly one physical device with exactly one dedicated Bot. */
@Immutable
public data class BoundHardwareInstance(
    public val device: DiscoverDevice,
    public val deviceKey: String,
    public val botId: String,
    public val displayName: String,
    public val hardwareLabel: String = "",
    public val online: Boolean = false,
    public val reconnecting: Boolean = false,
    public val reconnectError: String? = null,
    public val detailSummary: String = "",
)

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
    public const val NEARBY_SECTION: String = "pdsh.connectors.nearby.section"
    public const val NEARBY_RESCAN: String = "pdsh.connectors.nearby.rescan"
    public const val NEARBY_ROW_PREFIX: String = "pdsh.connectors.nearby.row."
    public const val NEARBY_CONNECT_PREFIX: String = "pdsh.connectors.nearby.connect."
    public const val NEARBY_MANUAL_IP: String = "pdsh.connectors.nearby.manualIp"
    public const val BOUND_SECTION: String = "pdsh.connectors.bound.section"
    public const val BOUND_ROW_PREFIX: String = "pdsh.connectors.bound.row."
    public const val BOUND_RECONNECT_PREFIX: String = "pdsh.connectors.bound.reconnect."
    public const val BOUND_OPEN_BOT_PREFIX: String = "pdsh.connectors.bound.openBot."
    public const val BOUND_DELETE_PREFIX: String = "pdsh.connectors.bound.delete."
    public const val BOUND_DELETE_CONFIRM: String = "pdsh.connectors.bound.deleteConfirm"
    public const val DEVICE_GUIDE_SECONDARY: String = "pdsh.connectors.deviceGuide.secondary"
    public const val DEVICE_GUIDE_TOGGLE: String = "pdsh.connectors.deviceGuide.toggle"
    public const val DEVICE_GUIDE_DELETE: String = "pdsh.connectors.deviceGuide.delete"
    public const val NEARBY_BLUETOOTH: String = "pdsh.connectors.nearby.bluetooth"
    public const val BOUND_DISCONNECT_PREFIX: String = "pdsh.connectors.bound.disconnect."
    public const val BOUND_TV_REMOTE_PREFIX: String = "pdsh.connectors.bound.tvRemote."
    public const val METALIO_PAIRING: String = "pdsh.connectors.metalio.pairing"
    public const val METALIO_PAIRING_CANCEL: String = "pdsh.connectors.metalio.pairingCancel"
}

/**
 * Inline Android TV / ADB host actions used by the single-page
 * `DiscoverDevice.ANDROID_TV` view inside [ConnectorsPage]: scan the LAN,
 * connect/cancel one candidate, and save/check/cancel a manual address
 * without leaving 发现 for the standalone `AndroidADBSettingsPage`.
 */
public class AndroidAdbInlineActions(
    public val onScan: () -> Unit,
    public val onConnect: (AndroidAdbCandidate) -> Unit,
    public val onCancelConnection: () -> Unit,
    public val onSave: (AndroidAdbDraft) -> Unit,
    public val onCheck: (AndroidAdbDraft) -> Unit,
    public val onCancel: () -> Unit,
)

/**
 * The 发现 page: top segmented tab switcher (left = 设备, right = 连接器).
 *
 * @param onOpen a connector row was tapped; the host pushes that connector's
 *   setup page directly.
 * @param onOpenPluginsTools 更多 › 插件与工具 (`NativeConfigurationPage`).
 * @param languageId the stored language preference, for the bilingual copy.
 * @param connected Connectors with a saved account; their pill reads 已连接.
 * @param androidAdbActions when present, the `Android TV / ADB` device page
 *   scans/connects inline instead of dropping to the standalone ADB page.
 * @param onOpenTvMotionController the bound TV's motion-remote entry point,
 *   shown as one quick action on the same page.
 */
@Composable
public fun ConnectorsPage(
    onOpen: (DiscoverConnector) -> Unit,
    onOpenPluginsTools: () -> Unit,
    modifier: Modifier = Modifier,
    languageId: String? = null,
    connected: Set<DiscoverConnector> = emptySet(),
    connectorPhases: Map<DiscoverConnector, DiscoverConnectorPhase> = emptyMap(),
    onBack: (() -> Unit)? = null,
    deviceStatus: DiscoverDeviceStatusSummary = DiscoverDeviceStatusSummary(),
    onOpenDevice: (DiscoverDevice) -> Unit = { onOpen(DiscoverConnector.DEVICES) },
    initialTab: DiscoverTab = DiscoverTab.DEVICES,
    /** Live `附近设备` scan results shown on top of the 设备 tab and inside category pages. */
    nearbyCandidates: List<DiscoverNearbyCandidate> = emptyList(),
    nearbyScanning: Boolean = false,
    onNearbyRescan: (() -> Unit)? = null,
    onConnectNearby: ((DiscoverNearbyCandidate) -> Unit)? = null,
    onOpenManualIp: (() -> Unit)? = null,
    /** Already-bound hardware units, one row per physical device (1 hardware <-> 1 Bot). */
    boundUnits: List<BoundHardwareInstance> = emptyList(),
    onOpenBoundBot: ((BoundHardwareInstance) -> Unit)? = null,
    onReconnectBoundUnit: ((BoundHardwareInstance) -> Unit)? = null,
    onDeleteBoundUnit: ((BoundHardwareInstance) -> Unit)? = null,
    /** Category-page secondary action (manual IP / Bluetooth & controls / LAN discovery). */
    onDiscoverSecondary: ((DiscoverDevice) -> Unit)? = null,
    /** Metalio 2-step on-device pairing (no verification code is ever displayed). */
    metalioPairingStatus: String? = null,
    onCancelMetalioPairing: (() -> Unit)? = null,
    androidAdbActions: AndroidAdbInlineActions? = null,
    onOpenTvMotionController: (() -> Unit)? = null,
    /** Metalio 断开: drop the live session, keep the saved host (iOS `disconnect(clearingSavedHost: false)`). */
    onDisconnectBoundUnit: ((BoundHardwareInstance) -> Unit)? = null,
    /**
     * Metalio category page 配对连接: start the on-device 允许 pairing inline
     * (iOS `startLanPairing`). `null` falls back to [onConnectNearby].
     */
    onPairMetalioNearby: ((DiscoverNearbyCandidate) -> Unit)? = null,
    /** 删除设备 on a single-instance page (iOS: Computer unpair). `null` hides the button. */
    onDeleteDevice: ((DiscoverDevice) -> Unit)? = null,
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
            nearbyCandidates = nearbyCandidates,
            nearbyScanning = nearbyScanning,
            onNearbyRescan = onNearbyRescan,
            onConnectNearby = if (selectedDevice.isMetalio && onPairMetalioNearby != null) {
                onPairMetalioNearby
            } else {
                onConnectNearby
            },
            boundUnits = boundUnits.filter { it.device == selectedDevice },
            onDisconnectBoundUnit = onDisconnectBoundUnit,
            onDeleteDevice = onDeleteDevice?.let { delete -> { delete(selectedDevice) } },
            onOpenBoundBot = onOpenBoundBot,
            onReconnectBoundUnit = onReconnectBoundUnit,
            onDeleteBoundUnit = onDeleteBoundUnit,
            onSecondaryAction = onDiscoverSecondary?.let { secondary -> { secondary(selectedDevice) } },
            metalioPairingStatus = metalioPairingStatus,
            onCancelMetalioPairing = onCancelMetalioPairing,
            androidAdbActions = androidAdbActions,
            onOpenTvMotionController = onOpenTvMotionController,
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
                // 设备 hub (iOS DevicesHubPage): 我的设备 → 附近发现 → 添加设备.
                val myDevices = DiscoverDevice.entries.filter { isDeviceSetUp(it, deviceStatus) }
                val toAdd = DiscoverDevice.entries.filterNot { isDeviceSetUp(it, deviceStatus) }
                if (myDevices.isNotEmpty()) {
                    item(key = "my_devices") {
                        Column {
                            SettingsSectionLabel(title = UiStrings.settingsNativeText(languageId, "我的设备", "My devices"))
                            SettingsGroupCard {
                                Column(Modifier.fillMaxWidth().padding(vertical = HomeMetrics.navTop / 2)) {
                                    myDevices.forEach { device ->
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
                }
                item(key = "nearby_devices") {
                    DiscoverNearbyDevicesSection(
                        candidates = nearbyCandidates,
                        scanning = nearbyScanning,
                        languageId = languageId,
                        deviceStatus = deviceStatus,
                        onRescan = { onNearbyRescan?.invoke() },
                        onConnect = { candidate -> onConnectNearby?.invoke(candidate) },
                        // iOS empty-state chips open the matching device page in 发现,
                        // not a scan or a settings route.
                        onOpenBluetooth = { selectedDeviceName = DiscoverDevice.BLUETOOTH_PERIPHERALS.name },
                        onOpenManualIp = { selectedDeviceName = DiscoverDevice.ANDROID_TV.name },
                    )
                }
                if (toAdd.isNotEmpty()) {
                    item(key = "add_devices") {
                        Column {
                            SettingsSectionLabel(title = UiStrings.settingsNativeText(languageId, "添加设备", "Add a device"))
                            SettingsGroupCard {
                                Column(Modifier.fillMaxWidth().padding(vertical = HomeMetrics.navTop / 2)) {
                                    toAdd.forEach { device ->
                                        DiscoverDeviceRow(
                                            device = device,
                                            badge = deviceBadge(device, deviceStatus, languageId),
                                            languageId = languageId,
                                            onClick = { selectedDeviceName = device.name },
                                        )
                                    }
                                }
                            }
                            if (myDevices.isNotEmpty()) {
                                SettingsFootnoteRow(
                                    text = UiStrings.settingsNativeText(
                                        languageId,
                                        "已接入的设备在上方「我的设备」里，点进去可以再添加同类设备。",
                                        "Kinds you already use are under My devices; open one to add another.",
                                    ),
                                )
                            }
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

/** One live-discovered nearby candidate shown in `发现 → 设备` (`附近设备`). */
@Immutable
public data class DiscoverNearbyCandidate(
    public val id: String,
    public val name: String,
    public val category: String,
    public val transport: String,
    public val address: String? = null,
    public val port: Int? = null,
    public val peripheralId: String? = null,
    public val connecting: Boolean = false,
    public val error: String? = null,
    /** Set true by the host scanner when a supported PhoneDSH protocol UUID was verified. */
    public val verifiedProtocol: Boolean = false,
    /** Bound Bot id when this candidate is already connected (renders 去对话). */
    public val connectedBotId: String? = null,
) {
    public val endpoint: String?
        get() {
            val host = address?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (port != null && port > 0) "$host:$port" else host
        }
}

internal data class DeviceStatusBadge(
    val active: Boolean,
    val text: String,
)


/** A kind is "mine" once anything of it is connected, paired, bound or saved (iOS `isSetUp`). */
internal fun isDeviceSetUp(device: DiscoverDevice, status: DiscoverDeviceStatusSummary): Boolean = when (device) {
    DiscoverDevice.XIAOZHI_LINK ->
        status.xiaozhiConnected || status.xiaozhiVoiceArmed || status.xiaozhiBotBound || status.xiaozhiBoundCount > 0
    DiscoverDevice.METALIO_EINK -> status.metalioOnline || status.metalioBoundCount > 0
    DiscoverDevice.ANDROID_TV ->
        status.androidTvBoundCount > 0 || (status.androidAdb.enabled && status.androidAdb.host.isNotBlank())
    DiscoverDevice.BLUETOOTH_PERIPHERALS -> status.connectedBluetooth.isNotEmpty()
    DiscoverDevice.COMPUTER -> status.connectedComputerName != null || status.connectedComputerOnline != null
    DiscoverDevice.SSH_HOST -> status.sshConnections.isNotEmpty()
}

private fun deviceBadge(
    device: DiscoverDevice,
    status: DiscoverDeviceStatusSummary,
    languageId: String?,
): DeviceStatusBadge = when (device) {
    DiscoverDevice.XIAOZHI_LINK -> when {
        status.xiaozhiConnected || status.xiaozhiVoiceArmed ->
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连接", "Connected"))
        status.xiaozhiBoundCount > 1 ->
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "已绑 ${status.xiaozhiBoundCount} 台", "${status.xiaozhiBoundCount} bound"))
        status.xiaozhiBotBound || status.xiaozhiBoundCount == 1 ->
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "已配对 · 离线", "Paired · Offline"))
        else -> DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "去接入", "Set up"))
    }
    DiscoverDevice.METALIO_EINK -> when {
        status.metalioOnline ->
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已连接", "Connected"))
        status.metalioBoundCount > 1 ->
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "已绑 ${status.metalioBoundCount} 台", "${status.metalioBoundCount} bound"))
        status.metalioBoundCount == 1 ->
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "已配对 · 离线", "Paired · Offline"))
        else -> DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "去接入", "Set up"))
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
    DiscoverDevice.ANDROID_TV -> when {
        status.androidTvBoundCount > 1 ->
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已绑 ${status.androidTvBoundCount} 台", "${status.androidTvBoundCount} bound"))
        status.androidAdb.enabled && status.androidAdb.host.isNotBlank() ->
            DeviceStatusBadge(true, UiStrings.settingsNativeText(languageId, "已配置", "Configured"))
        status.androidTvBoundCount == 1 ->
            DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "已配对", "Paired"))
        else -> DeviceStatusBadge(false, UiStrings.settingsNativeText(languageId, "去发现", "Discover"))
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
        BasicText(
            text = device.title(languageId),
            style = type.body.copy(color = tokens.colors.textPrimary, fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = tokens.geometry.bubbleBadgeGap),
        )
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

/** iOS `DiscoverConnectionPhase` for the single-instance kinds (Bluetooth, Computer, SSH). */
internal enum class DiscoverConnectionPhase { CONNECTED, PAIRED_OFFLINE, UNPAIRED }

/** iOS `connectionPhase`: what a single-instance device page shows. Multi-hardware kinds are always [DiscoverConnectionPhase.UNPAIRED]. */
internal fun discoverConnectionPhase(
    device: DiscoverDevice,
    status: DiscoverDeviceStatusSummary,
): DiscoverConnectionPhase = when (device) {
    DiscoverDevice.COMPUTER -> when (resolveComputerPeer(status)?.second) {
        null -> DiscoverConnectionPhase.UNPAIRED
        true -> DiscoverConnectionPhase.CONNECTED
        false -> DiscoverConnectionPhase.PAIRED_OFFLINE
    }
    DiscoverDevice.BLUETOOTH_PERIPHERALS ->
        if (status.connectedBluetooth.isNotEmpty()) DiscoverConnectionPhase.CONNECTED else DiscoverConnectionPhase.UNPAIRED
    DiscoverDevice.SSH_HOST ->
        if (status.sshConnections.isNotEmpty()) DiscoverConnectionPhase.CONNECTED else DiscoverConnectionPhase.UNPAIRED
    else -> DiscoverConnectionPhase.UNPAIRED
}

/** iOS hero button title per phase (`legacyConnectedPrimaryLabel` / 重新连接 / `primaryActionTitle`). */
internal fun discoverPrimaryLabel(
    device: DiscoverDevice,
    phase: DiscoverConnectionPhase,
    languageId: String?,
): String = when (phase) {
    DiscoverConnectionPhase.PAIRED_OFFLINE -> UiStrings.settingsNativeText(languageId, "重新连接", "Reconnect")
    DiscoverConnectionPhase.UNPAIRED -> device.primaryActionTitle(languageId)
    DiscoverConnectionPhase.CONNECTED -> when (device) {
        DiscoverDevice.COMPUTER -> UiStrings.settingsNativeText(languageId, "管理已连接的电脑", "Manage connected computer")
        DiscoverDevice.SSH_HOST -> UiStrings.settingsNativeText(languageId, "管理 SSH 主机", "Manage SSH hosts")
        DiscoverDevice.BLUETOOTH_PERIPHERALS -> UiStrings.settingsNativeText(languageId, "管理已连接设备", "Manage connected devices")
        else -> device.primaryActionTitle(languageId)
    }
}

/**
 * The footer row of a multi-hardware page (iOS `compactMultiHardwareFooterSection`):
 * Metalio 手动输入地址, TV 手动输入 IP / 端口, XiaoZhi 蓝牙与控制设置 once a unit is bound.
 */
internal fun multiHardwareFooterLabel(
    device: DiscoverDevice,
    hasBoundUnits: Boolean,
    languageId: String?,
): String? = when (device) {
    DiscoverDevice.METALIO_EINK -> UiStrings.settingsNativeText(languageId, "手动输入地址", "Enter address manually")
    DiscoverDevice.ANDROID_TV -> UiStrings.settingsNativeText(languageId, "手动输入 IP / 端口", "Enter IP / port manually")
    DiscoverDevice.XIAOZHI_LINK -> if (hasBoundUnits) {
        UiStrings.settingsNativeText(languageId, "蓝牙与控制设置", "Bluetooth & device controls")
    } else {
        null
    }
    else -> null
}

/**
 * Projects bound hardware units into the hub's status summary, so a kind whose
 * Bot is bound counts as 我的设备 exactly as iOS `isSetUp` does.
 */
public fun DiscoverDeviceStatusSummary.withBoundUnits(units: List<BoundHardwareInstance>): DiscoverDeviceStatusSummary {
    fun of(device: DiscoverDevice) = units.filter { it.device == device }
    val xiaozhi = of(DiscoverDevice.XIAOZHI_LINK)
    val metalio = of(DiscoverDevice.METALIO_EINK)
    val tv = of(DiscoverDevice.ANDROID_TV)
    return copy(
        xiaozhiBoundCount = xiaozhi.size,
        xiaozhiBotBound = xiaozhiBotBound || xiaozhi.isNotEmpty(),
        metalioBoundCount = metalio.size,
        metalioOnline = metalioOnline || metalio.any { it.online },
        androidTvBoundCount = tv.size,
    )
}

@Composable
private fun DiscoverDeviceGuideView(
    device: DiscoverDevice,
    deviceStatus: DiscoverDeviceStatusSummary,
    languageId: String?,
    onBack: () -> Unit,
    onPrimaryAction: () -> Unit,
    modifier: Modifier = Modifier,
    nearbyCandidates: List<DiscoverNearbyCandidate> = emptyList(),
    nearbyScanning: Boolean = false,
    onNearbyRescan: (() -> Unit)? = null,
    onConnectNearby: ((DiscoverNearbyCandidate) -> Unit)? = null,
    boundUnits: List<BoundHardwareInstance> = emptyList(),
    onOpenBoundBot: ((BoundHardwareInstance) -> Unit)? = null,
    onReconnectBoundUnit: ((BoundHardwareInstance) -> Unit)? = null,
    onDeleteBoundUnit: ((BoundHardwareInstance) -> Unit)? = null,
    onDisconnectBoundUnit: ((BoundHardwareInstance) -> Unit)? = null,
    onSecondaryAction: (() -> Unit)? = null,
    metalioPairingStatus: String? = null,
    onCancelMetalioPairing: (() -> Unit)? = null,
    androidAdbActions: AndroidAdbInlineActions? = null,
    onOpenTvMotionController: (() -> Unit)? = null,
    onDeleteDevice: (() -> Unit)? = null,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val multiHardware = device.isMultiHardwareCategory
    // The Android TV device page scans and connects inline (`D-22`), like iOS's
    // category scan, instead of sending the user to the standalone ADB page.
    val inlineAdb = device == DiscoverDevice.ANDROID_TV && androidAdbActions != null
    val adbFacts = deviceStatus.androidAdb
    val phase = discoverConnectionPhase(device, deviceStatus)
    val statusRows = if (multiHardware) emptyList() else deviceStatusRows(device, deviceStatus, languageId)
    // iOS: the guide is a collapsed disclosure except on an unpaired single-instance page.
    var guideExpanded by rememberSaveable(device.name) { mutableStateOf(false) }
    var pendingDeleteBotId by rememberSaveable(device.name) { mutableStateOf<String?>(null) }
    var showDeleteDeviceConfirm by rememberSaveable(device.name) { mutableStateOf(false) }
    var showManualAdbDialog by rememberSaveable(device.name) { mutableStateOf(false) }
    var hasAutoScannedAdb by rememberSaveable(device.name) { mutableStateOf(false) }
    LaunchedEffect(inlineAdb, adbFacts.available) {
        // One automatic scan when the TV page opens with nothing discovered yet
        // (iOS scans on appear); 重新扫描 stays available afterwards.
        if (inlineAdb && !hasAutoScannedAdb && adbFacts.available &&
            adbFacts.candidates.isEmpty() && !adbFacts.scanning
        ) {
            hasAutoScannedAdb = true
            androidAdbActions?.onScan?.invoke()
        }
    }
    val pendingDelete = pendingDeleteBotId?.let { id -> boundUnits.firstOrNull { it.botId == id } }
    val footerLabel = multiHardwareFooterLabel(device, boundUnits.isNotEmpty(), languageId)
    val footerAction: (() -> Unit)? = when {
        footerLabel == null -> null
        inlineAdb -> ({ showManualAdbDialog = true })
        else -> onSecondaryAction
    }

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
            if (multiHardware) {
                // iOS `multiHardwareSections`: 已绑定 → 正在配对 → 附近的设备 → footer.
                if (boundUnits.isNotEmpty()) {
                    item(key = "bound") {
                        DiscoverBoundHardwareSection(
                            instances = boundUnits,
                            languageId = languageId,
                            onOpenBot = onOpenBoundBot,
                            onReconnect = onReconnectBoundUnit,
                            onDisconnect = onDisconnectBoundUnit,
                            onOpenTvRemote = onOpenTvMotionController,
                            onRequestDelete = if (onDeleteBoundUnit != null) {
                                { instance -> pendingDeleteBotId = instance.botId }
                            } else {
                                null
                            },
                        )
                    }
                }

                if (device.isMetalio && !metalioPairingStatus.isNullOrBlank()) {
                    item(key = "metalioPairing") {
                        Column {
                            SettingsSectionLabel(title = UiStrings.settingsNativeText(languageId, "正在配对", "Pairing"))
                            SettingsGroupCard {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(ConnectorsPageTags.METALIO_PAIRING)
                                        .padding(horizontal = SettingsMetrics.ROW_CONTENT_INSET_PT.dp, vertical = DiscoverMetrics.rowPaddingV),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.rowGap),
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(DiscoverMetrics.spinnerSize),
                                        strokeWidth = DiscoverMetrics.spinnerStroke,
                                        color = tokens.colors.accent,
                                    )
                                    BasicText(
                                        text = metalioPairingStatus.orEmpty(),
                                        style = type.caption.copy(fontSize = DiscoverMetrics.detailTextSize, color = tokens.colors.textPrimary),
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (onCancelMetalioPairing != null) {
                                        BasicText(
                                            text = UiStrings.settingsNativeText(languageId, "取消", "Cancel"),
                                            style = type.caption.copy(
                                                fontSize = DiscoverMetrics.captionTextSize,
                                                fontWeight = FontWeight.Medium,
                                                color = tokens.colors.accent,
                                            ),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(DiscoverMetrics.chipRadius))
                                                .clickable(role = Role.Button, onClick = onCancelMetalioPairing)
                                                .testTag(ConnectorsPageTags.METALIO_PAIRING_CANCEL)
                                                .padding(horizontal = DiscoverMetrics.chipPaddingH, vertical = DiscoverMetrics.chipPaddingV),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (inlineAdb) {
                    // The TV's own LAN scan is the page's one nearby list (no second
                    // generic list for the same TVs).
                    item(key = "inline_android_adb") {
                        DiscoverInlineAndroidAdbSection(
                            facts = adbFacts,
                            languageId = languageId,
                            onScan = {
                                hasAutoScannedAdb = true
                                androidAdbActions?.onScan?.invoke()
                            },
                            onConnect = { candidate -> androidAdbActions?.onConnect?.invoke(candidate) },
                            onCancelConnection = { androidAdbActions?.onCancelConnection?.invoke() },
                        )
                    }
                } else {
                    item(key = "nearby") {
                        DiscoverNearbyDevicesSection(
                            candidates = nearbyCandidates.filter { matchesDeviceCategory(it.category, device) },
                            scanning = nearbyScanning,
                            languageId = languageId,
                            deviceStatus = deviceStatus,
                            title = UiStrings.settingsNativeText(languageId, "附近的设备", "Nearby devices"),
                            onRescan = { onNearbyRescan?.invoke() },
                            onConnect = { candidate -> onConnectNearby?.invoke(candidate) },
                            onOpenBluetooth = {},
                            onOpenManualIp = {},
                            showShortcuts = false,
                            connectLabel = if (device.isMetalio) {
                                UiStrings.settingsNativeText(languageId, "配对连接", "Pair")
                            } else {
                                null
                            },
                        )
                    }
                }

                item(key = "footer") {
                    SettingsGroupCard {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            if (footerLabel != null && footerAction != null) {
                                InfoRow(
                                    title = footerLabel,
                                    value = null,
                                    onClick = footerAction,
                                    modifier = Modifier.testTag(ConnectorsPageTags.DEVICE_GUIDE_SECONDARY),
                                )
                                SettingsHairline(modifier = Modifier.padding(horizontal = SettingsMetrics.ROW_CONTENT_INSET_PT.dp))
                            }
                            DiscoverGuideDisclosure(
                                device = device,
                                expanded = guideExpanded,
                                languageId = languageId,
                                onToggle = { guideExpanded = !guideExpanded },
                            )
                        }
                    }
                }
            } else {
                item(key = "hero") {
                    SettingsGroupCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = HomeMetrics.contentInset, vertical = HomeMetrics.contentInset),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(tokens.spacing.cardInset),
                        ) {
                            val badge = guideLiveSummary(device, deviceStatus, languageId)
                            DiscoverDeviceIcon(device = device, size = HomeMetrics.homePrimaryButtonHeight)
                            BasicText(
                                text = device.title(languageId),
                                style = type.headline.copy(
                                    fontWeight = FontWeight.Bold,
                                    color = tokens.colors.textPrimary,
                                ),
                            )
                            if (phase == DiscoverConnectionPhase.UNPAIRED) {
                                BasicText(
                                    text = device.subtitle(languageId),
                                    style = type.listItem.copy(
                                        color = tokens.colors.textPlaceholder,
                                        textAlign = TextAlign.Center,
                                    ),
                                )
                            } else {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(tokens.geometry.bubbleBadgeGap),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(ConnectorsMetrics.statusDotSize)
                                            .clip(CircleShape)
                                            .background(if (badge.active) tokens.colors.success else tokens.colors.warning),
                                    )
                                    BasicText(
                                        text = badge.text,
                                        style = type.listItem.copy(color = tokens.colors.textSecondary),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            HomePrimaryAction(
                                label = discoverPrimaryLabel(device, phase, languageId),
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
                                title = if (phase == DiscoverConnectionPhase.PAIRED_OFFLINE) {
                                    UiStrings.settingsNativeText(languageId, "已保存的连接记录", "Saved connection")
                                } else {
                                    UiStrings.settingsNativeText(languageId, "实时连接信息", "Live connection")
                                },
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

                if (phase == DiscoverConnectionPhase.UNPAIRED) {
                    item(key = "steps") {
                        Column {
                            SettingsSectionLabel(
                                title = UiStrings.settingsNativeText(languageId, "如何接入与连接", "How to onboard & connect"),
                            )
                            SettingsGroupCard {
                                DiscoverGuideStepsList(device = device, languageId = languageId)
                            }
                        }
                    }
                    item(key = "tips") {
                        Column {
                            SettingsSectionLabel(
                                title = UiStrings.settingsNativeText(languageId, "连接提示", "Connection tips"),
                            )
                            SettingsGroupCard {
                                DiscoverGuideTipsList(device = device, languageId = languageId)
                            }
                        }
                    }
                } else {
                    item(key = "guide") {
                        SettingsGroupCard {
                            DiscoverGuideDisclosure(
                                device = device,
                                expanded = guideExpanded,
                                languageId = languageId,
                                onToggle = { guideExpanded = !guideExpanded },
                            )
                        }
                    }
                }

                if (onDeleteDevice != null && device == DiscoverDevice.COMPUTER && phase != DiscoverConnectionPhase.UNPAIRED) {
                    item(key = "deleteDevice") {
                        SettingsGroupCard {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(role = Role.Button) { showDeleteDeviceConfirm = true }
                                    .testTag(ConnectorsPageTags.DEVICE_GUIDE_DELETE)
                                    .padding(vertical = DiscoverMetrics.rowPaddingV),
                                contentAlignment = Alignment.Center,
                            ) {
                                BasicText(
                                    text = UiStrings.settingsNativeText(languageId, "删除设备", "Delete device"),
                                    style = type.body.copy(
                                        fontSize = DiscoverMetrics.bodyTextSize,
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

    if (showManualAdbDialog && inlineAdb) {
        ManualAndroidAdbDialog(
            facts = adbFacts,
            languageId = languageId,
            onDismiss = { showManualAdbDialog = false },
            onSave = { draft ->
                showManualAdbDialog = false
                androidAdbActions?.onSave?.invoke(draft)
            },
            onCheck = { draft -> androidAdbActions?.onCheck?.invoke(draft) },
            onCancel = { androidAdbActions?.onCancel?.invoke() },
        )
    }

    if (pendingDelete != null && onDeleteBoundUnit != null) {
        val target = pendingDelete
        DiscoverDeleteConfirm(
            title = UiStrings.settingsNativeText(languageId, "删除 ${target.displayName}？", "Delete ${target.displayName}?"),
            message = UiStrings.settingsNativeText(
                languageId,
                "将仅断开并移除这台硬件及其专属「${target.displayName}」Bot，不影响其他已绑定设备。",
                "This disconnects and removes only this device and its dedicated ${target.displayName} Bot, leaving other devices intact.",
            ),
            languageId = languageId,
            onDismiss = { pendingDeleteBotId = null },
            onConfirm = {
                pendingDeleteBotId = null
                onDeleteBoundUnit.invoke(target)
            },
        )
    }

    if (showDeleteDeviceConfirm && onDeleteDevice != null) {
        DiscoverDeleteConfirm(
            title = UiStrings.settingsNativeText(languageId, "删除 ${device.title(languageId)}？", "Delete ${device.title(languageId)}?"),
            message = UiStrings.settingsNativeText(
                languageId,
                "将断开连接并清除本机保存的设备配置。",
                "This disconnects the device and clears saved configuration on this phone.",
            ),
            languageId = languageId,
            onDismiss = { showDeleteDeviceConfirm = false },
            onConfirm = {
                showDeleteDeviceConfirm = false
                onDeleteDevice()
            },
        )
    }
}

@Composable
private fun DiscoverDeleteConfirm(
    title: String,
    message: String,
    languageId: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    com.phonedsh.ui.theme.PdshAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            BasicText(
                text = title,
                style = type.body.copy(fontSize = DiscoverMetrics.cardTitleTextSize, fontWeight = FontWeight.SemiBold),
            )
        },
        text = {
            BasicText(text = message, style = type.caption.copy(fontSize = DiscoverMetrics.detailTextSize))
        },
        confirmButton = {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(DiscoverMetrics.buttonRadius))
                    .background(tokens.colors.danger)
                    .clickable(role = Role.Button, onClick = onConfirm)
                    .testTag(ConnectorsPageTags.BOUND_DELETE_CONFIRM)
                    .padding(horizontal = DiscoverMetrics.buttonPaddingH, vertical = DiscoverMetrics.buttonPaddingV),
            ) {
                BasicText(
                    text = UiStrings.settingsNativeText(languageId, "删除", "Delete"),
                    style = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, fontWeight = FontWeight.SemiBold, color = Color.White),
                )
            }
        },
        dismissButton = {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(DiscoverMetrics.buttonRadius))
                    .clickable(role = Role.Button, onClick = onDismiss)
                    .padding(horizontal = DiscoverMetrics.buttonPaddingH, vertical = DiscoverMetrics.buttonPaddingV),
            ) {
                BasicText(
                    text = UiStrings.settingsNativeText(languageId, "取消", "Cancel"),
                    style = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, color = tokens.colors.textSecondary),
                )
            }
        },
    )
}

/** iOS `DisclosureGroup("查看接入指引")`: the numbered steps, collapsed until tapped. */
@Composable
private fun DiscoverGuideDisclosure(
    device: DiscoverDevice,
    expanded: Boolean,
    languageId: String?,
    onToggle: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onToggle)
                .testTag(ConnectorsPageTags.DEVICE_GUIDE_TOGGLE)
                .padding(horizontal = SettingsMetrics.ROW_CONTENT_INSET_PT.dp, vertical = DiscoverMetrics.rowPaddingV),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = UiStrings.settingsNativeText(languageId, "查看接入指引", "View setup guide"),
                style = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, color = tokens.colors.textSecondary),
                modifier = Modifier.weight(1f),
            )
            SettingsChevron(tint = tokens.colors.iconMuted)
        }
        if (expanded) {
            DiscoverGuideStepsList(device = device, languageId = languageId)
        }
    }
}

private fun matchesDeviceCategory(category: String, device: DiscoverDevice): Boolean {
    val cat = category.trim().lowercase()
    return when (device) {
        DiscoverDevice.ANDROID_TV -> cat == "tv"
        DiscoverDevice.XIAOZHI_LINK -> cat == "board"
        DiscoverDevice.METALIO_EINK -> cat == "metalio"
        else -> false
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
    DiscoverDevice.METALIO_EINK -> if (status.metalioOnline) {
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
    DiscoverDevice.METALIO_EINK -> buildList {
        if (status.metalioBoundCount > 0) {
            add(
                Triple(
                    UiStrings.settingsNativeText(languageId, "已绑定墨水屏", "Bound Metalio units"),
                    status.metalioBoundCount.toString(),
                    status.metalioOnline,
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

// MARK: - 附近设备 (live scan) & 已绑定（1 hardware <-> 1 Bot）

/**
 * Defensive UI-side gate ensuring `发现 → 设备` (`附近设备`) displays ONLY hardware
 * with a recognized supported PhoneDSH protocol (Android TV/ADB, XiaoZhi
 * Link/TonoLink, Metalio, verified LAN MCP, or verified PhoneDSH Link BLE).
 */
internal fun isSupportedDiscoverNearbyCandidate(candidate: DiscoverNearbyCandidate): Boolean {
    val cat = candidate.category.trim().lowercase()
    val transport = candidate.transport.trim().lowercase()
    return when (cat) {
        "tv" -> transport == "adb" && !candidate.address.isNullOrBlank()
        "board", "metalio" -> true
        "lan" -> (transport == "lan_mcp" || transport == "open_device") && !candidate.address.isNullOrBlank()
        "ble" -> candidate.verifiedProtocol || isSupportedBleDiscoverName(candidate.name)
        else -> false
    }
}

private fun isSupportedBleDiscoverName(name: String): Boolean {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return false
    val lower = trimmed.lowercase()
    return lower.startsWith("pdsh") ||
        lower.startsWith("phonedsh") ||
        lower.startsWith("phoneagent") ||
        lower.startsWith("tonolink") ||
        lower.startsWith("xiaozhi") ||
        trimmed.contains("小智") ||
        lower.contains("metalio")
}

private fun discoverDeviceForCategory(category: String): DiscoverDevice = when (category.lowercase()) {
    "tv" -> DiscoverDevice.ANDROID_TV
    "board" -> DiscoverDevice.XIAOZHI_LINK
    "metalio" -> DiscoverDevice.METALIO_EINK
    "lan" -> DiscoverDevice.COMPUTER
    else -> DiscoverDevice.BLUETOOTH_PERIPHERALS
}

private val BOUND_UUID_REGEX = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$|^[0-9a-fA-F]{32}$",
)

/** Strips raw UUID device IDs so `已绑定的设备` rows never show opaque UUID strings. */
internal fun sanitizeBoundHardwareDetail(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || BOUND_UUID_REGEX.matches(trimmed)) return ""
    return trimmed
}

@Composable
private fun DiscoverNearbyDevicesSection(
    candidates: List<DiscoverNearbyCandidate>,
    scanning: Boolean,
    languageId: String?,
    deviceStatus: DiscoverDeviceStatusSummary,
    onRescan: () -> Unit,
    onConnect: (DiscoverNearbyCandidate) -> Unit,
    onOpenBluetooth: () -> Unit,
    onOpenManualIp: () -> Unit,
    title: String? = null,
    showShortcuts: Boolean = true,
    /** Idle pill label; iOS says 连接 everywhere except the Metalio page's 配对连接. */
    connectLabel: String? = null,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val inset = com.phonedsh.ui.SettingsMetrics.ROW_CONTENT_INSET_PT.dp
    val supportedCandidates = remember(candidates) {
        candidates.filter(::isSupportedDiscoverNearbyCandidate)
    }
    Column(modifier = Modifier.testTag(ConnectorsPageTags.NEARBY_SECTION)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = tokens.spacing.cardInset, vertical = DiscoverMetrics.sectionHeaderPaddingV),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (title == null) {
                SettingsSectionLabel(
                    title = UiStrings.settingsNativeText(languageId, "附近设备", "Nearby devices"),
                    modifier = Modifier.weight(1f),
                )
            } else {
                BasicText(
                    text = title,
                    style = type.caption.copy(
                        fontSize = DiscoverMetrics.captionTextSize,
                        fontWeight = FontWeight.Medium,
                        color = tokens.colors.textSecondary,
                    ),
                    modifier = Modifier.weight(1f),
                )
            }
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(enabled = !scanning, role = Role.Button, onClick = onRescan)
                    .testTag(ConnectorsPageTags.NEARBY_RESCAN)
                    .padding(horizontal = DiscoverMetrics.chipPaddingH, vertical = DiscoverMetrics.chipPaddingV),
                contentAlignment = Alignment.Center,
            ) {
                if (scanning) {
                    BasicText(
                        text = UiStrings.settingsNativeText(languageId, "扫描中", "Scanning"),
                        style = type.caption.copy(fontSize = DiscoverMetrics.captionTextSize, color = tokens.colors.textPlaceholder),
                    )
                } else {
                    BasicText(
                        text = UiStrings.settingsNativeText(languageId, "重新扫描", "Rescan"),
                        style = type.caption.copy(fontSize = DiscoverMetrics.captionTextSize, fontWeight = FontWeight.Medium, color = tokens.colors.accent),
                    )
                }
            }
        }
        SettingsGroupCard {
            if (supportedCandidates.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = inset, vertical = DiscoverMetrics.rowPaddingV),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.itemGap),
                ) {
                    if (scanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(DiscoverMetrics.spinnerSize),
                            strokeWidth = DiscoverMetrics.spinnerStroke,
                            color = tokens.colors.accent,
                        )
                    }
                    BasicText(
                        text = if (scanning) {
                            UiStrings.settingsNativeText(languageId, "正在扫描附近设备…", "Scanning nearby devices…")
                        } else {
                            UiStrings.settingsNativeText(languageId, "暂未发现附近设备", "No nearby devices found")
                        },
                        style = type.caption.copy(
                            fontSize = DiscoverMetrics.captionTextSize,
                            color = tokens.colors.textSecondary,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (showShortcuts) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(tokens.colors.userBubble)
                            .clickable(role = Role.Button, onClick = onOpenBluetooth)
                            .testTag(ConnectorsPageTags.NEARBY_BLUETOOTH)
                            .padding(horizontal = DiscoverMetrics.pillPaddingH, vertical = DiscoverMetrics.pillPaddingV),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = UiStrings.settingsNativeText(languageId, "蓝牙", "Bluetooth"),
                            style = type.caption.copy(
                                fontSize = DiscoverMetrics.smallTextSize,
                                fontWeight = FontWeight.Medium,
                                color = tokens.colors.textPrimary,
                            ),
                            maxLines = 1,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(tokens.colors.userBubble)
                            .clickable(role = Role.Button, onClick = onOpenManualIp)
                            .testTag(ConnectorsPageTags.NEARBY_MANUAL_IP)
                            .padding(horizontal = DiscoverMetrics.pillPaddingH, vertical = DiscoverMetrics.pillPaddingV),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = UiStrings.settingsNativeText(languageId, "手动 IP", "Manual IP"),
                            style = type.caption.copy(
                                fontSize = DiscoverMetrics.smallTextSize,
                                fontWeight = FontWeight.Medium,
                                color = tokens.colors.textPrimary,
                            ),
                            maxLines = 1,
                        )
                    }
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth().padding(vertical = DiscoverMetrics.listPaddingV)) {
                    supportedCandidates.forEachIndexed { index, candidate ->
                        if (index > 0) SettingsHairline(modifier = Modifier.padding(horizontal = inset))
                        val endpoint = candidate.endpoint?.takeIf { ep ->
                            !candidate.name.contains(ep, ignoreCase = true) &&
                                !(candidate.address != null && candidate.name.contains(candidate.address, ignoreCase = true))
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(ConnectorsPageTags.NEARBY_ROW_PREFIX + candidate.id)
                                .padding(horizontal = inset, vertical = DiscoverMetrics.candidateRowPaddingV),
                            verticalArrangement = Arrangement.spacedBy(DiscoverMetrics.candidateRowSpacing),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.rowGap),
                            ) {
                                DiscoverDeviceIcon(
                                    device = discoverDeviceForCategory(candidate.category),
                                    size = DiscoverMetrics.candidateIconSize,
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(DiscoverMetrics.titleSubtitleGap),
                                ) {
                                    BasicText(
                                        text = candidate.name,
                                        style = type.body.copy(
                                            color = tokens.colors.textPrimary,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (endpoint != null) {
                                        BasicText(
                                            text = endpoint,
                                            style = type.caption.copy(
                                                fontSize = DiscoverMetrics.metaTextSize,
                                                color = tokens.colors.textPlaceholder,
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                val alreadyConnected = candidate.connectedBotId != null
                                Box(
                                    modifier = Modifier
                                        .height(DiscoverMetrics.connectButtonHeight)
                                        .clip(CircleShape)
                                        .background(
                                            if (candidate.connecting || alreadyConnected) tokens.colors.userBubble
                                            else tokens.colors.primaryButton,
                                        )
                                        // A connected candidate's 去对话 goes to its Bot (host routes on connectedBotId).
                                        .clickable(enabled = !candidate.connecting, role = Role.Button) {
                                            onConnect(candidate)
                                        }
                                        .testTag(ConnectorsPageTags.NEARBY_CONNECT_PREFIX + candidate.id)
                                        .padding(horizontal = DiscoverMetrics.buttonPaddingH),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val pillStyle = type.caption.copy(
                                        fontSize = DiscoverMetrics.captionTextSize,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (candidate.connecting) tokens.colors.textPlaceholder else tokens.colors.primaryButtonInk,
                                    )
                                    val label = when {
                                        candidate.connecting -> UiStrings.settingsNativeText(languageId, "连接中…", "Connecting…")
                                        alreadyConnected -> UiStrings.settingsNativeText(languageId, "去对话", "Chat")
                                        else -> connectLabel ?: UiStrings.settingsNativeText(languageId, "连接", "Connect")
                                    }
                                    BasicText(
                                        text = label,
                                        style = if (alreadyConnected) pillStyle.copy(color = tokens.colors.textPrimary) else pillStyle,
                                        maxLines = 1,
                                    )
                                }
                            }
                            if (!candidate.error.isNullOrBlank()) {
                                BasicText(
                                    text = candidate.error,
                                    style = type.caption.copy(fontSize = DiscoverMetrics.metaTextSize, color = tokens.colors.danger),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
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
private fun DiscoverBoundHardwareSection(
    instances: List<BoundHardwareInstance>,
    languageId: String?,
    onOpenBot: ((BoundHardwareInstance) -> Unit)?,
    onReconnect: ((BoundHardwareInstance) -> Unit)?,
    onRequestDelete: ((BoundHardwareInstance) -> Unit)?,
    onDisconnect: ((BoundHardwareInstance) -> Unit)? = null,
    onOpenTvRemote: (() -> Unit)? = null,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val inset = com.phonedsh.ui.SettingsMetrics.ROW_CONTENT_INSET_PT.dp

    Column(modifier = Modifier.testTag(ConnectorsPageTags.BOUND_SECTION)) {
        BasicText(
            text = UiStrings.settingsNativeText(
                languageId,
                "已绑定（${instances.size}）",
                "Bound (${instances.size})",
            ),
            style = type.caption.copy(
                fontSize = DiscoverMetrics.captionTextSize,
                fontWeight = FontWeight.Medium,
                color = tokens.colors.textPlaceholder,
            ),
            modifier = Modifier.padding(
                horizontal = tokens.spacing.cardInset,
                vertical = DiscoverMetrics.sectionHeaderPaddingV,
            ),
        )
        SettingsGroupCard {
            Column(modifier = Modifier.fillMaxWidth()) {
                instances.forEachIndexed { index, instance ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(ConnectorsPageTags.BOUND_ROW_PREFIX + instance.botId)
                            .padding(horizontal = inset, vertical = DiscoverMetrics.compactRowPaddingV),
                        verticalArrangement = Arrangement.spacedBy(DiscoverMetrics.boundRowSpacing),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.itemGap),
                        ) {
                            DiscoverDeviceIcon(device = instance.device, size = DiscoverMetrics.boundIconSize)
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(DiscoverMetrics.titleSubtitleGap),
                            ) {
                                BasicText(
                                    text = instance.displayName,
                                    style = type.body.copy(
                                        fontSize = DiscoverMetrics.bodyTextSize,
                                        fontWeight = FontWeight.SemiBold,
                                        color = tokens.colors.textPrimary,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.statusDotGap),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(DiscoverMetrics.boundStatusDotSize)
                                            .clip(CircleShape)
                                            .background(if (instance.online) tokens.colors.success else tokens.colors.warning),
                                    )
                                    val statusLabel = when {
                                        instance.online -> UiStrings.settingsNativeText(languageId, "已连接", "Connected")
                                        instance.reconnecting -> UiStrings.settingsNativeText(languageId, "正在重新连接…", "Reconnecting…")
                                        else -> UiStrings.settingsNativeText(languageId, "已离线", "Offline")
                                    }
                                    val cleanDetail = sanitizeBoundHardwareDetail(instance.detailSummary)
                                        .ifBlank { sanitizeBoundHardwareDetail(instance.hardwareLabel) }
                                        .takeUnless { it.equals(instance.displayName, ignoreCase = true) }
                                        .orEmpty()
                                    val subtitle = listOf(statusLabel, cleanDetail)
                                        .filter { it.isNotBlank() }
                                        .joinToString(" · ")
                                    BasicText(
                                        text = subtitle,
                                        style = type.caption.copy(
                                            fontSize = DiscoverMetrics.smallTextSize,
                                            color = tokens.colors.textSecondary,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        // iOS `boundUnitRow` actions: 打开对话 · 断开 (Metalio online) ·
                        // 重新连接 (offline) · TV remote · delete.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.buttonGap),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (onOpenBot != null) {
                                BoundActionButton(
                                    label = UiStrings.settingsNativeText(languageId, "打开对话", "Open chat"),
                                    background = tokens.colors.userBubble,
                                    ink = tokens.colors.textPrimary,
                                    onClick = { onOpenBot(instance) },
                                    tag = ConnectorsPageTags.BOUND_OPEN_BOT_PREFIX + instance.botId,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (instance.device == DiscoverDevice.METALIO_EINK && instance.online && onDisconnect != null) {
                                BoundActionButton(
                                    label = UiStrings.settingsNativeText(languageId, "断开", "Disconnect"),
                                    background = tokens.colors.warning.copy(alpha = 0.12f),
                                    ink = tokens.colors.warning,
                                    onClick = { onDisconnect(instance) },
                                    tag = ConnectorsPageTags.BOUND_DISCONNECT_PREFIX + instance.botId,
                                )
                            }
                            if (!instance.online && onReconnect != null) {
                                BoundActionButton(
                                    label = if (instance.reconnecting) {
                                        UiStrings.settingsNativeText(languageId, "正在重新连接…", "Reconnecting…")
                                    } else {
                                        UiStrings.settingsNativeText(languageId, "重新连接", "Reconnect")
                                    },
                                    background = tokens.colors.primaryButton,
                                    ink = tokens.colors.primaryButtonInk,
                                    enabled = !instance.reconnecting,
                                    onClick = { onReconnect(instance) },
                                    tag = ConnectorsPageTags.BOUND_RECONNECT_PREFIX + instance.botId,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (instance.device == DiscoverDevice.ANDROID_TV && onOpenTvRemote != null) {
                                BoundIconButton(
                                    icon = PdshIcon.DEVICE,
                                    contentDescription = UiStrings.settingsNativeText(languageId, "电视遥控", "TV Remote"),
                                    background = tokens.colors.userBubble,
                                    tint = tokens.colors.textPrimary,
                                    onClick = onOpenTvRemote,
                                    tag = ConnectorsPageTags.BOUND_TV_REMOTE_PREFIX + instance.botId,
                                )
                            }
                            if (onRequestDelete != null) {
                                BoundIconButton(
                                    icon = PdshIcon.TRASH,
                                    contentDescription = UiStrings.settingsNativeText(languageId, "删除设备", "Delete device"),
                                    background = tokens.colors.danger.copy(alpha = 0.10f),
                                    tint = tokens.colors.danger,
                                    onClick = { onRequestDelete(instance) },
                                    tag = ConnectorsPageTags.BOUND_DELETE_PREFIX + instance.botId,
                                )
                            }
                        }

                        val err = instance.reconnectError?.takeIf { it.isNotBlank() }
                        if (err != null) {
                            BasicText(
                                text = err,
                                style = type.caption.copy(
                                    fontSize = DiscoverMetrics.smallTextSize,
                                    lineHeight = DiscoverMetrics.smallLineHeight,
                                    color = tokens.colors.danger,
                                ),
                            )
                        }
                    }
                    if (index < instances.lastIndex) {
                        SettingsHairline(modifier = Modifier.padding(horizontal = inset))
                    }
                }
            }
        }
    }
}

/**
 * Inline Android TV / ADB scan + connect rows for the `Android TV / ADB` device
 * page (`D-22`). Mirrors `AndroidADBSettingsPage`'s candidate row without
 * leaving 发现; the standalone page stays reachable from the primary action.
 */
@Composable
private fun DiscoverInlineAndroidAdbSection(
    facts: AndroidAdbFacts,
    languageId: String?,
    onScan: () -> Unit,
    onConnect: (AndroidAdbCandidate) -> Unit,
    onCancelConnection: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val inset = com.phonedsh.ui.SettingsMetrics.ROW_CONTENT_INSET_PT.dp
    val anyConnecting = facts.connectionPhases.values.any { it.inProgress }
    val primary = facts.candidates.filter { it.controllable || it.kind == AndroidAdbCandidateKind.ANDROID_TV }
    val canScan = facts.available && !facts.scanning && !facts.busy && !anyConnecting
    Column(modifier = Modifier.testTag(ConnectorsPageTags.NEARBY_SECTION)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = tokens.spacing.cardInset, vertical = DiscoverMetrics.sectionHeaderPaddingV),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingsSectionLabel(
                title = UiStrings.settingsNativeText(languageId, "附近的设备", "Nearby devices"),
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(enabled = canScan, role = Role.Button, onClick = onScan)
                    .testTag(ConnectorsPageTags.NEARBY_RESCAN)
                    .padding(horizontal = DiscoverMetrics.chipPaddingH, vertical = DiscoverMetrics.chipPaddingV),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = if (facts.scanning) {
                        UiStrings.settingsNativeText(languageId, "扫描中", "Scanning")
                    } else {
                        UiStrings.settingsNativeText(languageId, "重新扫描", "Rescan")
                    },
                    style = type.caption.copy(
                        fontSize = DiscoverMetrics.captionTextSize,
                        fontWeight = FontWeight.Medium,
                        color = if (canScan) tokens.colors.accent else tokens.colors.textPlaceholder,
                    ),
                )
            }
        }
        SettingsGroupCard {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (primary.isEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = inset, vertical = DiscoverMetrics.rowPaddingV),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.itemGap),
                    ) {
                        if (facts.scanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(DiscoverMetrics.spinnerSize),
                                strokeWidth = DiscoverMetrics.spinnerStroke,
                                color = tokens.colors.accent,
                            )
                        }
                        BasicText(
                            text = if (facts.scanning) {
                                UiStrings.settingsNativeText(
                                    languageId,
                                    "正在搜索同一局域网设备…",
                                    "Searching devices on LAN…",
                                )
                            } else {
                                UiStrings.settingsNativeText(languageId, "未发现附近设备", "No nearby devices found")
                            },
                            style = type.caption.copy(fontSize = DiscoverMetrics.captionTextSize, color = tokens.colors.textSecondary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                primary.forEachIndexed { index, candidate ->
                    if (index > 0) SettingsHairline(modifier = Modifier.padding(horizontal = inset))
                    InlineAdbCandidateRow(
                        candidate = candidate,
                        phase = facts.connectionPhases[candidate.id],
                        canConnect = facts.available && !facts.busy && !anyConnecting,
                        onConnect = { onConnect(candidate) },
                        onCancelConnection = onCancelConnection,
                    )
                }
            }
        }
    }
}

@Composable
private fun InlineAdbCandidateRow(
    candidate: AndroidAdbCandidate,
    phase: AndroidAdbConnectPhase?,
    canConnect: Boolean,
    onConnect: () -> Unit,
    onCancelConnection: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val inset = com.phonedsh.ui.SettingsMetrics.ROW_CONTENT_INSET_PT.dp
    val endpoint = "${candidate.host}:${candidate.port}"
    val showEndpoint = !candidate.displayName.contains(candidate.host, ignoreCase = true)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = inset, vertical = DiscoverMetrics.compactRowPaddingV),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.rowGap),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(DiscoverMetrics.textLineGap)) {
            BasicText(
                text = candidate.displayName,
                style = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, fontWeight = FontWeight.Medium, color = tokens.colors.textPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (showEndpoint) {
                BasicText(
                    text = endpoint,
                    style = type.caption.copy(fontSize = DiscoverMetrics.metaTextSize, color = tokens.colors.textSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (phase != null) {
                val (phaseText, phaseColor) = when (phase) {
                    AndroidAdbConnectPhase.Probing ->
                        com.phonedsh.ui.i18n.pdshText("正在连接…", "Connecting…") to
                            tokens.colors.textSecondary
                    is AndroidAdbConnectPhase.AwaitingAuthorization ->
                        com.phonedsh.ui.i18n.pdshText(
                            "请在电视上允许调试（已等待 ${phase.elapsedSeconds} 秒）",
                            "Allow debugging on TV (${phase.elapsedSeconds}s)",
                        ) to tokens.colors.accent
                    is AndroidAdbConnectPhase.Connected ->
                        com.phonedsh.ui.i18n.pdshText(
                            "已连接：${phase.model}",
                            "Connected: ${phase.model}",
                        ) to tokens.colors.success
                    is AndroidAdbConnectPhase.Failed ->
                        phase.message to tokens.colors.danger
                }
                BasicText(
                    text = phaseText,
                    style = type.caption.copy(fontSize = DiscoverMetrics.metaTextSize, lineHeight = DiscoverMetrics.smallLineHeight, color = phaseColor),
                )
            }
        }
        if (candidate.controllable) {
            if (phase?.inProgress == true) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(tokens.colors.danger.copy(alpha = 0.12f))
                        .clickable(role = Role.Button, onClick = onCancelConnection)
                        .padding(horizontal = DiscoverMetrics.buttonPaddingH, vertical = DiscoverMetrics.smallButtonPaddingV),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = com.phonedsh.ui.i18n.pdshText("取消", "Cancel"),
                        style = type.caption.copy(
                            fontSize = DiscoverMetrics.captionTextSize,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.danger,
                        ),
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(tokens.colors.accent.copy(alpha = if (canConnect) 0.14f else 0.06f))
                        .clickable(enabled = canConnect, role = Role.Button, onClick = onConnect)
                        .alpha(if (canConnect) 1f else 0.45f)
                        .padding(horizontal = DiscoverMetrics.buttonPaddingH, vertical = DiscoverMetrics.smallButtonPaddingV),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = com.phonedsh.ui.i18n.pdshText("连接", "Connect"),
                        style = type.caption.copy(
                            fontSize = DiscoverMetrics.captionTextSize,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.accent,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualAndroidAdbDialog(
    facts: AndroidAdbFacts,
    languageId: String?,
    onDismiss: () -> Unit,
    onSave: (AndroidAdbDraft) -> Unit,
    onCheck: (AndroidAdbDraft) -> Unit,
    onCancel: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    var enabled by remember(facts.revision) { mutableStateOf(facts.enabled) }
    var host by remember(facts.revision) { mutableStateOf(facts.host) }
    var port by remember(facts.revision) { mutableStateOf(facts.port.toString()) }
    val draft = AndroidAdbDraft(enabled = enabled, host = host, port = port)
    val anyConnecting = facts.connectionPhases.values.any { it.inProgress }
    val canMutate = facts.available && !facts.busy && !anyConnecting
    val canCheck = canMutate && enabled && host.trim().isNotEmpty()
    val fieldBg = if (LocalUiDarkTheme.current) Color(0x1FFFFFFF) else Color(0x0D000000)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = DiscoverMetrics.sheetRadius, topEnd = DiscoverMetrics.sheetRadius))
                    .background(tokens.colors.surface)
                    .clickable(enabled = false) {}
                    .padding(horizontal = DiscoverMetrics.dialogPaddingH, vertical = DiscoverMetrics.dialogPaddingV),
                verticalArrangement = Arrangement.spacedBy(DiscoverMetrics.dialogSpacing),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = UiStrings.settingsNativeText(languageId, "手动添加 Android ADB", "Manual Android ADB"),
                        style = type.body.copy(
                            fontSize = DiscoverMetrics.dialogTitleTextSize,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.textPrimary,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    BasicText(
                        text = UiStrings.settingsNativeText(languageId, "关闭", "Close"),
                        style = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, color = tokens.colors.textSecondary),
                        modifier = Modifier
                            .clickable(role = Role.Button, onClick = onDismiss)
                            .padding(horizontal = DiscoverMetrics.closeButtonPaddingH, vertical = DiscoverMetrics.closeButtonPaddingV),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = UiStrings.settingsNativeText(
                            languageId,
                            "允许控制 Android",
                            "Allow controlling Android",
                        ),
                        style = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, color = tokens.colors.textPrimary),
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                        enabled = facts.available,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = tokens.colors.surface,
                            checkedTrackColor = tokens.colors.accent,
                        ),
                    )
                }

                BasicTextField(
                    value = host,
                    onValueChange = { host = it },
                    singleLine = true,
                    textStyle = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, color = tokens.colors.textPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    cursorBrush = SolidColor(tokens.colors.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(DiscoverMetrics.fieldRadius))
                        .background(fieldBg)
                        .padding(horizontal = DiscoverMetrics.fieldPaddingH, vertical = DiscoverMetrics.fieldPaddingV),
                    decorationBox = { inner ->
                        if (host.isEmpty()) {
                            BasicText(
                                text = UiStrings.settingsNativeText(
                                    languageId,
                                    "Android IP 地址或主机名（如 192.0.2.25）",
                                    "Android IP address or hostname (e.g. 192.0.2.25)",
                                ),
                                style = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, color = tokens.colors.textPlaceholder),
                            )
                        }
                        inner()
                    },
                )

                BasicTextField(
                    value = port,
                    onValueChange = { port = it },
                    singleLine = true,
                    textStyle = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, color = tokens.colors.textPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    cursorBrush = SolidColor(tokens.colors.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(DiscoverMetrics.fieldRadius))
                        .background(fieldBg)
                        .padding(horizontal = DiscoverMetrics.fieldPaddingH, vertical = DiscoverMetrics.fieldPaddingV),
                    decorationBox = { inner ->
                        if (port.isEmpty()) {
                            BasicText(
                                text = UiStrings.settingsNativeText(
                                    languageId,
                                    "ADB 端口（默认 5555）",
                                    "ADB port (default 5555)",
                                ),
                                style = type.body.copy(fontSize = DiscoverMetrics.bodyTextSize, color = tokens.colors.textPlaceholder),
                            )
                        }
                        inner()
                    },
                )

                if (facts.status.isNotEmpty()) {
                    BasicText(
                        text = facts.status,
                        style = type.caption.copy(
                            fontSize = DiscoverMetrics.captionTextSize,
                            lineHeight = DiscoverMetrics.detailLineHeight,
                            color = if (facts.failed) tokens.colors.danger else tokens.colors.textSecondary,
                        ),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.dialogButtonGap),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(DiscoverMetrics.largeButtonRadius))
                            .background(tokens.colors.accent.copy(alpha = if (canMutate) 0.14f else 0.06f))
                            .clickable(enabled = canMutate, role = Role.Button) { onSave(draft) }
                            .alpha(if (canMutate) 1f else 0.45f)
                            .padding(vertical = DiscoverMetrics.largeButtonPaddingV),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = UiStrings.SAVE,
                            style = type.body.copy(
                                fontSize = DiscoverMetrics.bodyTextSize,
                                fontWeight = FontWeight.SemiBold,
                                color = tokens.colors.accent,
                            ),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(DiscoverMetrics.largeButtonRadius))
                            .background(if (canCheck) tokens.colors.accent else tokens.colors.accent.copy(alpha = 0.25f))
                            .clickable(enabled = canCheck, role = Role.Button) { onCheck(draft) }
                            .padding(vertical = DiscoverMetrics.largeButtonPaddingV),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = UiStrings.settingsNativeText(languageId, "测试连接", "Test connection"),
                            style = type.body.copy(
                                fontSize = DiscoverMetrics.bodyTextSize,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                            ),
                        )
                    }
                }

                if (facts.busy || anyConnecting) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(DiscoverMetrics.largeButtonRadius))
                            .background(tokens.colors.danger.copy(alpha = 0.12f))
                            .clickable(role = Role.Button, onClick = onCancel)
                            .padding(vertical = DiscoverMetrics.tertiaryButtonPaddingV),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = UiStrings.settingsNativeText(
                                languageId,
                                "停止当前 Android 操作",
                                "Stop the current Android operation",
                            ),
                            style = type.body.copy(
                                fontSize = DiscoverMetrics.tertiaryButtonTextSize,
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

@Composable
private fun DiscoverGuideStepsList(device: DiscoverDevice, languageId: String?) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = com.phonedsh.ui.SettingsMetrics.ROW_CONTENT_INSET_PT.dp,
                vertical = DiscoverMetrics.rowPaddingV,
            ),
        verticalArrangement = Arrangement.spacedBy(DiscoverMetrics.stepsSpacing),
    ) {
        device.guideSteps(languageId).forEach { step ->
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.rowGap),
            ) {
                Box(
                    modifier = Modifier
                        .size(DiscoverMetrics.stepBadgeSize)
                        .clip(CircleShape)
                        .background(device.accentColor),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = step.number.toString(),
                        style = type.caption.copy(
                            fontSize = DiscoverMetrics.captionTextSize,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        ),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(DiscoverMetrics.textLineGap),
                ) {
                    BasicText(
                        text = step.title,
                        style = type.body.copy(
                            fontSize = DiscoverMetrics.bodyTextSize,
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.colors.textPrimary,
                        ),
                    )
                    BasicText(
                        text = step.detail,
                        style = type.caption.copy(
                            fontSize = DiscoverMetrics.detailTextSize,
                            lineHeight = DiscoverMetrics.detailLineHeight,
                            color = tokens.colors.textSecondary,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscoverGuideTipsList(device: DiscoverDevice, languageId: String?) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = com.phonedsh.ui.SettingsMetrics.ROW_CONTENT_INSET_PT.dp,
                vertical = DiscoverMetrics.rowPaddingV,
            ),
        verticalArrangement = Arrangement.spacedBy(DiscoverMetrics.itemGap),
    ) {
        device.tips(languageId).forEach { tip ->
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(DiscoverMetrics.itemGap),
            ) {
                PdshIconView(
                    icon = PdshIcon.INFO,
                    size = DiscoverMetrics.tipIconSize,
                    tint = Color(0xFFE67D2E),
                    contentDescription = null,
                    modifier = Modifier.padding(top = DiscoverMetrics.tipIconTop),
                )
                BasicText(
                    text = tip,
                    style = type.caption.copy(
                        fontSize = DiscoverMetrics.detailTextSize,
                        lineHeight = DiscoverMetrics.detailLineHeight,
                        color = tokens.colors.textSecondary,
                    ),
                )
            }
        }
    }
}

@Composable
private fun BoundActionButton(
    label: String,
    background: Color,
    ink: Color,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val type = LocalUiType.current
    Box(
        modifier = modifier
            .heightIn(min = DiscoverMetrics.compactButtonMinHeight)
            .clip(RoundedCornerShape(DiscoverMetrics.buttonRadius))
            .background(background)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.6f)
            .testTag(tag)
            .padding(horizontal = DiscoverMetrics.compactButtonPaddingH, vertical = DiscoverMetrics.compactButtonPaddingV),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = type.caption.copy(fontSize = DiscoverMetrics.detailTextSize, fontWeight = FontWeight.SemiBold, color = ink),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BoundIconButton(
    icon: PdshIcon,
    contentDescription: String,
    background: Color,
    tint: Color,
    onClick: () -> Unit,
    tag: String,
) {
    Box(
        modifier = Modifier
            .size(DiscoverMetrics.compactButtonMinHeight)
            .clip(RoundedCornerShape(DiscoverMetrics.buttonRadius))
            .background(background)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        PdshIconView(
            icon = icon,
            size = DiscoverMetrics.tipIconSize,
            tint = tint,
            contentDescription = contentDescription,
        )
    }
}

/**
 * The inline TV list's candidate as a 发现 nearby candidate, so its connect runs
 * the same discovery path (ADB connect → TV Bot) as the hub's 附近设备 row. The
 * id is kept, so the ADB connect phase still lands on the inline row.
 */
public fun discoverCandidateForAdb(candidate: AndroidAdbCandidate): DiscoverNearbyCandidate =
    DiscoverNearbyCandidate(
        id = candidate.id,
        name = candidate.displayName,
        category = "tv",
        transport = "adb",
        address = candidate.host,
        port = candidate.port,
        verifiedProtocol = true,
    )
