// SPDX-License-Identifier: MIT
// ConnectorsPage: the 发现 page. Split into two tabs directly under the
// navigation bar:
//   - Left:  设备 (Devices) — a live 「附近设备」 scan on top, the unified
//            「智能硬件」 group (小智Link, Metalio E-Ink, Android TV), the
//            「更多设备」 group (Bluetooth peripherals, Mac/PC PCLink, SSH), and
//            each bound hardware unit as its own 1:1 row (open chat / reconnect
//            / delete a single instance). Every category page also scans and
//            connects inline.
//   - Right: 连接器 (Connectors) — Gmail, QQ Mail, NetEase Mail, GitHub,
//            Tencent Docs, Web search, Custom MCP servers, plus Plugins and
//            tools.
// Phone data (calendar, reminders, contacts…) is a permission, not a device or
// connector, and lives in 我的 › 手机权限.

import PhoneDSH
import PhoneDSHADB
import PhoneDSHBLE
import PhoneDSHBot
import PhoneDSHLAN
import PhoneDSHMail
import PhoneDSHPCLink
import ProbeKit
import SwiftUI
import UIKit

enum DiscoverTab: String, CaseIterable, Identifiable {
    case devices
    case connectors

    var id: String { rawValue }

    var title: String {
        switch self {
        case .devices: return NativeText("设备", "Devices")
        case .connectors: return NativeText("连接器", "Connectors")
        }
    }
}

enum DiscoverDevice: String, CaseIterable, Identifiable, Hashable {
    case xiaozhiLink
    case metalioEInk
    case bluetoothPeripherals
    case computer
    case androidTV
    case sshHost

    var id: String { rawValue }

    /// `智能硬件` (exactly one section) — one Bot per physical hardware unit.
    static let featuredHardware: [DiscoverDevice] = [.xiaozhiLink, .metalioEInk, .androidTV]
    static let moreDevices: [DiscoverDevice] = [.bluetoothPeripherals, .computer, .sshHost]

    var icon: String {
        switch self {
        case .xiaozhiLink: return "waveform.circle.fill"
        case .metalioEInk: return "book.pages.fill"
        case .bluetoothPeripherals: return "dot.radiowaves.left.and.right"
        case .computer: return "desktopcomputer"
        case .androidTV: return "tv"
        case .sshHost: return "terminal"
        }
    }

    var accentColor: Color {
        switch self {
        case .xiaozhiLink: return Color(red: 0.19, green: 0.69, blue: 0.78)
        case .bluetoothPeripherals: return Color(red: 0.16, green: 0.56, blue: 0.92)
        case .computer: return Color(red: 0.25, green: 0.58, blue: 0.45)
        case .androidTV: return Color(red: 0.90, green: 0.49, blue: 0.18)
        case .metalioEInk: return Color(red: 0.22, green: 0.25, blue: 0.32)
        case .sshHost: return Color(red: 0.44, green: 0.44, blue: 0.48)
        }
    }

    var title: String {
        switch self {
        case .xiaozhiLink: return NativeText("小智Link", "XiaoZhi Link")
        case .metalioEInk: return NativeText("Metalio 墨水屏", "Metalio E-Ink 4 Plus")
        case .bluetoothPeripherals: return NativeText("蓝牙外设", "Bluetooth peripherals")
        case .computer: return NativeText("电脑（Mac / PC）", "Computer (Mac / PC)")
        case .androidTV: return NativeText("Android 电视 / 设备", "Android TV / Device")
        case .sshHost: return NativeText("SSH 主机", "SSH hosts")
        }
    }

    var subtitle: String {
        switch self {
        case .xiaozhiLink:
            return NativeText("语音唤醒、灯效控制与 iPhone 屏幕操控",
                              "Voice wake, lighting & iPhone screen control")
        case .metalioEInk:
            return NativeText("对话写应用无线安装",
                              "Write & install e-ink apps wirelessly")
        case .bluetoothPeripherals:
            return NativeText("标准 GATT 与 PDSH Link 蓝牙外设",
                              "Standard GATT & PDSH Link Bluetooth devices")
        case .computer:
            return NativeText("扫码配对 PCLink，远程操作电脑工作区",
                              "Scan QR to pair PCLink and work on your computer")
        case .androidTV:
            return NativeText("局域网自动发现电视或无线 ADB 控制",
                              "Auto-discover LAN TVs or connect over wireless ADB")
        case .sshHost:
            return NativeText("连接 Linux / macOS 远程服务器执行命令",
                              "Run commands and transfer files on remote hosts")
        }
    }

    var transportTag: String {
        switch self {
        case .xiaozhiLink: return NativeText("蓝牙 + USB-C", "BLE + USB-C")
        case .metalioEInk: return NativeText("局域网自动发现 · Open-Device HTTPS", "LAN Auto-Discovery · Open-Device HTTPS")
        case .bluetoothPeripherals: return NativeText("蓝牙 BLE", "Bluetooth BLE")
        case .computer: return NativeText("扫码配对 · PCLink", "QR Pair · PCLink")
        case .androidTV: return NativeText("局域网无线 ADB", "LAN Wireless ADB")
        case .sshHost: return NativeText("SSH 密钥 / 密码", "SSH Key / Password")
        }
    }

    var primaryActionTitle: String {
        switch self {
        case .xiaozhiLink: return NativeText("打开蓝牙扫描并连接", "Scan & connect via Bluetooth")
        case .metalioEInk: return NativeText("连接 Metalio 墨水屏", "Connect Metalio E-Ink")
        case .bluetoothPeripherals: return NativeText("扫描附近蓝牙设备", "Scan nearby Bluetooth devices")
        case .computer: return NativeText("前往电脑配对与管理", "Pair or manage computer")
        case .androidTV: return NativeText("扫描局域网电视 / ADB", "Scan LAN TVs / ADB")
        case .sshHost: return NativeText("管理 SSH 主机", "Manage SSH hosts")
        }
    }

    struct GuideStep: Identifiable {
        let number: Int
        let title: String
        let detail: String
        var id: Int { number }
    }

    var guideSteps: [GuideStep] {
        switch self {
        case .xiaozhiLink:
            return [
                GuideStep(
                    number: 1,
                    title: NativeText("给小智Link 上电并开启蓝牙", "Power on XiaoZhi Link & Bluetooth"),
                    detail: NativeText("用 USB-C 给板子上电，确认指示灯亮起，并在 iPhone 保持蓝牙开启。",
                                       "Power the board over USB-C, make sure the indicator lights up, and keep iPhone Bluetooth on.")
                ),
                GuideStep(
                    number: 2,
                    title: NativeText("蓝牙扫描并连接板子", "Scan and connect over Bluetooth"),
                    detail: NativeText("点上方按钮进入蓝牙页点右上角「扫描」，选择以 PhoneAgent- 开头的设备连接。连上后会自动创建「小智Link」专属 Bot，并支持说「你好小智」语音唤醒。",
                                       "Tap the button above, hit Scan, and connect to the PhoneAgent-xxxx device. Once connected, a dedicated XiaoZhi Link Bot is created automatically and wake-word voice control starts.")
                ),
                GuideStep(
                    number: 3,
                    title: NativeText("开启 iPhone 屏幕操控（可选）", "Enable iPhone screen control (optional)"),
                    detail: NativeText("如需让小智帮你看屏幕和点按操作，将板子用 USB-C 接到 iPhone，下拉控制中心开启「屏幕镜像」，按需在设备详情里保存锁屏密码即可。",
                                       "To let the agent see and control your iPhone, plug the board into iPhone via USB-C, turn on Screen Mirroring in Control Center, and optionally save your passcode in the device page.")
                ),
            ]
        case .metalioEInk:
            return [
                GuideStep(
                    number: 1,
                    title: NativeText("在墨水屏打开「传书 → Wi-Fi 传输」", "Open Transfer → Wi-Fi Transfer on Metalio"),
                    detail: NativeText("确保墨水屏与手机连在同一局域网，打开「传书 → Wi-Fi 传输」，无需扫码，手机会自动发现附近的 Metalio 设备。",
                                       "Connect Metalio and your phone to the same Wi-Fi, then open Transfer → Wi-Fi Transfer. No QR scan needed — your phone discovers nearby Metalio devices automatically.")
                ),
                GuideStep(
                    number: 2,
                    title: NativeText("点一下连接并在墨水屏点「允许」", "Tap to pair & tap Allow on Metalio"),
                    detail: NativeText("点「配对连接」后，墨水屏会弹出配对请求，在设备端点「允许」即可完成 TLS 证书固定并进入「Metalio 墨水屏」对话；后续可直接一键连接。",
                                       "Tap Pair, then tap Allow on the Metalio screen to pin TLS and open its Bot. Future connections take just one tap.")
                ),
            ]
        case .bluetoothPeripherals:
            return [
                GuideStep(
                    number: 1,
                    title: NativeText("让蓝牙外设进入可发现状态", "Put the peripheral in advertising mode"),
                    detail: NativeText("打开外设电源并确认靠近手机；支持标准 GATT（心率、电量、温湿度、提醒）及 PDSH Link 协议设备。",
                                       "Power on the peripheral nearby. Standard GATT (battery, temperature, heart rate, alert) and PDSH Link devices are supported.")
                ),
                GuideStep(
                    number: 2,
                    title: NativeText("扫描并点按连接", "Scan and connect"),
                    detail: NativeText("在蓝牙设备页点右上角「扫描」，点击发现的设备完成连接。",
                                       "Tap Scan in the top-right corner of Bluetooth Devices and select your peripheral.")
                ),
                GuideStep(
                    number: 3,
                    title: NativeText("按需授权与使用设备面板", "Grant access & use device panel"),
                    detail: NativeText("连接后可在设备详情页开启「允许读取 / 提醒」或打开专属控制面板，同时会自动创建对应的设备 Bot。",
                                       "Enable read/alert permissions or open the device panel from the detail view; a matching device Bot is created automatically.")
                ),
            ]
        case .computer:
            return [
                GuideStep(
                    number: 1,
                    title: NativeText("在电脑端启动 PCLink", "Start PCLink on your computer"),
                    detail: NativeText("在 Mac 或 PC 终端安装并启动 pclink，命令行会显示配对二维码。",
                                       "Install and run pclink in your Mac or PC terminal to display a pairing QR code.")
                ),
                GuideStep(
                    number: 2,
                    title: NativeText("手机扫码完成加密配对", "Scan the QR code to pair"),
                    detail: NativeText("进入「已连接的电脑」点配对并扫描二维码，完成端到端加密握手。",
                                       "Open Connected Computer, tap Pair, and scan the QR code to complete the encrypted handshake.")
                ),
                GuideStep(
                    number: 3,
                    title: NativeText("在侧栏切换电脑工作区", "Switch to the computer workspace"),
                    detail: NativeText("配对完成后即可在会话列表切到电脑端，随时远程查看与操作电脑上的 DSH 会话。",
                                       "Once paired, switch to your computer workspace from the sidebar to run tasks on your desktop DSH.")
                ),
            ]
        case .androidTV:
            return [
                GuideStep(
                    number: 1,
                    title: NativeText("连接同一局域网并开启调试", "Join the same Wi-Fi & enable debugging"),
                    detail: NativeText("确保 iPhone 与电视 / Android 设备连在同一个 Wi-Fi，并在电视开发者选项中开启「网络 ADB / 无线调试」。",
                                       "Connect both devices to the same LAN Wi-Fi and turn on Network ADB / Wireless Debugging in Developer Options.")
                ),
                GuideStep(
                    number: 2,
                    title: NativeText("扫描发现并确认授权", "Scan & tap Allow on the TV"),
                    detail: NativeText("进入设置页会自动扫描局域网电视；点「连接」后请在电视屏幕上点「允许调试」。",
                                       "Opening the page scans the LAN automatically. Tap Connect and accept the debugging prompt on your TV.")
                ),
            ]
        case .sshHost:
            return [
                GuideStep(
                    number: 1,
                    title: NativeText("准备远程主机凭据", "Prepare host credentials"),
                    detail: NativeText("确认目标 Linux / macOS 主机已开启 SSH 服务，并准备好 IP/域名、端口（默认 22）、用户名与私钥或密码。",
                                       "Ensure SSH is enabled on your Linux or macOS host and have the host, port (default 22), username, and key or password ready.")
                ),
                GuideStep(
                    number: 2,
                    title: NativeText("添加主机并测试连通", "Add host & test connection"),
                    detail: NativeText("进入 SSH 主机页新增连接，私钥与密码仅存于本机钥匙串，测试通过后即可在对话中直接操作。",
                                       "Add the host in SSH Settings (keys and passwords stay in this iPhone's Keychain) and verify connectivity.")
                ),
            ]
        }
    }

    var tips: [String] {
        switch self {
        case .xiaozhiLink:
            return [
                NativeText("若扫描不到 PhoneAgent 设备，请重新插拔板子电源后靠近手机再扫。",
                           "If PhoneAgent does not appear, replug USB-C power and scan again nearby."),
                NativeText("语音唤醒在后台也能保持监听；执行屏幕操控前需保持 USB-C 连接并开启屏幕镜像。",
                           "Wake-word listening stays active in the background; screen control requires USB-C and Screen Mirroring."),
            ]
        case .metalioEInk:
            return [
                NativeText("每台 Metalio 墨水屏都会绑定一台专属 Bot；重新连接只会更新这台设备，不会重复创建。",
                           "Each Metalio E-Ink unit gets its own Bot; reconnecting updates that unit instead of creating a duplicate."),
                NativeText("配对时请在墨水屏本地确认「允许」，App 不会显示任何验证码。",
                           "Confirm Allow on the device itself — the app never shows a verification code."),
            ]
        case .bluetoothPeripherals:
            return [
                NativeText("普通蓝牙外设默认隐藏在「其他附近设备」折叠分组里，已知能力或已连接设备会置顶展示。",
                           "Unknown nearby peripherals stay folded under Other Nearby Devices; known or connected devices appear on top."),
            ]
        case .computer:
            return [
                NativeText("同一时间最多绑定一台电脑；如需更换电脑，请先在「已连接的电脑」中解除当前配对。",
                           "Only one computer can be paired at a time. Unpair the current computer first to switch."),
            ]
        case .androidTV:
            return [
                NativeText("若局域网未自动发现，可在页面下方「手动添加」直接输入电视 IP 和 5555 端口测试连接。",
                           "If discovery misses your TV, enter its IP and port 5555 under Manual Setup."),
            ]
        case .sshHost:
            return [
                NativeText("优先推荐使用 Ed25519 / RSA 私钥登录，比密码更安全且免交互。",
                           "Ed25519 or RSA private keys are recommended over passwords."),
            ]
        }
    }
}

enum DiscoverConnector: String, CaseIterable, Identifiable, Hashable {
    case gmail, qqMail, neteaseMail, github, tencentDocs, devices, webSearch, mcp

    /// Software / account / service connectors shown in the right-hand「连接器」tab.
    static let connectorTabCases: [DiscoverConnector] = [
        .gmail, .qqMail, .neteaseMail, .github, .tencentDocs, .webSearch, .mcp,
    ]

    var id: String { rawValue }

    var icon: String {
        switch self {
        case .devices: return "dot.radiowaves.left.and.right"
        case .webSearch: return "globe"
        case .mcp: return "MCPMark"
        case .gmail: return "GmailMark"
        case .github: return "GitHubMark"
        case .tencentDocs: return "TencentDocsMark"
        case .qqMail: return "QQMailMark"
        case .neteaseMail: return "NetEaseMailMark"
        }
    }

    var title: String {
        switch self {
        case .devices: return NativeText("设备", "Devices")
        case .webSearch: return NativeText("网页搜索", "Web search")
        case .mcp: return NativeText("自定义 MCP 服务", "Custom MCP server")
        case .gmail: return "Gmail"
        case .github: return "GitHub"
        case .tencentDocs: return NativeText("腾讯文档", "Tencent Docs")
        case .qqMail: return NativeText("QQ 邮箱", "QQ Mail")
        case .neteaseMail: return NativeText("网易邮箱", "NetEase Mail")
        }
    }

    var subtitle: String {
        switch self {
        case .devices: return NativeText("蓝牙外设与硬件", "Bluetooth peripherals")
        case .webSearch: return NativeText("网页搜索与读取", "Web search and reading")
        case .mcp: return NativeText("连接自定义工具服务", "Custom tool servers")
        case .gmail: return NativeText("搜索与阅读邮件", "Search and read mail")
        case .github: return NativeText("浏览已授权仓库", "Browse repositories")
        case .tencentDocs: return NativeText("查找、阅读和编辑文档", "Find, read and edit documents")
        case .qqMail: return NativeText("用授权码在对话里收发邮件", "Read and send mail with an authorization code")
        case .neteaseMail: return NativeText("163、126、yeah.net 收发邮件", "163, 126 and yeah.net mail in chat")
        }
    }

    /// The mailbox provider behind this row, when it is one.
    var mailProvider: MailProvider? {
        switch self {
        case .qqMail: return .qq
        case .neteaseMail: return .netease
        default: return nil
        }
    }

    /// The hosted MCP connector behind this row, when it is one.
    var mcpConnector: PhoneMCPConnector? {
        switch self {
        case .tencentDocs: return PhoneMCPConnectorCatalog.tencentDocs
        default: return nil
        }
    }
}

struct ConnectorsPage: View {
    /// Dismisses the presenting sheet. The Bot header (``bot.discover``), a
    /// `device_connect` card and every inline 「去对话」 button close the whole
    /// Discover sheet through this instead of only popping the navigation stack.
    var onCloseSheet: (() -> Void)? = nil

    @Environment(\.workspaceModels) private var workspaceModels
    @State private var selectedTab: DiscoverTab
    @State private var pushedConnector: DiscoverConnector?
    @State private var bleStore = BLEDeviceStore.shared
    @State private var sshStore = SSHSettingsStore.shared
    @State private var adbConfig = ADBSettings.shared.load()
    @State private var connectorService = MCPConnectorService.shared
    @State private var mailModel = MailConnectorModel.shared

    init(initialTab: DiscoverTab = .devices, onCloseSheet: (() -> Void)? = nil) {
        _selectedTab = State(initialValue: initialTab)
        self.onCloseSheet = onCloseSheet
    }

    var body: some View {
        VStack(spacing: 0) {
            tabBar
            if selectedTab == .devices {
                DevicesHubPage(onCloseSheet: onCloseSheet, embedded: true)
            } else {
                connectorsList
            }
        }
        .background(HomeSpec.page)
        .navigationTitle(NativeText("发现", "Discover"))
        .navigationBarTitleDisplayMode(.inline)
        .presentationCornerRadius(32)
        .navigationDestination(item: $pushedConnector) { connector in
            connectorDestination(connector)
        }
        .trackDebugPage("connectors_page")
    }

    private var tabBar: some View {
        Picker("", selection: $selectedTab.animation(.snappy(duration: 0.22))) {
            ForEach(DiscoverTab.allCases) { tab in
                Text(tab.title).tag(tab)
            }
        }
        .pickerStyle(.segmented)
        .labelsHidden()
        .padding(.horizontal, 16)
        .padding(.top, 4)
        .padding(.bottom, 10)
        .background(HomeSpec.page)
        .accessibilityIdentifier("discover.tab.picker")
    }

    // MARK: - Right Tab: Connectors

    private var connectorsList: some View {
        List {
            Section {
                ForEach(DiscoverConnector.connectorTabCases) { connector in
                    connectorRow(connector)
                }
            } header: {
                sectionHeader(NativeText("连接器", "Connectors"))
            }
            .listRowSeparator(.hidden)
            .listSectionSeparator(.hidden)

            Section {
                NavigationLink { NativeConfigurationPage() } label: {
                    SettingsRowLabel(title: NativeText("插件与工具", "Plugins and tools"), icon: "puzzlepiece.extension")
                }
            } header: {
                sectionHeader(NativeText("更多", "More"))
            }
            .listRowSeparator(.hidden)
            .listSectionSeparator(.hidden)
        }
        .homeGroupedList()
        .listSectionSpacing(16)
        .environment(\.defaultMinListRowHeight, 54)
        .accessibilityIdentifier("discover.connectors.list")
    }

    @ViewBuilder
    private func connectorDestination(_ connector: DiscoverConnector) -> some View {
        switch connector {
        case .devices: BluetoothDevicesPage()
        case .webSearch: WebSearchSettingsPage()
        case .mcp: MCPSettingsPage()
        case .gmail: GmailConnectorPage()
        case .github: GitHubConnectorPage()
        case .tencentDocs:
            MCPConnectorPage(connector: PhoneMCPConnectorCatalog.tencentDocs, title: connector.title)
        case .qqMail: MailConnectorPage(provider: .qq)
        case .neteaseMail: MailConnectorPage(provider: .netease)
        }
    }

    private func connectorStatusBadge(for connector: DiscoverConnector) -> (active: Bool, text: String) {
        if let provider = connector.mailProvider {
            let connected = !mailModel.accounts(for: provider).isEmpty
            return connected
                ? (true, NativeText("已连接", "Connected"))
                : (false, NativeText("连接", "Connect"))
        }
        if let mcp = connector.mcpConnector {
            switch connectorService.state(mcp) {
            case .connected: return (true, NativeText("已连接", "Connected"))
            case .connecting: return (false, NativeText("连接中", "Connecting"))
            case .needsReauth: return (false, NativeText("重新连接", "Reconnect"))
            case .notConnected: return (false, NativeText("连接", "Connect"))
            }
        }
        switch connector {
        case .devices:
            let connected = bleStore.devices.filter { $0.state == "已连接" }.count
            if connected > 0 {
                return (true, String(format: NativeText("已连 %d 台", "%d connected"), connected))
            }
            return (false, NativeText("未连接", "Not connected"))
        case .webSearch:
            return (true, NativeText("已启用", "Active"))
        case .mcp:
            return (false, NativeText("配置", "Set up"))
        case .gmail, .github, .qqMail, .neteaseMail, .tencentDocs:
            return (false, NativeText("打开", "Open"))
        }
    }

    private func connectorRow(_ connector: DiscoverConnector) -> some View {
        let badge = connectorStatusBadge(for: connector)
        return Button { pushedConnector = connector } label: {
            HStack(spacing: 12) {
                ConnectorIcon(connector: connector)
                VStack(alignment: .leading, spacing: 2) {
                    Text(connector.title)
                        .font(.system(size: HomeSpec.bodySize, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(connector.subtitle)
                        .font(.system(size: 13))
                        .foregroundStyle(HomeSpec.textPlaceholder)
                        .lineLimit(1)
                }
                Spacer(minLength: 8)
                statusBadgeTrailing(badge)
            }
            .padding(.vertical, 6)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("discover.connector.\(connector.rawValue)")
    }

}

/// 设备: the one place for every device the phone uses (Bluetooth/小智, Metalio,
/// computers, TVs, SSH hosts). 发现 shows it as its 设备 tab and 我的 › 更多设置 ›
/// 设备 pushes it; every per-kind connect flow starts from here.
struct DevicesHubPage: View {
    var onCloseSheet: (() -> Void)? = nil
    /// True inside 发现 (the tab bar is its header); false when pushed as a page.
    var embedded = false
    @Environment(\.workspaceModels) private var workspaceModels
    @State private var pushedDevice: DiscoverDevice?
    @State private var pushMetalioQRConnect = false
    @State private var pushMCPConnect = false
    @State private var bleStore = BLEDeviceStore.shared
    @State private var sshStore = SSHSettingsStore.shared
    @State private var adbConfig = ADBSettings.shared.load()
    @State private var discovery = DeviceDiscoveryCoordinator.shared

    var body: some View {
        devicesList
            .navigationDestination(item: $pushedDevice) { device in
                DiscoverDeviceGuidePage(device: device, onCloseSheet: onCloseSheet)
            }
            .navigationDestination(isPresented: $pushMetalioQRConnect) {
                MetalioConnectPage(onConnectedToBot: onCloseSheet)
            }
            .navigationDestination(isPresented: $pushMCPConnect) { MCPSettingsPage() }
            .onAppear {
                adbConfig = ADBSettings.shared.load()
                discovery.startDiscoverPageScan()
            }
            .onDisappear { discovery.stopDiscoverPageScan() }
            .navigationTitle(embedded ? NativeText("发现", "Discover") : NativeText("设备", "Devices"))
            .navigationBarTitleDisplayMode(.inline)
            .trackDebugPage("devices_hub_page")
    }


    private var devicesList: some View {
        let mine = DiscoverDevice.allCases.filter(isSetUp)
        let toAdd = DiscoverDevice.allCases.filter { !isSetUp($0) }
        return List {
            // 我的设备: device panels, then every kind already set up, with live status.
            DevicePanelShortcuts()
                .listRowSeparator(.hidden)
                .listSectionSeparator(.hidden)
            if !mine.isEmpty {
                Section {
                    ForEach(mine) { device in deviceRow(device) }
                } header: {
                    sectionHeader(NativeText("我的设备", "My devices"))
                }
                .listRowSeparator(.hidden)
                .listSectionSeparator(.hidden)
            }

            nearbyDevicesSection

            if !toAdd.isEmpty {
                Section {
                    ForEach(toAdd) { device in deviceRow(device) }
                } header: {
                    sectionHeader(NativeText("添加设备", "Add a device"))
                } footer: {
                    if !mine.isEmpty {
                        Text(NativeText("已接入的设备在上方「我的设备」里，点进去可以再添加同类设备。",
                                        "Kinds you already use are under My devices; open one to add another."))
                            .font(.system(size: 12))
                            .foregroundStyle(HomeSpec.textPlaceholder)
                    }
                }
                .listRowSeparator(.hidden)
                .listSectionSeparator(.hidden)
            }
        }
        .homeGroupedList()
        .listSectionSpacing(16)
        .environment(\.defaultMinListRowHeight, 56)
        .accessibilityIdentifier("discover.devices.list")
    }

    /// A kind is "mine" once anything of it is connected, paired, bound or saved.
    private func isSetUp(_ device: DiscoverDevice) -> Bool {
        switch device {
        case .xiaozhiLink:
            return bleStore.devices.contains { $0.state == "已连接" && TonoLinkPhoneControlSection.applies(to: $0.name) }
                || TonoLinkVoiceHost.shared.isArmed
                || !DeviceBotRegistry.shared.allTonoLinkBotIDs().isEmpty
        case .metalioEInk:
            let metalio = MetalioTransferModel.shared
            return !(metalio.activeHost ?? "").isEmpty || !metalio.lastHost.isEmpty
                || !DeviceBotRegistry.shared.allMetalioBotIDs().isEmpty
        case .bluetoothPeripherals:
            return bleStore.devices.contains { $0.state == "已连接" }
        case .computer:
            return workspaceModels.pcLink.record != nil
        case .androidTV:
            return (adbConfig.enabled && !adbConfig.host.isEmpty) || !DeviceBotRegistry.shared.allAndroidTVBotIDs().isEmpty
        case .sshHost:
            return !sshStore.connections.isEmpty
        }
    }

    private func deviceStatusBadge(for device: DiscoverDevice) -> (active: Bool, text: String) {
        switch device {
        case .xiaozhiLink:
            let connectedNames = Set(
                bleStore.devices
                    .filter { $0.state == "已连接" && TonoLinkPhoneControlSection.applies(to: $0.name) }
                    .map { $0.name.lowercased() }
            )
            if connectedNames.count > 1 {
                return (true, String(format: NativeText("已连 %d 台", "%d connected"), connectedNames.count))
            }
            if !connectedNames.isEmpty || TonoLinkVoiceHost.shared.isArmed {
                return (true, NativeText("已连接", "Connected"))
            }
            let boundCount = DeviceBotRegistry.shared.allTonoLinkBotIDs().count
            if boundCount > 1 {
                return (false, String(format: NativeText("已绑 %d 台", "%d bound"), boundCount))
            }
            if boundCount == 1 {
                return (false, NativeText("已配对 · 离线", "Paired · Offline"))
            }
            return (false, NativeText("去接入", "Set up"))
        case .metalioEInk:
            let metalio = MetalioTransferModel.shared
            if let active = metalio.activeHost, !active.isEmpty {
                return (true, NativeText("已连接", "Connected"))
            }
            let boundCount = DeviceBotRegistry.shared.allMetalioBotIDs().count
            if boundCount > 1 {
                return (false, String(format: NativeText("已绑 %d 台", "%d bound"), boundCount))
            }
            if boundCount > 0 || !metalio.lastHost.isEmpty {
                return (false, NativeText("已配对 · 离线", "Paired · Offline"))
            }
            return (false, NativeText("去接入", "Set up"))
        case .bluetoothPeripherals:
            let connected = bleStore.devices.filter { $0.state == "已连接" }.count
            if connected > 0 {
                return (true, String(format: NativeText("已连 %d 台", "%d connected"), connected))
            }
            return (false, NativeText("去扫描", "Scan"))
        case .computer:
            guard workspaceModels.pcLink.record != nil else {
                return (false, NativeText("未配对", "Not paired"))
            }
            return workspaceModels.pcLink.isOnline
                ? (true, NativeText("在线", "Online"))
                : (false, NativeText("离线", "Offline"))
        case .androidTV:
            let boundCount = DeviceBotRegistry.shared.allAndroidTVBotIDs().count
            if boundCount > 1 {
                return (true, String(format: NativeText("已绑 %d 台", "%d bound"), boundCount))
            }
            if adbConfig.enabled && !adbConfig.host.isEmpty {
                return (true, NativeText("已配置", "Configured"))
            }
            if boundCount == 1 {
                return (false, NativeText("已配对", "Paired"))
            }
            return (false, NativeText("去发现", "Discover"))
        case .sshHost:
            let count = sshStore.connections.count
            if count > 0 {
                return (true, String(format: NativeText("已配 %d 台", "%d saved"), count))
            }
            return (false, NativeText("未配置", "Set up"))
        }
    }

    private func deviceRow(_ device: DiscoverDevice) -> some View {
        let badge = deviceStatusBadge(for: device)
        return Button { pushedDevice = device } label: {
            HStack(spacing: 12) {
                DiscoverDeviceIcon(device: device, size: 34)
                Text(device.title)
                    .font(.system(size: HomeSpec.bodySize, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                Spacer(minLength: 8)
                statusBadgeTrailing(badge)
            }
            .padding(.vertical, 6)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("discover.device.\(device.rawValue)")
    }

    private var nearbyDevicesSection: some View {
        Section {
            if discovery.nearbyCandidates.isEmpty {
                if discovery.scanning {
                    HStack(spacing: 8) {
                        ProgressView()
                            .controlSize(.small)
                        Text(NativeText("正在扫描附近设备…", "Scanning nearby devices…"))
                            .font(.system(size: 14))
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                    .padding(.vertical, 6)
                } else {
                    VStack(alignment: .leading, spacing: 10) {
                        Text(NativeText("暂未发现附近设备", "No nearby devices found"))
                            .font(.system(size: 14))
                            .foregroundStyle(HomeSpec.textSecondary)
                        HStack(spacing: 8) {
                            Button {
                                pushedDevice = .bluetoothPeripherals
                            } label: {
                                Text(NativeText("蓝牙", "Bluetooth"))
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundStyle(HomeSpec.textPrimary)
                                    .padding(.horizontal, 12)
                                    .frame(minHeight: 32)
                                    .background(HomeSpec.userBubble, in: Capsule())
                            }
                            .buttonStyle(.plain)
                            Button {
                                pushedDevice = .androidTV
                            } label: {
                                Text(NativeText("手动 IP", "Manual IP"))
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundStyle(HomeSpec.textPrimary)
                                    .padding(.horizontal, 12)
                                    .frame(minHeight: 32)
                                    .background(HomeSpec.userBubble, in: Capsule())
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.vertical, 4)
                }
            } else {
                ForEach(discovery.nearbyCandidates, id: \.id) { candidate in
                    nearbyCandidateRow(candidate)
                }
            }
        } header: {
            HStack {
                sectionHeader(NativeText("附近设备", "Nearby devices"))
                Spacer(minLength: 8)
                if discovery.scanning {
                    HStack(spacing: 5) {
                        ProgressView()
                            .controlSize(.mini)
                        Text(NativeText("扫描中", "Scanning"))
                            .font(.system(size: 12, weight: .medium))
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                } else {
                    Button {
                        discovery.startDiscoverPageScan()
                    } label: {
                        Text(NativeText("重新扫描", "Rescan"))
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(HomeSpec.textPrimary)
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("discover.nearby.rescan")
                }
            }
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)
    }

    private func nearbyCandidateRow(_ candidate: BotDiscoveredCandidateDevice) -> some View {
        let phase = discovery.connectStates[candidate.id] ?? .idle
        return VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 12) {
                Image(systemName: discoverCategoryIcon(candidate.category))
                    .font(.system(size: 16, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .frame(width: 34, height: 34)
                    .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                Text(candidate.name)
                    .font(.system(size: HomeSpec.bodySize, weight: .medium))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .lineLimit(1)
                Spacer(minLength: 8)
                switch phase {
                case .connected(let botID):
                    if let botID {
                        Button {
                            // Instant switch: the shell Bot page paints before
                            // the sheet closes, then hydrates its durable rows.
                            BotProductionHub.shared.beginSelect(botID, deferHydrationForDrawerClose: false)
                            onCloseSheet?()
                        } label: {
                            Text(NativeText("去对话", "Chat"))
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(HomeSpec.textPrimary)
                                .padding(.horizontal, 14)
                                .frame(height: 32)
                                .background(HomeSpec.userBubble, in: Capsule())
                        }
                        .buttonStyle(.plain)
                    } else {
                        Text(NativeText("已连接", "Connected"))
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(HomeSpec.success)
                    }
                case .connecting:
                    ProgressView()
                        .controlSize(.small)
                case .idle, .failed:
                    Button {
                        discovery.connect(candidate: candidate) { route in
                            switch route {
                            case .openMetalioQR:
                                pushMetalioQRConnect = true
                            case .openLANMCPConnect:
                                pushMCPConnect = true
                            case .directADB, .directBLE:
                                break
                            }
                        }
                    } label: {
                        Text(NativeText("连接", "Connect"))
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundStyle(HomeSpec.primaryButtonInk)
                            .padding(.horizontal, 14)
                            .frame(height: 32)
                            .background(HomeSpec.primaryButton, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("discover.nearby.connect.\(candidate.id)")
                }
            }
            if case .connecting(let note) = phase {
                Text(note)
                    .font(.system(size: 12))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .padding(.leading, 46)
            } else if case .failed(let message) = phase {
                Text(message)
                    .font(.system(size: 12))
                    .foregroundStyle(NativeParityTokens.error)
                    .padding(.leading, 46)
            }
        }
        .padding(.vertical, 4)
    }

    private func discoverCategoryIcon(_ category: String) -> String {
        switch category {
        case "tv": return "tv"
        case "board": return "waveform.circle"
        case "metalio": return "rectangle.portrait"
        case "lan": return "network"
        default: return "dot.radiowaves.left.and.right"
        }
    }

}


fileprivate func sectionHeader(_ text: String) -> some View {
    Text(text)
        .font(.system(size: 13, weight: .medium))
        .foregroundStyle(HomeSpec.textPlaceholder)
        .textCase(nil)
}

fileprivate func statusBadgeTrailing(_ badge: (active: Bool, text: String)) -> some View {
    HStack(spacing: 6) {
        if badge.active {
            Circle()
                .fill(HomeSpec.success)
                .frame(width: 7, height: 7)
        }
        Text(badge.text)
            .font(.system(size: 13, weight: badge.active ? .medium : .regular))
            .foregroundStyle(badge.active ? HomeSpec.textSecondary : HomeSpec.textPlaceholder)
        Image(systemName: "chevron.right")
            .font(.system(size: 12, weight: .semibold))
            .foregroundStyle(HomeSpec.iconMuted)
    }
}

// MARK: - Device Onboarding & Connection Guide Page

private enum DiscoverConnectionPhase {
    case connected
    case pairedOffline
    case unpaired
}

/// One bound hardware unit: exactly one physical device with exactly one Bot.
private struct BoundHardwareUnit: Identifiable {
    let id: String
    let botID: String?
    let displayTitle: String
    let hardwareDetail: String
    let isOnline: Bool
    let blePeripheralID: UUID?
    let boardName: String?
    let tvHost: String?
    let tvPort: UInt16?
    let tvSerial: String?
    let hardwareDeviceID: String?
}

private struct DiscoverDeviceGuidePage: View {
    let device: DiscoverDevice
    var onCloseSheet: (() -> Void)? = nil

    @Environment(\.dismiss) private var dismiss
    @Environment(\.workspaceModels) private var workspaceModels
    @State private var bleStore = BLEDeviceStore.shared
    @State private var sshStore = SSHSettingsStore.shared
    @State private var adbConfig = ADBSettings.shared.load()
    @State private var discovery = DeviceDiscoveryCoordinator.shared
    @State private var metalioModel = MetalioTransferModel.shared
    @State private var metalioLanDiscovery = LANDeviceDiscovery()
    @State private var tvScanning = false
    @State private var nearbyTVCandidates: [BotDiscoveredCandidateDevice] = []
    @State private var tvScanTask: Task<Void, Never>?
    @State private var connectingBLEID: UUID?
    @State private var openPrimaryDestination = false
    /// 「手动输入地址」presents the address sheet **on this page**. The person
    /// stays where they are instead of landing on a second Metalio page.
    @State private var showMetalioManualSheet = false
    @State private var guideExpanded = false
    @State private var showDeleteConfirm = false
    @State private var pendingDeleteUnit: BoundHardwareUnit?
    @State private var showTVMotionController = false
    @State private var tvRemoteTarget: (host: String, port: UInt16)?
    @State private var xiaozhiConnecting = false
    @State private var xiaozhiInlineError = ""
    @State private var xiaozhiConnectTask: Task<Void, Never>?
    @State private var reconnectingUnitID: String?
    @State private var unitErrors: [String: String] = [:]
    @State private var unitReconnectTask: Task<Void, Never>?
    @State private var refreshNonce = 0

    /// Hardware categories following the 1 Hardware Device <-> 1 Dedicated Bot contract.
    /// The Discover entry is always a Fresh New Connection so a 2nd/3rd unit can be added
    /// any time, while every already-bound unit renders in its own 1:1 row with targeted
    /// reconnect and single-instance delete.
    private var isMultiHardwareCategory: Bool {
        device == .xiaozhiLink || device == .androidTV || device == .metalioEInk
    }

    private var canDeleteLegacySingleDevice: Bool {
        guard !isMultiHardwareCategory, connectionPhase != .unpaired else { return false }
        return device == .computer
    }

    var body: some View {
        let _ = refreshNonce
        let units = isMultiHardwareCategory ? boundHardwareUnits : []
        List {
            if isMultiHardwareCategory {
                multiHardwareSections(units: units)
            } else {
                Section {
                    legacyHeroCard
                }
                .listRowSeparator(.hidden)
                .listSectionSeparator(.hidden)

                if !legacyStatusRows.isEmpty {
                    Section {
                        ForEach(Array(legacyStatusRows.enumerated()), id: \.offset) { _, item in
                            HStack {
                                Text(item.label)
                                    .font(.system(size: 15))
                                    .foregroundStyle(HomeSpec.textPrimary)
                                Spacer(minLength: 8)
                                Text(verbatim: item.value)
                                    .font(.system(size: 14, weight: item.highlight ? .medium : .regular))
                                    .foregroundStyle(item.highlight ? HomeSpec.success : HomeSpec.textSecondary)
                                    .lineLimit(1)
                            }
                            .padding(.vertical, 2)
                        }
                    } header: {
                        sectionHeader(
                            connectionPhase == .pairedOffline
                                ? NativeText("已保存的连接记录", "Saved connection")
                                : NativeText("实时连接信息", "Live connection")
                        )
                    }
                }

                if connectionPhase == .unpaired {
                    setupGuideAndTipsSections
                } else {
                    Section {
                        Button {
                            openPrimaryDestination = true
                        } label: {
                            SettingsRowLabel(
                                title: manageRowLabel,
                                icon: device.icon
                            )
                        }

                        DisclosureGroup(isExpanded: $guideExpanded) {
                            VStack(alignment: .leading, spacing: 12) {
                                ForEach(device.guideSteps) { step in
                                    stepRow(step)
                                }
                            }
                            .padding(.top, 6)
                        } label: {
                            Text(NativeText("查看接入指引", "View setup guide"))
                                .font(.system(size: 15))
                                .foregroundStyle(HomeSpec.textSecondary)
                        }
                    }
                }

                if canDeleteLegacySingleDevice {
                    Section {
                        Button(role: .destructive) {
                            showDeleteConfirm = true
                        } label: {
                            Text(NativeText("删除设备", "Delete device"))
                                .font(.system(size: 15, weight: .medium))
                                .frame(maxWidth: .infinity, alignment: .center)
                        }
                        .accessibilityIdentifier("discover.device.guide.delete")
                    }
                }
            }
        }
        .homeGroupedList()
        .listSectionSpacing(16)
        .navigationTitle(device.title)
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(isPresented: $openPrimaryDestination) {
            primaryDestination
        }
        .sheet(isPresented: $showMetalioManualSheet) {
            MetalioManualAddressSheet(
                initialAddress: metalioManualPrefill,
                onConnectedToBot: {
                    refreshNonce &+= 1
                    onCloseSheet?()
                }
            )
            .presentationDetents([.height(280), .medium])
            .presentationDragIndicator(.visible)
        }
        .fullScreenCover(isPresented: $showTVMotionController) {
            TVMotionControllerView(
                initialHost: tvRemoteTarget?.host ?? adbConfig.host,
                initialPort: Int(tvRemoteTarget?.port ?? adbConfig.port)
            )
        }
        .alert(
            NativeText(
                "删除 \(pendingDeleteUnit?.displayTitle ?? device.title)？",
                "Delete \(pendingDeleteUnit?.displayTitle ?? device.title)?"
            ),
            isPresented: Binding(
                get: { pendingDeleteUnit != nil },
                set: { if !$0 { pendingDeleteUnit = nil } }
            )
        ) {
            Button(NativeText("取消", "Cancel"), role: .cancel) {
                pendingDeleteUnit = nil
            }
            Button(NativeText("删除", "Delete"), role: .destructive) {
                if let unit = pendingDeleteUnit {
                    pendingDeleteUnit = nil
                    Task { await deleteSingleBoundUnit(unit) }
                }
            }
        } message: {
            Text(
                NativeText(
                    "将仅断开并移除这台硬件及其专属「\(pendingDeleteUnit?.displayTitle ?? device.title)」Bot，不影响其他已绑定设备。",
                    "This disconnects and removes only this device and its dedicated \(pendingDeleteUnit?.displayTitle ?? device.title) Bot, leaving other devices intact."
                )
            )
        }
        .alert(
            NativeText("删除 \(device.title)？", "Delete \(device.title)?"),
            isPresented: $showDeleteConfirm
        ) {
            Button(NativeText("取消", "Cancel"), role: .cancel) {}
            Button(NativeText("删除", "Delete"), role: .destructive) {
                Task { await deleteLegacyDevice() }
            }
        } message: {
            Text(
                NativeText(
                    "将断开连接并清除本机保存的设备配置。",
                    "This disconnects the device and clears saved configuration on this iPhone."
                )
            )
        }
        .onAppear {
            adbConfig = ADBSettings.shared.load()
            refreshNonce &+= 1
            startInlineCategoryScan()
        }
        .onDisappear {
            stopInlineCategoryScan()
            xiaozhiConnectTask?.cancel()
            xiaozhiConnectTask = nil
            unitReconnectTask?.cancel()
            unitReconnectTask = nil
            connectingBLEID = nil
            if xiaozhiConnecting || reconnectingUnitID != nil {
                bleStore.stopScan()
                xiaozhiConnecting = false
                reconnectingUnitID = nil
            }
        }
        .trackDebugPage("discover_device_guide_page")
    }

    @ViewBuilder
    private var setupGuideAndTipsSections: some View {
        Section {
            ForEach(device.guideSteps) { step in
                stepRow(step)
            }
        } header: {
            sectionHeader(NativeText("如何接入与连接", "How to onboard & connect"))
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)

        Section {
            ForEach(Array(device.tips.enumerated()), id: \.offset) { _, tip in
                HStack(alignment: .top, spacing: 10) {
                    Image(systemName: "lightbulb.fill")
                        .font(.system(size: 14))
                        .foregroundStyle(.orange)
                        .padding(.top, 2)
                    Text(tip)
                        .font(.system(size: 14))
                        .foregroundStyle(HomeSpec.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .padding(.vertical, 2)
            }
        } header: {
            sectionHeader(NativeText("连接提示", "Connection tips"))
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)
    }

    // MARK: - Multi-Hardware Sections (System Wi-Fi / Bluetooth Style)

    @ViewBuilder
    private func multiHardwareSections(units: [BoundHardwareUnit]) -> some View {
        if !units.isEmpty {
            Section {
                ForEach(units) { unit in
                    boundUnitRow(unit)
                }
            } header: {
                sectionHeader(
                    String(
                        format: NativeText("已绑定（%d）", "Bound (%d)"),
                        units.count
                    )
                )
            }
            .listRowSeparator(.hidden)
            .listSectionSeparator(.hidden)
        }

        if device == .metalioEInk, metalioModel.isPairing || !metalioModel.pairingStatusText.isEmpty {
            inlineMetalioPairingSection
        }

        inlineNearbyDevicesSection(units: units)

        compactMultiHardwareFooterSection(hasBoundUnits: !units.isEmpty)
    }

    /// The Metalio pairing turn is confirmed on the device itself (2-step
    /// on-device "允许"), so the app never renders a verification code.
    private var inlineMetalioPairingSection: some View {
        Section {
            HStack(spacing: 12) {
                ProgressView()
                Text(metalioModel.pairingStatusText.isEmpty
                     ? NativeText("正在发起配对…", "Starting pairing…")
                     : metalioModel.pairingStatusText)
                    .font(.system(size: 14))
                    .foregroundStyle(HomeSpec.textPrimary)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 8)
                Button(NativeText("取消", "Cancel")) {
                    metalioModel.cancelLanPairing()
                    refreshNonce &+= 1
                }
                .buttonStyle(.bordered)
                .controlSize(.small)
                .accessibilityIdentifier("discover.metalio.inlinePairingCancel")
            }
            .padding(.vertical, 4)
        } header: {
            sectionHeader(NativeText("正在配对", "Pairing"))
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)
    }

    private func inlineNearbyDevicesSection(units: [BoundHardwareUnit]) -> some View {
        Section {
            switch device {
            case .metalioEInk:
                metalioInlineNearbyRows
            case .androidTV:
                androidTVInlineNearbyRows
            case .xiaozhiLink:
                xiaozhiInlineNearbyRows(boundUnits: units)
            default:
                EmptyView()
            }
        } header: {
            HStack {
                sectionHeader(NativeText("附近的设备", "Nearby devices"))
                Spacer(minLength: 8)
                if isInlineCategoryScanning {
                    HStack(spacing: 5) {
                        ProgressView()
                            .controlSize(.mini)
                        Text(NativeText("扫描中", "Scanning"))
                            .font(.system(size: 12, weight: .medium))
                            .foregroundStyle(HomeSpec.textSecondary)
                    }
                } else {
                    Button {
                        startInlineCategoryScan()
                    } label: {
                        Text(NativeText("重新扫描", "Rescan"))
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(HomeSpec.textPrimary)
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("discover.category.nearby.rescan")
                }
            }
        }
        .listRowSeparator(.hidden)
        .listSectionSeparator(.hidden)
    }

    private var isInlineCategoryScanning: Bool {
        switch device {
        case .metalioEInk: return metalioLanDiscovery.scanning
        case .androidTV: return tvScanning
        case .xiaozhiLink: return bleStore.scanning
        default: return false
        }
    }

    private var filteredMetalioLANCandidates: [LANDeviceCandidate] {
        let activeNormalized = BotDeviceConnectCardBuilder.normalizedLANHost(from: metalioModel.activeHost)
        return metalioLanDiscovery.candidates
            .filter { candidate in
                let host = candidate.url.host?.lowercased() ?? ""
                let name = candidate.name.lowercased()
                let isMetalio = host.hasPrefix("metalio") || host.contains("metalio") || name.contains("metalio")
                guard isMetalio else { return false }
                if let activeNormalized,
                   let candNorm = BotDeviceConnectCardBuilder.normalizedLANHost(from: host),
                   candNorm == activeNormalized {
                    return false
                }
                return true
            }
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    /// Seed for the manual sheet: the bound/last Metalio host when there is one,
    /// otherwise the `metalio-` prefix so only the suffix has to be typed.
    private var metalioManualPrefill: String {
        let last = metalioModel.lastHost.trimmingCharacters(in: .whitespacesAndNewlines)
        return last.isEmpty ? "metalio-" : last
    }

    /// 「附近的设备」with no candidate. The discovery's own status is shown —
    /// a local-network permission denial or a browser error must not read as a
    /// generic "no devices" — with the Settings shortcut when that is the cause.
    @ViewBuilder
    private var metalioEmptyState: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                if metalioLanDiscovery.scanning {
                    ProgressView().controlSize(.small)
                    Text(NativeText("正在搜索同一局域网设备…", "Searching devices on this Wi-Fi…"))
                        .font(.system(size: 14))
                        .foregroundStyle(HomeSpec.textSecondary)
                } else {
                    Text(metalioLanDiscovery.status)
                        .font(.system(size: 14))
                        .foregroundStyle(metalioEmptyStatusStyle)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            if metalioLanDiscovery.permissionDenied {
                Button {
                    openLocalNetworkSettings()
                } label: {
                    Text(NativeText("去系统设置开启本地网络", "Open Settings › Local Network"))
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                        .padding(.horizontal, 14)
                        .frame(height: 32)
                        .background(HomeSpec.primaryButton, in: Capsule())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("discover.metalio.openLocalNetworkSettings")
            }
            #if DEBUG
            if !metalioLanDiscovery.scanning {
                Text(metalioLanDiscovery.diagnosticSummary)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(HomeSpec.textPlaceholder)
                    .accessibilityIdentifier("discover.metalio.diagnosticSummary")
            }
            #endif
        }
        .padding(.vertical, 4)
    }

    private var metalioEmptyStatusStyle: Color {
        metalioLanDiscovery.permissionDenied ? HomeSpec.textPrimary : HomeSpec.textSecondary
    }

    private func openLocalNetworkSettings() {
        DebugTelemetry.action("metalio_lan", "open_local_network_settings")
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        UIApplication.shared.open(url)
    }

    @ViewBuilder
    private var metalioInlineNearbyRows: some View {
        let candidates = filteredMetalioLANCandidates
        if candidates.isEmpty {
            metalioEmptyState
        } else {
            ForEach(candidates) { candidate in
                let urlString = candidate.url.absoluteString
                let enrolled = metalioModel.hasEnrolledCredentials(forURL: urlString)
                let host = candidate.url.host ?? ""
                let port = candidate.url.port ?? 443
                let busy = metalioModel.connecting || metalioModel.isPairing

                HStack(spacing: 12) {
                    Image(systemName: enrolled ? "lock.shield.fill" : "rectangle.portrait")
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(enrolled ? HomeSpec.success : HomeSpec.textPrimary)
                        .frame(width: 34, height: 34)
                        .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                    VStack(alignment: .leading, spacing: 2) {
                        Text(candidate.name)
                            .font(.system(size: HomeSpec.bodySize, weight: .medium))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .lineLimit(1)
                        Text(port == 443 ? host : "\(host):\(port)")
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .lineLimit(1)
                    }

                    Spacer(minLength: 8)

                    if enrolled {
                        Button {
                            Task {
                                let startedAt = Date()
                                DebugTelemetry.action("metalio_lan", "one_tap_connect", fields: [
                                    "host": host, "port": port, "enrolled": true,
                                ])
                                do {
                                    let snap = try await metalioModel.connectEnrolledOpenDevice(urlString: urlString)
                                    DebugTelemetry.result("metalio_lan", "one_tap_connect", ok: true,
                                                          durationMs: DebugTelemetry.ms(since: startedAt),
                                                          fields: ["host": host, "port": port])
                                    let label = metalioModel.openDeviceMeta?.title
                                    let deviceID = metalioModel.openDeviceMeta?.deviceId
                                    if let botID = await DeviceBotRegistry.shared.ensureMetalioBot(
                                        host: snap.host,
                                        deviceID: deviceID,
                                        label: label
                                    ) {
                                        discovery.refreshConnectedDevices()
                                        refreshNonce &+= 1
                                        await ChatModel.shared.botRuntime?.rosterModel.select(botID)
                                        onCloseSheet?()
                                    }
                                } catch {
                                    DebugTelemetry.result("metalio_lan", "one_tap_connect", ok: false,
                                                          durationMs: DebugTelemetry.ms(since: startedAt),
                                                          error: error.localizedDescription,
                                                          fields: ["host": host, "port": port])
                                    refreshNonce &+= 1
                                }
                            }
                        } label: {
                            Text(NativeText("一键连接", "Connect"))
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(HomeSpec.primaryButtonInk)
                                .padding(.horizontal, 14)
                                .frame(height: 32)
                                .background(HomeSpec.primaryButton, in: Capsule())
                        }
                        .buttonStyle(.plain)
                        .disabled(busy)
                        .accessibilityIdentifier("discover.metalio.nearby.oneTap.\(host)")
                    } else {
                        Button {
                            Task {
                                let startedAt = Date()
                                DebugTelemetry.action("metalio_lan", "pair_tap", fields: [
                                    "host": host, "port": port, "name": candidate.name,
                                ])
                                let ok = await metalioModel.startLanPairing(
                                    host: host,
                                    port: port,
                                    onConnected: onCloseSheet
                                )
                                DebugTelemetry.result("metalio_lan", "pair_tap", ok: ok,
                                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                                      error: ok ? nil : metalioModel.errorText,
                                                      fields: ["host": host, "port": port])
                                if ok {
                                    refreshNonce &+= 1
                                }
                            }
                        } label: {
                            Text(NativeText("配对连接", "Pair"))
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(HomeSpec.primaryButtonInk)
                                .padding(.horizontal, 14)
                                .frame(height: 32)
                                .background(HomeSpec.primaryButton, in: Capsule())
                        }
                        .buttonStyle(.plain)
                        .disabled(busy || host.isEmpty)
                        .accessibilityIdentifier("discover.metalio.nearby.pair.\(host)")
                    }
                }
                .padding(.vertical, 4)
            }
        }
        if !metalioModel.errorText.isEmpty {
            Text(metalioModel.errorText)
                .font(.system(size: 12.5))
                .foregroundStyle(.red)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    @ViewBuilder
    private var androidTVInlineNearbyRows: some View {
        if nearbyTVCandidates.isEmpty {
            inlineNearbyStatusRow(
                scanning: tvScanning,
                scanningText: NativeText("正在搜索同一局域网设备…", "Searching devices on this Wi-Fi…"),
                emptyText: NativeText("未发现附近设备", "No nearby devices found")
            )
        } else {
            ForEach(nearbyTVCandidates, id: \.id) { candidate in
                let phase = discovery.connectStates[candidate.id] ?? .idle
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 12) {
                        Image(systemName: "tv")
                            .font(.system(size: 16, weight: .medium))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .frame(width: 34, height: 34)
                            .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        VStack(alignment: .leading, spacing: 2) {
                            Text(candidate.name)
                                .font(.system(size: HomeSpec.bodySize, weight: .medium))
                                .foregroundStyle(HomeSpec.textPrimary)
                                .lineLimit(1)
                            if let addr = candidate.address {
                                Text("\(addr):\(candidate.port ?? 5555)")
                                    .font(.system(size: 12, design: .monospaced))
                                    .foregroundStyle(HomeSpec.textSecondary)
                                    .lineLimit(1)
                            }
                        }
                        Spacer(minLength: 8)
                        switch phase {
                        case .connected(let botID):
                            if let botID {
                                Button {
                                    BotProductionHub.shared.beginSelect(botID, deferHydrationForDrawerClose: false)
                                    onCloseSheet?()
                                } label: {
                                    Text(NativeText("去对话", "Chat"))
                                        .font(.system(size: 13, weight: .semibold))
                                        .foregroundStyle(HomeSpec.textPrimary)
                                        .padding(.horizontal, 14)
                                        .frame(height: 32)
                                        .background(HomeSpec.userBubble, in: Capsule())
                                }
                                .buttonStyle(.plain)
                            } else {
                                Text(NativeText("已连接", "Connected"))
                                    .font(.system(size: 12, weight: .semibold))
                                    .foregroundStyle(HomeSpec.success)
                            }
                        case .connecting:
                            ProgressView().controlSize(.small)
                        case .idle, .failed:
                            Button {
                                discovery.connect(candidate: candidate)
                                refreshNonce &+= 1
                            } label: {
                                Text(NativeText("连接", "Connect"))
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundStyle(HomeSpec.primaryButtonInk)
                                    .padding(.horizontal, 14)
                                    .frame(height: 32)
                                    .background(HomeSpec.primaryButton, in: Capsule())
                            }
                            .buttonStyle(.plain)
                            .accessibilityIdentifier("discover.tv.nearby.connect.\(candidate.id)")
                        }
                    }
                    if case .connecting(let note) = phase {
                        Text(note)
                            .font(.system(size: 12))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .padding(.leading, 46)
                    } else if case .failed(let message) = phase {
                        Text(message)
                            .font(.system(size: 12))
                            .foregroundStyle(NativeParityTokens.error)
                            .padding(.leading, 46)
                    }
                }
                .padding(.vertical, 4)
            }
        }
    }

    @ViewBuilder
    private func xiaozhiInlineNearbyRows(boundUnits: [BoundHardwareUnit]) -> some View {
        let onlineNames = Set(boundUnits.filter(\.isOnline).compactMap { $0.boardName?.lowercased() })
        let candidates = bleStore.devices
            .filter { dev in
                TonoLinkPhoneControlSection.applies(to: dev.name)
                    && dev.state == "未连接"
                    && !onlineNames.contains(dev.name.lowercased())
            }
            .sorted { $0.rssi > $1.rssi }

        if candidates.isEmpty {
            inlineNearbyStatusRow(
                scanning: bleStore.scanning,
                scanningText: NativeText("正在搜索附近蓝牙设备…", "Searching nearby Bluetooth devices…"),
                emptyText: NativeText("未发现附近设备", "No nearby devices found")
            )
        } else {
            ForEach(candidates) { dev in
                let isBusy = connectingBLEID == dev.id || xiaozhiConnecting
                HStack(spacing: 12) {
                    Image(systemName: "waveform.circle")
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .frame(width: 34, height: 34)
                        .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    Text(dev.name)
                        .font(.system(size: HomeSpec.bodySize, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                    Spacer(minLength: 8)
                    if connectingBLEID == dev.id {
                        ProgressView().controlSize(.small)
                    } else {
                        Button {
                            connectInlineXiaozhiBoard(dev)
                        } label: {
                            Text(NativeText("连接", "Connect"))
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(HomeSpec.primaryButtonInk)
                                .padding(.horizontal, 14)
                                .frame(height: 32)
                                .background(HomeSpec.primaryButton, in: Capsule())
                        }
                        .buttonStyle(.plain)
                        .disabled(isBusy)
                        .accessibilityIdentifier("discover.xiaozhi.nearby.connect.\(dev.name)")
                    }
                }
                .padding(.vertical, 4)
            }
        }
        if !xiaozhiInlineError.isEmpty {
            Text(xiaozhiInlineError)
                .font(.system(size: 12.5))
                .foregroundStyle(.red)
                .fixedSize(horizontal: false, vertical: true)
        } else if let alertMessage = BluetoothDevicesPage.statusAlertMessage(bleStore.status) {
            Text(alertMessage)
                .font(.system(size: 12.5))
                .foregroundStyle(.orange)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private func inlineNearbyStatusRow(scanning: Bool, scanningText: String, emptyText: String) -> some View {
        HStack(spacing: 8) {
            if scanning {
                ProgressView().controlSize(.small)
                Text(scanningText)
                    .font(.system(size: 14))
                    .foregroundStyle(HomeSpec.textSecondary)
            } else {
                Text(emptyText)
                    .font(.system(size: 14))
                    .foregroundStyle(HomeSpec.textSecondary)
            }
        }
        .padding(.vertical, 6)
    }

    private func compactMultiHardwareFooterSection(hasBoundUnits: Bool) -> some View {
        Section {
            if device == .metalioEInk {
                Button {
                    // Same page, same sheet: no second Metalio page is pushed.
                    showMetalioManualSheet = true
                    DebugTelemetry.action("metalio_lan", "manual_entry_tap", fields: [
                        "source": "discover_guide",
                        "candidates": metalioLanDiscovery.candidates.count,
                        "permission_denied": metalioLanDiscovery.permissionDenied,
                    ])
                } label: {
                    SettingsRowLabel(
                        title: NativeText("手动输入地址", "Enter address manually"),
                        icon: "keyboard"
                    )
                }
                .accessibilityIdentifier("discover.metalio.manualFallback")
            } else if device == .androidTV {
                Button {
                    openPrimaryDestination = true
                } label: {
                    SettingsRowLabel(
                        title: NativeText("手动输入 IP / 端口", "Enter IP / port manually"),
                        icon: "keyboard"
                    )
                }
                .accessibilityIdentifier("discover.tv.manualFallback")
            } else if device == .xiaozhiLink && hasBoundUnits {
                Button {
                    openPrimaryDestination = true
                } label: {
                    SettingsRowLabel(
                        title: NativeText("蓝牙与控制设置", "Bluetooth & device controls"),
                        icon: device.icon
                    )
                }
            }

            DisclosureGroup(isExpanded: $guideExpanded) {
                VStack(alignment: .leading, spacing: 12) {
                    ForEach(device.guideSteps) { step in
                        stepRow(step)
                    }
                }
                .padding(.top, 6)
            } label: {
                Text(NativeText("查看接入指引", "View setup guide"))
                    .font(.system(size: 15))
                    .foregroundStyle(HomeSpec.textSecondary)
            }
        }
    }

    private func startInlineCategoryScan() {
        switch device {
        case .metalioEInk:
            metalioLanDiscovery.start()
            DebugTelemetry.action("metalio_lan", "scan_start", fields: [
                "bound_units": boundHardwareUnits.count,
                "already_scanning": metalioLanDiscovery.scanning,
            ])
        case .androidTV:
            tvScanTask?.cancel()
            tvScanning = true
            tvScanTask = Task { @MainActor in
                let snapshot = await discovery.performLiveScan(
                    request: BotDeviceDiscoveryRequest(
                        query: nil,
                        categories: [.tv],
                        timeoutMilliseconds: 4_500
                    )
                )
                guard !Task.isCancelled else { return }
                let merged = BotDeviceConnectCardBuilder.merge(
                    connected: snapshot.connected,
                    candidates: snapshot.candidates,
                    query: nil
                )
                nearbyTVCandidates = merged.candidates
                tvScanning = false
            }
        case .xiaozhiLink:
            bleStore.scan()
        default:
            break
        }
    }

    private func stopInlineCategoryScan() {
        switch device {
        case .metalioEInk:
            DebugTelemetry.action("metalio_lan", "scan_stop", fields: [
                "candidates": metalioLanDiscovery.candidates.count,
                "permission_denied": metalioLanDiscovery.permissionDenied,
                "summary": metalioLanDiscovery.diagnosticSummary,
            ])
            metalioLanDiscovery.stop()
            metalioModel.cancelLanPairing()
        case .androidTV:
            tvScanTask?.cancel()
            tvScanTask = nil
            tvScanning = false
        case .xiaozhiLink:
            bleStore.stopScan()
        default:
            break
        }
    }

    private func connectInlineXiaozhiBoard(_ dev: BLEDeviceStore.Device) {
        guard !xiaozhiConnecting else { return }
        xiaozhiConnectTask?.cancel()
        xiaozhiInlineError = ""
        xiaozhiConnecting = true
        connectingBLEID = dev.id
        xiaozhiConnectTask = Task { @MainActor in
            defer {
                bleStore.stopScan()
                xiaozhiConnecting = false
                connectingBLEID = nil
                xiaozhiConnectTask = nil
            }
            bleStore.stopScan()
            bleStore.connect(dev.id)
            for _ in 0..<32 {
                if Task.isCancelled { return }
                if let matched = bleStore.devices.first(where: { $0.id == dev.id && $0.state == "已连接" }) {
                    TonoLinkVoiceHost.shared.connectToBoard(peripheralID: matched.id, name: matched.name)
                    if let botID = await DeviceBotRegistry.shared.ensureBoardBot(name: matched.name) {
                        discovery.refreshConnectedDevices()
                        refreshNonce &+= 1
                        try? await ChatModel.shared.botRuntime?.rosterModel.select(botID)
                        onCloseSheet?()
                    }
                    return
                }
                if let alertMessage = BluetoothDevicesPage.statusAlertMessage(bleStore.status) {
                    xiaozhiInlineError = alertMessage
                    return
                }
                try? await Task.sleep(for: .milliseconds(250))
            }
            if !Task.isCancelled {
                xiaozhiInlineError = NativeText(
                    "连接小智 Link 超时，请确认设备已通电并靠近手机后重试。",
                    "Connection to XiaoZhi Link timed out. Make sure it is powered on and nearby."
                )
            }
        }
    }

    // MARK: - Per-Device Bound Unit Rows (1 Hardware Device <-> 1 Dedicated Bot)

    private var boundHardwareUnits: [BoundHardwareUnit] {
        let registry = DeviceBotRegistry.shared
        let rosterBots = ChatModel.shared.botRuntime?.rosterModel.bots ?? []
        let rosterNameByID = Dictionary(uniqueKeysWithValues: rosterBots.map { ($0.id, $0.name) })

        switch device {
        case .xiaozhiLink:
            var units: [BoundHardwareUnit] = []
            var seenBoards = Set<String>()
            var seenBots = Set<String>()
            let voiceBoard = TonoLinkVoiceHost.shared.activeBoardName

            for botID in registry.allTonoLinkBotIDs() {
                guard seenBots.insert(botID).inserted else { continue }
                let linkedDev = registry.device(forBot: botID)
                let resolvedBoard = registry.boardName(forBot: botID) ?? linkedDev?.name
                let bleMatch = linkedDev ?? resolvedBoard.flatMap { name in
                    bleStore.devices.first { $0.name.caseInsensitiveCompare(name) == .orderedSame }
                }
                let displayBoard = bleMatch?.name ?? resolvedBoard ?? NativeText("小智Link", "XiaoZhi Link")
                let botName = rosterNameByID[botID] ?? DeviceBotText.boardName(bleName: displayBoard)
                let isOnline = (bleMatch?.state == "已连接")
                    || (voiceBoard != nil && voiceBoard!.caseInsensitiveCompare(displayBoard) == .orderedSame)
                seenBoards.insert(displayBoard.lowercased())
                units.append(
                    BoundHardwareUnit(
                        id: "xiaozhi-bot:\(botID)",
                        botID: botID,
                        displayTitle: botName,
                        hardwareDetail: displayBoard,
                        isOnline: isOnline,
                        blePeripheralID: bleMatch?.id,
                        boardName: displayBoard,
                        tvHost: nil,
                        tvPort: nil,
                        tvSerial: nil,
                        hardwareDeviceID: nil
                    )
                )
            }

            // Include any known BLE board whose Bot hasn't materialized yet.
            for dev in bleStore.devices where TonoLinkPhoneControlSection.applies(to: dev.name) {
                guard !seenBoards.contains(dev.name.lowercased()) else { continue }
                seenBoards.insert(dev.name.lowercased())
                let botID = registry.tonoLinkBotID(forBoardName: dev.name)
                let botName = botID.flatMap { rosterNameByID[$0] } ?? DeviceBotText.boardName(bleName: dev.name)
                let isOnline = dev.state == "已连接"
                    || (voiceBoard != nil && voiceBoard!.caseInsensitiveCompare(dev.name) == .orderedSame)
                units.append(
                    BoundHardwareUnit(
                        id: "xiaozhi-ble:\(dev.id.uuidString)",
                        botID: botID,
                        displayTitle: botName,
                        hardwareDetail: dev.name,
                        isOnline: isOnline,
                        blePeripheralID: dev.id,
                        boardName: dev.name,
                        tvHost: nil,
                        tvPort: nil,
                        tvSerial: nil,
                        hardwareDeviceID: nil
                    )
                )
            }
            return units

        case .androidTV:
            var units: [BoundHardwareUnit] = []
            var seenBots = Set<String>()
            var seenEndpoints = Set<String>()
            let records = TVDeviceDirectory.shared.records()

            for botID in registry.allAndroidTVBotIDs() {
                guard seenBots.insert(botID).inserted else { continue }
                let endpoint = registry.androidTVEndpoint(forBot: botID)
                let devID = registry.androidTVDeviceID(forBot: botID)
                let matchingRecord = records.first { rec in
                    if let devID {
                        let key = DeviceBotKey.androidTVPrefix + devID
                        if DeviceBotKey.androidTV(deviceID: rec.serial) == key
                            || DeviceBotKey.androidTV(deviceID: "\(rec.host):\(rec.port)") == key {
                            return true
                        }
                    }
                    if let endpoint, rec.host == endpoint.host && rec.port == endpoint.port {
                        return true
                    }
                    return false
                }
                let host = endpoint?.host ?? matchingRecord?.host
                let port = endpoint?.port ?? matchingRecord?.port
                if let host, let port {
                    seenEndpoints.insert("\(host):\(port)")
                }
                let isActive = host != nil && adbConfig.enabled && adbConfig.host == host && adbConfig.port == (port ?? 5555)
                let fallbackLabel = matchingRecord?.model.trimmingCharacters(in: .whitespacesAndNewlines)
                let botName = rosterNameByID[botID]
                    ?? DeviceBotText.androidTVName(deviceLabel: (fallbackLabel?.isEmpty == false) ? fallbackLabel : host)
                let safeDevID = devID.flatMap { UUID(uuidString: $0) == nil ? $0 : nil }
                let detail = host.map { "\($0):\(port ?? 5555)" } ?? (safeDevID ?? "Android TV")
                units.append(
                    BoundHardwareUnit(
                        id: "tv-bot:\(botID)",
                        botID: botID,
                        displayTitle: botName,
                        hardwareDetail: detail,
                        isOnline: isActive,
                        blePeripheralID: nil,
                        boardName: nil,
                        tvHost: host,
                        tvPort: port,
                        tvSerial: matchingRecord?.serial,
                        hardwareDeviceID: nil
                    )
                )
            }

            if !adbConfig.host.isEmpty && !seenEndpoints.contains("\(adbConfig.host):\(adbConfig.port)") {
                let matchingRecord = records.first { $0.host == adbConfig.host && $0.port == adbConfig.port }
                let label = (matchingRecord?.model.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false)
                    ? matchingRecord?.model : adbConfig.host
                units.append(
                    BoundHardwareUnit(
                        id: "tv-cfg:\(adbConfig.host):\(adbConfig.port)",
                        botID: nil,
                        displayTitle: DeviceBotText.androidTVName(deviceLabel: label),
                        hardwareDetail: "\(adbConfig.host):\(adbConfig.port)",
                        isOnline: adbConfig.enabled,
                        blePeripheralID: nil,
                        boardName: nil,
                        tvHost: adbConfig.host,
                        tvPort: adbConfig.port,
                        tvSerial: matchingRecord?.serial,
                        hardwareDeviceID: nil
                    )
                )
            }
            return units

        case .metalioEInk:
            var units: [BoundHardwareUnit] = []
            var seenBots = Set<String>()
            let metalio = MetalioTransferModel.shared
            let botIDs = registry.allMetalioBotIDs()
            for botID in botIDs {
                guard seenBots.insert(botID).inserted else { continue }
                let devID = registry.metalioDeviceID(forBot: botID)
                let resolvedHost = metalio.displayHost(forDeviceID: devID)
                let resolvedEndpoint = metalio.endpointURL(forDeviceID: devID)
                    ?? (metalio.lastHost.isEmpty ? nil : metalio.lastHost)
                let isOnline = metalio.isDeviceOnline(deviceID: devID, totalMetalioBots: botIDs.count)
                let fallbackLabel = resolvedHost == "Metalio E-Ink 4 Plus" ? nil : resolvedHost
                let botName = rosterNameByID[botID] ?? DeviceBotText.metalioName(deviceLabel: fallbackLabel)
                units.append(
                    BoundHardwareUnit(
                        id: "metalio-bot:\(botID)",
                        botID: botID,
                        displayTitle: botName,
                        hardwareDetail: resolvedHost,
                        isOnline: isOnline,
                        blePeripheralID: nil,
                        boardName: nil,
                        tvHost: resolvedEndpoint,
                        tvPort: nil,
                        tvSerial: nil,
                        hardwareDeviceID: devID
                    )
                )
            }
            return units

        default:
            return []
        }
    }

    private func boundUnitRow(_ unit: BoundHardwareUnit) -> some View {
        let isReconnecting = reconnectingUnitID == unit.id
        return VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .center, spacing: 12) {
                DiscoverDeviceIcon(device: device, size: 42)
                VStack(alignment: .leading, spacing: 3) {
                    Text(verbatim: unit.displayTitle)
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                    HStack(spacing: 6) {
                        Circle()
                            .fill(unit.isOnline ? HomeSpec.success : .orange)
                            .frame(width: 7, height: 7)
                        Text(verbatim: "\(unit.hardwareDetail) · \(unit.isOnline ? NativeText("已连接", "Connected") : NativeText("已离线", "Offline"))")
                            .font(.system(size: 13))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .lineLimit(1)
                    }
                }
                Spacer(minLength: 4)
            }

            HStack(spacing: 8) {
                if let botID = unit.botID {
                    Button {
                        Task {
                            try? await ChatModel.shared.botRuntime?.rosterModel.select(botID)
                            onCloseSheet?()
                        }
                    } label: {
                        Text(NativeText("打开对话", "Open chat"))
                            .font(.system(size: 13.5, weight: .semibold))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 8)
                            .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 10))
                            .foregroundStyle(HomeSpec.textPrimary)
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("discover.bound.openChat.\(unit.id)")
                }

                if device == .metalioEInk && unit.isOnline {
                    Button {
                        metalioModel.disconnect(clearingSavedHost: false)
                        unitErrors.removeValue(forKey: unit.id)
                        refreshNonce &+= 1
                    } label: {
                        Text(NativeText("断开", "Disconnect"))
                            .font(.system(size: 13.5, weight: .semibold))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 8)
                            .background(Color.orange.opacity(0.12), in: RoundedRectangle(cornerRadius: 10))
                            .foregroundStyle(.orange)
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("discover.bound.disconnect.\(unit.id)")
                }

                if !unit.isOnline {
                    Button {
                        reconnectBoundUnit(unit)
                    } label: {
                        HStack(spacing: 5) {
                            if isReconnecting {
                                ProgressView().controlSize(.mini).tint(HomeSpec.primaryButtonInk)
                            }
                            Text(isReconnecting
                                 ? NativeText("正在重新连接…", "Reconnecting…")
                                 : NativeText("重新连接", "Reconnect"))
                                .font(.system(size: 13.5, weight: .semibold))
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                        .background(HomeSpec.primaryButton, in: RoundedRectangle(cornerRadius: 10))
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                    }
                    .buttonStyle(.plain)
                    .disabled(isReconnecting || xiaozhiConnecting)
                    .accessibilityIdentifier("discover.bound.reconnect.\(unit.id)")
                }

                if device == .androidTV, let host = unit.tvHost {
                    Button {
                        tvRemoteTarget = (host, unit.tvPort ?? 5555)
                        showTVMotionController = true
                    } label: {
                        Image(systemName: "appletvremote.gen4.fill")
                            .font(.system(size: 14, weight: .semibold))
                            .frame(width: 36, height: 34)
                            .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 10))
                            .foregroundStyle(.orange)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(NativeText("电视遥控", "TV Remote"))
                }

                Button(role: .destructive) {
                    pendingDeleteUnit = unit
                } label: {
                    Image(systemName: "trash")
                        .font(.system(size: 13.5, weight: .semibold))
                        .frame(width: 36, height: 34)
                        .background(Color.red.opacity(0.10), in: RoundedRectangle(cornerRadius: 10))
                        .foregroundStyle(.red)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(NativeText("删除设备", "Delete device"))
                .accessibilityIdentifier("discover.bound.delete.\(unit.id)")
            }

            if let err = unitErrors[unit.id], !err.isEmpty {
                Text(err)
                    .font(.system(size: 12.5))
                    .foregroundStyle(.red)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.vertical, 6)
    }

    // MARK: - Fresh Connect & Targeted Reconnect Actions

    /// Fresh new connection for Discover › XiaoZhi Link: excludes already-bound boards so adding a
    /// 2nd/3rd board always connects the new unit and mints its own Bot.
    private func startXiaozhiConnectNewDevice() {
        guard !xiaozhiConnecting else { return }
        xiaozhiConnectTask?.cancel()
        xiaozhiInlineError = ""
        xiaozhiConnecting = true
        let alreadyBoundNames = Set(
            DeviceBotRegistry.shared.allTonoLinkBotIDs()
                .compactMap { DeviceBotRegistry.shared.boardName(forBot: $0)?.lowercased() }
        )
        xiaozhiConnectTask = Task { @MainActor in
            defer {
                bleStore.stopScan()
                xiaozhiConnecting = false
                xiaozhiConnectTask = nil
            }
            bleStore.scan()
            var connectingBoardID: UUID?
            let maxAttempts = 32 // 8-second hard timeout
            for _ in 0..<maxAttempts {
                if Task.isCancelled { return }
                if let newConnected = bleStore.devices.first(where: {
                    $0.state == "已连接"
                        && TonoLinkPhoneControlSection.applies(to: $0.name)
                        && !alreadyBoundNames.contains($0.name.lowercased())
                }) {
                    bleStore.stopScan()
                    TonoLinkVoiceHost.shared.connectToBoard(peripheralID: newConnected.id, name: newConnected.name)
                    if let botID = await DeviceBotRegistry.shared.ensureBoardBot(name: newConnected.name) {
                        refreshNonce &+= 1
                        try? await ChatModel.shared.botRuntime?.rosterModel.select(botID)
                        onCloseSheet?()
                    }
                    return
                }
                if let targetID = connectingBoardID,
                   let connected = bleStore.devices.first(where: { $0.id == targetID && $0.state == "已连接" }) {
                    bleStore.stopScan()
                    TonoLinkVoiceHost.shared.connectToBoard(peripheralID: connected.id, name: connected.name)
                    if let botID = await DeviceBotRegistry.shared.ensureBoardBot(name: connected.name) {
                        refreshNonce &+= 1
                        try? await ChatModel.shared.botRuntime?.rosterModel.select(botID)
                        onCloseSheet?()
                    }
                    return
                }
                if alreadyBoundNames.isEmpty,
                   let voiceBoard = TonoLinkVoiceHost.shared.activeBoardName {
                    bleStore.stopScan()
                    if let botID = await DeviceBotRegistry.shared.ensureBoardBot(name: voiceBoard) {
                        refreshNonce &+= 1
                        try? await ChatModel.shared.botRuntime?.rosterModel.select(botID)
                        onCloseSheet?()
                    }
                    return
                }
                if let alertMessage = BluetoothDevicesPage.statusAlertMessage(bleStore.status) {
                    xiaozhiInlineError = alertMessage
                    return
                }
                if connectingBoardID == nil {
                    let candidates = bleStore.devices
                        .filter {
                            TonoLinkPhoneControlSection.applies(to: $0.name)
                                && !alreadyBoundNames.contains($0.name.lowercased())
                                && !BluetoothDevicesPage.isUnavailableState($0.state)
                        }
                        .sorted { $0.rssi > $1.rssi }
                    if let board = candidates.first, board.state == "未连接" {
                        connectingBoardID = board.id
                        bleStore.stopScan()
                        bleStore.connect(board.id)
                    }
                }
                try? await Task.sleep(for: .milliseconds(250))
            }
            if !Task.isCancelled {
                xiaozhiInlineError = connectingBoardID == nil
                    ? (alreadyBoundNames.isEmpty
                        ? NativeText("连接超时（8 秒），未找到可连接的小智 Link，请确认设备已通电并靠近手机后重试。",
                                     "Timed out (8s). Make sure XiaoZhi Link is powered on and nearby, then try again.")
                        : NativeText("连接超时（8 秒），未找到新的小智 Link，请确认新设备已通电并靠近手机后重试。",
                                     "Timed out (8s). Make sure the new XiaoZhi Link is powered on and nearby, then try again."))
                    : NativeText("连接小智 Link 超时（8 秒），请确认设备处于可连接状态后重试。",
                                 "Connection to XiaoZhi Link timed out (8s). Check the device and try again.")
            }
        }
    }

    /// Reconnects ONLY the specific bound device represented by `unit` (never grabs another board).
    private func reconnectBoundUnit(_ unit: BoundHardwareUnit) {
        unitReconnectTask?.cancel()
        unitErrors[unit.id] = nil
        reconnectingUnitID = unit.id

        switch device {
        case .xiaozhiLink:
            let targetPeripheralID = unit.blePeripheralID
            let targetName = unit.boardName
            unitReconnectTask = Task { @MainActor in
                defer {
                    bleStore.stopScan()
                    if reconnectingUnitID == unit.id { reconnectingUnitID = nil }
                    unitReconnectTask = nil
                }
                if let id = targetPeripheralID,
                   let dev = bleStore.devices.first(where: { $0.id == id }),
                   dev.state == "未连接" {
                    bleStore.connect(id)
                } else {
                    bleStore.scan()
                }
                var attempted = targetPeripheralID != nil
                for _ in 0..<32 {
                    if Task.isCancelled { return }
                    let matched = bleStore.devices.first { dev in
                        if let id = targetPeripheralID, dev.id == id { return true }
                        if let targetName, dev.name.caseInsensitiveCompare(targetName) == .orderedSame { return true }
                        return false
                    }
                    let voiceMatched = targetName != nil
                        && TonoLinkVoiceHost.shared.activeBoardName?.caseInsensitiveCompare(targetName!) == .orderedSame
                    if matched?.state == "已连接" || voiceMatched {
                        bleStore.stopScan()
                        let name = matched?.name ?? targetName ?? ""
                        if !name.isEmpty {
                            TonoLinkVoiceHost.shared.connectToBoard(
                                peripheralID: matched?.id ?? targetPeripheralID,
                                name: name
                            )
                            _ = await DeviceBotRegistry.shared.ensureBoardBot(name: name)
                        }
                        refreshNonce &+= 1
                        return
                    }
                    if let alertMessage = BluetoothDevicesPage.statusAlertMessage(bleStore.status) {
                        unitErrors[unit.id] = alertMessage
                        return
                    }
                    if !attempted, let matched, matched.state == "未连接", !BluetoothDevicesPage.isUnavailableState(matched.state) {
                        attempted = true
                        bleStore.connect(matched.id)
                    }
                    try? await Task.sleep(for: .milliseconds(250))
                }
                if !Task.isCancelled {
                    unitErrors[unit.id] = NativeText(
                        "未能连接到小智 Link，请确认设备已通电并靠近手机后重试。",
                        "Unable to connect to XiaoZhi Link. Make sure it is powered on and nearby, then try again."
                    )
                }
            }

        case .androidTV:
            guard let host = unit.tvHost else {
                reconnectingUnitID = nil
                openPrimaryDestination = true
                return
            }
            let port = unit.tvPort ?? 5555
            unitReconnectTask = Task { @MainActor in
                defer {
                    if reconnectingUnitID == unit.id { reconnectingUnitID = nil }
                    unitReconnectTask = nil
                }
                do {
                    let config = ADBConfiguration(enabled: true, host: host, port: port)
                    _ = try await ADBMCPServer.shared.checkConnection(config)
                    try await ADBMCPServer.shared.configure(config)
                    adbConfig = config
                    refreshNonce &+= 1
                } catch {
                    unitErrors[unit.id] = error.localizedDescription
                }
            }

        case .metalioEInk:
            unitReconnectTask = Task { @MainActor in
                defer {
                    if reconnectingUnitID == unit.id { reconnectingUnitID = nil }
                    unitReconnectTask = nil
                }
                let outcome = await MetalioTransferModel.shared.connect(
                    deviceID: unit.hardwareDeviceID,
                    fallbackHost: unit.tvHost
                )
                refreshNonce &+= 1
                switch outcome {
                case .success:
                    unitErrors.removeValue(forKey: unit.id)
                    DebugTelemetry.result("metalio_lan", "reconnect_unit", ok: true)
                    DeviceDiscoveryCoordinator.shared.refreshConnectedDevices()
                case .failure(let err):
                    unitErrors[unit.id] = err.message
                    DebugTelemetry.result("metalio_lan", "reconnect_unit", ok: false,
                                          error: err.message, fields: ["kind": "\(err.kind)"])
                    if err.kind == .unauthorized || err.kind == .tlsPinMismatch {
                        // A refused credential or a changed pin needs a new pairing
                        // turn; that is the in-place sheet, not another page.
                        if device == .metalioEInk { showMetalioManualSheet = true }
                        else { openPrimaryDestination = true }
                    }
                }
            }

        default:
            reconnectingUnitID = nil
        }
    }

    /// Deletes ONLY the single bound device and its own dedicated Bot — never touches siblings.
    private func deleteSingleBoundUnit(_ unit: BoundHardwareUnit) async {
        let registry = DeviceBotRegistry.shared
        switch device {
        case .xiaozhiLink:
            if let botID = unit.botID {
                await registry.unbindAndDeleteBot(botID)
            }
            if let boardName = unit.boardName {
                registry.boardDisconnected(name: boardName)
                if let key = DeviceBotKey.tonolink(bleName: boardName) {
                    registry.unbindDeviceKey(key)
                }
            }
            if let id = unit.blePeripheralID {
                bleStore.forgetAndDisconnect(id)
            } else if let boardName = unit.boardName {
                for dev in bleStore.devices where dev.name.caseInsensitiveCompare(boardName) == .orderedSame {
                    bleStore.forgetAndDisconnect(dev.id)
                }
            }
            refreshNonce &+= 1

        case .androidTV:
            if let botID = unit.botID {
                await registry.unbindAndDeleteBot(botID)
            }
            if let serial = unit.tvSerial, !serial.isEmpty {
                TVDeviceDirectory.shared.forget(serial: serial)
            }
            if let host = unit.tvHost, adbConfig.host == host && adbConfig.port == (unit.tvPort ?? 5555) {
                if let nextBot = registry.allAndroidTVBotIDs().first,
                   let nextEndpoint = registry.androidTVEndpoint(forBot: nextBot) {
                    let nextConfig = ADBConfiguration(enabled: true, host: nextEndpoint.host, port: nextEndpoint.port)
                    try? ADBSettings.shared.save(nextConfig)
                    adbConfig = nextConfig
                } else {
                    let cleared = ADBConfiguration(enabled: false, host: "", port: 5555)
                    try? ADBSettings.shared.save(cleared)
                    adbConfig = cleared
                }
            }
            refreshNonce &+= 1

        case .metalioEInk:
            if let botID = unit.botID {
                await registry.unbindAndDeleteBot(botID)
            }
            if registry.allMetalioBotIDs().isEmpty {
                MetalioTransferModel.shared.disconnect(clearingSavedHost: true)
            }
            refreshNonce &+= 1

        default:
            break
        }
    }

    // MARK: - Non-Multi-Bot Devices (Computer, Bluetooth Peripherals, SSH)

    private func deleteLegacyDevice() async {
        if device == .computer {
            try? await workspaceModels.pcLink.unpair()
            dismiss()
        }
    }

    private var connectionPhase: DiscoverConnectionPhase {
        switch device {
        case .computer:
            guard workspaceModels.pcLink.record != nil else { return .unpaired }
            return workspaceModels.pcLink.isOnline ? .connected : .pairedOffline
        case .bluetoothPeripherals:
            return bleStore.devices.contains(where: { $0.state == "已连接" }) ? .connected : .unpaired
        case .sshHost:
            return sshStore.connections.isEmpty ? .unpaired : .connected
        default:
            return .unpaired
        }
    }

    @ViewBuilder
    private var legacyHeroCard: some View {
        switch connectionPhase {
        case .connected:
            VStack(alignment: .leading, spacing: 14) {
                HStack(alignment: .center, spacing: 12) {
                    DiscoverDeviceIcon(device: device, size: 52)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(device.title)
                            .font(.system(size: 18, weight: .bold))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .lineLimit(1)
                        HStack(spacing: 6) {
                            Circle()
                                .fill(HomeSpec.success)
                                .frame(width: 7, height: 7)
                            Text(legacyConnectedSubtitle)
                                .font(.system(size: 13.5))
                                .foregroundStyle(HomeSpec.textSecondary)
                                .lineLimit(1)
                        }
                    }
                }
                Button {
                    openPrimaryDestination = true
                } label: {
                    Text(legacyConnectedPrimaryLabel)
                }
                .buttonStyle(HomePrimaryButtonStyle())
                .accessibilityIdentifier("discover.device.guide.primaryAction")
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.vertical, 6)

        case .pairedOffline:
            VStack(alignment: .leading, spacing: 12) {
                HStack(alignment: .center, spacing: 12) {
                    DiscoverDeviceIcon(device: device, size: 52)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(device.title)
                            .font(.system(size: 18, weight: .bold))
                            .foregroundStyle(HomeSpec.textPrimary)
                            .lineLimit(1)
                        HStack(spacing: 6) {
                            Circle()
                                .fill(.orange)
                                .frame(width: 7, height: 7)
                            Text(legacyOfflineSubtitle)
                                .font(.system(size: 13.5))
                                .foregroundStyle(HomeSpec.textSecondary)
                                .lineLimit(2)
                        }
                    }
                }
                Button {
                    openPrimaryDestination = true
                } label: {
                    Text(NativeText("重新连接", "Reconnect"))
                }
                .buttonStyle(HomePrimaryButtonStyle())
                .accessibilityIdentifier("discover.device.guide.primaryAction")
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.vertical, 6)

        case .unpaired:
            VStack(spacing: 12) {
                DiscoverDeviceIcon(device: device, size: 58)
                    .padding(.top, 6)
                Text(device.title)
                    .font(.system(size: 20, weight: .bold))
                    .foregroundStyle(HomeSpec.textPrimary)
                Button {
                    openPrimaryDestination = true
                } label: {
                    Text(device.primaryActionTitle)
                }
                .buttonStyle(HomePrimaryButtonStyle())
                .padding(.top, 6)
                .accessibilityIdentifier("discover.device.guide.primaryAction")
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 8)
        }
    }

    private var legacyConnectedSubtitle: String {
        switch device {
        case .computer:
            if let record = workspaceModels.pcLink.record {
                return NativeText("\(record.peerName) · 电脑在线", "\(record.peerName) · Online")
            }
            return device.subtitle
        case .bluetoothPeripherals:
            let count = bleStore.devices.filter { $0.state == "已连接" }.count
            return String(format: NativeText("当前已连接 %d 台外设", "%d peripheral(s) connected"), count)
        case .sshHost:
            return String(format: NativeText("已配置 %d 台远程主机", "%d host(s) saved"), sshStore.connections.count)
        default:
            return device.subtitle
        }
    }

    private var legacyOfflineSubtitle: String {
        if case .computer = device, let record = workspaceModels.pcLink.record {
            return NativeText("\(record.peerName) · 已离线", "\(record.peerName) · Offline")
        }
        return NativeText("已离线 · 确认电脑已开启 PCLink", "Offline · Ensure PCLink is running")
    }

    private var legacyConnectedPrimaryLabel: String {
        switch device {
        case .computer: return NativeText("管理已连接的电脑", "Manage connected computer")
        case .sshHost: return NativeText("管理 SSH 主机", "Manage SSH hosts")
        case .bluetoothPeripherals: return NativeText("管理已连接设备", "Manage connected devices")
        default: return device.primaryActionTitle
        }
    }

    private var manageRowLabel: String {
        switch device {
        case .metalioEInk: return NativeText("局域网发现与手动连接", "LAN discovery & manual setup")
        case .xiaozhiLink: return NativeText("蓝牙外设与权限管理", "Bluetooth & peripheral controls")
        case .androidTV: return NativeText("切换电视或编辑 IP 地址", "Switch TV or edit IP")
        case .computer: return NativeText("电脑配对与工作区设置", "Computer pairing & workspace")
        case .sshHost: return NativeText("新增或编辑 SSH 主机", "Add or edit SSH hosts")
        case .bluetoothPeripherals: return NativeText("打开蓝牙设备列表", "Open Bluetooth devices")
        }
    }

    private func stepRow(_ step: DiscoverDevice.GuideStep) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Text("\(step.number)")
                .font(.system(size: 13, weight: .bold))
                .foregroundStyle(.white)
                .frame(width: 24, height: 24)
                .background(device.accentColor, in: Circle())
                .padding(.top, 1)

            VStack(alignment: .leading, spacing: 3) {
                Text(step.title)
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(step.detail)
                    .font(.system(size: 13.5))
                    .foregroundStyle(HomeSpec.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.vertical, 4)
    }

    private func sectionHeader(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 13, weight: .medium))
            .foregroundStyle(HomeSpec.textPlaceholder)
            .textCase(nil)
    }

    private struct StatusRow {
        let label: String
        let value: String
        let highlight: Bool
    }

    private var legacyStatusRows: [StatusRow] {
        switch device {
        case .bluetoothPeripherals:
            let connected = bleStore.devices.filter { $0.state == "已连接" }
            guard !connected.isEmpty else { return [] }
            return connected.prefix(4).map {
                StatusRow(label: $0.name, value: NativeText("已连接", "Connected"), highlight: true)
            }
        case .computer:
            guard let record = workspaceModels.pcLink.record else { return [] }
            return [
                StatusRow(label: NativeText("电脑名称", "Computer"), value: record.peerName, highlight: false),
                StatusRow(label: NativeText("状态", "Status"),
                          value: workspaceModels.pcLink.isOnline ? NativeText("在线", "Online") : NativeText("离线", "Offline"),
                          highlight: workspaceModels.pcLink.isOnline),
            ]
        case .sshHost:
            guard !sshStore.connections.isEmpty else { return [] }
            return sshStore.connections.prefix(3).map { conn in
                StatusRow(label: conn.alias.isEmpty ? conn.host : conn.alias,
                          value: "\(conn.username)@\(conn.host):\(conn.port)",
                          highlight: false)
            }
        default:
            return []
        }
    }

    @ViewBuilder
    private var primaryDestination: some View {
        switch device {
        case .xiaozhiLink, .bluetoothPeripherals:
            BluetoothDevicesPage()
        case .metalioEInk:
            // The Metalio category never pushes a second page: its manual entry
            // is a sheet on the guide page itself.
            EmptyView()
        case .computer:
            ConnectedComputerPage()
        case .androidTV:
            AndroidADBSettingsPage(onConnectedToBot: onCloseSheet)
        case .sshHost:
            SSHSettingsPage()
        }
    }
}

// MARK: - Icons

private struct DiscoverDeviceIcon: View {
    let device: DiscoverDevice
    let size: CGFloat

    var body: some View {
        HardwareAvatarView(spec: .forDiscoverDevice(device), size: size, circular: false)
            .accessibilityHidden(true)
    }
}

private struct ConnectorIcon: View {
    let connector: DiscoverConnector

    var body: some View {
        Group {
            switch connector {
            case .gmail, .github, .mcp, .tencentDocs, .neteaseMail:
                Image(connector.icon)
                    .resizable()
                    .scaledToFit()
                    .frame(width: markSize, height: markSize)
            case .qqMail:
                // The published artwork is the full app icon; show it as one.
                Image(connector.icon)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 24, height: 24)
                    .clipShape(RoundedRectangle(cornerRadius: 24 * 0.225, style: .continuous))
            case .devices, .webSearch:
                Image(systemName: connector.icon)
                    .font(.system(size: 18, weight: .regular))
            }
        }
        .foregroundStyle(HomeSpec.textPrimary)
        .frame(width: 28, height: 28)
        .accessibilityHidden(true)
    }

    /// Marks whose artwork carries its own padding are drawn slightly larger
    /// so they match the visual weight of the others.
    private var markSize: CGFloat {
        switch connector {
        case .tencentDocs: return 26
        case .neteaseMail: return 22
        default: return 20
        }
    }
}
