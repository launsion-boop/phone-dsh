// SPDX-License-Identifier: MIT
// 小智接入: paste the MCP access-point address from the Xiaozhi console and the
// phone connects; delete it to disconnect. One row shows the address and the
// connection state. The page never shows the address's token.
// Contract: docs/protocol-changes/PC-20261213-xiaozhi-mcp-access.md.

import PhoneDSHBot
import SwiftUI
import UIKit

struct XiaozhiAccessPage: View {
    @State private var service = XiaozhiAccessService.shared
    @State private var draft = ""
    @State private var errorText: String?
    @State private var confirmRemove = false

    var body: some View {
        List {
            Section {
                if let endpoint = service.endpoint {
                    connectedRow(endpoint)
                } else {
                    pasteRow
                }
            } footer: {
                footer
            }
        }
        .homeGroupedList()
        .navigationTitle(NativeText("小智接入", "Xiaozhi Access"))
        .navigationBarTitleDisplayMode(.inline)
        .alert(NativeText("删除接入地址？", "Remove the address?"), isPresented: $confirmRemove) {
            Button(NativeText("取消", "Cancel"), role: .cancel) {}
            Button(NativeText("删除", "Remove"), role: .destructive) { service.remove() }
        } message: {
            Text(NativeText("连接会断开。之后可以重新粘贴地址。",
                            "The connection closes. You can paste an address again later."))
        }
        .trackDebugPage("xiaozhi_access_page")
    }

    // MARK: - Saved address: status + address in one row

    private func connectedRow(_ endpoint: XiaozhiMCPEndpoint) -> some View {
        HStack(spacing: 10) {
            Circle()
                .fill(statusColor)
                .frame(width: 8, height: 8)
            VStack(alignment: .leading, spacing: 2) {
                // Ticks so the retry countdown stays true.
                TimelineView(.periodic(from: .now, by: 1)) { _ in
                    Text(statusText)
                        .font(.system(size: HomeSpec.bodySize))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .lineLimit(1)
                        .accessibilityIdentifier("xiaozhi.access.status")
                }
                Text(addressLine(endpoint))
                    .font(.system(size: 12, design: .monospaced))
                    .foregroundStyle(isExpired(endpoint) ? ChatPage.warning : HomeSpec.textSecondary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                    .accessibilityIdentifier("xiaozhi.access.address")
            }
            Spacer(minLength: 8)
            if case .waiting = service.status {
                Button(NativeText("重试", "Retry")) { service.retryNow() }
                    .buttonStyle(.borderless)
                    .font(.system(size: 14))
            }
            Button(NativeText("删除", "Remove"), role: .destructive) { confirmRemove = true }
                .buttonStyle(.borderless)
                .font(.system(size: 14))
                .accessibilityIdentifier("xiaozhi.access.remove")
        }
        .padding(.vertical, 4)
    }

    private func addressLine(_ endpoint: XiaozhiMCPEndpoint) -> String {
        guard let expiry = endpoint.expiresAt else { return endpoint.displayText }
        let day = expiry.formatted(date: .numeric, time: .omitted)
        return isExpired(endpoint)
            ? String(format: NativeText("%@ · 已于 %@ 过期", "%@ · expired %@"), endpoint.displayText, day)
            : String(format: NativeText("%@ · 至 %@", "%@ · until %@"), endpoint.displayText, day)
    }

    private func isExpired(_ endpoint: XiaozhiMCPEndpoint) -> Bool {
        endpoint.expiresAt.map { $0 < Date() } ?? false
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
        case .off, .connecting: return NativeText("正在连接小智…", "Connecting to Xiaozhi…")
        case .online: return NativeText("小智已连接", "Connected to Xiaozhi")
        case .waiting(let retryAt, let failure):
            let seconds = max(1, Int(retryAt.timeIntervalSinceNow.rounded()))
            let reason: String
            switch failure {
            case .rejected(let status) where status == 401 || status == 403:
                reason = NativeText("地址已失效，请重新复制", "Address expired, copy a new one")
            case .rejected(let status):
                reason = String(format: NativeText("被拒绝（%d）", "Refused (%d)"), status)
            case .network:
                reason = NativeText("网络不通", "No network")
            case .closed:
                reason = NativeText("连接断开", "Disconnected")
            }
            return String(format: NativeText("%@ · %d 秒后重试", "%@ · retry in %d s"), reason, seconds)
        }
    }

    // MARK: - No address yet: paste and connect in one row

    private var pasteRow: some View {
        HStack(spacing: 10) {
            TextField(NativeText("粘贴 MCP 接入点地址", "Paste the MCP access point address"), text: $draft)
                .font(.system(size: 14, design: .monospaced))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .submitLabel(.go)
                .onSubmit(connect)
                .onChange(of: draft) { errorText = nil }
                .accessibilityIdentifier("xiaozhi.access.field")
            if draft.isEmpty {
                Button(NativeText("粘贴", "Paste")) {
                    if let text = UIPasteboard.general.string {
                        draft = text
                        connect()
                    }
                }
                .buttonStyle(.borderless)
            } else {
                Button(NativeText("连接", "Connect"), action: connect)
                    .buttonStyle(.borderless)
                    .fontWeight(.semibold)
                    .accessibilityIdentifier("xiaozhi.access.save")
            }
        }
    }

    private func connect() {
        do {
            try service.save(draft)
            draft = ""
            errorText = nil
        } catch {
            errorText = (error as? LocalizedError)?.errorDescription ?? String(describing: error)
        }
    }

    // MARK: - One footer

    @ViewBuilder
    private var footer: some View {
        if let errorText {
            Text(errorText).foregroundStyle(ChatPage.warning)
        } else if service.endpoint == nil {
            Text(NativeText("在小智控制台「扩展能力 › MCP 接入点」复制地址，粘贴后自动连接。",
                            "Copy the address from the Xiaozhi console (Extended Capabilities › MCP Access Point); it connects once pasted."))
        } else {
            Text(NativeText("小智可以查看 Bot、派发任务、查看进度、替你回答确认、扫描设备，并只读查看文件。需保持 DSH Bot 运行。",
                            "Xiaozhi can see your Bots, assign tasks, check progress, answer confirmations for you, scan devices and read files. Keep DSH Bot running."))
        }
    }
}
