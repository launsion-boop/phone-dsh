// SPDX-License-Identifier: MIT
// Drawer pieces for the two workspaces (D2): the 手机 | PC segment above the
// 新会话 capsule and the PC-only empty states (unpaired / offline / long
// offline). Styling follows HomeSpec: 16pt chrome inset, white surface, 1A1A1A
// ink, capsule geometry.

import PhoneDSHPCLink
import ProbeKit
import SwiftUI
import UIKit

/// The PC list region's empty/offline state. `onPair` opens `PCPairingPage`.
struct PCDrawerStateView: View {
    @Environment(\.workspaceModels) private var models
    var onPair: () -> Void

    var body: some View {
        switch models.drawerPhase {
        case .phone:
            EmptyView()
        case .pair:
            VStack(spacing: 14) {
                stateCard(
                    title: nil,
                    message: "连接后，这台手机可以继续电脑上的 DSH 会话。",
                    primaryTitle: "连接电脑",
                    primaryAction: onPair)
            }
            .padding(.horizontal, 16)
            .padding(.top, 20)
        case .connecting:
            // The phone re-dials on every foreground return; that bounded
            // resume is not "电脑离线" (§10, PC-20261110). No button: a dial is
            // already in flight, and a retry here would start a second one.
            VStack(spacing: 10) {
                stateCard(
                    title: "正在连接电脑",
                    message: PCLinkWorkspaceText.resumeConnecting,
                    primaryTitle: nil,
                    primaryAction: {})
            }
            .padding(.horizontal, 16)
            .padding(.top, 20)
        case .offline:
            VStack(spacing: 10) {
                stateCard(
                    title: "电脑离线",
                    message: PCLinkWorkspaceText.offlineReason(offlineReason),
                    primaryTitle: "重试",
                    primaryAction: { Task { await models.pcLink.retry() } })
                if models.pcLink.longOffline {
                    Text(PCLinkWorkspaceText.longOffline)
                        .font(.system(size: 13))
                        .foregroundStyle(HomeSpec.textSecondary)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, 8)
                    Text("可在 我的 › 已连接的电脑 里手动解除配对。")
                        .font(.system(size: 12))
                        .foregroundStyle(HomeSpec.textTertiary)
                        .multilineTextAlignment(.center)
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 20)
        case .ready:
            EmptyView()
        }
    }

    private var offlineReason: PCLinkOfflineReason {
        if case .offline(let reason) = models.pcLink.connection { return reason }
        return .notStarted
    }

    private func stateCard(title: String?, message: String,
                           primaryTitle: String?, primaryAction: @escaping () -> Void) -> some View {
        VStack(spacing: 12) {
            if let title {
                Text(title)
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(HomeSpec.textPrimary)
            }
            Text(message)
                .font(.system(size: 14))
                .foregroundStyle(HomeSpec.textSecondary)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
            if let primaryTitle {
                Button(action: primaryAction) {
                    Text(primaryTitle)
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(HomeSpec.primaryButtonInk)
                        .frame(maxWidth: .infinity)
                        .frame(height: 44)
                        .background(HomeSpec.primaryButton, in: Capsule())
                        .contentShape(Capsule())
                }
                .buttonStyle(.plain)
            }
        }
        .padding(20)
        .background(HomeSpec.surface, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous)
            .strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
        .padding(.horizontal, 8)
    }
}

/// A compact always-on header strip when the PC's DSH version is outside the
/// tested range (warning only, never a block — plan v2 §5).
struct PCVersionWarningBar: View {
    let warning: PCLinkVersionWarning

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: "exclamationmark.triangle")
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(NativePagePalette.warning)
            Text(warning.message)
                .font(.system(size: 12))
                .foregroundStyle(HomeSpec.textSecondary)
                .lineLimit(2)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 7)
        .background(NativePagePalette.warning.opacity(0.12), in: RoundedRectangle(cornerRadius: 10))
        .accessibilityElement(children: .combine)
    }
}

/// Compact banner strip for PC workspace reconnecting/offline notices in both
/// `HomeDrawer` (above a cached session list) and `ChatPage` (top status strip).
/// When `showsRetry` is true (PC is `.offline`, not `.reconnecting`), exposes a
/// manual「重试」button calling `pcLink.retry()`.
struct PCOfflineStatusBar: View {
    let text: String
    let showsRetry: Bool
    let retryIdentifier: String
    let onRetry: () -> Void

    var body: some View {
        HStack(alignment: .center, spacing: 8) {
            Text(text)
                .font(.system(size: 12))
                .foregroundStyle(HomeSpec.textSecondary)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.vertical, 7)
            if showsRetry {
                Button(action: onRetry) {
                    Text("重试")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                        .fixedSize()
                        .padding(.horizontal, 10)
                        .frame(minWidth: 44, minHeight: 36)
                        .background(HomeSpec.surface, in: Capsule())
                        .overlay(Capsule().strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
                        .contentShape(Capsule())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier(retryIdentifier)
            }
        }
        .padding(.leading, 12)
        .padding(.trailing, showsRetry ? 6 : 12)
        .padding(.vertical, showsRetry ? 2 : 0)
        .background(HomeSpec.userBubble, in: RoundedRectangle(cornerRadius: 10))
    }
}

/// The DSH tab's content while the PC segment has no pairing record. It keeps
/// the same header geometry so switching segments does not jump, and offers
/// only the pairing entry (never the phone conversation).
struct PCWorkspaceChatPlaceholder: View {
    @Environment(\.workspaceModels) private var models
    @Environment(\.homeInlineTopBar) private var inlineTopBar
    var openDrawer: () -> Void
    var drawerExpanded: Bool = false
    var onOpenSettings: (() -> Void)? = nil
    @State private var showPairing = false

    var body: some View {
        VStack(spacing: 0) {
            PCInlineHeaderShell(inlineTopBar: inlineTopBar) {
                Button(action: openDrawer) {
                    Image(systemName: "line.3.horizontal")
                        .font(.system(size: 19, weight: .medium))
                        .foregroundStyle(HomeSpec.primaryButton)
                        .frame(width: 44, height: 44)
                }
                .buttonStyle(HomeFloatingSurfaceButtonStyle(shape: Circle()))
                .accessibilityLabel("会话列表")
            } title: {
                VStack(alignment: .leading, spacing: 1) {
                    Text("PC 工作区")
                        .font(.system(size: HomeSpec.navTitleSize, weight: .semibold))
                        .foregroundStyle(HomeSpec.textPrimary)
                    Text(models.pcLink.peerName.isEmpty ? "未配对" : models.pcLink.peerName)
                        .font(.system(size: HomeSpec.navSubtitleSize))
                        .foregroundStyle(HomeSpec.textSecondary)
                }
            } trailing: {
                if let onOpenSettings {
                    Button(action: onOpenSettings) {
                        Image(systemName: "ellipsis")
                            .font(.system(size: 18, weight: .bold))
                            .foregroundStyle(HomeSpec.primaryButton)
                            .frame(width: 44, height: 44)
                    }
                    .buttonStyle(HomeFloatingSurfaceButtonStyle(shape: Circle()))
                    .accessibilityLabel(NativeText("设置", "Settings"))
                    .accessibilityIdentifier("pc.header.settings")
                }
            }

            Spacer(minLength: 0)
            if !models.isPhoneSelected {
                PCDrawerStateView(onPair: { showPairing = true })
                    .frame(maxWidth: 420)
                    .padding(.horizontal, 12)
            }
            Spacer(minLength: 0)
        }
        .ignoresSafeArea(.container, edges: inlineTopBar != nil ? .top : [])
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(HomeSpec.page)
        .sheet(isPresented: $showPairing) {
            NavigationStack { PCPairingPage() }
        }
    }

    private struct PCInlineHeaderShell<Leading: View, Title: View, Trailing: View>: View {
        @Environment(\.homeShellTopBarMotion) private var motion
        let inlineTopBar: HomeInlineTopBar?
        @ViewBuilder let leading: () -> Leading
        @ViewBuilder let title: () -> Title
        @ViewBuilder let trailing: () -> Trailing

        var body: some View {
            let layout = inlineTopBar.map { $0.resolvedLayout(for: motion, cardWidth: $0.windowWidth) }
            let leadingPad = inlineTopBar?.leadingInset ?? HomeSpec.chromeInset
            let trailingPad = layout?.effectiveTrailingPad ?? HomeSpec.chromeInset
            let topPad = inlineTopBar?.topPadding ?? HomeSpec.navTop
            let bottomPad: CGFloat = inlineTopBar != nil ? 6 : 0
            HStack(alignment: .center, spacing: 12) {
                leading()
                title()
                Spacer(minLength: 0)
                trailing()
            }
            .padding(.leading, leadingPad)
            .padding(.trailing, trailingPad)
            .padding(.top, topPad)
            .padding(.bottom, bottomPad)
            .frame(height: topPad + HomeSpec.navButton + bottomPad)
        }
    }
}

/// Settings pages for MCP/model/Agent presets are phone-owned in v1. When the
/// drawer is on the PC segment they still edit the phone, so the page header
/// says so (plan v2 §6.1). A safe-area inset keeps it out of the List's rows
/// and therefore out of the page-structure contract.
struct PhoneOwnedSettingsNotice: View {
    @Environment(\.workspaceModels) private var models

    var body: some View {
        if !models.isPhoneSelected {
            HStack(spacing: 8) {
                Image(systemName: "iphone")
                    .font(.system(size: 12, weight: .semibold))
                Text("这些设置属于手机。PC 工作区的 MCP、模型和 Agent 预设由电脑上的 DSH 管理。")
                    .font(.system(size: 12))
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
            }
            .foregroundStyle(HomeSpec.textSecondary)
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(HomeSpec.userBubble.opacity(0.6))
        }
    }
}

private struct PhoneOwnedSettingsNoticeModifier: ViewModifier {
    func body(content: Content) -> some View {
        content.safeAreaInset(edge: .top, spacing: 0) {
            PhoneOwnedSettingsNotice()
        }
    }
}

extension View {
    func phoneOwnedSettingsNotice() -> some View {
        modifier(PhoneOwnedSettingsNoticeModifier())
    }
}


// MARK: - Install command card (pclink-qr-approval)

/// The one install command on the pairing page: monospaced, copyable, and no
/// requirement/hint copy around it (the page owns the single instruction line).
struct PCInstallCommandCard: View {
    @State private var copied = false

    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            Text(PCLinkInstallGuide.installCommand)
                .font(.system(size: 11.5, design: .monospaced))
                .foregroundStyle(HomeSpec.textPrimary)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 4)
            Button {
                UIPasteboard.general.string = PCLinkInstallGuide.installCommand
                copied = true
                Task {
                    try? await Task.sleep(for: .seconds(1.5))
                    copied = false
                }
            } label: {
                Image(systemName: copied ? "checkmark" : "doc.on.doc")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(copied ? NativePagePalette.success : HomeSpec.textSecondary)
                    .frame(width: 36, height: 32)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(copied ? "安装命令已复制" : "复制安装命令")
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(HomeSpec.surface,
                    in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 10, style: .continuous)
            .strokeBorder(HomeSpec.borderList, lineWidth: 0.5))
    }
}
