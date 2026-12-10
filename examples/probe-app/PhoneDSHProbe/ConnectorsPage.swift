// SPDX-License-Identifier: MIT
// ConnectorsPage: the 发现 page. Split into two tabs directly under the
// navigation bar:
//   - Left:  设备 (Devices) — 小智Link, Bluetooth peripherals, Mac/PC (PCLink),
//            Android TV / ADB, and SSH hosts, each with step-by-step
//            onboarding/connection guidance, live status, and a one-tap jump
//            into its connection page.
//   - Right: 连接器 (Connectors) — Gmail, QQ Mail, NetEase Mail, GitHub,
//            Tencent Docs, Web search, Custom MCP servers, plus Plugins and
//            tools.
// Phone data (calendar, reminders, contacts…) is a permission, not a device or
// connector, and lives in 我的 › 手机权限.

import PhoneDSH
import PhoneDSHADB
import PhoneDSHBLE
import PhoneDSHBot
import PhoneDSHMail
import PhoneDSHPCLink
import ProbeKit
import SwiftUI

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
    case bluetoothPeripherals
    case computer
    case androidTV
    case sshHost

    var id: String { rawValue }

    static let featuredHardware: [DiscoverDevice] = [.xiaozhiLink]
    static let moreDevices: [DiscoverDevice] = [.bluetoothPeripherals, .computer, .androidTV, .sshHost]

    var icon: String {
        switch self {
        case .xiaozhiLink: return "waveform.circle.fill"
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
        case .sshHost: return Color(red: 0.44, green: 0.44, blue: 0.48)
        }
    }

    var title: String {
        switch self {
        case .xiaozhiLink: return NativeText("小智Link", "XiaoZhi Link")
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
        case .bluetoothPeripherals: return NativeText("蓝牙 BLE", "Bluetooth BLE")
        case .computer: return NativeText("扫码配对 · PCLink", "QR Pair · PCLink")
        case .androidTV: return NativeText("局域网无线 ADB", "LAN Wireless ADB")
        case .sshHost: return NativeText("SSH 密钥 / 密码", "SSH Key / Password")
        }
    }

    var primaryActionTitle: String {
        switch self {
        case .xiaozhiLink: return NativeText("打开蓝牙扫描并连接", "Scan & connect via Bluetooth")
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
    @Environment(\.workspaceModels) private var workspaceModels
    @State private var selectedTab: DiscoverTab = .devices
    @State private var pushedDevice: DiscoverDevice?
    @State private var pushedConnector: DiscoverConnector?
    @State private var bleStore = BLEDeviceStore.shared
    @State private var sshStore = SSHSettingsStore.shared
    @State private var adbConfig = ADBSettings.shared.load()
    @State private var connectorService = MCPConnectorService.shared
    @State private var mailModel = MailConnectorModel.shared

    var body: some View {
        VStack(spacing: 0) {
            tabBar
            if selectedTab == .devices {
                devicesList
            } else {
                connectorsList
            }
        }
        .background(HomeSpec.page)
        .navigationTitle(NativeText("发现", "Discover"))
        .navigationBarTitleDisplayMode(.inline)
        .presentationCornerRadius(32)
        .navigationDestination(item: $pushedDevice) { device in
            DiscoverDeviceGuidePage(device: device)
        }
        .navigationDestination(item: $pushedConnector) { connector in
            connectorDestination(connector)
        }
        .onAppear {
            adbConfig = ADBSettings.shared.load()
        }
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

    // MARK: - Left Tab: Devices

    private var devicesList: some View {
        List {
            DevicePanelShortcuts()
                .listRowSeparator(.hidden)
                .listSectionSeparator(.hidden)

            // Metalio open-device LAN pairing (#253) lives in the 设备 tab, in the
            // slot the single-list Discover page used before the dual-tab split.
            MetalioDiscoverShortcut()
                .listRowSeparator(.hidden)
                .listSectionSeparator(.hidden)

            Section {
                ForEach(DiscoverDevice.featuredHardware) { device in
                    deviceRow(device)
                }
            } header: {
                sectionHeader(NativeText("智能硬件", "Smart hardware"))
            }
            .listRowSeparator(.hidden)
            .listSectionSeparator(.hidden)

            Section {
                ForEach(DiscoverDevice.moreDevices) { device in
                    deviceRow(device)
                }
            } header: {
                sectionHeader(NativeText("更多设备", "More devices"))
            }
            .listRowSeparator(.hidden)
            .listSectionSeparator(.hidden)

            Section {
                onboardingHintCard
            } header: {
                sectionHeader(NativeText("接入提示", "Quick start"))
            }
            .listRowSeparator(.hidden)
            .listSectionSeparator(.hidden)
        }
        .homeGroupedList()
        .listSectionSpacing(16)
        .environment(\.defaultMinListRowHeight, 56)
        .accessibilityIdentifier("discover.devices.list")
    }

    private var onboardingHintCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            hintLine(
                icon: "waveform.circle.fill",
                tint: DiscoverDevice.xiaozhiLink.accentColor,
                text: NativeText("小智Link：通电后点进去扫蓝牙连接 PhoneAgent-xxxx，自动生成专属 Bot；接 USB-C 并开屏幕镜像可操控手机。",
                                 "XiaoZhi Link: power on and connect to PhoneAgent-xxxx over Bluetooth; add USB-C + Screen Mirroring for screen control.")
            )
            hintLine(
                icon: "desktopcomputer",
                tint: DiscoverDevice.computer.accentColor,
                text: NativeText("电脑 / 电视 / SSH：点选对应设备查看接入步骤，支持扫码配对电脑与局域网自动发现电视。",
                                 "Computer / TV / SSH: tap any device for setup steps, QR pairing, or LAN discovery.")
            )
        }
        .padding(.vertical, 4)
    }

    private func hintLine(icon: String, tint: Color, text: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: icon)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(tint)
                .frame(width: 20, height: 20)
                .padding(.top, 1)
            Text(text)
                .font(.system(size: 13))
                .foregroundStyle(HomeSpec.textSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private func deviceStatusBadge(for device: DiscoverDevice) -> (active: Bool, text: String) {
        switch device {
        case .xiaozhiLink:
            let bleConnected = bleStore.devices.contains {
                $0.state == "已连接" && TonoLinkPhoneControlSection.applies(to: $0.name)
            }
            if bleConnected || TonoLinkVoiceHost.shared.isArmed {
                return (true, NativeText("已连接", "Connected"))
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
            if adbConfig.enabled && !adbConfig.host.isEmpty {
                return (true, NativeText("已配置", "Configured"))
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
                VStack(alignment: .leading, spacing: 2) {
                    Text(device.title)
                        .font(.system(size: HomeSpec.bodySize, weight: .medium))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(device.subtitle)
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
        .accessibilityIdentifier("discover.device.\(device.rawValue)")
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

    // MARK: - Shared Helpers

    private func sectionHeader(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 13, weight: .medium))
            .foregroundStyle(HomeSpec.textPlaceholder)
            .textCase(nil)
    }

    private func statusBadgeTrailing(_ badge: (active: Bool, text: String)) -> some View {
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
}

// MARK: - Device Onboarding & Connection Guide Page

private struct DiscoverDeviceGuidePage: View {
    let device: DiscoverDevice

    @Environment(\.workspaceModels) private var workspaceModels
    @State private var bleStore = BLEDeviceStore.shared
    @State private var sshStore = SSHSettingsStore.shared
    @State private var adbConfig = ADBSettings.shared.load()
    @State private var openPrimaryDestination = false
    #if DEBUG
    @State private var openSecondaryDestination = false
    #endif

    var body: some View {
        List {
            Section {
                heroCard
            }
            .listRowSeparator(.hidden)
            .listSectionSeparator(.hidden)

            if !statusRows.isEmpty {
                Section {
                    ForEach(Array(statusRows.enumerated()), id: \.offset) { _, item in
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
                    sectionHeader(NativeText("当前连接状态", "Current status"))
                }
            }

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

            #if DEBUG
            if device == .xiaozhiLink {
                Section {
                    Button {
                        openSecondaryDestination = true
                    } label: {
                        SettingsRowLabel(
                            title: NativeText("USB 固件更新（DEBUG）", "USB firmware update (DEBUG)"),
                            icon: "arrow.down.circle"
                        )
                    }
                } header: {
                    sectionHeader(NativeText("更多工具", "More tools"))
                }
            }
            #endif
        }
        .homeGroupedList()
        .listSectionSpacing(16)
        .navigationTitle(device.title)
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(isPresented: $openPrimaryDestination) {
            primaryDestination
        }
        #if DEBUG
        .navigationDestination(isPresented: $openSecondaryDestination) {
            secondaryDestination
        }
        #endif
        .onAppear {
            adbConfig = ADBSettings.shared.load()
        }
    }

    private var heroCard: some View {
        VStack(spacing: 14) {
            DiscoverDeviceIcon(device: device, size: 58)
                .padding(.top, 6)

            VStack(spacing: 5) {
                Text(device.title)
                    .font(.system(size: 20, weight: .bold))
                    .foregroundStyle(HomeSpec.textPrimary)
                Text(device.subtitle)
                    .font(.system(size: 14))
                    .foregroundStyle(HomeSpec.textPlaceholder)
                    .multilineTextAlignment(.center)
            }

            HStack(spacing: 8) {
                HomeTag(text: device.transportTag)
                HStack(spacing: 5) {
                    Circle()
                        .fill(liveSummary.active ? HomeSpec.success : HomeSpec.iconMuted)
                        .frame(width: 7, height: 7)
                    Text(liveSummary.text)
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(liveSummary.active ? HomeSpec.textPrimary : HomeSpec.textSecondary)
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 4)
                .background(HomeSpec.userBubble, in: Capsule())
            }

            Button {
                openPrimaryDestination = true
            } label: {
                Text(device.primaryActionTitle)
            }
            .buttonStyle(HomePrimaryButtonStyle())
            .padding(.top, 4)
            .accessibilityIdentifier("discover.device.guide.primaryAction")
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 8)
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

    private var liveSummary: (active: Bool, text: String) {
        switch device {
        case .xiaozhiLink:
            let bleConnected = bleStore.devices.contains {
                $0.state == "已连接" && TonoLinkPhoneControlSection.applies(to: $0.name)
            }
            if bleConnected || TonoLinkVoiceHost.shared.isArmed {
                return (true, NativeText("已连接", "Connected"))
            }
            return (false, NativeText("未连接", "Not connected"))
        case .bluetoothPeripherals:
            let count = bleStore.devices.filter { $0.state == "已连接" }.count
            return count > 0
                ? (true, String(format: NativeText("已连接 %d 台", "%d connected"), count))
                : (false, NativeText("未连接", "Not connected"))
        case .computer:
            guard let record = workspaceModels.pcLink.record else {
                return (false, NativeText("未配对", "Not paired"))
            }
            return workspaceModels.pcLink.isOnline
                ? (true, NativeText("在线 · \(record.peerName)", "Online · \(record.peerName)"))
                : (false, NativeText("离线 · \(record.peerName)", "Offline · \(record.peerName)"))
        case .androidTV:
            if adbConfig.enabled && !adbConfig.host.isEmpty {
                return (true, "\(adbConfig.host):\(adbConfig.port)")
            }
            return (false, NativeText("未配置", "Not configured"))
        case .sshHost:
            let count = sshStore.connections.count
            return count > 0
                ? (true, String(format: NativeText("已保存 %d 台主机", "%d hosts saved"), count))
                : (false, NativeText("未配置", "Not configured"))
        }
    }

    private var statusRows: [StatusRow] {
        switch device {
        case .xiaozhiLink:
            var rows: [StatusRow] = []
            if let board = bleStore.devices.first(where: { TonoLinkPhoneControlSection.applies(to: $0.name) }) {
                rows.append(StatusRow(label: NativeText("蓝牙设备", "BLE device"),
                                      value: "\(board.name) · \(board.state)",
                                      highlight: board.state == "已连接"))
            }
            rows.append(StatusRow(
                label: NativeText("语音唤醒通道", "Voice wake link"),
                value: TonoLinkVoiceHost.shared.isArmed ? NativeText("监听中", "Listening") : NativeText("未连接", "Not connected"),
                highlight: TonoLinkVoiceHost.shared.isArmed
            ))
            rows.append(StatusRow(
                label: NativeText("专属设备 Bot", "Device Bot"),
                value: DeviceBotRegistry.shared.tonoLinkBotID() != nil ? NativeText("已绑定", "Bound") : NativeText("连接后自动创建", "Auto-created on connect"),
                highlight: DeviceBotRegistry.shared.tonoLinkBotID() != nil
            ))
            return rows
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
        case .androidTV:
            guard !adbConfig.host.isEmpty else { return [] }
            return [
                StatusRow(label: NativeText("目标地址", "Endpoint"), value: "\(adbConfig.host):\(adbConfig.port)", highlight: adbConfig.enabled),
                StatusRow(label: NativeText("控制开关", "Control"),
                          value: adbConfig.enabled ? NativeText("已开启", "Enabled") : NativeText("已关闭", "Disabled"),
                          highlight: adbConfig.enabled),
            ]
        case .sshHost:
            guard !sshStore.connections.isEmpty else { return [] }
            return sshStore.connections.prefix(3).map { conn in
                StatusRow(label: conn.alias.isEmpty ? conn.host : conn.alias,
                          value: "\(conn.username)@\(conn.host):\(conn.port)",
                          highlight: false)
            }
        }
    }

    @ViewBuilder
    private var primaryDestination: some View {
        switch device {
        case .xiaozhiLink, .bluetoothPeripherals:
            BluetoothDevicesPage()
        case .computer:
            ConnectedComputerPage()
        case .androidTV:
            AndroidADBSettingsPage()
        case .sshHost:
            SSHSettingsPage()
        }
    }

    #if DEBUG
    @ViewBuilder
    private var secondaryDestination: some View {
        switch device {
        case .xiaozhiLink:
            TonoLinkUSBOTAPage()
        default:
            EmptyView()
        }
    }
    #endif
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
