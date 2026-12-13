// SPDX-License-Identifier: MIT
// 小智接入: paste the MCP access-point address from the Xiaozhi console, turn
// the switch on, and Xiaozhi can see the Bot team, hand a Bot work, follow its
// progress and read (never change) its workspace. The page never shows the
// address's token. Contract: docs/protocol-changes/PC-20261213-xiaozhi-mcp-access.md.

import PhoneDSHBot
import SwiftUI
import UIKit

struct XiaozhiAccessPage: View {
    @State private var service = XiaozhiAccessService.shared
    @State private var draft = ""
    @State private var errorText: String?
    @State private var editing = false
    @State private var confirmRemove = false

    var body: some View {
        List {
            addressSection
            if service.endpoint != nil {
                switchSection
            }
            capabilitySection
            stepsSection
        }
        .homeGroupedList()
        .navigationTitle(NativeText("小智接入", "Xiaozhi Access"))
        .navigationBarTitleDisplayMode(.inline)
        .alert(NativeText("删除接入地址？", "Remove the address?"), isPresented: $confirmRemove) {
            Button(NativeText("取消", "Cancel"), role: .cancel) {}
            Button(NativeText("删除", "Remove"), role: .destructive) {
                service.remove()
                draft = ""
                editing = false
            }
        } message: {
            Text(NativeText("连接会断开，小智后台会显示离线。之后可以重新粘贴地址。",
                            "The connection closes and Xiaozhi shows offline. You can paste an address again later."))
        }
        .trackDebugPage("xiaozhi_access_page")
    }

    // MARK: - Address

    private var addressSection: some View {
        Section {
            if let endpoint = service.endpoint, !editing {
                VStack(alignment: .leading, spacing: 4) {
                    Text(endpoint.displayText)
                        .font(.system(size: 14, design: .monospaced))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                        .truncationMode(.middle)
                        .accessibilityIdentifier("xiaozhi.access.address")
                    if let expiry = endpoint.expiresAt {
                        Text(expiryText(expiry))
                            .font(.system(size: 13))
                            .foregroundStyle(expiry < Date() ? ChatPage.warning : HomeSpec.textSecondary)
                    }
                }
                .padding(.vertical, 4)
                Button(NativeText("更换地址", "Replace address")) {
                    draft = ""
                    errorText = nil
                    editing = true
                }
                Button(NativeText("删除地址", "Remove address"), role: .destructive) {
                    confirmRemove = true
                }
            } else {
                TextField(NativeText("wss://api.xiaozhi.me/mcp/?token=…", "wss://api.xiaozhi.me/mcp/?token=…"),
                          text: $draft, axis: .vertical)
                    .font(.system(size: 14, design: .monospaced))
                    .lineLimit(1...4)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .onChange(of: draft) { errorText = nil }
                    .accessibilityIdentifier("xiaozhi.access.field")
                HStack {
                    Button(NativeText("粘贴", "Paste")) {
                        if let text = UIPasteboard.general.string { draft = text }
                    }
                    .buttonStyle(.borderless)
                    Spacer()
                    if editing {
                        Button(NativeText("取消", "Cancel")) {
                            editing = false
                            errorText = nil
                        }
                        .buttonStyle(.borderless)
                        .padding(.trailing, 12)
                    }
                    Button(NativeText("保存", "Save")) { save() }
                        .buttonStyle(.borderless)
                        .fontWeight(.semibold)
                        .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        .accessibilityIdentifier("xiaozhi.access.save")
                }
            }
        } header: {
            Text(NativeText("接入点地址", "Access point address"))
        } footer: {
            if let errorText {
                Text(errorText).foregroundStyle(ChatPage.warning)
            } else if service.endpoint == nil || editing {
                Text(NativeText("在小智控制台「扩展能力 › MCP 接入点」复制专属地址。地址自带凭证，只保存在这台手机上。",
                                "Copy the dedicated address from the Xiaozhi console under Extended Capabilities › MCP Access Point. It carries its own credential and stays on this phone."))
            }
        }
    }

    private func save() {
        do {
            try service.save(draft)
            draft = ""
            editing = false
            errorText = nil
        } catch {
            errorText = (error as? LocalizedError)?.errorDescription ?? String(describing: error)
        }
    }

    private func expiryText(_ date: Date) -> String {
        let formatter = DateFormatter()
        formatter.dateStyle = .medium
        formatter.timeStyle = .none
        let day = formatter.string(from: date)
        return date < Date()
            ? String(format: NativeText("已于 %@ 过期，请在控制台重新复制", "Expired on %@. Copy a new one from the console."), day)
            : String(format: NativeText("有效期至 %@", "Valid until %@"), day)
    }

    // MARK: - Switch and status

    private var switchSection: some View {
        Section {
            Toggle(isOn: Binding(get: { service.enabled }, set: { service.setEnabled($0) })) {
                Text(NativeText("连接小智", "Connect to Xiaozhi"))
            }
            .accessibilityIdentifier("xiaozhi.access.toggle")
            if service.enabled {
                HStack(spacing: 8) {
                    Circle()
                        .fill(statusColor)
                        .frame(width: 8, height: 8)
                    // Ticks so the retry countdown stays true.
                    TimelineView(.periodic(from: .now, by: 1)) { _ in
                        Text(statusText)
                            .font(.system(size: 14))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .accessibilityIdentifier("xiaozhi.access.status")
                    }
                    Spacer()
                    if case .waiting = service.status {
                        Button(NativeText("立即重试", "Retry now")) { service.retryNow() }
                            .buttonStyle(.borderless)
                            .font(.system(size: 14))
                    }
                }
            }
        } footer: {
            Text(NativeText("需要保持 DSH Bot 在运行：App 被系统挂起或关闭后连接会断开，小智后台会显示离线；回到 App 会自动重新连接。",
                            "DSH Bot has to keep running: when iOS suspends or closes the app the connection drops and Xiaozhi shows offline. It reconnects when you return to the app."))
        }
    }

    private var statusColor: Color {
        switch service.status {
        case .online: return .green
        case .connecting: return .orange
        case .waiting, .off: return HomeSpec.textPlaceholder
        }
    }

    private var statusText: String {
        switch service.status {
        case .off: return NativeText("未开启", "Off")
        case .connecting: return NativeText("正在连接…", "Connecting…")
        case .online: return NativeText("在线，小智后台显示「在线」", "Online — Xiaozhi shows this agent online")
        case .waiting(let retryAt, let failure):
            let seconds = max(1, Int(retryAt.timeIntervalSinceNow.rounded()))
            let reason: String
            switch failure {
            case .rejected(let status) where status == 401 || status == 403:
                reason = NativeText("地址已失效，请在控制台重新复制", "The address is no longer valid; copy a new one from the console")
            case .rejected(let status):
                reason = String(format: NativeText("小智拒绝了连接（%d）", "Xiaozhi refused the connection (%d)"), status)
            case .network:
                reason = NativeText("网络不通", "No network")
            case .closed:
                reason = NativeText("连接断开了", "The connection dropped")
            }
            return String(format: NativeText("%@，%d 秒后重试", "%@. Retrying in %d s"), reason, seconds)
        }
    }

    // MARK: - What Xiaozhi can do

    private var capabilitySection: some View {
        Section {
            capability("person.3", NativeText("查看团队", "See the team"),
                       NativeText("手机上有哪些 Bot，各自空闲还是忙碌", "Which Bots are on the phone and whether each is idle or busy"))
            capability("paperplane", NativeText("派发任务", "Assign tasks"),
                       NativeText("把工作交给指定的 Bot，马上回复「已派发」", "Hand work to a Bot; answers \"assigned\" at once"))
            capability("chart.bar", NativeText("查看进度", "Check progress"),
                       NativeText("最新进展、回复，是否在等你确认", "Latest progress and replies, and whether it waits for your confirmation"))
            capability("folder", NativeText("查看目录", "View folders"),
                       NativeText("只读，列出 Bot 工作区里的文件", "Read-only list of the files in a Bot's workspace"))
            capability("doc.text", NativeText("查看内容", "View content"),
                       NativeText("只读，查看文件或日志片段", "Read-only view of a file or a log excerpt"))
        } header: {
            Text(NativeText("小智可以做的事", "What Xiaozhi can do"))
        } footer: {
            Text(NativeText("闲聊照常只走小智，不经过 DSH Bot。小智不能写入或删除文件；Bot 要做需要确认的操作时，仍然在这台手机上等你确认。",
                            "Casual chat stays with Xiaozhi and never reaches DSH Bot. Xiaozhi can't write or delete files, and anything a Bot needs approved still waits for you on this phone."))
        }
    }

    private func capability(_ icon: String, _ title: String, _ detail: String) -> some View {
        HStack(spacing: 12) {
            Image(systemName: icon)
                .font(.system(size: 16))
                .foregroundStyle(HomeSpec.textPrimary)
                .frame(width: 24)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).foregroundStyle(HomeSpec.textPrimary)
                Text(detail)
                    .font(.system(size: 13))
                    .foregroundStyle(HomeSpec.textSecondary)
            }
        }
        .padding(.vertical, 2)
    }

    // MARK: - Steps

    private var stepsSection: some View {
        Section {
            step(1, NativeText("打开小智控制台，进入要用的智能体，找到「扩展能力 › MCP 接入点」，复制专属地址。",
                               "In the Xiaozhi console, open the agent and copy the address under Extended Capabilities › MCP Access Point."))
            step(2, NativeText("粘贴到上面并保存，打开「连接小智」。", "Paste it above, save, and turn on Connect to Xiaozhi."))
            step(3, NativeText("小智后台显示「在线」后，对小智说「让研发 Bot 帮我改一下这个功能」。",
                               "Once Xiaozhi shows online, tell it \"Have the R&D Bot change this feature.\""))
        } header: {
            Text(NativeText("怎么连", "How to connect"))
        }
    }

    private func step(_ number: Int, _ text: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Text("\(number)")
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(HomeSpec.textSecondary)
                .frame(width: 16)
            Text(text)
                .font(.system(size: 14))
                .foregroundStyle(HomeSpec.textPrimary)
        }
    }
}
