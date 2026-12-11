// SPDX-License-Identifier: MIT
import PhoneDSHLoopback
import SwiftUI
import UIKit
import WebKit

/// Framed AutoGLM 2.0 / Manus–style sandbox browser window + chat handoff card.
/// The underlying `WKWebView` persists in `AppBrowserController` when hidden, so
/// cookies, tabs, and logged-in sessions remain intact across open/close cycles.
struct BuiltInBrowserSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Bindable var controller: AppBrowserController
    @State private var editingAddress = false
    @State private var addressText = ""
    @State private var showTabsGrid = false
    @FocusState private var addressFocused: Bool

    private var quickDials: [(name: String, url: String, icon: String)] {
        [
            ("GitHub", "https://github.com", "chevron.left.forwardslash.chevron.right"),
            (NativeText("搜索", "Search"), controller.searchEngine.homeURLString, "magnifyingglass"),
            (NativeText("维基百科", "Wikipedia"), "https://en.wikipedia.org", "book"),
            ("DeepSeek", "https://chat.deepseek.com", "sparkles"),
        ]
    }

    private func performToggleAnimation(_ changes: @escaping () -> Void) {
        if reduceMotion {
            changes()
        } else {
            withAnimation(.easeInOut(duration: 0.18), changes)
        }
    }

    private var activeTab: BrowserTabInfo? { controller.activeTab }
    private var isBlankPage: Bool {
        if activeTab?.isLoading == true { return false }
        let url = activeTab?.url ?? ""
        return url.isEmpty || url == "about:blank"
    }

    var body: some View {
        let frameShape = RoundedRectangle(cornerRadius: 20, style: .continuous)
        VStack(spacing: 0) {
            // Inset rounded browser window card
            VStack(spacing: 0) {
                if !showTabsGrid {
                    if controller.isAgentOperating {
                        HStack(spacing: 8) {
                            ProgressView()
                                .controlSize(.mini)
                            Text(NativeText("智能体正在操作此标签页", "Agent is using this tab"))
                                .font(.system(size: 12.5, weight: .medium))
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                            Spacer(minLength: 4)
                            Button {
                                controller.takeOverFromAgent()
                            } label: {
                                Text(NativeText("接管", "Take over"))
                                    .font(.system(size: 12.5, weight: .semibold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 5)
                                    .background(Color.accentColor, in: Capsule())
                            }
                            .buttonStyle(.plain)
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(Rectangle())
                            .accessibilityIdentifier("browser.agent.takeover")
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 2)
                        .background(Color.accentColor.opacity(0.10))
                    }
                    if let notice = controller.lastNotice, !notice.isEmpty {
                        HStack(spacing: 6) {
                            Image(systemName: "exclamationmark.circle.fill")
                                .font(.system(size: 13))
                                .foregroundStyle(.orange)
                            Text(notice)
                                .font(.system(size: 12))
                                .foregroundStyle(.primary)
                                .lineLimit(2)
                            Spacer()
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(Color.orange.opacity(0.10))
                    }
                    if activeTab?.isLoading == true {
                        BrowserProgressHairlineView(progressModel: controller.progressModel, reduceMotion: reduceMotion)
                    }
                }

                // Main Viewport: persistent WKWebView, Via home, or in-card 2-column tabs grid
                ZStack {
                    PersistentWebViewContainer(
                        controller: controller,
                        activeTabId: controller.activeTabId,
                        isHidden: isBlankPage || showTabsGrid
                    )
                    if isBlankPage && !showTabsGrid {
                        viaHomeCanvas
                    }
                    if showTabsGrid {
                        BrowserTabsGridView(controller: controller, isPresented: $showTabsGrid)
                            .transition(.opacity)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)

                Divider()
                if showTabsGrid {
                    tabsGridBottomBar
                } else {
                    viaBottomBar
                }
            }
            .background(Color(.systemBackground))
            .clipShape(frameShape)
            .overlay(
                frameShape
                    .stroke(Color(.separator).opacity(0.35), lineWidth: 0.75)
            )
            .shadow(color: Color.black.opacity(0.05), radius: 10, x: 0, y: 2)
            .padding(.horizontal, 14)
            .padding(.top, 4)
            .padding(.bottom, controller.activeHandoff == nil ? 10 : 4)

            // Bottom footer below the framed sandbox card (shown only during active handoff)
            bottomFooter
        }
        .safeAreaInset(edge: .top, spacing: 0) {
            topHeaderBar
        }
        .background(Color(.systemGroupedBackground).ignoresSafeArea())
        .onDisappear {
            controller.hideBrowserUI()
        }
        .trackDebugPage("browser_page")
    }

    private func closeBrowser() {
        controller.hideBrowserUI()
        dismiss()
    }

    // MARK: - Top Header Bar (Outside Frame)

    private var topHeaderBar: some View {
        let backButton = Button {
            if showTabsGrid {
                performToggleAnimation {
                    showTabsGrid = false
                }
            } else {
                closeBrowser()
            }
        } label: {
            Image(systemName: "chevron.left")
                .font(.system(size: 17, weight: .semibold))
                .foregroundStyle(HomeSpec.primaryButton)
                .frame(width: HomeSpec.navButton, height: HomeSpec.navButton)
                .background(HomeSpec.surface, in: Circle())
                .homeFloatingShadow()
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(NativeText("返回", "Back"))
        .accessibilityIdentifier("browser.header.back")

        let titleView = HStack(spacing: 6) {
            Image(systemName: "safari")
                .font(.system(size: 15, weight: .medium))
                .foregroundStyle(.primary)
            Text(NativeText("Agent 浏览器", "Agent Browser"))
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(.primary)
                .lineLimit(1)
        }

        let settingsButton = Menu {
            Button {
                controller.toggleDesktopModeUI()
            } label: {
                Label(
                    activeTab?.desktopMode == true
                        ? NativeText("切换回移动版网页", "Switch to Mobile Site")
                        : NativeText("切换为桌面版网页", "Request Desktop Site"),
                    systemImage: activeTab?.desktopMode == true ? "iphone" : "desktopcomputer"
                )
            }
            Button {
                controller.reloadOrStopUI()
            } label: {
                Label(NativeText("刷新页面", "Reload"), systemImage: "arrow.clockwise")
            }
            Menu {
                Button {
                    controller.setSearchEngine(.duckDuckGo)
                } label: {
                    Label(
                        "DuckDuckGo",
                        systemImage: controller.searchEngine == .duckDuckGo ? "checkmark" : "magnifyingglass"
                    )
                }
                Button {
                    controller.setSearchEngine(.wikipedia)
                } label: {
                    Label(
                        NativeText("维基百科", "Wikipedia"),
                        systemImage: controller.searchEngine == .wikipedia ? "checkmark" : "book"
                    )
                }
            } label: {
                Label(NativeText("搜索引擎", "Search Engine"), systemImage: "magnifyingglass")
            }
            Button {
                closeBrowser()
            } label: {
                Label(NativeText("隐藏浏览器（保持后台运行）", "Hide Browser (Keep Running)"),
                      systemImage: "arrow.down.right.and.arrow.up.left")
            }
            Divider()
            Button(role: .destructive) {
                controller.clearDataUI(scope: "all")
            } label: {
                Label(NativeText("清除浏览数据与 Cookie", "Clear Browsing Data & Cookies"), systemImage: "trash")
            }
        } label: {
            Image(systemName: "gearshape")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(HomeSpec.primaryButton)
                .frame(width: HomeSpec.navButton, height: HomeSpec.navButton)
                .background(HomeSpec.surface, in: Circle())
                .homeFloatingShadow()
                .contentShape(Circle())
        }
        .accessibilityLabel(NativeText("浏览器设置", "Browser Settings"))
        .accessibilityIdentifier("browser.header.settings")

        return HStack(spacing: 10) {
            backButton
            titleView
                .frame(maxWidth: .infinity)
            settingsButton
        }
        .padding(.horizontal, HomeSpec.chromeInset)
        .padding(.top, HomeSpec.navTop)
        .padding(.bottom, 4)
        .frame(height: HomeSpec.navTop + HomeSpec.navButton + 4)
    }

    // MARK: - Bottom Footer (Outside Frame)

    @ViewBuilder
    private var bottomFooter: some View {
        if let handoff = controller.activeHandoff {
            VStack(spacing: 8) {
                Text(handoff.reason)
                    .font(.system(size: 12.5))
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .lineLimit(2)

                HStack(spacing: 10) {
                    Button {
                        controller.cancelHandoff()
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: "xmark")
                                .font(.system(size: 12, weight: .semibold))
                            Text(NativeText("取消", "Cancel"))
                                .font(.system(size: 13.5, weight: .medium))
                        }
                        .foregroundStyle(.secondary)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                        .background(Color(.systemBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                        .overlay(
                            RoundedRectangle(cornerRadius: 14, style: .continuous)
                                .stroke(Color(.separator).opacity(0.35), lineWidth: 0.75)
                        )
                    }
                    .buttonStyle(.plain)

                    Button {
                        controller.completeHandoff()
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: "checkmark")
                                .font(.system(size: 12, weight: .semibold))
                            Text(NativeText("完成并返回", "Done"))
                                .font(.system(size: 13.5, weight: .semibold))
                        }
                        .foregroundStyle(.white)
                        .padding(.horizontal, 20)
                        .padding(.vertical, 10)
                        .background(Color.accentColor, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
        }
    }

    // MARK: - Via Minimalist Home

    private var viaHomeCanvas: some View {
        VStack(spacing: 24) {
            Spacer()
            VStack(spacing: 8) {
                Image(systemName: "safari")
                    .font(.system(size: 34, weight: .light))
                    .foregroundStyle(.primary.opacity(0.85))
                Text(NativeText("Agent 浏览器", "Agent Browser"))
                    .font(.system(size: 20, weight: .semibold))
                    .foregroundStyle(.primary)
                Text(NativeText("轻量隔离环境 · 登录态与 Agent 共享", "Lightweight isolated browser · Shared login state"))
                    .font(.system(size: 12))
                    .foregroundStyle(.secondary)
            }

            Button {
                beginEditingAddress()
            } label: {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .font(.system(size: 14))
                        .foregroundStyle(.secondary)
                    Text(NativeText("输入网址或搜索内容", "Search or enter URL"))
                        .font(.system(size: 14.5))
                        .foregroundStyle(.secondary)
                    Spacer()
                }
                .padding(.horizontal, 16)
                .frame(height: 44)
                .background(Color(.secondarySystemBackground), in: Capsule())
            }
            .buttonStyle(.plain)
            .padding(.horizontal, 24)

            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 12), count: 4), spacing: 12) {
                ForEach(quickDials, id: \.url) { item in
                    Button {
                        controller.navigateFromOmnibar(item.url)
                    } label: {
                        VStack(spacing: 6) {
                            ZStack {
                                Circle()
                                    .fill(Color(.secondarySystemBackground))
                                    .frame(width: 46, height: 46)
                                Image(systemName: item.icon)
                                    .font(.system(size: 18, weight: .medium))
                                    .foregroundStyle(.primary)
                            }
                            Text(item.name)
                                .font(.system(size: 12))
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 24)

            Spacer()
            Spacer()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(.systemBackground))
    }

    // MARK: - Via Single-Hand Bottom Bar (Inside Frame)

    private var viaBottomBar: some View {
        Group {
            if editingAddress {
                HStack(spacing: 8) {
                    HStack(spacing: 6) {
                        Image(systemName: "globe")
                            .font(.system(size: 13))
                            .foregroundStyle(.secondary)
                        TextField(NativeText("输入网址或搜索", "URL or search"), text: $addressText)
                            .font(.system(size: 14.5))
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                            .submitLabel(.go)
                            .focused($addressFocused)
                            .onSubmit {
                                submitAddress()
                            }
                        if !addressText.isEmpty {
                            Button {
                                addressText = ""
                            } label: {
                                Image(systemName: "xmark.circle.fill")
                                    .font(.system(size: 15))
                                    .foregroundStyle(.secondary)
                                    .frame(minWidth: 44, minHeight: 44)
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(NativeText("清除地址栏", "Clear address"))
                        }
                    }
                    .padding(.horizontal, 12)
                    .frame(height: 36)
                    .background(Color(.secondarySystemBackground), in: Capsule())

                    Button(NativeText("取消", "Cancel")) {
                        editingAddress = false
                        addressFocused = false
                    }
                    .font(.system(size: 13.5, weight: .medium))
                    .foregroundStyle(.secondary)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
            } else {
                VStack(spacing: 0) {
                    HStack(spacing: 0) {
                        Button { controller.goBackUI() } label: {
                            Image(systemName: "chevron.left")
                                .font(.system(size: 16, weight: .medium))
                                .frame(minWidth: 44, minHeight: 44)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .disabled(!(activeTab?.canGoBack ?? false))
                        .foregroundStyle((activeTab?.canGoBack ?? false) ? Color.primary : HomeSpec.textPlaceholder)
                        .accessibilityLabel(NativeText("后退", "Back"))

                        Button { controller.goForwardUI() } label: {
                            Image(systemName: "chevron.right")
                                .font(.system(size: 16, weight: .medium))
                                .frame(minWidth: 44, minHeight: 44)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .disabled(!(activeTab?.canGoForward ?? false))
                        .foregroundStyle((activeTab?.canGoForward ?? false) ? Color.primary : HomeSpec.textPlaceholder)
                        .accessibilityLabel(NativeText("前进", "Forward"))

                        // Centered Via omnibar pill
                        HStack(spacing: 4) {
                            Button {
                                beginEditingAddress()
                            } label: {
                                HStack(spacing: 5) {
                                    if activeTab?.url.hasPrefix("https://") == true {
                                        Image(systemName: "lock.fill")
                                            .font(.system(size: 10))
                                            .foregroundStyle(.secondary)
                                    }
                                    Text(omnibarDisplayTitle)
                                        .font(.system(size: 13, weight: .medium))
                                        .foregroundStyle(isBlankPage ? .secondary : .primary)
                                        .lineLimit(1)
                                }
                                .frame(maxWidth: .infinity, minHeight: 34)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)

                            if !isBlankPage {
                                Button { controller.reloadOrStopUI() } label: {
                                    Image(systemName: activeTab?.isLoading == true ? "xmark" : "arrow.clockwise")
                                        .font(.system(size: 12, weight: .medium))
                                        .foregroundStyle(.secondary)
                                        .frame(minWidth: 44, minHeight: 44)
                                        .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                .accessibilityLabel(
                                    activeTab?.isLoading == true
                                        ? NativeText("停止加载", "Stop loading")
                                        : NativeText("重新加载", "Reload")
                                )
                            }
                        }
                        .padding(.leading, 10)
                        .padding(.trailing, isBlankPage ? 10 : 0)
                        .frame(height: 36)
                        .background(Color(.secondarySystemBackground), in: Capsule())

                        // Via iconic [N] tab counter -> in-card 2-column tab grid
                        Button {
                            performToggleAnimation {
                                editingAddress = false
                                addressFocused = false
                                showTabsGrid = true
                            }
                        } label: {
                            Text("\(min(controller.tabs.count, 99))")
                                .font(.system(size: 11, weight: .semibold, design: .rounded))
                                .foregroundStyle(.primary)
                                .frame(width: 20, height: 20)
                                .overlay(
                                    RoundedRectangle(cornerRadius: 5, style: .continuous)
                                        .stroke(Color.primary.opacity(0.65), lineWidth: 1.5)
                                )
                                .frame(minWidth: 44, minHeight: 44)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(NativeText("标签页（\(controller.tabs.count)）", "Tabs (\(controller.tabs.count))"))
                    }
                    .padding(.horizontal, 4)
                    .padding(.vertical, 2)

                    if activeTab?.isLoading == true {
                        BrowserProgressHairlineView(progressModel: controller.progressModel, reduceMotion: reduceMotion)
                    }
                }
            }
        }
        .background(Color(.systemBackground))
    }

    private var tabsGridBottomBar: some View {
        HStack {
            Button {
                controller.newTabUI()
                performToggleAnimation {
                    showTabsGrid = false
                }
            } label: {
                Image(systemName: "plus")
                    .font(.system(size: 17, weight: .medium))
                    .foregroundStyle(.primary)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(NativeText("新建标签页", "New Tab"))

            Spacer()

            Text(NativeText("标签页（\(controller.tabs.count)）", "Tabs (\(controller.tabs.count))"))
                .font(.system(size: 13.5, weight: .semibold))
                .foregroundStyle(.secondary)

            Spacer()

            Button {
                performToggleAnimation {
                    showTabsGrid = false
                }
            } label: {
                Text(NativeText("完成", "Done"))
                    .font(.system(size: 14.5, weight: .semibold))
                    .foregroundStyle(.primary)
                    .padding(.horizontal, 10)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(Color(.systemBackground))
    }

    private var omnibarDisplayTitle: String {
        guard let tab = activeTab else { return NativeText("输入网址", "Enter URL") }
        if isBlankPage { return NativeText("输入网址或搜索", "Search or URL") }
        if !tab.title.isEmpty { return tab.title }
        return URL(string: tab.url)?.host ?? tab.url
    }

    private func beginEditingAddress() {
        let raw = activeTab?.url ?? ""
        addressText = (raw == "about:blank") ? "" : raw
        editingAddress = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) {
            addressFocused = true
        }
    }

    private func submitAddress() {
        let q = addressText
        editingAddress = false
        addressFocused = false
        controller.navigateFromOmnibar(q)
    }
}

// MARK: - In-Card Two-Column Tabs Grid

private struct BrowserTabsGridView: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Bindable var controller: AppBrowserController
    @Binding var isPresented: Bool

    private let columns = [
        GridItem(.flexible(), spacing: 12),
        GridItem(.flexible(), spacing: 12),
    ]

    var body: some View {
        ScrollView {
            LazyVGrid(columns: columns, spacing: 12) {
                ForEach(controller.tabs) { tab in
                    tabCard(tab)
                }
            }
            .padding(14)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(.secondarySystemGroupedBackground))
        .trackDebugPage("browser_tabs_grid_page")
    }

    private func tabCard(_ tab: BrowserTabInfo) -> some View {
        let isActive = tab.id == controller.activeTabId
        let isBlank = tab.url.isEmpty || tab.url == "about:blank"
        let displayTitle = tab.title.isEmpty
            ? (isBlank ? NativeText("新标签页", "New Tab") : (URL(string: tab.url)?.host ?? tab.url))
            : tab.title
        let hostText = isBlank
            ? NativeText("空白页", "Blank page")
            : (URL(string: tab.url)?.host ?? tab.url)
        let cardShape = RoundedRectangle(cornerRadius: 14, style: .continuous)

        return VStack(spacing: 0) {
            HStack(spacing: 6) {
                Image(systemName: isBlank ? "safari" : "globe")
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(isActive ? Color.accentColor : .secondary)

                Text(displayTitle)
                    .font(.system(size: 12.5, weight: isActive ? .semibold : .medium))
                    .foregroundStyle(.primary)
                    .lineLimit(1)

                Spacer(minLength: 2)

                Button {
                    controller.closeTabUI(tab.id)
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(.secondary)
                        .frame(width: 24, height: 24)
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(NativeText("关闭标签页", "Close Tab"))
            }
            .padding(.leading, 10)
            .padding(.trailing, 4)
            .padding(.vertical, 7)
            .background(Color(.secondarySystemBackground))

            Divider()

            VStack(spacing: 8) {
                Image(systemName: isBlank ? "safari" : "doc.text.image")
                    .font(.system(size: 24, weight: .light))
                    .foregroundStyle(isActive ? Color.accentColor.opacity(0.85) : .secondary.opacity(0.6))
                Text(hostText)
                    .font(.system(size: 11.5))
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
                    .multilineTextAlignment(.center)
            }
            .padding(.horizontal, 10)
            .frame(maxWidth: .infinity)
            .frame(height: 116)
            .background(Color(.systemBackground))
        }
        .clipShape(cardShape)
        .overlay(
            cardShape.stroke(
                isActive ? Color.accentColor : Color(.separator).opacity(0.4),
                lineWidth: isActive ? 1.8 : 0.75
            )
        )
        .shadow(color: Color.black.opacity(0.04), radius: 4, x: 0, y: 1)
        .contentShape(cardShape)
        .onTapGesture {
            controller.selectTabUI(tab.id)
            if reduceMotion {
                isPresented = false
            } else {
                withAnimation(.easeInOut(duration: 0.18)) {
                    isPresented = false
                }
            }
        }
    }
}

// MARK: - Reparenting Persistent WKWebView Bridge

private struct BrowserProgressHairlineView: View {
    let progressModel: BrowserProgressModel
    var reduceMotion: Bool = false

    var body: some View {
        GeometryReader { geo in
            Rectangle()
                .fill(Color.accentColor)
                .frame(width: max(12, geo.size.width * min(1, max(0.08, progressModel.progress))), height: 2)
                .animation(reduceMotion ? nil : .easeOut(duration: 0.18), value: progressModel.progress)
        }
        .frame(height: 2)
        .accessibilityLabel(NativeText("页面加载进度", "Page load progress"))
        .accessibilityValue("\(Int(min(1, max(0, progressModel.progress)) * 100))%")
    }
}

private struct PersistentWebViewContainer: UIViewRepresentable {
    let controller: AppBrowserController
    let activeTabId: String
    let isHidden: Bool

    func makeUIView(context: Context) -> UIView {
        let host = UIView(frame: .zero)
        host.backgroundColor = .systemBackground
        attachActiveWebView(into: host)
        return host
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        uiView.isHidden = isHidden
        attachActiveWebView(into: uiView)
    }

    static func dismantleUIView(_ uiView: UIView, coordinator: ()) {
        for subview in uiView.subviews {
            if let webView = subview as? WKWebView {
                AppBrowserController.shared.parkWebView(webView)
            }
        }
    }

    private func attachActiveWebView(into container: UIView) {
        let webView = controller.activeWebView
        for subview in container.subviews where subview !== webView {
            if let other = subview as? WKWebView {
                controller.parkWebView(other)
            } else {
                subview.removeFromSuperview()
            }
        }
        if webView.scrollView.contentInsetAdjustmentBehavior != .automatic {
            webView.scrollView.contentInsetAdjustmentBehavior = .automatic
        }
        if webView.superview !== container {
            webView.removeFromSuperview()
            webView.frame = container.bounds
            webView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            container.addSubview(webView)
        }
    }
}

// MARK: - Inline Interactive Handoff Card in Chat Stream

/// Non-intrusive inline Q&A-style card rendered directly inside the chat stream
/// (matching `BotChoiceCardView` / `BotCardSurface`) whenever the harness calls
/// `browser_handoff`.
struct BrowserHandoffChatCard: View {
    let handoff: BrowserHandoffBanner
    let onOpenBrowser: () -> Void
    let onComplete: () -> Void
    let onCancel: () -> Void

    @Environment(\.botCardTheme) private var theme

    private var domainText: String {
        if let host = URL(string: handoff.url)?.host, !host.isEmpty {
            return host
        }
        return handoff.url == "about:blank" ? NativeText("Agent 浏览器", "Agent Browser") : handoff.url
    }

    var body: some View {
        BotCardSurface(category: .choice) {
            VStack(alignment: .leading, spacing: 0) {
                BotCardHeading(
                    icon: "safari",
                    eyebrow: NativeText("需要你在浏览器中操作", "Action needed in browser"),
                    title: handoff.reason,
                    detail: domainText,
                    category: .choice
                ) {
                    Button(action: onCancel) {
                        Image(systemName: "xmark")
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(HomeSpec.textSecondary)
                            .frame(width: 22, height: 22)
                            .background(HomeSpec.userBubble, in: Circle())
                            .frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .padding(.vertical, -12)
                    .padding(.trailing, -12)
                    .accessibilityLabel(NativeText("取消浏览器操作", "Cancel browser handoff"))
                    .accessibilityIdentifier("browser.handoff.cancel")
                }
                .padding(.bottom, 4)

                Button(action: onOpenBrowser) {
                    BotCardRow(
                        label: NativeText("打开浏览器", "Open Browser"),
                        detail: NativeText("在内置浏览器中完成登录或页面操作", "Continue in built-in browser")
                    ) {
                        EmptyView()
                    } trailing: {
                        BotCardTag(text: NativeText("建议", "Recommended"), tone: .choice)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 13, weight: .medium))
                            .foregroundStyle(theme.accent.opacity(0.75))
                    }
                }
                .buttonStyle(BotCardRowButtonStyle())
                .accessibilityIdentifier("browser.handoff.open")

                BotCardDivider()

                Button(action: onComplete) {
                    BotCardRow(
                        label: NativeText("已完成操作", "Done"),
                        detail: NativeText("继续让 Agent 执行后续步骤", "Resume agent automation")
                    ) {
                        EmptyView()
                    } trailing: {
                        Image(systemName: "chevron.right")
                            .font(.system(size: 13, weight: .medium))
                            .foregroundStyle(theme.accent.opacity(0.75))
                    }
                }
                .buttonStyle(BotCardRowButtonStyle())
                .accessibilityIdentifier("browser.handoff.complete")
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("browser.handoff.card")
    }
}

// MARK: - Draggable Floating Browser PiP Mini-Window

/// Compact draggable live preview viewport floating above chat whenever the Agent
/// operates the built-in browser or the user minimizes an active web tab.
/// Tapping opens the full `BuiltInBrowserSheet`; the top-right `×` hides the PiP.
/// Uses global-space `DragGesture` + `.offset` (no `.position` layout churn, no
/// edge-snapping) so dragging tracks the finger smoothly and stops anywhere.
struct BrowserFloatingPiPWindow: View {
    @Bindable var controller: AppBrowserController

    @State private var anchorOrigin: CGPoint?
    @State private var activeDragOffset: CGSize = .zero

    private let cardWidth: CGFloat = 144
    private let cardHeight: CGFloat = 186
    private let headerHeight: CGFloat = 30
    private let edgePadding: CGFloat = 10

    private var domainLabel: String {
        let raw = controller.activeHandoff?.url ?? controller.activeTab?.url ?? ""
        if let host = URL(string: raw)?.host, !host.isEmpty {
            return host.replacingOccurrences(of: "^www\\.", with: "", options: .regularExpression)
        }
        if let title = controller.activeTab?.title, !title.isEmpty {
            return title
        }
        return NativeText("浏览器", "Browser")
    }

    private var statusColor: Color {
        if controller.activeHandoff != nil { return .orange }
        if controller.isAgentOperating || controller.activeTab?.isLoading == true { return .blue }
        return .green
    }

    private func defaultOrigin(in size: CGSize, safeArea: EdgeInsets) -> CGPoint {
        let x = max(edgePadding, size.width - cardWidth - edgePadding)
        let y = max(
            safeArea.top + 68,
            min(size.height * 0.36, size.height - safeArea.bottom - 140 - cardHeight)
        )
        return CGPoint(x: x, y: y)
    }

    private func clampedOrigin(_ point: CGPoint, in size: CGSize, safeArea: EdgeInsets) -> CGPoint {
        let minX = edgePadding
        let maxX = max(minX, size.width - cardWidth - edgePadding)
        let minY = safeArea.top + 12
        let maxY = max(minY, size.height - safeArea.bottom - cardHeight - 12)
        return CGPoint(
            x: min(max(point.x, minX), maxX),
            y: min(max(point.y, minY), maxY)
        )
    }

    var body: some View {
        GeometryReader { geo in
            let base = clampedOrigin(
                anchorOrigin ?? defaultOrigin(in: geo.size, safeArea: geo.safeAreaInsets),
                in: geo.size,
                safeArea: geo.safeAreaInsets
            )
            let live = clampedOrigin(
                CGPoint(x: base.x + activeDragOffset.width, y: base.y + activeDragOffset.height),
                in: geo.size,
                safeArea: geo.safeAreaInsets
            )

            ZStack(alignment: .topLeading) {
                Color.clear
                    .allowsHitTesting(false)

                cardBody
                    .frame(width: cardWidth, height: cardHeight)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 16, style: .continuous)
                            .stroke(
                                controller.activeHandoff != nil ? Color.orange.opacity(0.65) : Color.primary.opacity(0.14),
                                lineWidth: 1
                            )
                    )
                    .compositingGroup()
                    .shadow(color: Color.black.opacity(0.16), radius: 10, x: 0, y: 4)
                    .contentShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .onTapGesture {
                        controller.openBrowserUI()
                    }
                    .highPriorityGesture(
                        DragGesture(minimumDistance: 3, coordinateSpace: .global)
                            .onChanged { value in
                                activeDragOffset = value.translation
                            }
                            .onEnded { value in
                                let finalPoint = clampedOrigin(
                                    CGPoint(x: base.x + value.translation.width, y: base.y + value.translation.height),
                                    in: geo.size,
                                    safeArea: geo.safeAreaInsets
                                )
                                anchorOrigin = finalPoint
                                activeDragOffset = .zero
                            }
                    )
                    .offset(x: live.x, y: live.y)
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("browser.floatingPiP")
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        }
        .ignoresSafeArea()
    }

    private var cardBody: some View {
        VStack(spacing: 0) {
            // Mini header with live status dot, domain, optional activity spinner, and dismiss button
            HStack(spacing: 5) {
                if controller.isAgentOperating || controller.activeTab?.isLoading == true {
                    ProgressView()
                        .controlSize(.mini)
                        .scaleEffect(0.75)
                        .frame(width: 10, height: 10)
                } else {
                    Circle()
                        .fill(statusColor)
                        .frame(width: 7, height: 7)
                }
                Text(domainLabel)
                    .font(.system(size: 10.5, weight: .semibold))
                    .foregroundStyle(.primary)
                    .lineLimit(1)
                Spacer(minLength: 2)
                Button {
                    withAnimation(.easeOut(duration: 0.16)) {
                        controller.dismissMiniPreview()
                    }
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 9, weight: .bold))
                        .foregroundStyle(.secondary)
                        .frame(width: 20, height: 20)
                        .background(Color.primary.opacity(0.08), in: Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(NativeText("关闭浏览器小窗", "Dismiss browser preview"))
                .accessibilityIdentifier("browser.pip.dismiss")
            }
            .padding(.horizontal, 8)
            .frame(height: headerHeight)
            .background(Color(.secondarySystemBackground))

            // Clean edge-to-edge live viewport snapshot (no bottom gray overlay bar)
            if let image = controller.miniPreviewImage {
                Image(uiImage: image)
                    .resizable()
                    .aspectRatio(contentMode: .fill)
                    .frame(width: cardWidth, height: cardHeight - headerHeight, alignment: .top)
                    .clipped()
            } else {
                VStack(spacing: 6) {
                    if controller.activeTab?.isLoading == true || controller.isAgentOperating {
                        ProgressView()
                            .controlSize(.small)
                    } else {
                        Image(systemName: "safari")
                            .font(.system(size: 22, weight: .light))
                            .foregroundStyle(.secondary)
                    }
                    Text(controller.activeTab?.title.isEmpty == false ? (controller.activeTab?.title ?? "") : domainLabel)
                        .font(.system(size: 10.5))
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 8)
                }
                .frame(width: cardWidth, height: cardHeight - headerHeight)
                .background(Color(.systemBackground))
            }
        }
    }
}
