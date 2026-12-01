// SPDX-License-Identifier: MIT
// ConnectorsPage: the 发现 page. Lists the outside connections DSH has today.
// Phone data (calendar, reminders, contacts…) is a permission, not a connector,
// and lives in 我的 › 手机权限. Picking a connector pushes its setup page directly.

import PhoneDSH
import PhoneDSHBLE
import PhoneDSHMail
import ProbeKit
import SwiftUI

enum DiscoverConnector: String, CaseIterable, Identifiable, Hashable {
    case gmail, qqMail, neteaseMail, github, tencentDocs, devices, webSearch, mcp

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
    @State private var pushed: DiscoverConnector?
    @State private var connectorService = MCPConnectorService.shared
    @State private var mailModel = MailConnectorModel.shared

    var body: some View {
        List {
            DevicePanelShortcuts()
                .listRowSeparator(.hidden)
                .listSectionSeparator(.hidden)
            Section {
                ForEach(DiscoverConnector.allCases) { connector in
                    row(connector)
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
        .navigationTitle(NativeText("发现", "Discover"))
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $pushed) { connector in
            destination(connector)
        }
    }

    @ViewBuilder
    private func destination(_ connector: DiscoverConnector) -> some View {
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

    private func sectionHeader(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 13, weight: .medium))
            .foregroundStyle(HomeSpec.textPlaceholder)
            .textCase(nil)
    }

    private func statusBadge(for connector: DiscoverConnector) -> (active: Bool, text: String) {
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
            let connected = BLEDeviceStore.shared.devices.filter { $0.state == "已连接" }.count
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

    private func row(_ connector: DiscoverConnector) -> some View {
        let badge = statusBadge(for: connector)
        return Button { pushed = connector } label: {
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
            .padding(.vertical, 6)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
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
